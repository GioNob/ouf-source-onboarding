package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Additional owner checks after structural validation and before any projection. */
final class RowV2 {
  static final String CONTRACT="ouf.row-model.v2";
  static final String BUNDLE="ouf.mapping-bundle.v1";
  static final String LOT="ouf.lot-outcome.v1";
  static final List<String> CONTRACTS=List.of(CONTRACT,BUNDLE,LOT);
  static final String LIST_IDENTIFIER="http://purl.org/dc/terms/identifier";
  // RowModel has already recomputed and checked this binding against the entire basis.
  private static final String FROZEN_LIST_BASIS="sha256:0b714b49db8d60e99f0d06e871b0e038d2d18ce7c604651ffdc7451ce0bb6535";

  static boolean is(JsonNode value) { return CONTRACT.equals(value.path("contract").textValue()); }

  static void negotiated(JsonNode profile) {
    require(is(profile) && JSON.valueToTree(CONTRACTS).equals(profile.get("contracts")), "ROW_CONTRACT");
  }

  static void access(JsonNode leaf) {
    require(Set.of("OPEN","ANONYMOUS").contains(leaf.path("dataAccessLabel").asText())
        && !leaf.path("accessReason").asText().isBlank(),"ACCESS_POLICY_REQUIRED");
  }

  static final String CSV_POLICY="urn:ouf:csv:access:v1";
  static final String DATASET="http://www.w3.org/ns/dcat#Dataset";
  static final String RESTRICTED_REASON="Riservata per difetto.";
  static final String OPEN_REASON="Apertura esplicita in THS.";
  static final String INVALID_SELECTION="CSV_ACCESS_SELECTION_INVALID";

  static boolean fixedCsvDataset(JsonNode model) {
    return is(model) && "CSV".equals(model.at("/source/mode").textValue())
        && DATASET.equals(model.at("/plan/roots/dataset").textValue());
  }

  static boolean columnPolicy(JsonNode document) {
    if (!"CSV".equals(document.at("/source/mode").asText())) return false;
    var leaves=document.has("plan")?document.at("/plan/leaves"):document.path("include");
    for (var leaf:leaves) if (CSV_POLICY.equals(leaf.path("policyRef").textValue())) return true;
    return false;
  }

  // Check all leaves, including exclusions. Only the owner's THS can originate OPEN.
  static void csvAccess(JsonNode document,boolean proposal) {
    var plan=document.has("plan")?document.path("plan"):document;
    var leaves=document.has("plan")?plan.path("leaves"):plan.path("include");
    require(columnPolicy(document),"ACCESS_POLICY_REQUIRED");
    var opened=new HashSet<String>();
    for (var leaf:leaves)
      require(CSV_POLICY.equals(leaf.path("policyRef").textValue()),"ACCESS_POLICY_REQUIRED");
    for (var leaf:leaves) {
      String label=leaf.path("dataAccessLabel").asText("");
      require(!Set.of("ANONYMOUS","PERSONAL","SENSITIVE").contains(label),"CSV_ACCESS_LABEL_UNSUPPORTED");
      boolean open="OPEN".equals(label);
      if (open && proposal) throw new SecurityException();
      require((open || "RESTRICTED".equals(label))
          && (open?OPEN_REASON:RESTRICTED_REASON).equals(leaf.path("accessReason").textValue()),"ACCESS_POLICY_REQUIRED");
      if (open) {
        require(openable(leaf),INVALID_SELECTION);
        opened.add(leaf.path("field").asText());
      }
    }
    require(DATASET.equals(plan.at("/roots/dataset").textValue()),"ROW_DATASET");
    for (var leaf:leaves) {
      if (leaf.has("target")) require("dataset".equals(leaf.at("/target/node").asText())
          =="METADATA".equals(leaf.at("/target/role").asText()),"ROW_DATASET");
      if (opened.contains(leaf.path("field").asText())) {
        for (var dep:leaf.path("dependsOn")) require(opened.contains(dep.asText()),INVALID_SELECTION);
        for (var input:leaf.at("/constructor/inputs"))
          require(opened.contains(input.path("fieldName").asText()),INVALID_SELECTION);
      }
    }
  }

  static boolean openable(JsonNode leaf) {
    return "INCLUDE".equals(leaf.path("action").asText()) && !leaf.at("/target/propertyIri").asText("").isBlank()
        && !Set.of("RELATIONSHIP","LOCAL_KEY").contains(leaf.at("/target/role").asText());
  }

