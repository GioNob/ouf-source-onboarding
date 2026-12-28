package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Chat wire shapes, independent of vocabulary negotiation. No recursive pass-through. */
public final class CodelistChatProjection {
  private CodelistChatProjection() {}

  private static Map<String,Object> fields(Map<?,?> input,String... names) {
    var out=new LinkedHashMap<String,Object>();
    for (String name:names) {
      Object v=input.get(name);
      if (v instanceof String || v instanceof UUID || v instanceof Number || v instanceof Boolean)
        out.put(name,v);
    }
    return out;
  }

  private static Map<String,Object> job(Map<?,?> body) {
    var out=fields(body,"jobId","status","resultRef","diagnosticCategory");
    if (body.containsKey("resultRef") && body.get("resultRef")==null) out.put("resultRef",null);
    if (Set.of("ONB_FILE_PROFILE_FAILED","ONB_PROFILE_LEASE_EXHAUSTED","ONB_FILE_LIMIT_EXCEEDED")
        .contains(String.valueOf(body.get("errorCode")))) out.put("errorCode",body.get("errorCode"));
    return out;
  }

  public static Map<String,Object> receipt(Map<?,?> body) {
    var out=fields(body,"assetId","handoffId","pickerUrl","state","status","observationVersion",
        "legacy","issuedAt","waitUntil","mediaType");
    if (Set.of("FORMAT_UNSUPPORTED","SIZE_INVALID").contains(String.valueOf(body.get("code"))))
      out.put("code",body.get("code"));
    return out;
  }

  public static Map<String,Object> assets(Map<?,?> body) {
    var out=fields(body,"scope","historicalCoverage","hasMore","nextAfterAssetId");
    var items=new ArrayList<Map<String,Object>>();
    if (body.get("items") instanceof List<?> list) for (Object value:list) if (value instanceof Map<?,?> row) {
      var item=fields(row,"assetId","profileId","status","mediaType","uploadedAt","sourceId");
      if (row.get("profileJob") instanceof Map<?,?> p) item.put("profileJob",job(p));
      if (row.get("fileExpiry") instanceof Map<?,?> expiry) item.put("fileExpiry",fields(expiry,"phase","expiresAt"));
      items.add(item);
    }
    out.put("items",items);
    return out;
  }

  // No exception text, paths, rejected field values, or extensible problem properties.
  public static Map<String,Object> error(Map<?,?> body) {
    var code=String.valueOf(body==null?null:body.get("code"));
    var out=new LinkedHashMap<String,Object>();
    out.put("code",switch(code) {
      case "ONB_HEADER_NOT_CONFIRMED","ONB_BAD_REQUEST","ONB_REVIEW_ARGUMENTS_INVALID","ONB_MANAGED_FILE_RECEIPT_INVALID",
           "ONB_DISTINCT_VALUES_CURSOR_INVALID","ONB_FILE_OWNER_SCOPE_UNPROVEN","ONB_FILE_ASSET_NOT_FOUND",
           "ONB_FILE_PROFILE_NOT_FOUND","ONB_PROFILE_PAGE_INVALID","ONB_FILE_LIMIT_EXCEEDED",
           "ONB_FILE_FIELD_DECISION_INVALID","ONB_REVIEW_INTERNAL_ERROR","ONB_PERSISTENCE_FAILURE",
           "ONB_DEPENDENCY_FAILURE","ONB_GOVERNED_IDENTITY_INVALID","ONB_MANAGED_EXECUTION_PROPOSAL_INVALID",
           "ONB_UNIT_REJECTED","ONB_UNIT_SELECTION_CHANGED","ONB_UNIT_PROFILE_OUTDATED",
           "ONB_CONFIGURATION_WAIT","CSV_SERVICE_WAIT","CSV_ALL_ROWS_QUARANTINED","ROW_DENIED",
           "CODELIST_ABSTAIN","CODELIST_REVERIFY_REQUIRED","CSV_VOCABULARY_UNVERIFIED",
           "IDEMPOTENCY_KEY_REUSE","ROW_INVALID","ROW_STALE","ROW_SIZE","ACCESS_POLICY_REQUIRED" -> code;
      default -> RowCsvPractice.readerError(code)?code:"ONB_REQUEST_FAILED";
    });
    if (body!=null && Boolean.TRUE.equals(body.get("retryable")) && body.get("retryAfter") instanceof Number seconds) {
      out.put("retryable",true);
      out.put("retryAfter",seconds);
    }
    if (body!=null && body.get("next") instanceof Map<?,?>) {
      var next=SourceApiNext.blocked((String)out.get("code"),"AGENT",List.of(),"Controlla la richiesta in ouf.");
      if ("CSV_SERVICE_WAIT".equals(code) || "ONB_CONFIGURATION_WAIT".equals(code))
        next=SourceApiNext.step("POLL",code,"Un servizio è in attesa. La richiesta è conservata.");
      out.put("next",next);
    }
    if ("CODELIST_ABSTAIN".equals(code)) for (String key:List.of("codelists","codelistSummaries"))
      if (body.containsKey(key)) out.put(key,vocabularies(JSON.valueToTree(body.get(key))));
    return out;
  }

