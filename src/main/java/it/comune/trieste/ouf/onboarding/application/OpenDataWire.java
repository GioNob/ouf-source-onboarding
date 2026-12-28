package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;

final class OpenDataWire {
  static final String CONTRACT="ouf.open-data.v1";
  static ObjectNode event(UUID event,String tenant,String source,JsonNode state,long number,String action,
                          JsonNode rule,String draft,UUID decision,Instant at) {
    var body=JSON.createObjectNode().put("eventId",event.toString()).put("tenant",tenant).put("sourceId",source)
        .put("bundleRef",state.required("bundleRef").asText()).put("number",number)
        .put("baseNumber",state.required("number").longValue()).put("baseHash",state.required("stateHash").asText())
        .put("action",action).put("decisionRef",decision.toString()).put("effectiveAt",at.toString()).put("draftHash",draft);
    body.set("rule",rule);
    require(size(body)<=LIMIT && ("PREPARE".equals(action)==body.hasNonNull("rule"))
        && ("APPROVE".equals(action)==body.hasNonNull("draftHash")),INVALID);
    return body;
  }

  static ObjectNode verify(ObjectNode reply,ObjectNode query,boolean lookup) {
    require(size(reply)<=LIMIT && query.required("eventId").equals(reply.get("eventId"))
        && query.required("bodyHash").equals(reply.get("bodyHash")),INVALID);
    if(reply.has("status")) {
      require(lookup && reply.size()==4 && "ABSENT".equals(reply.path("status").textValue()),INVALID);
    } else {
      require(reply.size()==6 && reply.path("duplicate").isBoolean() && (!lookup || reply.get("duplicate").asBoolean())
          && reply.path("applied").isBoolean(),INVALID);
      if(reply.path("applied").asBoolean()) uuid(reply.path("receiptRef"));
      else require(reply.path("receiptRef").isNull(),INVALID);
    }
    var s=reply.required("state");
    if(s.isNull() && reply.has("status")) return null;
    require(s.isObject() && s.size()==9 && s.has("rule") && s.has("draft") && s.has("published") && s.has("waiting")
        && s.path("withdrawn").isBoolean() && !s.path("bundleRef").asText("").isBlank()
        && Set.of("OFF","ACTIVE","HELD","STOPPED").contains(s.path("status").asText()),INVALID);
    base(s,"number","stateHash");
    if(s.path("withdrawn").asBoolean()) require("STOPPED".equals(s.path("status").asText()),INVALID);
    if(s.hasNonNull("draft")) {
      var draft=s.get("draft");
      require(Set.of("COMPUTING","READY","REFUSED").contains(draft.path("status").asText())
          && draft.path("number").isIntegralNumber() && draft.path("signals").isArray(),INVALID);
      if("READY".equals(draft.path("status").asText())) base(draft,"number","draftHash");
    }
    if(s.hasNonNull("published")) require(s.at("/published/rows").isIntegralNumber()
        && s.at("/published/url").isTextual() && s.path("rule").isObject(),INVALID);
    return (ObjectNode)s;
  }

  static boolean same(JsonNode a,JsonNode b) {
    return a.path("number").asLong()==b.path("number").asLong() && a.path("stateHash").equals(b.get("stateHash"));
  }
  static String draftVersion(JsonNode journal) {
    // The local command changes even if UDP returns an identical draft for the same published base.
    return hash(JSON.createArrayNode().add(journal.get("revision")).add(journal.get("prepareId"))
        .add(journal.at("/state/draft")));
  }

  static String card(JsonNode journal) {
    var state=journal.required("state");
    var data=JSON.createArrayNode().add(state.required("bundleRef")).add(state.required("number"))
        .add(state.required("stateHash")).add(journal.required("rule")).add(state.requiredAt("/draft/draftHash"))
        .add(journal.required("expires")).add(journal.required("prepareId"));
    return hash(data);
  }

  static boolean publicRule(JsonNode state) {
    return Set.of("ACTIVE","HELD").contains(state.path("status").asText());
  }
  // A read may report an automatic hold or recovery, never a new approval.
  static boolean requiresStop(JsonNode before,JsonNode peer) {
    if(peer.path("withdrawn").asBoolean()) return false;
    if(before.path("number").asLong()>peer.path("number").asLong()) return true;
    if(!publicRule(peer)) return false;
    if(!publicRule(before) || before.path("number").asLong()!=peer.path("number").asLong()
        || !before.path("rule").equals(peer.get("rule"))) return true;
    return before.path("status").equals(peer.get("status")) && !same(before,peer);
  }

  static ObjectNode summary(JsonNode state,String review) {
    var published=state.path("published");
    var waiting=state.path("waiting");
    var out=JSON.createObjectNode().put("status",state.required("status").asText()).put("reviewUrl",review)
        .put("url",publicRule(state)?published.path("url").textValue():null);
    if(published.isNull()) out.put("rows",0);
    else if(count(published.path("rows"))) out.put("rows",published.get("rows").longValue());
    var code=waiting.path("code").asText();
    if(Set.of("ROWS_TO_DECIDE","TOO_MANY_HELD","EXCLUDED_ROWS_UNKNOWN").contains(code)) {
      if(count(waiting.path("rows"))) out.put("toDecide",waiting.get("rows").longValue());
    } else if(waiting.isNull() && "ACTIVE".equals(state.path("status").asText())) out.put("toDecide",0);

    // HELD may serve the previous edition while waiting refers to the next load.
    var choices=state.at("/rule/rows");
    if(!"ACTIVE".equals(state.path("status").asText()) || !published.isObject() || !choices.isArray()
        || !(waiting.isNull() || "ROWS_TO_DECIDE".equals(code))) return out;
    long manual=0;
    for(var choice:choices) {
      if(!choice.path("publish").isBoolean()) return out;
      if(!choice.get("publish").booleanValue()) manual++;
    }
    var outside=published.path("notIncluded");
    if(count(outside) && manual>outside.longValue()) return out;
    out.put("excludedByPerson",manual);
    if(count(outside) && out.has("toDecide")) {
      long remaining=outside.longValue()-manual-out.get("toDecide").longValue();
      if(remaining>=0) out.put("excludedByRule",remaining);
    }
    return out;
  }

  private static boolean count(JsonNode n) {
    return n.isIntegralNumber() && n.canConvertToLong() && n.longValue()>=0;
  }
}
