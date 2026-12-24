package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;

final class RowCsvGrant {
  static final String CONTENT="ouf.object-storage.content.read";

  static ObjectNode preflight(ObjectNode candidate,Profile identity,Instant now) {
    fields(candidate,Set.of("publication","mapping","evidence","asset"));
    var mapping=candidate.required("mapping");
    require(CONTENT.equals(identity.fetchScope()) && "CSV".equals(mapping.at("/source/mode").textValue())
        && !candidate.get("evidence").has("attestations"),"CSV_PREFLIGHT");
    var until=Collections.min(List.of(now.plusSeconds(86400),identity.policyUntil())).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    require(until.isAfter(now),"CSV_PREFLIGHT_EXPIRED");
    var p=JSON.createObjectNode().put("withdrawalSequence",0).put("expiresAt",until.toString())
        .put("attestationExpiresAt",until.toString()).put("reserved",true).put("policyVerified",true)
        .put("historyVerified",true).put("newPractice",true).put("candidateHash",hash(candidate))
        .put("evidenceHash",hash(candidate.get("evidence"))).put("onboardingClient",identity.onboardingClient())
        .put("gatewayCertificateSha256",identity.gatewayCertificateSha256());
    for(String k:List.of("scope","bundleHash","generation")) p.set(k,mapping.required(k));
    CodelistProfiles.checkCandidate(candidate,false);
    CodelistProfiles.attach(p,mapping);
    profileFields(p,P_FIELDS,CodelistProfiles.profile(mapping));
    digest(p,"gatewayCertificateSha256");
    text(p,"onboardingClient");
    require(canonical(p).getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=65536,"CSV_PREFLIGHT_SIZE");
    return p;
  }

  static ObjectNode validate(ObjectNode request) {
    fields(request,Set.of("publicationId","lot","base","commandHash"));
    uuid(text(request,"publicationId"));
    var lot=request.get("lot");
    var base=request.get("base");
    var command=command(lot);
    long seq=validateBase(base);
    require(lot.get("sequenceNo").asLong()==seq+1 && lot.get("scope").equals(base.get("scope"))
        && lot.get("partitionKey").equals(base.get("partitionKey"))
        && lot.get("baseVisibleHash").equals(base.get("visibleHash"))
        && hash(command).equals(text(request,"commandHash")),"CSV_COMMAND");
    for(String key:List.of("lotId","ingestionRunId"))
      require(!lot.get(key).equals(base.get("lotId")) && !lot.get(key).equals(base.get("ingestionRunId")),"CSV_ID");
    return command;
  }

  static ObjectNode installedQuery(JsonNode p,JsonNode proofs) {
    String profile=CodelistProfiles.selected(p);
    for (var proof:proofs) CodelistProfiles.expect(proof,profile);
    require(proofs.isArray() && proofs.size()==2,"CSV_DRIFT");
    var q=JSON.createObjectNode();
    for(String k:List.of("tenant","sourceId","bundleRef")) q.set(k,p.required("scope").required(k));
    q.set("candidateHash",p.required("candidateHash"));
    q.set("attestationRef",proofs.required(1).required("attestationRef"));
    if (profile!=null) q.putArray("extensions").add(profile);
    return q;
  }

  static ObjectNode headQuery(JsonNode lot) {
    var q=JSON.createObjectNode();
    for(String k:List.of("scope","partitionKey")) q.set(k,lot.required(k));
    return q;
  }

  static ObjectNode pair(ObjectNode p,ObjectNode request,ObjectNode check,JsonNode proofs,ObjectNode events,
                         Instant until,Instant now) {
    return pair(p,request,RowCsvFrozen.View.of(check),proofs,events,until,now);
  }

