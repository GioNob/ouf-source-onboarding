package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.text;
import static it.comune.trieste.ouf.onboarding.application.CsvDiscoveryOffers.State.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;

/** Closed delegated command. Labels and the adoption context come only from the authenticated owner. */
record CsvDiscoveryDelivery(ObjectNode body, UUID practice, UUID challenge, UUID operation,
                            int ordinal, long sequence, CsvDiscoveryOffers.State state) {
  static final String CONTRACT="ouf.csv.discovery-update.v1";
  static final String BAD="SEM_DISCOVERY_ARGUMENTS_INVALID";
  static final String INVALID="DISCOVERY_OFFER_INVALID";

  static void exact(JsonNode node,String... names) {
    require(node.isObject() && node.size()==names.length && Arrays.stream(names).allMatch(node::has),BAD);
  }

  static int positive(JsonNode value) {
    require(value.isInt() && value.intValue()>0,BAD);
    return value.intValue();
  }

  static int ordinal(JsonNode node) {
    var n=node.path("ordinal");
    require(n.isInt() && n.intValue()>=0 && n.intValue()<512,BAD);
    return n.intValue();
  }

  static UUID id(JsonNode n) { return UUID.fromString(RowCsvTermPlan.uuid(n)); }

  static void digest(JsonNode n) { require(n.asText("").matches("sha256:[0-9a-f]{64}"),BAD); }

  static Instant expiry(JsonNode n) {
    try { return Instant.parse(n.asText("")); }
    catch(DateTimeException e) { throw new IllegalArgumentException(BAD); }
  }

  static CsvDiscoveryDelivery parse(ObjectNode body) {
    exact(body,"practiceRef","analysisId","batchId","expectedVersion","commandKey","discoveryUpdate");
    id(body.get("commandKey"));
    id(body.get("analysisId"));
    require(body.get("batchId").asText("").matches("[0-9a-f]{64}"),BAD);
    positive(body.get("expectedVersion"));
    var u=body.get("discoveryUpdate");
    var state=CsvDiscoveryOffers.State.valueOf(u.path("state").asText(""));
    exact(u,"contract","operationId","revision","challengeId","configurationHash","publicationSetId",
        "ordinal","classificationGeneration","evidenceHash","sequence","state",state==CANDIDATE_AVAILABLE?"offer":"reasonCode");
    require(CONTRACT.equals(u.get("contract").textValue()),BAD);
    positive(u.get("revision"));
    positive(u.get("classificationGeneration"));
    digest(u.get("configurationHash"));
    digest(u.get("evidenceHash"));
    id(u.get("publicationSetId"));
    var seq=u.get("sequence");
    require(seq.isIntegralNumber() && seq.canConvertToLong() && seq.asLong()>0,BAD);
    switch(state) {
      case CANDIDATE_AVAILABLE -> candidate(u.get("offer"));
      case NO_MATCH -> require("SEARCH_COMPLETE".equals(u.get("reasonCode").textValue()),BAD);
      case QUEUED,SEARCHING,RETRY_WAIT,PARTIAL,BLOCKED,CANCELLED ->
          require(state.name().equals(u.get("reasonCode").textValue()),BAD);
      default -> throw new IllegalArgumentException(BAD);
    }
    return new CsvDiscoveryDelivery(body,id(body.get("practiceRef")),id(u.get("challengeId")),id(u.get("operationId")),
        ordinal(u),seq.longValue(),state);
  }

  private static void candidate(JsonNode offer) {
    exact(offer,"requestId","candidateId","providerId","semanticId","assessRef","bindingHash","expiresAt","published");
    for(String k:List.of("requestId","candidateId","assessRef")) id(offer.get(k));
    require(offer.get("providerId").asText("").matches("[a-z][a-z0-9-]{0,31}"),BAD);
    var iri=text(offer.get("semanticId"),2048);
    require(iri.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=2048 && java.net.URI.create(iri).isAbsolute()
        && offer.get("bindingHash").asText("").matches("[0-9a-f]{64}"),BAD);
    expiry(offer.get("expiresAt"));
    var pub=offer.get("published");
    if(!pub.isNull()) {
      exact(pub,"semanticId","semanticVersion","revisionId","publicationSetId");
      require(offer.get("semanticId").equals(pub.get("semanticId")),BAD);
      text(pub.get("semanticVersion"),128);
      id(pub.get("revisionId"));
      id(pub.get("publicationSetId"));
    }
  }

  ObjectNode update() { return (ObjectNode)body.get("discoveryUpdate"); }
  int version() { return body.get("expectedVersion").intValue(); }

  ObjectNode receipt(UUID offer,long position) {
    var out=JSON.createObjectNode().put("contract",CONTRACT).put("state","RECORDED")
        .put("operationId",operation.toString()).put("sequence",sequence).put("discoveryVersion",position)
        .put("practiceVersion",version()).put("revision",update().get("revision").intValue());
    out.set("commandKey",body.get("commandKey"));
    if(offer!=null) out.put("offerId",offer.toString());
    return out;
  }

  // This is an internal owner read, never a provider request. The signed-in workload
  // asks Semantic to match the complete origin and candidate, not just a public IRI.
  ObjectNode query(String tenant) {
    var request=update().deepCopy().retain("operationId","classificationGeneration","evidenceHash","publicationSetId","state");
    request.put("contract","CsvDiscoveryProofV1").put("tenantId",tenant);
    if(state==CANDIDATE_AVAILABLE) for(String key:List.of("requestId","candidateId","assessRef","bindingHash"))
      request.set(key,update().get("offer").get(key));
    return request;
  }

  ObjectNode verify(ObjectNode query,ObjectNode reply,Instant now) {
    try {
      require(reply!=null && hash(query).equals(reply.path("requestHash").textValue()),INVALID);
      if(state==NO_MATCH) {
        exact(reply,"requestHash","complete");
        require(reply.get("complete").isBoolean() && reply.get("complete").booleanValue(),INVALID);
        return null;
      }
      exact(reply,"requestHash","assessment","label","definition","providerName","context","analysisId");
      var assessment=reply.get("assessment");
      var offer=update().get("offer");
      require("FIT".equals(assessment.path("verdict").textValue()) && assessment.path("terms").isArray()
          && assessment.path("evidence").isArray(),INVALID);
      for(String key:List.of("gaps","reasonCodes"))
        require(assessment.path(key).isArray() && assessment.get(key).isEmpty(),INVALID);
      require(expiry(offer.get("expiresAt")).equals(expiry(assessment.path("expiresAt"))),INVALID);
      for(String key:List.of("assessRef","bindingHash","published"))
        require(offer.get(key).equals(assessment.get(key)),INVALID);
      boolean external=false;
      for(var e:assessment.get("evidence")) if("EXTERNAL_RELEASE_VERIFIED".equals(e.path("code").textValue())) {
        require(!external && update().get("ordinal").equals(e.get("ordinal"))
            && offer.get("providerId").equals(e.at("/details/providerId")),INVALID);
        external=true;
      }
      require(external,INVALID);
      int matches=0,roots=0;
      for(var term:assessment.get("terms")) if("COLUMN".equals(term.path("role").textValue())) {
        require("PROPERTY".equals(term.path("artifactType").textValue()),INVALID);
        for(String key:List.of("semanticId","assessRef","bindingHash","published"))
          require(offer.get(key).equals(term.get(key)),INVALID);
        matches++;
      } else if("ROW_CLASS".equals(term.path("role").textValue())) {
        require("CLASS".equals(term.path("artifactType").textValue())
            && reply.at("/context/rowClassRef").equals(term.get("semanticId"))
            && term.at("/published/semanticId").equals(term.get("semanticId"))
            && update().get("publicationSetId").equals(term.at("/published/publicationSetId")),INVALID);
        roots++;
      }
      require(matches==1 && roots==1,INVALID);
      text(reply.get("label"),90);
      text(reply.get("definition"),300);
      text(reply.get("providerName"),128);
      var context=reply.get("context");
      exact(context,"profileDigest","catalogHash","rowClassRef");
      text(context.get("rowClassRef"),2048);
      for(var n:List.of(context.get("profileDigest"),context.get("catalogHash"),reply.get("analysisId")))
        require(n.isTextual() && n.textValue().matches("[a-f0-9]{64}"),INVALID);
      if(!now.isBefore(expiry(offer.get("expiresAt")))) throw SourceApiConversation.conflict("ASSESS_RECEIPT_EXPIRED");
      ObjectNode verified=reply.deepCopy().without("assessment");
      verified.put("proofHash",hash(reply));
      return verified.setAll((ObjectNode)offer);
    } catch(IllegalArgumentException invalid) { throw CsvDiscoveryOffers.invalid(); }
  }
}
