package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.util.function.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.*;
import static it.comune.trieste.ouf.onboarding.application.CsvComparisonStore.Entry;

/** One private, idempotent comparison per practice revision. One bounded exchange per claim. */
@org.springframework.stereotype.Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
    name="ouf.onboarding.row-model.csv-version-enabled",havingValue="true")
final class CsvComparisons {
  record Key(UUID practice,int revision) {
    static Key of(JsonNode start) {
      return new Key(UUID.fromString(start.required("practiceRef").asText()),start.required("revision").intValue());
    }
  }

  /** Authenticated owner transport. Parse strict JSON, bound time below the lease and never log payloads. */
  interface Udp { JsonNode exchange(JsonNode opening,String operation,JsonNode request); }

  /** Revalidate owner, generation, withdrawal, custody, capacity and, for differences, reviewer and object access. */
  interface Authority {
    void check(JsonNode opening,JsonNode pageRequest);
    default boolean permits(it.comune.trieste.ouf.authorization.PrincipalContext actor,Key key,Renewal renewal) {
      return false;
    }
    default boolean rename(CsvIdentityPlan.Base base,JsonNode correspondence) { return false; }
    default boolean single(JsonNode model,String node,int step) { return true; }
  }

  /** Only explicitly transient owner outcomes, after checking for permanent rejection. */
  static final class Wait extends RuntimeException {
    final Duration delay;
    Wait(String code,Duration retryAfter) {
      super(code);
      require(Set.of("SERVICE_UNAVAILABLE","RATE_LIMITED","RECONCILE","CSV_SERVICE_WAIT").contains(code),"CSV_BLOCKED");
      delay=retryAfter==null?Duration.ZERO:retryAfter;
    }
  }

  private final CsvComparisonStore store;
  private final Udp udp;
  private final Authority authority;
  private final Supplier<Instant> clock;

  @org.springframework.beans.factory.annotation.Autowired
  CsvComparisons(JdbcClient db,TransactionTemplate tx,Optional<Udp> udp,Authority authority) {
    this(db,tx,udp.orElse((opening,operation,request)->{ throw new Wait("SERVICE_UNAVAILABLE",Duration.ZERO); }),
        authority,Instant::now);
  }

  CsvComparisons(JdbcClient db,TransactionTemplate tx,Udp udp,Authority authority,Supplier<Instant> clock) {
    this.store=new CsvComparisonStore(db,tx);
    this.udp=udp;
    this.authority=authority;
    this.clock=clock;
  }

  /** Called after the checked model is available. The first reservation wins even on concurrent identical NEW. */
  Key prepare(JsonNode create,JsonNode model,byte[] file,RowCsvChoices choices,CsvIdentityPlan.Base base,
              JsonNode changes,
              UUID practice,String type,String partition,boolean confirm) {
    var key=new Key(practice,model.required("revision").asInt());
    require(base!=null || changes.isArray() && changes.isEmpty(),"CSV_RENAME");
    // The references are drawn once for each revision. A repetition, or a replica that lost the race, takes the saved ones.
    Function<JsonNode,CsvComparison> freeze=saved->{
      var source=new CsvIdentityPlan.Source(saved==null?null:saved.required("identityPlan"),UUID::randomUUID,
          (node,step)->authority.single(model,node,step));
      var plan=base==null?CsvIdentityPlan.first(model,source)
          :CsvIdentityPlan.inherit(base,model,changes,authority::rename,source);
      return CsvComparison.freeze(create,model,file,choices,plan,base,practice,type,partition,confirm);
    };
    var existing=store.opening(key);
    try { save(freeze.apply(existing.orElse(null))); }
    catch(IllegalArgumentException conflict) {
      if(existing.isPresent() || !"CSV_DRIFT".equals(conflict.getMessage())) throw conflict;
      save(freeze.apply(store.opening(key).orElseThrow(()->conflict)));
    }
    return key;
  }