  static ObjectNode pair(ObjectNode p,ObjectNode request,RowCsvFrozen.View candidate,JsonNode proofs,ObjectNode events,
                         Instant until,Instant now) {
    var check=candidate.document();
    CodelistProfiles.checkCandidate(check,false);
    profileFields(p,P_FIELDS,CodelistProfiles.profile(check.required("mapping")));
    var command=validate(request);
    var mapping=check.required("mapping");
    var asset=check.required("asset");
    require(candidate.hash().equals(text(p,"candidateHash")) && candidate.evidenceHash().equals(text(p,"evidenceHash"))
        && request.get("publicationId").equals(events.at("/ONBOARDING/0/eventId"))
        && request.at("/lot/revision").equals(mapping.at("/model/revision"))
        && p.get("scope").equals(request.at("/lot/scope")) && p.get("bundleHash").equals(request.at("/lot/bundleHash"))
        && !until.isAfter(instant(p,"expiresAt")) && until.isAfter(now),"CSV_GRANT_BINDING");
    var grant=p.deepCopy().put("expiresAt",until.toString()).put("udpInstalled",true);
    grant.setAll(request.deepCopy());
    grant.set("events",events.deepCopy());
    var refs=grant.putObject("attestationRefs");
    require(proofs.size()==2 && proofs.isArray(),"CSV_ATTESTATION");
    boolean codes=CodelistPractice.present(mapping);
    if (CodelistProfiles.joint(p)) RowGateway.verify(proofs,mapping);
    for (var proof:proofs) {
      CodelistProfiles.expect(proof,CodelistProfiles.profile(mapping));
      require(proof.size()==(codes?8:7) && proof.path("compatible").booleanValue() && !instant(proof,"expiresAt").isBefore(until),"CSV_ATTESTATION");
      for(String k:List.of("configurationHash","configRevision","bundleHash"))
        require(mapping.required(k).equals(proof.get(k)),"CSV_ATTESTATION");
      refs.put(text(proof,"consumer"),text(proof,"attestationRef"));
    }
    uuid(text(refs,"UDP"));
    require(("ingestion:"+candidate.hash().substring(7)).equals(text(refs,"INGESTION_RUNTIME")),"CSV_ATTESTATION");
    grant.putArray("capabilities").add(RowExchange.READ).add(RowExchange.EVIDENCE).add(CONTENT)
        .add("datalake.write").add("udp.candidate.write").add("ouf.udp.lot-outcome.write").add(RowExchange.WRITE);
    grant.put("sourceCapability",CONTENT).put("lakeCapability","datalake.write").putObject("listChanges");
    var file=grant.putObject("fileProof");
    for(String k:List.of("fileHash","unitProfileRef")) file.set(k,asset.required(k));
    file.set("onboardingVersionId",mapping.required("onboardingVersionId"));
    var pair=JSON.createObjectNode();
    pair.set("grant",grant);
    pair.set("command",command);
    validatePair(pair);
    return pair;
  }

  static void verifyOriginal(ObjectNode pair,ObjectNode facts,ObjectNode request,ObjectNode check,JsonNode events) {
    verifyOriginal(pair,facts,request,RowCsvFrozen.View.of(check),events);
  }

  static void verifyOriginal(ObjectNode pair,ObjectNode facts,ObjectNode request,RowCsvFrozen.View candidate,JsonNode events) {
    var check=candidate.document();
    validatePair(pair);
    var grant=pair.required("grant");
    require(validate(request).equals(pair.get("command")) && candidate.hash().equals(text(grant,"candidateHash"))
        && check.at("/asset/fileHash").equals(grant.at("/fileProof/fileHash"))
        && check.at("/asset/unitProfileRef").equals(grant.at("/fileProof/unitProfileRef"))
        && check.at("/mapping/onboardingVersionId").equals(grant.at("/fileProof/onboardingVersionId")),"CSV_DRIFT");
    require(grant.has("extensions")==facts.has("extensions"),"CSV_DRIFT");
    CodelistProfiles.checkCandidate(check,false);
    CodelistProfiles.expect(facts,CodelistProfiles.profile(check.required("mapping")));
    CodelistProfiles.expect(grant,CodelistProfiles.selected(facts));
    for(String k:P_FIELDS) if(!Set.of("expiresAt","attestationExpiresAt").contains(k))
      require(grant.required(k).equals(facts.get(k)),"CSV_DRIFT");
    for(String k:List.of("publicationId","lot","base","commandHash"))
      require(grant.required(k).equals(request.get(k)),"CSV_DRIFT");
    for(String role:List.of("ONBOARDING","AUTHORIZATION")) {
      var original=grant.required("events").required(role);
      for(int i=0;i<original.size();i++) require(canonical(original.get(i)).equals(canonical(events.required(role).required(i))),"CSV_DRIFT");
    }
  }

