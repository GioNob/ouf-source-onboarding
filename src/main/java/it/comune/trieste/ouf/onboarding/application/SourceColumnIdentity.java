package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** ouf.source-column-identity.v1. Only schema names cross this boundary. */
final class SourceColumnIdentity {
  record Column(String field,int ordinal,UUID ref,UUID possible) {}
  private record Version(UUID id,UUID base,List<String> fields) {}

  static List<Column> plan(List<String> fields,Map<String,UUID> base,Map<String,UUID> history) {
    var out=new ArrayList<Column>();
    for(String field:fields) {
      UUID ref=base.get(field);
      out.add(new Column(field,out.size(),ref==null?UUID.randomUUID():ref,ref==null?history.get(field):null));
    }
    return out;
  }

  static List<String> paths(SourceApiSchemaV2.Projection projection) {
    return projection.columns().stream().map(c->c.required("field").textValue()).toList();
  }

  private final JdbcClient db;
  private final TransactionTemplate tx;

  SourceColumnIdentity(JdbcClient db,TransactionTemplate tx) {
    this.db=db;
    this.tx=tx;
  }

  private boolean recorded(String tenant,String source,String kind,UUID id) {
    return db.sql("""
        select exists(select from ouf_onboarding.source_column_version
          where tenant_id=:t and source_id=:s and kind=:kind and version_ref=:v)
        """).param("t",tenant).param("s",source).param("kind",kind).param("v",id).query(Boolean.class).single();
  }

  // Also used on the first read of a pre-V119 practice. A separate lock namespace
  // avoids acquiring source/practice row locks in reverse order during lazy fill.
  private void register(String tenant,String source,String kind,UUID id,Runnable work) {
    if (recorded(tenant,source,kind,id)) return;
    tx.executeWithoutResult(status->{
      db.sql("select pg_advisory_xact_lock(hashtextextended(:s,119))")
          .param("s",source).query((r,i)->true).single();
      if (!recorded(tenant,source,kind,id)) work.run();
    });
  }

  void csv(String tenant,String source,UUID practice) {
    fill(tenant,source,"CSV",practice,"""
        select practice_id,base_practice,source_document::jsonb #> '{projection,header}'
        from ouf_onboarding.csv_practice where tenant_id=:t and source_id=:s and practice_id=:v
        """);
  }

  private static List<String> names(String json,boolean api) throws java.sql.SQLException {
    try {
      var names=new ArrayList<String>();
      for(JsonNode item:RowJson.JSON.readTree(json)) names.add((api?item.required("name"):item).textValue());
      return names;
    } catch (java.io.IOException invalid) {
      throw new java.sql.SQLException("SOURCE_COLUMN_SCHEMA");
    }
  }

  // READY snapshots form a sequence per registered pair. A rejected prepare
  // cannot claim a source, interrupt continuity or become a base.
  void api(String tenant,String source,UUID profile) {
    fill(tenant,source,"API",profile,"""
        select p.profile_id, (select q.profile_id from ouf_onboarding.api_unit_snapshot q
            where (q.tenant_id,q.source_id,q.binding_ref,q.collection)=(p.tenant_id,p.source_id,p.binding_ref,p.collection)
              and q.status='READY' and q.profile_version<p.profile_version
            order by q.profile_version desc limit 1), p.unit_profile->'columns'
        from ouf_onboarding.api_unit_snapshot p
        where p.tenant_id=:t and p.source_id=:s and p.profile_id=:v and p.status='READY'
        """);
  }

  // Follow only the authoritative predecessor chain, then assign oldest first.
  private void fill(String tenant,String source,String kind,UUID id,String sql) {
    register(tenant,source,kind,id,()->{
      var pending=new ArrayDeque<Version>();
      UUID cursor=id;
      do {
        var version=db.sql(sql).param("t",tenant).param("s",source).param("v",cursor)
            .query((r,i)->new Version(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                names(r.getString(3),"API".equals(kind)))).single();
        pending.push(version);
        cursor=version.base();
      } while(cursor!=null && !recorded(tenant,source,kind,cursor));
      while(!pending.isEmpty()) save(tenant,source,kind,pending.pop());
    });
  }

