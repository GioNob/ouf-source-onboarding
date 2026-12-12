package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
class RowGateway implements RowDistinctEvidence {
  private final RowSemantic transport;
  private final String ingestion,udp,distinct,token;

  RowGateway(RowSemantic transport,
      @Value("${ouf.onboarding.row-model.ingestion-check-url:}") String ingestion,
      @Value("${ouf.onboarding.row-model.udp-check-url:}") String udp,
      @Value("${ouf.onboarding.row-model.distinct-url:}") String distinct,
      @Value("${ouf.onboarding.row-model.token-file:}") String token) {
    this.transport=transport;
    this.ingestion=ingestion;
    this.udp=udp;
    this.distinct=distinct;
    this.token=token;
  }

  ArrayNode attest(String tenant,ObjectNode candidate) {
    require(!ingestion.isBlank() && !udp.isBlank() && !ingestion.equals(udp),"ROW_COMPATIBILITY");
    var proofs=JSON.createArrayNode();
    proofs.add(transport.post(tenant,"ouf.ingestion.mapping.check",ingestion,candidate,token,"ingestion",true));
    require("INGESTION_RUNTIME".equals(proofs.at("/0/consumer").asText())
        && proofs.at("/0/compatible").isBoolean() && proofs.at("/0/compatible").booleanValue(),"ROW_COMPATIBILITY");
    proofs.add(transport.post(tenant,"ouf.udp.mapping.check",udp,candidate,token,"udp",true));
    require("UDP".equals(proofs.at("/1/consumer").asText()),"ROW_COMPATIBILITY");
    verify(proofs,candidate.required("mapping"));
    return proofs;
  }

  static void verify(JsonNode proofs,JsonNode mapping) {
    require(proofs!=null && proofs.isArray() && proofs.size()==2,"ROW_COMPATIBILITY");
    var consumers=new HashSet<>(List.of("INGESTION_RUNTIME","UDP"));
    var refs=new HashSet<String>();
    for (var proof:proofs) {
      require(proof.isObject() && proof.size()==7 && consumers.remove(proof.path("consumer").asText())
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
    require(!distinct.isBlank() && !distinct.equals(ingestion) && !distinct.equals(udp),"VALUE_EVIDENCE_MISSING");
    var request=JSON.createObjectNode();
    for (String k:List.of("lot","outcomeHash")) request.set(k,event.required(k));
    for (String k:List.of("field","distinctRef","distinctHash")) request.set(k,review.required(k));
    for (String k:List.of("criterion","period")) request.set(k,codelist.required(k));
    var reply=transport.post(actor.tenantId(),"ouf.ingestion.lot-distinct.read",distinct,request,token,"ingestion",true);
    require(reply.size()==4 && reply.path("values").isArray(),"VALUE_EVIDENCE_MISSING");
    for (String k:List.of("field","distinctRef","distinctHash"))
      require(review.get(k).equals(reply.get(k)),"VALUE_EVIDENCE_MISSING");
    return Optional.of((ArrayNode)reply.get("values"));
  }
}
