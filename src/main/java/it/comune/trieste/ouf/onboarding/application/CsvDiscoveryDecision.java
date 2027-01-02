package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CsvDiscoveryDelivery.*;
import static it.comune.trieste.ouf.onboarding.application.CsvDiscoveryOffers.State.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;

record CsvDiscoveryDecision(ObjectNode body, int version, long position, int ordinal, UUID offer, Action action) {
  enum Action { REQUEST_OFFER, DISMISS, CANCEL_SEARCH }
  static final String CONTRACT="ouf.csv.discovery-decision.v1";

  static CsvDiscoveryDecision parse(UUID challenge,byte[] raw) {
    require(raw.length<=4096,BAD);
    var b=RowJson.parse(raw);
    var action=Action.valueOf(b.path("action").asText(""));
    if(action==Action.CANCEL_SEARCH)
      exact(b,"contract","commandKey","challengeId","expectedVersion","configurationHash","expectedDiscoveryVersion","ordinal","action");
    else exact(b,"contract","commandKey","challengeId","expectedVersion","configurationHash","expectedDiscoveryVersion","ordinal","offerId","action");
    id(b.get("commandKey"));
    digest(b.get("configurationHash"));
    var v=b.get("expectedDiscoveryVersion");
    require(CONTRACT.equals(b.get("contract").textValue()) && challenge.equals(id(b.get("challengeId")))
        && v.isIntegralNumber() && v.canConvertToLong() && v.longValue()>0,BAD);
    return new CsvDiscoveryDecision(b,positive(b.get("expectedVersion")),v.longValue(),CsvDiscoveryDelivery.ordinal(b),
        b.has("offerId")?id(b.get("offerId")):null,action);
  }

  CsvDiscoveryOffers.State transition(CsvDiscoveryOffers.State from,boolean published) {
    if(!from.actions().contains(action.name())) throw CsvDiscoveryOffers.stale();
    return switch(action) {
      case DISMISS -> DISMISSED;
      case CANCEL_SEARCH -> CANCELLED;
      case REQUEST_OFFER -> published?READY_FOR_REVISION:TERM_REVIEW_REQUIRED;
    };
  }

  ObjectNode receipt(CsvDiscoveryOffers.State state,UUID request) {
    var out=JSON.createObjectNode().put("contract",CONTRACT).put("state",state.name()).put("ordinal",ordinal)
        .put("practiceVersion",version).put("selectionChanged",false);
    if(request!=null) out.put("requestId",request.toString());
    return out;
  }
}
