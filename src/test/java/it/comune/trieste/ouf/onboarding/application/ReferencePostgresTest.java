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
    ReflectionTestUtils.setField(csv,"referencesEnabled",false);
  }

  private static ObjectNode[] reads(RowCsvPractice csv,Practice p) {
    var args=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("view","ROW_MODEL").put("batchId",p.batch());
    args.set("unitProfileRef",p.open.get("unitProfileRef"));
    return new ObjectNode[]{CodelistChatProjection.workflow(csv.read(p.user,p.id,p.scope.practiceRef())),
        csv.row(p.user,p.scope,args)};
  }

  private static void pending(RowCsvPractice csv,Practice p,boolean expected) {
    for(var read:reads(csv,p)) assertEquals(JSON.getNodeFactory().booleanNode(expected),read.get("referenceReviewPending"));
  }

  @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void correctionReplayAndLostReceiptAcrossWorkers(boolean publish) throws Exception {
    var p=new Practice(6);
    p.propose();
    p.pages();
    p.attest();
    p.prepare();
    exercise(this,p,publish,null,null);
  }

  interface Promotion {
    void publish() throws Exception;
    UUID replaceTwice() throws Exception;
  }

  static void exercise(RowCsvPracticeFixture context,Practice p,boolean publish,Promotion promotion,
                       org.springframework.beans.factory.ObjectProvider<CsvVersionAuthority> authority) throws Exception {
    var csv=context.csv;
    var db=context.db;
    var channel=context.channel;
    var tx=context.tx;
    var actor=new PrincipalContext("author",p.tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(ManagedOnboardingReviewService.READ,ManagedOnboardingReviewService.PREPARE,RowModelService.REVIEW,
        "ouf.semantic.propose","ouf.semantic.review","ouf.semantic.review.prepare","ouf.semantic.proposal.read",
        "ouf.semantic.approval.request","ouf.semantic.approve","ouf.semantic.publish"),new PrincipalContext.IdentityClaims(Set.of(),"acr",Set.of(),Instant.now()));
    var human=new CsvHuman.Reviewer(actor,"ths",Instant.now().plusSeconds(120));
    var signer=mock(CsvHumanDelegation.class);
    var review=new ReferenceReview(db,tx,csv,channel,signer,null);
    ReflectionTestUtils.setField(review,"correspondences",authority);
    var practice=p.scope.practiceRef();
    var def=fixture("definition");
    def.set("domain",p.basis.at("/plan/roots/record"));
    var candidate=(ObjectNode)fixture("ReferenceCandidatesPageV1").at("/items/0");
    candidate.putArray("from").add(p.basis.at("/plan/leaves/1/target/propertyIri"));
    var keys=fixture("ReferenceKeysPageV1");
    var scanned=new java.util.concurrent.atomic.AtomicInteger();
    var available=new java.util.concurrent.atomic.AtomicBoolean();
    var beforeSend=new java.util.concurrent.atomic.AtomicBoolean(publish);
    var firstKey=new AtomicReference<String>();
    var semantic=new RowCsvTermCommandsTest.Semantic() {
      boolean interrupt=promotion==null && publish;
      @Override public com.fasterxml.jackson.databind.JsonNode card(String id) {
        if(interrupt && db.sql("""
            select exists(select from ouf_onboarding.csv_reference_preparation p
              join ouf_onboarding.csv_reference_option o using(option_id)
              where o.practice_id=? and intent_key is not null and not completed
                and (document::jsonb->'sent') is null)
            """).param(practice).query(Boolean.class).single()) {
          interrupt=false;
          throw new RowCsvTermCommands.Refusal("WAITING",Duration.ZERO);
        }
        return super.card(id);
      }
      @Override public com.fasterxml.jackson.databind.JsonNode command(String op,String k,ObjectNode doc) {
        assertFalse(doc.toString().contains("Ombra"));
        if("create".equals(op)) {
          if(beforeSend.compareAndSet(true,false)) {
            firstKey.set(k);
            throw new RowCsvTermCommands.Refusal("WAITING",Duration.ZERO);
          }
          assertEquals(firstKey.get(),k);
        }
        var result=super.command(op,k,doc);
        if("create".equals(op)) def.put("revisionId",result.path("revisionId").asText())
            .put("definitionId",result.path("artifactId").asText());
        if(submitted) ((ObjectNode)card.at("/items/0")).set("definition_json",def);
        return result;
      }
    };
    review.preparation=new ReferencePreparation(db,csv,"https://v.invalid/definitions/","municipality","semantic-office");
    var refused=new java.util.concurrent.atomic.AtomicBoolean(!publish);
    var event=new AtomicReference<ObjectNode>();
    var supersede=new java.util.concurrent.atomic.AtomicBoolean();
    var down=new java.util.concurrent.atomic.AtomicBoolean();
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
        else if(publish) {
          var second=((ObjectNode)page.at("/items/0")).deepCopy().put("keyId",hash(candidate));
          page.withArray("items").add(second);
        }
        else if(!publish && !body.hasNonNull("targetType") && scanned.get()<130) {
          scanned.incrementAndGet();
          int offset=body.hasNonNull("cursor")?Integer.parseInt(body.get("cursor").asText()):0;
          if(offset<128) {
            var item=page.at("/items/0").deepCopy();
            var items=page.putArray("items");
            for(int i=0;i<50;i++) items.add(((ObjectNode)item).deepCopy().put("sourceId",p.id)
                .put("keyId",hash(JSON.valueToTree(offset*50+i))));
            page.put("nextCursor",String.valueOf(offset+1));
          }
        }
        return page;
      }
      if(!(boolean)call.getArgument(4)) {
        assertTrue(call.<java.util.function.BooleanSupplier>getArgument(5).getAsBoolean());
        assertTrue(event.compareAndSet(null,body));
        if(refused.get()) throw new IllegalArgumentException("REFERENCE_VERSION_CONFLICT");
        throw new RowDelivery.Transient(7200,503);
      }
      assertEquals(ReferenceDelivery.lookup(event.get()),body);
      if(down.get()) throw new RowDelivery.Transient(5,503);
      if(refused.get()) return body.deepCopy().retain("eventId","bodyHash").put("status","ABSENT").putNull("state");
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
    var discovery=new ReferenceWork(db,csv.referenceCard(actor,practice,false),"DISCOVER");
    discovery.reserve();
    discovery.failed(new RowDelivery.Transient(7200,503));
    assertEquals("WAITING",review.list(human,practice).path("state").asText());
    tx.executeWithoutResult(status->{
      db.sql("""
          update ouf_onboarding.csv_reference_work set attempts=128,began=clock_timestamp()-interval '2 days',
            due=clock_timestamp() where practice_id=? and operation='DISCOVER'
          """).param(practice).update();
      assertEquals("NEEDS_REVIEW",review.list(human,practice).path("state").asText());
      assertTrue(db.sql("""
          select incident_open from ouf_onboarding.csv_reference_dependency_impact
          where tenant_id=? and dependency='ONBOARDING'
          """).param(p.tenant).query(Boolean.class).single());
      status.setRollbackOnly();
    });
    db.sql("update ouf_onboarding.csv_reference_work set due=clock_timestamp() where practice_id=?").param(practice).update();
    var readerProof=ReferenceDelivery.proof(actor);
    readerProof.putArray("scopes").add(ManagedOnboardingReviewService.READ).add(ManagedOnboardingReviewService.PREPARE);
    var reader=new CsvHuman.Reviewer(ReferenceDelivery.principal(readerProof),"ths",human.expiresAt());
    assertTrue(review.list(reader,practice).path("items").isEmpty());
    assertThrows(SecurityException.class,()->review.decide(reader,practice,raw(fixture("decision"))));
    assertTrue(review.list(human,practice).path("items").isEmpty());
    var original=reads(csv,p);
    ReflectionTestUtils.setField(csv,"referencesEnabled",true);
    pending(csv,p,false);
    available.set(true);
    if(!publish) {
      assertEquals("WAITING",review.list(human,practice).path("state").asText());
      db.sql("update ouf_onboarding.csv_reference_work set due=clock_timestamp() where practice_id=?").param(practice).update();
    }
    var questions=review.list(human,practice);
    if(!publish) assertEquals(130,scanned.get());
    assertTrue(semantic.drafts.isEmpty());
    assertEquals("PROPOSED",questions.at("/items/0/state").asText());
    pending(csv,p,true);
    ReflectionTestUtils.setField(csv,"referencesEnabled",false);
    var disabled=reads(csv,p);
    for(int i=0;i<original.length;i++) {
      assertFalse(original[i].has("referenceReviewPending"));
      assertArrayEquals(RowModelService.csvBytes(original[i]),RowModelService.csvBytes(disabled[i]));
    }
    ReflectionTestUtils.setField(csv,"referencesEnabled",true);
    for(String change:List.of("tenant_id='other'","review_version=review_version-1","review_revision=review_revision+1",
        "review_until=clock_timestamp()")) {
      tx.executeWithoutResult(status->{
        db.sql("update ouf_onboarding.csv_reference_work set "+change+" where practice_id=? and operation='DISCOVER'")
            .param(practice).update();
        pending(csv,p,false);
        status.setRollbackOnly();
      });
    }
    pending(csv,p,true);
    available.set(false);
    assertTrue(review.list(human,practice).path("items").isEmpty());
    pending(csv,p,false);
    available.set(true);
    questions=review.list(human,practice);
    pending(csv,p,true);
    var b=fixture("ReferenceLocalPreviewV1").put("expectedVersion",questions.path("expectedVersion").intValue())
        .put("revision",questions.path("revision").intValue()).put("ruleId",questions.at("/items/0/ruleId").asText())
        .put("optionId",questions.at("/items/0/options/0/optionId").asText());
    assertThrows(IllegalArgumentException.class,()->review.preview(human,practice,raw(b.deepCopy().put("optionId",UUID.randomUUID().toString()))));
    if(publish) {
      var prepare=b.deepCopy().retain("ruleId","optionId","revision","expectedVersion")
          .put("contract","ReferencePrepareV1").put("commandKey",UUID.randomUUID().toString());
      assertEquals("PREPARING",review.prepare(human,practice,raw(prepare),semantic).path("state").asText());
      db.sql("update ouf_onboarding.csv_reference_work set due=clock_timestamp() where practice_id=?").param(practice).update();
      assertEquals("CONFIRM_RETRY",assertThrows(RowCsvTermCommands.Refusal.class,
          ()->review.prepare(human,practice,raw(prepare),semantic)).reason);
      assertTrue(semantic.drafts.isEmpty());
      prepare.put("commandKey",UUID.randomUUID().toString());
      assertEquals("READY",review.prepare(human,practice,raw(prepare),semantic).path("state").asText());
      // A second offer of the same shape reuses the pending batch. Returning
      // to the first option must still use the same one.
      var alternative=questions.at("/items/0/options/1/optionId");
      assertNotEquals(b.get("optionId"),alternative);
      var other=prepare.deepCopy().put("commandKey",UUID.randomUUID().toString());
      other.set("optionId",alternative);
      assertEquals(semantic.batch,review.prepare(human,practice,raw(other),semantic).path("reviewBatchId").asText());
      prepare.put("commandKey",UUID.randomUUID().toString());
      assertEquals(semantic.batch,review.prepare(human,practice,raw(prepare),semantic).path("reviewBatchId").asText());
      assertEquals(1,semantic.drafts.size());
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
      if(promotion!=null) semantic.lost="decision";
      assertEquals("RECONCILING",review.decide(human,practice,raw(c),semantic).path("state").asText());
      assertEquals(promotion==null?0:1,semantic.decisions);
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
      db.sql("update ouf_onboarding.csv_reference_preview set expires_at=clock_timestamp() where practice_id=?").param(practice).update();
      db.sql("update ouf_onboarding.csv_reference_option set expires_at=clock_timestamp() where practice_id=?").param(practice).update();
      var restarted=new ReferenceReview(db,tx,csv,channel,signer,null);
      restarted.preparation=new ReferencePreparation(db,csv,"https://v.invalid/definitions/","municipality","semantic-office");
      var recovery=restarted.list(human,practice);
      assertEquals("Riprendi la decisione",recovery.at("/items/0/options/0/label").asText());
      assertThrows(IllegalArgumentException.class,()->restarted.preview(human,practice,raw(b)));
      var resume=b.deepCopy().retain("ruleId","revision","expectedVersion")
          .put("optionId",recovery.at("/items/0/options/0/optionId").asText())
          .put("contract","ReferencePrepareV1").put("commandKey",UUID.randomUUID().toString());
      assertEquals("PREPARING",restarted.prepare(human,practice,raw(resume),semantic).path("state").asText());
      approved=restarted.decide(human,practice,raw(c),semantic);
    }
    assertEquals(publish?1:0,semantic.decisions);
    var second=c.deepCopy().put("commandKey",UUID.randomUUID().toString());
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(second)));
    assertEquals("APPROVED",approved.get("state").asText());
    assertEquals(approved,review.decide(human,practice,raw(c)));
    pending(csv,p,false);
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(c.put("decision","REVOKE"))));
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertNull(event.get());
    var waiting=UUID.fromString(approved.get("decisionRef").asText());
    assertEquals(1,db.sql("""
        update ouf_onboarding.csv_reference_delivery set due=clock_timestamp()
        where decision_ref=? and state='WAITING' and attempts=0 and not lookup_required and started_at is null
        """).param(waiting).update());
    if(promotion==null) {
      tx.executeWithoutResult(status->{
        p.approve();
        db.sql("set local session_replication_role=replica").update();
        db.sql("update ouf_onboarding.csv_execution set phase='BLOCKED',receipt_id=gen_random_uuid() where practice_id=?")
            .param(practice).update();
        new ReferenceDelivery(db,channel,signer,csv).drain();
        assertNull(event.get());
        assertTrue(db.sql("""
            select refused and not lookup_required and due is null and state='NEEDS_REVIEW'
            from ouf_onboarding.csv_reference_delivery join ouf_onboarding.csv_reference_decision using(decision_ref)
            where decision_ref=?
            """).param(waiting).query(Boolean.class).single());
        status.setRollbackOnly();
      });
      csv.decide(p.user,(UUID)p.review.get("challengeId"),practice,"reject",
          new ManagedOnboardingReviewService.Decision((String)p.review.get("configurationHash"),(int)p.review.get("version")),"test");
      new ReferenceDelivery(db,channel,signer,csv).drain();
      assertNull(event.get());
      assertEquals("Pratica rifiutata",db.sql("""
          select reason from ouf_onboarding.csv_reference_delivery join ouf_onboarding.csv_reference_decision using(decision_ref)
          where decision_ref=? and state='NEEDS_REVIEW' and refused and due is null
          """).param(waiting).query(String.class).single());
      return;
    }
    promotion.publish();
    new ReferenceDelivery(db,channel,signer,csv).drain();
    if(refused.get()) {
      var correctedPage=review.list(human,practice);
      assertEquals("NEEDS_REVIEW",correctedPage.at("/items/0/state").asText());
      b.set("expectedVersion",correctedPage.get("expectedVersion"));
      c.set("expectedVersion",correctedPage.get("expectedVersion"));
      b.set("optionId",correctedPage.at("/items/0/options/0/optionId"));
      var retry=review.preview(human,practice,raw(b));
      c.put("decision","CONFIRM").put("commandKey",UUID.randomUUID().toString()).set("previewHash",retry.get("previewHash"));
      approved=review.decide(human,practice,raw(c),semantic);
      assertEquals(1,approved.get("version").asInt());
      refused.set(false);
      event.set(null);
      new ReferenceDelivery(db,channel,signer,csv).drain();
    }
    var ref=UUID.fromString(approved.get("decisionRef").asText());
    assertNotNull(event.get());
    assertFalse(canonical(event.get()).contains("Ombra"));
    assertEquals(1,db.sql("""
        update ouf_onboarding.csv_reference_delivery set due=clock_timestamp(),started_at=clock_timestamp()-interval '4 hours'
        where decision_ref=? and lookup_required and state='WAITING' and due>clock_timestamp()+interval '119 minutes'
        """).param(ref).update());
    tx.executeWithoutResult(status->{
      db.sql("update ouf_onboarding.csv_reference_delivery set attempts=128,started_at=now()-interval '2 days' where decision_ref=?").param(ref).update();
      down.set(true);
      new ReferenceDelivery(db,channel,signer,csv).drain();
      assertTrue(db.sql("""
          select incident_open and due>clock_timestamp()+interval '899 seconds' and attempts=129 and lookup_required
          from ouf_onboarding.csv_reference_delivery where decision_ref=?
          """).param(ref).query(Boolean.class).single());
      down.set(false);
      db.sql("update ouf_onboarding.csv_reference_delivery set due=clock_timestamp() where decision_ref=?").param(ref).update();
      new ReferenceDelivery(db,channel,signer,csv).drain();
      assertTrue(db.sql("select state='DELIVERED' and not incident_open from ouf_onboarding.csv_reference_delivery where decision_ref=?")
          .param(ref).query(Boolean.class).single());
      status.setRollbackOnly();
    });
    supersede.set(true);
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertEquals(1,db.sql("""
        update ouf_onboarding.csv_reference_delivery set due=clock_timestamp()
        where decision_ref=? and receipt is null and fence is not null and attempts=2 and lookup_required
        """).param(ref).update());
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertEquals("DELIVERED",review.list(human,practice).at("/items/0/state").asText());
    var latest=promotion.replaceTwice();
    if(publish) assertEquals("DELIVERED",review.list(human,latest).at("/items/0/state").asText());
    available.set(false);
    var latestPage=review.list(human,latest);
    var withdrawal=latestPage.at("/items/0/options/0");
    for(String k:List.of("expectedVersion","revision")) {
      b.set(k,latestPage.required(k));
      c.set(k,latestPage.required(k));
    }
    assertEquals("Revoca la regola",withdrawal.path("label").asText());
    var revoke=b.deepCopy().put("optionId",withdrawal.get("optionId").asText()).putNull("separator");
    revoke.putArray("placeholders");
    var checked=review.preview(human,latest,raw(revoke));
    assertTrue(checked.get("examples").isEmpty());
    var withdrawalCommand=c.deepCopy().put("decision","REVOKE").put("commandKey",UUID.randomUUID().toString());
    withdrawalCommand.set("previewHash",checked.required("previewHash"));
    assertEquals("REVOKED",review.decide(human,latest,raw(withdrawalCommand),semantic).path("state").asText());
    // Deliver it here. The queue is shared, and the next case would otherwise send this event first.
    event.set(null);
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertEquals("REVOKE",event.get().get("action").asText());
    assertEquals(publish?2:3,db.sql("""
        select count(*) from ouf_onboarding.csv_reference_delivery join ouf_onboarding.csv_reference_decision using(decision_ref)
        where tenant_id=?
        """).param(p.tenant).query(Integer.class).single());
  }

  @Test void discoveryResumesAfterHoursAndFencesLateResults() throws Exception {
    var p=new Practice(6);
    p.propose();
    p.pages();
    p.attest();
    p.prepare();
    var actor=new PrincipalContext("author",p.tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        p.user.scopes(),new PrincipalContext.IdentityClaims(Set.of(),"acr",Set.of(),Instant.now()));
    var practice=p.scope.practiceRef();
    var card=csv.referenceCard(actor,practice,false);
    var first=new ReferenceWork(db,card,"DISCOVER");
    first.reserve();
    var scope=first.scope(0,"owner","snapshot");
    var step=JSON.createObjectNode().put("stage","VERIFY").put("count",1);
    var choice=fixture("ReferenceCandidatesPageV1");
    first.save(scope,step,choice);
    first.dependency="UDP";
    assertEquals(7200,first.failed(new RowDelivery.Transient(7200,503)));
    assertThrows(RowDelivery.Transient.class,()->new ReferenceWork(db,card,"DISCOVER").reserve());
    assertEquals(1,db.sql("""
        update ouf_onboarding.csv_reference_work set due=clock_timestamp()
        where practice_id=? and operation='DISCOVER' and state='WAITING'
          and due>clock_timestamp()+interval '119 minutes'
        """).param(practice).update());
    var resumed=new ReferenceWork(db,card,"DISCOVER");
    resumed.reserve();
    assertEquals(scope,resumed.scope(0,"owner","snapshot"));
    assertThrows(ReferenceWork.MorePages.class,()->first.save(scope,step.deepCopy().put("stage","COMPLETE"),null));
    assertEquals(List.of(step,choice),resumed.load(scope));
    assertEquals(5,resumed.failed(new ReferenceWork.MorePages()));
    db.sql("update ouf_onboarding.csv_reference_work set due=clock_timestamp() where practice_id=?")
        .param(practice).update();
    var last=new ReferenceWork(db,card,"DISCOVER");
    last.reserve();
    assertEquals(2,db.sql("select attempts from ouf_onboarding.csv_reference_work where practice_id=? and operation='DISCOVER'")
        .param(practice).query(Integer.class).single());
    assertEquals(scope,last.scope(0,"owner","snapshot"));
    last.discovered(Set.of(),null);
    assertTrue(last.load(scope).isEmpty());
  }

  @Test void expiredPageRecoversOnlyTheAdmittedCommand() {
    var actor=new PrincipalContext("author",tenant(),PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
    var page=read(ReferenceBindingTest.PAGE).put("expiresAt",Instant.now().plusSeconds(120).toString()).put("listId",UUID.randomUUID().toString());
    var command=read(CHOICE).put("commandKey",UUID.randomUUID().toString()).put("listId",page.get("listId").asText());
    var doubts=new ReferenceDoubts(db);
    doubts.remember(actor,JSON.createObjectNode(),page);
    var item=doubts.shown(actor,command);
    db.sql("update ouf_onboarding.csv_reference_seen set expires_at=clock_timestamp()-interval '4 hours' where list_id=?")
        .param(UUID.fromString(page.get("listId").asText())).update();
    var restarted=new ReferenceDoubts(db);
    assertEquals(item,restarted.shown(actor,command));
    for(var changed:List.of(command.deepCopy().put("commandKey",UUID.randomUUID().toString()),
        command.deepCopy().put("reason","CONFIRMED_CONTEXT")))
      assertThrows(IllegalArgumentException.class,()->restarted.shown(actor,changed));
    var other=new PrincipalContext("other",actor.tenantId(),PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
    assertThrows(IllegalArgumentException.class,()->restarted.shown(other,command));
  }

  private static byte[] raw(ObjectNode doc) { return canonical(doc).getBytes(StandardCharsets.UTF_8); }
}
