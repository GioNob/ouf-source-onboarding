package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Local C2–C4 construction. Callers supply verified owner, job and reservation snapshots. */
final class RowPeriodicGrant {
  static final Set<String> P_FIELDS=Set.of("scope","withdrawalSequence","expiresAt","attestationExpiresAt",
      "bundleHash","generation","reserved","policyVerified","historyVerified","newPractice","candidateHash",
      "evidenceHash","onboardingClient","gatewayCertificateSha256");
  private static final Set<String> REQUEST_FIELDS=Set.of("publicationId","receiptId","dueAt","scopeId",
      "snapshotGeneration","lot","base","commandHash");
  private static final Set<String> GRANT_FIELDS;
  static {
    var fields=new HashSet<>(P_FIELDS);
    fields.addAll(REQUEST_FIELDS);
    fields.addAll(Set.of("attestationRefs","udpInstalled","events","capabilities","sourceCapability","lakeCapability","listChanges"));
    GRANT_FIELDS=Set.copyOf(fields);
  }
  private static final Set<String> SCOPE_FIELDS=Set.of("tenant","sourceId","typeCode","bundleRef","bundleVersion");
  private static final Set<String> LOT_FIELDS=Set.of("scope","bundleHash","revision","partitionKey","lotId",
      "ingestionRunId","sequenceNo","baseVisibleHash");
  private static final Set<String> BASE_FIELDS=Set.of("scope","partitionKey","sequenceNo","lotId","ingestionRunId",
      "outcomeHash","visibleHash");
  private static final Set<String> PROOF_FIELDS=Set.of("tenant","sourceId","bundleRef","candidateHash","attestationRef","state");
  private static final Set<String> ATTESTATION_FIELDS=Set.of("consumer","compatible","attestationRef","configurationHash",
      "configRevision","bundleHash","expiresAt");
  private static final String ERROR="ROW_PERIODIC_GRANT";

  record Profile(String onboardingClient,String gatewayCertificateSha256,String fetchScope,Instant policyUntil) {
    // The CSV template has no absolute expiry. A periodic route must also supply its own ceiling.
    Instant limit(Instant now) {
      var day=now.plus(1,ChronoUnit.DAYS);
      return policyUntil!=null && policyUntil.isBefore(day)?policyUntil:day;
    }
  }
  record Reservation(UUID publicationId,UUID receiptId,String dueAt,UUID scopeId,long snapshotGeneration,
                     UUID lotId,UUID ingestionRunId,JsonNode base) {}
  record Input(ObjectNode facts,ObjectNode archive,ObjectNode request,Reservation slot,JsonNode onboardingJob,
               JsonNode authorizationJob,RowPeriodicControl.History history,Profile profile,ObjectNode listChanges) {}
  private record Candidate(ObjectNode body,JsonNode mapping,ObjectNode evidence) {}

  static final class Draft {
    private final ObjectNode grant;
    private final String grantHash;

    private Draft(ObjectNode grant) {
      this.grant=grant.deepCopy();
      this.grantHash=completeHash(this.grant);
    }

    ObjectNode grant() { return grant.deepCopy(); }
    String grantHash() { return grantHash; }

    // Both replies must come from the corresponding authenticated owner. The caller must fence
    // the snapshots against local changes at final commit, after any external I/O.
    ObjectNode confirmed(JsonNode onboarding,JsonNode authorization,Instant now) {
      check(instant(grant,"expiresAt").isAfter(now) && !instant(grant,"dueAt").isAfter(now));
      RowPeriodicControl.verifyYes(grant,RowPeriodicControl.Producer.ONBOARDING,onboarding,now);
      RowPeriodicControl.verifyYes(grant,RowPeriodicControl.Producer.AUTHORIZATION,authorization,now);
      var pair=JSON.createObjectNode();
      pair.set("grant",grant());
      pair.set("command",command(grant.get("lot")));
      if (canonical(pair).getBytes(StandardCharsets.UTF_8).length>1048576)
        throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
            org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","Limite della risposta superato");
      return pair;
    }
  }

  private RowPeriodicGrant() {}

