package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvReaderProofs.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Verify local facts. Semantic owns the opaque assessment binding and must attest this exact basis. */
final class RowCsvReaderBinding {
  private static final String XSD="http://www.w3.org/2001/XMLSchema#";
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
    for (var item:model.path("evidence"))
      if (MARKER.equals(item.path("id").asText()) && CONTRACT.equals(item.path("ref").asText())) return true;
    return false;
  }

  static void verify(JsonNode model,RowCsvReaderProofs proofs) {
    require(proofs.source().equals(model.get("source")),MISMATCH);
    var evidence=RowModel.index(model.path("evidence"),"id");
    var file=evidence.get("file");
    require(file!=null && "OBSERVED".equals(file.path("kind").asText()) && "table:0".equals(file.path("ref").asText())
        && proofs.full().get("fileHash").equals(file.get("detail")),MISMATCH);
    var marker=declared(evidence,MARKER);
    require(CONTRACT.equals(marker.path("ref").asText()) && hash(proofs.transport()).equals(marker.path("detail").asText()),MISMATCH);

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
      String reader=leaf.path("reader").asText(), field=leaf.path("field").asText();
      if (!INTEGER.equals(reader) && !DATE.equals(reader)) {
        for (var ref:leaf.path("evidenceRefs"))
          require(!MARKER.equals(ref.asText()) && !ref.asText().startsWith("reader-"),BINDING);
        continue;
      }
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

  static void eligible(JsonNode column,String reader,String range) {
    var integer=column.path(INTEGER);
    require(column.path("nonNullCount").intValue()>0,BINDING);
    if (INTEGER.equals(reader)) {
      require(integer.path("overLimitCount").intValue()==0,LIMIT);
      require(integer.path("leadingZeroCount").intValue()==0,ZERO);
      require((XSD+"integer").equals(range) || (XSD+"int").equals(range)
          && integer.path("outsideIntCount").intValue()==0,BINDING);
    } else require(DATE.equals(reader) && (XSD+"date").equals(range),BINDING);
    require(column.path(reader).path("invalidCount").intValue()==0,BINDING);
  }
}
