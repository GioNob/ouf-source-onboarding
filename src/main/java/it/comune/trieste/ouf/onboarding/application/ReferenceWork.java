package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingV1.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.fields;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.id;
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

  static ArrayNode exhausted(JdbcClient db,Card card) {
    var items=JSON.createArrayNode();
    db.sql("""
        select operation,version from ouf_onboarding.csv_reference_work
        where practice_id=:p and state='PAUSED_EXHAUSTED'
        union all
        select d.decision_ref::text,q.budget_version from ouf_onboarding.csv_reference_delivery q
        join ouf_onboarding.csv_reference_decision d using(decision_ref)
        where d.practice_id=:p and q.budget_state='PAUSED_EXHAUSTED' and d.binding::jsonb->>'configurationHash'=:cfg
        """).param("p",card.id()).param("cfg",card.config()).query((r,i)->items.addObject()
        .put("operation",r.getString(1)).put("version",r.getLong(2)).put("revision",card.revision())).list();
    return items;
  }

  void renew(CsvHuman.Reviewer human,ObjectNode grant) {
    human.active();
    require(card.revision()==grant.path("revision").intValue(),CONFLICT);
    int changed=db.sql("""
        with previous as (
          select * from ouf_onboarding.csv_reference_work where practice_id=:p and operation=:o
            and version=:v and state='PAUSED_EXHAUSTED' and fence is null for update
        ), history as (
          insert into ouf_onboarding.csv_reference_budget
            (scope,version,actor_hash,reason,decision_ref,attempts,began,granted_attempts,granted_seconds)
          select concat(practice_id,'/',operation),version,:actor,:reason,:ref,attempts,began,:n,:seconds from previous
          returning scope
        )
        update ouf_onboarding.csv_reference_work w set state='WAITING',version=version+1,attempts=0,
          max_attempts=:n,max_seconds=:seconds,began=clock_timestamp(),due=clock_timestamp()
        from history where concat(w.practice_id,'/',w.operation)=history.scope
        """).param("p",card.id()).param("o",operation).param("v",grant.path("version").longValue())
        .param("actor",hash(ReferenceDelivery.proof(human.actor()))).param("reason",grant.path("reason").asText())
        .param("ref",id(grant.path("decisionRef").asText())).param("n",grant.path("attempts").asInt())
        .param("seconds",grant.path("seconds").asInt()).update();
    require(changed==1,CONFLICT);
  }

  private static final String VALID="""
      practice_id=:p and operation=:o and fence=:f and due>clock_timestamp() and
      began+max_seconds*interval '1 second'>clock_timestamp()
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
    db.sql("""
        update ouf_onboarding.csv_reference_work set state='PAUSED_EXHAUSTED',fence=null,due=null
        where practice_id=? and operation=? and state in ('RUNNING','WAITING')
          and (began+max_seconds*interval '1 second'<=clock_timestamp()
            or attempts>=max_attempts and due<=clock_timestamp())
        """).param(card.id()).param(operation).update();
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
          attempts=case when w.state='DONE' then 1 else w.attempts+1 end,
          due=excluded.due,fence=excluded.fence
        where w.state='DONE' or w.state in ('WAITING','RUNNING') and w.due<=clock_timestamp()
          and w.attempts<w.max_attempts and w.began+w.max_seconds*interval '1 second'>clock_timestamp()
        returning attempts
        """).param("t",card.tenant()).param("s",card.source()).query(Integer.class).optional().orElse(0);
    if(attempts==0) {
      boolean paused=db.sql("""
          select exists(select from ouf_onboarding.csv_reference_work where practice_id=? and operation=?
            and state in ('PAUSED_EXHAUSTED','BLOCKED'))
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

  static long backoff(int attempts) {
    return attempts<=4?RowRetry.seconds(attempts-1):900+java.util.concurrent.ThreadLocalRandom.current().nextLong(181);
  }

  long failed(RuntimeException failure) {
    long minimum=failure instanceof RowCsvTermCommands.Refusal r
        ? r.delay==null?0:Math.max(1,r.delay.toSeconds()):CsvHuman.retry(failure);
    if(minimum==0) {
      // Invalid input or a changed choice ends this attempt. Never automatically replay it.
      sql("update ouf_onboarding.csv_reference_work set state='DONE',due=null,fence=null where "+VALID).update();
      return 0;
    }
    long delay=Math.max(minimum,backoff(attempts));
    sql("""
        update ouf_onboarding.csv_reference_work set dependency=:dep,fence=null,
          state=case when attempts>=max_attempts or clock_timestamp()+:delay*interval '1 second'>=began+max_seconds*interval '1 second'
            then 'PAUSED_EXHAUSTED' else 'WAITING' end,
          due=case when attempts<max_attempts and clock_timestamp()+:delay*interval '1 second'<began+max_seconds*interval '1 second'
            then clock_timestamp()+:delay*interval '1 second' end
        where
        """+VALID).param("dep",dependency).param("delay",delay).update();
    return delay;
  }
}