  static long recheckDeadline(Instant now,Instant until) {
    var limit=now.plusSeconds(30);
    return (until.isBefore(limit)?until:limit).toEpochMilli();
  }

  static String completeHash(JsonNode grant) {
    profileFields(grant,GRANT_FIELDS,grant.has("extensions"));
    check(grant.get("udpInstalled").isBoolean() && grant.get("udpInstalled").booleanValue());
    return hash(grant);
  }

  static ObjectNode preflight(ObjectNode facts,ObjectNode bare,Profile profile,Instant now) {
    var p=facts.deepCopy();
    var candidate=candidate(bare.deepCopy());
    verifyFacts(p,candidate,profile,now);
    var expiry=instant(p,"expiresAt");
    check(p.get("expiresAt").equals(p.get("attestationExpiresAt")) && !expiry.isAfter(now.plus(1,ChronoUnit.DAYS)));
    return p;
  }

  static Draft prepare(Input input,Instant now) {
    var draft=prepareOwner(input,now,RowPeriodicControl.Producer.ONBOARDING);
    verifyJob(input.authorizationJob(),input.facts(),draft.grant.at("/attestationRefs/UDP"),draft.grant.has("extensions"));
    return draft;
  }

  static Draft prepareOwner(Input input,Instant now,RowPeriodicControl.Producer producer) {
    check(input.facts()!=null && input.archive()!=null && input.request()!=null && input.slot()!=null
        && input.history()!=null && input.profile()!=null && input.listChanges()!=null);
    var facts=input.facts().deepCopy();
    var archive=input.archive().deepCopy();
    var attestations=object(archive.get("evidence")).remove("attestations");
    var candidate=candidate(archive);
    verifyFacts(facts,candidate,input.profile(),now);
    var refs=attestations(attestations,candidate,facts);
    verifyJob(producer==RowPeriodicControl.Producer.ONBOARDING?input.onboardingJob():input.authorizationJob(),
        facts,refs.get("UDP"),CodelistPractice.present(candidate.mapping()));

    var request=input.request().deepCopy();
    validateRequest(request,now);
    var expected=request(input.slot(),facts.get("scope"),facts.get("bundleHash"),
        candidate.mapping().at("/model/revision"));
    check(canonical(expected).equals(canonical(request)));
    var events=RowPeriodicControl.events(facts,candidate.mapping(),input.history(),now);
    var grant=body(facts,request,refs,events,input.profile().fetchScope(),input.listChanges());
    if (CodelistPractice.present(candidate.mapping())) CodelistPractice.negotiate(grant);
    return new Draft(grant);
  }

  static ObjectNode request(Reservation slot,JsonNode scope,JsonNode bundleHash,JsonNode revision) {
    var base=object(slot.base()).deepCopy();
    var lot=JSON.createObjectNode().put("partitionKey",text(base,"partitionKey"))
        .put("lotId",uuid(slot.lotId())).put("ingestionRunId",uuid(slot.ingestionRunId()))
        .put("sequenceNo",counter(base,"sequenceNo",0)+1);
    lot.set("scope",scope.deepCopy());
    lot.set("bundleHash",bundleHash);
    lot.set("revision",revision);
    lot.set("baseVisibleHash",base.required("visibleHash"));
    var request=JSON.createObjectNode().put("publicationId",uuid(slot.publicationId()))
        .put("receiptId",uuid(slot.receiptId())).put("dueAt",slot.dueAt()).put("scopeId",uuid(slot.scopeId()))
        .put("snapshotGeneration",slot.snapshotGeneration()).put("commandHash",hash(command(lot)));
    request.set("lot",lot);
    request.set("base",base);
    validateRequest(request,Instant.MAX);
    return request;
  }

