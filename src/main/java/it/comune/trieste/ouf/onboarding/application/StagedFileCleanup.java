package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes the uploaded file of a finished CSV practice once UDP proves that it keeps the original (D-197).
 * The states are in V101. UDP is asked again right before every deletion: an answer is never reused.
 * A refusal, an outage or an unusable answer is a wait. Only equal hash and size allow the deletion.
 */
@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.csv-staging-cleanup-enabled","ouf.onboarding.row-control.enabled"},
    havingValue="true")
final class StagedFileCleanup {
  static final String CONTRACT="ouf.original-custody.v1";
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(StagedFileCleanup.class);

  // Nothing leaves these phases, and nothing removes a recorded incident except the ones that RowCsvExecution.maintain
  // examines again. A source that is only disabled is not here: it can be enabled again.
  private static final String SETTLED="""
      (x.phase in ('VISIBLE','BLOCKED') or x.incident is not null and x.incident<>'EXPIRED' and x.incident not in (:passing))
      """;

  private record Work(UUID practice,UUID fence,String state,int failures,String source,String ref,String hash,long bytes,UUID run) {}

  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowControlGateway channel;
  private final ManagedFileStagingStore storage;
  private final String tenant;
  private final Duration after;
  private final AtomicBoolean working=new AtomicBoolean();

  StagedFileCleanup(JdbcClient db,TransactionTemplate tx,RowControlGateway channel,ManagedFileStagingStore storage,
      @Value("${ouf.onboarding.row-model.workload-tenant:}") String tenant,
      @Value("${ouf.onboarding.row-model.csv-staging-cleanup-after:PT24H}") Duration after) {
    if(after.isNegative()) throw new IllegalArgumentException("ouf.onboarding.row-model.csv-staging-cleanup-after");
    this.db=db;
    this.tx=tx;
    this.channel=channel;
    this.storage=storage;
    this.tenant=tenant;
    this.after=after;
  }

  @Scheduled(fixedDelay=60000,initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void poll() {
    if(tenant.isBlank() || !working.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try {
        enroll();
        for(int n=0;n<50 && step();n++);
      } catch(RuntimeException unavailable) {
        LOG.warn("CSV_STAGING_CLEANUP_DELAYED cause={}",unavailable.getClass().getSimpleName());
      } finally { working.set(false); }
    });
  }

  /** Without an authorized run UDP never received an original: those files stay out of this cycle. */
  void enroll() {
    db.sql("""
        insert into ouf_onboarding.csv_staging_cleanup(practice_id)
        select x.practice_id from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        where p.tenant_id=:t and x.ingestion_run_id is not null and %s
          and not exists(select from ouf_onboarding.csv_staging_cleanup c where c.practice_id=x.practice_id)
        on conflict do nothing
        """.formatted(SETTLED)).param("t",tenant).param("passing",RowCsvExecution.PASSING).update();
  }

  /** One step of one practice. False when none is due, or when a neighbour failed: the next practice would meet it too. */
  boolean step() {
    var claimed=claim();
    if(claimed.isEmpty()) return false;
    var w=claimed.get();
    try {
      advance(w);
      return true;
    } catch(RuntimeException failure) {
      String reason=RowRetry.reason(failure);
      postpone(w,false,reason,RowRetry.seconds(w.failures,failure));
      LOG.warn("CSV_STAGING_CLEANUP_WAITING state={} reason={}",w.state,reason);
      return false;
    }
  }

