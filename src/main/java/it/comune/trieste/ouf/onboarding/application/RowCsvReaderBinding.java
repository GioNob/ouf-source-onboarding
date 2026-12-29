package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvReaderProofs.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Verify local facts. Semantic owns the opaque assessment binding and must attest this exact basis. */
final class RowCsvReaderBinding {
  static final String MARKER="csv-typed-v1";

  static int revision(JsonNode message) {
    var value=message.path("expectedRevision");
    require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue()>=0,BINDING);
    return value.intValue();
  }

  static void check(JsonNode message,UUID practice,String batch,UUID analysis,Integer expected) {
    require(expected!=null && analysis!=null && batch!=null && batch.matches("[0-9a-f]{64}")
        && practice.toString().equals(message.path("practiceRef").textValue())
        && batch.equals(message.path("batchId").textValue())
        && analysis.toString().equals(message.path("analysisId").textValue())
        && revision(message)==expected,BINDING);
  }

  static String scope(String tenant,UUID practice,int version) {
    String owner=hash(JSON.createArrayNode().add(tenant).add(practice.toString()));
    return hash(JSON.createArrayNode().add(owner).add(version));
  }

  static boolean present(JsonNode model) {
    return contracts().contains(contract(model));
  }

  /** The contract that the model declares, or an empty text. */
  static String contract(JsonNode model) {
    for (var item:model.path("evidence")) if (MARKER.equals(item.path("id").asText())) return item.path("ref").asText();
    return "";
  }

  // A missing private pin must never turn a declared reader proof into an untyped compilation.
  static void requireUntyped(JsonNode model) {
    for (var entry:model.path("evidence")) {
      var id=entry.path("id").asText();
      require(!MARKER.equals(id) && !id.startsWith("reader-"),MISMATCH);
    }
  }

  static void restore(ObjectNode basis,JsonNode source,RowCsvReaderProofs proofs) {
    if (proofs==null) requireUntyped(basis);
    require(CodelistChatProjection.source(source).equals(basis.get("source")),MISMATCH);
    for (var item:basis.path("evidence")) {
      String id=item.path("id").asText();
      if ("file".equals(id) || MARKER.equals(id) || id.startsWith("reader-")) require(!item.has("detail"),MISMATCH);
    }
    basis.set("source",source);
    complete(basis,proofs);
  }

  // MCP knows evidence IDs only. Resolve omitted details from the already bound owner
  // document. Supplied details are never repaired. The normal verifier still checks all bindings.
  static void complete(JsonNode basis,RowCsvReaderProofs proofs) {
    for (var item:basis.path("evidence")) {
      if (!(item instanceof ObjectNode entry) || entry.has("detail")) continue;
      String id=entry.path("id").asText();
      if ("file".equals(id)) entry.set("detail",basis.at("/source/observed/fileHash"));
      else if (proofs!=null && MARKER.equals(id)) entry.put("detail",hash(proofs.transport()));
      else if (proofs!=null && id.matches("reader-[0-9]{1,3}")) {
        var proof=proofs.transport().path("columns").path(Integer.parseInt(id.substring(7)));
        require(proof.has("columnHash"),MISMATCH);
        entry.set("detail",proof.get("columnHash"));
      }
    }
  }

  // Validate a frozen alternative without changing its public optionId or its
  // equality with the proposed evidence. The file proof is shared by all options.
  static JsonNode optionProof(JsonNode item,RowCsvReaderProofs proofs,String marker,int ordinal,JsonNode leaf) {
    var id=item.path("id").asText();
    if (!MARKER.equals(id) && !id.startsWith("reader-")) return item;
    var reader=Reader.named(leaf.path("reader").asText());
    require(proofs!=null && !item.has("detail") && "DECLARED".equals(item.path("kind").asText())
        && reader!=null && proofs.contract().readers().contains(reader),MISMATCH);
    var copy=(ObjectNode)item.deepCopy();
    if (MARKER.equals(id)) {
      require(proofs.contract().id().equals(item.path("ref").asText()),MISMATCH);
      return copy.put("detail",marker);
    }
    require(id.equals("reader-"+ordinal),MISMATCH);
    var proof=proofs.transport().required("columns").required(ordinal);
    eligible(proof,reader,item.path("ref").asText());
    return copy.set("detail",proof.required("columnHash"));
  }

  static void references(JsonNode basis) {
    for (var entry:basis.path("evidence")) {
      String id=entry.path("id").asText();
      if ("file".equals(id) || MARKER.equals(id) || id.matches("reader-[0-9]{1,3}"))
        ((ObjectNode)entry).remove("detail");
    }
  }

  static void verify(JsonNode model,RowCsvReaderProofs proofs) {
    require(proofs.source().equals(model.get("source")),MISMATCH);
    var evidence=RowModel.index(model.path("evidence"),"id");
    var file=evidence.get("file");
    require(file!=null && "OBSERVED".equals(file.path("kind").asText()) && "table:0".equals(file.path("ref").asText())
        && proofs.full().get("fileHash").equals(file.get("detail")),MISMATCH);
    var marker=declared(evidence,MARKER);
    require(proofs.contract().id().equals(marker.path("ref").asText()) && hash(proofs.transport()).equals(marker.path("detail").asText()),MISMATCH);

    var keys=new HashSet<String>();
    var plan=model.path("plan");
    for (var group:plan.path("groups")) for (var field:group.path("key")) keys.add(field.asText());
    for (var node:plan.path("nodes")) for (var step:node.path("path"))
      for (var field:step.path("key")) keys.add(field.asText());
    var ordinals=new HashMap<String,Integer>();
    for (var field:proofs.source().at("/projection/header")) ordinals.put(field.asText(),ordinals.size());
    var used=new HashSet<String>();
    var receipts=new HashSet<String>();
    for (var leaf:plan.path("leaves")) {
      String field=leaf.path("field").asText();
      var reader=Reader.named(leaf.path("reader").asText());
      if (reader==null) {
        for (var ref:leaf.path("evidenceRefs"))
          require(!MARKER.equals(ref.asText()) && !ref.asText().startsWith("reader-"),BINDING);
        continue;
      }
      require(proofs.contract().readers().contains(reader),BINDING);
      var target=leaf.path("target");
      require(!keys.contains(field) && !RowLocalKey.technical(leaf)
          && !"IDENTITY".equals(target.path("role").asText()),IDENTITY);
      require("INCLUDE".equals(leaf.path("action").asText()) && "FIT".equals(leaf.path("verdict").asText())
          && "PROPERTY".equals(target.path("role").asText()) && "FORWARD".equals(target.path("direction").asText())
          && !target.path("propertyIri").asText().isBlank() && ordinals.containsKey(field),BINDING);
      for (String key:List.of("constructor","transformations","nativeList","codelist","valueMapRef","transformParams"))
        require(!leaf.has(key),BINDING);
      int i=ordinals.get(field);
      String assessment="assessment-"+i, proof="reader-"+i;
      require(used.add(proof) && JSON.valueToTree(List.of("file",MARKER,assessment,proof)).equals(leaf.get("evidenceRefs")),BINDING);
      var receipt=declared(evidence,assessment);
      require(receipts.add(receipt.path("ref").asText()) && receipt.path("detail").asText().matches("sha256:[0-9a-f]{64}"),BINDING);
      var range=declared(evidence,proof);
      var column=proofs.transport().path("columns").get(i);
      require(column.get("columnHash").equals(range.get("detail")),MISMATCH);
      eligible(column,reader,range.path("ref").asText());
    }
    for (String id:evidence.keySet()) if (id.startsWith("reader-")) require(used.contains(id),BINDING);
  }

  private static JsonNode declared(Map<String,JsonNode> evidence,String id) {
    var item=evidence.get(id);
    require(item!=null && "DECLARED".equals(item.path("kind").asText())
        && item.path("ref").isTextual() && !item.path("ref").asText().isBlank(),BINDING);
    return item;
  }

  /** The reader covers the whole column, or the owner accepted its few unreadable cells: they stay empty in the data. */
  private static boolean applies(JsonNode column,JsonNode proof) {
    return proof.path("invalidCount").isInt() && (proof.path("invalidCount").intValue()==0
        || column.path("partial").booleanValue() && proof.path("validCount").intValue()>0);
  }

  /** An ambiguous date order stays eligible: the person settles it on the card. */
  static void eligible(JsonNode column,Reader reader,String range) {
    var proof=column.path(reader.name());
    require(column.path("nonNullCount").intValue()>0,BINDING);
    require(proof.path("overLimitCount").intValue()==0,LIMIT);
    require(proof.path("leadingZeroCount").intValue()==0,ZERO);
    require(reader.ranges.contains(range) && (!range.endsWith("#int") || proof.path("outsideIntCount").intValue()==0),BINDING);
    require(applies(column,proof),BINDING);
  }
}