  static void validateRequest(JsonNode request,Instant now) {
    fields(request,REQUEST_FIELDS);
    for (String key:List.of("publicationId","receiptId","scopeId")) uuid(text(request,key));
    check(!instant(request,"dueAt").isAfter(now));
    counter(request,"snapshotGeneration",1);
    var lot=request.get("lot");
    check(hash(command(lot)).equals(digest(request,"commandHash")));
    var base=request.get("base");
    var seq=validateBase(base);
    check(lot.get("scope").equals(base.get("scope")) && lot.get("partitionKey").equals(base.get("partitionKey"))
        && counter(lot,"sequenceNo",1)==seq+1 && lot.get("baseVisibleHash").equals(base.get("visibleHash")));
    if (seq>0) check(!lot.get("lotId").equals(base.get("lotId")) && !lot.get("ingestionRunId").equals(base.get("ingestionRunId")));
  }

  static long validateBase(JsonNode base) {
    fields(base,BASE_FIELDS);
    scope(base.get("scope"));
    text(base,"partitionKey");
    var seq=counter(base,"sequenceNo",0);
    if (seq==0) {
      for (String key:List.of("lotId","ingestionRunId","outcomeHash","visibleHash")) check(base.get(key).isNull());
    } else {
      distinctIds(base);
      check(hash(JSON.createArrayNode().add("visible").add(digest(base,"outcomeHash"))).equals(digest(base,"visibleHash")));
    }
    return seq;
  }

  static ObjectNode command(JsonNode lot) {
    fields(lot,LOT_FIELDS);
    scope(lot.get("scope"));
    digest(lot,"bundleHash");
    text(lot,"partitionKey");
    distinctIds(lot);
    counter(lot,"revision",1);
    if (counter(lot,"sequenceNo",1)==1) check(lot.get("baseVisibleHash").isNull());
    else digest(lot,"baseVisibleHash");
    return JSON.createObjectNode().set("lot",lot.deepCopy());
  }

  static ObjectNode body(ObjectNode facts,ObjectNode request,ObjectNode refs,ObjectNode events,
                         String fetchScope,ObjectNode listChanges) {
    factsShape(facts);
    validateRequest(request,Instant.MAX);
    fields(refs,Set.of("INGESTION_RUNTIME","UDP"));
    check(ingestionRef(facts).equals(text(refs,"INGESTION_RUNTIME")));
    uuid(text(refs,"UDP"));
    check(facts.get("scope").equals(request.at("/lot/scope")) && facts.get("bundleHash").equals(request.at("/lot/bundleHash"))
        && fetchScope!=null && !fetchScope.isBlank());
    var changes=listChanges.deepCopy();
    changes.fieldNames().forEachRemaining(key -> {
      check(!key.isBlank());
      text(changes,key);
    });
    var grant=facts.deepCopy();
    grant.setAll(request.deepCopy());
    grant.set("attestationRefs",refs.deepCopy());
    grant.put("udpInstalled",true);
    grant.set("events",events.deepCopy());
    grant.putArray("capabilities").add(RowExchange.READ).add(RowExchange.EVIDENCE).add(fetchScope)
        .add("datalake.write").add("udp.candidate.write").add("ouf.udp.lot-outcome.write").add(RowExchange.WRITE);
    grant.put("sourceCapability",fetchScope).put("lakeCapability","datalake.write").set("listChanges",changes);
    return grant;
  }

