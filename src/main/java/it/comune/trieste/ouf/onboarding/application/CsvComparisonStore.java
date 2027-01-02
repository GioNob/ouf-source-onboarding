package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.sql.*;
import java.time.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import static it.comune.trieste.ouf.onboarding.application.CsvComparisons.Key;

/** A single fenced row owns the schedule and the receipt bitmap. No network I/O in these transactions. */
final class CsvComparisonStore {
  final JdbcClient db;
  final TransactionTemplate tx;

  CsvComparisonStore(JdbcClient db,TransactionTemplate tx) {
    this.db=db;
    this.tx=tx;
  }

  private static final String WHERE=" where practice_id=:p and revision=:r";
  JdbcClient.StatementSpec sql(Key k,String statement) {
    return db.sql(statement).param("p",k.practice()).param("r",k.revision());
  }

  boolean exists(Key k) {
    return sql(k,"select exists(select from ouf_onboarding.csv_comparison"+WHERE+")").query(Boolean.class).single();
  }

  Optional<ObjectNode> opening(Key k) {
    return sql(k,"select opening from ouf_onboarding.csv_comparison"+WHERE)
        .query(String.class).optional().map(RowJson::parseFile);
  }

  void save(CsvComparison c,Instant now) {
    var key=Key.of(c.start);
    tx.executeWithoutResult(status->{
      var log=JSON.createObjectNode().put("op","start").put("state","PENDING");
      CsvComparisons.budget(log,0,0);
      // The reservation and all frozen groups become visible together.
      int inserted=sql(key,"""
          insert into ouf_onboarding.csv_comparison(practice_id,revision,tenant_id,source_id,opening,opening_hash,
            group_count,groups_hash,row_counts,checkpoint,due_at)
          select :p,:r,tenant_id,source_id,:body,:digest,1,:digest,:counts,:log,:now
          from ouf_onboarding.csv_practice where practice_id=:p and tenant_id=:tenant and source_id=:source
            and cast(source_document as jsonb)#>>'{observed,fileHash}'=:file
            and cast(source_document as jsonb)->'unitProfileRef'=cast(:unit as jsonb)
          on conflict do nothing
          """).param("body",canonical(c.start)).param("digest",hash(c.start)).param("log",canonical(log))
          .param("counts",canonical(c.rows.counts)).param("now",Timestamp.from(now))
          .param("tenant",c.start.get("tenant").asText()).param("source",c.start.get("sourceId").asText())
          .param("file",c.start.get("fileHash").asText()).param("unit",canonical(c.start.get("unitProfileRef"))).update();
      if(inserted==0) {
        require(opening(key).filter(c.start::equals).isPresent(),"CSV_DRIFT");
        return;
      }
      var manifest=c.groups((n,g)->sql(key,"""
          insert into ouf_onboarding.csv_comparison_group(practice_id,revision,group_no,items_hash,body)
          values(:p,:r,:n,:h,:body)
          """).param("n",n).param("h",g.get("itemsHash").asText()).param("body",canonical(g)).update());
      sql(key,"update ouf_onboarding.csv_comparison set group_count=:n,groups_hash=:hash"+WHERE)
          .param("n",manifest.count()).param("hash",manifest.hash()).update();
    });
  }

  record Entry(Key key,CsvComparisonProtocol job,long version,UUID fence,Instant lease,Instant due) {
    boolean busy(Instant now) { return lease!=null && now.isBefore(lease); }
  }

  private static Instant instant(ResultSet rs,String key) throws SQLException {
    var ts=rs.getTimestamp(key);
    return ts==null?null:ts.toInstant();
  }

  Entry read(Key key,boolean lock) {
    return sql(key,"select * from ouf_onboarding.csv_comparison"+WHERE+(lock?" for update":""))
        .query((r,i)->{
          var start=parseFile(r.getString("opening"));
          require(hash(start).equals(r.getString("opening_hash")) && key.equals(Key.of(start)),"CSV_DRIFT");
          var manifest=new CsvComparison.Manifest(r.getInt("group_count"),r.getString("groups_hash"),
              parseFile(r.getString("row_counts")));
          var job=new CsvComparisonProtocol(start,manifest,parseFile(r.getString("checkpoint")));
          return new Entry(key,job,r.getLong("version"),r.getObject("fence",UUID.class),
              instant(r,"lease_until"),instant(r,"due_at"));
        }).single();
  }

