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
        && !(enabled && RowLocalKey.technical(leaf))) {
      if (RowV2.is(model) && "CSV".equals(model.at("/source/mode").asText())
          && "LIST".equals(leaf.at("/nativeList/kind").asText())
          && RowV2.LIST_IDENTIFIER.equals(leaf.at("/target/propertyIri").asText())) continue;
      add(leaf.at("/target/propertyIri"),"PROPERTY");
    }
    for (var map:plan.path("valueMaps")) {
      String id=mapId(model,map);
      // An index is not a published artifact. Its verified rule pins it, whatever its size.
      if (indexed(map)) {
        RowSchema.Codes.MODEL.part("valueMap",map);
        require(hash(map.required("definition")).substring(7).equals(map.path("definitionSha256").asText()),"MAP_DIGEST");
        continue;
      }
      add(JSON.getNodeFactory().textNode(id),"VALUE_MAP");
      for (var item:map.at("/definition/entries")) add(item.required("concept"),"CONCEPT");
    }
    require(!kinds.isEmpty() && kinds.size()<=512,"ROW_TERMS_LIMIT");
  }

  private static boolean indexed(JsonNode map) {
    return "INDEX_REF".equals(map.at("/definition/kind").asText());
  }

  private static String mapId(JsonNode model,JsonNode map) {
    String ref=map.required("valueMapRef").asText(), suffix="@"+model.at("/catalog/publicationSetId").asText();
    require(ref.endsWith(suffix) && ref.length()>suffix.length(),"MAP_PIN");
    return ref.substring(0,ref.length()-suffix.length());
  }

  // Embed only the approved definition. UDP resolves every concept in the same publication set.
  static void bindValueMaps(JsonNode model,JsonNode terms) {
    var maps=model.at("/plan/valueMaps");
    if(maps.isEmpty()) return;
    var bindings=RowModel.index(terms,"semanticId");
    var set=model.at("/catalog/publicationSetId");
    for(var map:maps) {
      var binding=(ObjectNode)bindings.get(mapId(model,map));
      // The exchange contract admits an index with or without an embedded binding.
      if (binding==null && indexed(map)) continue;
      require(binding!=null && "VALUE_MAP".equals(binding.path("artifactType").asText())
          && map.required("revisionId").equals(binding.get("revisionId")) && set.equals(binding.get("publicationSetId")),"MAP_PIN");
      for(var entry:map.at("/definition/entries")) {
        var concept=bindings.get(entry.required("concept").asText());
        require(concept!=null && "CONCEPT".equals(concept.path("artifactType").asText())
            && set.equals(concept.get("publicationSetId")),"MAP_PIN");
      }
      binding.setAll((ObjectNode)map);
    }
  }

  private void add(JsonNode iri,String kind) {
    require(iri.isTextual() && !iri.asText().isBlank(),"ROW_TERM");
    var previous=kinds.putIfAbsent(iri.textValue(),kind);
    // An IRI also used as a terminal must satisfy the stricter terminal role.
    if ("LINK".equals(previous) && "PROPERTY".equals(kind)) kinds.put(iri.textValue(),kind);
    else require(previous==null || previous.equals(kind),"ROW_TERM_KIND");
  }

  public ObjectNode request() {
    return request(pin.get("catalog"),pin.get("generation"));
  }

  ObjectNode request(JsonNode catalog,JsonNode generation) {
    var out=JSON.createObjectNode();
    out.set("catalog",catalog);
    out.set("generation",generation);
    out.set("terms",JSON.valueToTree(kinds.keySet()));
    return out;
  }

  public ObjectNode configuration(ObjectNode reply) {
    checkRelease(reply,pin.get("catalog"),pin.get("generation"));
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
      else if (link || "PROPERTY".equals(type)) {
        var mappingEntry=properties.addObject().put("targetPropertyIri",entry.getKey());
        if (link) mappingEntry.put("intermediateType",type);
      }
    }
    config.set("semanticReferenceBindings",reply.get("terms"));
    return config;
  }

  private void checkRelease(ObjectNode reply,JsonNode catalog,JsonNode generation) {
    require(reply!=null && reply.size()==3 && catalog.equals(reply.get("catalog"))
        && generation.equals(reply.get("generation")) && reply.path("terms").isArray()
        && reply.get("terms").size()==kinds.size(),"ROW_TERMS_RELEASE");
  }

  boolean sameBindings(ObjectNode frozen,ObjectNode reply,JsonNode catalog,JsonNode generation) {
    if (reply!=null && reply.size()==1 && RowSemantic.TERM_NOT_IN_RELEASE.equals(reply.path("code").textValue())) return false;
    checkRelease(reply,catalog,generation);
    var before=frozen.path("semanticReferenceBindings");
    if (!before.isArray() || before.size()!=kinds.size()) return false;
    var originalSet=pin.at("/catalog/publicationSetId").textValue();
    int index=0;
    for (String iri:kinds.keySet()) {
      var term=reply.get("terms").get(index);
      require(term instanceof ObjectNode && term.size()==5 && iri.equals(term.path("semanticId").textValue())
          && catalog.get("publicationSetId").equals(term.get("publicationSetId"))
          && term.path("revisionId").asText().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
          && term.path("semanticVersion").isTextual() && !term.path("semanticVersion").asText().isBlank()
          && Set.of("CLASS","PROPERTY","RELATIONSHIP","VALUE_MAP","CONCEPT").contains(term.path("artifactType").asText()),
          "ROW_TERM");
      if (!before.get(index++).equals(term.<ObjectNode>deepCopy().put("publicationSetId",originalSet))) return false;
    }
    return true;
  }
}
