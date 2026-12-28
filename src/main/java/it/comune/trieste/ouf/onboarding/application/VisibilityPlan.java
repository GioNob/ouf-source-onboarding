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

  // The journal counts properties. All occurrences of a property share its access label.
  static Optional<List<Integer>> publicOrdinals(JsonNode model,Set<String> columns) {
    var leaves=model.at("/plan/leaves");
    if(!leaves.isArray() || leaves.isEmpty() || leaves.size()>ManagedFileLimits.MAX_COLUMNS) return Optional.empty();
    var remaining=new HashSet<>(columns);
    var names=new LinkedHashMap<String,Boolean>();
    for(var leaf:leaves) {
      String field=leaf.path("field").textValue();
      if(field==null || field.isBlank() || field.chars().anyMatch(Character::isISOControl) || names.containsKey(field)
          || !Set.of("INCLUDE","EXCLUDE").contains(leaf.path("action").asText()))
        return Optional.empty();
      String iri=leaf.at("/target/propertyIri").textValue();
      boolean open=iri!=null && columns.contains(iri) && RowV2.openable(leaf);
      if(open) remaining.remove(iri);
      names.put(field,open);
    }
    if(!remaining.isEmpty()) return Optional.empty();
    // Choices use the header's order, even if the plan lists the leaves in another order.
    var header=model.at("/source/projection/header");
    var positions=new ArrayList<Integer>();
    var order=header.isMissingNode()?JSON.valueToTree(names.keySet()):header;
    if(!order.isArray() || order.size()!=names.size()) return Optional.empty();
    for(int i=0;i<order.size();i++) {
      var open=names.remove(order.get(i).textValue());
      if(open==null) return Optional.empty();
      if(open) positions.add(i);
    }
    return Optional.of(positions);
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
