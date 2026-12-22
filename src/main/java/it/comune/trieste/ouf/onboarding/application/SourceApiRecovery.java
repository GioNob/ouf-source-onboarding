package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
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
  record Lease(UUID id,long generation,UUID fence,long dispatchUntil,DomainFailure failure) {}
  private static final String CSV="csv-assessment-v1";
  static final String TYPED="csv-reader-assessment-v1", CATALOG="csv-reader-catalog-v1";

  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.csv-reader-proofs-v1:false}")
  private boolean typedEnabled;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.codelist-v1-enabled:false}")
  private boolean reduced;

  private static boolean typed(String binding) {
    return TYPED.equals(binding) || CATALOG.equals(binding);
  }
  // A queued attempt includes the catalog read and the assessment, each bounded by MAX_CALL.
  private static Duration allowance(Map<String,Object> row) {
    return CSV.equals(row.get("binding_ref")) || TYPED.equals(row.get("binding_ref"))?MAX_CALL.multipliedBy(2):MAX_CALL;
  }

  // Repeatable calls between services, and the verification of a committed proposal. When it ends a new one opens
  // with a single probe. The ended budget stays recorded, with its incident, until a call succeeds.
  private static boolean automatic(Map<String,Object> row) {
    return CSV.equals(row.get("binding_ref")) || ((String)row.get("binding_ref")).startsWith("row-model:");
  }

  private static boolean preliminary(Map<String,Object> row) {
    return ((String)row.get("binding_ref")).startsWith("codelist-v1:");
  }

  // A probe is independent of the suspended command. No source or activation authority is replayed.
  // D-174: reserve the hour before I/O. Only the current probe may open one read.
  void probe(String tenant,String binding,java.util.function.ToLongBiFunction<String,String> ready) {
<<<<<<< HEAD
    boolean readers=typed(binding);
    if (!readers && !binding.startsWith("codelist-v1:")) return;
=======
    // A restart need not wait for a caller to rediscover an abandoned lease.
    tx.executeWithoutResult(status->db.sql("""
        select incident_id,generation from ouf_onboarding.api_fetch_recovery
        where tenant_id=:tenant and binding_ref=:binding and not paused
          and retry_at<=clock_timestamp()
          and (deadline<=clock_timestamp()+interval '60 seconds' or attempts>=maximum_attempts)
        order by retry_at,incident_id limit 32 for update skip locked
        """).param("tenant",tenant).param("binding",binding).query().listOfRows()
        .forEach(row->pause((UUID)row.get("incident_id"),(long)row.get("generation"))));
>>>>>>> sprint-05/task-170-codelist-onboarding
    var due=db.sql("""
        with selected as (
          select incident_id from ouf_onboarding.api_fetch_recovery
          where tenant_id=:tenant and binding_ref=:binding and paused
<<<<<<< HEAD
            and (last_code in ('SOURCE_UNAVAILABLE','SOURCE_RATE_LIMITED')
              or (:readers and (last_code='CATALOG_UNAVAILABLE' or last_code is null))) and retry_at<=clock_timestamp()
          order by retry_at,incident_id limit 32 for update skip locked
        )
        update ouf_onboarding.api_fetch_recovery r
        set retry_at=clock_timestamp()+interval '1 hour',fence=:f
=======
            and (next_probe_at is null or next_probe_at<=clock_timestamp())
            and last_code in ('SOURCE_UNAVAILABLE','SOURCE_RATE_LIMITED','SOURCE_OUTCOME_UNKNOWN') and retry_at<=clock_timestamp()
          order by retry_at,incident_id limit 32 for update skip locked
        )
        update ouf_onboarding.api_fetch_recovery r set retry_at=clock_timestamp()+interval '1 hour',
          next_probe_at=clock_timestamp()+interval '1 hour',fence=:f
>>>>>>> sprint-05/task-170-codelist-onboarding
        from selected s where r.incident_id=s.incident_id returning r.incident_id,r.generation,r.fence,r.resource_key,r.last_code,r.ready_epoch
        """)
        .param("readers",readers).param("tenant",tenant).param("binding",binding).param("f",UUID.randomUUID()).query().listOfRows();
    for (var row:due) {
<<<<<<< HEAD
      // A crash before settlement leaves no response code. Supply the HEAD cause only for the probe.
      String cause=(String)row.get("last_code");
      long epoch=ready.applyAsLong((String)row.get("resource_key"),cause==null?"SOURCE_UNAVAILABLE":cause);
      // Reader epochs are opaque. Codelist epochs must advance.
      if (epoch<=0 || !readers && epoch<=(long)row.get("ready_epoch")) continue;
      db.sql("update "+TABLE+" set generation=generation+1,started_at=statement_timestamp(),"+
        "deadline=statement_timestamp()+interval '24 hours',attempts=0,maximum_attempts=1,maximum_seconds=86400,ready_epoch=:epoch,"+
=======
      long epoch;
      try {
        epoch=ready.applyAsLong((String)row.get("resource_key"),(String)row.get("last_code"));
      } catch (SourceApiFetchPort.Failure failed) {
        // A probe may extend a wait or detect pressure. It cannot clear pressure on failure.
        db.sql("update "+TABLE+" set retry_at=greatest(retry_at,clock_timestamp()+:delay * interval '1 second'),"+
            "last_code=case when :stop or :code='SOURCE_RATE_LIMITED' then :code else last_code end"+
            ID+" and paused and generation=:g and fence=:f")
            .param("id",row.get("incident_id")).param("g",row.get("generation")).param("f",row.get("fence"))
            .param("stop",!failed.transientFailure()).param("code",failed.code()).param("delay",Objects.requireNonNullElse(failed.retryAfter(),Duration.ZERO).toSeconds())
            .update();
        continue;
      }
      if (epoch<=(long)row.get("ready_epoch")) continue;
      // One confirmation read per observed recovery. Exhausted sessions remain immutable.
      db.sql("update "+TABLE+" set generation=generation+1,started_at=clock_timestamp(),"+
        "deadline=clock_timestamp()+interval '24 hours',attempts=0,maximum_attempts=1,maximum_seconds=86400,ready_epoch=:epoch,"+
>>>>>>> sprint-05/task-170-codelist-onboarding
        "actor=null,reason='AUTOMATIC',decision_ref=null,paused=false,fence=null,retry_at=clock_timestamp()"+
        ID+" and paused and generation=:g and fence=:f and retry_at>clock_timestamp()"+
        " and last_code is not distinct from cast(:cause as text)")
        .param("epoch",epoch).param("cause",cause)
        .param("id",row.get("incident_id")).param("g",row.get("generation")).param("f",row.get("fence")).update();
    }
  }

  private static boolean ended(Map<String,Object> row,Instant now,Duration allowed) {
    boolean running=row.get("fence")!=null && now.isBefore(time(row,"retry_at"));
    return !running && ((boolean)row.get("paused") || !fits(now,time(row,"deadline"),allowed)
        || (int)row.get("attempts")>=(int)row.get("maximum_attempts"));
  }

  // Four attempts already counted: if the probe fails, the next one waits 15 minutes.
  private Map<String,Object> reopen(Map<String,Object> row) {
    var id=(UUID)row.get("incident_id");
    pause(id,(long)row.get("generation"));
    return db.sql("update "+TABLE+" set generation=generation+1,started_at=clock_timestamp(),"+
        "deadline=clock_timestamp()+interval '24 hours',attempts=4,maximum_attempts=128,maximum_seconds=86400,"+
        "actor=null,reason='AUTOMATIC',decision_ref=null,paused=false,fence=null,retry_at=:retry"+ID+" returning *")
        .param("id",id).param("retry",row.get("retry_at")).query().singleRow();
  }

  record Assessment(String tenant,UUID practice,int revision,Lease lease) {}

  // Called in the same transaction as the immutable revision. A replay must never create a new budget.
  Assessment enqueue(String tenant,UUID practice,int revision) {
    return new Assessment(tenant,practice,revision,reserve(queueAssessment(tenant,practice,revision)));
  }

  Map<String,Object> queueAssessment(String tenant,UUID practice,int revision) {
    boolean readers=db.sql("select exists(select from ouf_onboarding.csv_reader_proofs where practice_id=:p)")
        .param("p",practice).query(Boolean.class).single();
    return db.sql("insert into "+TABLE+"(tenant_id,binding_ref,resource_key,deadline,retry_at) "+
        "values(:t,:b,:r,clock_timestamp()+interval '24 hours',clock_timestamp()) returning *")
        .param("t",tenant).param("b",readers?TYPED:CSV).param("r",practice+":"+revision).query().singleRow();
  }

  // A revision that still has to be verified: not answered, not replaced, its source still enabled.
  private static final String OPEN="""
      from ouf_onboarding.csv_practice p
      join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='DRAFT'
      join ouf_onboarding.source s on s.source_id=p.source_id and s.status<>'DISABLED'
      join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version and t.phase='VERIFYING'
      where p.tenant_id=:t and not exists(select from ouf_onboarding.csv_receipt c
        where (c.practice_id,c.revision)=(p.practice_id,t.revision))
      """;

  boolean open(Assessment work) {
    return db.sql("select exists(select "+OPEN+" and p.practice_id=:p and t.revision=:r)").param("t",work.tenant())
        .param("p",work.practice()).param("r",work.revision()).query(Boolean.class).single();
  }

  record Waiting(String code,Instant since,Instant next) {}

  Optional<Waiting> waiting(String tenant,UUID practice,int revision) {
    return db.sql("select r.last_code,least(r.started_at,(select min(s.started_at) from ouf_onboarding.api_fetch_session s "+
        "where s.incident_id=r.incident_id)),greatest(r.retry_at,clock_timestamp()) from "+TABLE+" r "+
        "where r.tenant_id=:t and r.binding_ref in (:b) and r.resource_key=:r and r.last_code is not null")
        .param("t",tenant).param("b",List.of(CSV,TYPED)).param("r",practice+":"+revision).query((r,n)->new Waiting(r.getString(1),
            r.getTimestamp(2).toInstant(),r.getTimestamp(3).toInstant())).optional();
  }

  Assessment nextAssessment(String tenant) {
    // The previous version forgot a verification at its first unexpected answer. Nothing else would resume it.
    db.sql("insert into "+TABLE+"(tenant_id,binding_ref,resource_key,deadline,retry_at) "+
        "select p.tenant_id,:b,p.practice_id||':'||t.revision,clock_timestamp()+interval '24 hours',clock_timestamp() "+OPEN+
        " and not exists(select from ouf_onboarding.csv_reader_proofs rp where rp.practice_id=p.practice_id) "+
        " and not exists(select from "+TABLE+" r where (r.tenant_id,r.binding_ref,r.resource_key)="+
        "(p.tenant_id,:b,p.practice_id||':'||t.revision)) on conflict do nothing").param("b",CSV).param("t",tenant).update();
    return tx.execute(status->{
      var rows=db.sql("select * from "+TABLE+" where (binding_ref=:b or (:enabled and binding_ref=:typed and not paused)) "+
          "and tenant_id=:t and retry_at<=clock_timestamp() "+
          "order by retry_at,incident_id limit 1 for update skip locked")
          .param("enabled",typedEnabled && !reduced).param("typed",TYPED).param("b",CSV).param("t",tenant).query().listOfRows();
      if (rows.isEmpty()) return null;
      var row=rows.getFirst();
      var key=row.get("resource_key").toString().split(":");
      var lease=reserve(row);
      return lease.failure()==null ? new Assessment((String)row.get("tenant_id"),UUID.fromString(key[0]),Integer.parseInt(key[1]),lease):null;
    });
  }

  void beforeDispatch(Lease lease) {
    if (System.nanoTime()-lease.dispatchUntil()>=MAX_CALL.toNanos() ||
        !db.sql("select exists(select from "+TABLE+ID+" and fence=:f and generation=:g and not paused "+
            "and least(deadline,retry_at)>clock_timestamp()+interval '60 seconds')")
            .param("id",lease.id()).param("g",lease.generation()).param("f",lease.fence()).query(Boolean.class).single())
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
  }

  // In the receipt transaction, retire even a sleeping or exhausted attempt.
  // An old worker may still return, but its fence can no longer settle any work.
  void received(String tenant,UUID practice,int revision) {
    var rows=db.sql("select incident_id,generation,paused from "+TABLE+
        " where tenant_id=:t and binding_ref in (:b) and resource_key=:r for update")
        .param("t",tenant).param("b",List.of(CSV,TYPED)).param("r",practice+":"+revision).query().listOfRows();
    if (rows.isEmpty()) return;
    var row=rows.getFirst();
    var id=(UUID)row.get("incident_id");
    if ((long)row.get("generation")>1 || (boolean)row.get("paused")) {
      archive(id,"RECOVERED");
      db.sql("update ouf_onboarding.api_fetch_incident set resolved_at=clock_timestamp()"+ID).param("id",id).update();
    }
    db.sql("delete from "+TABLE+ID).param("id",id).update();
  }

  void settle(Assessment work,Duration retry,boolean reconcile) {
    settle(work,retry,retry!=null?"SOURCE_UNAVAILABLE":reconcile?"SOURCE_RESPONSE_INVALID":null,reconcile);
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

  void blockReader(Lease lease) {
    tx.executeWithoutResult(status->{
      if (db.sql("update "+TABLE+" set last_code='SOURCE_RESPONSE_INVALID',fence=null"+ID+
          " and fence=:f and generation=:g and binding_ref in (:b)")
          .param("id",lease.id()).param("g",lease.generation()).param("f",lease.fence())
          .param("b",List.of(TYPED,CATALOG)).update()==1) {
        db.sql("insert into ouf_onboarding.api_fetch_incident(incident_id,tenant_id,binding_ref,resource_key) "+
            "select incident_id,tenant_id,binding_ref,resource_key from "+TABLE+ID+" on conflict(incident_id) do nothing")
            .param("id",lease.id()).update();
        archive(lease.id(),"PERMANENT_FAILURE");
        db.sql("update "+TABLE+" set paused=true"+ID).param("id",lease.id()).update();
      }
    });
  }

  <T> T fetch(String tenant,String binding,String resource,Supplier<T> call) {
    var scope=Map.of("t",tenant,"b",binding,"r",resource);
    Lease lease=tx.execute(status -> admit(scope));
    if (lease.failure()!=null) throw lease.failure();
    if (System.nanoTime()-lease.dispatchUntil()>=0) {
      DomainFailure expired=tx.execute(status -> finish(lease,null,null,true));
      throw expired;
    }
    T result;
    try { result=call.get(); }
    catch (SourceApiFetchPort.Failure failure) {
      if (typed(binding) && !failure.transientFailure()) {
        blockReader(lease);
        throw failure;
      }
      Duration retryAfter = failure.transientFailure() ? Objects.requireNonNullElse(failure.retryAfter(), Duration.ZERO) : null;
      var state=tx.execute(status -> finish(lease,failure.code(),retryAfter,false));
      if (state!=null) throw state;
      throw failure;
    } catch (SourceApiSchema.Unreadable failure) {
      var state=tx.execute(status -> finish(lease,SourceApiSchema.Unreadable.CODE,null,false));
      if (state!=null) throw state;
      throw failure;
    } catch (RuntimeException failure) {
      if (typed(binding)) blockReader(lease);
      throw failure;
    }
    var state=tx.execute(status -> finish(lease,null,null,false));
    if (state!=null) throw state;
    return result;
  }

  private Lease admit(Map<String,String> scope) {
    // Lock or create the row atomically with settlement, which deletes a recovered resource.
    var row=db.sql("insert into "+TABLE+"(tenant_id,binding_ref,resource_key,deadline,retry_at) "+
        "values(:t,:b,:r,clock_timestamp()+interval '24 hours',clock_timestamp()) "+
        "on conflict(tenant_id,binding_ref,resource_key) do update set resource_key=excluded.resource_key returning *")
        .params(scope).query().singleRow();
    return reserve(row);
  }

  private Lease reserve(Map<String,Object> current) {
    var row=current;
    Duration allowed=allowance(row);
    boolean automatic=automatic(row);
    UUID id=(UUID)row.get("incident_id");
    long measured=System.nanoTime();
    Instant now=db.sql("select clock_timestamp()").query(java.sql.Timestamp.class).single().toInstant();
    if (automatic && ended(row,now,allowed)) row=reopen(row);
    long generation=(long)row.get("generation");
    Instant deadline=time(row,"deadline"), retry=time(row,"retry_at");
    var fence=UUID.randomUUID();
    DomainFailure error=null;
    if ((boolean)row.get("paused")) {
      if (row.get("last_code") instanceof String code && !(preliminary(row) && "SOURCE_OUTCOME_UNKNOWN".equals(code))) {
        if (SourceApiSchema.Unreadable.CODE.equals(code)) throw new SourceApiSchema.Unreadable();
        var previous=new SourceApiFetchPort.Failure(code,null);
        if (!previous.transientFailure()) throw previous;
      }
      error=preliminary(row)
          ?waiting(deadline,now,retry.isAfter(now)?retry:now.plusSeconds(60)):exhausted(id,generation);
    }
    else if ((automatic || now.isBefore(deadline)) && now.isBefore(retry) && row.get("fence")!=null)
      error=waiting(deadline,now,retry.isBefore(deadline)?retry:deadline);
    else if (!automatic && (!fits(now,deadline,allowed) || !fits(retry,deadline,allowed)) || (int)row.get("attempts")>=(int)row.get("maximum_attempts"))
      error=pause(id,generation);
    else if (now.isBefore(retry)) error=waiting(deadline,now,retry);
    else db.sql("update "+TABLE+" set attempts=attempts+1,fence=:f,"+
          "last_code=case when binding_ref like 'codelist-v1:%' then 'SOURCE_OUTCOME_UNKNOWN' else last_code end,retry_at=clock_timestamp()+:lease * interval '1 second'"+ID)
          .param("lease",allowed.toSeconds()+5)
          .param("id",id).param("f",fence).update();
    long dispatchUntil=error==null ? measured+Duration.between(now,deadline).minus(allowed).toNanos() : measured;
    return new Lease(id,generation,fence,dispatchUntil,error);
  }

  // A retry delay is present only for transient errors, including zero when Retry-After was omitted.
  private DomainFailure finish(Lease lease,String failureCode,Duration retryAfter,boolean missedDispatch) {
    var rows=db.sql("select *,clock_timestamp() as now from "+TABLE+ID+" and fence=:f for update")
        .param("id",lease.id()).param("f",lease.fence()).query().listOfRows();
    if (rows.isEmpty()) return exhausted(lease.id(),lease.generation());
    var row=rows.getFirst();
    var now=time(row,"now");
    var deadline=time(row,"deadline");
    boolean automatic=automatic(row);
    if (missedDispatch || !automatic && failureCode==null && !now.isBefore(deadline)) return pause(lease.id(),lease.generation());
    if (retryAfter==null) {
      if (lease.generation()>1) {
        archive(lease.id(),failureCode==null?"RECOVERED":"PERMANENT_FAILURE");
        // A repeatable read has had its answer. The caller decides what to do with it.
        if (failureCode!=null && !automatic) {
          db.sql("update "+TABLE+" set paused=true,fence=null,last_code=:code"+ID)
              .param("id",lease.id()).param("code",failureCode).update();
          return null;
        }
        db.sql("update ouf_onboarding.api_fetch_incident set resolved_at=clock_timestamp()"+ID).param("id",lease.id()).update();
      }
      db.sql("delete from "+TABLE+ID).param("id",lease.id()).update();
      return null;
    }
    int attempt=(int)row.get("attempts");
    long[] backoff={5,15,60,300,900};
    long base=backoff[Math.min(attempt,backoff.length)-1];
    long delay=Math.max(base+ThreadLocalRandom.current().nextLong(base/5+1),retryAfter.toSeconds());
    // A delay beyond the representable scheduling horizon must never wrap to an earlier retry.
    db.sql("update "+TABLE+" set last_code=:code,fence=null,retry_at=case when :delay>31536000000 "+
        "then 'infinity'::timestamptz else clock_timestamp()+ :delay * interval '1 second' end"+ID)
        .param("code",failureCode).param("delay",delay).param("id",lease.id()).update();
    if (preliminary(row) && "SOURCE_RATE_LIMITED".equals(failureCode) && retryAfter.isZero())
      return pause(lease.id(),lease.generation());
    if (!automatic && (attempt>=(int)row.get("maximum_attempts") || delay>=Duration.between(now,deadline).toSeconds()-allowance(row).toSeconds()))
      return pause(lease.id(),lease.generation());
    return waiting(deadline,now,now.plusSeconds(delay));
  }

  private static boolean fits(Instant start,Instant deadline,Duration allowed) {
    return Duration.between(start,deadline).compareTo(allowed)>0;
  }
  private static Instant time(Map<String,Object> row,String key) {
    return ((java.sql.Timestamp)row.get(key)).toInstant();
  }
  private DomainFailure pause(UUID id,long generation) {
    db.sql("insert into ouf_onboarding.api_fetch_incident(incident_id,tenant_id,binding_ref,resource_key) "+
        "select incident_id,tenant_id,binding_ref,resource_key from "+TABLE+ID+" on conflict(incident_id) do nothing").param("id",id).update();
    archive(id,"EXHAUSTED");
    var binding=db.sql("update "+TABLE+" set paused=true,"+
        "last_code=case when binding_ref like 'codelist-v1:%' and (fence is not null or last_code is null) "+
        "then 'SOURCE_OUTCOME_UNKNOWN' else last_code end,retry_at=case when fence is null then retry_at else clock_timestamp() end,"+
        "fence=null"+ID+" returning binding_ref").param("id",id).query(String.class).single();
    if (typed(binding) || binding.startsWith("codelist-v1:"))
      db.sql("update "+TABLE+" set retry_at=greatest(retry_at,clock_timestamp()+interval '1 hour'),"+
          "ready_epoch=case when :readers then 0 else ready_epoch end"+ID)
          .param("readers",typed(binding)).param("id",id).update();
    if (binding.startsWith("codelist-v1:"))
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
      var rows=db.sql("select binding_ref,resource_key from ouf_onboarding.api_fetch_incident"+ID+" and tenant_id=:t")
          .param("id",id).param("t",p.tenantId()).query().listOfRows();
      if (rows.isEmpty()) throw denied();
      var row=rows.getFirst();
      boolean readers=typed((String)row.get("binding_ref"));
      if (readers && (!typedEnabled || reduced)) throw denied();
      var resource=new ResourceContext("binding",(String)row.get("binding_ref"),p.tenantId(),null,
          Map.of("incidentId",id.toString(),"resourceKey",row.get("resource_key").toString()));
      // Serialize concurrent decisions with the worker. A completed worker has archived the receipt.
      db.sql("select incident_id from "+TABLE+ID+" for update").param("id",id).query(UUID.class).optional();
      try {
        if (!policy.authorizeActive(p,resource,cap,"COMMAND",Instant.now()).allowed()) throw denied();
      } catch (IllegalStateException unavailable) { throw denied(); }
      if (decision==null || decision.decisionRef()==null || decision.reason()==null || decision.reason().isBlank()
          || decision.reason().length()>256 || decision.maximumAttempts()<1 || decision.maximumAttempts()>128
          || decision.maximumSeconds()<=allowance(row).toSeconds() || decision.maximumSeconds()>86400)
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
      // A HUMAN can still set the limits of an unused automatic reader window.
      // Keep that generation and consume the evidence before the first dispatch.
      int changed=db.sql("update "+TABLE+" set generation=:generation+1,started_at=statement_timestamp(),"+
          "deadline=statement_timestamp()+ :seconds * interval '1 second',attempts=0,maximum_attempts=:attempts,"+
<<<<<<< HEAD
          "maximum_seconds=:seconds,actor=:actor,reason=:reason,decision_ref=:decision,paused=false,fence=null,"+
          "ready_epoch=case when :readers then 0 else ready_epoch end,"+
          "retry_at=case when :readers then statement_timestamp() else retry_at end"+
          ID+" and ((paused and generation=:generation and (not :readers or "+
          "(ready_epoch>0 and fence is null and retry_at>clock_timestamp()))) or "+
          "(:readers and not paused and generation=:generation+1 and reason='AUTOMATIC' and actor is null "+
          "and attempts=0 and fence is null and ready_epoch>0 and started_at+interval '1 hour'>clock_timestamp())) "+
=======
          "maximum_seconds=:seconds,actor=:actor,reason=:reason,decision_ref=:decision,paused=false,fence=null"+
          ID+" and paused and generation=:generation "+
          "and not (binding_ref like 'codelist-v1:%' and last_code='SOURCE_RATE_LIMITED') "+
>>>>>>> sprint-05/task-170-codelist-onboarding
          "and exists(select 1 from ouf_onboarding.api_fetch_session "+
          "where incident_id=:id and generation=:generation and outcome='EXHAUSTED')")
          .param("readers",readers).param("id",id).param("generation",decision.expectedGeneration()).param("seconds",decision.maximumSeconds())
          .param("attempts",decision.maximumAttempts()).param("actor",p.subjectId()).param("reason",decision.reason())
          .param("decision",decision.decisionRef()).update();
      if (changed!=1) throw SourceApiService.failure(HttpStatus.CONFLICT,"ONB_API_BUDGET_CHANGED",false);
      return Map.of("incidentId",id,"generation",decision.expectedGeneration()+1);
    });
  }
  private static DomainFailure denied() {
    return SourceApiService.failure(HttpStatus.FORBIDDEN,"ONB_API_AUTHORIZATION_DENIED",false);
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