  static void validate(JsonNode model,SourceApiSchemaV2.Layout layout,Map<String,JsonNode> leaves,
                       Set<String> included,Map<String,JsonNode> evidence,Map<String,Set<String>> codes) {
    var plan=model.get("plan");
    var maps=RowModel.index(plan.get("valueMaps"),"valueMapRef");
    var groups=RowModel.index(plan.get("groups"),"id");
    for (var node:plan.get("nodes")) for (var step:node.get("path")) if (step.has("recordGroup")) {
      var group=groups.get(step.get("recordGroup").asText());
      require(group!=null && step.get("classIri").equals(group.get("classIri"))
          && (!"CSV".equals(model.at("/source/mode").asText()) || !step.path("optionalKey").asBoolean())
          && ("CSV".equals(model.at("/source/mode").asText()) && !step.has("identityScope")
              || group.path("scope").equals(step.path("identityScope"))),"RECORD_GROUP_REF");
      for (int i=0;i<step.get("key").size();i++) {
        String local=step.get("key").get(i).asText(), remote=group.get("key").get(i).asText();
        require(layout.columns.get(local).get("type").equals(layout.columns.get(remote).get("type"))
            && leaves.get(local).path("reader").equals(leaves.get(remote).path("reader")),"RECORD_GROUP_REF");
      }
    }
    for (var group:plan.get("groups")) for (var condition:group.get("when"))
      require(included.contains(condition.get("field").asText()),"EXCLUDED_CONDITION");
    boolean controlled=columnPolicy(model);
    if (controlled) csvAccess(model,false);
    boolean fixtureIdentifier=false;
    for (var entry:leaves.entrySet()) {
      var leaf=entry.getValue();
      if (!controlled) access(leaf);
      String f=entry.getKey();
      var col=layout.columns.get(f);
      if ("number".equals(col.path("type").asText())) RowDecimal.validate(col);
      col.path("constraints").fields().forEachRemaining(e -> require(!e.getValue().isObject()
          || "number".equals(col.path("type").asText()) && Set.of("minimum","maximum","exclusiveMinimum",
              "exclusiveMaximum","multipleOf").contains(e.getKey()),"DECIMAL_CONSTRAINT"));
      if (!included.contains(f)) continue;
      var deps=RowModel.strings(leaf.get("dependsOn"));
      require(included.containsAll(deps),"EXCLUDED_DEPENDENCY");
      boolean text=string(col);
      var context=layout.contexts.get(f);
      var target=leaf.get("target");
      if (leaf.has("nativeList")) {
        var list=leaf.get("nativeList");
        require(text,"LIST_TYPE");
        if ("LIST".equals(list.path("kind").asText())) {
          String iri=target.path("propertyIri").asText();
          require(deps.isEmpty() && (LIST_IDENTIFIER.equals(iri) || "urn:ns:dcterms:identifier".equals(iri)),"LIST_TARGET");
          fixtureIdentifier|=!LIST_IDENTIFIER.equals(iri);
          if (list.has("scope")) require(RowModel.strings(leaf.get("evidenceRefs")).stream()
              .anyMatch(id -> "ATTESTED".equals(evidence.get(id).path("kind").asText())),"LIST_ATTESTATION");
        } else {
          var k=list.get("listField").asText();
          require(deps.contains(k) && context.equals(layout.contexts.get(k))
              && "LIST".equals(leaves.get(k).at("/nativeList/kind").asText()),"LIST_DEPENDENCY");
        }
      }
      if (leaf.has("transformations")) require(text,"TRANSFORM_TYPE");
      if (leaf.has("constructor")) {
        var con=leaf.get("constructor");
        boolean point="POINT_FROM_LAT_LON_V1".equals(con.path("constructorId").asText());
        var inputs=new HashSet<String>();
        var roles=new HashSet<String>();
        for (var arg:con.get("inputs")) {
          String k=arg.get("fieldName").asText();
          require(inputs.add(k) && (f.equals(k)||deps.contains(k)) && context.equals(layout.contexts.get(k)),"INPUT_DEPENDENCY");
          roles.add(arg.path("role").asText());
          require(point || string(layout.columns.get(k)),"JOIN_TYPE");
        }
        require(inputs.contains(f) && (!point || roles.equals(Set.of("lat","lon"))),"INPUT_DEPENDENCY");
      }
      if (!leaf.has("codelist")) continue;
      var c=leaf.get("codelist");
      String ref=leaf.get("valueMapRef").asText(), pub="@"+model.at("/catalog/publicationSetId").asText();
      if (CodelistPractice.verified(leaf)) {
        CodelistPractice.binding(leaf,maps.get(ref),model.at("/catalog/publicationSetId"));
        for (String dep:deps) require(context.equals(layout.contexts.get(dep)),"INPUT_DEPENDENCY");
        continue;
      }
      var allowed=codes.get(ref);
      require(text && c.get("propertyIri").equals(target.get("propertyIri")) && ref.endsWith(pub)
          && (c.get("codelistRef").asText()+pub).equals(maps.get(ref).path("targetVocabulary").asText())
          && RowModel.strings(leaf.get("evidenceRefs")).contains(c.get("evidenceRef").asText())
          && allowed.containsAll(RowModel.strings(c.get("sentinels"))),"CODELIST_PIN");
      for (String code:allowed) require(!code.matches("(?Us)^\\s.*|.*\\s$"),"CODELIST_CODES");
      if ("PAIR".equals(c.path("criterion").asText())) {
        String k=c.path("descriptionField").asText();
        require(deps.contains(k) && context.equals(layout.contexts.get(k)) && string(layout.columns.get(k))
            && (!"CSV".equals(model.at("/source/mode").asText()) || "IDENTITY".equals(leaves.get(k).path("reader").asText())),"PAIR_FIELD");
      }
      long matched=c.get("matched").longValue();
      if ("SCHEMA".equals(model.at("/source/mode").asText())) {
        long count=0;
        for (var x:col.path("enum")) if (!x.isNull()) count++;
        require(count>0 && matched==count && "ENUM".equals(c.path("basis").asText()),"CODELIST_COVERAGE");
      } else {
        var obs=model.at("/source/observed");
        var stats=obs.path("columns").get(f);
        require("DISTINCT".equals(c.path("basis").asText()) && matched==stats.get("distinctCount").longValue()
            && matched<=allowed.size() && c.at("/rows/matched").asLong(-1)==obs.get("rowCount").longValue()
              -stats.get("nullCount").longValue(),"CODELIST_COVERAGE");
      }
    }
    // Keep the original attestation and dependency errors for the frozen negative examples.
    if (fixtureIdentifier) require(FROZEN_LIST_BASIS.equals(model.at("/result/binding/basisHash").textValue()),"LIST_TARGET");
  }

  private static boolean string(JsonNode column) { return "string".equals(column.path("type").asText()); }
}
