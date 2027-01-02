package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import java.util.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingV1.*;
import it.comune.trieste.ouf.onboarding.application.ReferenceReview.Card;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A lease, never a transaction spanning an owner call. Retries need a fresh HUMAN request. */
final class ReferenceWork {
  private final JdbcClient db;
  private final Card card;
  private final String operation;
  private final UUID fence=UUID.randomUUID();
  private int attempts;
  private String began;
  private String checkpoint;
  private long generation;
  private long started;
  private Runnable session=()->{};
  String dependency="ONBOARDING";

  ReferenceWork(JdbcClient db,Card card,String operation) {
    this.db=db;
    this.card=card;
    this.operation=operation;
  }

  private static final String VALID="""
      practice_id=:p and operation=:o and fence=:f and due>clock_timestamp()
      """;

  private JdbcClient.StatementSpec sql(String sql) {
    return db.sql(sql).param("p",card.id()).param("o",operation).param("f",fence);
  }

  UUID fence() { return fence; }

  void session(Runnable active) { session=active; }

  // Leave room inside the 90 s lease for the last owner call (up to 40 s) and the checkpoint.
  boolean yieldDue() { return System.nanoTime()-started>=java.time.Duration.ofSeconds(20).toNanos(); }

  void check() {
    session.run();
    boolean current=sql("""
        select due>clock_timestamp() from ouf_onboarding.csv_reference_work
        where practice_id=:p and operation=:o and fence=:f
        and exists(select from ouf_onboarding.onboarding_version v where v.onboarding_version_id=:p
          and v.lock_version=:v and v.state in ('ACTIVE','DRAFT'))
        and not exists(select from ouf_authorization.row_iam_revocation r
          where r.tenant_id=:t and r.source_id=:s and r.closes)
        """).param("v",card.version()).param("t",card.tenant()).param("s",card.source())
        .query(Boolean.class).optional().orElseThrow(()->new IllegalArgumentException(CONFLICT));
    if("DISCOVER".equals(operation) && !current) throw new MorePages();
    require(current,CONFLICT);
  }

  void reserve() {
    started=System.nanoTime();
    attempts=sql("""
        insert into ouf_onboarding.csv_reference_work as w
          (practice_id,tenant_id,source_id,operation,state,attempts,due,fence)
        select :p,:t,:s,:o,'RUNNING',1,clock_timestamp()+interval '90 seconds',:f
        where pg_try_advisory_xact_lock(hashtextextended(:t,173))
          and not exists(select from ouf_onboarding.csv_reference_work busy
            where busy.tenant_id=:t and busy.source_id=:s and busy.state='RUNNING' and busy.due>clock_timestamp())
          and (select count(*) from ouf_onboarding.csv_reference_work busy
            where busy.tenant_id=:t and busy.state='RUNNING' and busy.due>clock_timestamp())<2
        on conflict(practice_id,operation) do update set state='RUNNING',version=w.version+1,
          began=case when w.state='DONE' then excluded.began else w.began end,
          attempts=case when w.state='DONE' then 1
            when w.state='WAITING' and w.dependency is null then w.attempts
            else least(w.attempts::bigint+1,2147483647) end,
          due=excluded.due,fence=excluded.fence,pending_rules='{}',review_until=null,
          dependency=case when w.state<>'DONE' then w.dependency end
        where w.state='DONE' or w.state in ('WAITING','RUNNING') and w.due<=clock_timestamp()
          and (w.operation<>'DISCOVER' or w.began+interval '24 hours'>clock_timestamp()
            and (w.attempts<128 or w.state='WAITING' and w.dependency is null))
        returning attempts,extract(epoch from began)::text
        """).param("t",card.tenant()).param("s",card.source()).query((r,i)->{
          began=r.getString(2);
          return r.getInt(1);
        }).optional().orElse(0);
    if(attempts==0) {
      boolean paused=db.sql("""
          select exists(select from ouf_onboarding.csv_reference_work where practice_id=? and operation=?
            and (state='BLOCKED' or operation='DISCOVER' and state in ('WAITING','RUNNING')
              and due<=clock_timestamp() and (attempts>=128 and (dependency is not null or state='RUNNING')
                or began+interval '24 hours'<=clock_timestamp())))
          """).param(card.id()).param(operation).query(Boolean.class).single();
      if(paused) throw new IllegalArgumentException(CONFLICT);
      int wait=db.sql("""
          select coalesce(greatest(1,ceil(extract(epoch from due-clock_timestamp())))::int,0)
          from ouf_onboarding.csv_reference_work where practice_id=? and operation=? and due is not null
          """).param(card.id()).param(operation).query(Integer.class).optional().orElse(0);
      throw new RowDelivery.Transient(Math.max(wait,5),503);
    }
  }

  String scope(long generation,String owner,String snapshot) {
    this.generation=generation;
    checkpoint=hash(JSON.createArrayNode().add("DISCOVER").add(card.id().toString()).add(card.version())
        .add(card.revision()).add(card.config()).add(owner).add(snapshot).add(generation).add(began));
    return checkpoint;
  }