  void save(CsvComparison comparison) {
    authority.check(comparison.start,null);
    store.save(comparison,clock.get());
  }

  boolean reserved(Key key) { return store.exists(key); }

  /** The frozen request and what UDP has answered, for the owner of the approval. */
  CsvComparisonProtocol job(Key key) { return store.read(key,false).job(); }

  /** Local status for the authorized practice. Never return the plan, groups or key fingerprints. */
  ObjectNode status(Key key) {
    var e=store.read(key,false);
    var job=e.job();
    authority.check(job.start,null);
    var log=job.log;
    var out=JSON.createObjectNode().put("version",e.version()).put("groupCount",job.manifest.count());
    if(log.has("number")) {
      int next=log.get("number").intValue();
      out.put("consecutiveGroups",next==0?job.manifest.count():next-1);
    }
    for(String field:List.of("state","code","comparisonRef","expiresAt","budget","retryAt"))
      if(log.has(field)) out.set(field,log.get(field));
    if(job.expired(clock.get()) && !Set.of("BLOCKED","STALE").contains(log.get("state").asText()))
      return out.put("state","EXPIRED").put("code","CSV_EXPIRED");
    if(reviewable(log)) out.set("result",log.get("result"));
    return out;
  }

  private static boolean reviewable(JsonNode log) {
    return Set.of("READY","BOUND","APPLIED").contains(log.path("state").asText());
  }

  /** Queue a fresh owner lookup. A running exchange or a pause is never displaced. */
  void lookup(Key key) { enqueue(key,null); }

  /** Request a page asynchronously, then poll for that exact page with fresh authority. */
  Optional<JsonNode> differences(Key key,String comparisonHash,int offset,int limit) {
    var job=store.read(key,false).job();
    require(comparisonHash.equals(job.log.at("/result/comparisonHash").asText()),"CSV_COMPARISON");
    var query=CsvComparison.differences(job.log.get("result"),offset,limit);
    authority.check(job.start,query);
    require(!job.expired(clock.get()),"CSV_EXPIRED");
    if(reviewable(job.log) && query.equals(job.log.get("query")) && job.log.has("page"))
      return Optional.of(job.log.get("page"));
    enqueue(key,query);
    return Optional.empty();
  }

  private void enqueue(Key key,JsonNode query) {
    var snapshot=store.read(key,false);
    authority.check(snapshot.job().start,query);
    store.tx.executeWithoutResult(status->{
      var e=store.read(key,true);
      if(e.due()!=null) return;
      var job=e.job();
      require(reviewable(job.log) && !job.expired(clock.get()),"CSV_BLOCKED");
      job.log.remove(List.of("query","page"));
      if(query!=null) {
        require(query.get("comparisonHash").equals(job.log.at("/result/comparisonHash")),"CSV_COMPARISON");
        job.log.set("query",query);
      }
      job.log.put("op",query==null?"lookup":"differences").put("state","PENDING");
      store.write(e,clock.get(),null,null);
    });
  }

  /** Trusted revocation/cancellation hook. Fence even an exchange that has already left the process. */
  void cancel(Key key) {
    store.tx.executeWithoutResult(status->{
      var e=store.read(key,true);
      if("APPLIED".equals(e.job().log.path("state").asText())) return;
      e.job().stop("BLOCKED","CSV_CANCELLED");
      store.write(e,null,null,null);
    });
  }

  private static boolean exhausted(ObjectNode budget,Instant now) {
    return budget.get("attempts").asInt()>=budget.get("maxAttempts").asInt()
        || budget.has("since") && !now.isBefore(Instant.parse(budget.get("since").asText()).plusSeconds(budget.get("seconds").asLong()));
  }