  private static Candidate candidate(ObjectNode bare) {
    fields(bare,Set.of("publication","mapping","evidence"));
    var publication=object(bare.get("publication"));
    var mapping=object(bare.get("mapping"));
    var evidence=object(bare.get("evidence"));
    var scope=mapping.path("scope");
    scope(scope);
    var model=object(evidence.get("model"));
    var manifest=object(evidence.get("manifest"));
    var ref=text(publication,"bundleId")+":"+text(publication,"bundleVersion")+":"+digest(publication,"checksum");
    var version=text(publication,"createdFromOnboardingVersion");
    uuid(version);
    check(!evidence.has("attestations")
        && scope.get("sourceId").equals(publication.at("/source/sourceId"))
        && scope.get("typeCode").equals(publication.at("/objectTypes/0/typeCode")) && publication.path("objectTypes").size()==1
        && scope.get("bundleVersion").equals(publication.get("bundleVersion")) && ref.equals(text(scope,"bundleRef"))
        && "PULL".equals(publication.at("/source/acquisitionMode").textValue())
        && "EXTERNAL_API".equals(publication.at("/source/sourceKind").textValue())
        && "FULL_SNAPSHOT".equals(publication.at("/changeRepresentationProfile/mode").textValue())
        && "SCHEMA".equals(model.at("/source/mode").textValue())
        && "collection:0".equals(model.at("/source/unitProfileRef/unitRef").textValue()));

    // Recompile the V2 model against its manifest and the native publication pins.
    var pins=new MappingBundleCompiler.Publication(scope,version,digest(publication,"configurationHash"),
        counter(mapping,"configRevision",1),text(mapping,"generation"),text(publication.at("/objectTypes/0"),"schemaRef"),
        text(mapping,"authorityPolicyRef"),"FULL_SNAPSHOT",mapping.required("projections"));
    MappingBundleCompiler.verify(mapping,model,manifest,pins);
    RowPublication.executionPins(publication,mapping,manifest);

    // RowExchange.checkedCandidate also requires post-CHECK attestations. Verify those only in prepare().
    var ths=object(evidence.get("thsApproval"));
    fields(ths,Set.of("channel","decisionId","version","configurationHash","receiptRef"));
    check("THS".equals(text(ths,"channel")));
    uuid(text(ths,"decisionId"));
    counter(ths,"version",1);
    digest(ths,"configurationHash");
    var decision=object(evidence.get("nativeDecision"));
    var decisionId=text(decision,"decisionId");
    var challengeId=text(decision,"challengeId");
    uuid(decisionId);
    uuid(challengeId);
    var expected=RowPublication.envelope(publication,mapping,model,manifest,ths.deepCopy(),decisionId,challengeId);
    check(evidence.equals(expected.get("evidence")));
    return new Candidate(bare,mapping,evidence);
  }

  private static void verifyFacts(ObjectNode facts,Candidate candidate,Profile profile,Instant now) {
    factsShape(facts);
    check(facts.has("extensions")==CodelistPractice.present(candidate.mapping()));
    var expires=instant(facts,"expiresAt");
    check(profile!=null && profile.policyUntil()!=null && profile.fetchScope()!=null && !profile.fetchScope().isBlank()
        && text(facts,"onboardingClient").equals(profile.onboardingClient())
        && digest(facts,"gatewayCertificateSha256").equals(profile.gatewayCertificateSha256())
        && expires.isAfter(now) && !expires.isAfter(profile.limit(now))
        && !expires.isAfter(instant(facts,"attestationExpiresAt"))
        && hash(candidate.body()).equals(digest(facts,"candidateHash"))
        && hash(candidate.evidence()).equals(digest(facts,"evidenceHash")));
    for (String key:List.of("scope","bundleHash","generation")) check(facts.get(key).equals(candidate.mapping().get(key)));
  }

  private static void factsShape(ObjectNode facts) {
    profileFields(facts,P_FIELDS,facts.has("extensions"));
    scope(facts.get("scope"));
    counter(facts,"withdrawalSequence",0);
    text(facts,"generation");
    text(facts,"onboardingClient");
    instant(facts,"expiresAt");
    instant(facts,"attestationExpiresAt");
    for (String key:List.of("bundleHash","candidateHash","evidenceHash","gatewayCertificateSha256")) digest(facts,key);
    for (String key:List.of("reserved","policyVerified","historyVerified","newPractice"))
      check(facts.get(key).isBoolean() && facts.get(key).booleanValue());
  }

  static void verifyAttestations(JsonNode proofs,ObjectNode bare,ObjectNode facts) {
    check(proofs!=null && proofs.isArray() && proofs.size()==2);
    var bounded=facts.deepCopy();
    for (var proof:proofs)
      if (instant(proof,"expiresAt").isBefore(instant(bounded,"attestationExpiresAt")))
        bounded.set("attestationExpiresAt",proof.get("expiresAt"));
    attestations(proofs,candidate(bare),bounded);
  }

