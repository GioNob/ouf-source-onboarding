package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.HttpStatus;

/** Permanent roles belong to the publication. Only the first plan allocates references. */
final class CsvIdentityPlan {
  private CsvIdentityPlan() {}

  /** Trusted owner snapshot of the current publication and its verified UDP head, never supplied by MCP. */
  record Base(JsonNode model,JsonNode start,JsonNode outcome,String generationRef,String decisionId) {
    ObjectNode continuity(JsonNode destination) {
      var scope=outcome.at("/lot/scope");
      ObjectNode evidence=outcome.deepCopy();
      var digest=evidence.remove("outcomeHash");
      require(digest!=null && hash(evidence).equals(digest.asText()) && "COMPLETE".equals(outcome.path("status").asText())
          && start.get("revision").equals(outcome.at("/lot/revision")),"CSV_BASE_CHANGED");
      for(String field:List.of("tenant","sourceId","typeCode"))
        require(start.required(field).equals(scope.get(field)),"CSV_BASE_CHANGED");
      require(start.required("partitionKey").equals(outcome.at("/lot/partitionKey"))
          && start.get("sourceId").equals(destination.get("sourceId"))
          && start.get("practiceRef").equals(destination.get("basePracticeRef"))
          && scope.required("bundleRef").equals(destination.get("basePublicationRef"))
          && model.at("/source/sourceId").equals(start.get("sourceId"))
          && model.required("tenant").equals(start.get("tenant"))
          && hash(model.get("plan")).equals(start.path("planHash").asText())
          && hash(start.required("identityPlan")).equals(start.path("identityPlanHash").asText()),"CSV_BASE_CHANGED");
      ObjectNode proof=destination.deepCopy();
      proof.remove("mode");
      return proof.put("tenant",start.get("tenant").asText()).put("decisionId",decisionId)
          .put("baseOutcomeHash",outcome.required("outcomeHash").asText())
          .put("planHash",start.get("planHash").asText()).put("identityPlanHash",start.get("identityPlanHash").asText());
    }
  }

