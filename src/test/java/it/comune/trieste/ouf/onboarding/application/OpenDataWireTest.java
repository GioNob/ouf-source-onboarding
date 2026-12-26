package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.uuid;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class OpenDataWireTest {
  private final ObjectNode fixture=parse(Files.readAllBytes(Path.of("contracts/row-qualification/open-data.json")));
  OpenDataWireTest() throws Exception {}

  static byte[] bytes(JsonNode node) { return canonical(node).getBytes(StandardCharsets.UTF_8); }

  @Test void transientBackoffRespectsPeerAndStopsAtTheBudget() {
    var temporary=new RowDelivery.Transient(0,503);
    long[] steps={5,15,60,300,900};
    for(int i=0;i<steps.length;i++) {
      long delay=OpenDataVersion.delay(temporary,i+1);
      assertTrue(delay>=steps[i] && delay<=steps[i]*1.2);
    }
    assertEquals(7200,OpenDataVersion.delay(new RowDelivery.Transient(7200,429),2));
    assertEquals(-1,OpenDataVersion.delay(temporary,128));
    assertEquals(-1,OpenDataVersion.delay(new SecurityException(),1));
    assertEquals(-1,OpenDataVersion.delay(new IllegalArgumentException(),1));
  }

  @Test void allGatewayExamples() {
    assertEquals("sha256:45869aeb15c8f0a10316111693a0c29bc137b66d836653664f00ef9f2c9ecde3",hash(fixture));
    for(var example:fixture.required("cases")) {
      var body=example.required("body");
      var id=uuid(body.get("eventId"));
      String tenant=body.get("tenant").asText(),source=body.get("sourceId").asText();
      var state=JSON.createObjectNode().put("bundleRef",body.get("bundleRef").asText())
          .put("number",body.get("baseNumber").asLong()).put("stateHash",body.get("baseHash").asText());
      var event=OpenDataWire.event(id,tenant,source,state,body.get("number").asLong(),body.get("action").asText(),
          body.get("rule"),body.get("draftHash").textValue(),uuid(body.get("decisionRef")),Instant.parse(body.get("effectiveAt").asText()));
      assertArrayEquals(bytes(body),bytes(event));
      assertEquals(example.get("bodyHash").textValue(),hash(event));
      var lookup=VisibilityWire.lookup(tenant,source,"",id,event);
      assertArrayEquals(bytes(example.get("lookup")),bytes(lookup));
      for(String key:List.of("ack","replay")) if(example.has(key)) {
        ObjectNode response=example.get(key).deepCopy();
        assertArrayEquals(bytes(response.get("state")),bytes(OpenDataWire.verify(response,lookup,key.equals("replay"))));
        assertThrows(IllegalArgumentException.class,()->OpenDataWire.verify(response.deepCopy().put("extra",false),lookup,true));
        assertThrows(IllegalArgumentException.class,()->OpenDataWire.verify(response.deepCopy().put("bodyHash",""),lookup,false));
      }
    }
    var held=OpenDataWire.summary(fixture.required("held"),"review");
    assertEquals(5,held.size());
    assertEquals("HELD",held.path("status").asText());
    assertEquals("review",held.get("reviewUrl").asText());
    assertFalse(held.has("rule"));
  }

  @Test void routeAndCapabilityAreBoundToCsvAndUdp() {
    var url=URI.create("https://gateway.example/api/internal/v1/udp/row-model/onboarding/open-data");
    var key=new RowControlGateway.Key("tenant","$CSV","ONBOARDING","UDP","OPEN_DATA");
    var scope="ouf.udp.onboarding.open-data.write";
    RowControlGateway.validate(key,url,URI.create(url+"/lookup"),scope);
    assertThrows(IllegalArgumentException.class,()->RowControlGateway.validate(key,url,null,scope));
    assertThrows(IllegalArgumentException.class,()->RowControlGateway.validate(key,url,URI.create(url+"/lookup"),"other"));
    assertThrows(IllegalArgumentException.class,()->RowControlGateway.validate(
        new RowControlGateway.Key("tenant","source","ONBOARDING","UDP","OPEN_DATA"),url,URI.create(url+"/lookup"),scope));
  }

  @Test void cardBindsBaseRuleDraftAndPreparation() {
    var j=JSON.createObjectNode().put("expires","later").put("prepareId","first");
    j.set("state",fixture.at("/cases/2/ack/state").deepCopy());
    j.set("rule",fixture.at("/cases/0/body/rule").deepCopy());
    var card=OpenDataWire.card(j);
    for(String path:List.of("/state/stateHash","/state/draft/draftHash","/rule/description","/prepareId")) {
      var changed=j.deepCopy();
      int last=path.lastIndexOf('/');
      ((ObjectNode)changed.at(path.substring(0,last))).put(path.substring(last+1),"changed");
      assertNotEquals(card,OpenDataWire.card(changed));
    }
  }

  @Test void expiredOrChangedDraftCannotBeConfirmed() {
    var j=JSON.createObjectNode().put("prepared",true).put("expires",Instant.now().plusSeconds(600).toString());
    j.set("state",fixture.at("/cases/2/ack/state"));
    j.set("draftHash",j.at("/state/draft/draftHash"));
    assertTrue(OpenData.prepared(j));
    assertFalse(OpenData.prepared(j.deepCopy().put("draftHash","other")));
    assertFalse(OpenData.prepared(j.deepCopy().put("expires",Instant.now().minusSeconds(1).toString())));
  }

  @Test void reconciliationDistinguishesAutomaticHoldsFromAnOlderOrUnrecognisedRule() {
    ObjectNode active=fixture.at("/cases/1/ack/state").deepCopy();
    assertTrue(OpenDataWire.publicRule(active));
    var other=active.deepCopy().put("stateHash",VisibilityWire.EMPTY);
    assertTrue(OpenDataWire.requiresStop(active,other));
    assertFalse(OpenDataWire.requiresStop(active,other.put("status","HELD")));
    assertTrue(OpenDataWire.requiresStop(active,other.put("number",0).put("status","OFF")));
    assertTrue(OpenDataWire.requiresStop(JSON.createObjectNode(),active));
    assertFalse(OpenDataWire.requiresStop(active,active.deepCopy()));
  }

  @Test void stopWinsAcrossRestartAndNeverReplaysTheApproval() {
    for(int i:List.of(0,1)) {
      var j=JSON.createObjectNode();
      j.set("state",fixture.at("/cases/0/ack/state"));
      j.set("flight",fixture.at("/cases/"+i+"/body"));
      OpenDataDelivery.stop(j,"tenant","source",UUID.randomUUID(),Instant.now());
      var resumed=parse(bytes(j));
      assertEquals("STOP",resumed.at("/flight/action").asText());
      assertTrue(resumed.at("/flight/rule").isNull());
      assertTrue(resumed.at("/flight/draftHash").isNull());
      OpenDataDelivery.stop(resumed,"tenant","source",UUID.randomUUID(),Instant.now());
      assertArrayEquals(bytes(j),bytes(resumed));
    }
  }

  @Test void restoreOfOlderRuleOrMissingExportQueuesOnlyRemoval() {
    for(var saved:List.of(JSON.nullNode(),JSON.createObjectNode().put("number",2),JSON.createObjectNode().put("stop",true))) {
      var j=JSON.createObjectNode();
      j.set("state",fixture.at("/cases/1/ack/state"));
      j.set("flight",fixture.at("/cases/1/body"));
      OpenDataRecovery.reconcile(j,saved,"tenant","source",Instant.now());
      assertEquals("STOP",j.at("/flight/action").asText());
      assertEquals(1,j.at("/flight/baseNumber").asInt());
      var prior=j.deepCopy();
      OpenDataRecovery.reconcile(j,saved,"tenant","source",Instant.now());
      assertEquals(prior,j);
    }
  }
}
