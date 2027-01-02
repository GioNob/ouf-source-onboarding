package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.require;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** The same calculation runs over the frozen plan and over the executable projection. */
final class RowCsvLinks {
  static final String FIELD="openLinksV1", INVALID="CSV_LINKS_INVALID";

  static Set<String> materialized(JsonNode model) {
    var fields=new HashSet<String>();
    for(var group:model.at("/plan/groups")) for(var key:group.path("key")) fields.add(key.asText());
    for(var node:model.at("/plan/nodes")) for(var edge:node.path("path"))
      for(var key:edge.path("key")) fields.add(key.asText());
    return fields;
  }

  static boolean confirmed(JsonNode document) {
    if (!document.has(FIELD)) return false;
    require(document.get(FIELD).isBoolean() && document.get(FIELD).booleanValue(),INVALID);
    return true;
  }

  static boolean mappingChoice(JsonNode mapping) {
    if (!confirmed(mapping)) return false;
    require("CSV".equals(mapping.at("/source/mode").textValue()),INVALID);
    return true;
  }

  static boolean paired(JsonNode mapping,JsonNode ths,JsonNode model) {
    boolean links=mappingChoice(mapping);
    require(links==confirmed(ths) && (!links || "CSV".equals(model.at("/source/mode").textValue())),INVALID);
    return links;
  }

  static void verify(JsonNode mapping,JsonNode evidence) {
    var ths=evidence.path("thsApproval");
    require(ths.isObject(),"ROW_INTEGRITY");
    if (!paired(mapping,ths,evidence.path("model"))) return;
    RowSchema.csvBundle(mapping,RowLocalKey.present(mapping));
    var nativeDecision=evidence.required("nativeDecision");
    for (String key:List.of("onboardingVersionId","configRevision","configurationHash"))
      require(mapping.required(key).equals(evidence.get(key))
          && mapping.get(key).equals(nativeDecision.get(key)),INVALID);
    require(ths.size()==5 && "THS".equals(ths.path("channel").textValue())
        && "APPROVE".equals(nativeDecision.path("decision").textValue())
        && ("ths:row-model:"+ths.path("decisionId").asText()).equals(ths.path("receiptRef").textValue())
        && mapping.required("configurationHash").equals(ths.get("configurationHash"))
        && mapping.at("/model/revision").equals(evidence.at("/model/revision"))
        && mapping.at("/model/binding").equals(evidence.at("/model/result/binding"))
        && ths.required("decisionId").equals(nativeDecision.get("decisionId"))
        && mapping.at("/model/approval/receiptRef").equals(ths.get("receiptRef"))
        && labels(mapping,true).equals(labels(evidence.required("model"),true)),INVALID);
  }

  record Choice(Set<String> fields,Set<String> missing,boolean local) {}
  private record Path(Set<String> fields,Set<String> required,Set<String> relations) {}
  private final Map<String,JsonNode> included=new LinkedHashMap<>();
  private final Map<String,Path> paths=new LinkedHashMap<>();
  private final Map<String,Set<String>> requirements=new LinkedHashMap<>();
  private final Set<String> open=new HashSet<>();
  private final boolean validKey, missingRowProperty;

  private RowCsvLinks(JsonNode document) {
    require(RowV2.columnPolicy(document),INVALID);
    var plan=document.has("plan")?document.get("plan"):document;
    var nodes=RowModel.index(plan.required("nodes"),"id");
    for (var leaf:plan.required(document.has("plan")?"leaves":"include")) {
      if (!"INCLUDE".equals(leaf.path("action").asText())) continue;
      String field=leaf.required("field").asText();
      require(included.put(field,leaf)==null,INVALID);
      if (RowV2.openable(leaf) && "OPEN".equals(leaf.path("dataAccessLabel").asText())) open.add(field);
      String id=leaf.at("/target/node").asText();
      if (nodes.containsKey(id)) paths.computeIfAbsent(id,k->new Path(
          new LinkedHashSet<>(),new LinkedHashSet<>(),new LinkedHashSet<>())).fields.add(field);
    }
    // The columns that tell the rows apart may stay reserved, and are never shown: a public description of the row is enough.
    var keys=new HashMap<String,Set<String>>();
    // Without such columns in any group ouf itself tells the rows apart.
    boolean keyed=false, keyless=false, incomplete=false;
    for (var group:plan.required("groups")) if ("INCLUDE".equals(group.path("action").asText())) {
      if (group.required("key").isEmpty()) keyless=true;
      else keyed=true;
      for (var part:group.get("key")) {
        var leaf=included.get(part.asText());
        if (leaf==null) { incomplete=true; continue; }
        require("record".equals(leaf.at("/target/node").asText()),INVALID);
        keys.computeIfAbsent(group.required("id").asText(),k->new LinkedHashSet<>()).add(part.asText());
      }
    }
    validKey=keyed!=keyless && !incomplete;
    missingRowProperty=open.stream().noneMatch(field->
        "record".equals(included.get(field).at("/target/node").asText()));
    for (var entry:paths.entrySet()) {
      var path=entry.getValue();
      var seen=new HashSet<String>();
      String id=entry.getKey();
      while (!"record".equals(id)) {
        var node=nodes.get(id);
        require(node!=null && seen.add(id),INVALID);
        if (paths.containsKey(id)) path.required.addAll(paths.get(id).fields);
        for (var edge:node.required("path")) {
          path.relations.add(edge.required("propertyIri").asText());
          for (var input:edge.required("key")) path.required.add(input.asText());
          // A link to another row of the file tells the key of that row.
          if (edge.has("recordGroup")) path.required.addAll(keys.getOrDefault(edge.get("recordGroup").asText(),Set.of()));
        }
        id=node.required("parent").asText();
      }
      var queue=new ArrayDeque<>(path.required);
      while (!queue.isEmpty()) {
        var leaf=included.get(queue.remove());
        require(leaf!=null,INVALID);
        for (var dep:leaf.path("dependsOn")) if (path.required.add(dep.asText())) queue.add(dep.asText());
        for (var input:leaf.at("/constructor/inputs")) {
          String field=input.required("fieldName").asText();
          if (path.required.add(field)) queue.add(field);
        }
      }
      // Policies are indexed by IRI. Union the required inputs across all live uses.
      for (String iri:path.relations)
        requirements.computeIfAbsent(iri,k->new LinkedHashSet<>()).addAll(path.required);
    }
  }

