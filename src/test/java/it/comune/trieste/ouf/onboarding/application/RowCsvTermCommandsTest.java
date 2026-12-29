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

  private static class Semantic implements RowCsvTermCommands.Gateway {
    final String batch=id(), set=id();
    final Map<String,ObjectNode> receipts=new HashMap<>();
    final Map<String,ObjectNode> drafts=new LinkedHashMap<>();
    final ArrayNode group=JSON.createArrayNode();
    final ObjectNode card=JSON.createObjectNode().put("challenge_id",batch).put("kind","REVIEW_BATCH")
        .put("target_content_hash","b".repeat(64)).put("status","OPEN").put("expires_at",Instant.now().plusSeconds(1200).toString());
    boolean submitted;
    int decisions,validations,reads;
    String lost;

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
        if(body.has("reviewContextRef")) return JSON.createObjectNode().put("status","NONE").put("maxItems",100);
        int start=body.get("itemsOffset").intValue();
        assertFalse(body.has("expectedVersion"));
        var page=JSON.createObjectNode().put("reviewBatchId",batch).put("version",group.size())
            .put("status",submitted?"UNDER_REVIEW":"COLLECTING");
        var items=page.putArray("items");
        for(int i=start;i<Math.min(start+10,group.size());i++) items.add(group.get(i));
        if(start+10<group.size()) page.put("nextItemsOffset",start+10);
        return page;
      }
      var receipt=JSON.createObjectNode().put("commandKey",key);
      assertNull(receipts.putIfAbsent(key,receipt));
      var result=receipt.putObject("result");
      if("create".equals(operation)) {
        String revision=id();
        drafts.put(revision,body);
        result.put("revisionId",revision).put("artifactId",id()).put("status","DRAFT");
        receipt.put("revisionId",revision).put("rowVersion",3).put("status","DRAFT");
      } else if("validate".equals(operation)) {
        assertEquals(3,body.required("expectedRowVersion").asInt());
        String run=id(),revision=body.get("revisionId").asText();
        result.put("validation_run_id",run).put("revision_id",revision).put("validated_row_version",3)
            .put("error_count",0).put("status","PASS");
        receipt.put("revisionId",revision).put("currentValidationRunId",run).put("rowVersion",4);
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
          assertEquals(group.size(),body.get("expectedBatchVersion").intValue());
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
      }
      lose(operation);
      return result;
    }

    public JsonNode card(String id) { assertEquals(batch,id); return card; }
    public JsonNode decide(String id,ObjectNode decision) {
      assertEquals(batch,id);
      assertEquals(group.size(),decision.get("items").size());
      assertEquals(1,++decisions);
      for(var row:decision.get("items")) {
        int i=row.get("position").asInt()-1;
        var item=(ObjectNode)card.get("items").get(i);
        assertEquals(item.get("revision_id"),row.get("revisionId"));
        item.set("decision",row.get("decision"));
      }
      card.put("status","DECIDED").put("decisionRef",id());
      lose("decision");
      return card;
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
    assertTrue(p.has("decisionRef"));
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
    var after=advance(checkpoint[0],remote);
    assertTrue(remote.receipts.containsKey(initial.at("/pending/key").asText()));
    assertEquals(initial.at("/pending/body"),remote.drafts.get(after.at("/items/0/revisionId").asText()));
    assertEquals(1,remote.drafts.size());
  }

  @Test void aHistoricalReceiptAloneDoesNotAuthorizeValidation() {
    var remote=new Semantic();
    remote.lost="create";
    var saved=advance(advance(start(2),remote),remote);
    remote.receipts.values().iterator().next().put("historicalSnapshot",true).put("ownerStateMustBeRechecked",true);
    assertThrows(IllegalArgumentException.class,()->advance(saved,remote));
    assertEquals(0,remote.validations);
  }

  @Test void secondFileUsesTheSamePublishedRevisionWithoutAnotherDraftOrDecision() {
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
    var p=RowCsvTermPlans.reuse(input,context,remote);
    assertEquals(REFRESHING,state(p));
    var targets=advance(p,remote).get("meaningTargets");
    assertEquals(revision,targets.at("/columns/0/revisionId").asText());
    assertTrue(remote.receipts.isEmpty());
    assertEquals(0,remote.decisions);
    var plan=JSON.createObjectNode().put("rowClassRef",context.domain());
    plan.set("columns",offers);
    var proposed=new CsvMeaningHistory.Plan(plan,null,2,JSON.createObjectNode().put("urn:test:posti","PROPERTY:"+revision));
    var catalog=JSON.createObjectNode().put("publicationSetId",remote.set);
    assertThrows(IllegalArgumentException.class,()->RowCsvPractice.checkTargets(targets,proposed,catalog,context.domain()));
    ((ObjectNode)offers.get(1)).putArray("options").addObject().withObject("/leaf/target")
        .put("node","record").put("propertyIri","urn:test:posti");
    RowCsvPractice.checkTargets(targets,proposed,catalog,context.domain());
    proposed.references().put("urn:test:posti","PROPERTY:"+id());
    assertThrows(IllegalArgumentException.class,()->RowCsvPractice.checkTargets(targets,proposed,catalog,context.domain()));
  }

  @Test void allPagesBeforeAndAfterSubmission() {
    var remote=new Semantic();
    var p=ready(remote,50);
    assertEquals(54,remote.group.size());
    remote.group.remove(11);
    assertThrows(IllegalArgumentException.class,()->RowCsvTermCommands.inspect(p,remote,"UNDER_REVIEW"));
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
    assertThrows(IllegalArgumentException.class,()->advance(p,remote));
    assertEquals(0,remote.decisions);
  }
}