  private static void pause(CsvComparisonProtocol job,Instant since,Instant now,Wait failure) {
    var b=(ObjectNode)job.log.get("budget");
    if(!b.has("since")) b.put("since",since.toString());
    int n=b.get("attempts").intValue();
    b.put("attempts",n+1);
    var retry=now.plusSeconds(RowRetry.seconds(n));
    var requested=now.plus(failure.delay);
    if(requested.isAfter(retry)) retry=requested;
    job.reconcile();
    job.log.put("retryAt",retry.toString()).put("state","WAITING").put("code",failure.getMessage());
    if(exhausted(b,now)) job.stop("EXHAUSTED","BUDGET_EXHAUSTED");
  }

  /**
   * An answer closes the incident when the work has moved on. The search for what arrived is not progress: the exchange
   * that follows it may still fail. After exhaustion any answer is the probe that opens a new finite session.
   */
  private static void answered(ObjectNode log,boolean progress,Instant now) {
    var previous=log.get("budget");
    boolean spent=exhausted((ObjectNode)previous,now);
    if(!previous.has("since") || !spent && !progress) return;
    budget(log,previous.path("session").asInt()+(spent?1:0),
        previous.path("priorAttempts").asLong()+previous.get("attempts").asLong());
  }

  static void budget(ObjectNode log,int session,long prior) {
    log.putObject("budget").put("attempts",0).put("maxAttempts",128).put("seconds",86400).put("session",session)
        .put("priorAttempts",prior);
  }

  private void persist(Entry e,Instant now) {
    var job=e.job();
    Instant due=switch(job.log.get("state").asText()) {
      case "WAITING" -> {
        var b=job.log.get("budget");
        var deadline=Instant.parse(b.get("since").asText()).plusSeconds(b.get("seconds").asLong());
        var retry=Instant.parse(job.log.get("retryAt").asText());
        yield retry.isBefore(deadline)?retry:deadline;
      }
      case "PENDING" -> now;
      // Nobody has to restart it: one probe an hour, until UDP expires the comparison.
      case "EXHAUSTED" -> {
        var probe=now.plusSeconds(3600+java.util.concurrent.ThreadLocalRandom.current().nextLong(600));
        var retry=job.log.has("retryAt")?Instant.parse(job.log.get("retryAt").asText()):probe;
        yield retry.isAfter(probe)?retry:probe;
      }
      default -> null;
    };
    store.write(e,due,null,null);
  }

  private record Claim(Entry entry,UUID token,Instant began) {}

  private Claim claim(Key key) {
    var e=store.read(key,true);
    Instant now=clock.get();
    if(e.due()==null || e.due().isAfter(now) || e.busy(now)) return null;
    var job=e.job();
    var log=job.log;
    if(job.expired(now)) job.stop("EXPIRED","CSV_EXPIRED");
    else if(!"EXHAUSTED".equals(log.get("state").asText()) && exhausted((ObjectNode)log.get("budget"),now))
      job.stop("EXHAUSTED","BUDGET_EXHAUSTED");
    else if(e.fence()!=null) {
      // The former worker may have died before or after a remote effect.
      pause(job,Instant.parse(log.get("began").asText()),now,new Wait("RECONCILE",Duration.ZERO));
    } else {
      if(!store.admit(e,now)) return null;
      UUID token=UUID.randomUUID();
      log.put("began",now.toString());
      store.write(e,now.plusSeconds(60),token,now.plusSeconds(60));
      return new Claim(e,token,now);
    }
    persist(e,now);
    return null;
  }

  /** Scheduler and manual wakeups use the same durable claim. */
  boolean step(Key key) {
    require(!TransactionSynchronizationManager.isActualTransactionActive(),"CSV_BLOCKED");
    var claim=store.tx.execute(status->claim(key));
    if(claim==null) return false;
    var job=claim.entry().job();
    JsonNode response;
    try {
      authority.check(job.start,job.log.get("query"));
      var group="group".equals(job.op())?store.group(key,job.log.get("number").intValue()):null;
      var request=job.request(group);
      CsvComparison.check(job.op(),request,"group".equals(job.op())?CsvComparison.PAGE:MAX_BYTES);
      if(!store.owned(key,claim.token(),clock.get())) return true;
      response=udp.exchange(job.start,job.op(),request);
      authority.check(job.start,job.log.get("query"));
    } catch(RuntimeException failure) {
      complete(claim,null,classified(failure));
      return true;
    }
    complete(claim,response,null);
    return true;
  }

