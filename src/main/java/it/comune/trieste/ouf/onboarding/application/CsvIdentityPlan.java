package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.HttpStatus;

/**
 * Permanent roles belong to the publication. What two versions share keeps its references, what is new receives fresh
 * ones, and what leaves the model waits in "retired", so that an object finds its UUID again when it comes back.
 */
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

  private static final String DISTINCT=" Se hai un altro elenco, crealo come elenco distinto";
  private static final Map<String,String> TYPES=Map.of("TEXT","testo","NUMBER","numero","BOOLEAN","sì o no",
      "DATE","data","INSTANT","data con ora");

  private static DomainFailure changed(String reason) {
    return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"CSV_KEY_CHANGE",reason+DISTINCT);
  }

  private static void same(boolean valid) {
    if(!valid) throw changed("Ripristina la chiave e i ruoli precedenti.");
  }

  private static void confirmed(boolean valid) {
    if(!valid) throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"CSV_RENAME",
        "Conferma quale colonna ha cambiato nome");
  }

  /** Where the entries without a past take their references. A plan already saved for this revision comes first. */
  record Source(JsonNode reserved,Supplier<UUID> ids,BiPredicate<String,Integer> single) {}

  /** First publication, after model validation and before comparison. */
  static ObjectNode first(JsonNode model,Supplier<UUID> ids) {
    return first(model,ids,(node,step)->true);
  }

  /** Pin owner evidence of cardinality on the first plan, including known non-single occurrences. */
  static ObjectNode first(JsonNode model,Supplier<UUID> ids,BiPredicate<String,Integer> single) {
    return first(model,new Source(null,ids,single));
  }

  static ObjectNode first(JsonNode model,Source source) { return build(model,null,source); }

  /** Rebuild from both models, consulting the HUMAN decision store for the exact base and field pair. */
  static ObjectNode inherit(Base base,JsonNode model,JsonNode changes,BiPredicate<Base,JsonNode> proof,Source source) {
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
    ObjectNode known=old.deepCopy();
    known.set("correspondences",changes.deepCopy());
    // The new name belongs to the column, also where a retired entry reads it. It cannot fall on another known column.
    for(var part:known.findParents("componentRef")) {
      String field=part.get("field").asText();
      if(targets.contains(field) && !names.containsKey(field)) throw changed(("Il nome «%s» apparteneva a un’altra "
          +"colonna della chiave: con questa rinomina oggetti diversi potrebbero confondersi.").formatted(field));
      ((ObjectNode)part).put("field",names.getOrDefault(field,field));
    }
    var plan=build(model,known,source);
    for(String section:List.of("groups","nodes")) for(var entry:old.get(section)) {
      String label="groups".equals(section)?"group":"roleRef";
      if(find(plan.get(section),x->x.get(label).equals(entry.get(label)))!=null) for(String from:columns(entry))
        same(before.get(from).at("/target/role").equals(after.get(names.getOrDefault(from,from)).at("/target/role")));
    }
    check(model,plan);
    return plan;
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

  private static List<String> parts(JsonNode entry,String name) {
    var values=new ArrayList<String>();
    for(var part:entry.path("key")) values.add(part.get(name).asText());
    return values;
  }

  static List<String> columns(JsonNode entry) { return parts(entry,"field"); }
  static List<String> types(JsonNode entry) { return parts(entry,"type"); }

  private static boolean alike(JsonNode a,JsonNode b) {
    return types(a).equals(types(b)) && columns(a).equals(columns(b));
  }

  /** The place of a role in the graph. A label of the model may change, this may not. */
  private static List<String> path(JsonNode node) {
    return List.of(node.get("parentRoleRef").asText(),node.get("propertyIri").asText(),node.get("direction").asText());
  }

  /** All that decides which objects a role recognizes, before its references. */
  private static JsonNode definition(JsonNode node) {
    ObjectNode role=node.deepCopy();
    role.remove(List.of("node","step","roleRef","singlePerParent"));
    if(role.has("recordGroup")) role.put("recordGroup","");
    for(var part:role.path("key")) ((ObjectNode)part).remove("componentRef");
    return role;
  }

  private static JsonNode find(JsonNode entries,Predicate<JsonNode> wanted) {
    for(var entry:entries) if(wanted.test(entry)) return entry;
    return null;
  }

  /** The one known entry in the same place, also when it had left the model. Two would leave the choice to chance. */
  private static JsonNode known(JsonNode live,JsonNode retired,Predicate<JsonNode> place) {
    JsonNode found=null;
    for(var entries:List.of(live,retired)) for(var entry:entries) if(place.test(entry)) {
      same(found==null);
      found=entry;
    }
    return found;
  }

  private static String reference(JsonNode prior,Source source) {
    if(prior!=null) return prior.asText();
    same(source!=null);
    return source.ids().get().toString();
  }

  private static void key(ObjectNode entry,JsonNode definition,Map<String,JsonNode> leaves) {
    var key=entry.putArray("key");
    var used=new HashSet<String>();
    for(var field:definition.path("key")) {
      var leaf=leaves.get(field.asText());
      same(leaf!=null && "INCLUDE".equals(leaf.path("action").asText()) && used.add(field.asText()));
      String type=RowKeyPart.type(leaf.required("reader").asText());
      same(type!=null);
      key.addObject().put("field",field.asText()).put("type",type);
    }
    same(!key.isEmpty());
  }

  /** A column keeps its type in every key, of a group or of a linked object, also when the entry has left the model. */
  private static void sameTypes(ObjectNode entry,List<JsonNode> known) {
    for(var entries:known) for(var other:entries) sameTypes(entry,other);
  }

  /** Same column with another type is another key, whatever entry reads it. Said before any other difference. */
  private static void sameTypes(ObjectNode entry,JsonNode known) {
    for(var part:entry.path("key")) for(var other:known.path("key"))
      if(part.get("field").equals(other.get("field")) && !part.get("type").equals(other.get("type")))
        throw changed("La colonna «%s» fa parte della chiave: prima era letta come %s, ora come %s. Riporta il tipo di prima."
            .formatted(part.get("field").asText(),TYPES.get(other.get("type").asText()),TYPES.get(part.get("type").asText())));
  }

  /** A key that disappeared together with its column asks for the new name first. */
  private static void sameKey(ObjectNode entry,JsonNode known,JsonNode live,Set<String> header) {
    sameTypes(entry,known);
    if(alike(entry,known)) return;
    for(var other:live) if(other==known) confirmed(header.containsAll(columns(known)));
    throw changed("La chiave era %s, ora è %s. Ripristina la chiave di prima.".formatted(named(known),named(entry)));
  }

  private static String named(JsonNode entry) {
    return entry.path("key").isEmpty()?"assente":"«"+String.join("» e «",columns(entry))+"»";
  }

  private static void references(ObjectNode entry,JsonNode prior,Source source) {
    for(int i=0;i<entry.get("key").size();i++)
      ((ObjectNode)entry.get("key").get(i)).put("componentRef",reference(prior==null?null:prior.at("/key/"+i+"/componentRef"),source));
    same(RowModel.index(entry.get("key"),"componentRef").size()==entry.get("key").size());
  }

  /** Two keys with the same types share their values: a new group must read them from the same columns. */
  private static void added(ObjectNode entry,JsonNode live,JsonNode retired,Set<String> header) {
    boolean clash=false;
    for(var groups:List.of(live,retired)) for(var known:groups) if(types(known).equals(types(entry))) {
      if(columns(known).equals(columns(entry))) return;
      clash=true;
    }
    if(!clash) return;
    for(var known:live) if(types(known).equals(types(entry))) confirmed(header.containsAll(columns(known)));
    throw changed(("Il gruppo «%s» riconosce le righe con altre colonne dello stesso tipo: oggetti diversi potrebbero "
        +"confondersi. Usa la chiave di un gruppo già pubblicato.").formatted(entry.get("group").asText()));
  }

  private static ObjectNode build(JsonNode model,JsonNode known,Source source) {
    var plan=model.required("plan");
    var leaves=RowModel.index(plan.required("leaves"),"field");
    var header=model.at("/source/projection/header");
    require(header.size()==leaves.size() && JSON.valueToTree(leaves.keySet()).equals(header),"CSV_PROFILE");
    var none=JSON.createArrayNode();
    var live=known==null?none:known.required("groups");
    var paths=known==null?none:known.required("nodes");
    var gone=known==null?none:known.required("retired").required("groups");
    var left=known==null?none:known.required("retired").required("nodes");
    JsonNode reserved=source==null || source.reserved()==null?JSON.createObjectNode():source.reserved();
    var out=JSON.createObjectNode();
    out.set("correspondences",known==null?none:known.required("correspondences"));
    var groups=out.putArray("groups");
    var nodes=out.putArray("nodes");
    var retired=out.putObject("retired");
    var kept=new HashSet<JsonNode>(); // the known entries that this model still uses
    var first=known==null?reserved.path("groups"):live;
    String root=reference(first.isEmpty()?null:first.get(0).get("roleRef"),source);
    var fields=new HashSet<String>();
    boolean continues=known==null;
    for(var g:plan.required("groups")) if("INCLUDE".equals(g.path("action").asText())) {
      same("LOT".equals(g.path("scope").asText()));
      String id=g.required("id").asText();
      var entry=groups.addObject().put("group",id).put("roleRef",root).put("scope","LOT");
      key(entry,g,leaves);
      sameTypes(entry,List.of(live,gone,paths,left));
      var prior=known(live,gone,x->id.equals(x.get("group").asText()));
      if(prior!=null) sameKey(entry,prior,live,leaves.keySet());
      else added(entry,live,gone,leaves.keySet());
      if(prior!=null) kept.add(prior);
      else prior=find(reserved.path("groups"),x->id.equals(x.get("group").asText()) && alike(entry,x));
      references(entry,prior,source);
      continues|=find(live,x->alike(entry,x))!=null;
      for(var name:g.get("key")) {
        var leaf=leaves.get(name.asText());
        same("record".equals(leaf.at("/target/node").asText()) && (RowLocalKey.technical(leaf)
            || "IDENTITY".equals(leaf.at("/target/role").asText()) && !leaf.at("/target/propertyIri").asText().isBlank()));
      }
      fields.addAll(RowModel.strings(g.get("key")));
    }
    if(!continues) {
      for(var other:live) confirmed(leaves.keySet().containsAll(columns(other)));
      same(false);
    }
    var records=RowModel.index(groups,"group");
    for(var g:plan.get("groups")) for(var condition:g.path("when")) {
      String field=condition.path("field").asText();
      if(fields.contains(field)) {
        var target=leaves.get(field).path("target");
        same("record".equals(target.path("node").asText()) && "IDENTITY".equals(target.path("role").asText()));
      }
    }
    var used=RowCsvCapacity.live(plan,Set.of());
    var pending=RowModel.index(plan.required("nodes"),"id");
    pending.keySet().retainAll(used);
    var parents=new HashMap<String,String>();
    parents.put("record",root);
    var places=new HashSet<List<String>>();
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
          var entry=nodes.addObject().put("node",id).put("step",++step).put("parentRoleRef",parent)
              .put("propertyIri",edge.required("propertyIri").asText()).put("direction",edge.required("direction").asText());
          var place=path(entry);
          same(places.add(place));
          boolean keyed=!edge.required("key").isEmpty();
          if(!keyed) {
            same(!edge.has("recordGroup") && !edge.has("identityScope"));
            entry.put("resolutionStrategy","OCCURRENCE");
          } else {
            key(entry,edge,leaves);
            if(edge.has("recordGroup")) {
              String group=edge.get("recordGroup").asText();
              var target=records.get(group);
              same(target!=null && !edge.path("optionalKey").asBoolean()
                  && "LOT".equals(edge.path("identityScope").asText("LOT")) && types(target).equals(types(entry)));
              entry.put("recordGroup",group);
            } else {
              same(edge.hasNonNull("identityScope"));
              entry.put("resolutionStrategy","CANONICAL_KEY").put("identityScope",edge.get("identityScope").asText())
                  .put("optionalKey",edge.path("optionalKey").asBoolean());
            }
          }
          sameTypes(entry,List.of(live,gone,paths,left));
          var definition=definition(entry);
          var prior=known(paths,left,x->place.equals(path(x)));
          if(prior!=null) {
            sameKey(entry,prior,paths,leaves.keySet());
            same(definition.equals(definition(prior)));
            kept.add(prior);
          }
          var saved=find(reserved.path("nodes"),x->definition.equals(definition(x)));
          if(prior==null) prior=saved;
          String role=reference(prior==null?null:prior.get("roleRef"),source);
          same(roles.add(role));
          entry.put("roleRef",role);
          if(keyed) references(entry,prior,source);
          // Proved again for each revision: a second object may have appeared since the last one.
          else entry.put("singlePerParent",source==null?prior.get("singlePerParent").asBoolean()
              :saved!=null?saved.get("singlePerParent").asBoolean():source.single().test(id,step));
          parent=role;
        }
        same(step>0);
        parents.put(id,parent);
        it.remove();
      }
      same(pending.size()<count);
    }
    retire(retired.putArray("groups"),gone,live,kept);
    retire(retired.putArray("nodes"),left,paths,kept);
    for(var entry:retired.get("nodes")) same(roles.add(entry.get("roleRef").asText()));
    if(RowLocalKey.present(model)) RowLocalKey.plan(model);
    RowSchema.CsvVersion.V1.part("identityPlan",out);
    return out;
  }

  private static void retire(ArrayNode out,JsonNode before,JsonNode live,Set<JsonNode> kept) {
    for(var entries:List.of(before,live)) for(var entry:entries) if(!kept.contains(entry)) out.add(entry.deepCopy());
  }
}