  static Map<String,String> labels(JsonNode document,boolean confirmed) {
    var links=new RowCsvLinks(document);
    var labels=new LinkedHashMap<String,String>();
    links.requirements.forEach((iri,fields)->labels.put(iri,
        confirmed && links.validKey && !links.missingRowProperty && links.open.containsAll(fields)?"OPEN":"RESTRICTED"));
    return labels;
  }

  static List<Choice> choices(JsonNode model) {
    var links=new RowCsvLinks(model);
    var choices=new ArrayList<Choice>();
    if (!links.validKey) return choices;
    for (var path:links.paths.values()) {
      if (Collections.disjoint(path.fields,links.open)) continue;
      var missing=new LinkedHashSet<String>();
      for (String iri:path.relations) missing.addAll(links.requirements.get(iri));
      missing.removeAll(links.open);
      if (missing.stream().anyMatch(field->RowLocalKey.technical(links.included.get(field)))) continue;
      choices.add(new Choice(path.fields,missing,links.missingRowProperty));
    }
    return choices;
  }

  /** The public columns that are not read with their row, for the same reasons as the card. */
  static List<RowCsvPractice.Outside> outside(JsonNode model,boolean confirmed) {
    return outside(model,confirmed,null);
  }

  static List<RowCsvPractice.Outside> outside(JsonNode model,boolean confirmed,Set<String> current) {
    var links=new RowCsvLinks(model);
    var choices=choices(model);
    var header=new ArrayList<String>();
    model.at("/source/projection/header").forEach(field->header.add(field.asText()));
    var outside=new ArrayList<RowCsvPractice.Outside>();
    for (var entry:links.paths.entrySet()) {
      var fields=header.stream().filter(entry.getValue().fields::contains).filter(links.open::contains).toList();
      if (fields.isEmpty()) continue;
      // A column belongs to one object only.
      var choice=choices.stream().filter(c->c.fields().containsAll(fields)).findFirst().orElse(null);
      boolean reserved=choice!=null && (!choice.missing().isEmpty() || choice.local());
      if (choice!=null && !reserved && (current==null?confirmed:current.containsAll(entry.getValue().relations))) continue;
      outside.add(new RowCsvPractice.Outside(entry.getKey(),fields,
          choice==null?RowCsvPractice.Reason.UNLINKED:reserved?RowCsvPractice.Reason.RESERVED:RowCsvPractice.Reason.APPROVED,
          reserved?header.stream().filter(choice.missing()::contains).toList():List.of(),reserved && choice.local()));
    }
    return List.copyOf(outside);
  }

  /** The linked objects whose public columns are read with their row, and the rights that UDP asks to show them:
   * a point needs one more, on the object itself or on any column that leads to it. */
  static Map<String,Set<String>> readWithRow(JsonNode model,boolean confirmed) {
    return readWithRow(model,confirmed,null);
  }

  static Map<String,Set<String>> readWithRow(JsonNode model,boolean confirmed,Set<String> current) {
    var links=new RowCsvLinks(model);
    var nodes=new HashMap<String,Set<String>>();
    links.paths.forEach((id,path)->{
      if (Collections.disjoint(path.fields,links.open)) return;
      var rights=new HashSet<>(Set.of("urban.relationship.read","urban.object.read"));
      if (path.required.stream().anyMatch(field->"POINT_FROM_LAT_LON_V1".equals(
          links.included.get(field).at("/constructor/constructorId").asText()))) rights.add("urban.geometry.read");
      nodes.put(id,Set.copyOf(rights));
    });
    outside(model,confirmed,current).forEach(out->nodes.remove(out.node()));
    return Map.copyOf(nodes);
  }

  /** The columns of the file that are read together with their row: the page shows them and the approval opens them. */
  static Set<Integer> shown(JsonNode model,List<Choice> choices) {
    var fields=new HashSet<String>();
    for (var choice:choices) if (choice.missing().isEmpty() && !choice.local()) fields.addAll(choice.fields());
    var shown=new TreeSet<Integer>();
    var header=model.at("/source/projection/header");
    for (int i=0;i<header.size();i++) if (fields.contains(header.get(i).asText())) shown.add(i);
    return shown;
  }
}
