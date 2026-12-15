package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Project only selected terms, never proposed alternatives, into the existing THS mapping. */
public final class RowCsvTerms {
  private final SortedMap<String,String> kinds=new TreeMap<>();
  private final JsonNode pin;

  public RowCsvTerms(JsonNode model,JsonNode pin) {
    this(model,pin,false);
  }

  RowCsvTerms(JsonNode model,JsonNode pin,boolean enabled) {
    this.pin=pin;
    if (enabled && RowLocalKey.present(model)) RowLocalKey.plan(model);
    require(pin.required("catalog").equals(model.get("catalog")) && pin.path("generation").isTextual(),"ROW_RELEASE");
    var plan=model.required("plan");
    if (RowV2.columnPolicy(model))
      require(RowV2.DATASET.equals(plan.at("/roots/dataset").textValue()),"ROW_DATASET");
    // Only the governed practice pin identifies a dynamic CSV.
    if (RowV2.fixedCsvDataset(model) && !pin.path("practiceRef").asText("").isBlank()) {
      add(plan.at("/roots/record"),"CLASS");
    } else for (var root:plan.required("roots")) add(root,"CLASS");
    for (var group:plan.required("groups"))
      if ("INCLUDE".equals(group.path("action").asText())) add(group.required("classIri"),"CLASS");
    for (var node:plan.required("nodes")) for (var step:node.required("path")) {
      add(step.required("propertyIri"),"LINK");
      add(step.required("classIri"),"CLASS");
    }
    for (var leaf:plan.required("leaves")) if ("INCLUDE".equals(leaf.path("action").asText())
        && !(enabled && RowLocalKey.technical(leaf)))
      add(leaf.at("/target/propertyIri"),"PROPERTY");
    require(!kinds.isEmpty() && kinds.size()<=512,"ROW_TERMS_LIMIT");
  }

  private void add(JsonNode iri,String kind) {
    require(iri.isTextual() && !iri.asText().isBlank(),"ROW_TERM");
    var previous=kinds.putIfAbsent(iri.textValue(),kind);
    // An IRI also used as a terminal must satisfy the stricter terminal role.
    if ("LINK".equals(previous) && "PROPERTY".equals(kind)) kinds.put(iri.textValue(),kind);
    else require(previous==null || previous.equals(kind),"ROW_TERM_KIND");
  }

  public ObjectNode request() {
    var out=JSON.createObjectNode();
    out.set("catalog",pin.get("catalog"));
    out.set("generation",pin.get("generation"));
    out.set("terms",JSON.valueToTree(kinds.keySet()));
    return out;
  }

  public ObjectNode configuration(ObjectNode reply) {
    require(reply!=null && reply.size()==3 && pin.get("catalog").equals(reply.get("catalog"))
        && pin.get("generation").equals(reply.get("generation")) && reply.path("terms").isArray()
        && reply.get("terms").size()==kinds.size(),"ROW_TERMS_RELEASE");
    var config=JSON.createObjectNode();
    var mapping=config.putObject("semanticMapping");
    var classes=mapping.putArray("targetClasses");
    var properties=mapping.putArray("propertyMappings");
    var revisions=new HashSet<String>();
    int index=0;
    for (var entry:kinds.entrySet()) {
      var term=reply.get("terms").get(index++);
      String revision=term.path("revisionId").textValue();
      String type=term.path("artifactType").asText("");
      boolean link="LINK".equals(entry.getValue());
      require(term.isObject() && term.size()==5 && entry.getKey().equals(term.path("semanticId").textValue())
          && (link ? Set.of("PROPERTY","RELATIONSHIP").contains(type) : entry.getValue().equals(type))
          && pin.at("/catalog/publicationSetId").equals(term.get("publicationSetId"))
          && term.path("semanticVersion").isTextual() && !term.get("semanticVersion").asText().isBlank()
          && revision!=null && revision.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
          && revisions.add(revision),"ROW_TERM");
      if ("CLASS".equals(entry.getValue())) classes.addObject().put("classIri",entry.getKey());
      else {
        var mappingEntry=properties.addObject().put("targetPropertyIri",entry.getKey());
        if (link) mappingEntry.put("intermediateType",type);
      }
    }
    config.set("semanticReferenceBindings",reply.get("terms"));
    return config;
  }
}