  private static void same(boolean valid) {
    if(!valid) throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"CSV_KEY_CHANGE",
        "Ripristina la chiave e i ruoli precedenti. Se hai un altro elenco, crealo come elenco distinto");
  }

  private static void confirmed(boolean valid) {
    if(!valid) throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"CSV_RENAME",
        "Conferma quale colonna ha cambiato nome");
  }

  /** First publication, after model validation and before comparison. */
  static ObjectNode first(JsonNode model,Supplier<UUID> ids) {
    return build(model,null,ids);
  }

  /** Pin owner evidence of cardinality on the first plan, including known non-single occurrences. */
  static ObjectNode first(JsonNode model,Supplier<UUID> ids,BiPredicate<String,Integer> single) {
    var plan=first(model,ids);
    for(var step:plan.get("nodes")) if(step.has("singlePerParent"))
      ((ObjectNode)step).put("singlePerParent",single.test(step.get("node").asText(),step.get("step").intValue()));
    return plan;
  }

  /** Rebuild from both models, consulting the HUMAN decision store for the exact base and field pair. */
  static ObjectNode inherit(Base base,JsonNode model,JsonNode changes,BiPredicate<Base,JsonNode> proof) {
    var old=base.start().required("identityPlan");
    check(base.model(),old);
    same(model.required("tenant").equals(base.start().get("tenant"))
        && model.at("/source/sourceId").equals(base.start().get("sourceId")));
    var before=RowModel.index(base.model().at("/plan/leaves"),"field");
    var after=RowModel.index(model.at("/plan/leaves"),"field");
    var names=new HashMap<String,String>();
    var targets=new HashSet<String>();
    confirmed(changes.isArray());
    for(var change:changes) {
      same("RENAME".equals(change.path("kind").asText()));
      try { RowSchema.CsvVersion.V1.part("correspondence",change); }
      catch(IllegalArgumentException invalid) { confirmed(false); }
      String from=change.get("from").asText(),to=change.get("to").asText();
      confirmed(!from.equals(to) && before.containsKey(from) && after.containsKey(to)
          && names.put(from,to)==null && targets.add(to) && proof.test(base,change));
    }
    // A simultaneous permutation is possible, an alias of a surviving column is not.
    for(String from:names.keySet()) confirmed(!after.containsKey(from) || targets.contains(from));
    for(String to:targets) confirmed(!before.containsKey(to) || names.containsKey(to));
    ObjectNode inherited=old.deepCopy();
    inherited.set("correspondences",changes.deepCopy());
    for(String section:List.of("groups","nodes")) for(var role:inherited.get(section)) {
      for(var part:role.path("key")) {
        String from=part.path("field").asText(),to=names.getOrDefault(from,from);
        confirmed(after.containsKey(to));
        same(before.get(from).at("/target/role").equals(after.get(to).at("/target/role")));
        ((ObjectNode)part).put("field",to);
      }
    }
    check(model,inherited);
    return inherited;
  }

  record Draft(JsonNode groups,JsonNode nodes,ArrayNode leaves,Set<String> recheck,ObjectNode open) {}

  /** Seed the next proposal from the verified base and live visibility. Never copy file evidence or row choices. */
  static Draft draft(Base base,JsonNode source,JsonNode visibility,Predicate<JsonNode> stillValid) {
    CsvComparison.check("visibility",visibility,VisibilityWire.LIMIT);
    require(base.start().get("sourceId").equals(source.required("sourceId"))
        && base.outcome().at("/lot/scope/bundleRef").equals(visibility.required("bundleRef"))
        && visibility.required("withdrawn").isBoolean() && !visibility.get("withdrawn").asBoolean(),"CSV_BASE_CHANGED");
    var plan=base.model().get("plan");
    var old=RowModel.index(plan.get("leaves"),"field");
    var header=source.at("/projection/header");
    var recheck=new LinkedHashSet<String>();
    var retained=new HashSet<String>();
    for(var name:header) {
      String field=name.asText();
      var leaf=old.get(field);
      if(leaf!=null && source.at("/projection/columns").path(field).path("type")
          .equals(base.model().at("/source/projection/columns").path(field).required("type")) && stillValid.test(leaf))
        retained.add(field);
    }
    // Drop a derived field when any of its inputs needs a fresh decision.
    while(retained.removeIf(f->!retained.containsAll(RowModel.strings(old.get(f).path("dependsOn"))))) { }
    var open=visibility.required("open");
    var visible=VisibilityWire.iris(open.required("columns"));
    ObjectNode state=open.deepCopy();
    state.put("contract","ouf.visibility.v1").put("withdrawn",false);
    require(hash(state).equals(visibility.get("stateHash").asText()),"CSV_VISIBILITY");
    var columns=new TreeSet<String>();
    var leaves=JSON.createArrayNode();
    for(var name:header) {
      String field=name.asText();
      if(!retained.contains(field)) {
        recheck.add(field);
        continue;
      }
      ObjectNode leaf=old.get(field).deepCopy();
      leaf.remove("evidenceRefs");
      String iri=leaf.at("/target/propertyIri").asText();
      boolean allowed=RowV2.openable(leaf) && visible.contains(iri);
      if(allowed) columns.add(iri);
      leaf.put("dataAccessLabel",allowed?"OPEN":"RESTRICTED")
          .put("accessReason",allowed?RowV2.OPEN_REASON:RowV2.RESTRICTED_REASON);
      leaves.add(leaf);
    }
    var links=VisibilityWire.iris(open.required("links"));
    var paths=new HashSet<String>();
    var omitted=new HashSet<>(old.keySet());
    omitted.removeAll(retained);
    var live=RowCsvCapacity.live(plan,omitted);
    for(var step:base.start().at("/identityPlan/nodes"))
      if(live.contains(step.get("node").asText())) paths.add(step.get("propertyIri").asText());
    links.retainAll(paths);
    ArrayNode nodes=plan.get("nodes").deepCopy();
    for(var node:nodes) ((ObjectNode)node).remove("evidenceRefs");
    return new Draft(plan.get("groups").deepCopy(),nodes,leaves,Set.copyOf(recheck),
        VisibilityWire.open(columns,links));
  }

  static void check(JsonNode model,JsonNode plan) {
    try { same(build(model,plan,null).equals(plan)); }
    catch(IllegalArgumentException invalid) { same(false); }
  }

  private static String reference(JsonNode prior,String name,Supplier<UUID> ids) {
    if(ids!=null) return ids.get().toString();
    same(prior.path(name).isTextual());
    return prior.get(name).textValue();
  }

  private static void key(ObjectNode entry,JsonNode definition,Map<String,JsonNode> leaves,
                          JsonNode prior,Supplier<UUID> ids) {
    var key=entry.putArray("key");
    var used=new HashSet<String>();
    for(var field:definition.path("key")) {
      var leaf=leaves.get(field.asText());
      same(leaf!=null && "INCLUDE".equals(leaf.path("action").asText()) && used.add(field.asText()));
      String ref=reference(prior.path("key").path(key.size()),"componentRef",ids);
      key.addObject().put("componentRef",ref).put("field",field.asText()).put("reader",leaf.required("reader").asText());
    }
    same(!key.isEmpty() && RowModel.index(key,"componentRef").size()==key.size());
  }

  private static ObjectNode build(JsonNode model,JsonNode previous,Supplier<UUID> ids) {
    var plan=model.required("plan");
    var leaves=RowModel.index(plan.required("leaves"),"field");
    var header=model.at("/source/projection/header");
    require(header.size()==leaves.size() && JSON.valueToTree(leaves.keySet()).equals(header),"CSV_PROFILE");
    var out=JSON.createObjectNode();
    if(previous==null) out.putArray("correspondences");
    else out.set("correspondences",previous.required("correspondences"));
    var groups=out.putArray("groups");
    var nodes=out.putArray("nodes");
    JsonNode template=previous==null?out:previous;
    String root=reference(template.path("groups").path(0),"roleRef",ids);
    var fields=new HashSet<String>();
    for(var g:plan.required("groups")) if("INCLUDE".equals(g.path("action").asText())) {
      same("LOT".equals(g.path("scope").asText()));
      var prior=template.path("groups").path(groups.size());
      var entry=groups.addObject().put("group",g.required("id").asText()).put("roleRef",root).put("scope","LOT");
      key(entry,g,leaves,prior,ids);
      for(var name:g.get("key")) {
        var leaf=leaves.get(name.asText());
        same("record".equals(leaf.at("/target/node").asText()) && (RowLocalKey.technical(leaf)
            || "IDENTITY".equals(leaf.at("/target/role").asText()) && !leaf.at("/target/propertyIri").asText().isBlank()));
      }
      fields.addAll(RowModel.strings(g.get("key")));
    }
    var records=RowModel.index(groups,"group");
    for(var g:plan.get("groups")) for(var condition:g.path("when")) {
      String field=condition.path("field").asText();
      if(fields.contains(field)) {
        var target=leaves.get(field).path("target");
        same("record".equals(target.path("node").asText()) && "IDENTITY".equals(target.path("role").asText()));
      }
    }
    var live=RowCsvCapacity.live(plan,Set.of());
    var pending=RowModel.index(plan.required("nodes"),"id");
    pending.keySet().retainAll(live);
    var parents=new HashMap<String,String>();
    parents.put("record",root);
    var paths=new HashSet<List<String>>();
    var roles=new HashSet<>(Set.of(root));
    while(!pending.isEmpty()) {
      int count=pending.size();
      for(var it=pending.values().iterator();it.hasNext();) {
        var node=it.next();
        String parent=parents.get(node.path("parent").asText());
        if(parent==null) continue;
        String id=node.required("id").asText();
        int step=0;
        for(var edge:node.required("path")) {
          var prior=template.path("nodes").path(nodes.size());
          String role=reference(prior,"roleRef",ids);
          String iri=edge.required("propertyIri").asText(), direction=edge.required("direction").asText();
          same(roles.add(role) && paths.add(List.of(parent,iri,direction)));
          var entry=nodes.addObject().put("node",id).put("step",++step).put("parentRoleRef",parent)
              .put("roleRef",role).put("propertyIri",iri).put("direction",direction);
          if(edge.required("key").isEmpty()) {
            same(!edge.has("recordGroup") && !edge.has("identityScope"));
            entry.put("resolutionStrategy","OCCURRENCE").put("singlePerParent",prior.path("singlePerParent").asBoolean(true));
          } else {
            key(entry,edge,leaves,prior,ids);
            if(edge.has("recordGroup")) {
              String group=edge.get("recordGroup").asText();
              var target=records.get(group);
              same(target!=null && !edge.path("optionalKey").asBoolean()
                  && "LOT".equals(edge.path("identityScope").asText("LOT"))
                  && target.get("key").size()==entry.get("key").size());
              for(int i=0;i<entry.get("key").size();i++)
                same(entry.get("key").get(i).get("reader").equals(target.get("key").get(i).get("reader")));
              entry.put("recordGroup",group);
            } else {
              same(edge.hasNonNull("identityScope"));
              entry.put("resolutionStrategy","CANONICAL_KEY").put("identityScope",edge.get("identityScope").asText())
                  .put("optionalKey",edge.path("optionalKey").asBoolean());
            }
          }
          parent=role;
        }
        same(step>0);
        parents.put(id,parent);
        it.remove();
      }
      same(pending.size()<count);
    }
    if(RowLocalKey.present(model)) RowLocalKey.plan(model);
    RowSchema.CsvVersion.V1.part("identityPlan",out);
    return out;
  }
}
