package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Applied at read time, including old profiles and cached job responses. */
final class CodelistChatProjection {
  private static final Set<String> STRUCTURE=Set.of("assetId","profileId","profileVersion","jobId","status","resultRef",
      "errorCode","diagnosticCategory","format","rows","recordModel","proposalStatus","strategy","view","schemaHash","schemaVersion","columnCount","rowCount","nullCount",
      "distinctCount","offset","limit","hasMore","nextOffset","limitsProfile","unitRef","unitProfileRef",
      "unitCount","layer","name","field","dataType","baseType","type","nullable","index","ordinal",
      "discoveryKind","discoveryVersion","metadataTruncated","kind","position","required","columnName",
      "schema","sourceKind","mediaType","readerVersion","inventoryComplete","readyUnits","singleReadyUnitRef",
      "unitKind","unitName","recordCount","columnsHash","hidden","hasGeometry","code","at",
      "delimiter","encoding","headerRow","sheet","sheetIndex","dateSystem","timeZone","cellText","geometryColumn","sourceCrs");
  private static final Set<String> GROUPS=Set.of("origin","metadata","layers","units","columns","unitProfileRef","unitSummary","identityProposal",
      "rejection","readParameters","csv","xlsx","geopackage");

  static ArrayNode feedback(JsonNode notes) {
    var result=JSON.createArrayNode();
    for (var note:notes) {
      String section=note.path("section").asText();
      if (Set.of("FIELD","IDENTITY","SEMANTIC").contains(section) && note.path("target").isTextual())
        result.addObject().put("section",section).put("target",note.get("target").textValue())
            .put("reason","CHANGES_REQUESTED");
    }
    return result;
  }

  static ArrayNode fieldFeedback(JsonNode change) {
    var result=JSON.createArrayNode();
    String kind=change.path("kind").asText();
    if (!Set.of("ATTESTED","ERROR","UNKNOWN").contains(kind)) kind="CHANGES_REQUESTED";
    for (var field:change.path("fields")) if (field.isTextual())
      result.addObject().put("section","FIELD").put("target",field.textValue()).put("reason",kind);
    return result;
  }

  static Map<String,Object> preview(Map<?,?> body) {
    var out=new LinkedHashMap<String,Object>();
    body.forEach((key,value)->{
      if (!(key instanceof String k)) return;
      if ("errorCode".equals(k) && value==null) return;
      if ("candidateKeys".equals(k) && value instanceof List<?> keys && body.get("columns") instanceof List<?> columns) {
        var names=new HashSet<String>();
        for (var item:columns) if (item instanceof Map<?,?> column && column.get("name") instanceof String name) names.add(name);
        out.put(k,keys.stream().filter(names::contains).toList());
      } else if (GROUPS.contains(k) && value instanceof Map<?,?> group) out.put(k,preview(group));
      else if (GROUPS.contains(k) && value instanceof List<?> list)
        out.put(k,list.stream().filter(Map.class::isInstance).map(item->preview((Map<?,?>)item)).toList());
      else if (STRUCTURE.contains(k) && (value==null || value instanceof String || value instanceof UUID
          || value instanceof Boolean || value instanceof Number)) out.put(k,value);
    });
    return out;
  }

  static JsonNode source(JsonNode source) {
    JsonNode copy=source.deepCopy();
    strip(copy);
    return copy;
  }

  private static void strip(JsonNode node) {
    if (node instanceof ObjectNode object)
      object.remove(List.of("enum","examples","example","default","description","frequenciesHash","fileHash",
          "values","distinctValues","distinctValuesCursor","samples","distribution","accessReason","error"));
    node.forEach(CodelistChatProjection::strip);
  }

  static JsonNode model(JsonNode model) {
    // MCP needs the reading hash for the existing propose command. Never replay a retained plan.
    var result=JSON.createObjectNode();
    for (String key:List.of("contract","analysisId","revision")) if (model.has(key)) result.set(key,model.get(key));
    var reading=result.putObject("result");
    reading.set("status",model.at("/result/status"));
    reading.set("binding",model.at("/result/binding"));
    return result;
  }
}
