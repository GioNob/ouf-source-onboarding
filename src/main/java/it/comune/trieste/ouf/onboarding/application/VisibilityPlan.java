package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** The signed model stays immutable. Resolve dependent properties before computing links. */
final class VisibilityPlan {
  final ObjectNode model;
  final Map<String,List<String>> fields=new TreeMap<>();
  final Map<String,Set<String>> dependencies=new TreeMap<>();
  final ObjectNode warnings=JSON.createObjectNode();
  final ObjectNode labels=JSON.createObjectNode();

  VisibilityPlan(ObjectNode model,JsonNode personal) {
    this.model=model;
    var index=RowModel.index(model.at("/plan/leaves"),"field");
    for(var leaf:index.values()) if(RowV2.openable(leaf)) {
      String iri=leaf.at("/target/propertyIri").asText(),field=leaf.required("field").asText();
      fields.computeIfAbsent(iri,k->new ArrayList<>()).add(field);
      if(personal!=null && personal.has(field)) warnings.set(field,personal.get(field));
      var needs=dependencies.computeIfAbsent(iri,k->new TreeSet<>());
      for(var part:leaf.path("dependsOn")) needs.add(property(index.get(part.asText())));
      for(var part:leaf.at("/constructor/inputs")) needs.add(property(index.get(part.path("fieldName").asText())));
    }
    var paths=RowCsvPractice.routes(model);
    for(var leaf:index.values()) if(RowV2.openable(leaf))
      for(String link:paths.getOrDefault(leaf.at("/target/node").asText(),List.of()))
        labels.withArray(link).add(leaf.required("field").asText());
  }

  private static String property(JsonNode leaf) {
    return leaf!=null && RowV2.openable(leaf)?leaf.at("/target/propertyIri").asText():"";
  }

  // The journal counts properties. A shared property cannot attest one column position.
  static Optional<List<Integer>> publicOrdinals(JsonNode model,Set<String> columns) {
    var leaves=model.at("/plan/leaves");
    if(!leaves.isArray() || leaves.isEmpty() || leaves.size()>ManagedFileLimits.MAX_COLUMNS) return Optional.empty();
    var remaining=new HashSet<>(columns);
    var positions=new ArrayList<Integer>();
    var names=new HashSet<String>();
    int index=0;
    for(var leaf:leaves) {
      String field=leaf.path("field").textValue();
      if(field==null || field.isBlank() || field.chars().anyMatch(Character::isISOControl) || !names.add(field)
          || !Set.of("INCLUDE","EXCLUDE").contains(leaf.path("action").asText()))
        return Optional.empty();
      String iri=leaf.at("/target/propertyIri").textValue();
      if(iri!=null && columns.contains(iri) && RowV2.openable(leaf)) {
        if(!remaining.remove(iri)) return Optional.empty();
        positions.add(index);
      }
      index++;
    }
    return remaining.isEmpty()?Optional.of(positions):Optional.empty();
  }

  static ObjectNode projected(ObjectNode model,Collection<String> columns) {
    var copy=model.deepCopy();
    for(var leaf:copy.at("/plan/leaves")) if(RowV2.openable(leaf))
      ((ObjectNode)leaf).put("dataAccessLabel",columns.contains(leaf.at("/target/propertyIri").asText())?"OPEN":"RESTRICTED");
    return copy;
  }

  ObjectNode target(Collection<String> wanted) {
    var columns=new TreeSet<>(wanted);
    require(fields.keySet().containsAll(columns),INVALID);
    while(columns.removeIf(iri->!columns.containsAll(dependencies.get(iri)))) { /* fixed point */ }
    var links=new TreeSet<String>();
    RowCsvLinks.labels(projected(model,columns),true).forEach((iri,label)->{
      if("OPEN".equals(label)) links.add(iri);
    });
    return open(columns,links);
  }

  ObjectNode description() {
    var out=JSON.createObjectNode();
    out.set("fields",JSON.valueToTree(fields));
    out.set("dependencies",JSON.valueToTree(dependencies));
    out.set("warnings",warnings);
    out.set("links",labels);
    return out;
  }
}