  List<ObjectNode> load(String scope) {
    return db.sql("""
        select page from ouf_onboarding.csv_reference_scan
        where scope=? and expires_at>clock_timestamp() order by position
        """).param(scope).query(String.class).list().stream().map(RowJson::parseFile).toList();
  }

  // Position -1 is the next step. Append the completed choice and advance together, under the same fence.
  void save(String scope,ObjectNode step,ObjectNode choice) {
    session.run();
    int rows=sql("""
        with lease as (select began from ouf_onboarding.csv_reference_work where
        """+VALID+"""
          and began+interval '24 hours'>clock_timestamp() for update)
        insert into ouf_onboarding.csv_reference_scan(scope,position,page,expires_at)
        select :scope,entry.pos,entry.body,lease.began+interval '24 hours' from lease
        cross join (values (-1,:step),(:pos,cast(:choice as text))) as entry(pos,body)
        where entry.body is not null
        on conflict(scope,position) do update set page=excluded.page,expires_at=excluded.expires_at
        """).param("scope",scope).param("step",canonical(step)).param("pos",step.required("count").intValue())
        .param("choice",choice==null?null:canonical(choice),java.sql.Types.VARCHAR).update();
    if(rows==0) throw new MorePages();
    require(rows==(choice==null?1:2),CONFLICT);
  }

  void done() {
    require(sql("update ouf_onboarding.csv_reference_work set state='DONE',dependency=null,due=null,fence=null where "+VALID)
        .update()==1,CONFLICT);
  }

  // The snapshot cannot outlive the options issued during this discovery.
  void discovered(Set<UUID> rules,java.time.OffsetDateTime until) {
    require("DISCOVER".equals(operation),CONFLICT);
    session.run();
    boolean published=sql("""
        with finished as (
          update ouf_onboarding.csv_reference_work set state='DONE',dependency=null,due=null,fence=null,
          review_version=:v,review_revision=:revision,review_until=:until,
          pending_rules=cast(string_to_array(:rules,',') as uuid[])
          where
        """+VALID+"""
            and began+interval '24 hours'>clock_timestamp()
            and exists(select from ouf_onboarding.onboarding_version v where v.onboarding_version_id=:p
              and v.lock_version=:v and v.state in ('ACTIVE','DRAFT'))
            and not exists(select from ouf_authorization.row_iam_revocation r
              where r.tenant_id=:t and r.source_id=:s and r.closes)
            and not exists(select from ouf_onboarding.csv_reference_dependency
              where practice_id=:p and revision=:revision and generation>:generation)
          returning practice_id
        ), examined as (
          update ouf_onboarding.csv_reference_dependency d set examined=d.generation from finished f
          where d.practice_id=f.practice_id and d.revision=:revision and d.generation<=:generation
            and d.examined<d.generation
        ), cleared as (
          delete from ouf_onboarding.csv_reference_scan where scope=:scope and exists(select from finished)
        ) select exists(select from finished)
        """).param("v",card.version()).param("revision",card.revision()).param("generation",generation).param("scope",checkpoint)
        .param("t",card.tenant()).param("s",card.source())
        .param("until",until,java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
        .param("rules",String.join(",",rules.stream().map(UUID::toString).toList())).query(Boolean.class).single();
    if(!published) throw new MorePages();
  }

  static long backoff(int attempts) {
    return attempts<=4?RowRetry.seconds(attempts-1):900+java.util.concurrent.ThreadLocalRandom.current().nextLong(181);
  }

  static final class MorePages extends RuntimeException {}

  long failed(RuntimeException failure) {
    if("DISCOVER".equals(operation) && failure instanceof SecurityException) {
      try { session.run(); }
      catch(SecurityException expired) {
        // The next authenticated request may continue. Never extend the previous delegation.
        pause();
        return 0;
      }
    }
    if(failure instanceof MorePages) {
      // A completed block is progress. It must not count as a dependency failure.
      if("DISCOVER".equals(operation)) pause();
      else done();
      return 5;
    }
    long minimum=failure instanceof RowCsvTermCommands.Refusal r
        ? r.delay==null?0:Math.max(1,r.delay.toSeconds()):CsvHuman.retry(failure);
    if(minimum==0) {
      // Invalid input or a changed choice ends this attempt. Never automatically replay it.
      sql("update ouf_onboarding.csv_reference_work set state='DONE',dependency='REJECTED',due=null,fence=null where "+VALID).update();
      return 0;
    }
    long delay=Math.max(minimum,backoff(attempts));
    if(failure instanceof RowDelivery.Transient wait) delay=Math.max(delay,wait.retryAfter);
    sql("""
        update ouf_onboarding.csv_reference_work set dependency=:dep,fence=null,
          state='WAITING',due=clock_timestamp()+:delay*interval '1 second'
        where
        """+VALID).param("dep",dependency).param("delay",delay).update();
    return delay;
  }

  private void pause() {
    sql("""
        update ouf_onboarding.csv_reference_work set state='WAITING',dependency=null,fence=null,
          due=clock_timestamp()+interval '5 seconds' where
        """+VALID).update();
  }
}
