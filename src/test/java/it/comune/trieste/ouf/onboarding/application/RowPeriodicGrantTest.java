package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicControl.Producer.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RowPeriodicGrantTest {
  private static final Instant NOW=Instant.parse("2026-01-15T09:03:00Z");
  private static final String VERSION="10000000-0000-4000-8000-000000000033";
  private static final String READER="client-test-i";
  private ObjectNode c8;

  @BeforeEach void fixture() throws IOException {
    try (var stream=getClass().getResourceAsStream("/row-periodic-c8.json")) {
      c8=parse(Objects.requireNonNull(stream).readAllBytes());
    }
  }

  @Test void buildsThreeC8GrantsCommandsAndBothAssents() {
    c8.required("pins").properties().forEach(pin -> {
      JsonNode value=c8;
      for (String segment:pin.getKey().split("\\.")) value=value.required(segment);
      assertEquals(pin.getValue().textValue(),hash(value),pin.getKey());
    });
    var p=obj(c8,"P");
    assertEquals(14,p.size());
    var query=obj(c8,"query");
    var proof=obj(c8,"proof");
    assertEquals(canonical(proof),canonical(query.deepCopy().put("state","INSTALLED")));
    RowPeriodicGrant.verifyJob(proof,p,query.get("attestationRef"));
    JsonNode prior=null;
    for (String name:List.of("first","second","third")) {
      var vector=obj(c8,name);
      var request=obj(vector,"request");
      if (prior!=null) assertEquals(prior,request.get("base"));
      var lot=request.get("lot");
      var built=RowPeriodicGrant.request(reservation(request),p.get("scope"),p.get("bundleHash"),lot.get("revision"));
      assertEquals(canonical(request),canonical(built));
      assertEquals(canonical(vector.get("command")),canonical(RowPeriodicGrant.command(built.get("lot"))));

      var expected=obj(vector,"grant");
      var history=history(expected);
      var events=RowPeriodicControl.events(p,mappingPins(),READER,history,NOW);
      var grant=RowPeriodicGrant.body(p,built,obj(expected,"attestationRefs"),events,expected.get("sourceCapability").textValue(),
          obj(expected,"listChanges"));
      assertEquals(29,grant.size());
      assertEquals(canonical(expected),canonical(grant));
      assertEquals(canonical(vector.get("O")),canonical(RowPeriodicControl.yes(grant,ONBOARDING)));
      assertEquals(canonical(vector.get("A")),canonical(RowPeriodicControl.yes(grant,AUTHORIZATION)));
      RowPeriodicControl.verifyYes(grant,ONBOARDING,vector.get("O"),NOW);
      RowPeriodicControl.verifyYes(grant,AUTHORIZATION,vector.get("A"),NOW);
      prior=vector.get("result");
    }
  }

  @Test void negativeHeadKeepsOriginalGrantHashEvenWithMissingPredecessor() {
    var grant=obj(obj(c8,"third"),"grant");
    var deny=obj(c8,"deny");
    var veto=wire(deny,AUTHORIZATION).put("eventId","10000000-0000-4000-8000-000000000009")
        .put("allowed",false).put("freshUntil",deny.get("effectiveAt").textValue());
    assertEquals(canonical(deny),canonical(RowPeriodicControl.denial(grant,AUTHORIZATION,veto,READER,VERSION,NOW)));
    var skipped=veto.deepCopy().put("sequence",3);
    var gap=RowPeriodicControl.denial(grant,AUTHORIZATION,skipped,READER,VERSION,NOW);
    assertFalse(gap.get("allowed").booleanValue());
    assertEquals(3L,gap.get("sequence").longValue());
    assertEquals(deny.get("grantHash"),gap.get("grantHash"));
    assertThrows(IllegalArgumentException.class,() ->
        RowPeriodicControl.denial(grant,ONBOARDING,veto,READER,VERSION,NOW));
  }

  @Test void preflightRequiresFourTrueFlagsExactFieldsAndCommonExpiryBeforeInstall() {
    var input=input();
    var candidate=input.archive().deepCopy();
    obj(candidate,"evidence").remove("attestations");
    assertEquals(input.facts(),RowPeriodicGrant.preflight(input.facts(),candidate,input.profile(),NOW));
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.preflight(input.facts(),input.archive(),input.profile(),NOW));
    for (String flag:List.of("reserved","policyVerified","historyVerified","newPractice")) {
      var falseFlag=input.facts().deepCopy().put(flag,false);
      assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.preflight(falseFlag,candidate,input.profile(),NOW));
    }
    var shortExpiry=input.facts().deepCopy().put("expiresAt","2026-01-15T09:59:59Z");
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.preflight(shortExpiry,candidate,input.profile(),NOW));
    var sameSize=input.facts().deepCopy().put("other",true);
    sameSize.remove("reserved");
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.preflight(sameSize,candidate,input.profile(),NOW));
  }

  @Test void onlyTwoIndependentYesRepliesToFullGrantExposeThePair() {
    var input=input();
    var draft=RowPeriodicGrant.prepare(input,READER,NOW);
    var grant=draft.grant();
    String digest=draft.grantHash();
    var onb=RowPeriodicControl.yes(grant,ONBOARDING);
    var auth=RowPeriodicControl.yes(grant,AUTHORIZATION);
    assertEquals(digest,onb.get("grantHash").textValue());
    var pair=draft.confirmed(onb,auth,NOW);
    assertEquals(2,pair.size());
    assertEquals(canonical(grant),canonical(pair.get("grant")));
    assertEquals(canonical(RowPeriodicGrant.command(grant.get("lot"))),canonical(pair.get("command")));
    assertTrue(grant.get("udpInstalled").isBoolean());
    assertTrue(grant.get("udpInstalled").booleanValue());
    grant.put("expiresAt","2026-01-15T09:04:00Z");
    assertEquals(canonical(pair),canonical(draft.confirmed(onb,auth,NOW)));

    for (var bad:List.<JsonNode>of(auth.deepCopy().put("extra",true),auth.deepCopy().put("allowed",false),
        auth.deepCopy().set("allowed",JSON.createObjectNode()),auth.deepCopy().put("version",VERSION),
        auth.deepCopy().put("grantHash",hash(input.facts())),auth.deepCopy().put("grantHash",hash(input.request())),
        auth.deepCopy().put("expiresAt","2026-01-15T09:04:00Z"),onb)) {
      assertThrows(IllegalArgumentException.class,() -> draft.confirmed(onb,bad,NOW));
    }
    assertThrows(IllegalArgumentException.class,() -> draft.confirmed(onb,null,NOW));
    assertThrows(IllegalArgumentException.class,() -> draft.confirmed(null,auth,NOW));
    assertThrows(IllegalArgumentException.class,() -> draft.confirmed(onb,auth,Instant.parse("2026-01-15T10:00:00Z")));
    var objectInstalled=draft.grant().set("udpInstalled",input.authorizationJob());
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.completeHash(objectInstalled));
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.completeHash(draft.grant().put("udpInstalled",false)));
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.completeHash(draft.grant().put("fileProof",true)));
  }

  @Test void rejectsMissingOrInconsistentJobsCandidateEvidenceAndCheckReferences() {
    var input=input();
    for (var bad:List.<JsonNode>of(input.authorizationJob().deepCopy().set("state",JSON.getNodeFactory().textNode("ACK")),
        input.authorizationJob().deepCopy().set("attestationRef",JSON.getNodeFactory().textNode(VERSION)),
        obj(input.archive(),"evidence").at("/attestations/1"))) {
      assertThrows(IllegalArgumentException.class,() -> prepareWithJobs(input,input.onboardingJob(),bad));
    }
    assertThrows(IllegalArgumentException.class,() -> prepareWithJobs(input,null,input.authorizationJob()));
    var evidence=obj(input.archive(),"evidence");
    var i=(ObjectNode)evidence.at("/attestations/0");
    var u=(ObjectNode)evidence.at("/attestations/1");
    var iRef=i.get("attestationRef");
    i.put("attestationRef","ingestion:"+"a".repeat(64));
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,READER,NOW));
    i.set("attestationRef",iRef);
    u.put("expiresAt","2026-01-15T09:59:00Z");
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,READER,NOW));
    u.set("expiresAt",input.facts().get("attestationExpiresAt"));
    input.facts().put("candidateHash",hash(input.facts()));
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,READER,NOW));
    var evidenceDrift=input();
    obj(evidenceDrift.archive(),"evidence").put("generation","unknown");
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(evidenceDrift,READER,NOW));
  }

  @Test void rejectsUnprovenV61AndV62OperationsCountersAndFreshness() {
    var input=input();
    var v=input.history();
    for (var bad:List.of(new RowPeriodicControl.History(null,false,v.onboarding(),v.authorization()),
        new RowPeriodicControl.History(1L,false,v.onboarding(),v.authorization()),
        new RowPeriodicControl.History(0L,true,v.onboarding(),v.authorization()),
        new RowPeriodicControl.History(0L,false,v.onboarding(),List.of()))) {
      assertThrows(IllegalArgumentException.class,() -> events(input,bad));
    }
    var a=v.authorization().getFirst().wire();
    for (var bad:List.of(a.deepCopy().put("operation","WITHDRAW"),a.deepCopy().put("version",11),
        a.deepCopy().put("authorityVersion",VERSION),a.deepCopy().put("sequence",2),a.deepCopy().put("allowed",false),
        a.deepCopy().put("withdrawalHead",1),a.deepCopy().put("freshUntil","2026-01-15T09:59:00Z"),
        a.deepCopy().put("effectiveAt","2026-01-15T09:04:00Z"),a.deepCopy().put("scope","[\"MAPPING_READ\"]"))) {
      assertThrows(IllegalArgumentException.class,() -> events(input,new RowPeriodicControl.History(0L,false,v.onboarding(),
          List.of(new RowPeriodicControl.Event(bad,true)))));
    }
    assertThrows(IllegalArgumentException.class,() -> events(input,new RowPeriodicControl.History(0L,false,v.onboarding(),
        List.of(new RowPeriodicControl.Event(a,false)))));
  }

  @Test void deniesChangedRequestAgainstReservedSlot() {
    for (String key:List.of("snapshotGeneration","dueAt","commandHash","lotId","extra")) {
      var input=input();
      var request=input.request();
      switch (key) {
        case "snapshotGeneration" -> request.put(key,2);
        case "dueAt" -> request.put(key,"2026-01-15T09:01:00Z");
        case "commandHash" -> request.put(key,hash(request));
        case "lotId" -> {
          var lot=obj(request,"lot").put(key,VERSION);
          request.put("commandHash",hash(RowPeriodicGrant.command(lot)));
        }
        default -> obj(request,"lot").put("generation",1);
      }
      assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,READER,NOW),key);
    }
    var first=obj(obj(c8,"first"),"request");
    var second=obj(obj(c8,"second"),"request");
    var reusedBase=second.deepCopy();
    reusedBase.set("base",first.get("base"));
    var grant=obj(obj(c8,"second"),"grant");
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.body(obj(c8,"P"),reusedBase,
        obj(grant,"attestationRefs"),obj(grant,"events"),grant.get("sourceCapability").textValue(),obj(grant,"listChanges")));
  }

  @Test void requiresBothSwitchesAndCompleteSourceBoundProfile() {
    var input=input();
    var scope=input.facts().get("scope");
    var actor=new PrincipalContext("service",scope.get("tenant").textValue(),PrincipalContext.ActorType.SERVICE,READER,
        "fixture","issuer","audience",Set.of("ouf.onboarding.lot-grant.request"));
    var source=scope.get("sourceId").textValue();
    for (var flags:List.of(List.of(false,false),List.of(false,true),List.of(true,false))) {
      var service=new RowIngestionDecision(null,READER,Optional.empty(),Optional.empty(),flags.get(0),flags.get(1));
      assertThrows(SecurityException.class,() -> service.periodicDraft(actor,source,input,NOW));
    }
    var service=new RowIngestionDecision(null,READER,Optional.empty(),Optional.empty(),true,true);
    assertThrows(SecurityException.class,() -> service.periodicDraft(actor,"another-source",input,NOW));
    var profile=new RowPeriodicGrant.Profile("",input.profile().gatewayCertificateSha256(),input.profile().fetchScope(),
        input.profile().policyUntil());
    var incomplete=new RowPeriodicGrant.Input(input.facts(),input.archive(),input.request(),input.slot(),input.onboardingJob(),
        input.authorizationJob(),input.history(),profile,input.listChanges());
    assertThrows(IllegalArgumentException.class,() -> service.periodicDraft(actor,source,incomplete,NOW));
    assertEquals(RowPeriodicGrant.prepare(input,READER,NOW).grantHash(),service.periodicDraft(actor,source,input,NOW).grantHash());
  }

  private RowPeriodicGrant.Input input() {
    var p=obj(c8,"P").deepCopy();
    var scope=obj(p,"scope");
    var first=obj(c8,"first");
    var request=obj(first,"request").deepCopy();
    var mapping=mappingPins().put("contract",RowV2.BUNDLE).put("generation",p.get("generation").textValue())
        .put("configurationHash",hash(JSON.getNodeFactory().textNode("fixture-config")))
        .put("authorityPolicyRef","fixture-policy").put("changeRepresentationProfile","FULL_SNAPSHOT");
    mapping.set("scope",scope);
    var mappingModel=mapping.putObject("model").put("contract",RowV2.CONTRACT).put("revision",2)
        .put("analysisId","fixture-analysis");
    mappingModel.putObject("catalog").put("version","fixture-catalog");
    var source=mapping.putObject("source").put("mode","SCHEMA").put("schemaVersion","fixture-schema")
        .put("schemaHash",hash(JSON.getNodeFactory().textNode("fixture-schema")));
    source.putObject("unitProfileRef").put("unitRef","collection:0");
    mapping.put("bundleHash",hash(mapping));

    var publication=JSON.createObjectNode().put("bundleId","bundle-a").put("bundleVersion","1")
        .put("createdFromOnboardingVersion",VERSION).put("configurationHash",mapping.get("configurationHash").textValue())
        .put("checksum",hash(JSON.getNodeFactory().textNode("native")));
    publication.putObject("source").put("sourceId",scope.get("sourceId").textValue()).put("acquisitionMode","PULL")
        .put("sourceKind","EXTERNAL_API");
    publication.putArray("objectTypes").addObject().set("typeCode",scope.get("typeCode"));
    publication.putObject("changeRepresentationProfile").put("mode","FULL_SNAPSHOT");

    var evidence=JSON.createObjectNode();
    evidence.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
    for (String key:List.of("scope","bundleHash","onboardingVersionId","configRevision","configurationHash","generation",
        "authorityPolicyRef","changeRepresentationProfile")) evidence.set(key,mapping.get(key));
    var model=mappingModel.deepCopy();
    model.set("tenant",scope.get("tenant"));
    model.set("source",source.deepCopy().put("sourceId",scope.get("sourceId").textValue()));
    model.putObject("result").put("status","ATTESA_LOTTO");
    evidence.set("model",model);

    var archive=JSON.createObjectNode();
    archive.set("publication",publication);
    archive.set("mapping",mapping);
    archive.set("evidence",evidence);
    p.put("candidateHash",hash(archive)).put("evidenceHash",hash(evidence)).set("bundleHash",mapping.get("bundleHash"));
    var job=obj(c8,"proof").deepCopy().put("candidateHash",p.get("candidateHash").textValue());
    var attestations=evidence.putArray("attestations");
    for (String consumer:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=attestations.addObject().put("consumer",consumer).put("compatible",true)
          .put("attestationRef",consumer.equals("UDP")?job.get("attestationRef").textValue():"ingestion:"+p.get("candidateHash").textValue().substring(7));
      for (String key:List.of("configurationHash","configRevision","bundleHash")) proof.set(key,mapping.get(key));
      proof.set("expiresAt",p.get("attestationExpiresAt"));
    }
    obj(request,"lot").set("bundleHash",p.get("bundleHash"));
    request.put("commandHash",hash(RowPeriodicGrant.command(request.get("lot"))));
    var profile=new RowPeriodicGrant.Profile(p.get("onboardingClient").textValue(),p.get("gatewayCertificateSha256").textValue(),
        "test.fetch",Instant.parse("2026-01-15T10:00:00Z"));
    return new RowPeriodicGrant.Input(p,archive,request,reservation(request),job.deepCopy(),job,history(first.get("grant")),
        profile,JSON.createObjectNode());
  }

  private static RowPeriodicGrant.Reservation reservation(JsonNode request) {
    var lot=request.get("lot");
    return new RowPeriodicGrant.Reservation(id(request,"publicationId"),id(request,"receiptId"),request.get("dueAt").textValue(),
        id(request,"scopeId"),request.get("snapshotGeneration").longValue(),id(lot,"lotId"),id(lot,"ingestionRunId"),request.get("base").deepCopy());
  }

  private static RowPeriodicControl.History history(JsonNode grant) {
    return new RowPeriodicControl.History(0L,false,
        List.of(new RowPeriodicControl.Event(wire(grant.at("/events/ONBOARDING/0"),ONBOARDING),true)),
        List.of(new RowPeriodicControl.Event(wire(grant.at("/events/AUTHORIZATION/0"),AUTHORIZATION),true)));
  }

  private static ObjectNode wire(JsonNode entry,RowPeriodicControl.Producer producer) {
    var scope=entry.get("scope");
    String ref=scope.get("bundleRef").textValue();
    var wire=JSON.createObjectNode().put("producer",producer.name()).put("version",VERSION).put("decisionRef","fixture-decision")
        .put("configRevision",4).put("withdrawalHead",0).put("freshUntil","2026-01-15T10:00:00Z").put("allowed",true);
    wire.set("authorityVersion",entry.get("version"));
    for (String key:List.of("sequence","effectiveAt","eventId")) if (entry.has(key)) wire.set(key,entry.get(key));
    for (String key:List.of("tenant","sourceId","bundleRef")) wire.set(key,scope.get(key));
    if (producer==ONBOARDING) return wire.put("operation","PUBLISH").put("scope","PUBLISH:"+ref);
    return wire.put("operation","MAPPING_READ").put("scope",canonical(JSON.createArrayNode().add("MAPPING_READ").add(ref).add(READER)));
  }

  private static ObjectNode mappingPins() {
    return JSON.createObjectNode().put("configRevision",4).put("onboardingVersionId",VERSION);
  }

  private static void prepareWithJobs(RowPeriodicGrant.Input input,JsonNode onb,JsonNode auth) {
    RowPeriodicGrant.prepare(new RowPeriodicGrant.Input(input.facts(),input.archive(),input.request(),input.slot(),onb,auth,
        input.history(),input.profile(),input.listChanges()),READER,NOW);
  }

  private static ObjectNode events(RowPeriodicGrant.Input input,RowPeriodicControl.History history) {
    return RowPeriodicControl.events(input.facts(),obj(input.archive(),"mapping"),READER,history,NOW);
  }

  private static ObjectNode obj(JsonNode node,String key) { return (ObjectNode)node.required(key); }
  private static UUID id(JsonNode node,String key) { return UUID.fromString(node.required(key).textValue()); }
}
