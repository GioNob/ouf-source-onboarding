package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
class RowGateway implements RowDistinctEvidence {
  static final String CHECK_I="ouf.ingestion.mapping.check";
  static final String CHECK_U="ouf.udp.mapping.check";
  static final String DISTINCT="ouf.ingestion.lot-distinct.read";
  private final RowControlGateway transport;

  RowGateway(Optional<RowControlGateway> transport) { this.transport=transport.orElse(null); }

  ArrayNode attest(String tenant,ObjectNode candidate) {
    return attest(tenant,candidate,()->true,null);
  }

  ArrayNode attestPeriodic(String tenant,RowPeriodicPreflight.Frozen frozen,java.util.function.BooleanSupplier valid) {
    require(frozen.acknowledged() && valid.getAsBoolean(),"ROW_PREFLIGHT_REQUIRED");
    var proofs=attest(tenant,frozen.candidate().deepCopy(),valid,frozen.facts());
    require(valid.getAsBoolean(),"ROW_PREFLIGHT_REQUIRED");
    RowPeriodicGrant.verifyAttestations(proofs,frozen.candidate(),frozen.facts());
    return proofs;
  }

  private ArrayNode attest(String tenant,ObjectNode candidate,java.util.function.BooleanSupplier valid,JsonNode facts) {
    CodelistProfiles.checkCandidate(candidate,false);
    var source=candidate.at("/mapping/scope/sourceId").asText();
    require(transport!=null && !source.isBlank() && tenant.equals(candidate.at("/mapping/scope/tenant").asText())
        && !candidate.path("evidence").has("attestations"),"ROW_COMPATIBILITY");
    var proofs=JSON.createArrayNode();
    proofs.add(facts==null?transport.check(tenant,source,"INGESTION_RUNTIME","CHECK",candidate)
        :transport.check(tenant,source,"INGESTION_RUNTIME","CHECK",candidate,valid));
    if (CodelistPractice.present(candidate.get("mapping")) || proofs.get(0).has("extensions"))
      CodelistPractice.requireProfile(proofs.get(0));
    require("INGESTION_RUNTIME".equals(proofs.at("/0/consumer").asText())
        && proofs.at("/0/compatible").isBoolean() && proofs.at("/0/compatible").booleanValue(),"ROW_COMPATIBILITY");
    if (facts!=null) {
      var ingestion=proofs.get(0);
      require(ingestion.size()==(CodelistPractice.present(candidate.get("mapping"))?8:7) && ("ingestion:"+hash(candidate).substring(7)).equals(ingestion.path("attestationRef").textValue())
          && hash(candidate).equals(facts.path("candidateHash").textValue())
          && RowPeriodicGrant.instant(ingestion,"expiresAt").isAfter(java.time.Instant.now()),"ROW_COMPATIBILITY");
      for (String field:List.of("configurationHash","configRevision","bundleHash"))
        require(candidate.required("mapping").required(field).equals(ingestion.get(field)),"ROW_COMPATIBILITY");
    }
    require(valid.getAsBoolean(),"ROW_PREFLIGHT_REQUIRED");
    proofs.add(facts==null?transport.check(tenant,source,"UDP","CHECK",candidate)
        :transport.check(tenant,source,"UDP","CHECK",candidate,valid));
    require("UDP".equals(proofs.at("/1/consumer").asText()),"ROW_COMPATIBILITY");
    verify(proofs,candidate.required("mapping"));
    return proofs;
  }

  static void verify(JsonNode proofs,JsonNode mapping) {
    require(proofs!=null && proofs.isArray() && proofs.size()==2
        && "INGESTION_RUNTIME".equals(proofs.at("/0/consumer").textValue())
        && "UDP".equals(proofs.at("/1/consumer").textValue()),"ROW_COMPATIBILITY");
    var consumers=new HashSet<>(List.of("INGESTION_RUNTIME","UDP"));
    var refs=new HashSet<String>();
    for (var proof:proofs) {
      boolean extended=CodelistPractice.present(mapping);
      if (extended || proof.has("extensions")) CodelistPractice.requireProfile(proof);
      require(proof.isObject() && proof.size()==(extended?8:7) && consumers.remove(proof.path("consumer").asText())
          && proof.path("compatible").isBoolean() && proof.path("compatible").booleanValue()
          && proof.path("attestationRef").isTextual() && !proof.path("attestationRef").asText().isBlank()
          && refs.add(proof.path("attestationRef").asText()),"ROW_COMPATIBILITY");
      for (String key:List.of("configurationHash","configRevision","bundleHash"))
        require(mapping.required(key).equals(proof.get(key)),"ROW_COMPATIBILITY");
      try {
        require(java.time.Instant.parse(proof.path("expiresAt").asText()).isAfter(java.time.Instant.now()),"ROW_COMPATIBILITY");
      } catch (java.time.DateTimeException invalid) { throw new IllegalArgumentException("ROW_COMPATIBILITY"); }
    }
  }

  @Override public Optional<ArrayNode> authorized(PrincipalContext actor,JsonNode event,JsonNode review,JsonNode codelist) {
    if (actor.actorType()!=PrincipalContext.ActorType.HUMAN || !actor.scopes().contains(RowExchange.READ)
        || !actor.tenantId().equals(event.at("/lot/scope/tenant").asText())) throw new SecurityException();
    require(transport!=null,"VALUE_EVIDENCE_MISSING");
    var request=JSON.createObjectNode();
    for (String k:List.of("lot","outcomeHash")) request.set(k,event.required(k));
    for (String k:List.of("field","distinctRef","distinctHash")) request.set(k,review.required(k));
    for (String k:List.of("criterion","period")) request.set(k,codelist.required(k));
    var reply=transport.check(actor.tenantId(),event.at("/lot/scope/sourceId").asText(),"INGESTION_RUNTIME","DISTINCT",request);
    require(reply.size()==4 && reply.path("values").isArray(),"VALUE_EVIDENCE_MISSING");
    for (String k:List.of("field","distinctRef","distinctHash"))
      require(review.get(k).equals(reply.get(k)),"VALUE_EVIDENCE_MISSING");
    return Optional.of((ArrayNode)reply.get("values"));
  }
}