  private static ObjectNode attestations(JsonNode proofs,Candidate candidate,ObjectNode facts) {
    check(proofs!=null && proofs.isArray() && proofs.size()==2);
    var refs=JSON.createObjectNode();
    var consumers=List.of("INGESTION_RUNTIME","UDP");
    for (int i=0;i<consumers.size();i++) {
      var proof=proofs.get(i);
      profileFields(proof,ATTESTATION_FIELDS,CodelistPractice.present(candidate.mapping()));
      var consumer=consumers.get(i);
      check(consumer.equals(text(proof,"consumer")) && proof.get("compatible").isBoolean()
          && proof.get("compatible").booleanValue() && !instant(facts,"attestationExpiresAt").isAfter(instant(proof,"expiresAt")));
      for (String key:List.of("configurationHash","configRevision","bundleHash"))
        check(candidate.mapping().get(key).equals(proof.get(key)));
      refs.set(consumer,proof.get("attestationRef"));
    }
    check(ingestionRef(facts).equals(text(refs,"INGESTION_RUNTIME")));
    uuid(text(refs,"UDP"));
    return refs;
  }

  private static String ingestionRef(JsonNode facts) { return "ingestion:"+digest(facts,"candidateHash").substring(7); }

  static void verifyJob(JsonNode proof,JsonNode facts,JsonNode udpRef) {
    verifyJob(proof,facts,udpRef,false);
  }

  static void profileFields(JsonNode node,Set<String> base,boolean codes) {
    profileFields(node,base,codes?CodelistPractice.PROFILE:null);
  }

  static void profileFields(JsonNode node,Set<String> base,String profile) {
    check(node!=null && node.isObject());
    var keys=new java.util.HashSet<>(base);
    CodelistProfiles.expect(node,profile);
    if (profile!=null) keys.add("extensions");
    fields(node,keys);
  }

  static void verifyJob(JsonNode proof,JsonNode facts,JsonNode udpRef,boolean codes) {
    verifyJob(proof,facts,udpRef,codes?CodelistPractice.PROFILE:null);
  }

  static void verifyJob(JsonNode proof,JsonNode facts,JsonNode udpRef,String profile) {
    profileFields(proof,PROOF_FIELDS,profile);
    for (String key:List.of("tenant","sourceId","bundleRef")) check(proof.get(key).equals(facts.path("scope").get(key)));
    check(proof.get("candidateHash").equals(facts.get("candidateHash")) && proof.get("attestationRef").equals(udpRef)
        && "INSTALLED".equals(text(proof,"state")));
  }

  private static void distinctIds(JsonNode lot) {
    check(!uuid(text(lot,"lotId")).equals(uuid(text(lot,"ingestionRunId"))));
  }

  private static void scope(JsonNode scope) {
    fields(scope,SCOPE_FIELDS);
    SCOPE_FIELDS.forEach(key -> text(scope,key));
  }

  static void fields(JsonNode node,Set<String> fields) {
    check(node!=null && node.isObject() && node.size()==fields.size() && fields.stream().allMatch(node::has));
  }

  private static ObjectNode object(JsonNode node) {
    check(node!=null && node.isObject());
    return (ObjectNode)node;
  }

  static String text(JsonNode node,String key) {
    var field=node.path(key);
    check(field.isTextual() && !field.textValue().isBlank());
    return field.textValue();
  }

  static long counter(JsonNode node,String key,long minimum) {
    var field=node.path(key);
    check(field.isIntegralNumber() && field.canConvertToLong() && field.longValue()>=minimum && field.longValue()<(1L<<53));
    return field.longValue();
  }

  static Instant instant(JsonNode node,String key) {
    String text=text(node,key);
    check(text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\\.[0-9]{1,6})?Z"));
    return Instant.parse(text);
  }

  static String digest(JsonNode node,String key) {
    String hash=text(node,key);
    check(hash.matches("sha256:[a-f0-9]{64}"));
    return hash;
  }

  static String uuid(UUID id) {
    check(id!=null && (id.getMostSignificantBits()!=0 || id.getLeastSignificantBits()!=0));
    return id.toString();
  }

  static UUID uuid(String text) {
    var id=UUID.fromString(text);
    check(uuid(id).equals(text));
    return id;
  }

  static void check(boolean valid) { require(valid,ERROR); }
}
