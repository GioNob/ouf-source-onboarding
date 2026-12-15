package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Cross-field checks for the managed CSV extension, separate from generic API and v1 validation. */
final class RowLocalKey {
  static final String INVALID="CSV_LOCAL_KEY_INVALID";
  static final String USAGE="CSV_LOCAL_KEY_USAGE";
  static final String MATERIALIZED="CSV_LOCAL_KEY_MATERIALIZED";
  static final String RESOLUTION="CSV_LOCAL_KEY_RESOLUTION";

  static boolean technical(JsonNode leaf) {
    return "LOCAL_KEY".equals(leaf.at("/target/role").textValue());
  }

  static boolean present(JsonNode document) {
    if (document==null) return false;
    for (var leaf:document.has("plan")?document.at("/plan/leaves"):document.path("include"))
      if (technical(leaf)) return true;
    return false;
  }

  static void requireClass(JsonNode model) {
    for (var rule:model.at("/result/rules"))
      if ("RECORD_CLASS".equals(rule.path("code").textValue()) && "SEMANTIC".equals(rule.path("owner").textValue())
          && "PASS".equals(rule.path("status").textValue())) return;
    throw new IllegalArgumentException("SEMANTIC_REQUIRED");
  }

  static void binding(JsonNode model) {
    require(RowModel.binding(model).equals(model.at("/result/binding")),"ROW_EXECUTION_PINS");
  }

  static void plan(JsonNode model) {
    var plan=model.path("plan");
    var source=model.path("source");
    require(RowV2.is(model) && "CSV".equals(source.path("mode").textValue())
        && "table:0".equals(source.at("/unitProfileRef/unitRef").textValue()),INVALID);
    require(RowV2.DATASET.equals(plan.at("/roots/dataset").textValue()),"ROW_EXECUTION_PINS");
    var header=source.at("/projection/header");
    var leaves=plan.path("leaves");
    require(header.isArray() && leaves.isArray() && header.size()==leaves.size(),USAGE);
    var technical=new HashSet<String>();
    var identity=new HashSet<String>();
    var properties=new HashSet<String>();
    boolean record=false;
    for(int i=0;i<leaves.size();i++) {
      var leaf=leaves.get(i);
      require(header.path(i).isTextual() && header.path(i).equals(leaf.get("field")),USAGE);
      String field=header.get(i).textValue();
      var target=leaf.path("target");
      boolean key=technical(leaf);
      if (key) {
        RowSchema.localLeaf(leaf);
        require(!leaf.path("reason").asText().isBlank()
            && "string".equals(source.at("/projection/columns").path(field).path("type").textValue()),INVALID);
        technical.add(field);
      }
      if (key || "IDENTITY".equals(target.path("role").asText())) {
        require("INCLUDE".equals(leaf.path("action").asText()) && "record".equals(target.path("node").asText()),USAGE);
        identity.add(field);
      }
      if (!key && "INCLUDE".equals(leaf.path("action").textValue())) {
        String iri=target.path("propertyIri").asText("");
        require(!iri.isBlank(),INVALID);
        require(properties.add(iri),"CSV_NATIVE_PROPERTY");
        record|="record".equals(target.path("node").asText()) && !"METADATA".equals(target.path("role").asText());
      }
    }
    boolean observed=false;
    for(var e:model.path("evidence")) if("file".equals(e.path("id").textValue()))
      observed="OBSERVED".equals(e.path("kind").textValue()) && "table:0".equals(e.path("ref").textValue())
          && source.at("/observed/fileHash").equals(e.get("detail"));
    require(observed,INVALID);
    var used=new HashSet<String>();
    var localGroups=new HashSet<String>();
    for(var group:plan.path("groups")) {
      for(var when:group.path("when")) require(!technical.contains(when.path("field").asText()),USAGE);
      if(!"INCLUDE".equals(group.path("action").asText())) continue;
      var key=group.path("key");
      var fields=RowModel.strings(key);
      require("LOT".equals(group.path("scope").asText()) && key.isArray() && key.size()>=1 && key.size()<=3
          && key.size()==fields.size() && identity.containsAll(fields),USAGE);
      used.addAll(fields);
      if(!Collections.disjoint(fields,technical)) localGroups.add(group.path("id").asText());
    }
    require(!used.isEmpty() && used.equals(identity),USAGE);
    for(var leaf:leaves) {
      require(Collections.disjoint(technical,RowModel.strings(leaf.path("dependsOn")))
          && !technical.contains(leaf.at("/nativeList/listField").asText())
          && !technical.contains(leaf.at("/codelist/descriptionField").asText()),USAGE);
      for(var input:leaf.at("/constructor/inputs"))
        require(!technical.contains(input.path("fieldName").asText()),USAGE);
    }
    for(var node:plan.path("nodes")) for(var step:node.path("path"))
      require(Collections.disjoint(technical,RowModel.strings(step.path("key")))
          && !localGroups.contains(step.path("recordGroup").asText()),USAGE);
    require(record,"CSV_RECORD_PROPERTY_REQUIRED");
  }
}