  private static ObjectNode step(JsonNode next) {
    var out=select(next,"contract","action","reasonCode","actor","tool","outcome","deadline","pollAfterSeconds");
    String message=switch(next.path("action").asText()) {
      case "POLL" -> "Verifica in corso. Attendi il prossimo controllo.";
      case "WAIT_FOR_HUMAN" -> "Apri la scheda in ouf e controlla la richiesta.";
      case "CALL_TOOL" -> "Prosegui con la verifica della fonte.";
      case "DONE" -> "Operazione conclusa. I dettagli sono disponibili in ouf.";
      default -> "Controlla lo stato in ouf prima di proseguire.";
    };
    out.put("userMessage",message);
    if (next.has("human")) out.set("human",select(next.path("human"),"reviewUrl","expiresAt","decisionKind"));
    if (next.has("arguments")) {
      var args=select(next.path("arguments"),"view","sourceId","practiceRef","onboardingVersionId",
          "expectedVersion","commandKey","analysisId","assetId","profileId");
      if (next.path("arguments").has("unitProfileRef")) args.set("unitProfileRef",
          select(next.at("/arguments/unitProfileRef"),"profileId","profileVersion","unitRef","schemaHash"));
      out.set("arguments",args);
    }
    if (next.has("alternatives")) out.putArray("alternatives");
    if (next.has("terminalStates")) {
      var states=out.putArray("terminalStates");
      for (var state:next.path("terminalStates")) if (state.isTextual()) states.add(state);
    }
    return out;
  }

  /** The same envelope for a command, a stored receipt and a later review read. */
  public static ObjectNode workflow(Map<?,?> body) {
    JsonNode input=JSON.valueToTree(body);
    var out=select(input,"assetId","profileId","sourceId","onboardingVersionId","state","status","lockVersion",
        "workflowState","reasonCode","version","revision","batchId","practiceRef","analysisId","configurationHash",
        "observationVersion","unchanged","notModified","profileHash","basisHash","accessRevision","receiptRef",
        "reviewUrl","reviewVerificationUrl","challengeId","challengeStatus","expiresAt","challengeExpired",
        "challengeRenewable","humanReviewPending","humanApprovalRequired","candidateDisposition","sameFileRedraftAllowed",
        "executionProposalRequired","changesRequested","termVerificationPending","termVerificationWaiting",
        "ingestionCompatibilityObserved","provenancePublicationBlocked","parentVersionId","parentConfigurationHash",
        "publicationRef","canonicalType","outcomeReceiptRef","publishedDataUrl","visibilityUrl","closedByOther");
    for (String key:List.of("allowedActions","missingSections")) if (input.has(key)) {
      var items=out.putArray(key);
      for (var item:input.path(key)) if (item.isTextual()) items.add(item);
    }
    for (String key:List.of("codelists","codelistSummaries")) if (input.has(key)) out.set(key,vocabularies(input.get(key)));
    if (input.path("accessRevision").isObject()) {
      var access=select(input.path("accessRevision"),"originRevision","originBasisHash");
      var ordinals=access.putArray("openOrdinals");
      for (var index:input.at("/accessRevision/openOrdinals")) if (index.isInt()) ordinals.add(index);
      out.set("accessRevision",access);
    }
    if (input.has("reviewFeedback")) {
      var feedback=out.putArray("reviewFeedback");
      for (var item:input.path("reviewFeedback")) feedback.add(select(item,"section","reason","searchHint"));
    }
    if (input.has("unitProfileRef")) out.set("unitProfileRef",select(input.get("unitProfileRef"),"profileId","profileVersion","unitRef","schemaHash"));
    if (input.has("vocabularyRefusal")) {
      var refusal=select(input.path("vocabularyRefusal"),"revision","basisHash");
      var ordinals=refusal.putArray("columns");
      for (var column:input.at("/vocabularyRefusal/columns")) if (column.isInt()) ordinals.add(column);
      out.set("vocabularyRefusal",refusal);
    }
    if (input.has("assetRef")) out.set("assetRef",select(input.get("assetRef"),"assetId","profileId"));
    if (input.has("activationProgress")) out.set("activationProgress",select(input.get("activationProgress"),
        "leased","delayed","budgetExhausted","humanRecheckAllowed","humanActivationAllowed","humanBudgetGrantAvailable",
        "requiresAuthenticatedHumanResume","budgetExpiresAt","sessionId","installState"));
    if (input.has("nextAction")) out.set("nextAction",select(input.get("nextAction"),"tool","candidateAction","sourceId",
        "onboardingVersionId","expectedVersion","newCommandKeyRequired","assetId","profileId"));
    if (input.has("next")) out.set("next",step(input.path("next")));
    return out;
  }

