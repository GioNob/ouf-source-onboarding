package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingTest.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ReferenceReviewTest {
  @Test void chatExposesOnlyTheBoolean() {
    var body=new LinkedHashMap<String,Object>();
    body.put("version",7);
    body.put("questions",List.of("private"));
    var key="referenceReviewPending";
    for(Object invalid:List.of("true",1,Map.of("ruleId","private"))) {
      body.put(key,invalid);
      assertEquals("{\"version\":7}",CodelistChatProjection.workflow(body).toString());
    }
    for(boolean value:List.of(false,true)) {
      body.put(key,value);
      assertEquals(JSON.createObjectNode().put("version",7).put(key,value),CodelistChatProjection.workflow(body));
    }
  }

  @Test void onlyAutomaticUndecidedQuestions() {
    var option=JSON.createObjectNode();
    option.putObject("candidate").put("evidence","HUMAN_MAPPING");
    assertFalse(ReferenceReview.pending("PROPOSED",List.of(option)));
    var automatic=option.deepCopy();
    automatic.withObject("/candidate").put("evidence","QUALIFIED_LABEL");
    assertTrue(ReferenceReview.pending("PROPOSED",List.of(option,automatic)));
    assertTrue(ReferenceReview.pending("PREVIEWED",List.of(automatic)));
    for(String state:List.of("DELIVERED","REVOKED","NOT_A_REFERENCE","WAITING","PREPARING_DEFINITION"))
      assertFalse(ReferenceReview.pending(state,List.of(automatic)));
    assertFalse(ReferenceReview.pending("NEEDS_REVIEW",List.of(automatic.put("withdrawal",true))));
  }

  private static ObjectNode binding() { return (ObjectNode)read(EVENT).get("binding"); }
  private static ReferenceReview.Card card(ObjectNode b) {
    return new ReferenceReview.Card(UUID.fromString(b.get("practiceRef").asText()),"t1",b.get("sourceId").asText(),
        8,1,b.get("configurationHash").asText(),Instant.MAX,null,null,null);
  }
  @Test void ownerAndVersionsAreNotBrowserChoices() {
    var b=binding();
    var proposal=new ReferenceReview.Proposal(b,null,"",null);
    var card=card(b);
    ReferenceReview.allowed(card,proposal,b);
    for(var key:List.of("tenant","sourceId","practiceRef","ruleId","configurationHash","revision","expectedVersion")) {
      var changed=b.deepCopy();
      if(b.get(key).isNumber()) changed.put(key,2);
      else changed.put(key,key.equals("tenant")?"another":key.equals("configurationHash")?hash(b):
          (key.equals("sourceId")?"csv-":"")+UUID.randomUUID());
      assertThrows(IllegalArgumentException.class,()->ReferenceReview.allowed(card,proposal,changed),key);
    }
    var expired=new ReferenceReview.Card(card.id(),card.tenant(),card.source(),8,1,card.config(),Instant.now(),null,null,null);
    assertThrows(IllegalArgumentException.class,()->expired.matches(b));
    var other=b.deepCopy();
    other.withObject("/spec/target").putNull("sourceId");
    assertThrows(IllegalArgumentException.class,()->ReferenceReview.allowed(card,proposal,other));
  }

  @Test void bindingLimitsNfcAndClosedFields() {
    for(var k:List.of("spec","tenant","ruleId","revision","expectedVersion","sourceId","configurationHash","contract","practiceRef")) {
      var missing=binding();
      missing.remove(k);
      assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.shape(missing),k);
      assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.shape(binding().putNull(k)),k);
    }
    for(var b:List.of(binding().put("revision","1"),binding().put("revision",0),binding().put("revision",2147483648L),
        binding().put("expectedVersion",-1),binding().put("expectedVersion",1.0),binding().put("decisionRef","forged"),
        binding().put("configurationHash","sha256:0"),binding().put("ruleId",new UUID(0,0).toString()),
        binding().put("practiceRef","wrong"))) assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.shape(b));
    for(int n:List.of(-1,512)) {
      var b=binding();
      ((ObjectNode)b.at("/spec/components/0")).put("ordinal",n);
      assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.shape(b));
    }
    for(String sep:List.of("","123456789","\r","🙂".repeat(5))) {
      var b=binding();
      b.withObject("/spec").put("separator",sep);
      assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.shape(b));
    }
    for(String marker:List.of("","a".repeat(65),"e\u0301","??")) {
      var b=binding();
      ((ArrayNode)b.at("/spec/placeholders")).add(marker);
      assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.shape(b));
    }
    for(String text:List.of(EVENT+"{}",EVENT.replaceFirst("\\{","{\"eventId\":null,"),"\ufeff"+EVENT))
      assertThrows(IllegalArgumentException.class,()->read(text));
  }

  @Test void orderedComponentsPrecisionAndTechnicalReuse() {
    var b=binding();
    var def=read(DEF);
    var key=ReferenceBindingV1.compatibility(b,def);
    b.put("revision",2).put("practiceRef",UUID.randomUUID().toString());
    ((ObjectNode)b.at("/spec/components/0")).put("ordinal",0);
    assertEquals(key,ReferenceBindingV1.compatibility(b,def));
    b.withObject("/spec").put("separator","|");
    assertNotEquals(key,ReferenceBindingV1.compatibility(b,def));
    ((ArrayNode)b.at("/spec/components")).addObject().put("ordinal",1).put("from","urn:test:x").put("to","urn:test:y");
    assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.shape(b));
    b.withObject("/spec").putNull("separator");
    assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.validate(b,def));
    ((ArrayNode)def.at("/profiles/0/modes")).add("nome");
    ((ObjectNode)def.at("/profiles/0")).put("precise",true);
    b.withObject("/spec").put("definitionHash",hash(def));
    assertEquals("REFERENCE_PRECISION_REQUIRED",assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.validate(b,def)).getMessage());
    b.withObject("/spec").put("precisionConfirmed",true);
    ReferenceBindingV1.validate(b,def);
    assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.validate(b,def.put("maxIn",0)));
  }

  @Test void literalSeparatorsAndEffectOrderAreBoundToTheSample() {
    assertEquals(1024,ReferenceBindingV1.tokenCount("a.*".repeat(1023),".*"));
    assertEquals(1025,ReferenceBindingV1.tokenCount(";".repeat(1024),";"));
    var samples=JSON.createArrayNode();
    samples.addObject().put("row",3).putArray("values").add("A;B;??");
    var reply=JSON.createObjectNode().put("snapshotHash",hash(samples));
    var effects=reply.putArray("effects").addObject().put("row",3);
    var tokens=effects.putArray("effects").add("MATCH").add("OPEN");
    assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.preview(binding(),samples,reply));
    tokens.add("IGNORED");
    var open=hash(ReferenceBindingV1.preview(binding(),samples,reply));
    tokens.set(1,TextNode.valueOf("MATCH"));
    assertNotEquals(open,hash(ReferenceBindingV1.preview(binding(),samples,reply)));
    effects.put("row",2);
    assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.preview(binding(),samples,reply));
  }

  @Test void overflowIsOneInvalidRowAndDoesNotHideTheFollowingExample() throws Exception {
    var v=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/row-qualification/csv-practice.json")));
    ObjectNode basis=v.at("/rounds/0/proposal/basis").deepCopy();
    var bytes=("sigla;titolo\nA;\""+"x;".repeat(1024)+"x\"\nB;ok\nC;\""+"y;".repeat(1023)+"y\"\n")
        .getBytes(StandardCharsets.UTF_8);
    basis.set("source",RowCsv.source("fixture",v.at("/pin/unitProfileRef"),"projection-1",";",bytes));
    var outcome=RowCsv.freeze(basis,bytes,RowCsvChoices.NONE).rows().outcome();
    var b=binding();
    var rows=ReferenceReview.samples(basis,bytes,RowCsvChoices.NONE,hash(outcome),b);
    var profile=ReferenceDiscoveryTest.fixture("definition").at("/profiles/0");
    var examples=ReferenceBindingV1.examples(b.get("spec"),rows,profile);
    assertEquals("INVALID",examples.at("/0/citations/0/effect").asText());
    assertEquals(1,examples.at("/0/citations/0/parts").size());
    assertEquals("LOOKUP",examples.at("/1/citations/0/effect").asText());
    assertEquals(1024,examples.at("/2/citations").size());
    assertEquals(hash(examples),hash(ReferenceBindingV1.examples(b.get("spec"),
        ReferenceReview.samples(basis,bytes,RowCsvChoices.NONE,hash(outcome),b),profile)));
  }

  @Test void fileOrderAndHeldRows() throws Exception {
    var v=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/row-qualification/csv-practice.json")));
    ObjectNode basis=v.at("/rounds/0/proposal/basis").deepCopy();
    var csv=new StringBuilder("sigla;titolo\nA;\"A;B;??\"\nshort\n");
    for(int i=0;i<25;i++) csv.append("X").append(i).append(";value\n");
    byte[] bytes=csv.toString().getBytes(StandardCharsets.UTF_8);
    basis.set("source",RowCsv.source("fixture",v.at("/pin/unitProfileRef"),"projection-1",";",bytes));
    var outcome=RowCsv.freeze(basis,bytes,RowCsvChoices.NONE).rows().outcome();
    var rows=ReferenceReview.samples(basis,bytes,RowCsvChoices.NONE,hash(outcome),binding());
    assertEquals(20,rows.size());
    assertEquals("A;B;??",rows.at("/0/values/0").asText());
    assertEquals(2,rows.at("/1/row").intValue());
    assertThrows(IllegalArgumentException.class,()->ReferenceReview.samples(basis,bytes,RowCsvChoices.NONE,"stale",binding()));
  }

  @Test void delegationIsBoundToHumanOperationAndWireBytes(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    byte[] secret=new byte[32];
    new java.security.SecureRandom().nextBytes(secret);
    var file=java.nio.file.Files.writeString(dir.resolve("key"),HexFormat.of().formatHex(secret));
    var signer=new CsvHumanDelegation(file.toString(),"api-test");
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("person-test","t1",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,null,"human-test","https://iam.invalid","api-test",
        Set.of(RowModelService.REVIEW,ManagedOnboardingReviewService.READ,ManagedOnboardingReviewService.PREPARE),
        new it.comune.trieste.ouf.authorization.PrincipalContext.IdentityClaims(Set.of("reviewer"),"human-test",Set.of(),null));
    var saved=ReferenceDelivery.proof(actor);
    assertEquals(actor,ReferenceDelivery.principal(saved));
    var event=ReferenceDiscoveryTest.fixture("install");
    var keyId=ReferenceDiscoveryTest.fixture("ReferenceKeysPageV1").at("/items/0/keyId").asText();
    var reader=saved.deepCopy();
    reader.putArray("scopes").add(ManagedOnboardingReviewService.READ).add(ManagedOnboardingReviewService.PREPARE);
    for(boolean preview:List.of(true,false)) {
      var body=preview?ReferenceDiscoveryTest.fixture("ReferenceKeysV1"):event.deepCopy();
      var human=new CsvHuman.Reviewer(actor,"ths-test",Instant.now().plusSeconds(120));
      var raw=body.toString().getBytes(StandardCharsets.UTF_8);
      if(preview) {
        var unsafe=body.deepCopy();
        unsafe.putArray("samples").addObject().put("row",0).putArray("values").add("A;B;??");
        assertThrows(IllegalArgumentException.class,()->signer.reference(human,unsafe,raw,"onboarding-test",true));
      }
      var limited=new CsvHuman.Reviewer(ReferenceDelivery.principal(reader),"ths-test",human.expiresAt());
      if(!preview) assertThrows(SecurityException.class,()->signer.reference(limited,body,raw,"onboarding-test",false,keyId));
      var signed=signer.reference(preview?limited:human,body,raw,"onboarding-test",preview,preview?null:keyId);
      var proof=parse(Base64.getUrlDecoder().decode(signed.substring(0,signed.indexOf('.'))));
      assertEquals(hash(body).substring(7),proof.get("requestHash").asText());
      assertEquals(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(raw)),proof.get("bodyHash").asText());
      assertEquals(preview?5:8,proof.get("binding").size());
      if(!preview) {
        assertEquals(5,body.size());
        assertEquals(keyId,proof.at("/binding/keyId").asText());
        var revoke=body.deepCopy().put("action","REVOKE");
        var token=signer.reference(human,revoke,revoke.toString().getBytes(StandardCharsets.UTF_8),"onboarding-test",false,null);
        assertFalse(parse(Base64.getUrlDecoder().decode(token.substring(0,token.indexOf('.')))).get("binding").has("keyId"));
      }
      assertEquals(preview?ManagedOnboardingReviewService.PREPARE:RowModelService.REVIEW,proof.path("capability").asText());
      assertEquals(30,proof.path("exp").asLong()-proof.path("iat").asLong());
      assertFalse(proof.toString().contains("A;B;??"));
      assertThrows(SecurityException.class,()->signer.reference(new CsvHuman.Reviewer(actor,"ths-test",Instant.EPOCH),
          body,raw,"onboarding-test",preview,preview?null:keyId));
    }
  }

  @Test void uncertainDeliveryAndProlongedOutage() {
    var event=read(EVENT);
    var lookup=ReferenceDelivery.lookup(event);
    assertEquals(4,lookup.size());
    assertFalse(lookup.has("binding"));
    var reply=lookup.deepCopy().put("status","ABSENT").putNull("state");
    reply.remove(List.of("tenant","sourceId"));
    assertFalse(ReferenceDelivery.accepted(event,reply,true));
    assertThrows(IllegalArgumentException.class,()->ReferenceDelivery.accepted(event,reply,false));
    reply.remove("status");
    reply.put("duplicate",true).put("applied",true).put("receiptRef",UUID.randomUUID().toString());
    var state=reply.putObject("state").put("ruleId",event.at("/binding/ruleId").asText()).put("version",1)
        .putNull("activeVersion").put("status","PREPARING").putNull("code");
    assertTrue(ReferenceDelivery.accepted(event,reply,true));
    assertTrue(ReferenceDelivery.accepted(event,reply,true));
    state.put("version",2);
    assertThrows(IllegalArgumentException.class,()->ReferenceDelivery.accepted(event,reply,true));
    state.put("version",1).put("status","ACTIVE");
    assertThrows(IllegalArgumentException.class,()->ReferenceDelivery.accepted(event,reply,true));
    state.put("activeVersion",1);
    assertTrue(ReferenceDelivery.accepted(event,reply,true));
    assertThrows(IllegalArgumentException.class,()->ReferenceDelivery.accepted(event.put("action","REVOKE"),reply,true));
    for(int attempts:List.of(128,129,10000,Integer.MAX_VALUE)) {
      long delay=ReferenceWork.backoff(attempts);
      assertTrue(delay>=900 && delay<=1080);
    }
    for(int s:List.of(408,425,429,500,502,503,504,599))
      assertTrue(RowRetry.seconds(0,new RowDelivery.Transient(7200,s))>=7200);
  }
  @Test void privateRefusalsAreClosedAndRetainTheirMeaning() {
    for(var code:List.of("REFERENCE_EVENT_CONFLICT","REFERENCE_CURSOR_STALE","REFERENCE_COMPONENT_INVALID")) {
      var problem=JSON.createObjectNode().put("status","REJECTED").put("code",code);
      assertEquals(code,RowControlGateway.referenceFailure(code.endsWith("INVALID")?422:409,problem).getMessage());
      assertEquals("REFERENCE_ARGUMENTS",RowControlGateway.referenceFailure(400,problem).getMessage());
    }
  }
}
