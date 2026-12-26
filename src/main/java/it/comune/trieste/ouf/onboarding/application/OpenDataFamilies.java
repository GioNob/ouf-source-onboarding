package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.function.Function;

/** An empty match is meaningful only in a complete response for the requested release. */
final class OpenDataFamilies {
  private static final String INVALID="OPEN_DATA_FAMILIES";
  final OpenDataSettings settings;
  final Map<String,Set<String>> found=new TreeMap<>();
  final Map<String,JsonNode> nodes;
  final String root;
  final String generation;
  final boolean person,organization;

  OpenDataFamilies(JsonNode model,OpenDataSettings settings,RowSemantic.Release release,
                   Function<ObjectNode,ObjectNode> read) {
    this.settings=settings;
    var binding=JSON.<ObjectNode>valueToTree(settings);
    binding.set("personRoots",JSON.valueToTree(new TreeSet<>(settings.personRoots())));
    binding.set("organizationRoots",JSON.valueToTree(new TreeSet<>(settings.organizationRoots())));
    binding.set("addressRoots",JSON.valueToTree(new TreeSet<>(settings.addressRoots())));
    generation=hash(JSON.createArrayNode().add(release.catalog()).add(release.generation()).add(binding));
    root=model.requiredAt("/plan/roots/record").textValue();
    nodes=RowModel.index(model.requiredAt("/plan/nodes"),"id");
    var terms=new TreeSet<String>();
    terms.add(root);
    for(var leaf:model.at("/plan/leaves")) if(RowV2.openable(leaf) && !RowLocalKey.technical(leaf))
      terms.add(leaf.requiredAt("/target/propertyIri").textValue());
    for(var node:nodes.values()) for(var step:node.required("path")) {
      terms.add(step.required("propertyIri").textValue());
      terms.add(step.required("classIri").textValue());
    }
    var all=new ArrayList<>(terms);
    var roots=settings.roots();
    for(int i=0;i<all.size();i+=512) {
      var batch=all.subList(i,Math.min(all.size(),i+512));
      var request=JSON.createObjectNode();
      request.set("catalog",release.catalog());
      request.set("generation",release.generation());
      request.set("terms",JSON.valueToTree(batch));
      request.set("roots",JSON.valueToTree(roots));
      var reply=read.apply(request);
      require(reply.size()==3 && release.catalog().equals(reply.get("catalog"))
          && release.generation().equals(reply.get("generation")) && reply.path("families").isArray()
          && reply.path("families").size()==batch.size(),INVALID);
      int k=0;
      for(var entry:reply.get("families")) {
        String id=batch.get(k++);
        require(entry.size()==2 && id.equals(entry.path("iri").textValue()),INVALID);
        var matches=VisibilityWire.iris(entry.required("roots"));
        require(roots.containsAll(matches),INVALID);
        found.put(id,matches);
      }
    }
    person=matches(root,settings.personRoots());
    organization=matches(root,settings.organizationRoots());
  }

  private boolean matches(String iri,Set<String> roots) {
    return roots.contains(iri) || !Collections.disjoint(found.get(iri),roots);
  }

  boolean reaches(String node,String property,Set<String> roots) {
    if(matches(property,roots)) return true;
    var seen=new HashSet<String>();
    while(!"record".equals(node)) {
      var linked=nodes.get(node);
      require(linked!=null && seen.add(node) && !linked.path("path").isEmpty(),INVALID);
      for(var hop:linked.get("path"))
        if(matches(hop.get("classIri").asText(),roots) || matches(hop.get("propertyIri").asText(),roots)) return true;
      node=linked.required("parent").asText();
    }
    return false;
  }

  String subject(String node) {
    if("record".equals(node)) return root;
    var path=nodes.get(node).required("path");
    return path.get(path.size()-1).required("classIri").asText();
  }

  boolean unsafe(JsonNode rule) {
    if(person || organization && rule.at("/person/rowCriteria").isEmpty()) return true;
    for(var c:rule.path("columns")) {
      String iri=c.required("iri").asText(),node=c.required("node").asText();
      if(!found.containsKey(iri) || !"record".equals(node) && !nodes.containsKey(node)
          || reaches(node,iri,settings.personRoots())) return true;
      if(reaches(node,iri,settings.addressRoots()) && !OpenDataRule.accepted(rule,c,"LOCATION")) return true;
    }
    return false;
  }
}
