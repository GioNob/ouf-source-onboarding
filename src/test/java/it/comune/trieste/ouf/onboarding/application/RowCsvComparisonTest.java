package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;

class RowCsvComparisonTest extends RowCsvPracticeFixture {
  private final AtomicReference<Instant> now=new AtomicReference<>(Instant.parse("2026-01-01T00:01:00Z"));
  private final AtomicBoolean allowed=new AtomicBoolean(true);
  private final AtomicInteger sends=new AtomicInteger();
  private final List<Integer> received=new ArrayList<>();

  @org.springframework.beans.factory.annotation.Autowired
  org.springframework.beans.factory.ObjectProvider<CsvComparisons> comparisons;
  @org.springframework.beans.factory.annotation.Autowired
  org.springframework.beans.factory.ObjectProvider<CsvVersionDestinations> selections;

  @Test void existingCsvWorkflowDoesNotOptIn() {
    assertNull(comparisons.getIfAvailable());
    assertNull(selections.getIfAvailable());
  }

  private static final CsvHuman.Reviewer person=new CsvHuman.Reviewer(new PrincipalContext("author","t",
      PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of()),"client",Instant.MAX);

  private CsvComparisons worker(CsvComparisons.Udp udp) {
    return new CsvComparisons(db,tx,udp,(start,request)->{
      if(!allowed.get()) throw new SecurityException();
    },now::get);
  }

  private CsvComparison fixture(int n) throws Exception {
    var p=new Practice(n);
    p.proposal();
    var model=p.callback().get("model");
    var create=p.open.deepCopy();
    create.putObject("destination").put("mode","NEW");
    return CsvComparison.freeze(create,model,p.bytes,RowCsvChoices.NONE,CsvIdentityPlan.first(model,UUID::randomUUID),
        null,p.scope.practiceRef(),"CSV_TEST","part-0",false);
  }