  void projection(String tenant,String source,UUID profile,SourceApiSchemaV2.Projection projection) {
    api(tenant,source,profile);
    register(tenant,source,"PATH",profile,()->{
      var previous=db.sql("""
          select q.profile_id from ouf_onboarding.api_unit_snapshot p join ouf_onboarding.api_unit_snapshot q
            using(tenant_id,source_id,binding_ref,collection)
          where p.profile_id=:v and q.status='READY' and q.profile_version<p.profile_version
          order by q.profile_version desc limit 1
          """).param("v",profile).query(UUID.class).optional();
      save(tenant,source,"PATH",new Version(profile,previous.orElse(null),paths(projection)));
    });
  }

  private static final String CSV_HISTORY="""
      with recursive ancestors(id,depth) as (
        select cast(:b as uuid),0
        union all
        select p.base_practice,a.depth+1 from ancestors a join ouf_onboarding.csv_practice p on p.practice_id=a.id
        where p.base_practice is not null and p.tenant_id=:t and p.source_id=:s
      )
      select distinct on (c.field) c.field,c.source_column_ref from ancestors a
        join ouf_onboarding.source_column_version c on c.version_ref=a.id
      where c.tenant_id=:t and c.source_id=:s and c.kind=:kind order by c.field,a.depth
      """;
  private static final String API_HISTORY="""
      select distinct on (c.field) c.field,c.source_column_ref from ouf_onboarding.source_column_version c
        join ouf_onboarding.api_unit_snapshot q on q.profile_id=c.version_ref
        join ouf_onboarding.api_unit_snapshot b on b.profile_id=:b and q.profile_version<=b.profile_version
      where c.tenant_id=:t and c.source_id=:s and c.kind=:kind order by c.field,q.profile_version desc
      """;

  private Map<String,UUID> references(String sql,Map<String,Object> args) {
    var refs=new HashMap<String,UUID>();
    db.sql(sql).params(args).query((org.springframework.jdbc.core.RowCallbackHandler)
        r->refs.put(r.getString(1),r.getObject(2,UUID.class)));
    return refs;
  }

  private void save(String tenant,String source,String kind,Version version) {
    Map<String,UUID> base=Map.of(),history=Map.of();
    if (version.base()!=null) {
      Map<String,Object> args=Map.of("t",tenant,"s",source,"kind",kind,"b",version.base());
      base=references("""
          select field,source_column_ref from ouf_onboarding.source_column_version
          where tenant_id=:t and source_id=:s and kind=:kind and version_ref=:b
          """,args);
      if (!base.keySet().containsAll(version.fields()))
        history=references("CSV".equals(kind)?CSV_HISTORY:API_HISTORY,args);
    }
    var rows=RowJson.JSON.createArrayNode();
    for(var column:plan(version.fields(),base,history)) {
      var row=rows.addObject().put("field",column.field()).put("ordinal",column.ordinal())
          .put("ref",column.ref().toString()).put("fresh",!base.containsKey(column.field()));
      if (column.possible()!=null) row.put("possible",column.possible().toString());
    }
    db.sql("""
        with input as (
          select * from jsonb_to_recordset(cast(:rows as jsonb))
            as x(field text,ordinal integer,ref uuid,fresh boolean,possible uuid)
        ), created as (
          insert into ouf_onboarding.source_column(tenant_id,source_id,kind,source_column_ref)
            select :t,:s,:kind,ref from input where fresh
        )
        insert into ouf_onboarding.source_column_version
          (tenant_id,source_id,kind,version_ref,ordinal,field,source_column_ref,possible_ref)
          select :t,:s,:kind,:v,ordinal,field,ref,possible from input
        """).param("t",tenant).param("s",source).param("kind",kind).param("v",version.id())
        .param("rows",rows.toString()).update();
  }
}
