package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Poll-driven read recovery. Only admission and settlement hold a database lock. */
@Component
public class SourceApiRecovery {
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final AuthorizationPolicyRegistry policy;
  private static final String TABLE="ouf_onboarding.api_fetch_recovery";
  private static final String ID=" where incident_id=:id";
  // The transport permits at most a 60-second attempt, including the response body.
  private static final Duration MAX_CALL=Duration.ofSeconds(60);
  record Lease(UUID id,long generation,UUID fence,long dispatchUntil,boolean reader,DomainFailure failure) {}
  private static final String THIRD="csv-assessment-v3";
  private static final String CSV="csv-assessment-v1";
  static final String TYPED="csv-reader-assessment-v1", CATALOG="csv-reader-catalog-v1";

  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.csv-reader-proofs-v1:false}")
  private boolean typedEnabled;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.codelist-v2-enabled:false}")
  private boolean jointEnabled;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.codelist-v3-enabled:false}")
  private boolean thirdEnabled;

  private static boolean typed(String binding) {
    return TYPED.equals(binding) || CATALOG.equals(binding);
  }
  // A queued attempt includes the catalog read and the assessment, each bounded by MAX_CALL.
  private static Duration allowance(String binding) {
    return CSV.equals(binding) || TYPED.equals(binding) || THIRD.equals(binding)?MAX_CALL.multipliedBy(2):MAX_CALL;
  }

  // Reader assessments normally need a readiness probe. A committed selection already
  // has an automatic verification, including after a worker or process restart.
  private static final String COMMITTED="""
      exists(select 1 from ouf_onboarding.csv_revision cr
        where cr.practice_id::text=split_part(resource_key,':',1) and cr.revision::text=split_part(resource_key,':',2)
          and cr.meaning_offers is not null)
      """;

  private static final String POLICY="case when binding_ref in ('"+CSV+"','"+TYPED+"','"+THIRD+"') then "+
      COMMITTED+" else starts_with(binding_ref,'row-periodic:') end as continuous";

  private static boolean automatic(Map<String,Object> row) {
    String binding=(String)row.get("binding_ref");
    return CSV.equals(binding) || Boolean.TRUE.equals(row.get("continuous")) || binding.startsWith("row-model:") ||
        // Reservations and readings between services: nobody can answer for them, and the lot waits by itself.
        binding.startsWith("row-periodic:") || unattended(binding);
  }

  private static boolean codelist(String binding) {
    return binding.startsWith("codelist-v") || THIRD.equals(binding);
  }

  private static boolean probed(String binding) {
    return typed(binding) || codelist(binding);
  }

  // D-155: the next due read itself confirms recovery, as for a committed CSV revision. Only the owner's
  // refusal of one request ends that request. Every other answer, readable or not, is an outage of the service.
  private static boolean unattended(String binding) {
    return typed(binding) || THIRD.equals(binding) || binding.startsWith("codelist-v3:");
  }

  @FunctionalInterface
  interface Readiness {
    long check(String key,String cause);
  }

  // A probe is independent of the suspended command. No source or activation authority is replayed.
  // D-174: reserve the hour before I/O. Only the current probe may open one read.
  private static final String PROBE_FENCE=" and paused and generation=:g and fence=:f and last_code=:cause"+
      " and retry_at>clock_timestamp() and next_probe_at>clock_timestamp()";

  void probe(String tenant,String binding,Readiness ready) {
    if (!codelist(binding) || unattended(binding)) return;
    // A restart need not wait for a caller to rediscover an abandoned lease.
    tx.executeWithoutResult(status->db.sql("""
        select incident_id,generation from ouf_onboarding.api_fetch_recovery
        where tenant_id=:tenant and binding_ref=:binding and not paused
          and retry_at<=statement_timestamp()
          and (deadline<=statement_timestamp()+:seconds * interval '1 second' or attempts>=maximum_attempts)
          order by retry_at,incident_id limit 32 for update skip locked
        """)
        .param("tenant",tenant).param("binding",binding)
        .param("seconds",allowance(binding).toSeconds()).query().listOfRows()
        .forEach(row->pause((UUID)row.get("incident_id"),(long)row.get("generation"))));
    var due=db.sql("""
        with selected as (
          select incident_id from ouf_onboarding.api_fetch_recovery
          where tenant_id=:tenant and binding_ref=:binding and paused
            and (next_probe_at is null or next_probe_at<=statement_timestamp())
            and retry_at<=statement_timestamp()
            and last_code in ('SOURCE_UNAVAILABLE','SOURCE_RATE_LIMITED','SOURCE_OUTCOME_UNKNOWN')
          order by retry_at,incident_id limit 32 for update skip locked
        )
        update ouf_onboarding.api_fetch_recovery r set retry_at=statement_timestamp()+make_interval(secs=>:cadence),
          next_probe_at=statement_timestamp()+make_interval(secs=>:cadence),fence=:f
        from selected s where r.incident_id=s.incident_id returning r.incident_id,r.generation,r.fence,r.resource_key,r.last_code,r.ready_epoch
        """)
        .param("tenant",tenant).param("binding",binding).param("f",UUID.randomUUID())
        .param("cadence",binding.startsWith("codelist-v2:")?900:3600).query().listOfRows();
    for (var row:due) {
      String cause=(String)row.get("last_code");
      long epoch;
      try {
        epoch=ready.check((String)row.get("resource_key"),cause);
      } catch (SourceApiFetchPort.Failure failed) {
        // A probe may extend a wait or detect pressure. It cannot clear pressure on failure.
        db.sql("update "+TABLE+" set retry_at=greatest(retry_at,statement_timestamp()+:delay * interval '1 second'),"+
            "last_code=case when :stop or :code='SOURCE_RATE_LIMITED' then :code else last_code end"+
            ID+PROBE_FENCE)
            .param("cause",cause)
            .param("id",row.get("incident_id")).param("g",row.get("generation")).param("f",row.get("fence"))
            .param("stop",!failed.transientFailure()).param("code",failed.code()).param("delay",Objects.requireNonNullElse(failed.retryAfter(),Duration.ZERO).toSeconds())
            .update();
        continue;
      }
      if (epoch<=0 || epoch<=(long)row.get("ready_epoch")) continue;
      // One confirmation read per observed recovery. Exhausted sessions remain immutable.
      db.sql("update "+TABLE+" set generation=generation+1,started_at=statement_timestamp(),"+
        "deadline=statement_timestamp()+interval '24 hours',attempts=0,maximum_attempts=1,maximum_seconds=86400,ready_epoch=:epoch,"+
        "actor=null,reason='AUTOMATIC',decision_ref=null,paused=false,fence=null,retry_at=statement_timestamp()"+
        ID+PROBE_FENCE)
        .param("cause",cause)
        .param("epoch",epoch)
        .param("id",row.get("incident_id")).param("g",row.get("generation")).param("f",row.get("fence")).update();
    }
  }

  private static boolean ended(Map<String,Object> row,Instant now,Duration allowed) {
    boolean running=row.get("fence")!=null && now.isBefore(time(row,"retry_at"));
    return !running && ((boolean)row.get("paused") || !fits(now,time(row,"deadline"),allowed)
        || (int)row.get("attempts")>=(int)row.get("maximum_attempts"));
  }

  // Legacy windows seed the backoff with four attempts. Unattended reads track actual attempts and use the generation.
  private Map<String,Object> reopen(Map<String,Object> row) {
    var id=(UUID)row.get("incident_id");
    boolean fresh=unattended((String)row.get("binding_ref"));
    if (!fresh || !(boolean)row.get("paused")) pause(id,(long)row.get("generation"));
    return db.sql("update "+TABLE+" set generation=generation+1,started_at=clock_timestamp(),"+
        "deadline=clock_timestamp()+interval '24 hours',attempts=:prior,maximum_attempts=128,maximum_seconds=86400,"+
        "actor=null,reason='AUTOMATIC',decision_ref=null,paused=false,fence=null,retry_at=:retry"+ID+" returning *")
        .param("prior",fresh?0:4).param("id",id).param("retry",row.get("retry_at")).query().singleRow();
  }

  record Assessment(String tenant,UUID practice,int revision,Lease lease) {}

  // Called in the same transaction as the immutable revision. A replay must never create a new budget.
  Assessment enqueue(String tenant,UUID practice,int revision) {
    return new Assessment(tenant,practice,revision,reserve(queueAssessment(tenant,practice,revision)));
  }

  Assessment enqueueThird(String tenant,UUID practice,int revision) {
    return new Assessment(tenant,practice,revision,reserve(queueThird(tenant,practice,revision)));
  }

  Map<String,Object> queueThird(String tenant,UUID practice,int revision) {
    return insertAssessment(tenant,practice,revision,THIRD,true);
  }

  Map<String,Object> queueAssessment(String tenant,UUID practice,int revision) {
    boolean readers=db.sql("select exists(select from ouf_onboarding.csv_reader_proofs where practice_id=:p)")
        .param("p",practice).query(Boolean.class).single();
    return insertAssessment(tenant,practice,revision,readers?TYPED:CSV,readers);
  }

  private Map<String,Object> insertAssessment(String tenant,UUID practice,int revision,String binding,boolean readers) {
    return db.sql("insert into "+TABLE+"(tenant_id,binding_ref,resource_key,deadline,retry_at,last_code,reader_catalog) "+
        "values(:t,:b,:r,clock_timestamp()+interval '24 hours',clock_timestamp(),"+
        "case when :readers then 'SOURCE_OUTCOME_UNKNOWN' end,:readers) returning *,"+POLICY)
        .param("readers",readers).param("t",tenant).param("b",binding).param("r",practice+":"+revision).query().singleRow();
  }

  // Repeated catalog notifications and THS reads must never move a sleeping assessment forward.
  void refresh(String tenant,UUID practice,int revision,boolean readers,boolean third) {
    db.sql("insert into "+TABLE+"(tenant_id,binding_ref,resource_key,deadline,retry_at) "+
        "values(:t,:b,:r,clock_timestamp()+interval '24 hours',clock_timestamp()) on conflict do nothing")
        .param("t",tenant).param("b",third?THIRD:readers?TYPED:CSV).param("r",practice+":"+revision).update();
  }

  // A revision that still has to be verified: not answered, not replaced, its source still enabled.
  private static final String ACTIVE="""
      from ouf_onboarding.csv_practice p
      join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='DRAFT'
      join ouf_onboarding.source s on s.source_id=p.source_id and s.status<>'DISABLED'
      join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
      where p.tenant_id=:t
      """;
  private static final String UNANSWERED="""
      t.phase='VERIFYING' and not exists(select from ouf_onboarding.csv_receipt c
        where (c.practice_id,c.revision)=(p.practice_id,t.revision))
      """;

  private static final String OPEN=ACTIVE+" and "+UNANSWERED;

  boolean open(Assessment work) {
    // A catalog refresh can still be waiting on the last verified revision.
    return db.sql("select exists(select "+ACTIVE+" and p.practice_id=:p and t.revision=:r and (("+UNANSWERED+") or "+"""
        (t.phase in ('IN_REVIEW','PASS') and exists(select from ouf_onboarding.csv_revision r
          where r.practice_id=p.practice_id and r.revision=t.revision and r.meaning_offers is not null))))
        """).param("t",work.tenant())
        .param("p",work.practice()).param("r",work.revision()).query(Boolean.class).single();
  }

  record Waiting(String code,Instant since,Instant next) {}

  Optional<Waiting> waiting(String tenant,UUID practice,int revision) {
    return db.sql("select r.last_code,least(r.started_at,(select min(s.started_at) from ouf_onboarding.api_fetch_session s "+
        "where s.incident_id=r.incident_id)),greatest(r.retry_at,clock_timestamp()) from "+TABLE+" r "+
        "where r.tenant_id=:t and r.binding_ref in (:b) and r.resource_key=:r and r.last_code is not null")
        .param("t",tenant).param("b",List.of(CSV,TYPED,THIRD)).param("r",practice+":"+revision).query((r,n)->new Waiting(r.getString(1),
            r.getTimestamp(2).toInstant(),r.getTimestamp(3).toInstant())).optional();
  }

  Assessment nextAssessment(String tenant) {
    // The previous version forgot a verification at its first unexpected answer. Nothing else would resume it.
    db.sql("insert into "+TABLE+"(tenant_id,binding_ref,resource_key,deadline,retry_at) "+
        "select p.tenant_id,:b,p.practice_id||':'||t.revision,clock_timestamp()+interval '24 hours',clock_timestamp() "+OPEN+
        " and not exists(select from ouf_onboarding.csv_reader_proofs rp where rp.practice_id=p.practice_id) "+
        " and (p.codelist_selection::jsonb#>>'{extensions,0}' is distinct from 'ouf.codelist.v3' "+
        "or exists(select from ouf_onboarding.csv_codelist_revocation where practice_id=p.practice_id)) "+
        "and not exists(select from "+TABLE+" r where (r.tenant_id,r.binding_ref,r.resource_key)="+
        "(p.tenant_id,:b,p.practice_id||':'||t.revision)) on conflict do nothing").param("b",CSV).param("t",tenant).update();
    return tx.execute(status->{
      var rows=db.sql("select *,"+POLICY+" from "+TABLE+" where ((binding_ref=:b and (not paused or last_code is distinct from 'SOURCE_RESPONSE_INVALID' or "+COMMITTED+
          ")) or (:enabled and binding_ref=:typed) "+
          "or (:third and binding_ref=:v3 and (:enabled or not exists "+
          "(select from ouf_onboarding.csv_reader_proofs rp where rp.practice_id::text=split_part(resource_key,':',1))))) "+
          "and tenant_id=:t and retry_at<=clock_timestamp() "+
          "and (not exists(select from ouf_onboarding.csv_practice p where p.codelist_selection is not null and not (case when p.codelist_selection::jsonb#>>'{extensions,0}'='ouf.codelist.v3' then :third else :joint end) "+
          "and not exists(select from ouf_onboarding.csv_codelist_revocation where practice_id=p.practice_id) "+
          "and p.practice_id::text=split_part(resource_key,':',1))) "+
          "order by retry_at,incident_id limit 1 for update skip locked")
          .param("v3",THIRD).param("enabled",typedEnabled).param("joint",jointEnabled).param("third",thirdEnabled).param("typed",TYPED).param("b",CSV).param("t",tenant).query().listOfRows();
      if (rows.isEmpty()) return null;
      var row=rows.getFirst();
      var key=row.get("resource_key").toString().split(":");
      var lease=reserve(row);
      return lease.failure()==null ? new Assessment((String)row.get("tenant_id"),UUID.fromString(key[0]),Integer.parseInt(key[1]),lease):null;
    });
  }

  // A late refusal cannot retire the revision now being assessed by another worker.
  void requireCurrent(Lease lease) {
    if (db.sql("select incident_id from "+TABLE+ID+
        " and generation=:g and fence=:f and not paused and least(deadline,retry_at)>clock_timestamp() for update")
        .param("id",lease.id()).param("g",lease.generation()).param("f",lease.fence())
        .query(UUID.class).optional().isEmpty()) throw RowModelArchive.stale();
  }

  static final class MissedDispatch extends RuntimeException {}

  void missedDispatch(Lease lease) {
    tx.executeWithoutResult(status->finish(lease,null,null,true));
  }

  void beforeDispatch(Lease lease) {
    if (System.nanoTime()-lease.dispatchUntil()>=MAX_CALL.toNanos() ||
        db.sql("update "+TABLE+" set reader_catalog=false"+ID+" and fence=:f and generation=:g and not paused "+
            "and least(deadline,retry_at)>clock_timestamp()+interval '60 seconds'")
            .param("id",lease.id()).param("g",lease.generation()).param("f",lease.fence()).update()!=1) {
      if (lease.reader()) throw new MissedDispatch();
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
    }
  }

  // In the receipt transaction, retire even a sleeping or exhausted attempt.
  // An old worker may still return, but its fence can no longer settle any work.
  void received(String tenant,UUID practice,int revision) {
    var rows=db.sql("select incident_id,generation,paused from "+TABLE+
        " where tenant_id=:t and binding_ref in (:b) and resource_key=:r for update")
        .param("t",tenant).param("b",List.of(CSV,TYPED,THIRD)).param("r",practice+":"+revision).query().listOfRows();
    if (!rows.isEmpty()) retire(rows.getFirst());
  }

  // In the transaction that saves the new credential. The waits that the previous one caused end here, and no other.
  // A read still in flight was sent with the previous one: it loses its lease, so its answer can no longer write.
  void credentialChanged(String tenant,String binding) {
    db.sql("select incident_id,generation,paused,credential_rejected from "+TABLE+" where tenant_id=:t and binding_ref=:b"+
        " and (credential_rejected or fence is not null) order by incident_id for update")
        .param("t",tenant).param("b",binding).query().listOfRows().forEach(row->{
          if ((boolean)row.get("credential_rejected")) retire(row);
          else db.sql("update "+TABLE+" set fence=null,retry_at=clock_timestamp(),attempts=greatest(attempts-1,0)"+ID)
              .param("id",row.get("incident_id")).update();
        });
  }

  private void retire(Map<String,Object> row) {
    var id=(UUID)row.get("incident_id");
    if ((long)row.get("generation")>1 || (boolean)row.get("paused") || incidentOpen(id)) {
      archive(id,"RECOVERED");
      db.sql("update ouf_onboarding.api_fetch_incident set resolved_at=clock_timestamp()"+ID).param("id",id).update();
    }
    db.sql("delete from "+TABLE+ID).param("id",id).update();
  }

  void settle(Assessment work,boolean reconcile) {
    settle(work,null,reconcile?"SOURCE_RESPONSE_INVALID":null,reconcile);
  }

  // Settle only this fence. With a delay the verification goes on. Reconcile records one that ended without an answer.
  void settle(Assessment work,Duration retry,String code,boolean reconcile) {
    tx.executeWithoutResult(status->{
      var lease=work.lease();
      if (reconcile && db.sql("select incident_id from "+TABLE+ID+" and fence=:f for update")
          .param("id",lease.id()).param("f",lease.fence()).query(UUID.class).optional().isPresent())
        db.sql("insert into ouf_onboarding.csv_reconcile(practice_id,revision) values(:p,:r) on conflict do nothing")
            .param("p",work.practice()).param("r",work.revision()).update();
      finish(lease,code,retry,false);
    });
  }
  public record Budget(long expectedGeneration,UUID decisionRef,String reason,int maximumAttempts,int maximumSeconds) {}

  SourceApiRecovery(JdbcClient db,TransactionTemplate tx,AuthorizationPolicyRegistry policy) {
    this.db=db; this.tx=tx; this.policy=policy;
  }

  /** A read whose answer depends only on this text. The copy keeps callers independent. */
  record Question<T>(String text,UnaryOperator<T> copy) {}

  // Another caller's read in progress is not an outage. The next one waits here for a bounded time, holding
  // neither a transaction nor a connection, and is then told to come back at once.
  private static final Duration TURN=Duration.ofSeconds(5);
  private static final Duration PEEK=Duration.ofSeconds(1);

  /** Another read has taken the place of this one, or the credential it was sent with has been replaced. */
  static final class Replaced extends DomainFailure {
    Replaced() {
      super(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","La lettura è stata superata e si ripete da sola",
          Map.of("retryable",true,"deadline",Instant.now().plus(MAX_CALL).toString(),"retryAfter",1L));
    }
  }

  private static final class InFlight extends DomainFailure {
    InFlight(Instant deadline) {
      super(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","Un’altra lettura della stessa dipendenza è in corso",
          Map.of("retryable",true,"deadline",deadline.toString(),"retryAfter",ThreadLocalRandom.current().nextLong(1,3)));
    }
  }

  // Callers of this instance take turns in order of arrival. The fence in the row orders the instances.
  private static final class Turn {
    final Semaphore permit=new Semaphore(1,true);
    int callers;
    String question;
    long started;
    Object answer;
  }
  private final ConcurrentHashMap<List<String>,Turn> turns=new ConcurrentHashMap<>();

  <T> T fetch(String tenant,String binding,String resource,Supplier<T> call) {
    return fetch(tenant,binding,resource,null,call);
  }

  <T> T fetch(String tenant,String binding,String resource,Question<T> question,Supplier<T> call) {
    long arrived=System.nanoTime();
    // A caller that already holds a transaction must not keep it open while waiting.
    long patience=TransactionSynchronizationManager.isActualTransactionActive()?0:TURN.toNanos();
    var key=List.of(tenant,binding,resource);
    var turn=turns.compute(key,(k,current)->{
      var value=current==null?new Turn():current;
      value.callers++;
      return value;
    });
    boolean mine=false;
    try {
      // The caller ahead may be stuck after its lease was lost. The row says so before its call ends.
      while (!(mine=turn.permit.tryAcquire(Math.min(PEEK.toNanos(),Math.max(0,patience-(System.nanoTime()-arrived))),
          TimeUnit.NANOSECONDS))) {
        Lease lease=tx.execute(status -> admit(Map.of("t",tenant,"b",binding,"r",resource)));
        if (!(lease.failure() instanceof InFlight busy)) return read(lease,binding,call);
        if (System.nanoTime()-arrived>=patience) throw busy;
      }
      // Only a read that started after this caller arrived can answer it: a change announced before cannot be missed.
      if (question!=null && question.text().equals(turn.question) && turn.started-arrived>=0) {
        @SuppressWarnings("unchecked") T answer=(T)turn.answer;
        return question.copy().apply(answer);
      }
      var scope=Map.of("t",tenant,"b",binding,"r",resource);
      while (true) {
        long started=System.nanoTime();
        Lease lease=tx.execute(status -> admit(scope));
        if (lease.failure() instanceof InFlight busy) {
          if (System.nanoTime()-arrived>=patience) throw busy;
          Thread.sleep(ThreadLocalRandom.current().nextLong(20,60));
          continue;
        }
        T result=read(lease,binding,call);
        if (question!=null) {
          turn.question=question.text();
          turn.started=started;
          turn.answer=question.copy().apply(result);
        }
        return result;
      }
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new InFlight(Instant.now().plus(MAX_CALL));
    } finally {
      if (mine) turn.permit.release();
      turns.computeIfPresent(key,(k,current)->--current.callers==0?null:current);
    }
  }

  private <T> T read(Lease lease,String binding,Supplier<T> call) {
    if (lease.failure()!=null) throw lease.failure();
    if (System.nanoTime()-lease.dispatchUntil()>=0) {
      DomainFailure expired=tx.execute(status -> finish(lease,null,null,true));
      throw expired;
    }
    T result;
    try { result=call.get(); }
    catch (SourceApiFetchPort.Failure failure) {
      // A refused verification ends this request, not the shared dependency for every future pin.
      if (probed(binding) && RowRetry.definitive(failure)) {
        tx.executeWithoutResult(status->finish(lease,null,null,false));
        throw failure;
      }
      if (unattended(binding)) throw interrupted(lease,failure.code(),failure);
      // An answer that cannot be used is a wait too. Its probe asks for the availability of the owner.
      if (probed(binding) && !failure.transientFailure()) throw interrupted(lease,"SOURCE_UNAVAILABLE",failure);
      Duration retryAfter = failure.transientFailure() ? Objects.requireNonNullElse(failure.retryAfter(), Duration.ZERO) : null;
      boolean rejected=SourceApiFetchPort.Failure.CREDENTIAL_REJECTED.equals(failure.reason())
          || SourceApiFetchPort.Failure.CREDENTIAL_REJECTED.equals(failure.code());
      var state=tx.execute(status -> finish(lease,failure.code(),retryAfter,false,rejected));
      if (state!=null) throw state;
      throw failure;
    } catch (SourceApiSchema.Unreadable failure) {
      var state=tx.execute(status -> finish(lease,SourceApiSchema.Unreadable.CODE,null,false));
      if (state!=null) throw state;
      throw failure;
    } catch (RuntimeException failure) {
      if (probed(binding)) throw interrupted(lease,failure instanceof SecurityException && unattended(binding)
          ?"SOURCE_ADMISSION_DENIED":"SOURCE_UNAVAILABLE",failure);
      throw failure;
    }
    var state=tx.execute(status -> finish(lease,null,null,false));
    if (state!=null) throw state;
    return result;
  }

  private DomainFailure interrupted(Lease lease,String code,RuntimeException failure) {
    var asked=Objects.requireNonNullElse(RowCsvPractice.retryDelay(failure),Duration.ZERO);
    return tx.execute(status->finish(lease,code,asked,false));
  }

  private Lease admit(Map<String,String> scope) {
    // Lock or create the row atomically with settlement, which deletes a recovered resource.
    var row=db.sql("insert into "+TABLE+"(tenant_id,binding_ref,resource_key,deadline,retry_at,last_code) "+
        "values(:t,:b,:r,clock_timestamp()+interval '24 hours',clock_timestamp(),"+
        "case when :probed then 'SOURCE_OUTCOME_UNKNOWN' end) "+
        "on conflict(tenant_id,binding_ref,resource_key) do update set resource_key=excluded.resource_key returning *")
        .param("probed",probed(scope.get("b"))).params(scope).query().singleRow();
    return reserve(row);
  }

  private Lease reserve(Map<String,Object> current) {
    var row=current;
    String binding=(String)row.get("binding_ref");
    Duration allowed=allowance(binding);
    boolean automatic=automatic(row);
    UUID id=(UUID)row.get("incident_id");
    long measured=System.nanoTime();
    Instant now=db.sql("select clock_timestamp()").query(java.sql.Timestamp.class).single().toInstant();
    // The automatic CSV assessment has only a dispatch lease. Keep one incident,
    // start time and counter even across a multi-day outage.
    boolean continuous=Boolean.TRUE.equals(row.get("continuous"));
    // A committed verification stops only if an earlier version paused it. It resumes like the others.
    if ((!continuous || Boolean.TRUE.equals(row.get("paused"))) && automatic && ended(row,now,allowed)
        && (!unattended(binding) || !now.isBefore(time(row,"retry_at"))))
      row=reopen(row);
    long generation=(long)row.get("generation");
    Instant deadline=time(row,"deadline"), retry=time(row,"retry_at");
    var fence=UUID.randomUUID();
    DomainFailure error=null;
    if ((boolean)row.get("paused")) {
      if (!unattended(binding) && row.get("last_code") instanceof String code &&
          !(probed(binding) && ("SOURCE_OUTCOME_UNKNOWN".equals(code) || "CATALOG_UNAVAILABLE".equals(code)))) {
        if (SourceApiSchema.Unreadable.CODE.equals(code)) throw new SourceApiSchema.Unreadable();
        var previous=new SourceApiFetchPort.Failure(code,null);
        if (!previous.transientFailure()) throw previous;
      }
      error=probed(binding)
          ?waiting(deadline,now,retry.isAfter(now)?retry:now.plusSeconds(60)):exhausted(id,generation);
    }
    else if ((automatic || now.isBefore(deadline)) && now.isBefore(retry) && row.get("fence")!=null)
      error=new InFlight(deadline);
    else if (unattended(binding) && now.isBefore(retry)) error=waiting(deadline,now,retry);
    else if (!continuous && (!automatic && (!fits(now,deadline,allowed) || !fits(retry,deadline,allowed))
        || (int)row.get("attempts")>=(int)row.get("maximum_attempts")))
      error=pause(id,generation);
    else if (now.isBefore(retry)) error=waiting(deadline,now,retry);
    else {
      String counter=continuous
          ?"attempts=least(attempts::bigint+1,2147483647),deadline=clock_timestamp()+:lease * interval '1 second'"
          :"attempts=attempts+1";
      if (continuous) deadline=now.plus(allowed).plusSeconds(5);
      db.sql("update "+TABLE+" set "+counter+",fence=:f,"+
          "last_code=case when :probed then 'SOURCE_OUTCOME_UNKNOWN' else last_code end,"+
          "reader_catalog=:catalog,retry_at=clock_timestamp()+:lease * interval '1 second'"+ID)
          .param("probed",probed(binding)).param("catalog",TYPED.equals(binding))
          .param("lease",allowed.toSeconds()+5)
          .param("id",id).param("f",fence).update();
    }
    if (error!=null && probed(binding) && "SOURCE_RATE_LIMITED".equals(row.get("last_code")))
      error=pressure(Duration.between(now,retry));
    var dispatch=Duration.between(now,deadline).minus(continuous?MAX_CALL:allowed);
    long dispatchUntil=error==null ? measured+dispatch.toNanos() : measured;
    return new Lease(id,generation,fence,dispatchUntil,TYPED.equals(binding) || THIRD.equals(binding),error);
  }

  // A retry delay is present only for transient errors, including zero when Retry-After was omitted.
  private DomainFailure finish(Lease lease,String failureCode,Duration retryAfter,boolean missedDispatch) {
    return finish(lease,failureCode,retryAfter,missedDispatch,false);
  }

  private DomainFailure finish(Lease lease,String failureCode,Duration retryAfter,boolean missedDispatch,boolean rejected) {
    var rows=db.sql("select *,"+POLICY+",clock_timestamp() as now from "+TABLE+ID+" and fence=:f for update")
        .param("id",lease.id()).param("f",lease.fence()).query().listOfRows();
    if (rows.isEmpty()) return db.sql("select paused from "+TABLE+ID).param("id",lease.id()).query(Boolean.class).optional()
        .orElse(false)?exhausted(lease.id(),lease.generation()):new Replaced();
    var row=rows.getFirst();
    var now=time(row,"now");
    var deadline=time(row,"deadline");
    boolean automatic=automatic(row);
    boolean continuous=Boolean.TRUE.equals(row.get("continuous"));
    if (missedDispatch && continuous) {
      missedDispatch=false;
      failureCode="SOURCE_UNAVAILABLE";
      retryAfter=Duration.ZERO;
    }
    if (missedDispatch || !automatic && failureCode==null && !now.isBefore(deadline)) return pause(lease.id(),lease.generation());
    if (retryAfter==null) {
      if (lease.generation()>1 || continuous && incidentOpen(lease.id())) {
        archive(lease.id(),failureCode==null?"RECOVERED":"PERMANENT_FAILURE");
        // A repeatable read has had its answer. The caller decides what to do with it.
        if (failureCode!=null && !automatic) {
          db.sql("update "+TABLE+" set paused=true,fence=null,last_code=:code,credential_rejected=:rejected"+ID)
              .param("id",lease.id()).param("code",failureCode).param("rejected",rejected).update();
          return null;
        }
        db.sql("update ouf_onboarding.api_fetch_incident set resolved_at=clock_timestamp()"+ID).param("id",lease.id()).update();
      }
      db.sql("delete from "+TABLE+ID).param("id",lease.id()).update();
      return null;
    }
    int attempt=(int)row.get("attempts");
    long[] backoff={5,15,60,300,900};
    String binding=(String)row.get("binding_ref");
    long base=(binding.startsWith("codelist-v2:") || unattended(binding)) && lease.generation()>1
        ?900:backoff[Math.min(attempt,backoff.length)-1];
    long ordinary=base+ThreadLocalRandom.current().nextLong(base/5+1);
    if (continuous && (!binding.startsWith("row-periodic:") || attempt>=128
        || !time(row,"started_at").plusSeconds(86400).isAfter(now))) signal(lease.id());
    boolean capped=unattended(binding) || continuous;
    long delay=Math.max(capped?Math.min(900,ordinary):ordinary,retryAfter.toSeconds());
    // A delay beyond the representable scheduling horizon must never wrap to an earlier retry.
    db.sql("update "+TABLE+" set last_code=:code,credential_rejected=:rejected,fence=null,retry_at=case when :delay>31536000000 "+
        "then 'infinity'::timestamptz else clock_timestamp()+ :delay * interval '1 second' end"+ID)
        .param("rejected",rejected).param("code",failureCode).param("delay",delay).param("id",lease.id()).update();
    boolean limited=probed(binding) && "SOURCE_RATE_LIMITED".equals(failureCode);
    boolean exhausted=attempt>=(int)row.get("maximum_attempts")
        || delay>=Duration.between(now,deadline).toSeconds()-allowance(binding).toSeconds();
    boolean immediate=!automatic && limited && retryAfter.isZero() && !binding.startsWith("codelist-v2:") && !unattended(binding);
    if (!continuous && (immediate || exhausted && (!automatic || unattended(binding)))) {
      var paused=pause(lease.id(),lease.generation());
      if (!limited && !unattended(binding)) return paused;
    }
    if (limited) return pressure(Duration.ofSeconds(delay));
    return waiting(deadline,now,now.plusSeconds(capped?Math.min(delay,31536000000L):delay));
  }

  private static boolean fits(Instant start,Instant deadline,Duration allowed) {
    return Duration.between(start,deadline).compareTo(allowed)>0;
  }
  private static Instant time(Map<String,Object> row,String key) {
    return ((java.sql.Timestamp)row.get(key)).toInstant();
  }
  private boolean incidentOpen(UUID id) {
    return db.sql("select exists(select from ouf_onboarding.api_fetch_incident"+ID+" and resolved_at is null)")
        .param("id",id).query(Boolean.class).single();
  }

  private void signal(UUID id) {
    db.sql("insert into ouf_onboarding.api_fetch_incident(incident_id,tenant_id,binding_ref,resource_key) "+
        "select incident_id,tenant_id,binding_ref,resource_key from "+TABLE+ID+" on conflict(incident_id) do nothing").param("id",id).update();
  }

  private DomainFailure pause(UUID id,long generation) {
    signal(id);
    archive(id,"EXHAUSTED");
    var binding=db.sql("update "+TABLE+" set paused=true,"+
        "retry_at=case when fence is null then retry_at else clock_timestamp() end,"+
        "fence=null"+ID+" returning binding_ref").param("id",id).query(String.class).single();
    if (probed(binding))
      return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE",
          "Verifica sospesa in attesa della dipendenza",Map.of("retryable",true,"retryAfter",60));
    return exhausted(id,generation);
  }
  private void archive(UUID id,String outcome) {
    db.sql("insert into ouf_onboarding.api_fetch_session "+
        "select incident_id,generation,started_at,deadline,maximum_attempts,maximum_seconds,attempts,actor,reason,decision_ref,:outcome "+
        "from "+TABLE+ID+" on conflict(incident_id,generation) do nothing").param("outcome",outcome).param("id",id).update();
  }

  public Map<String,Object> renew(PrincipalContext p,UUID id,Budget decision) {
    return tx.execute(status -> {
      final String cap="ouf.onboarding.quarantine.release";
      if (p==null || p.actorType()!=PrincipalContext.ActorType.HUMAN || !p.scopes().contains(cap)) throw denied();
      var rows=db.sql("select binding_ref,resource_key,"+POLICY+" from ouf_onboarding.api_fetch_incident"+ID+" and tenant_id=:t")
          .param("id",id).param("t",p.tenantId()).query().listOfRows();
      if (rows.isEmpty()) throw denied();
      var row=rows.getFirst();
      if (unattended((String)row.get("binding_ref")) || Boolean.TRUE.equals(row.get("continuous")))
        throw denied();
      var resource=new ResourceContext("binding",(String)row.get("binding_ref"),p.tenantId(),null,
          Map.of("incidentId",id.toString(),"resourceKey",row.get("resource_key").toString()));
      // Serialize concurrent decisions with the worker. A completed worker has archived the receipt.
      db.sql("select incident_id from "+TABLE+ID+" for update").param("id",id).query(UUID.class).optional();
      try {
        if (!policy.authorizeActive(p,resource,cap,"COMMAND",Instant.now()).allowed()) throw denied();
      } catch (IllegalStateException unavailable) { throw denied(); }
      if (decision==null || decision.decisionRef()==null || decision.reason()==null || decision.reason().isBlank()
          || decision.reason().length()>256 || decision.maximumAttempts()<1 || decision.maximumAttempts()>128
          || decision.maximumSeconds()<=allowance((String)row.get("binding_ref")).toSeconds() || decision.maximumSeconds()>86400)
        throw SourceApiService.failure(HttpStatus.BAD_REQUEST,"ONB_API_BUDGET_INVALID",false);
      var prior=db.sql("""
          select generation,actor,reason,maximum_attempts,maximum_seconds from ouf_onboarding.api_fetch_session
          where incident_id=:id and decision_ref=:decision
          union
          select generation,actor,reason,maximum_attempts,maximum_seconds from ouf_onboarding.api_fetch_recovery
          where incident_id=:id and decision_ref=:decision
          """).param("id",id).param("decision",decision.decisionRef()).query().listOfRows();
      if (!prior.isEmpty()) {
        var receipt=prior.getFirst();
        if (!p.subjectId().equals(receipt.get("actor")) || !decision.reason().equals(receipt.get("reason"))
            || decision.expectedGeneration()!=(long)receipt.get("generation")-1
            || decision.maximumAttempts()!=(int)receipt.get("maximum_attempts") || decision.maximumSeconds()!=(int)receipt.get("maximum_seconds"))
          throw SourceApiService.failure(HttpStatus.CONFLICT,"ONB_API_BUDGET_CHANGED",false);
        return Map.of("incidentId",id,"generation",receipt.get("generation"));
      }
      // Never shorten Retry-After or remove an outstanding capacity check. A HUMAN may
      // also set the limits of an unused confirmation window without creating another one.
      int changed=db.sql("update "+TABLE+" set generation=:generation+1,started_at=statement_timestamp(),"+
          "deadline=statement_timestamp()+ :seconds * interval '1 second',attempts=0,maximum_attempts=:attempts,"+
          "maximum_seconds=:seconds,actor=:actor,reason=:reason,decision_ref=:decision,paused=false,fence=null"+
          ID+" and ((paused and generation=:generation and "+
          "(not :probed or (last_code in ('SOURCE_UNAVAILABLE','SOURCE_OUTCOME_UNKNOWN') and fence is null))) or "+
          "(:probed and not paused and generation=:generation+1 and reason='AUTOMATIC' and actor is null "+
          "and attempts=0 and fence is null and ready_epoch>0 and started_at+interval '1 hour'>clock_timestamp())) "+
          "and exists(select 1 from ouf_onboarding.api_fetch_session "+
          "where incident_id=:id and generation=:generation and outcome='EXHAUSTED')")
          .param("probed",probed((String)row.get("binding_ref")))
          .param("id",id).param("generation",decision.expectedGeneration()).param("seconds",decision.maximumSeconds())
          .param("attempts",decision.maximumAttempts()).param("actor",p.subjectId()).param("reason",decision.reason())
          .param("decision",decision.decisionRef()).update();
      if (changed!=1) throw SourceApiService.failure(HttpStatus.CONFLICT,"ONB_API_BUDGET_CHANGED",false);
      return Map.of("incidentId",id,"generation",decision.expectedGeneration()+1);
    });
  }
  private static DomainFailure denied() {
    return SourceApiService.failure(HttpStatus.FORBIDDEN,"ONB_API_AUTHORIZATION_DENIED",false);
  }
  private static DomainFailure pressure(Duration wait) {
    long seconds=wait.isNegative() || wait.isZero()?60:wait.toSeconds()+(wait.getNano()>0?1:0);
    return new DomainFailure(HttpStatus.TOO_MANY_REQUESTS,"SOURCE_RATE_LIMITED","Limite di frequenza raggiunto",
        Map.of("retryable",true,"retryAfter",seconds));
  }
  private static DomainFailure waiting(Instant deadline,Instant now,Instant when) {
    long seconds=Math.max(1,(Duration.between(now,when).toMillis()+999)/1000);
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","Sorgente temporaneamente indisponibile",
        Map.of("retryable",true,"deadline",deadline.toString(),"retryAfter",seconds));
  }
  private static DomainFailure exhausted(UUID id,long generation) {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_FETCH_PAUSED","Budget esaurito",
        Map.of("retryable",false,"incidentId",id.toString(),"generation",generation));
  }
}