  static void validatePair(ObjectNode pair) {
    fields(pair,Set.of("grant","command"));
    var grant=pair.get("grant");
    var keys=new HashSet<>(P_FIELDS);
    var request=JSON.createObjectNode();
    for(String k:List.of("publicationId","lot","base","commandHash")) {
      keys.add(k);
      request.set(k,grant.required(k));
    }
    keys.addAll(Set.of("attestationRefs","udpInstalled","events","capabilities","sourceCapability",
        "lakeCapability","listChanges","fileProof"));
    if (grant.has("extensions")) {
      CodelistProfiles.selected(grant);
      keys.add("extensions");
    }
    fields(grant,keys);
    fields(grant.get("fileProof"),Set.of("fileHash","unitProfileRef","onboardingVersionId"));
    digest(grant.get("fileProof"),"fileHash");
    uuid(text(grant.get("fileProof"),"onboardingVersionId"));
    SourceUnitProfiles.Reference.parse(grant.at("/fileProof/unitProfileRef"));
    fields(grant.get("attestationRefs"),Set.of("INGESTION_RUNTIME","UDP"));
    fields(grant.get("events"),Set.of("ONBOARDING","AUTHORIZATION"));
    for(String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      var stream=grant.get("events").get(owner);
      require(stream.isArray() && !stream.isEmpty(),"CSV_EVENTS");
      for(var entry:stream) {
        fields(entry,Set.of("eventId","tenant","sourceId","sequence","version","revoked","effectiveAt","scope"));
        require(entry.required("scope").equals(grant.get("scope")) && entry.get("revoked").isBoolean()
            && grant.at("/scope/tenant").equals(entry.get("tenant"))
            && grant.at("/scope/sourceId").equals(entry.get("sourceId")) && !entry.get("revoked").booleanValue(),"CSV_EVENTS");
      }
    }
    for(String k:List.of("udpInstalled","reserved","policyVerified","historyVerified","newPractice"))
      require(grant.path(k).isBoolean() && grant.get(k).booleanValue(),"CSV_PROOF");
    require(CONTENT.equals(text(grant,"sourceCapability")) && "datalake.write".equals(text(grant,"lakeCapability"))
        && grant.path("capabilities").equals(JSON.valueToTree(List.of(RowExchange.READ,RowExchange.EVIDENCE,CONTENT,
          "datalake.write","udp.candidate.write","ouf.udp.lot-outcome.write",RowExchange.WRITE))),"CSV_CAPABILITY");
    require(validate(request).equals(pair.get("command")) && grant.get("scope").equals(grant.at("/lot/scope"))
        && grant.get("bundleHash").equals(grant.at("/lot/bundleHash")),"CSV_COMMAND");
  }

  static boolean sameLot(JsonNode lot,JsonNode head) {
    for(String k:List.of("scope","partitionKey","sequenceNo","lotId","ingestionRunId"))
      if(!lot.required(k).equals(head.get(k))) return false;
    return true;
  }

  static boolean promoted(JsonNode outcome,JsonNode head) {
    validateBase(head);
    if (!"COMPLETE".equals(outcome.path("status").asText()) || !outcome.required("blocks").isEmpty()
        || !outcome.required("outcomeHash").equals(head.get("outcomeHash"))) return false;
    return sameLot(outcome.required("lot"),head);
  }
}