  /** The status decides before the body: an outage may carry any code, also one of the contract. */
  private static RuntimeException classified(RuntimeException failure) {
    if(failure instanceof Wait) return failure;
    int status=switch(failure) {
      case DomainFailure d -> d.status().value();
      case SourceApiFetchPort.Failure f -> f.httpStatus();
      case RowDelivery.Transient t -> t.status;
      default -> 0;
    };
    boolean limited=status==429 || failure instanceof SourceApiFetchPort.Failure f && "SOURCE_RATE_LIMITED".equals(f.code());
    if(!RowRetry.temporary(status) && !lost(failure)) {
      if(failure instanceof SecurityException || RowRetry.definitive(failure)) return failure;
      if(failure instanceof DomainFailure d && !"SOURCE_ADMISSION_DENIED".equals(d.code())) return failure;
      if(failure instanceof SourceApiFetchPort.Failure f && !f.transientFailure()) return failure;
      if(RowCsvPractice.retryDelay(failure)==null) return failure;
    }
    return new Wait(limited?"RATE_LIMITED":"SERVICE_UNAVAILABLE",delay(failure));
  }

  private static boolean lost(Throwable failure) {
    for(var cause=failure;cause!=null;cause=cause.getCause()) if(cause instanceof java.io.IOException) return true;
    return false;
  }

  /** The time that the neighbour asked for, whatever else it said. Without one the scale of ouf is enough. */
  private static Duration delay(RuntimeException failure) {
    if(failure instanceof SourceApiFetchPort.Failure f && f.retryAfter()!=null) return f.retryAfter();
    if(failure instanceof DomainFailure d && d.properties().get("retryAfter") instanceof Number n && n.longValue()>=0)
      return Duration.ofSeconds(n.longValue());
    return Objects.requireNonNullElse(RowCsvPractice.retryDelay(failure),Duration.ZERO);
  }

  private void complete(Claim claim,JsonNode response,RuntimeException failure) {
    store.tx.executeWithoutResult(status->{
      var e=store.read(claim.entry().key(),true);
      var now=clock.get();
      if(!claim.token().equals(e.fence()) || !e.busy(now)) return;
      var job=e.job();
      var log=job.log;
      if(failure instanceof Wait wait) pause(job,claim.began(),now,wait);
      else if(failure!=null) {
        if(failure instanceof DomainFailure d && "CSV_INCOMPLETE".equals(d.code()) && "finish".equals(job.op())) {
          store.resetReceipts(e.key());
          job.log.remove("number");
          job.log.put("op","resume").put("after",0);
          pause(job,claim.began(),now,new Wait("RECONCILE",Duration.ZERO));
        } else {
          String code=reason(failure);
          job.stop(switch(code) {
            case "CSV_BASE_CHANGED" -> "STALE";
            case "CSV_EXPIRED" -> "EXPIRED";
            default -> "BLOCKED";
          },code);
        }
      } else {
        log.remove(List.of("retryAt","code"));
        try {
          String op=job.op();
          boolean reconcile="lookup".equals(op) && !log.has("result");
          var pairs=job.accept(response,now);
          answered(log,pairs==null || Set.of("start","group").contains(op),now);
          if(reconcile && pairs!=null) {
            log.remove("number");
            store.resetReceipts(e.key());
          }
          if(pairs!=null) store.acknowledge(e,pairs);
        } catch(IllegalArgumentException | IllegalStateException | DateTimeException | DomainFailure | NullPointerException bad) {
          job.stop("BLOCKED",reason(bad));
        }
      }
      persist(e,now);
    });
  }