  private Optional<Work> claim() {
    return db.sql("""
        with due as (
          select c.practice_id from ouf_onboarding.csv_staging_cleanup c join ouf_onboarding.csv_practice p using(practice_id)
          where p.tenant_id=:t and c.state<>'DELETED' and c.next_at<=clock_timestamp()
            and (c.lease_until is null or c.lease_until<=clock_timestamp())
          order by c.next_at,c.practice_id limit 1 for update of c skip locked
        )
        update ouf_onboarding.csv_staging_cleanup c set fence=gen_random_uuid(),lease_until=clock_timestamp()+interval '90 seconds'
        from due join ouf_onboarding.csv_practice p using(practice_id) join ouf_onboarding.csv_execution x using(practice_id)
          join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id
        where c.practice_id=due.practice_id
        returning c.practice_id,c.fence,c.state,c.failures,p.source_id,p.staging_ref,a.content_hash,a.size_bytes,x.ingestion_run_id
        """).param("t",tenant).query((r,i)->new Work(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),r.getInt(4),
            r.getString(5),r.getString(6),r.getString(7),r.getLong(8),r.getObject(9,UUID.class))).optional();
  }

  private void advance(Work w) {
    String obstacle=needed(w)?"NEEDED":custody(w);
    if(obstacle!=null) {
      // What was true before is not true now: the safety time starts again. A deletion already started only waits.
      postpone(w,true,obstacle,pause(w.failures));
      if("MISMATCH".equals(obstacle)) LOG.warn("CSV_STAGING_CLEANUP_MISMATCH practice={}",w.practice);
      return;
    }
    if("WAITING".equals(w.state)) {
      db.sql("""
          update ouf_onboarding.csv_staging_cleanup set state='CONFIRMED',delete_after=clock_timestamp()+make_interval(secs=>:after),
            next_at=clock_timestamp()+make_interval(secs=>:after),failures=0,waiting_reason=null,fence=null,lease_until=null
          where practice_id=:p and fence=:f and lease_until>clock_timestamp()
          """).param("after",after.toSeconds()).param("p",w.practice).param("f",w.fence).update();
      return;
    }
    if(!Boolean.TRUE.equals(tx.execute(status->started(w)))) return; // Another instance has it, or somebody needs the file.
    storage.delete(w.ref);
    db.sql("""
        update ouf_onboarding.csv_staging_cleanup set state='DELETED',deleted_at=clock_timestamp(),failures=0,waiting_reason=null,
          fence=null,lease_until=null where practice_id=:p and fence=:f and state='DELETING'
        """).param("p",w.practice).param("f",w.fence).update();
  }

  // Committed before the deletion, also when it is repeated. The lock is the one of whoever starts to use a file.
  private boolean started(Work w) {
    db.sql("""
        select asset_id from ouf_onboarding.managed_file_asset
        where asset_id=(select asset_id from ouf_onboarding.csv_practice where practice_id=:p) for update
        """).param("p",w.practice).query(UUID.class).single();
    if(needed(w)) return false; // The lease expires and the next step says why.
    return db.sql("""
        update ouf_onboarding.csv_staging_cleanup set state='DELETING',lease_until=clock_timestamp()+interval '90 seconds'
        where practice_id=:p and fence=:f and lease_until>clock_timestamp()
        """).param("p",w.practice).param("f",w.fence).update()==1;
  }

  /** Anybody who can still ask for these bytes: this practice, another upload of the same object, a reading, a revision. */
  private boolean needed(Work w) {
    return db.sql("""
        select not exists(
          select from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
          where x.practice_id=:p and %s
            and not exists(select from ouf_onboarding.row_lot_outcome o
              where x.phase='VISIBLE' and o.receipt_id=x.receipt_id
                and (jsonb_path_exists(o.artifact::jsonb,'$.anomalies[*] ? (@.count > 0)')
                  or (o.artifact::jsonb#>>'{pendingSummary,occurrences}')::bigint>0)
                and not exists(select from ouf_onboarding.csv_anomaly_review a
                  where a.practice_id=x.practice_id and a.challenge_id=x.challenge_id and a.receipt_id=x.receipt_id))
            and not exists(select from ouf_onboarding.managed_file_asset o
              where o.staging_ref=p.staging_ref and o.asset_id<>p.asset_id)
            and not exists(select from ouf_onboarding.file_profile_job j
              where j.asset_id=p.asset_id and j.state not in ('SUCCEEDED','CANCELLED'))
            and not exists(select from ouf_onboarding.onboarding_version v
              where v.onboarding_version_id<>x.practice_id and v.state in ('DRAFT','IN_REVIEW','APPROVED','ACTIVE')
                and v.configuration#>>'{extractionProfile,runtime,stagingRef}'=p.staging_ref))
        """.formatted(SETTLED)).param("p",w.practice).param("passing",RowCsvExecution.PASSING).query(Boolean.class).single();
  }

  /** Null when UDP keeps exactly this file now, otherwise the reason to wait. */
  private String custody(Work w) {
    var question=JSON.createObjectNode().put("contract",CONTRACT).put("sourceId",w.source).put("ingestionRunId",w.run.toString());
    var answer=channel.csvCall(tenant,w.source,"ONBOARDING","UDP",RowControlGateway.CUSTODY,question.deepCopy(),()->held(w));
    String state=answer.path("state").textValue();
    var originals=answer.path("originals");
    boolean valid=answer.size()==5 && originals.isArray() && Set.of("SAFE","PENDING").contains(String.valueOf(state));
    for(var fields=question.fields();valid && fields.hasNext();) {
      var field=fields.next();
      valid=field.getValue().equals(answer.get(field.getKey()));
    }
    for(var part:originals) valid&=part.size()==3 && part.path("part").isIntegralNumber()
        && part.path("contentHash").isTextual() && part.path("bytes").isIntegralNumber();
    if(!valid || "SAFE".equals(state) && originals.isEmpty()) throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null);
    if("PENDING".equals(state)) return "PENDING";
    return originals.size()==1 && same(originals.get(0),w)?null:"MISMATCH";
  }

  private static boolean same(JsonNode part,Work w) {
    return part.get("part").longValue()==1 && part.get("contentHash").textValue().equals(w.hash)
        && part.get("bytes").canConvertToLong() && part.get("bytes").longValue()==w.bytes;
  }

  private boolean held(Work w) {
    return db.sql("""
        select exists(select from ouf_onboarding.csv_staging_cleanup where practice_id=:p and fence=:f and lease_until>clock_timestamp())
        """).param("p",w.practice).param("f",w.fence).query(Boolean.class).single();
  }

  /** The state is the one in the table: this step may have started the deletion before it failed. */
  private void postpone(Work w,boolean again,String reason,long seconds) {
    db.sql("""
        update ouf_onboarding.csv_staging_cleanup set state=case when :again and state='CONFIRMED' then 'WAITING' else state end,
          delete_after=case when :again and state='CONFIRMED' then null else delete_after end,
          waiting_reason=:reason,failures=least(1000,failures+1),next_at=clock_timestamp()+make_interval(secs=>:wait),
          fence=null,lease_until=null
        where practice_id=:p and fence=:f and state<>'DELETED'
        """).param("again",again).param("reason",reason).param("wait",seconds).param("p",w.practice).param("f",w.fence).update();
  }

  // A valid answer that is not positive may never change, for instance for a lot delivered one element at a time.
  // From 5 minutes to a day, so that old practices cost a few questions a day.
  static long pause(int failures) { return Math.min(900,300L<<Math.min(failures,9)); }
}