  void write(Entry e,Instant due,UUID fence,Instant lease) {
    require(sql(e.key(),"""
        update ouf_onboarding.csv_comparison set checkpoint=:log,version=version+1,due_at=:due,
          fence=:fence,lease_until=:lease
        """+WHERE+" and version=:v").param("v",e.version()).param("log",canonical(e.job().log))
        .param("due",due==null?null:Timestamp.from(due),Types.TIMESTAMP)
        .param("fence",fence,Types.OTHER)
        .param("lease",lease==null?null:Timestamp.from(lease),Types.TIMESTAMP).update()==1,"CSV_DRIFT");
  }

  /** Serialize admission per tenant and bound the simultaneous load on the comparison dependency. */
  boolean admit(Entry e,Instant now) {
    if(!db.sql("select pg_try_advisory_xact_lock(hashtextextended('csv-comparison/udp',110))")
        .query(Boolean.class).single()) return false;
    return db.sql("""
        select count(*)<8 and count(*) filter(where tenant_id=:tenant)<2
          and count(*) filter(where tenant_id=:tenant and source_id=:source)=0
        from ouf_onboarding.csv_comparison where lease_until>:now
        """).param("tenant",e.job().start.get("tenant").asText()).param("source",e.job().start.get("sourceId").asText())
        .param("now",Timestamp.from(now)).query(Boolean.class).single();
  }

  boolean owned(Key key,UUID token,Instant now) {
    return sql(key,"select count(*)=1 from ouf_onboarding.csv_comparison"+WHERE+" and fence=:token and lease_until>:now")
        .param("token",token).param("now",Timestamp.from(now)).query(Boolean.class).single();
  }

  List<Key> due(Instant now) {
    return db.sql("""
        select practice_id,revision from ouf_onboarding.csv_comparison c where due_at<=:now
          and not exists(select from ouf_onboarding.csv_comparison busy where busy.tenant_id=c.tenant_id
            and busy.source_id=c.source_id and busy.lease_until>:now)
        order by due_at,practice_id,revision limit 8
        """).param("now",Timestamp.from(now)).query((r,i)->new Key(r.getObject(1,UUID.class),r.getInt(2))).list();
  }

  ObjectNode group(Key key,int n) {
    return sql(key,"select body,items_hash from ouf_onboarding.csv_comparison_group"+WHERE+" and group_no=:n")
        .param("n",n).query((r,i)->{
          var g=parseFile(r.getString(1));
          require(g.get("groupNo").intValue()==n && g.get("itemsHash").asText().equals(r.getString(2)),"CSV_GROUP_CONFLICT");
          return g;
        }).single();
  }

  /** Only following explicit UDP evidence of incomplete reception after finish. Frozen input is untouched. */
  void resetReceipts(Key key) {
    sql(key,"update ouf_onboarding.csv_comparison_group set received=false"+WHERE+" and received").update();
  }

  /** Verify every pair, including previously received ones, in one round trip per page. */
  void acknowledge(Entry entry,JsonNode pairs) {
    var key=entry.key();
    var log=entry.job().log;
    var n=log.remove("accepted");
    int count=sql(key,"""
        with pairs as (
          select (pair->>'groupNo')::int as num,pair->>'itemsHash' as digest
          from jsonb_array_elements(cast(:pairs as jsonb)) pair
        ), checked as (
          select g.group_no from ouf_onboarding.csv_comparison_group g join pairs
            on g.group_no=pairs.num and g.items_hash=pairs.digest
          where g.practice_id=:p and g.revision=:r
        ), marked as (
          update ouf_onboarding.csv_comparison_group set received=true
          where practice_id=:p and revision=:r and not received
            and (group_no in (select group_no from checked) or group_no=:sent)
            and (select count(*) from checked)=:expected
        )
        select count(*) from checked
        """).param("pairs",canonical(pairs)).param("expected",pairs.size()).param("sent",n==null?0:n.intValue())
        .query(Integer.class).single();
    require(count==pairs.size(),"CSV_GROUP_CONFLICT");
    if("missing".equals(entry.job().op())) {
      int missing=sql(key,"select group_no from ouf_onboarding.csv_comparison_group"+WHERE+
          " and not received order by group_no limit 1").query(Integer.class).optional().orElse(0);
      log.put("number",missing).put("op",missing==0?"finish":"group");
    }
  }
}
