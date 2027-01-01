package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.State.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlanTest.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RowCsvTermCommandsTest {
  private static String id() { return UUID.randomUUID().toString(); }
  private static ObjectNode restart(ObjectNode p) { return parse(canonical(p).getBytes(StandardCharsets.UTF_8)); }
  private static ObjectNode start(int n) {
    var p=plan(input(n),values(n)).put("originRevision",4).put("originBasisHash","a".repeat(64));
    move(p,PREPARING);
    return p;
  }

  static class Semantic implements RowCsvTermCommands.Gateway {
    final String batch=id(), set=id();
    final Map<String,ObjectNode> receipts=new HashMap<>();
    final Map<String,ObjectNode> drafts=new LinkedHashMap<>();
    final ArrayNode group=JSON.createArrayNode();
    final ObjectNode card=JSON.createObjectNode().put("challenge_id",batch).put("kind","REVIEW_BATCH")
        .put("target_content_hash","b".repeat(64)).put("status","OPEN").put("expires_at",Instant.now().plusSeconds(1200).toString());
    boolean submitted;
    int decisions,validations,reads;
    String lost,context;
    ObjectNode batch(String state) {
      return JSON.createObjectNode().put("kind","REVIEW_BATCH").put("reviewContextRef",context)
          .put("reviewBatchId",batch).put("version","d".repeat(64)).put("itemCount",group.size()).put("state",state);
    }

    void lose(String op) {
      if(op.equals(lost)) {
        lost=null;
        throw new RowCsvTermCommands.Refusal("WAITING",Duration.ZERO);
      }
    }

    public JsonNode command(String operation,String key,ObjectNode body) {
      assertTrue(key.matches("[a-zA-Z0-9_:.\\-]{1,128}"));
      assertFalse(body.toString().contains("Riservato"));
      if("read".equals(operation)) {
        if(body.has("commandKey")) {
          reads++;
          var receipt=receipts.get(body.get("commandKey").asText());
          if(receipt==null) throw new RowCsvTermCommands.Refusal("PROPOSAL_RECEIPT_NOT_FOUND",null);
          return receipt;
        }
        if(body.has("reviewContextRef")) {
          context=body.get("reviewContextRef").asText();
          return batch("NONE").put("maxItems",100);
        }
        int start=body.get("itemsOffset").intValue();
        assertFalse(body.has("expectedVersion"));
        var page=batch(submitted?"UNDER_REVIEW":"COLLECTING").put("itemsOffset",start);
        var items=page.putArray("items");
        for(int i=start;i<Math.min(start+10,group.size());i++) {
          var member=group.get(i);
          items.addObject().put("revisionId",member.get("revisionId").asText())
              .put("itemState",submitted?"UNDER_REVIEW":"COLLECTED").put("rowVersion",4)
              .set("currentValidationRunId",member.get("validationRunId"));
        }
        if(start+10<group.size()) page.put("nextItemsOffset",start+10);
        return page;
      }
      var receipt=JSON.createObjectNode().put("commandKey",key).put("operation",operation.toUpperCase(Locale.ROOT));
      assertNull(receipts.putIfAbsent(key,receipt));
      var result=receipt.putObject("result");
      if("create".equals(operation)) {
        String revision=id();
        drafts.put(revision,body);
        result.put("semanticId",body.get("semanticId").asText()).put("revisionId",revision).put("artifactId",id()).put("status","DRAFT");
        receipt.put("revisionId",revision).put("rowVersion",3).put("state","DRAFT");
      } else if("validate".equals(operation)) {
        assertEquals(3,body.required("expectedRowVersion").asInt());
        String run=id(),revision=body.get("revisionId").asText();
        result.put("validation_run_id",run).put("revision_id",revision).put("validated_row_version",3)
            .put("error_count",0).put("status","PASS");
        receipt.put("revisionId",revision).put("currentValidationRunId",run).put("rowVersion",4).put("state","VALIDATED");
        validations++;
      } else {
        operation=body.get("batchAction").asText();
        result.put("reviewBatchId",batch);
        if("ADD".equals(operation)) {
          assertFalse(body.has("reviewBatchId"));
          assertEquals(4,body.at("/item/expectedRowVersion").asInt());
          group.add(body.get("item"));
        } else {
          assertTrue(body.path("requireComplete").asBoolean());
          assertEquals("d".repeat(64),body.get("expectedBatchVersion").asText());
          assertEquals(canonical(group),canonical(body.required("expectedItems")));
          submitted=true;
          card.put("itemCount",group.size());
          var items=card.putArray("items");
          for(var member:group) {
            var revision=member.get("revisionId").asText();
            var d=drafts.get(revision);
            var row=items.addObject().put("position",items.size()).put("revision_id",revision);
            row.set("semantic_id",d.get("semanticId"));
            row.set("artifact_type",d.get("artifactType"));
            row.set("definition_json",d.get("definition"));
            row.set("label_json",d.get("labels"));
          }
        }
        result=batch(submitted?"UNDER_REVIEW":"COLLECTING");
        result.putObject("counts").put("underReview",submitted?group.size():0);
        receipts.put(key,result);
      }
      lose(operation);
      return result;
    }

    public JsonNode card(String id) { assertEquals(batch,id); return card; }
    public JsonNode decide(String id,ObjectNode decision) {
      assertEquals(batch,id);
      assertEquals(group.size(),decision.get("items").size());
      assertEquals(1,++decisions);
      var result=batch("DECIDED");
      var outcomes=result.putArray("items");
      for(var row:decision.get("items")) {
        int i=row.get("position").asInt()-1;
        var item=(ObjectNode)card.get("items").get(i);
        assertEquals(item.get("revision_id"),row.get("revisionId"));
        item.set("decision",row.get("decision"));
        ObjectNode outcome=outcomes.addObject().setAll((ObjectNode)row);
        if(row.has("comment")) item.set("comment",row.get("comment"));
        else {
          result.put("publicationSetId",set).put("manifestHash","f".repeat(64));
          item.put("publicationSetId",set);
          outcome.putObject("publication").put("publicationSetId",set).put("semanticId",item.path("semantic_id").asText())
              .put("semanticVersion","1.0.0").set("revisionId",row.get("revisionId"));
        }
      }
      card.put("status","DECIDED");
      lose("decision");
      return result;
    }
    public JsonNode search(String query,String domain) { throw new AssertionError(); }
    public JsonNode published(List<String> ids) {
      var page=JSON.createObjectNode();
      page.putArray("missing");
      var terms=page.putArray("terms");
      for(var id:ids) terms.addObject().put("publicationSetId",set).put("revisionId",id).put("status","ACTIVE")
          .put("artifactType","PROPERTY").put("semanticId",drafts.get(id).get("semanticId").asText())
          .put("semanticVersion","1.0.0").put("label","Riservato");
      lose("published");
      return page;
    }
  }

  static ObjectNode advance(ObjectNode p,Semantic remote) {
    var checkpoint=new ObjectNode[]{restart(p)};
    try { RowCsvTermCommands.step(p,remote,saved->checkpoint[0]=restart(saved)); }
    catch(RowCsvTermCommands.Refusal lost) {
      assertNotNull(lost.delay);
      return checkpoint[0];
    }
    return restart(p);
  }
  static ObjectNode ready(Semantic remote,int count) {
    var p=start(count);
    for(int i=0;i<200 && state(p)==PREPARING;i++) p=advance(p,remote);
    assertEquals(READY,state(p));
    assertEquals(count+4,remote.drafts.size());
    assertEquals(count+4,remote.validations);
    return p;
  }
  static ObjectNode decision(String choice) {
    return JSON.createObjectNode().put("expectedContentHash","b".repeat(64)).put("decision",choice).put("refresh",true);
  }

  @ParameterizedTest @ValueSource(strings={"create","validate","ADD","SUBMIT","decision","published"})
  void lostReplyAndRestartOnEveryStep(String lost) {
    var remote=new Semantic();
    remote.lost=lost;
    var p=ready(remote,2);
    RowCsvTermCommands.decide(p,decision("APPROVED"));
    for(int i=0;i<5 && !p.has("meaningTargets");i++) p=advance(p,remote);
    var targets=p.required("meaningTargets");
    assertEquals(3,targets.get("columns").size());
    assertEquals(1,remote.decisions);
    assertEquals(19,remote.receipts.size());
    assertNull(remote.lost);
    assertTrue(p.has("decisionProof"));
    var projected=CodelistChatProjection.workflow(Map.of("meaningTargets",targets));
    assertEquals(targets,projected.get("meaningTargets"));
    assertFalse(projected.toString().contains("Riservato"));
    assertFalse(projected.toString().contains("Voce"));
  }

  @Test void missingReceiptAfterReservationReusesTheExactKeyAndPayload() {
    var remote=new Semantic();
    var initial=advance(start(2),remote);
    var checkpoint=new ObjectNode[1];
    assertThrows(IllegalStateException.class,()->RowCsvTermCommands.step(initial,remote,p->{
      checkpoint[0]=restart(p);
      throw new IllegalStateException();
    }));
    assertEquals(0,remote.drafts.size());
    var refused=assertThrows(RowCsvTermCommands.Refusal.class,()->RowCsvTermCommands.step(checkpoint[0],remote,p->{}));
    assertEquals("CONFIRM_RETRY",refused.reason);
    assertTrue(remote.drafts.isEmpty());
    var after=advance(checkpoint[0].put("confirmedRetry",true),remote);
    assertTrue(remote.receipts.containsKey(initial.at("/pending/key").asText()));
    assertEquals(initial.at("/pending/body"),remote.drafts.get(after.at("/items/0/revisionId").asText()));
    assertEquals(1,remote.drafts.size());
  }

  @Test void aHistoricalReceiptAloneDoesNotAuthorizeValidation() {
    var remote=new Semantic();
    remote.lost="create";
    var saved=advance(advance(start(2),remote),remote);
    remote.receipts.values().iterator().next().put("state","UNKNOWN").put("historicalSnapshot",true).put("ownerStateMustBeRechecked",true);
    assertThrows(IllegalArgumentException.class,()->advance(saved,remote));
    assertEquals(0,remote.validations);
  }

  @Test void secondFileUsesTheSamePublishedRevisionWithoutAnotherDraftOrDecision() throws Exception {
    var remote=new Semantic();
    String revision=id();
    remote.drafts.put(revision,JSON.createObjectNode().put("semanticId","urn:test:posti"));
    var input=JSON.createObjectNode().put("contract",CONTRACT).put("requestId",id()).put("expectedVersion",0)
        .put("ordinal",1).put("revisionId",revision).put("refresh",true);
    var offers=JSON.createArrayNode();
    offers.addObject().put("use","KEY");
    offers.addObject().put("use","VALUE");
    var context=new RowCsvPractice.TermContext(UUID.randomUUID(),UUID.randomUUID(),3,1,"urn:test:class",
        "c".repeat(64),"binding",offers,true);
    var p=RowCsvTermPlans.reuse(input,context);
    assertEquals(REFRESHING,state(p));
    var targets=(ObjectNode)advance(p,remote).get("meaningTargets");
    assertEquals(revision,targets.at("/columns/0/revisionId").asText());
    assertTrue(remote.receipts.isEmpty());
    assertEquals(0,remote.decisions);
    var plan=JSON.createObjectNode().put("rowClassRef",context.domain());
    plan.set("columns",offers);
    var proposed=new CsvMeaningHistory.Plan(plan,null,2,JSON.createObjectNode().put("urn:test:posti","PROPERTY:"+revision));
    var catalog=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/row-qualification/csv-practice.json"))).withObject("/pin/catalog");
    var release=new RowSemantic.Release(catalog,JSON.valueToTree("generation-B"));
    var row=id();
    var original=JSON.createObjectNode().put(context.domain(),"CLASS:"+row);
    java.util.function.Function<ObjectNode,ObjectNode> resolve=request->{
      var reply=request.deepCopy();
      var terms=reply.putArray("terms");
      for(var name:request.required("terms")) {
        boolean domain=context.domain().equals(name.asText());
        terms.addObject().put("semanticId",name.asText()).put("revisionId",domain?row:revision)
            .put("artifactType",domain?"CLASS":"PROPERTY").put("semanticVersion","1.0.0")
            .set("publicationSetId",catalog.get("publicationSetId"));
      }
      return reply;
    };
    RowCsvPractice.pinTargets(targets,context.domain(),original,release,resolve);
    assertNotEquals(remote.set,targets.get("publicationSetId").asText());
    assertEquals(catalog.get("publicationSetId"),targets.get("publicationSetId"));
    assertThrows(IllegalArgumentException.class,()->RowCsvPractice.pinTargets(targets,context.domain(),original,release,req->{
      var reply=resolve.apply(req);
      reply.withObject("/terms/1").put("revisionId",id());
      return reply;
    }));
    // Just published: the release that the practices read includes it a few seconds later. Wait, never refuse.
    var early=assertThrows(RowDelivery.Transient.class,()->RowCsvPractice.pinTargets(targets,context.domain(),original,release,req->
        req.get("terms").size()==1 && context.domain().equals(req.at("/terms/0").asText())?resolve.apply(req)
            :JSON.createObjectNode().put("code",RowSemantic.TERM_NOT_IN_RELEASE)));
    assertNotNull(RowCsvPractice.dependencyDelay(early));
    // The release changed between the two reads: the same refusal is a wait. With the release unchanged it stays a refusal.
    var rebuilt=new RowSemantic.Release(catalog,JSON.valueToTree("generation-C"));
    var refused=new IllegalStateException("refused");
    var found=new java.util.ArrayDeque<>(java.util.List.of(release,rebuilt));
    assertNotNull(RowCsvPractice.dependencyDelay(assertThrows(RowDelivery.Transient.class,
        ()->RowCsvPractice.steady(found::remove,seen->{ throw refused; }))));
    assertSame(refused,assertThrows(IllegalStateException.class,()->RowCsvPractice.steady(()->release,seen->{ throw refused; })));
    assertSame(release,RowCsvPractice.steady(()->release,seen->assertSame(release,seen)));
    assertThrows(IllegalArgumentException.class,()->RowCsvPractice.checkTargets(targets,proposed,catalog,context.domain()));
    ((ObjectNode)offers.get(1)).putArray("options").addObject().withObject("/leaf/target")
        .put("node","record").put("propertyIri","urn:test:posti");
    RowCsvPractice.checkTargets(targets,proposed,catalog,context.domain());
    proposed.references().put("urn:test:posti","PROPERTY:"+id());
    assertThrows(IllegalArgumentException.class,()->RowCsvPractice.checkTargets(targets,proposed,catalog,context.domain()));
  }

  @Test void acceptOnlyTheCatalogCompletionOfAMissingUnitIri() {
    var remote=new Semantic();
    var p=ready(remote,2);
    var item=remote.card.withObject("/items/0/definition_json/unit");
    item.put("iri","urn:unit:posti");
    RowCsvTermCommands.card(p,remote.card,false,Instant.now());
    item.put("label","altra");
    assertThrows(IllegalArgumentException.class,()->RowCsvTermCommands.card(p,remote.card,false,Instant.now()));
  }

  @Test void mixedPageVersionsRestartFromZero() {
    var remote=new Semantic() {
      boolean changed;
      public JsonNode command(String op,String key,ObjectNode body) {
        var result=super.command(op,key,body);
        if(changed && body.path("itemsOffset").asInt()==10) ((ObjectNode)result).put("version","e".repeat(64));
        return result;
      }
    };
    var p=ready(remote,12);
    remote.changed=true;
    var refusal=assertThrows(RowCsvTermCommands.Refusal.class,()->RowCsvTermCommands.inspect(p,remote,"UNDER_REVIEW"));
    assertEquals("SEM_REVIEW_BATCH_CHANGED",refusal.reason);
    remote.changed=false;
    assertEquals("d".repeat(64),RowCsvTermCommands.inspect(p,remote,"UNDER_REVIEW"));
  }

  @Test void wrongOperationDoesNotUnlockACommand() {
    var remote=new Semantic();
    remote.lost="create";
    var saved=advance(advance(start(2),remote),remote);
    remote.receipts.values().iterator().next().put("operation","VALIDATE");
    assertThrows(IllegalArgumentException.class,()->advance(saved,remote));
    assertEquals(1,remote.drafts.size());
  }


  @Test void draftVersionConflictRevalidatesWithoutCreatingAnythingElse() {
    var remote=new Semantic() {
      boolean changed;
      @Override public JsonNode command(String op,String k,ObjectNode body) {
        if("validate".equals(op) && !changed) {
          changed=true;
          receipts.values().stream().filter(r->body.get("revisionId").equals(r.get("revisionId")))
              .forEach(r->r.put("rowVersion",7));
          throw new RowCsvTermCommands.Refusal("DRAFT_VERSION_CONFLICT",Duration.ZERO);
        }
        if("validate".equals(op) && k.endsWith(":V7.2")) {
          assertEquals(7,body.get("expectedRowVersion").asInt());
          var result=(ObjectNode)super.command(op,k,body.deepCopy().put("expectedRowVersion",3));
          return result.put("validated_row_version",7);
        }
        return super.command(op,k,body);
      }
    };
    var p=start(2);
    for(int i=0;i<7;i++) p=advance(p,remote);
    var before=p;
    var refusal=assertThrows(RowCsvTermCommands.Refusal.class,()->RowCsvTermCommands.step(before,remote,cp->{}));
    RowCsvTermCommands.reconcile(p,refusal);
    p=advance(restart(p),remote);
    assertEquals(7,p.at("/items/0/initialVersion").asInt());
    for(int i=0;i<25 && state(p)!=READY;i++) p=advance(p,remote);
    assertEquals(READY,state(p));
    assertEquals(6,remote.drafts.size());
  }

  @Test void changedSubmissionDropsOnlyTheRejectedIntent() {
    var remote=new Semantic() {
      boolean changed;
      @Override public JsonNode command(String op,String k,ObjectNode body) {
        if("SUBMIT".equals(body.path("batchAction").asText()) && !changed) {
          changed=true;
          throw new RowCsvTermCommands.Refusal("SEM_REVIEW_BATCH_CHANGED",Duration.ZERO,
              JSON.createObjectNode().put("versionChanged",true));
        }
        return super.command(op,k,body);
      }
    };
    var p=start(2);
    for(int i=0;i<19;i++) p=advance(p,remote);
    var before=p;
    var failure=assertThrows(RowCsvTermCommands.Refusal.class,()->RowCsvTermCommands.step(before,remote,cp->{}));
    RowCsvTermCommands.reconcile(p,failure);
    assertTrue(p.at("/problem/versionChanged").asBoolean());
    assertFalse(p.has("pending") || p.has("submission"));
    p=advance(restart(p),remote);
    assertTrue(p.get("submitted").asText().endsWith(":S2"));
    assertEquals(READY,state(advance(p,remote)));
    assertEquals(6,remote.drafts.size());
  }

  @Test void notReadyRequiresFreshValidationInsteadOfAPartialCard() {
    var remote=new Semantic() {
      @Override public JsonNode command(String op,String k,ObjectNode body) {
        var result=super.command(op,k,body);
        if(body.has("itemsOffset")) ((ObjectNode)result.at("/items/1")).put("itemState","NOT_READY");
        return result;
      }
    };
    var p=start(2);
    for(int i=0;i<19;i++) p=advance(p,remote);
    var before=p;
    var failure=assertThrows(RowCsvTermCommands.Refusal.class,()->RowCsvTermCommands.step(before,remote,cp->{}));
    assertEquals("SEM_REVIEW_BATCH_ITEMS_NOT_READY",failure.reason);
    RowCsvTermCommands.reconcile(p,failure);
    p=advance(restart(p),remote);
    assertFalse(p.at("/items/1").has("validated"));
    assertTrue(p.at("/items/1").has("created"));
    assertFalse(remote.submitted);
  }

  @Test void allPagesBeforeAndAfterSubmission() {
    var remote=new Semantic();
    var p=ready(remote,50);
    assertEquals(54,remote.group.size());
    remote.group.remove(11);
    assertThrows(RowCsvTermCommands.Refusal.class,()->RowCsvTermCommands.inspect(p,remote,"UNDER_REVIEW"));
  }

  @ParameterizedTest @ValueSource(strings={"REJECTED","CHANGES_REQUESTED"})
  void reasonRequiredForWholeGroup(String choice) {
    var remote=new Semantic();
    var p=ready(remote,2);
    assertThrows(IllegalArgumentException.class,()->RowCsvTermCommands.decide(p,decision(choice).put("comment","  breve  ")));
    RowCsvTermCommands.decide(p,decision(choice).put("comment","Serve una correzione"));
    assertEquals(CANCELLED,state(advance(p,remote)));
    assertEquals(1,remote.decisions);
  }

  @ParameterizedTest @ValueSource(strings={"expiry","partial","position","definition","hash"})
  void changedCardCannotPublish(String condition) {
    var remote=new Semantic();
    var p=ready(remote,2);
    RowCsvTermCommands.decide(p,decision("APPROVED"));
    var card=remote.card.deepCopy();
    remote.card.setAll(card);
    switch(condition) {
      case "expiry" -> remote.card.put("expires_at",Instant.EPOCH.toString());
      case "partial" -> remote.card.withArray("items").remove(1);
      case "position" -> remote.card.withObject("/items/0").put("position",0);
      case "definition" -> remote.card.withObject("/items/0/definition_json/unit").put("label","altro");
      case "hash" -> remote.card.put("target_content_hash","c".repeat(64));
    }
    if("expiry".equals(condition)) assertEquals(PREPARING,state(advance(p,remote)));
    else if("hash".equals(condition)) assertEquals(READY,state(advance(p,remote)));
    else assertThrows(IllegalArgumentException.class,()->advance(p,remote));
    assertEquals(0,remote.decisions);
  }

  @Test void openAfterLostDecisionRequiresAnotherHumanConfirmation() {
    var remote=new Semantic();
    var plan=ready(remote,2);
    RowCsvTermCommands.decide(plan,decision("APPROVED"));
    var pending=restart(plan.put("sent",true));
    var checked=advance(pending,remote);
    assertEquals(0,remote.decisions);
    assertEquals(READY,state(checked));
    assertTrue(checked.path("reconfirm").asBoolean());
    RowCsvTermCommands.decide(checked,decision("APPROVED"));
    assertTrue(advance(checked,remote).has("decisionProof"));
    assertEquals(1,remote.decisions);
  }
}