  static ArrayNode feedback(JsonNode notes) {
    var result=JSON.createArrayNode();
    for (var note:notes) {
      String section=note.path("section").asText();
      if (Set.of("FIELD","IDENTITY","SEMANTIC").contains(section) && note.path("target").isTextual()) {
        var item=result.addObject().put("section",section).put("target",note.get("target").textValue())
            .put("reason","CHANGES_REQUESTED");
        if ("FIELD".equals(section) && explicitCount(note.path("comment").asText("")))
          item.put("searchHint","COUNT");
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

  static ArrayNode fieldFeedback(JsonNode material) {
    var change=material.at("/pending/plan/change");
    var result=JSON.createArrayNode();
    String kind=change.path("kind").asText();
    if (!Set.of("ATTESTED","ERROR","UNKNOWN").contains(kind)) kind="CHANGES_REQUESTED";
    for (var field:change.path("fields")) if (field.isTextual()) {
      result.addObject().put("section","FIELD").put("target",field.textValue()).put("reason",kind);
    }
    return result;
  }

  // The proof of the header is local, never a flag accepted from a stored or submitted map.
  private static final class SchemaPage extends LinkedHashMap<String,Object> {}
  static Map<String,Object> preview(Map<?,?> body) {
    return page(body,body instanceof SchemaPage);
  }

  static Map<String,Object> page(Map<?,?> body,boolean names) {
    var out=new SchemaPage();
    out.putAll(job(body));
    out.putAll(fields(body,"assetId","profileId","profileVersion","format","view","schema","sourceKind",
        "unitRef","unitKind","recordModel","columnCount","offset","limit","hasMore","nextOffset",
        "metadataTruncated","inventoryComplete","headerConfirmationRequired"));
    if (body.containsKey("nextOffset") && body.get("nextOffset")==null) out.put("nextOffset",null);
    if (!names && (body.containsKey("columns") || body.containsKey("units"))) out.put("headerConfirmationRequired",true);
    if (names && body.get("schemaHash") instanceof String hash && hash.matches("sha256:[a-f0-9]{64}"))
      out.put("schemaHash",hash);
    if (body.get("unitSummary") instanceof Map<?,?> summary)
      out.put("unitSummary",fields(summary,"unitCount","readyUnits","singleReadyUnitRef"));
    if (body.get("origin") instanceof Map<?,?> origin) out.put("origin",fields(origin,"assetId","mediaType"));
    if (body.get("units") instanceof List<?> list) {
      var units=new ArrayList<Map<String,Object>>();
      for (Object item:list) if (item instanceof Map<?,?> unit)
        units.add(fields(unit,"unitRef","unitKind","columnCount","status","hidden","hasGeometry"));
      out.put("units",units);
    }
    columns(body,out,names);
    if (body.get("metadata") instanceof Map<?,?> meta) {
      var metadata=fields(meta,"encoding","delimiter");
      if (meta.get("layers") instanceof List<?> list) {
        var layers=new ArrayList<Map<String,Object>>();
        for (Object item:list) if (item instanceof Map<?,?> layer) {
          var part=fields(layer,"unitRef","status");
          columns(layer,part,names);
          layers.add(part);
        }
        metadata.put("layers",layers);
      }
      out.put("metadata",metadata);
    }
    return out;
  }

  // No counts over values, even on a one-row table. Ordinals and page sizes describe schema only.
  private static void columns(Map<?,?> body,Map<String,Object> out,boolean names) {
    if (!(body.get("columns") instanceof List<?> list)) return;
    var columns=new ArrayList<Map<String,Object>>();
    for (Object item:list) if (item instanceof Map<?,?> col) {
      var column=fields(col,"ordinal","dataType","baseType","role");
      if (col.get("dateReader") instanceof String id) {
        var reader=RowCsvReaderProofs.Reader.named(id);
        if (reader!=null && reader.dates()) column.put("dateReader",id);
      }
      if (names && col.get("name") instanceof String name) column.put("name",name);
      column.put("dataAccessLabel","RESTRICTED");
      columns.add(column);
    }
    out.put("columns",columns);
  }

  private static ObjectNode select(JsonNode value,String... names) {
    var out=JSON.createObjectNode();
    for (String name:names) if (value.path(name).isValueNode()) out.set(name,value.get(name));
    return out;
  }

  private static ObjectNode schema(JsonNode node) {
    var out=select(node,"type","field","required","repeated","dataAccessLabel");
    if (node.path("properties").isObject()) {
      var properties=out.putObject("properties");
      node.get("properties").fields().forEachRemaining(e->properties.set(e.getKey(),schema(e.getValue())));
    }
    if (node.path("items").isObject()) out.set("items",schema(node.get("items")));
    return out;
  }

  static JsonNode source(JsonNode source) {
    if (source.isArray()) {
      var fields=JSON.createArrayNode();
      source.forEach(field->fields.add(schema(field)));
      return fields;
    }
    var out=select(source,"sourceId","mode","schemaVersion","schemaHash");
    if (source.has("unitProfileRef")) out.set("unitProfileRef",select(source.path("unitProfileRef"),
        "profileId","profileVersion","unitRef","schemaHash"));
    var p=source.path("projection");
    var projection=select(p,"encoding","delimiter","quote","collection","bindingRef");
    if (p.has("document")) projection.set("document",schema(p.get("document")));
    if (p.path("header").isArray()) {
      var header=projection.putArray("header");
      var cols=projection.putObject("columns");
      for (var field:p.get("header")) if (field.isTextual()) {
        header.add(field.textValue());
        cols.set(field.textValue(),select(p.path("columns").path(field.textValue()),"type"));
      }
    }
    out.set("projection",projection);
    return out;
  }

  static ObjectNode model(JsonNode model) {
    var out=select(model,"contract","analysisId","revision");
    var result=select(model.path("result"),"status");
    result.set("binding",select(model.at("/result/binding"),"basisHash","planHash"));
    out.set("result",result);
    return out;
  }

  static ArrayNode destinations(JsonNode rows) {
    var out=JSON.createArrayNode();
    for (var row:rows) {
      var item=select(row,"visibleSince");
      item.set("destination",select(row.path("destination"),"mode","sourceId","basePracticeRef","basePublicationRef"));
      out.add(item);
    }
    return out;
  }

  static ObjectNode pin(ObjectNode pin) {
    var out=select(pin,"tenant","sourceId","practiceRef","assetId","profileHash","version","state",
        "eligibleFrom","generation","accessPolicyRef");
    out.set("unitProfileRef",select(pin.path("unitProfileRef"),"profileId","profileVersion","unitRef","schemaHash"));
    out.set("catalog",select(pin.path("catalog"),"hash","version","publicationSetId"));
    if (pin.has("typedColumns")) out.set("typedColumns",select(pin.path("typedColumns"),"contract"));
    for (String key:List.of("contracts","extensions")) if (pin.has(key)) {
      var values=out.putArray(key);
      for (var item:pin.path(key)) if (item.isTextual()) values.add(item.asText());
    }
    out.putArray("classifications");
    return out;
  }

  static ObjectNode readers(JsonNode proofs) {
    var out=select(proofs,"contract");
    var columns=out.putArray("columns");
    for (var col:proofs.path("columns")) {
      var item=select(col,"ordinal");
      for (var reader:RowCsvReaderProofs.Reader.values()) {
        var proof=col.path(reader.name());
        if (proof.path("validCount").asInt()>0 && (proof.path("invalidCount").asInt(-1)==0 || col.path("partial").asBoolean())
            && proof.path("overLimitCount").asInt()==0 && proof.path("leadingZeroCount").asInt()==0) {
          item.put("reader",reader.name()).put("partial",col.path("partial").asBoolean());
          if (proof.path("ambiguousCount").asInt()>0) item.put("requiresConfirmation",true);
          if (proof.path("outsideIntCount").asInt()>0) item.put("requiresBigInteger",true);
        }
      }
      columns.add(item);
    }
    return out;
  }

  // Match a verified receipt to its governed rule, never to the list of observed codes.
  static ArrayNode vocabularies(JsonNode summaries,JsonNode model) {
    var out=vocabularies(summaries);
    var byField=new HashMap<String,JsonNode>();
    for (var leaf:model.at("/plan/leaves")) byField.put(leaf.path("field").asText(),leaf);
    for (var summary:out) {
      var leaf=byField.get(summary.path("field").asText());
      if (leaf==null || !CodelistPractice.verified(leaf)) continue;
      var rule=leaf.at("/codelist/rule");
      var scheme=rule.at("/target/schemeIri");
      if (scheme.isMissingNode()) scheme=rule.at("/vocabulary/schemeIri");
      if (scheme.isTextual()) ((ObjectNode)summary).set("schemeIri",scheme);
    }
    return out;
  }

  static ArrayNode vocabularies(JsonNode summaries) {
    var out=JSON.createArrayNode();
    for (var item:summaries) out.add(select(item,"contract","field","status","reason","schemeIri"));
    return out;
  }
}
