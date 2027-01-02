package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.State.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.api.SemanticVectorServer;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RowCsvTermVectorTest {
  final SemanticVectorServer server=new SemanticVectorServer();
  static final String OPEN="card-OPEN-00000000-0000-4000-8000-000000000100";
  final java.time.Clock clock=java.time.Clock.fixed(java.time.Instant.parse("2026-12-29T09:30:00Z"),java.time.ZoneOffset.UTC);
  ObjectNode p;
  RowCsvTermVectorTest() throws Exception {
    var body=RowCsvTermPlanTest.input(2);
    for(int i=0;i<2;i++) {
      var draft=server.cases.get("create-"+i).get("body");
      var col=body.withObject("/columns/"+i).put("label",draft.at("/labels/it").asText())
          .put("description",draft.at("/definition/description/it").asText());
      col.set("unit",draft.at("/definition/unit"));
      body.withObject("/columns/2/entries/"+i).put("label",i==0?"Pallavolo":"Pallacanestro").put("notation","D0"+(i+1));
    }
    p=prepare(body,4,"https://example.org/ouf/ImpiantoSportivo","https://example.org/ouf/","owner-ente","authority-ente",
        i->RowCsvTermPlanTest.values(2));
    // Replace only random identifiers, keeping the real plan definitions.
    p.put("originRevision",4).put("originBasisHash","a".repeat(64)).put("reviewContextRef","a".repeat(64))
        .put("planId","00000000-0000-4000-8000-000000000099");
    var vocabulary=server.cases.get("create-2").at("/body/semanticId");
    for(int i=0;i<6;i++) {
      var c=server.cases.get("create-"+i);
      var item=p.withObject("/items/"+i);
      item.put("itemId",c.at("/headers/Idempotency-Key").asText().split(":")[2]);
      var create=item.withObject("/create");
      for(String key:List.of("localName","semanticId")) create.set(key,c.get("body").get(key));
      if(create.path("definition").has("vocabularyRef")) create.withObject("/definition").set("vocabularyRef",vocabulary);
    }
    move(p,PREPARING);
  }

  void step(String... cases) {
    server.queue.addAll(List.of(cases));
    RowCsvTermCommands.step(p,server.gateway,cp->{},clock);
    assertTrue(server.queue.isEmpty(),server.queue.toString());
    p=parse(RowCsvTermCommands.payload(p));
  }


  @Test void allControllerCasesThroughHttp() {
    for(var e:server.cases.entrySet()) {
      var c=e.getValue();
      server.queue.add(e.getKey());
      String route=c.get("route").asText();
      String key=c.at("/headers/Idempotency-Key").asText();
      var body=JSON.createObjectNode();
      if(c.get("body").isObject()) body.setAll((ObjectNode)c.get("body"));
      java.util.function.Supplier<com.fasterxml.jackson.databind.JsonNode> call;
      if(route.contains("/proposal-commands/")) call=()->server.gateway.command(route.substring(route.lastIndexOf('/')+1),key,body);
      else if(route.contains("?revisionIds=")) call=()->server.gateway.published(List.of(route.split("=")[1].split(",")));
      else {
        String batch=route.split("/")[5];
        call=route.endsWith("/decision")?()->server.gateway.decide(batch,body):()->server.gateway.card(batch);
      }
      if(c.get("httpStatus").asInt()==200) assertEquals(c.get("response"),call.get(),e.getKey());
      else {
        var problem=assertThrows(RowCsvTermCommands.Refusal.class,call::get);
        switch(e.getKey()) {
          case "submit-changed" -> {
            assertNotNull(problem.delay);
            for(String field:List.of("missingItems","extraItems","versionChanged"))
              assertEquals(c.get("response").get(field),problem.details.get(field));
            assertEquals(3,problem.details.size());
          }
          case "submit-too-large" -> {
            assertEquals(LIMIT,problem.reason);
            assertEquals(5,problem.details.required("fittingItemCount").asInt());
          }
          default -> assertEquals(c.at("/response/code").asText(),problem.reason);
        }
      }
    }
    assertTrue(server.queue.isEmpty());
  }

  @ParameterizedTest @ValueSource(strings={"duplicate-published","duplicate-pending"})
  void duplicatesKeepDraft(String name) {
    step("read-context");
    var c=server.cases.get(name);
    var first=p.withObject("/items/0");
    first.put("itemId",c.at("/headers/Idempotency-Key").asText().split(":")[2]).set("create",c.get("body"));
    step(name,"read-"+name);
    assertTrue(p.at("/items/0/created").isTextual());
    assertEquals(c.at("/response/revisionId"),p.at("/items/0/revisionId"));
    assertEquals(name.endsWith("pending"),p.has("pendingDuplicate"));
    assertEquals(name.endsWith("published"),p.has("publishedDuplicates"));
    if(p.has("publishedDuplicates")) assertEquals(c.at("/response/possibleDuplicates/0/revisionId"),p.at("/publishedDuplicates/0/revisionId"));
    assertFalse(p.has("pending"));
  }

  @Test void historicalAloneIsNotAnObservation() {
    step("read-context");
    assertThrows(IllegalArgumentException.class,()->step("create-0","read-historical-only"));
    assertFalse(p.at("/items/0").has("created"));
  }

  private void lost(String... cases) {
    server.lose=cases[cases.length-1];
    server.queue.addAll(List.of(cases));
    var checkpoint=new ObjectNode[1];
    var outage=assertThrows(RowCsvTermCommands.Refusal.class,()->RowCsvTermCommands.step(p,server.gateway,
        cp->checkpoint[0]=parse(RowCsvTermCommands.payload(cp)),clock));
    assertNotNull(outage.delay);
    assertTrue(server.queue.isEmpty());
    p=Objects.requireNonNull(checkpoint[0]);
  }

  @Test void crashAfterEachMutation() {
    step("read-context");
    lost("create-0");
    step("read-create-0");
    for(int i=1;i<6;i++) step("create-"+i,"read-create-"+i);
    lost("validate-0");
    step("read-validate-0");
    for(int i=1;i<6;i++) step("validate-"+i,"read-validate-"+i);
    lost("open");
    step("read-add");
    for(int i=1;i<6;i++) step("add-"+i);
    lost("read-collecting","submit");
    step("read-submit");
    step("read-under-review",OPEN);
    choose("APPROVED");
    lost(OPEN,"decision-APPROVED");
    step("card-DECIDED-APPROVED");
    assertTrue(p.has("decisionProof"));
    assertFalse(p.has("manifestHash"));
    step("published-3");
    assertEquals(p.get("publicationSetId"),p.at("/meaningTargets/publicationSetId"));
  }

  @Test void lateDecisionRenewsWithFreshAuthorityEvenForIdenticalContent() {
    ready();
    var oldHash=p.get("hash");
    choose("APPROVED");
    var late=assertThrows(RowCsvTermCommands.Refusal.class,()->step(OPEN,"decision-expired"));
    RowCsvTermCommands.reconcile(p,late);
    step(OPEN.replace("OPEN","EXPIRED"));
    assertEquals(PREPARING,state(p));
    assertFalse(p.has("sent") || p.has("decision") || p.has("choice"));
    step("read-expired","resubmit");
    step(OPEN.substring(0,OPEN.length()-1)+"1");
    assertEquals(READY,state(p));
    assertEquals(oldHash,p.get("hash"));
    assertTrue(p.path("reconfirm").asBoolean());
    assertNotEquals(p.get("previousBatch"),p.get("batch"));
    assertFalse(p.has("decision"));
  }

  @Test void onlyTheConfirmedSuccessorCanBecomeReady() {
    ready();
    RowCsvTermCommands.renew(p);
    var successor=server.cases.get("resubmit").at("/response/reviewBatchId");
    ObjectNode details=JSON.createObjectNode().set("successorBatchId",successor);
    RowCsvTermCommands.reconcile(p,new RowCsvTermCommands.Refusal("SEM_REVIEW_BATCH_ALREADY_RESUBMITTED",
        java.time.Duration.ZERO,details));
    assertEquals(successor,p.get("batch"));
    assertTrue(p.has("submitted"));
    assertFalse(p.has("decision") || p.has("hash") || p.has("renew"));
    assertEquals(PREPARING,state(p));
  }

  @Test void aLostReadAfterCreateDoesNotRepeatTheCreation() {
    step("read-context");
    lost("create-0","read-create-0");
    assertTrue(p.at("/pending/received").asBoolean());
    assertNotNull(assertThrows(RowCsvTermCommands.Refusal.class,()->step("read-not-found")).delay);
    step("read-create-0");
    assertTrue(p.at("/items/0").has("created"));
  }

  void ready() {
    step("read-context");
    for(String op:List.of("create","validate")) for(int i=0;i<6;i++) step(op+"-"+i,"read-"+op+"-"+i);
    step("open");
    for(int i=1;i<6;i++) step("add-"+i);
    step("read-collecting","submit");
    step("read-under-review",OPEN);
    assertEquals(READY,state(p));
  }

  void choose(String choice) {
    var input=JSON.createObjectNode().put("decision",choice).put("expectedContentHash",p.get("hash").asText());
    if(choice.equals("APPROVED")) input.put("refresh",true);
    else input.put("comment","Controllare le definizioni proposte");
    RowCsvTermCommands.decide(p,input);
  }

  @ParameterizedTest @ValueSource(strings={"APPROVED","REJECTED","CHANGES_REQUESTED"})
  void wholeGroup(String choice) {
    ready();
    choose(choice);
    step(OPEN,"decision-"+choice,"card-DECIDED-"+choice);
    if(!choice.equals("APPROVED")) { assertEquals(CANCELLED,state(p)); return; }
    assertEquals(REFRESHING,state(p));
    assertEquals(server.cases.get("decision-APPROVED").at("/response/manifestHash"),p.get("manifestHash"));
    step("published-3");
    var targets=p.required("meaningTargets");
    var offers=JSON.createObjectNode().put("rowClassRef","urn:class");
    var cols=offers.putArray("columns");
    for(int i=0;i<4;i++) cols.addObject();
    var refs=JSON.createObjectNode();
    for(var col:targets.get("columns")) {
      String iri=col.required("semanticId").asText();
      refs.put(iri,"PROPERTY:"+col.get("revisionId").asText());
      ((ObjectNode)cols.get(col.get("ordinal").asInt())).putArray("options").addObject()
          .withObject("/leaf/target").put("node","record").put("propertyIri",iri);
    }
    assertEquals(3,refs.size());
    RowCsvPractice.checkTargets(targets,new CsvMeaningHistory.Plan(offers,null,2,refs),
        server.cases.get("decision-APPROVED").get("response"),"urn:class");
  }
}
