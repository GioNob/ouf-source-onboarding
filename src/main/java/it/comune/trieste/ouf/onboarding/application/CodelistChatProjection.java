package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.application.ManagedPreviewPaging.ColumnPage;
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
      "workflowState","sizeBytes","nativeType","role","invalidCount","inferredType","inferredDataType","dataAccessLabel",
      "reader","workbookSheets","maxCellChars","layerSelection","featureCount","candidateKeysTruncated","normalizationRuleRef",
      "column","geometryType","dimensions","srsId","bindingRef","collection","fieldsSha256","deltaMode","pageSize",
      "delimiter","encoding","headerRow","sheet","sheetIndex","dateSystem","timeZone","cellText","geometryColumn","sourceCrs");
  private static final Set<String> GROUPS=Set.of("origin","metadata","layers","units","columns","unitProfileRef","unitSummary","identityProposal",
      "rejection","readParameters","csv","xlsx","geopackage","api","sheets","rejectedLayers","geometry");

  static ArrayNode feedback(JsonNode notes) {
    var result=JSON.createArrayNode();
    for (var note:notes) {
      String section=note.path("section").asText();
      if (Set.of("FIELD","IDENTITY","SEMANTIC").contains(section) && note.path("target").isTextual()) {
        var item=result.addObject().put("section",section).put("target",note.get("target").textValue())
            .put("reason","CHANGES_REQUESTED");
        if ("FIELD".equals(section) && explicitCount(note.path("comment").asText("")))
          item.put("searchHint","COUNT");
        addNote(item,note,"comment");
      }
    }
    return result;
  }

  private static boolean explicitCount(String comment) {
    if(comment.length()>500) return false;
    String text=comment.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+"," ");
    // Keep the entire statement short and explicit. Singular identifiers can also end in -e.
    if(text.matches(".*numero di (?:patente|serie|protocollo|telefono|matricola|ordine|identificazione|registrazione)\\.?"))
      return false;
    return text.matches("(?:(?:è |indica |rappresenta )?(?:il |un )?conteggio(?: di \\p{L}+)?"
        +"|(?:è |indica |rappresenta )?(?:il )?numero di \\p{L}+[ie]"
        +"|(?:la colonna )?conta (?:i |gli |le )?\\p{L}+[ie])\\.?");
  }

  private static void addNote(ObjectNode item,JsonNode decision,String key) {
    if (!decision.path("chatNotice").booleanValue() || !decision.path(key).isTextual()) return;
    String text=RowCsvSignals.chatNote(decision.get(key).textValue());
    if (!text.isEmpty()) item.put("note",text);
  }

  static ArrayNode fieldFeedback(JsonNode material) {
    var change=material.at("/pending/plan/change");
    var result=JSON.createArrayNode();
    String kind=change.path("kind").asText();
    if (!Set.of("ATTESTED","ERROR","UNKNOWN").contains(kind)) kind="CHANGES_REQUESTED";
    for (var field:change.path("fields")) if (field.isTextual()) {
      var item=result.addObject().put("section","FIELD").put("target",field.textValue()).put("reason",kind);
      addNote(item,material.path("decision"),"feedback");
    }
    return result;
  }

  static Map<String,Object> preview(Map<?,?> body) {
    return preview(body,Set.of());
  }

  private static Map<String,Object> preview(Map<?,?> body,Set<String> inherited) {
    var names=body.get("columns") instanceof List<?> columns ? ColumnPage.namesOf(columns) : inherited;
    var out=new LinkedHashMap<String,Object>();
    body.forEach((key,value)->{
      if (!(key instanceof String k)) return;
      if ("errorCode".equals(k) && value==null) return;
      if ("candidateKeys".equals(k) && value instanceof List<?> keys)
        out.put(k,keys.stream().filter(name->name instanceof String && names.contains(name)).toList());
      else if ("keys".equals(k) && value instanceof Map<?,?> keys) {
        var filtered=new LinkedHashMap<String,Object>();
        for (String kind:List.of("declared","candidates")) if (keys.get(kind) instanceof List<?> groups)
          filtered.put(kind,groups.stream().filter(g->g instanceof List<?> fields && !fields.isEmpty()
              && fields.stream().allMatch(f->f instanceof String && names.contains(f))).toList());
        out.put(k,filtered);
      } else if ("sourceFields".equals(k) && value instanceof List<?> fields)
        out.put(k,fields.stream().filter(f->f instanceof String && (names.contains(f) || "$managedRowOrdinal".equals(f))).toList());
      else if ("primaryKey".equals(k) && value instanceof String name && (names.contains(name) || name.isEmpty())) out.put(k,name);
      else if ("nativeTypes".equals(k) && value instanceof Map<?,?> types) {
        var filtered=new LinkedHashMap<String,String>();
        types.forEach((name,type)->{if (name instanceof String n && names.contains(n) && type instanceof String t) filtered.put(n,t);});
        out.put(k,filtered);
      } else if (("columns".equals(k) && value instanceof Number) || ("geometry".equals(k) && value==null)) out.put(k,value);
      else if ("extent".equals(k) && value instanceof Map<?,?> extent) {
        var bounds=new LinkedHashMap<String,Number>();
        for (String axis:List.of("minX","minY","maxX","maxY")) if (extent.get(axis) instanceof Number n) bounds.put(axis,n);
        if (bounds.size()==4) out.put(k,bounds);
      } else if ("keyEvidence".equals(k) && value instanceof Map<?,?> evidence) {
        var stats=new LinkedHashMap<String,Object>();
        if ("FULL_PROFILE".equals(evidence.get("scope"))) stats.put("scope","FULL_PROFILE");
        for (String field:List.of("rows","distinct","nulls")) if (evidence.get(field) instanceof Number n) stats.put(field,n);
        out.put(k,stats);
      } else if (GROUPS.contains(k) && value instanceof Map<?,?> group)
        out.put(k,preview(group,"identityProposal".equals(k)?names:Set.of()));
      else if (GROUPS.contains(k) && value instanceof List<?> list) {
        List<Map<String,Object>> rows=list instanceof ColumnPage page ? new ColumnPage(page) : new ArrayList<>();
        for (var item:list) if (item instanceof Map<?,?> row) rows.add(preview(row));
        out.put(k,rows);
      }
      else if ("message".equals(k) && value instanceof String text && CsvLimits.refused(text)) out.put(k,text);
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
