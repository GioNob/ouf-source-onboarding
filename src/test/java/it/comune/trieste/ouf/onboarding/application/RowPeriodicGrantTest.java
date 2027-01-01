package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicControl.Producer.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.RowAuthority.RevocationTime;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RowPeriodicGrantTest {
  private static final Instant NOW=Instant.parse("2026-01-15T09:03:00Z");
  private static final String VERSION="10000000-0000-4000-8000-000000000033";
  private static final String READER="client-test-i";
  private ObjectNode c8;
  private ObjectNode envelope;

  @BeforeEach void fixture() throws IOException {
    envelope=parse(Files.readAllBytes(Path.of("contracts","row-qualification","envelope.json")));
    try (var stream=getClass().getResourceAsStream("/row-periodic-c8.json")) {
      c8=parse(Objects.requireNonNull(stream).readAllBytes());
    }
  }

  @Test void thousandsOfAcknowledgedRenewalsKeepOnlyTheVerifiedHeadsInThePair() {
    var original=input();
    var stream=original.history().onboarding();
    var events=new ArrayList<>(stream);
    var reads=new ArrayList<>(original.history().authorization());
    for(int n=2;n<=5000;n++) {
      var wire=stream.getFirst().wire().deepCopy().put("eventId",new UUID(42,n).toString())
          .put("sequence",n).put("authorityVersion",10000L+n);
      events.add(new RowPeriodicControl.Event(wire,true));
      reads.add(new RowPeriodicControl.Event(reads.getFirst().wire().deepCopy()
          .put("eventId",new UUID(43,n).toString()).put("sequence",n).put("authorityVersion",20000L+n),true));
    }
    var history=new RowPeriodicControl.History(0L,false,events,reads);
    var draft=RowPeriodicGrant.prepare(new RowPeriodicGrant.Input(original.facts(),original.archive(),original.request(),
        original.slot(),original.onboardingJob(),original.authorizationJob(),history,original.profile(),original.listChanges()),NOW);
    var grant=draft.grant();
    var pair=draft.confirmed(RowPeriodicControl.yes(grant,ONBOARDING),RowPeriodicControl.yes(grant,AUTHORIZATION),NOW);
    assertEquals(1,pair.at("/grant/events/ONBOARDING").size());
    assertEquals(5000,grant.at("/events/ONBOARDING/0/sequence").asInt());
    assertTrue(canonical(pair).getBytes(java.nio.charset.StandardCharsets.UTF_8).length<32768);
    assertEquals(1,grant.at("/events/AUTHORIZATION").size());
    assertEquals(5000,grant.at("/events/AUTHORIZATION/0/sequence").asInt());
    var csv=RowPeriodicControl.csvEvents(original.facts(),obj(original.archive(),"mapping"),history,NOW,null);
    assertEquals(2,csv.get("ONBOARDING").size()); // The publication id and the current head.
    assertEquals(1,csv.get("AUTHORIZATION").size());
    assertEquals(5000,csv.at("/AUTHORIZATION/0/sequence").asInt());
    events.remove(2000);
    assertThrows(IllegalArgumentException.class,()->events(original,history));
  }

  @Test void compactHeadMustFollowTheAcknowledgedNumberAndVersionOfItsOwnStream() {
    var original=input();
    var wire=original.history().authorization().getFirst().wire().deepCopy().put("sequence",5001).put("authorityVersion",7000);
    var history=new RowPeriodicControl.History(0L,false,original.history().onboarding(),
        List.of(new RowPeriodicControl.Event(wire,true,5000,6999)));
    assertDoesNotThrow(()->events(original,history));
    wire.put("sequence",5002);
    assertThrows(IllegalArgumentException.class,()->events(original,history));
    wire.put("sequence",5001).put("authorityVersion",6999);
    assertThrows(IllegalArgumentException.class,()->events(original,history));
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
      var mapping=mappingPins(p.get("scope"));
      var events=RowPeriodicControl.events(p,mapping,history(expected,mapping),NOW);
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
    var veto=wire(deny,AUTHORIZATION,mappingPins(deny.get("scope"))).put("eventId","10000000-0000-4000-8000-000000000009")
        .put("allowed",false).put("freshUntil",deny.get("effectiveAt").textValue());
    var time=new RevocationTime(NOW,2000);
    assertEquals(canonical(deny),canonical(RowPeriodicControl.denial(grant,AUTHORIZATION,veto,VERSION,time)));
    var at=Instant.parse(veto.get("effectiveAt").asText());
    assertEquals(canonical(deny),canonical(RowPeriodicControl.denial(grant,AUTHORIZATION,veto,VERSION,
        new RevocationTime(at.minusMillis(1),2000))));
    assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,()->
        RowPeriodicControl.denial(grant,AUTHORIZATION,veto,VERSION,new RevocationTime(at.minusSeconds(6),2000)));
    assertThrows(IllegalArgumentException.class,()->RowPeriodicControl.verifyYes(grant,AUTHORIZATION,
        RowPeriodicControl.yes(grant,AUTHORIZATION),Instant.EPOCH));
    var skipped=veto.deepCopy().put("sequence",3);
    var gap=RowPeriodicControl.denial(grant,AUTHORIZATION,skipped,VERSION,time);
    assertFalse(gap.get("allowed").booleanValue());
    assertEquals(3L,gap.get("sequence").longValue());
    assertEquals(deny.get("grantHash"),gap.get("grantHash"));
    assertThrows(IllegalArgumentException.class,() ->
        RowPeriodicControl.denial(grant,ONBOARDING,veto,VERSION,time));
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
    var draft=RowPeriodicGrant.prepare(input,NOW);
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
    var authorizationJob=(ObjectNode)input.authorizationJob();
    for (var bad:List.<JsonNode>of(authorizationJob.deepCopy().put("state","ACK"),
        authorizationJob.deepCopy().put("attestationRef",VERSION),
        obj(input.archive(),"evidence").at("/attestations/1"))) {
      assertThrows(IllegalArgumentException.class,() -> prepareWithJobs(input,input.onboardingJob(),bad));
    }
    assertThrows(IllegalArgumentException.class,() -> prepareWithJobs(input,null,input.authorizationJob()));
    var evidence=obj(input.archive(),"evidence");
    var i=(ObjectNode)evidence.at("/attestations/0");
    var u=(ObjectNode)evidence.at("/attestations/1");
    var iRef=i.get("attestationRef");
    i.put("attestationRef","ingestion:"+"a".repeat(64));
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,NOW));
    i.set("attestationRef",iRef);
    u.put("expiresAt","2026-01-15T09:59:00Z");
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,NOW));
    u.set("expiresAt",input.facts().get("attestationExpiresAt"));
    input.facts().put("candidateHash",hash(input.facts()));
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,NOW));
    var evidenceDrift=input();
    obj(evidenceDrift.archive(),"evidence").put("generation","unknown");
    assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(evidenceDrift,NOW));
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
    for(String invalid:List.of(READER,"UDP")) {
      var wrong=a.deepCopy().put("scope",a.get("scope").asText().replace("INGESTION_RUNTIME",invalid));
      assertThrows(IllegalArgumentException.class,()->events(input,new RowPeriodicControl.History(0L,false,v.onboarding(),
          List.of(new RowPeriodicControl.Event(wrong,true)))));
    }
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

  @Test void rejectsIncompleteOrInconsistentMappingEvenWithRecomputedHashes() {
    for (String field:List.of("binding","status","approval"))
      rejectsCandidate(archive -> obj(archive.get("mapping"),"model").remove(field),field);
    rejectsCandidate(archive -> obj(archive.get("evidence"),"model").remove("plan"),"plan");
    rejectsCandidate(archive -> {
      for (String part:List.of("mapping","evidence"))
        obj(archive.get(part),"model").put("analysisId","invalid");
    },"analysisId");
    rejectsCandidate(archive -> obj(archive.at("/mapping/model"),"approval").put("receiptRef","other"),"approval");
  }

  @Test void rejectsIncompleteOrInconsistentEvidenceEvenWithRecomputedHashes() {
    for (String field:List.of("manifest","thsApproval","nativeDecision","receiptRef","sourceSchemaRef"))
      rejectsCandidate(archive -> obj(archive,"evidence").remove(field),field);
    rejectsCandidate(archive -> obj(archive,"evidence").put("extra",true),"extra");
    rejectsCandidate(archive -> obj(archive.get("evidence"),"manifest").put("version","other"),"catalog");
    rejectsCandidate(archive -> obj(archive.get("evidence"),"thsApproval").put("version",0),"THS version");
    rejectsCandidate(archive -> obj(archive.get("evidence"),"thsApproval").put("configurationHash","invalid"),"THS hash");
    rejectsCandidate(archive -> obj(archive.get("evidence"),"thsApproval").put("receiptRef","other"),"THS receipt");
    rejectsCandidate(archive -> obj(archive.get("evidence"),"nativeDecision").put("decision","DENY"),"decision");
    rejectsCandidate(archive -> obj(archive.get("evidence"),"nativeDecision").put("configRevision",9),"revision");
  }

  private void rejectsCandidate(Consumer<ObjectNode> change,String field) {
    var input=input(change);
    var bare=input.archive().deepCopy();
    obj(bare,"evidence").remove("attestations");
    assertAll(field,
        () -> assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.preflight(input.facts(),bare,input.profile(),NOW)),
        () -> assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,NOW)));
  }

  @Test void rejectsMidnightWrittenAsHour24EvenOnTheReservedSlot() {
    var request=obj(obj(c8,"first"),"request").deepCopy().put("dueAt","2026-01-14T24:00:00Z");
    var lot=request.get("lot");
    var slot=reservation(request);
    assertThrows(IllegalArgumentException.class,() ->
        RowPeriodicGrant.request(slot,lot.get("scope"),lot.get("bundleHash"),lot.get("revision")));
    request.put("dueAt","2026-01-14T23:59:59.999999Z");
    var valid=RowPeriodicGrant.request(reservation(request),lot.get("scope"),lot.get("bundleHash"),lot.get("revision"));
    assertEquals(request.get("dueAt"),valid.get("dueAt"));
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
      assertThrows(IllegalArgumentException.class,() -> RowPeriodicGrant.prepare(input,NOW),key);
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
    var extraScope=new PrincipalContext("service",actor.tenantId(),PrincipalContext.ActorType.SERVICE,READER,
        "fixture","issuer","audience",Set.of("ouf.onboarding.lot-grant.request",RowExchange.READ));
    assertThrows(SecurityException.class,() -> service.periodicDraft(extraScope,source,input,NOW));
    assertThrows(SecurityException.class,() -> service.periodicDraft(actor,"another-source",input,NOW));
    var profile=new RowPeriodicGrant.Profile("",input.profile().gatewayCertificateSha256(),input.profile().fetchScope(),
        input.profile().policyUntil());
    var incomplete=new RowPeriodicGrant.Input(input.facts(),input.archive(),input.request(),input.slot(),input.onboardingJob(),
        input.authorizationJob(),input.history(),profile,input.listChanges());
    assertThrows(IllegalArgumentException.class,() -> service.periodicDraft(actor,source,incomplete,NOW));
    assertEquals(RowPeriodicGrant.prepare(input,NOW).grantHash(),service.periodicDraft(actor,source,input,NOW).grantHash());
  }

  RowPeriodicGrant.Input input() { return input(archive -> {}); }

  private RowPeriodicGrant.Input input(Consumer<ObjectNode> change) {
    var p=obj(c8,"P").deepCopy();
    var first=obj(c8,"first");
    var request=obj(first,"request").deepCopy();
    var archive=envelope.deepCopy();
    var mapping=obj(archive,"mapping");
    var evidence=obj(archive,"evidence");
    evidence.remove("attestations");
    change.accept(archive);
    mapping.remove("bundleHash");
    mapping.put("bundleHash",hash(mapping));
    evidence.set("bundleHash",mapping.get("bundleHash"));
    var scope=mapping.get("scope");
    for (String key:List.of("scope","generation","bundleHash")) p.set(key,mapping.get(key));
    p.put("candidateHash",hash(archive)).put("evidenceHash",hash(evidence));
    var job=obj(c8,"proof").deepCopy().put("candidateHash",p.get("candidateHash").textValue());
    for (String key:List.of("tenant","sourceId","bundleRef")) job.set(key,scope.get(key));
    var attestations=evidence.putArray("attestations");
    for (String consumer:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=attestations.addObject().put("consumer",consumer).put("compatible",true)
          .put("attestationRef",consumer.equals("UDP")?job.get("attestationRef").textValue():"ingestion:"+p.get("candidateHash").textValue().substring(7));
      for (String key:List.of("configurationHash","configRevision","bundleHash")) proof.set(key,mapping.get(key));
      proof.set("expiresAt",p.get("attestationExpiresAt"));
    }
    obj(request,"base").set("scope",scope);
    var lot=obj(request,"lot");
    lot.set("scope",scope);
    lot.set("revision",mapping.at("/model/revision"));
    lot.set("bundleHash",p.get("bundleHash"));
    request.put("commandHash",hash(RowPeriodicGrant.command(request.get("lot"))));
    var profile=new RowPeriodicGrant.Profile(p.get("onboardingClient").textValue(),p.get("gatewayCertificateSha256").textValue(),
        "test.fetch",Instant.parse("2026-01-15T10:00:00Z"));
    return new RowPeriodicGrant.Input(p,archive,request,reservation(request),job.deepCopy(),job,history(first.get("grant"),mapping),
        profile,JSON.createObjectNode());
  }

  private static RowPeriodicGrant.Reservation reservation(JsonNode request) {
    var lot=request.get("lot");
    return new RowPeriodicGrant.Reservation(id(request,"publicationId"),id(request,"receiptId"),request.get("dueAt").textValue(),
        id(request,"scopeId"),request.get("snapshotGeneration").longValue(),id(lot,"lotId"),id(lot,"ingestionRunId"),request.get("base").deepCopy());
  }

  private static RowPeriodicControl.History history(JsonNode grant,JsonNode mapping) {
    return new RowPeriodicControl.History(0L,false,
        List.of(new RowPeriodicControl.Event(wire(grant.at("/events/ONBOARDING/0"),ONBOARDING,mapping),true)),
        List.of(new RowPeriodicControl.Event(wire(grant.at("/events/AUTHORIZATION/0"),AUTHORIZATION,mapping),true)));
  }

  private static ObjectNode wire(JsonNode entry,RowPeriodicControl.Producer producer,JsonNode mapping) {
    var scope=mapping.get("scope");
    String ref=scope.get("bundleRef").textValue();
    var wire=JSON.createObjectNode().put("producer",producer.name()).put("decisionRef","fixture-decision")
        .put("withdrawalHead",0).put("freshUntil","2026-01-15T10:00:00Z").put("allowed",true);
    wire.set("version",mapping.get("onboardingVersionId"));
    wire.set("configRevision",mapping.get("configRevision"));
    wire.set("authorityVersion",entry.get("version"));
    for (String key:List.of("sequence","effectiveAt","eventId")) if (entry.has(key)) wire.set(key,entry.get(key));
    for (String key:List.of("tenant","sourceId","bundleRef")) wire.set(key,scope.get(key));
    if (producer==ONBOARDING) return wire.put("operation","PUBLISH").put("scope","PUBLISH:"+ref);
    return wire.put("operation","MAPPING_READ").put("scope",canonical(JSON.createArrayNode().add("MAPPING_READ").add(ref).add("INGESTION_RUNTIME")));
  }

  private static ObjectNode mappingPins(JsonNode scope) {
    return JSON.createObjectNode().put("configRevision",4).put("onboardingVersionId",VERSION).set("scope",scope);
  }

  private static void prepareWithJobs(RowPeriodicGrant.Input input,JsonNode onb,JsonNode auth) {
    RowPeriodicGrant.prepare(new RowPeriodicGrant.Input(input.facts(),input.archive(),input.request(),input.slot(),onb,auth,
        input.history(),input.profile(),input.listChanges()),NOW);
  }

  private static ObjectNode events(RowPeriodicGrant.Input input,RowPeriodicControl.History history) {
    return RowPeriodicControl.events(input.facts(),obj(input.archive(),"mapping"),history,NOW);
  }

  private static ObjectNode obj(JsonNode node,String key) { return (ObjectNode)node.required(key); }
  private static UUID id(JsonNode node,String key) { return UUID.fromString(node.required(key).textValue()); }
}