  @Test void newReferencesAreDrawnOnceForEachRevision() throws Exception {
    var none=JSON.createArrayNode();
    var p=new Practice(2);
    p.proposal();
    var model=(ObjectNode)p.callback().get("model");
    // The published version called its group another name, so the new one needs new references.
    var before=model.deepCopy();
    ((ObjectNode)before.at("/plan/groups/0")).put("id","before");
    ((ObjectNode)before.get("result")).set("binding",RowModel.binding(before));
    var create=p.open.deepCopy();
    create.putObject("destination").put("mode","NEW");
    var base=RowCsvVersionTest.base(before,CsvComparison.freeze(create,before,p.bytes,RowCsvChoices.NONE,
        CsvIdentityPlan.first(before,UUID::randomUUID),null,UUID.randomUUID(),"CSV_TEST","part-0",false));
    create.putObject("destination").put("mode","REPLACE").put("sourceId",p.id)
        .put("basePracticeRef",base.start().get("practiceRef").asText())
        .put("basePublicationRef",base.outcome().at("/lot/scope/bundleRef").asText());
    var practice=p.scope.practiceRef();
    java.util.concurrent.Callable<CsvComparisons.Key> prepare=()->worker((opening,op,request)->{throw new AssertionError(op);})
        .prepare(create,model,p.bytes,RowCsvChoices.NONE,base,none,practice,"CSV_TEST","part-0",false);
    try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var both=pool.invokeAll(List.of(prepare,prepare));
      assertEquals(both.get(0).get(),both.get(1).get());
    }
    prepare.call();
  }

  @Test void closeOthersAloneDoesNotAllowReplacement() throws Exception {
    var p=new Practice(2);
    var actor=new PrincipalContext("author",p.tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        Set.of(RowVisibility.OTHERS,ManagedOnboardingReviewService.READ));
    var destinations=new CsvVersionDestinations(db,grants);
    assertFalse(destinations.allowed(actor,p.id));
    assertTrue(destinations.allowed(p.user,p.id));
    assertTrue(destinations.list(p.user).isEmpty()); // still a draft
  }

  @Test void restartAfterLostGroupAndLostFinish() throws Exception {
    var comparison=fixture(2001);
    var x=RowCsvVersionTest.example("01-new");
    var progress=(ObjectNode)x.get("opened");
    var result=(ObjectNode)x.get("result");
    var key=CsvComparisons.Key.of(comparison.start);
    var manifest=comparison.groups((n,g)->{});
    var counts=result.withObject("/counts");
    counts.put("rows",2001).put("represented",2001).put("new",2001).put("heldRows",0);
    var pin=result.deepCopy();
    pin.remove(List.of("state","comparisonHash"));
    pin.put("groupsHash",manifest.hash()).set("start",comparison.start);
    result.put("comparisonHash",hash(pin));
    var lost=new AtomicBoolean();
    CsvComparisons.Udp peer=(opening,op,request)->{
      sends.incrementAndGet();
      switch(op) {
        case "start": return progress;
        case "group":
          int n=request.get("groupNo").intValue();
          received.add(n);
          progress.withArray("received").addObject().put("groupNo",n).set("itemsHash",request.get("itemsHash"));
          if(n==2 && !lost.getAndSet(true)) throw new CsvComparisons.Wait("SERVICE_UNAVAILABLE",Duration.ofHours(2));
          return progress;
        case "resume":
          var page=progress.deepCopy();
          var pairs=page.putArray("received");
          for(var pair:progress.get("received")) if(pair.get("groupNo").asInt()>request.get("after").asInt()) pairs.add(pair);
          return page;
        case "finish":
          assertEquals(manifest.finish(progress.get("comparisonRef").asText()),request);
          throw new CsvComparisons.Wait("RECONCILE",Duration.ZERO);
        case "lookup": return result;
        case "differences":
          ObjectNode pageOne=x.at("/pages/0").deepCopy();
          pageOne.set("comparisonHash",result.get("comparisonHash"));
          return pageOne;
        default: throw new AssertionError(op);
      }
    };
    var a=worker(peer);
    a.save(comparison);
    a.save(comparison);
    for(int i=0;i<3;i++) assertTrue(a.step(key));
    assertEquals("WAITING",a.status(key).get("state").asText());
    var b=worker(peer);
    now.updateAndGet(t->t.plusSeconds(7199));
    assertFalse(b.step(key));
    now.updateAndGet(t->t.plusSeconds(1));
    for(int i=0;i<3;i++) assertTrue(b.step(key));
    now.updateAndGet(t->t.plusSeconds(120));
    assertTrue(worker(peer).step(key));
    assertEquals("READY",b.status(key).get("state").asText());
    assertEquals(List.of(1,2,3),received);
    assertEquals(7,sends.get());
    String digest=result.get("comparisonHash").asText();
    assertEquals(2,a.differences(key,digest,0,2,person).orElseThrow().get("nextOffset").intValue());
    assertFalse(b.step(key));
    assertTrue(b.differences(key,digest,0,2,person).isPresent());
    assertEquals(9,sends.get());
    assertFalse(b.job(key).log.has("page"));
    allowed.set(false);
    assertThrows(SecurityException.class,()->a.differences(key,digest,0,2,person));
  }

  @Test void resumeCursorAndReceivedSetSurviveRestart() throws Exception {
    var comparison=fixture(2001);
    var key=CsvComparisons.Key.of(comparison.start);
    var opened=(ObjectNode)RowCsvVersionTest.example("01-new").get("opened");
    var pairs=JSON.createArrayNode();
    comparison.groups((n,g)->pairs.addObject().put("groupNo",n).set("itemsHash",g.get("itemsHash")));
    var first=opened.deepCopy().put("more",true);
    first.putArray("received").add(pairs.get(0));
    var last=opened.deepCopy();
    last.putArray("received").add(pairs.get(2));
    var a=worker((opening,op,request)->first);
    a.save(comparison);
    assertTrue(a.step(key));
    var b=worker((opening,op,request)->{
      assertEquals("resume",op);
      assertEquals(1,request.get("after").intValue());
      return last;
    });
    assertTrue(b.step(key));
    var c=worker((opening,op,request)->{
      assertEquals("group",op);
      assertEquals(2,request.get("groupNo").intValue());
      var progress=opened.deepCopy();
      progress.set("received",pairs);
      return progress;
    });
    assertTrue(c.step(key));
    var finalWorker=worker((opening,op,request)->{
      assertEquals("finish",op);
      assertEquals(hash(pairs),request.get("groupsHash").asText());
      throw new SecurityException();
    });
    assertTrue(finalWorker.step(key));
    assertEquals("CSV_AUTHORITY",a.status(key).get("code").asText());
  }

  @Test void exclusiveClaimRevocationAndLateReply() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    var opened=RowCsvVersionTest.example("01-new").get("opened");
    var started=new CountDownLatch(1);
    var release=new CountDownLatch(1);
    var a=worker((opening,op,request)->{
      started.countDown();
      try { assertTrue(release.await(10,TimeUnit.SECONDS)); }
      catch(InterruptedException e) { throw new AssertionError(e); }
      return opened;
    });
    a.save(comparison);
    var b=worker((opening,op,request)->{ throw new AssertionError(); });
    try(var pool=Executors.newSingleThreadExecutor()) {
      var pending=pool.submit(()->a.step(key));
      try {
        assertTrue(started.await(10,TimeUnit.SECONDS));
        assertFalse(b.step(key));
        b.cancel(key);
      } finally { release.countDown(); }
      pending.get(10,TimeUnit.SECONDS);
    }
    assertEquals("CSV_CANCELLED",a.status(key).get("code").asText());
    assertFalse(b.step(key));
  }

  @Test void pauseSurvivesRestartAndAuthorityIsCheckedAgain() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    CsvComparisons.Udp absent=(opening,op,request)->{
      sends.incrementAndGet();
      throw new CsvComparisons.Wait("RATE_LIMITED",Duration.ofHours(3));
    };
    var a=worker(absent);
    a.save(comparison);
    a.step(key);
    assertEquals("RATE_LIMITED",a.status(key).get("code").asText());
    allowed.set(false);
    now.updateAndGet(t->t.plusSeconds(10801));
    worker(absent).step(key);
    allowed.set(true);
    assertEquals("BLOCKED",a.status(key).get("state").asText());
    assertEquals(1,sends.get());
  }

  @Test void theStatusOfAnAnswerComesBeforeItsCode() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    var failure=new AtomicReference<RuntimeException>();
    var a=worker((opening,op,request)->{ throw failure.get(); });
    a.save(comparison);
    checkpoint=db.sql("select checkpoint from ouf_onboarding.csv_comparison where practice_id=:p").param("p",key.practice())
        .query(String.class).single();
    var later=Map.<String,Object>of("retryAfter",7200);
    for(int status:List.of(500,502,503,504,429,425,408)) for(String code:List.of("CSV_KEY_CHANGE","CSV_BASE_CHANGED","UNKNOWN"))
      for(var asked:List.of(Map.<String,Object>of(),later)) {
        failure.set(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
            org.springframework.http.HttpStatus.valueOf(status),code,"no",asked));
        waits(a,key,status==429?"RATE_LIMITED":"SERVICE_UNAVAILABLE",asked.isEmpty()?5:7200);
      }
    failure.set(new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",Duration.ofHours(2),null,null,null,503));
    waits(a,key,"SERVICE_UNAVAILABLE",7200);
    failure.set(new RowDelivery.Transient(7200,429));
    waits(a,key,"RATE_LIMITED",7200);
    for(var cause:List.of(new java.net.http.HttpTimeoutException("lost"),new java.net.ConnectException(),
        new java.io.IOException("reset"))) {
      failure.set(new org.springframework.web.client.ResourceAccessException("lost",cause));
      waits(a,key,"SERVICE_UNAVAILABLE",5);
    }
    failure.set(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
        org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,"CSV_KEY_CHANGE","no",later));
    now.updateAndGet(t->t.plusSeconds(7200));
    assertTrue(a.step(key));
    assertEquals("BLOCKED",a.status(key).get("state").asText());
    assertEquals("CSV_KEY_CHANGE",a.status(key).get("code").asText());
  }

  private String checkpoint;
  private void waits(CsvComparisons a,CsvComparisons.Key key,String code,long seconds) {
    now.updateAndGet(t->t.plusSeconds(7201));
    // Each failure is alone: the finite budget has its own proof.
    db.sql("update ouf_onboarding.csv_comparison set checkpoint=:log,due_at=:now where practice_id=:p")
        .param("log",checkpoint).param("now",java.sql.Timestamp.from(now.get())).param("p",key.practice()).update();
    assertTrue(a.step(key));
    var status=a.status(key);
    assertEquals("WAITING",status.get("state").asText());
    assertEquals(code,status.get("code").asText());
    long wait=Duration.between(now.get(),Instant.parse(status.get("retryAt").asText())).toSeconds();
    assertTrue(wait>=seconds && wait<=seconds+2,"wait "+wait);
  }

  @Test void automaticWaitNeedsNoHumanRenewal() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    var actor=new PrincipalContext("author",comparison.start.get("tenant").asText(),
        PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",Set.of());
    CsvComparisons.Authority decisions=new CsvComparisons.Authority() {
      public void check(JsonNode opening,JsonNode page) {}
      public boolean permits(PrincipalContext principal,CsvComparisons.Key scope,CsvComparisons.Renewal renewal) {
        return actor.equals(principal) && key.equals(scope);
      }
    };
    CsvComparisons.Udp absent=(opening,op,request)->{ throw new CsvComparisons.Wait("SERVICE_UNAVAILABLE",Duration.ZERO); };
    var a=new CsvComparisons(db,tx,absent,decisions,now::get);
    a.save(comparison);
    a.step(key);
    now.updateAndGet(t->t.plus(Duration.ofHours(48)));
    a.step(key);
    var renewal=new CsvComparisons.Renewal(a.status(key).get("version").asLong(),UUID.randomUUID().toString(),"test",2,600);
    assertThrows(IllegalArgumentException.class,()->a.renew(key,actor,renewal));
    assertTrue(a.status(key).at("/budget/alertOpen").asBoolean());
    now.updateAndGet(t->t.plusSeconds(900));
    assertTrue(worker(absent).step(key));
    assertEquals("WAITING",a.status(key).get("state").asText());
    assertEquals(3,a.status(key).at("/budget/attempts").asInt());
    assertFalse(a.step(key));
    var decision=new CsvComparisons.Renewal(a.status(key).path("version").asLong(),
        UUID.randomUUID().toString(),"RETRY_AFTER_SERVICE_RECOVERY",32,3600);
    var due=a.status(key).get("retryAt");
    a.renew(key,actor,decision);
    new CsvComparisons(db,tx,absent,decisions,now::get).renew(key,actor,decision);
    assertEquals(due,a.status(key).get("retryAt"));
    assertEquals(3,a.status(key).at("/budget/priorAttempts").asLong());
    assertEquals(decision.version()+1,a.status(key).path("version").asLong());
    assertThrows(IllegalArgumentException.class,()->a.renew(key,actor,new CsvComparisons.Renewal(
        decision.version(),decision.decisionRef(),decision.reason(),33,3600)));
  }

  private record Peer(ObjectNode opened,ObjectNode result,JsonNode page) {
    JsonNode answer(String op,JsonNode request) {
      if(op.equals("group")) opened.withArray("received").addObject().put("groupNo",request.get("groupNo").intValue())
          .set("itemsHash",request.get("itemsHash"));
      return switch(op) {
        case "start","group","resume" -> opened;
        case "differences" -> page;
        default -> result;
      };
    }
  }

  private static Peer peer(CsvComparison comparison) throws Exception {
    var x=RowCsvVersionTest.example("01-new");
    var result=(ObjectNode)x.get("result");
    var manifest=comparison.groups((n,g)->{});
    result.withObject("/counts").put("new",manifest.counts().get("represented").intValue()).setAll((ObjectNode)manifest.counts());
    var pin=result.deepCopy();
    pin.remove(List.of("state","comparisonHash"));
    pin.put("groupsHash",manifest.hash()).set("start",comparison.start);
    result.put("comparisonHash",hash(pin));
    var page=((ObjectNode)x.at("/pages/0")).putNull("nextOffset");
    page.set("comparisonHash",result.get("comparisonHash"));
    return new Peer((ObjectNode)x.get("opened"),result,page);
  }

  @Test void aNeighbourAbsentForDaysNeedsNobody() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    var present=peer(comparison);
    var up=new AtomicBoolean();
    CsvComparisons.Udp udp=(opening,op,request)->{
      sends.incrementAndGet();
      if(!up.get()) throw new CsvComparisons.Wait("SERVICE_UNAVAILABLE",Duration.ZERO);
      return present.answer(op,request);
    };
    var a=worker(udp);
    a.save(comparison);
    a.step(key);
    now.updateAndGet(t->t.plus(Duration.ofHours(48)));
    a.step(key);
    assertEquals("WAITING",a.status(key).get("state").asText());
    int before=sends.get();
    now.updateAndGet(t->t.plus(Duration.ofMinutes(14)));
    assertFalse(worker(udp).step(key));
    now.updateAndGet(t->t.plus(Duration.ofMinutes(1)));
    assertTrue(worker(udp).step(key));
    assertEquals(before+1,sends.get());
    assertEquals("WAITING",a.status(key).get("state").asText()); // the incident stays visible
    assertFalse(a.step(key));
    up.set(true);
    now.updateAndGet(t->t.plus(Duration.ofMinutes(75)));
    for(int i=0;i<3;i++) assertTrue(worker(udp).step(key));
    var status=a.status(key);
    assertEquals("READY",status.get("state").asText());
    assertEquals(1,status.at("/budget/session").asInt());
    assertEquals(3,status.at("/budget/priorAttempts").asInt());
    assertFalse(status.at("/budget/alertOpen").asBoolean());
  }

  @Test void aClosedIncidentDoesNotStopTheReviewDaysLater() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    var present=peer(comparison);
    var lost=new AtomicBoolean();
    var a=worker((opening,op,request)->{
      if(op.equals("group") && !lost.getAndSet(true)) throw new CsvComparisons.Wait("SERVICE_UNAVAILABLE",Duration.ZERO);
      return present.answer(op,request);
    });
    a.save(comparison);
    a.step(key);
    a.step(key);
    now.updateAndGet(t->t.plusSeconds(60));
    for(int i=0;i<3;i++) assertTrue(a.step(key));
    assertEquals("READY",a.status(key).get("state").asText());
    now.updateAndGet(t->t.plus(Duration.ofDays(3)));
    String digest=a.status(key).at("/result/comparisonHash").asText();
    assertTrue(a.differences(key,digest,0,2,person).isPresent());
    var denied=worker((opening,op,request)->{throw new SecurityException();});
    assertThrows(SecurityException.class,()->denied.differences(key,digest,0,2,person));
    assertThrows(IllegalArgumentException.class,()->denied.differences(key,digest+"0",0,2,person));
    assertEquals("READY",a.status(key).get("state").asText());
  }

  @Test void aRepeatedFailureAfterReconciliationKeepsItsBudget() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    var present=peer(comparison);
    var a=worker((opening,op,request)->{
      if(op.equals("group")) throw new CsvComparisons.Wait("SERVICE_UNAVAILABLE",Duration.ZERO);
      return present.answer(op,request);
    });
    a.save(comparison);
    a.step(key);
    for(int i=0;i<3;i++) {
      assertTrue(a.step(key)); // group
      now.updateAndGet(t->t.plusSeconds(1000));
      assertTrue(a.step(key)); // resume
    }
    assertEquals(3,a.status(key).at("/budget/attempts").asInt());
  }

  @Test void conflictingAcknowledgementBlocksWithoutDisclosure() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    var x=RowCsvVersionTest.example("01-new");
    var progress=x.get("progress");
    var a=worker((opening,op,request)->progress);
    a.save(comparison);
    assertTrue(a.step(key));
    assertEquals("CSV_GROUP_CONFLICT",a.status(key).get("code").asText());
    assertFalse(a.status(key).has("identityPlan"));
    assertFalse(a.step(key));
  }

  @Test void restartPreservesTheRetryFloor() throws Exception {
    var comparison=fixture(2);
    var key=CsvComparisons.Key.of(comparison.start);
    CsvComparisons.Udp absent=(opening,op,request)->{ throw new CsvComparisons.Wait("SERVICE_UNAVAILABLE",Duration.ZERO); };
    var a=worker(absent);
    a.save(comparison);
    a.step(key);
    now.updateAndGet(t->t.plus(Duration.ofHours(24)));
    worker(absent).step(key);
    a.save(comparison);
    assertEquals("WAITING",a.status(key).get("state").asText());
    assertFalse(a.step(key));
  }
}
