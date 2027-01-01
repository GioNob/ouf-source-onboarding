package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.uuid;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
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

  @Test void firstChoiceStillWorksAfterTwentyOnePages() {
    var j=JSON.createObjectNode().put("expires","later").put("prepareId","first");
    j.set("state",fixture.at("/cases/2/ack/state"));
    j.set("rule",fixture.at("/cases/0/body/rule"));
    var input=JSON.createObjectNode();
    var rows=input.putArray("rows");
    var first=JSON.createArrayNode();
    for(int page=0;page<21;page++) {
      var items=JSON.createArrayNode();
      for(int i=0;i<50;i++) {
        String id=new UUID(0,50*page+i).toString();
        var row=items.addObject().put("id",id);
        row.put("valueHash",hash(row));
        if(page==0 && i==0) rows.add(row.deepCopy().put("publish",false));
      }
      if(page==0) first.addAll(items);
      OpenDataRows.view(j,"FILE",page==0,items);
    }
    assertEquals(1000,j.required("FILE").size());
    j.put("prepared",true).put("ruleVersion",OpenDataRule.VERSION).put("expires",Instant.now().plusSeconds(600).toString());
    j.withObject("/state/draft").put("status","READY");
    j.set("draftHash",j.requiredAt("/state/draft/draftHash"));
    var missing=OpenDataRows.missing(j,input);
    assertEquals(Set.of(new UUID(0,0).toString()),missing);
    var originallySeen=first.deepCopy();
    originallySeen.remove(49);
    var ids=new ArrayList<String>();
    originallySeen.forEach(item->ids.add(item.get("id").asText()));
    var page=new OpenDataRows.Page("FILE",null,OpenDataRows.pageHash(originallySeen),ids);
    var checked=new OpenDataRows.Rechecked(OpenDataWire.card(j),JSON.createObjectNode());
    assertThrows(IllegalArgumentException.class,()->checked.accept(page,missing,c->fragment(null)));
    checked.accept(page,missing,c->fragment(null,first));
    var proof=OpenDataRows.proof(checked.restore(j),input,JSON.createArrayNode());
    assertEquals(rows.get(0).get("valueHash"),proof.get(new UUID(0,0).toString()));
    assertEquals(1000,j.required("FILE").size());
    ((ObjectNode)rows.get(0)).put("publish",true);
    assertThrows(IllegalArgumentException.class,()->OpenDataRows.proof(checked.restore(j),input,JSON.createArrayNode()));
    j.put("prepareId","changed");
    assertThrows(IllegalArgumentException.class,()->checked.restore(j));
  }

  private static ObjectNode fragment(String next,JsonNode... items) {
    var result=JSON.createObjectNode().put("partial",next!=null).put("nextCursor",next);
    var data=result.putArray("items");
    for(var item:items) if(item.isArray()) data.addAll((com.fasterxml.jackson.databind.node.ArrayNode)item);
    else data.add(item);
    return result;
  }

  @Test void recheckFollowsEmptyAndShortPagesAndProvesExactlyTheOriginalSequence() {
    var a=JSON.createObjectNode().put("id","a").put("valueHash","first");
    var b=JSON.createObjectNode().put("id","b").put("valueHash","second");
    var extra=JSON.createObjectNode().put("id","extra").put("valueHash","unseen");
    var page=new OpenDataRows.Page("HELD","start",OpenDataRows.pageHash(JSON.createArrayNode().add(a).add(b)),List.of("a","b"));
    var checked=new OpenDataRows.Rechecked("card",JSON.createObjectNode());
    var missing=Set.of("a","extra");
    for(var tail:List.of(fragment(null),fragment(null,extra,b),fragment(null,a,b),
        fragment(null,b.deepCopy().put("valueHash","changed")),fragment("start"))) {
      assertThrows(IllegalArgumentException.class,()->checked.accept(page,missing,
          c->c.asText().equals("start")?fragment("more",a):tail));
      assertTrue(checked.rows().isEmpty());
    }
    var positions=new ArrayList<String>();
    checked.accept(page,missing,c->{
      positions.add(c.asText());
      return switch(c.asText()) {
        case "start" -> fragment("empty",a);
        case "empty" -> fragment("last");
        case "last" -> fragment("unused",b,extra);
        default -> throw new AssertionError();
      };
    });
    assertEquals(List.of("start","empty","last"),positions);
    assertEquals(JSON.createObjectNode().put("a","first"),checked.rows().get("HELD"));
  }

  @Test void onlyKnownCountsOfTheSameEdition() {
    ObjectNode state=fixture.at("/cases/1/ack/state").deepCopy();
    var summary=OpenDataWire.summary(state,"review");
    assertEquals(1,summary.path("excludedByPerson").asInt(-1));
    assertEquals(1,summary.path("excludedByRule").asInt(-1));
    assertArrayEquals(bytes(fixture.required("openData")),bytes(summary));
    state.putObject("waiting").put("code","ROWS_TO_DECIDE").put("rows",1);
    assertEquals(0,OpenDataWire.summary(state,"review").path("excludedByRule").asInt(-1));
    state.putObject("waiting").put("code","ROWS_TO_DECIDE");
    assertFalse(OpenDataWire.summary(state,"review").has("toDecide"));
    assertFalse(OpenDataWire.summary(state,"review").has("excludedByRule"));
    state.putNull("waiting");
    ((ObjectNode)state.get("published")).remove("notIncluded");
    assertFalse(OpenDataWire.summary(state,"review").has("excludedByRule"));
    ((ObjectNode)state.get("rule")).remove("rows");
    assertFalse(OpenDataWire.summary(state,"review").has("excludedByPerson"));
  }

  @Test void unknownExclusionsNeedBothFirstPagesOfThisCardAndKeepChatShape() {
    var j=JSON.createObjectNode().put("expires","later").put("prepareId","first");
    ObjectNode state=fixture.at("/cases/2/ack/state").deepCopy();
    state.putObject("waiting").put("code","EXCLUDED_ROWS_UNKNOWN").put("rows",3);
    j.set("state",state);
    j.set("rule",fixture.at("/cases/0/body/rule"));
    var summary=OpenDataWire.summary(state,"review");
    assertEquals(3,summary.path("toDecide").asInt());
    assertEquals(5,summary.size());
    for(String field:List.of("status","reviewUrl","url","rows","toDecide")) assertTrue(summary.has(field));
    var items=JSON.createArrayNode();
    OpenDataRows.view(j,"FILE",true,items);
    OpenDataRows.view(j,"OUT",false,items);
    assertFalse(OpenDataRows.reviewed(j));
    OpenDataRows.view(j,"OUT",true,items);
    assertTrue(OpenDataRows.reviewed(parse(bytes(j))));
    j.put("prepareId","next");
    OpenDataRows.view(j,"FILE",true,items);
    assertFalse(OpenDataRows.reviewed(j));
  }

  @Test void fileProofCannotAuthorizeYesAndNoSurvivesStopRestoreAndFailedApproval() throws Exception {
    var f=new OpenDataRuleTest();
    var j=JSON.createObjectNode().put("expires","later").put("prepareId","first");
    j.set("state",fixture.at("/cases/2/ack/state"));
    j.set("rule",f.build());
    var id=UUID.randomUUID().toString();
    var row=JSON.createObjectNode().put("id",id).put("valueHash",hash(f.model));
    OpenDataRows.view(j,"FILE",true,JSON.createArrayNode().add(row));
    f.input.putArray("rows").add(row.put("publish",true));
    var none=JSON.createArrayNode();
    assertThrows(IllegalArgumentException.class,()->OpenDataRows.proof(j,f.input,none));
    row.put("publish",false);
    var rule=f.form().build(f.input,OpenDataRows.proof(j,f.input,none));
    OpenDataRows.remember(j,rule);
    var saved=JSON.createObjectNode();
    saved.set("exclusions",j.required("exclusions"));
    OpenDataDelivery.stop(j,"tenant","source",UUID.randomUUID(),Instant.now());
    assertTrue(j.path("exclusions").has(id));
    var restored=JSON.createObjectNode();
    OpenDataRecovery.reconcile(restored,parse(bytes(saved)),"tenant","source",Instant.now());
    var input=OpenDataRows.answers(restored);
    assertEquals(rule.get("rows"),input.get("rows"));
    input.putArray("rows");
    assertThrows(IllegalArgumentException.class,()->OpenDataRows.proof(restored,input,none));
    OpenDataRows.proof(restored,input,JSON.createArrayNode().add(id));
    assertTrue(restored.path("exclusions").has(id));
    restored.remove("stop");
    restored.set("state",fixture.at("/cases/1/ack/state"));
    restored.set("flight",fixture.at("/cases/1/body"));
    f.input.putArray("rows");
    restored.set("rule",f.build());
    restored.putArray("removed").add(id);
    OpenDataPhase.APPROVE.receive(restored,(ObjectNode)restored.get("state"),false,"tenant","source",Instant.now());
    assertTrue(restored.path("exclusions").has(id));
    restored.set("flight",fixture.at("/cases/1/body"));
    restored.set("rule",fixture.at("/cases/1/ack/state/rule"));
    restored.putArray("removed").add(id);
    OpenDataPhase.APPROVE.receive(restored,(ObjectNode)restored.get("state"),true,"tenant","source",Instant.now());
    assertFalse(restored.path("exclusions").has(id));
    assertEquals(1,restored.path("exclusions").size());
  }

  @Test void transientBackoffRespectsPeerAndStopsAtTheBudget() {
    var temporary=new RowDelivery.Transient(0,503);
    long[] steps={5,15,60,300,900};
    for(int i=0;i<steps.length;i++) {
      long delay=OpenDataVersion.delay(temporary,i+1);
      assertTrue(delay>=steps[i] && delay<=steps[i]*1.2);
    }
    assertEquals(7200,OpenDataVersion.delay(new RowDelivery.Transient(7200,429),2));
    assertEquals(900,OpenDataVersion.delay(temporary,128));
    assertEquals(-1,OpenDataVersion.delay(new SecurityException(),1));
    assertEquals(-1,OpenDataVersion.delay(new IllegalArgumentException(),1));
  }

  @Test void everyServerErrorAndUnreadableHintKeepTheDefaultWait() {
    for(int status=500;status<600;status++) {
      for(var hints:List.of(List.<String>of(),List.of("30","60"),List.of("?"),List.of("999999999999"),List.of("3000000"))) {
        int code=status;
        var error=assertThrows(RowDelivery.Transient.class,
            ()->RowControlGateway.checkAvailability(code,hints));
        assertEquals(status,error.status);
        // Saturate valid delays, ignore malformed values.
        assertEquals(hints.size()==1 && hints.getFirst().length()>5?2678400:0,error.retryAfter);
        assertTrue(OpenDataPhase.PREPARE.delay(error,1)>=5);
        assertTrue(OpenDataPhase.APPROVE.delay(error,1)>=5);
        assertEquals(Math.max(900,error.retryAfter),OpenDataPhase.APPROVE.delay(error,128));
        assertTrue(OpenDataPhase.STOP_BASE.delay(error,129)>=750);
        assertTrue(OpenDataPhase.READ.delay(error,129)>=750);
        assertTrue(OpenDataPhase.STOP.delay(error,129)>=750);
        assertTrue(RowSemantic.serviceFailure(status,hints).transientFailure());
      }
    }
    var future=java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusHours(1)
        .format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
    assertTrue(RowRetry.unavailable(503,List.of(future)).retryAfter>=3590);
    assertEquals(172800,OpenDataPhase.STOP.delay(RowRetry.unavailable(503,List.of("172800")),151));
    assertNull(RowRetry.unavailable(403,List.of("30")));
    assertEquals(-1,OpenDataVersion.delay(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",
        java.time.Duration.ofSeconds(30)),1));
  }

  @Test void expiredWorkloadCanRotateButIdentityDriftIsFinal() {
    var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("test").header("alg","test")
        .issuer("https://issuer.example").audience(List.of("a")).expiresAt(Instant.now().minusSeconds(1))
        .claim("ouf_actor_type","SERVICE").claim("tenant_id","t").claim("scope","read").claim("azp","c").build();
    assertThrows(RowDelivery.Transient.class,()->RowSemantic.checkReader(jwt,"https://issuer.example","a","c","t","read"));
    assertThrows(SecurityException.class,()->RowSemantic.checkReader(jwt,"https://issuer.example","a","c","other","read"));
  }

  @Test void refusedRemovalKeepsTheDecisionAndNeverReplaysTheConsumedEvent() {
    var j=JSON.createObjectNode();
    j.set("state",fixture.at("/cases/1/ack/state"));
    var id=UUID.randomUUID();
    OpenDataDelivery.stop(j,"tenant","source",id,Instant.now());
    var old=j.at("/flight/eventId");
    assertEquals(OpenDataPhase.Next.RETRY_STOP,OpenDataPhase.STOP.receive(j,(ObjectNode)j.get("state"),
        false,"tenant","source",Instant.now()));
    assertNotEquals(old,j.at("/flight/eventId"));
    assertEquals(id.toString(),j.at("/flight/decisionRef").asText());
    assertEquals("STOP",j.at("/flight/action").asText());
    assertTrue(OpenDataPhase.STOP.lookup(130));
  }

  @Test void publishedPracticeKeepsOnlyPublicSummaryFields() {
    String review="https://ouf.example/trusted-human/published-data/?practice="+UUID.randomUUID();
    for(var state:List.of(fixture.at("/cases/1/ack/state"),fixture.required("held"),
        fixture.at("/cases/3/ack/state"),fixture.at("/cases/0/ack/state"))) {
      var summary=OpenDataWire.summary(state,review);
      var visibility=Map.<String,Object>of("visibilityUrl",review,"openData",summary);
      var projected=CodelistChatProjection.publishedRow(visibility);
      assertFalse(CodelistChatProjection.workflow(visibility).has("openData"));
      assertEquals(summary,projected.get("openData"));
      if("ACTIVE".equals(summary.path("status").asText())) assertEquals(7,summary.size());
      if(!OpenDataWire.publicRule(state)) assertTrue(projected.at("/openData/url").isNull());
      summary.set("rule",state.get("rule"));
      summary.put("note","private");
      assertEquals(projected,CodelistChatProjection.publishedRow(visibility));
    }
  }

  @Test void allGatewayExamples() {
    assertEquals("sha256:298de0b3a0d6627fd2466c4d5f0e984cad8dffdd05cc6cbae23b27e8b8a239ae",hash(fixture));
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

  @Test void latePreparationFromAnOlderRuleMustBeRepeated() {
    ObjectNode state=fixture.at("/cases/0/ack/state").deepCopy();
    var j=JSON.createObjectNode();
    j.set("state",state);
    j.set("flight",fixture.at("/cases/0/body"));
    OpenDataPhase.PREPARE.receive(j,state,true,"tenant","source",Instant.now());
    assertEquals("REFUSED",j.path("result").asText());
    assertFalse(j.has("prepared") || j.has("flight"));
  }

  @Test void expiredOrChangedDraftCannotBeConfirmed() {
    var j=JSON.createObjectNode().put("prepared",true).put("ruleVersion",OpenDataRule.VERSION).put("expires",Instant.now().plusSeconds(600).toString());
    j.set("state",fixture.at("/cases/2/ack/state"));
    j.set("draftHash",j.at("/state/draft/draftHash"));
    assertTrue(OpenData.prepared(j));
    j.remove("ruleVersion");
    j.putObject("input").putArray("accepted").addObject().put("signal","HEADER");
    assertFalse(OpenData.prepared(j));
    assertTrue(OpenDataRows.answers(j).required("accepted").isEmpty());
    j.put("ruleVersion",OpenDataRule.VERSION);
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

  @Test void previewPageMatchesTheUdpContract() {
    var columns=JSON.createArrayNode();
    columns.addObject().put("header","nome");
    var draft=TextNode.valueOf("draft");
    var none=NullNode.getInstance();
    var page=JSON.createObjectNode().put("contract",OpenDataWire.CONTRACT).put("draftHash","draft").putNull("nextCursor").put("partial",false);
    page.putArray("header").add("id").add("nome");
    page.putArray("items");
    assertSame(page,OpenData.page(page,columns,"FILE",none,draft));
    // Stopped at the deadline without a visible row: only the cursor lets the person go on.
    assertThrows(RuntimeException.class,()->OpenData.page(page.put("partial",true),columns,"FILE",none,draft));
    assertSame(page,OpenData.page(page.put("nextCursor","next"),columns,"FILE",none,draft));
    assertThrows(RuntimeException.class,()->OpenData.page(page.put("partial","no"),columns,"FILE",none,draft));
    page.remove("partial");
    assertThrows(RuntimeException.class,()->OpenData.page(page,columns,"FILE",none,draft));
  }
}
