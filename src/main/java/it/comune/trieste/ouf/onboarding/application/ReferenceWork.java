package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import java.util.*;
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

  void check() {
    require(sql("select exists(select from ouf_onboarding.csv_reference_work where "+VALID+"""
        and exists(select from ouf_onboarding.onboarding_version v where v.onboarding_version_id=:p
          and v.lock_version=:v and v.state in ('ACTIVE','DRAFT'))
        and not exists(select from ouf_authorization.row_iam_revocation r
          where r.tenant_id=:t and r.source_id=:s and r.closes))
        """).param("v",card.version()).param("t",card.tenant()).param("s",card.source())
        .query(Boolean.class).single(),CONFLICT);
  }

  void reserve() {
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
          attempts=case when w.state='DONE' then 1 else least(w.attempts::bigint+1,2147483647) end,
          due=excluded.due,fence=excluded.fence,pending_rules='{}',review_until=null
        where w.state='DONE' or w.state in ('WAITING','RUNNING') and w.due<=clock_timestamp()
        returning attempts
        """).param("t",card.tenant()).param("s",card.source()).query(Integer.class).optional().orElse(0);
    if(attempts==0) {
      boolean paused=db.sql("""
          select exists(select from ouf_onboarding.csv_reference_work where practice_id=? and operation=?
            and state='BLOCKED')
          """).param(card.id()).param(operation).query(Boolean.class).single();
      if(paused) throw new IllegalArgumentException(CONFLICT);
      int wait=db.sql("""
          select coalesce(greatest(1,ceil(extract(epoch from due-clock_timestamp())))::int,0)
          from ouf_onboarding.csv_reference_work where practice_id=? and operation=? and due is not null
          """).param(card.id()).param(operation).query(Integer.class).optional().orElse(0);
      throw new RowDelivery.Transient(Math.max(wait,5),503);
    }
  }

  void done() {
    require(sql("update ouf_onboarding.csv_reference_work set state='DONE',dependency=null,due=null,fence=null where "+VALID)
        .update()==1,CONFLICT);
  }

  // The snapshot cannot outlive the options issued during this discovery.
  void discovered(Set<UUID> rules,java.time.OffsetDateTime until) {
    require("DISCOVER".equals(operation),CONFLICT);
    require(sql("""
        update ouf_onboarding.csv_reference_work set state='DONE',dependency=null,due=null,fence=null,
          review_version=:v,review_revision=:revision,review_until=:until,
          pending_rules=cast(string_to_array(:rules,',') as uuid[])
        where
        """+VALID).param("v",card.version()).param("revision",card.revision())
        .param("until",until,java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
        .param("rules",String.join(",",rules.stream().map(UUID::toString).toList())).update()==1,CONFLICT);
  }

  static long backoff(int attempts) {
    return attempts<=4?RowRetry.seconds(attempts-1):900+java.util.concurrent.ThreadLocalRandom.current().nextLong(181);
  }

  static final class MorePages extends RuntimeException {}

  long failed(RuntimeException failure) {
    if(failure instanceof MorePages) {
      // A completed block is progress. It must not count as a dependency failure.
      done();
      return 5;
    }
    long minimum=failure instanceof RowCsvTermCommands.Refusal r
        ? r.delay==null?0:Math.max(1,r.delay.toSeconds()):CsvHuman.retry(failure);
    if(minimum==0) {
      // Invalid input or a changed choice ends this attempt. Never automatically replay it.
      sql("update ouf_onboarding.csv_reference_work set state='DONE',due=null,fence=null where "+VALID).update();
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
}
