package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.function.Function;

/** Compare active revisions, including paths and vocabularies absent from the provisional plan. */
final class CsvMeaningCatalog {
  private CsvMeaningCatalog() {}

  private static Set<String> references(JsonNode option) {
    var ids=new TreeSet<String>();
    for (var node:option.required("nodes")) for (var step:node.required("path")) {
      ids.add(step.required("propertyIri").asText());
      ids.add(step.required("classIri").asText());
    }
    var leaf=option.required("leaf");
    if (!RowLocalKey.technical(leaf) && !RowV2.LIST_IDENTIFIER.equals(leaf.at("/target/propertyIri").asText()))
      ids.add(leaf.requiredAt("/target/propertyIri").asText());
    var vocabulary=leaf.path("codelist");
    if (vocabulary.isObject()) ids.add(vocabulary.at("/target/schemeIri").asText(vocabulary.path("schemeIri").asText()));
    return ids;
  }

  static ObjectNode capture(JsonNode offers,RowSemantic.Release release,Function<ObjectNode,ObjectNode> resolve) {
    var ids=new TreeSet<String>();
    ids.add(offers.required("rowClassRef").asText());
    for (var column:offers.get("columns")) for (var option:column.get("options")) ids.addAll(references(option));
    var active=lookup(List.copyOf(ids),release,resolve);
    require(active.size()==ids.size(),RowCsvMeanings.INVALID);
    return active;
  }

  static ObjectNode refresh(JsonNode offers,JsonNode original,RowSemantic.Release release,
                            Function<ObjectNode,ObjectNode> resolve) {
    var ids=new TreeSet<String>();
    for (var col:offers.get("columns")) for (var option:col.get("options")) ids.addAll(references(option));
    ids.add(offers.required("rowClassRef").asText());
    var current=lookup(List.copyOf(ids),release,resolve);
    ids.removeIf(id->original.hasNonNull(id) && original.get(id).equals(current.get(id)));
    var updated=offers.<ObjectNode>deepCopy();
    boolean recordChanged=ids.contains(offers.get("rowClassRef").asText());
    for (var column:updated.withArray("columns")) {
      var options=((ObjectNode)column).withArray("options");
      int before=options.size();
      options.removeIf(option->recordChanged || !Collections.disjoint(references(option),ids));
      if (before!=options.size()) {
        ((ObjectNode)column).put("catalogChanged",true);
        if (options.isEmpty()) ((ObjectNode)column).put("state","EMPTY");
      }
    }
    return updated;
  }

  private static ObjectNode lookup(List<String> ids,RowSemantic.Release release,Function<ObjectNode,ObjectNode> resolve) {
    var result=JSON.createObjectNode();
    for (int i=0;i<ids.size();i+=512)
      collect(ids.subList(i,Math.min(i+512,ids.size())),release,resolve,result);
    return result;
  }

  private static void collect(List<String> ids,RowSemantic.Release release,Function<ObjectNode,ObjectNode> resolve,
                              ObjectNode result) {
    var request=JSON.createObjectNode();
    request.set("catalog",release.catalog());
    request.set("generation",release.generation());
    request.set("terms",JSON.valueToTree(ids));
    var reply=resolve.apply(request);
    // Only the explicit missing-term response authorizes narrowing the batch. Never
    // interpret an outage, a truncated list or a different release as a removal.
    if (reply!=null && reply.size()==1 && RowSemantic.TERM_NOT_IN_RELEASE.equals(reply.path("code").textValue())) {
      if (ids.size()==1) return;
      int middle=ids.size()/2;
      collect(ids.subList(0,middle),release,resolve,result);
      collect(ids.subList(middle,ids.size()),release,resolve,result);
      return;
    }
    require(reply!=null && reply.size()==3 && release.catalog().equals(reply.get("catalog"))
        && release.generation().equals(reply.get("generation")) && reply.path("terms").isArray()
        && reply.get("terms").size()==ids.size(),"ROW_TERMS_RELEASE");
    int i=0;
    for (var term:reply.get("terms")) {
      var id=ids.get(i++);
      String revision=term.path("revisionId").asText();
      String type=term.path("artifactType").asText();
      require(term.size()==5 && id.equals(term.path("semanticId").textValue())
          && release.catalog().get("publicationSetId").equals(term.get("publicationSetId"))
          && term.path("semanticVersion").isTextual() && !term.get("semanticVersion").asText().isBlank()
          && Set.of("CLASS","PROPERTY","RELATIONSHIP","VOCABULARY","VALUE_MAP","CONCEPT").contains(type)
          && revision.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),"ROW_TERM");
      result.put(id,type+":"+revision);
    }
  }
}
