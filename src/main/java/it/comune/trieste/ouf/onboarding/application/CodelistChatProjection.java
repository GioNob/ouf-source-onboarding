package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Chat wire shapes, independent of vocabulary negotiation. No recursive pass-through. */
public final class CodelistChatProjection {
  private CodelistChatProjection() {}

  private static final Set<String> REJECTIONS=Set.of("GPKG_METADATA_MISSING","GPKG_MULTIPLE_GEOMETRY_COLUMNS",
      "GPKG_GEOMETRY_3D","GPKG_PRIMARY_KEY_INVALID","GPKG_CRS_UNDECLARED","XLSX_HEADER_INVALID",
      "XLSX_MERGED_CELLS","XLSX_FORMULA_WITHOUT_CACHED_VALUE","XLSX_CELL_ERROR","XLSX_DATA_OUTSIDE_HEADER",
      "XLSX_DATE_OUT_OF_RANGE","XLSX_TIME_ZONE_UNDECLARED","XLSX_ROW_LIMIT","XLSX_COLUMN_LIMIT","XLSX_EMPTY_SHEET");

  private static void rejection(Map<?,?> input,Map<String,Object> out) {
    if (input.get("rejection") instanceof Map<?,?> reason && reason.get("code") instanceof String code
        && REJECTIONS.contains(code)) out.put("rejection",Map.of("code",code));
  }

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
    var code=body!=null && body.get("code") instanceof String value?value:"";
    var out=new LinkedHashMap<String,Object>();
    out.put("code",switch(code) {
      case "ONB_HEADER_NOT_CONFIRMED","ONB_BAD_REQUEST","ONB_REVIEW_ARGUMENTS_INVALID","ONB_MANAGED_FILE_RECEIPT_INVALID",
           "ONB_DISTINCT_VALUES_CURSOR_INVALID","ONB_FILE_OWNER_SCOPE_UNPROVEN","ONB_FILE_ASSET_NOT_FOUND",
           "ONB_FILE_PROFILE_NOT_FOUND","ONB_PROFILE_PAGE_INVALID","ONB_FILE_LIMIT_EXCEEDED",
           "ONB_FILE_FIELD_DECISION_INVALID","ONB_REVIEW_INTERNAL_ERROR","ONB_PERSISTENCE_FAILURE",
           "ONB_DEPENDENCY_FAILURE","ONB_GOVERNED_IDENTITY_INVALID","ONB_MANAGED_EXECUTION_PROPOSAL_INVALID",
           "ONB_UNIT_REJECTED","ONB_UNIT_SELECTION_CHANGED","ONB_UNIT_PROFILE_OUTDATED",
           "ONB_UNIT_SCHEMA_CHANGED","ONB_UNIT_PROFILE_CHANGED","ONB_PROFILE_UNIT_NOT_FOUND","ONB_UNIT_ALREADY_BOUND",
           "ONB_UNIT_ASSET_ALREADY_BOUND","ONB_UNIT_FORMAT_UNSUPPORTED","ONB_FILE_MEDIA_TYPE_MISMATCH",
           "ONB_FILE_MEDIA_TYPE_UNSUPPORTED","ONB_READ_OPTIONS_UNSUPPORTED","ONB_PROFILE_PAGE_FORMAT_UNSUPPORTED",
           "ROW_STALE_VERSION","ONB_COMMAND_KEY_CONFLICT","SERVICE_CREDENTIAL_REJECTED","INVALID_TOKEN",
           "CSV_BASE_CHANGED","CSV_CONFLICT","CSV_KEY_CHANGE","CSV_RENAME","ROW_REFUSED","UDP_STORE_FULL",
           "ROW_PIN_PENDING","ROW_AUTHORITY_REQUIRED","ROW_EXECUTION_PINS","SEM_ASSESS_BINDING_STALE",
           "CSV_LOCAL_KEY_INVALID","CSV_LOCAL_KEY_USAGE","CSV_RECORD_PROPERTY_REQUIRED","IDENTICAL_ROWS",
           "KEY_INCOMPLETE","KEY_UNIQUENESS_OR_MINIMALITY","CSV_ROW_NUMBER_MIXED","CSV_ROW_NUMBER_USAGE",
           "CSV_NATIVE_PROPERTY","CSV_NATIVE_READER","CSV_CONCEPT_REQUIRES_MAP_OR_LIST","CSV_CONSTRUCTOR",
           "CSV_CONSTRUCTOR_INPUTS","CSV_POINT_REQUIRES_LAT_LON","LIST_TARGET","CSV_ACCESS_LABEL_UNSUPPORTED",
           "ROW_DATASET","ROW_ID","ROW_PENDING_BASIS","VALUE_EVIDENCE_MISSING","LEAF_COVERAGE","ROW_LEAF",
           "PREVIOUS_BASIS","RECHECK_COLLISIONS","UNKNOWN_CHANGE","CODELIST_PIN","PAIR_FIELD",
           "CODELIST_DECISION_REQUIRED","CODELIST_COVERAGE","DUPLICATE_DEFAULT","GROUP_REASON","GROUP_MISSING",
           "GROUP_OVERLAP","NO_RECORD_GROUP","RECORD_KEY","CHANGE_NOT_REQUESTED","RECHECK_DEPENDENCIES",
           "ROW_ARGUMENTS","CSV_REQUEST_SHAPE_REJECTED","GROUP_CONDITION","RECORD_GROUP_REF","KEY_SCOPE",
           "NODE_KEY","NODE_SCOPE","NODE_PORTION","NODE_CYCLE","UNKNOWN_PARENT","ROOT_SHADOW","INPUT_DEPENDENCY",
           "EXCLUDED_DEPENDENCY","EXCLUDED_CONDITION","JOIN_TYPE","TRANSFORM_TYPE","LIST_TYPE","LIST_DEPENDENCY",
           "DECIMAL_CONSTRAINT","CODELIST_CODES","CODELIST_PERIOD","SEM_TERM_NOT_IN_RELEASE",
           "ONB_CONFIGURATION_WAIT","CSV_SERVICE_WAIT","CSV_ALL_ROWS_QUARANTINED","CSV_FILE_CHANGED","ROW_DENIED",
           "CODELIST_ABSTAIN","CODELIST_REVERIFY_REQUIRED","CSV_VOCABULARY_UNVERIFIED",
           "IDEMPOTENCY_KEY_REUSE","ROW_INVALID","ROW_STALE","ROW_SIZE","ACCESS_POLICY_REQUIRED" -> code;
      default -> RowCsvPractice.readerError(code)?code:"ONB_REQUEST_FAILED";
    });
    if ("ONB_UNIT_REJECTED".equals(code)) rejection(body,out);
    if (body!=null && Boolean.TRUE.equals(body.get("retryable")) && body.get("retryAfter") instanceof Number seconds) {
      out.put("retryable",true);
      out.put("retryAfter",seconds);
    }
    if (RowCsvPractice.readerError(code) || body!=null && body.get("next") instanceof Map<?,?>) {
      var next=SourceApiNext.blocked((String)out.get("code"),"AGENT",List.of(),
          RowCsvPractice.readerError(code)?RowCsvPractice.readerInstruction(code):"Controlla la richiesta in ouf.");
      if ("CSV_SERVICE_WAIT".equals(code) || "ONB_CONFIGURATION_WAIT".equals(code))
        next=SourceApiNext.step("POLL",code,"Un servizio è in attesa. La richiesta è conservata.");
      out.put("next",next);
    }
    if ("CSV_FILE_CHANGED".equals(code)) {
      out.put("terminal",true);
      out.put("next",SourceApiConversation.done(code,"Il file è cambiato. Questa revisione richiede il file originale.","ABORTED"));
    }
    if (body!=null && body.get("rowOutcome") instanceof RowCsvRowOutcome.Decision decision) {
      out.put("rowOutcome",decision.summary);
      if (decision.csv!=null) out.putAll(decision.csv.refusal((String)out.get("code"),decision.reviewUrl));
      else if (RowCsvRows.ALL.equals(code) && decision.reviewUrl!=null) {
        out.put("reviewUrl",decision.reviewUrl);
        out.put("next",SourceApiNext.blocked(code,"HUMAN",List.of(),"Controlla nella scheda THS le righe in quarantena."));
      }
    }
    if ("CODELIST_ABSTAIN".equals(code) && body.get("csvPractice") instanceof CsvContinuation csv)
      out.putAll(csv.refusal(code,null));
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
      case "BLOCKED" -> RowCsvCorrection.instruction(next.path("reasonCode").asText(),next.path("userMessage").asText(),
          "Controlla lo stato in ouf prima di proseguire.");
      default -> "Controlla lo stato in ouf prima di proseguire.";
    };
    message=switch(next.path("reasonCode").asText()) {
      case "CSV_VISIBLE_ANOMALIES" -> "Apri la scheda THS e verifica le anomalie prima di proseguire con i dati pubblicati.";
      case "CSV_PROPOSAL_REQUIRED" -> "Prepara la proposta per questa pratica dopo aver verificato le colonne.";
      case "CSV_ALL_ROWS_QUARANTINED" -> "Controlla nella scheda THS le righe in quarantena.";
      case "CSV_READ_PRACTICE" -> "Rileggi questa pratica e verifica la revisione prima di continuare.";
      case "CSV_REJECTED" -> "La persona ha rifiutato la proposta.";
      case "CSV_CONTENT_CHANGED","CSV_FILE_CHANGED" -> "Il file è cambiato. Questa revisione richiede il file originale.";
      default -> message;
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

  /** Only the visibility read for ROW_MODEL carries the current OpenDataWire summary. */
  static ObjectNode publishedRow(Map<String,Object> visibility) {
    var out=workflow(visibility);
    if (visibility.get("openData") instanceof ObjectNode summary)
      out.set("openData",select(summary,"status","reviewUrl","url","rows","toDecide","excludedByPerson","excludedByRule"));
    return out;
  }

  /** The same envelope for a command, a stored receipt and a later review read. */
  public static ObjectNode workflow(Map<?,?> body) {
    JsonNode input=JSON.valueToTree(body);
    var out=select(input,"assetId","profileId","sourceId","onboardingVersionId","state","status","lockVersion",
        "workflowState","reasonCode","version","revision","batchId","practiceRef","analysisId","configurationHash",
        "observationVersion","unchanged","notModified","terminal","anomalyReviewPending","profileHash","basisHash","accessRevision","receiptRef",
        "reviewUrl","reviewVerificationUrl","challengeId","challengeStatus","expiresAt","challengeExpired",
        "challengeRenewable","humanReviewPending","humanApprovalRequired","candidateDisposition","sameFileRedraftAllowed",
        "executionProposalRequired","changesRequested","termVerificationPending","termVerificationWaiting",
        "ingestionCompatibilityObserved","provenancePublicationBlocked","parentVersionId","parentConfigurationHash",
        "publicationRef","canonicalType","outcomeReceiptRef","publishedDataUrl","visibilityUrl","closedByOther","publicColumns");
    if(body.get("referenceReviewPending") instanceof Boolean pending) out.put("referenceReviewPending",pending);
    // CSV's executable configuration contains the private pin. Only THS uses it.
    if (input.has("profileHash") && input.has("revision")) out.remove("configurationHash");
    if (body.get("rowOutcome") instanceof RowCsvRowOutcome.Decision decision) {
      out.set("rowOutcome",decision.summary);
      if (decision.reviewUrl!=null) out.put("reviewUrl",decision.reviewUrl);
    }
    if (body.get("loadOutcome") instanceof RowCsvExecution.LoadOutcome load)
      out.set("loadOutcome",JSON.valueToTree(load));
    if (input.has("publicColumnOrdinals")) {
      var ordinals=out.putArray("publicColumnOrdinals");
      for (var index:input.path("publicColumnOrdinals")) if (index.isInt() && index.intValue()>=0) ordinals.add(index);
    }
    if (input.has("meaningReview")) out.set("meaningReview",select(input.path("meaningReview"),"total","confirmed","settled"));
    if (body.get("reviewRenewal") instanceof CsvReviewRenewal origin && body.get("challengeId") instanceof UUID current
        && !current.equals(origin.replacementChallengeId()) && origin.replacementVersion()<input.path("version").asInt())
      out.set("reviewRenewal",JSON.valueToTree(origin));
    if (input.has("meaningTargets")) {
      var targets=select(input.path("meaningTargets"),"contract","requestId","originRevision","originBasisHash","publicationSetId");
      var columns=targets.putArray("columns");
      for(var item:input.at("/meaningTargets/columns"))
        columns.add(select(item,"ordinal","semanticId","semanticVersion","revisionId"));
      out.set("meaningTargets",targets);
    }
    if (input.has("meaningChange")) {
      var change=select(input.path("meaningChange"),"originRevision","originBasisHash","revision","basisHash");
      var columns=change.putArray("columns");
      for (var item:input.at("/meaningChange/columns")) columns.add(select(item,"ordinal","action","open","optionId"));
      out.set("meaningChange",change);
    }
    if (input.has("meaningRefresh")) {
      var refresh=select(input.path("meaningRefresh"),"originRevision","originBasisHash","revision","basisHash");
      var retired=refresh.putArray("retired");
      for (var item:input.at("/meaningRefresh/retired")) {
        var column=select(item,"ordinal");
        var ids=column.putArray("optionIds");
        for (var id:item.path("optionIds")) if (id.isTextual()) ids.add(id.textValue());
        retired.add(column);
      }
      out.set("meaningRefresh",refresh);
    }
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
    if (body.get("reviewFeedback") instanceof ChatFeedback && "CHANGES_REQUESTED".equals(input.path("state").asText())) {
      var feedback=out.putArray("reviewFeedback");
      for (var item:input.path("reviewFeedback")) feedback.add(select(item,"section","target","reason","searchHint","note"));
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
    if (input.has("resume")) out.set("resume",step(input.path("resume")));
    return out;
  }

  // Only feedback produced here from the THS decision may cross the final workflow filter.
  private static final class ChatFeedback extends ArrayNode {
    ChatFeedback() { super(JSON.getNodeFactory()); }
  }

  private static void agentNote(ObjectNode item,JsonNode value) {
    if (value.isTextual()) {
      String text=RowCsvSignals.chatNote(value.textValue());
      if (!text.isBlank()) item.put("note",text);
    }
  }

  static ArrayNode feedback(JsonNode notes) {
    var result=new ChatFeedback();
    for (var note:notes) {
      String section=note.path("section").asText();
      if (Set.of("FIELD","IDENTITY","SEMANTIC").contains(section) && note.path("target").isTextual()) {
        var item=result.addObject().put("section",section).put("target",note.get("target").textValue())
            .put("reason","CHANGES_REQUESTED");
        agentNote(item,note.path("agentNote"));
        if ("FIELD".equals(section) && explicitCount(item.path("note").asText("")))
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
    var decision=material.path("decision");
    for (var field:change.path("fields")) if (field.isTextual()) {
      var item=result.addObject().put("section","FIELD").put("target",field.textValue()).put("reason",kind);
      if ("THS".equals(decision.path("channel").asText()) && "changes".equals(decision.path("action").asText())
          && decision.path("chatNotice").booleanValue()) agentNote(item,decision.path("feedback"));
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
      for (Object item:list) if (item instanceof Map<?,?> unit) {
        var entry=fields(unit,"unitRef","unitKind","columnCount","status","hidden","hasGeometry");
        if ("REJECTED".equals(entry.get("status"))) rejection(unit,entry);
        units.add(entry);
      }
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
    if ("CSV".equals(out.path("mode").asText())) {
      out.put("schemaHash",SourceApiSchemaV2.fingerprint(out.path("schemaVersion").asText(),projection));
      out.set("unitProfileRef",JSON.valueToTree(SourceUnitProfiles.chatTable(source).asMap()));
    }
    return out;
  }

  // Hash exactly the public document. Even a one-cell CSV must not give the caller
  // a digest of a file, private counts or the transport containing column hashes.
  static ObjectNode csvPin(ObjectNode stored,ObjectNode original,RowCsvReaderProofs proofs,Map<?,?> metadata) {
    var out=pin(stored);
    var source=source(original);
    var header=source.at("/projection/header");
    var stats=original.at("/observed/columns");
    var rows=original.at("/observed/rowCount");
    require(rows.isInt() && rows.intValue()>0 && rows.intValue()<=CsvLimits.ROWS
        && header.isArray() && !header.isEmpty() && header.size()==stats.size()
        && header.size()==source.at("/projection/columns").size()
        && original.at("/observed/fileHash").equals(stored.get("fileHash"))
        && hash(original).equals(stored.path("profileHash").textValue())
        && original.required("unitProfileRef").equals(stored.get("unitProfileRef"))
        && original.required("sourceId").equals(stored.get("sourceId")),RowCsvReaderProofs.MISMATCH);
    out.set("unitProfileRef",source.get("unitProfileRef"));
    var keys=out.putArray("keyDecisions");
    var decisions=metadata.get("textKeys") instanceof List<?> list?list:List.of();
    require(!metadata.containsKey("textKeys") || decisions.size()==header.size() && metadata.get("rows") instanceof Number count
        && count.longValue()==rows.intValue(),RowCsvReaderProofs.MISMATCH);
    for (var field:header) {
      var col=stats.path(field.asText());
      var missing=col.path("nullCount");
      var distinct=col.path("distinctCount");
      require(missing.isInt() && missing.intValue()>=0 && missing.intValue()<=rows.intValue()
          && distinct.isInt() && distinct.intValue()>=0 && distinct.intValue()<=rows.intValue()-missing.intValue()
          && "string".equals(source.at("/projection/columns").path(field.asText()).path("type").asText()),
          RowCsvReaderProofs.MISMATCH);
      int ordinal=keys.size();
      String code=decisions.isEmpty()?"UNKNOWN":String.valueOf(decisions.get(ordinal));
      require(Set.of("MISSING","REPEATED","MISSING_AND_REPEATED","COMPLETE_UNIQUE","UNKNOWN").contains(code),
          RowCsvReaderProofs.MISMATCH);
      keys.addObject().put("ordinal",ordinal).put("code",code);
    }
    out.put("profileHash",hash(source)).put("columnCount",header.size()).put("verification","PROFILE_VERIFIED");
    if (proofs!=null) {
      require(original.equals(proofs.source()) && proofs.marker().equals(stored.get("typedColumns")),RowCsvReaderProofs.MISMATCH);
      ((ObjectNode)out.get("typedColumns")).put("proofHash",hash(readerResults(source,proofs)));
    } else require(!stored.has("typedColumns"),RowCsvReaderProofs.MISMATCH);
    return out;
  }

  static ObjectNode csvSource(ObjectNode original,RowCsvReaderProofs proofs) {
    var source=(ObjectNode)source(original);
    if (proofs==null) return source;
    require(original.equals(proofs.source()),RowCsvReaderProofs.MISMATCH);
    var envelope=JSON.createObjectNode().put("contract",proofs.contract().id());
    envelope.set("readerProofs",readerResults(source,proofs));
    envelope.set("source",source);
    return envelope;
  }

  private static ObjectNode readerResults(JsonNode source,RowCsvReaderProofs proofs) {
    return readers(proofs.transport()).put("profileHash",hash(source))
        .put("columnCount",source.at("/projection/header").size());
  }

  static void failedRules(ObjectNode out,JsonNode model) {
    if ("PASS".equals(model.at("/result/status").asText())) return;
    var ordinals=RowCsvRowOutcome.ordinals(model.at("/source/projection/header"));
    var failures=out.putArray("failedRules");
    // A WARNING does not stop the model: its rows are told by rowOutcome.
    for (var rule:model.at("/result/rules")) if ("FAIL".equals(rule.path("status").asText())
        && !"WARNING".equals(rule.path("severity").asText())) {
      String code=switch(rule.path("code").asText()) {
        case "CSV_MAPPING","RECORD_CLASS","SCHEMA_MAPPING","GROUP_PARTITION","READER_FORMAT","TARGET_OWNER",
             "TARGET_VALUES_INVALID","TERMINAL_RANGE","KEY_COMPLETENESS_UNIQUENESS","VALUE_COVERAGE",
             "INSTANCE_CARDINALITY","GRAPH_RECONCILIATION" -> rule.get("code").asText();
        default -> "RULE_FAILED";
      };
      failures.addObject().put("code",code).set("ordinals",RowCsvRowOutcome.indices(rule.path("fields"),ordinals));
    }
  }

  static ObjectNode csvModel(JsonNode model,String proposalHash) {
    var out=select(model,"contract","analysisId","revision");
    var result=select(model.path("result"),"status");
    result.putObject("binding").put("basisHash",proposalHash).put("profileHash",hash(source(model.required("source"))));
    out.set("result",result);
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
    for (var row:rows) out.add(destination(row));
    return out;
  }

  static ObjectNode destination(JsonNode row) {
    if ("CSV_BEFORE_VERSIONS".equals(row.path("reasonCode").textValue())) return select(row,"reasonCode");
    var item=select(row,"visibleSince");
    item.set("destination",select(row.path("destination"),"mode","sourceId","basePracticeRef","basePublicationRef"));
    return item;
  }

  static ObjectNode catalog(JsonNode document) {
    return select(document.path("catalog"),"hash","version","publicationSetId");
  }

  static ObjectNode pin(ObjectNode pin) {
    var out=select(pin,"tenant","sourceId","practiceRef","assetId","version","state",
        "eligibleFrom","generation","accessPolicyRef");
    out.set("unitProfileRef",select(pin.path("unitProfileRef"),"profileId","profileVersion","unitRef","schemaHash"));
    out.set("catalog",catalog(pin));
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
      var item=select(col,"ordinal").put("reader","IDENTITY");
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