  private static String reason(RuntimeException failure) {
    if(failure instanceof SecurityException) return "CSV_AUTHORITY";
    String code=failure instanceof DomainFailure d?d.code():failure.getMessage();
    return code!=null && REFUSALS.contains(code)?code:"CSV_BLOCKED";
  }

  /** The final refusals of the contract. */
  static final Set<String> REFUSALS=Set.of("CSV_AUTHORITY","CSV_REF","CSV_EXPIRED","CSV_DRIFT","CSV_COMPARISON",
      "CSV_BASE_CHANGED","CSV_COUNTS","CSV_WITHDRAWN","CSV_GROUP_CONFLICT","UDP_LOT_TOO_LARGE","CSV_CANCELLED",
      "CSV_KEY_CHANGE","CSV_RENAME","CSV_ROLE","CSV_HASH","CSV_VISIBILITY","CSV_INCOMPLETE","ROW_ARGUMENTS");

  record Renewal(long version,String decisionRef,String reason,int attempts,int seconds) {}
  /** Trusted HUMAN recovery adapter only. The command cannot provide its own authorization. */
  void renew(Key key,it.comune.trieste.ouf.authorization.PrincipalContext actor,Renewal renewal) {
    if(actor.actorType()!=it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN
        || renewal.attempts()<1 || renewal.attempts()>128 || renewal.seconds()<1 || renewal.seconds()>86400
        || renewal.reason().isBlank() || renewal.reason().length()>512 || renewal.decisionRef().isBlank()
        || !authority.permits(actor,key,renewal)) throw new SecurityException();
    var before=store.read(key,false);
    authority.check(before.job().start,before.job().log.get("query"));
    store.tx.executeWithoutResult(status->{
      var e=store.read(key,true);
      var job=e.job();
      var now=clock.get();
      require(e.version()==renewal.version() && actor.tenantId().equals(job.start.get("tenant").asText())
          && "EXHAUSTED".equals(job.log.path("state").asText()) && !job.expired(now),"CSV_BLOCKED");
      var previous=job.log.get("budget");
      int session=previous.path("session").intValue()+1;
      var budget=job.log.putObject("budget").put("session",session).put("attempts",0)
          .put("priorAttempts",previous.path("priorAttempts").asLong()+previous.get("attempts").asLong())
          .put("maxAttempts",renewal.attempts()).put("seconds",renewal.seconds()).put("since",now.toString());
      store.sql(key,"""
          insert into ouf_onboarding.csv_comparison_renewal(practice_id,revision,session_no,actor,reason,
            decision_ref,previous_budget,new_budget) values(:p,:r,:n,:actor,:reason,:ref,:old,:new)
          """).param("n",session).param("actor",actor.subjectId()).param("reason",renewal.reason())
          .param("ref",renewal.decisionRef()).param("old",canonical(previous)).param("new",canonical(budget)).update();
      job.reconcile();
      job.log.remove("code");
      job.log.put("state",job.log.has("retryAt") && Instant.parse(job.log.get("retryAt").asText()).isAfter(now)
          ?"WAITING":"PENDING");
      persist(e,now);
    });
  }

  private final java.util.concurrent.atomic.AtomicBoolean draining=new java.util.concurrent.atomic.AtomicBoolean();

  /** Keep scheduler control capacity free while one bounded drain runs. */
  @org.springframework.scheduling.annotation.Scheduled(fixedDelay=1000,initialDelay=5000)
  void tick() {
    if(draining.compareAndSet(false,true)) Thread.startVirtualThread(()->{
      try { resume(); }
      catch(RuntimeException unavailable) { System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,"CSV_SERVICE_WAIT"); }
      finally { draining.set(false); }
    });
  }

  void resume() {
    long until=System.nanoTime()+Duration.ofMillis(750).toNanos();
    for(var key:store.due(clock.get())) {
      for(int n=0;n<8 && System.nanoTime()<until;n++) if(!step(key)) break;
    }
  }
}
