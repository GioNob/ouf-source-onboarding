package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class VisibilityTest {
  @Test void publicPositionsFollowTheCurrentSetInFullPlanOrder() throws Exception {
    var model=JSON.createObjectNode();
    var leaves=model.putObject("plan").putArray("leaves");
    leaves.addObject().put("action","EXCLUDE").put("field","skip");
    for(String name:List.of("z","a","b"))
      leaves.addObject().put("action","INCLUDE").put("field",name).put("dataAccessLabel","OPEN")
          .putObject("target").put("propertyIri","urn:"+name);
    assertEquals(Optional.of(List.of(1,3)),VisibilityPlan.publicOrdinals(model,Set.of("urn:z","urn:b")));
    assertEquals(Optional.of(List.of(3)),VisibilityPlan.publicOrdinals(model,Set.of("urn:b")));
    assertEquals(Optional.of(List.of()),VisibilityPlan.publicOrdinals(model,Set.of()));
    assertTrue(VisibilityPlan.publicOrdinals(model,Set.of("urn:missing")).isEmpty());
    ((ObjectNode)leaves.get(1).get("target")).put("propertyIri","urn:b").put("node","other");
    assertEquals(Optional.of(List.of(1,3)),VisibilityPlan.publicOrdinals(model,Set.of("urn:b")));
    assertEquals(Optional.of(List.of(1,2,3)),VisibilityPlan.publicOrdinals(model,Set.of("urn:a","urn:b")));
    assertTrue(VisibilityPlan.publicOrdinals(model,Set.of("urn:b","urn:missing")).isEmpty());
    model.putObject("source").putObject("projection").putArray("header").add("b").add("a").add("skip").add("z");
    assertEquals(Optional.of(List.of(0,3)),VisibilityPlan.publicOrdinals(model,Set.of("urn:b")));
  }

  private final ObjectNode fixture=parse(Files.readAllBytes(Path.of("contracts/row-qualification/visibility.json")));
  private final ObjectNode start=fixture.at("/start/absent/state").deepCopy();
  private final ObjectNode closed=fixture.at("/cases/0/ack/state").deepCopy();
  private final ObjectNode opened=fixture.at("/cases/1/ack/state").deepCopy();
  private final UUID decision=UUID.randomUUID();
  private final Instant now=Instant.now();
  private final String tenant=fixture.at("/start/lookup/tenant").asText(),source=fixture.at("/start/lookup/sourceId").asText();
  VisibilityTest() throws Exception {}

  static byte[] bytes(JsonNode value) { return canonical(value).getBytes(StandardCharsets.UTF_8); }

  @Test void contractBytesOnBothRoutesAndAllReceipts() {
    assertEquals("sha256:8dab22411314e924ef3422b085ee0c389a59b624fcb8c688e6c6c087d240325a",hash(fixture));
    var boot=lookup(tenant,source,start.get("bundleRef").asText(),uuid(fixture.at("/start/lookup/eventId")),null);
    assertArrayEquals(bytes(fixture.at("/start/lookup")),bytes(boot));
    assertEquals(start,verify((ObjectNode)fixture.at("/start/absent"),boot,true));
    for(var example:fixture.get("cases")) {
      var body=example.get("body");
      var id=uuid(body.get("eventId"));
      var base=JSON.createObjectNode().put("bundleRef",body.get("bundleRef").textValue())
          .put("number",body.get("baseNumber").asLong()).put("stateHash",body.get("baseHash").asText());
      var event=encode(id,tenant,source,base,body.get("number").asLong(),body.get("open"),body.get("opened"),
          uuid(body.get("decisionRef")),Instant.parse(body.get("effectiveAt").asText()));
      assertArrayEquals(bytes(body),bytes(event));
      assertEquals(example.get("bodyHash").textValue(),hash(event));
      var query=lookup(tenant,source,"",id,event);
      assertArrayEquals(bytes(example.get("lookup")),bytes(query));
      for(String key:List.of("ack","replay")) if(example.has(key)) {
        ObjectNode response=example.get(key).deepCopy();
        assertArrayEquals(bytes(response.get("state")),bytes(verify(response,query,key.equals("replay"))));
        assertThrows(IllegalArgumentException.class,()->verify(response.deepCopy().put("extra",false),query,true));
        assertThrows(IllegalArgumentException.class,()->verify(response.deepCopy().put("bodyHash",EMPTY),query,true));
      }
    }
  }

  private VisibilityMachine machine(ObjectNode state) {
    var m=new VisibilityMachine(tenant,source,JSON.createObjectNode());
    m.receive(state,false,decision,now);
    return m;
  }
  private VisibilityMachine restart(VisibilityMachine m) {
    var copy=new VisibilityMachine(tenant,source,parse(bytes(m.log)));
    copy.launch();
    return copy;
  }

  @Test void withdrawalProofTracksFactsEvenWhenTheTechnicalBaseChanges() {
    var facts=JSON.createObjectNode().put("tenant",tenant).put("source",source).put("issuer","issuer")
        .put("practice",decision.toString()).put("approver","owner").put("rows",12).put("name","file.csv")
        .put("bundleRef",closed.get("bundleRef").asText()).put("approvedAt",now.toString());
    facts.set("open",closed.get("open"));
    var card=RowVisibility.withdrawalProof(facts.deepCopy(),closed,null);
    var next=closed.deepCopy().put("number",10).put("stateHash",EMPTY);
    var refreshed=RowVisibility.withdrawalProof(facts.deepCopy(),next,card);
    for(String key:List.of("cardId","cardHash")) assertEquals(card.get(key),refreshed.get(key));
    assertEquals(10,refreshed.path("baseNumber").asInt());
    for(String key:List.of("tenant","issuer","source","practice","approver","bundleRef","rows","name","approvedAt"))
      assertThrows(DomainFailure.class,()->RowVisibility.withdrawalProof(facts.deepCopy().put(key,"other"),next,card),key);
    assertEquals("WITHDRAW_INTERNET_CHANGED",assertThrows(DomainFailure.class,
        ()->RowVisibility.withdrawalProof(facts.deepCopy().put("internet","PUBLIC"),next,card)).code());
    facts.set("open",opened.get("open"));
    assertEquals("WITHDRAW_COLUMNS_CHANGED",assertThrows(DomainFailure.class,
        ()->RowVisibility.withdrawalProof(facts.deepCopy(),next,card)).code());
  }

  @Test void equivalentForwardLookupKeepsThePendingColumnCard() {
    var m=machine(closed);
    m.log.putObject("card").set("open",opened.get("open"));
    var newer=closed.deepCopy().put("number",closed.get("number").asLong()+1).put("stateHash",EMPTY);
    m.receive(newer,false,decision,now);
    assertTrue(m.log.has("card"));
    assertFalse(m.busy());
    assertEquals(newer,m.current());
  }

  @Test void pendingClosesMergeAcrossCrashesIncludingColumnBeingOpened() {
    var m=machine(closed);
    m.send(opened.get("open"),decision,now,2);
    var sent=m.flight();
    for(var column:opened.at("/open/columns")) {
      m.close(List.of(column.asText()),iris(opened.at("/open/links")),UUID.randomUUID(),now);
      m=restart(m);
      assertArrayEquals(bytes(sent),bytes(m.flight()));
    }
    assertFalse(m.hidden(now.plusSeconds(59),60));
    assertTrue(m.hidden(now.plusSeconds(60),60));
    m.receive(opened,true,decision,now);
    m=restart(m);
    assertEquals(3,m.flight().path("number").asInt());
    assertEquals(2,m.log.path("sending").size());
    assertTrue(empty(m.flight().get("open")));
    assertEquals("CLOSE",m.flight().get("action").asText());
    var finalState=opened.deepCopy().put("number",3).put("stateHash",EMPTY);
    finalState.set("open",open(List.of(),List.of()));
    m.receive(finalState,true,decision,now);
    assertEquals(finalState,m.current());
    assertFalse(m.busy());
    assertFalse(m.hidden(now.plusSeconds(90),60));
  }

  @Test void refusedCloseUsesRemoteBaseAndNeverForgetsRestriction() {
    var m=machine(start);
    var denied=minus(start.get("open"),closed.get("open"));
    m.close(iris(denied.get("columns")),iris(denied.get("links")),decision,now);
    m=restart(m);
    assertEquals(fixture.at("/cases/0/body/open"),m.flight().get("open"));
    m.receive(opened,false,decision,now);
    assertTrue(m.hidden(now,60));
    assertEquals(opened,m.current());
    assertEquals(3,m.flight().get("number").asInt());
    assertEquals(closed.get("open"),m.flight().get("open"));
    assertEquals(opened.get("stateHash"),m.flight().get("baseHash"));
    m.receive((ObjectNode)fixture.at("/cases/3/ack/state"),false,decision,now);
    assertTrue(m.hidden(now,60));
    assertFalse(m.busy());
  }

  @Test void compareBothPinsAndNeverReopenWithoutAnApproval() {
    var m=machine(closed);
    m.receive(start,false,decision,now);
    assertEquals(closed.get("open"),m.flight().get("open"));
    assertEquals(2,m.flight().path("number").asInt());
    // Onboarding behind: the list does not open what this copy does not know as approved.
    var restored=machine(closed);
    restored.log.set("restoreLimit",opened.get("open"));
    restored.receive(opened,false,decision,now);
    assertEquals("CLOSE",restored.flight().get("action").textValue());
    assertEquals(closed.get("open"),restored.flight().get("open"));
    // UDP behind: the approval was never lost here, and the event cites it.
    var ahead=machine(opened);
    ahead.log.set("restoreLimit",opened.get("open"));
    ahead.receive(closed,false,decision,now);
    assertEquals("OPEN",ahead.flight().get("action").textValue());
    assertEquals(decision.toString(),ahead.flight().get("decisionRef").textValue());
    // Unless the list says that it was closed later.
    var later=machine(opened);
    later.log.set("restoreLimit",closed.get("open"));
    later.receive(closed,false,decision,now);
    assertEquals(closed.get("open"),later.flight().get("open"));
    assertEquals("CLOSE",later.flight().get("action").textValue());
    var drift=machine(start);
    drift.receive(closed.deepCopy().put("number",0),false,decision,now);
    assertTrue(drift.hidden(now,60));
    assertEquals(closed.get("open"),drift.flight().get("open"));
    var next=machine(closed);
    next.receive(opened.deepCopy().put("bundleRef","next"),false,decision,now);
    assertFalse(next.busy());
    assertEquals(opened.get("open"),next.current().get("open"));
  }

  @Test void anOldPageCannotCloseANewColumn() throws Exception {
    var m=machine(opened);
    m.current().set("open",open(List.of("urn:a","urn:b"),Set.of()));
    var body=JSON.createObjectNode().put("commandId",decision.toString()).put("practice",decision.toString())
        .put("baseNumber",0).put("baseHash",EMPTY);
    body.putArray("openColumns");
    body.putArray("closing").add("urn:a");
    var service=new RowVisibility(null,null,null,60);
    org.springframework.test.util.ReflectionTestUtils.setField(service,"store",org.mockito.Mockito.mock(VisibilityStore.class));
    var p=new RowVisibility.Publication(decision,source,"ref","issuer","author","name",false,true,true);
    var actor=org.mockito.Mockito.mock(it.comune.trieste.ouf.authorization.PrincipalContext.class);
    var plan=new VisibilityPlan((ObjectNode)RowCsvVersionTest.example("01-new").at("/review/model"),null);
    var error=assertThrows(DomainFailure.class,()->org.springframework.test.util.ReflectionTestUtils.invokeMethod(
        service,"change",actor,"name",p,m,plan,body,JSON.createObjectNode()));
    assertEquals("VISIBILITY_CARD_STALE",error.code());
    assertFalse(m.busy());
    assertEquals(body,RowVisibility.command("visibility",bytes(body)));
  }

  @Test void strictCommands() {
    var body=JSON.createObjectNode().put("commandId",decision.toString()).put("practice",decision.toString())
        .put("baseNumber",0).put("baseHash",EMPTY);
    body.putArray("openColumns").add("urn:a");
    assertEquals(body,RowVisibility.command("visibility",bytes(body)));
    assertThrows(DomainFailure.class,()->RowVisibility.command("visibility",bytes(body.deepCopy().put("extra",true))));
    body.withArray("openColumns").add("urn:a");
    assertThrows(DomainFailure.class,()->RowVisibility.command("visibility",bytes(body)));
    body.remove("openColumns");
    assertEquals(body,RowVisibility.command("seen",bytes(body.put("closedAt","2026-12-25T10:00:00Z"))));
    assertThrows(DomainFailure.class,()->RowVisibility.command("seen",bytes(body.deepCopy().put("extra",true))));
    assertThrows(DomainFailure.class,()->RowVisibility.command("seen",bytes(body.deepCopy().put("closedAt","ieri"))));
  }

  @Test void waitsGrowToAQuarterOfAnHourAndNeverEnd() {
    var busy=new RowDelivery.Transient(400,429);
    assertEquals(400,VisibilityDelivery.pause(1,busy));
    assertEquals(200000,VisibilityDelivery.pause(1,new RowDelivery.Transient(200000,503)));
    for(int attempt:new int[]{5,128,10000}) {
      long wait=VisibilityDelivery.pause(attempt,new RowDelivery.Transient(0));
      assertTrue(wait>=750 && wait<=900);
    }
    for(var refused:List.of(new SecurityException(),new IllegalArgumentException(),
        new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null),new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null)))
      assertTrue(VisibilityDelivery.pause(1,refused)>=750);
  }
}
