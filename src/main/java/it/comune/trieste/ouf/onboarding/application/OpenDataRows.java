package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.OpenDataRule.INVALID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Preview proofs expire with the card. Exclusions survive until a matching approval receipt. */
final class OpenDataRows {
  private OpenDataRows() {}

  static void view(ObjectNode j,String part,boolean first,JsonNode items) {
    if(first && "FILE".equals(part)) j.put("seen",OpenDataWire.card(j));
    if("OUT".equals(part)) {
      if(first) j.put("seenOut",OpenDataWire.card(j));
      return;
    }
    // Keep FILE separate: its fingerprint permits exclusion only. Never evict saved decisions.
    var proof=j.withObject("/"+part);
    for(var row:items) proof.set(row.required("id").asText(),row.required("valueHash"));
    if(proof.size()>1000) {
      var current=new HashSet<String>();
      for(var row:items) current.add(row.get("id").asText());
      var keys=proof.fieldNames();
      while(proof.size()>1000) if(!current.contains(keys.next())) keys.remove();
    }
  }

  static boolean reviewed(ObjectNode j) {
    String card=OpenDataWire.card(j);
    return card.equals(j.path("seen").textValue()) &&
        (!"EXCLUDED_ROWS_UNKNOWN".equals(j.at("/state/waiting/code").asText())
            || card.equals(j.path("seenOut").textValue()));
  }

  static void remember(ObjectNode j,JsonNode rule) {
    for(var row:rule.path("rows")) if(row.path("publish").isBoolean() && !row.get("publish").asBoolean())
      j.withObject("/exclusions").set(VisibilityWire.uuid(row.get("id")).toString(),row.required("valueHash"));
  }

  static ObjectNode answers(ObjectNode j) {
    ObjectNode input=j.path("input").isObject()?j.get("input").deepCopy():JSON.createObjectNode();
    var rows=input.putArray("rows");
    var excluded=j.path("exclusions");
    for(var row:j.at("/input/rows")) if(row.path("publish").asBoolean() && !excluded.has(row.path("id").asText()))
      rows.add(row);
    excluded.fields().forEachRemaining(e->rows.addObject().put("id",e.getKey()).put("publish",false)
        .set("valueHash",e.getValue()));
    return input;
  }

  static ObjectNode proof(ObjectNode j,JsonNode input,JsonNode removed) {
    require(removed.isArray() && removed.size()<=1000,INVALID);
    var excluded=j.path("exclusions");
    var pending=new HashSet<String>();
    excluded.fieldNames().forEachRemaining(pending::add);
    for(var key:removed) require(pending.remove(VisibilityWire.uuid(key).toString()),INVALID);
    var proof=JSON.createObjectNode();
    for(var row:input.path("rows")) {
      String id=VisibilityWire.uuid(row.path("id")).toString();
      var digest=row.path("valueHash");
      boolean yes=row.path("publish").asBoolean();
      if(excluded.has(id)) {
        require(!yes && pending.remove(id) && (digest.equals(excluded.get(id))
            || digest.equals(j.path("FILE").get(id)) || digest.equals(j.path("evidence").get(id))),INVALID);
      } else {
        require(digest.equals(j.path("evidence").get(id)) || digest.equals(j.path("HELD").get(id))
            || !yes && digest.equals(j.path("FILE").get(id)),INVALID);
      }
      proof.set(id,digest);
    }
    require(pending.isEmpty(),INVALID);
    return proof;
  }
}
