package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingTest.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.ReferenceDiscoveryTest.fixture;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.test.util.ReflectionTestUtils;

/** Same PostgreSQL harness as the CSV review. Remote owners only are simulated. */
class ReferencePostgresTest extends RowCsvPracticeFixture {
  @org.junit.jupiter.api.AfterEach void resetExecution() {
    ReflectionTestUtils.setField(csv,"execution",configured);
  }

  @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void correctionReplayAndLostReceiptAcrossWorkers(boolean publish) throws Exception {
    var p=new Practice(6);
    p.propose();
    p.pages();
    p.attest();
    p.prepare();
    var actor=new PrincipalContext("author",p.tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(ManagedOnboardingReviewService.READ,ManagedOnboardingReviewService.PREPARE,RowModelService.REVIEW,
        "ouf.semantic.propose","ouf.semantic.review","ouf.semantic.review.prepare","ouf.semantic.proposal.read",
        "ouf.semantic.approval.request","ouf.semantic.approve","ouf.semantic.publish"),new PrincipalContext.IdentityClaims(Set.of(),"acr",Set.of(),Instant.now()));
    var human=new CsvHuman.Reviewer(actor,"ths",Instant.now().plusSeconds(120));
    var signer=mock(CsvHumanDelegation.class);
    var review=new ReferenceReview(db,tx,csv,channel,signer,null);
    var practice=p.scope.practiceRef();
    var def=fixture("definition");
    def.set("domain",p.basis.at("/plan/roots/record"));
    var candidate=(ObjectNode)fixture("ReferenceCandidatesPageV1").at("/items/0");
    candidate.putArray("from").add(p.basis.at("/plan/leaves/1/target/propertyIri"));
    var keys=fixture("ReferenceKeysPageV1");
    var available=new java.util.concurrent.atomic.AtomicBoolean();
    var semantic=new RowCsvTermCommandsTest.Semantic() {
      @Override public com.fasterxml.jackson.databind.JsonNode command(String op,String k,ObjectNode doc) {
        assertFalse(doc.toString().contains("Ombra"));
        var result=super.command(op,k,doc);
        if("create".equals(op)) def.put("revisionId",result.path("revisionId").asText())
            .put("definitionId",result.path("artifactId").asText());
        if(submitted) ((ObjectNode)card.at("/items/0")).set("definition_json",def);
        return result;
      }
    };
    review.preparation=new ReferencePreparation(db,csv,"https://v.invalid/definitions/","municipality","semantic-office");
    var event=new AtomicReference<ObjectNode>();
    var supersede=new java.util.concurrent.atomic.AtomicBoolean();
    when(channel.reference(eq(p.tenant),eq(p.id),anyString(),any(),anyBoolean(),any(),any())).thenAnswer(call->{
      ObjectNode body=call.getArgument(3);
      String op=call.getArgument(2);
      assertFalse(body.has("samples") || canonical(body).contains("Ombra"));
      if(op.equals(RowControlGateway.DEFINITION)) {
        if(body.has("contract")) {
          assertEquals("ReferenceCandidatesV1",body.path("contract").asText());
          assertFalse(body.toString().contains(p.id));
          var item=candidate.deepCopy().put("definitionHash",hash(def)).set("definitionId",def.get("definitionId"));
          ObjectNode choice=(ObjectNode)item;
          if(publish && semantic.decisions==0) {
            var draft=def.deepCopy();
            draft.remove(List.of("definitionId","revisionId","version"));
            choice.put("state","PROPOSABLE").putNull("definitionHash").putNull("definitionId").putNull("definitionVersion").set("draft",draft);
          }
          var result=fixture("ReferenceCandidatesPageV1").put("catalogHash",hash(choice));
          result.putArray("items").add(choice);
          return result;
        }
        assertTrue(!publish || semantic.decisions==1);
        return JSON.createObjectNode().put("definitionHash",hash(def)).set("definition",def);
      }
      if(op.equals(RowControlGateway.PREVIEW)) {
        assertEquals("ReferenceKeysV1",body.path("contract").asText());
        assertNotNull(call.getArgument(6));
        var page=keys.deepCopy();
        if(!available.get()) page.putArray("items");
        return page;
      }
      if(!(boolean)call.getArgument(4)) {
        assertTrue(call.<java.util.function.BooleanSupplier>getArgument(5).getAsBoolean());
        assertTrue(event.compareAndSet(null,body));
        throw new RowDelivery.Transient(7200,503);
      }
      assertEquals(ReferenceDelivery.lookup(event.get()),body);
      if(supersede.compareAndSet(true,false))
        db.sql("update ouf_onboarding.csv_reference_delivery set fence=gen_random_uuid() where event_id=?")
            .param(UUID.fromString(body.path("eventId").asText())).update();
      var receipt=JSON.createObjectNode().put("eventId",body.get("eventId").asText()).put("bodyHash",body.get("bodyHash").asText())
          .put("duplicate",true).put("applied",true).put("receiptRef",UUID.randomUUID().toString());
      receipt.putObject("state").put("ruleId",event.get().at("/binding/ruleId").asText()).put("version",1)
          .putNull("activeVersion").put("status","WAITING_TARGET").putNull("code");
      return receipt;
    });
    assertThrows(SecurityException.class,()->review.list(new CsvHuman.Reviewer(p.user,"ths",Instant.MAX),practice));
    assertTrue(review.list(human,practice).path("items").isEmpty());
    available.set(true);
    var questions=review.list(human,practice);
    assertTrue(semantic.drafts.isEmpty());
    assertEquals("PROPOSED",questions.at("/items/0/state").asText());
    var b=fixture("ReferenceLocalPreviewV1").put("expectedVersion",questions.path("expectedVersion").intValue())
        .put("revision",questions.path("revision").intValue()).put("ruleId",questions.at("/items/0/ruleId").asText())
        .put("optionId",questions.at("/items/0/options/0/optionId").asText());
    assertThrows(IllegalArgumentException.class,()->review.preview(human,practice,raw(b.deepCopy().put("optionId",UUID.randomUUID().toString()))));
    if(publish) {
      var prepare=b.deepCopy().retain("ruleId","optionId","revision","expectedVersion")
          .put("contract","ReferencePrepareV1").put("commandKey",UUID.randomUUID().toString());
      assertEquals("READY",review.prepare(human,practice,raw(prepare),semantic).path("state").asText());
    }
    var first=review.preview(human,practice,raw(b));
    assertEquals("Ombra 0",first.at("/examples/0/values/0").asText());
    var c=JSON.createObjectNode().put("commandKey",UUID.randomUUID().toString()).put("decision","CONFIRM")
        .put("expectedVersion",first.get("expectedVersion").intValue()).put("revision",b.get("revision").intValue())
        .put("ruleId",b.get("ruleId").asText()).put("previewHash",first.get("previewHash").asText());
    db.sql("update ouf_onboarding.csv_reference_preview set expires_at=clock_timestamp() where practice_id=?")
        .param(practice).update();
    assertEquals("REFERENCE_PREVIEW_EXPIRED",
        assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(c))).getMessage());
    b.put("separator","|");
    var corrected=review.preview(human,practice,raw(b));
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(c)));
    c.set("previewHash",corrected.get("previewHash"));
    available.set(false);
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(c),semantic));
    available.set(true);
    if(publish) {
      semantic.lost="decision";
      assertEquals("RECONCILING",review.decide(human,practice,raw(c),semantic).path("state").asText());
      db.sql("update ouf_onboarding.csv_reference_work set due=clock_timestamp() where practice_id=?").param(practice).update();
    }
    ObjectNode approved;
    if(!publish) {
      var start=new java.util.concurrent.CyclicBarrier(2);
      var other=c.deepCopy().put("commandKey",UUID.randomUUID().toString());
      try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var results=List.of(c,other).stream().map(command->pool.submit(()->{
          start.await(5,java.util.concurrent.TimeUnit.SECONDS);
          try { return review.decide(human,practice,raw(command),semantic); }
          catch(IllegalArgumentException | RowDelivery.Transient conflict) { return (ObjectNode)null; }
        })).toList();
        var left=results.get(0).get();
        var right=results.get(1).get();
        assertNotEquals(left==null,right==null);
        if(left==null) c.set("commandKey",other.get("commandKey"));
        approved=left==null?right:left;
      }
    } else {
      var restarted=new ReferenceReview(db,tx,csv,channel,signer,null);
      restarted.preparation=new ReferencePreparation(db,csv,"https://v.invalid/definitions/","municipality","semantic-office");
      approved=restarted.decide(human,practice,raw(c),semantic);
    }
    assertEquals(publish?1:0,semantic.decisions);
    var second=c.deepCopy().put("commandKey",UUID.randomUUID().toString());
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(second)));
    assertEquals("APPROVED",approved.get("state").asText());
    assertEquals(approved,review.decide(human,practice,raw(c)));
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(c.put("decision","REVOKE"))));
    var ref=UUID.fromString(approved.get("decisionRef").asText());
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertNotNull(event.get());
    assertFalse(canonical(event.get()).contains("Ombra"));
    assertEquals(1,db.sql("""
        update ouf_onboarding.csv_reference_delivery set due=clock_timestamp(),created_at=clock_timestamp()-interval '4 hours'
        where decision_ref=? and lookup_required and state='WAITING' and due>clock_timestamp()+interval '119 minutes'
        """).param(ref).update());
    db.sql("update ouf_onboarding.csv_reference_delivery set attempts=128 where decision_ref=?").param(ref).update();
    var delivery=new ReferenceDelivery(db,channel,signer,csv);
    delivery.drain();
    assertEquals("PAUSED_EXHAUSTED",db.sql("select budget_state from ouf_onboarding.csv_reference_delivery where decision_ref=?")
        .param(ref).query(String.class).single());
    var renewal=JSON.createObjectNode().put("version",0).put("revision",b.path("revision").asInt())
        .put("decisionRef",UUID.randomUUID().toString()).put("reason","RETRY_RECONCILIATION").put("attempts",4).put("seconds",600);
    delivery.renew(human,practice,ref,raw(renewal));
    assertThrows(IllegalArgumentException.class,()->delivery.renew(human,practice,ref,raw(renewal)));
    supersede.set(true);
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertEquals(1,db.sql("""
        update ouf_onboarding.csv_reference_delivery set due=clock_timestamp()
        where decision_ref=? and receipt is null and fence is not null and attempts=1 and lookup_required
        """).param(ref).update());
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertEquals("DELIVERED",review.list(human,practice).at("/items/0/state").asText());
    assertEquals(1,db.sql("""
        select count(*) from ouf_onboarding.csv_reference_delivery join ouf_onboarding.csv_reference_decision using(decision_ref)
        where tenant_id=?
        """).param(p.tenant).query(Integer.class).single());
  }

  private static byte[] raw(ObjectNode doc) { return canonical(doc).getBytes(StandardCharsets.UTF_8); }
}
