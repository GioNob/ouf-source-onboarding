package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Cross-field invariants of ouf.row-model.v1. Validity does not confer authority. */
final class RowModel {
  private RowModel() {}
  private static final Set<String> OBLIGATIONS = Set.of("KEY_COMPLETENESS_UNIQUENESS/INGESTION/LOT",
      "VALUE_COVERAGE/INGESTION/LOT","INSTANCE_CARDINALITY/INGESTION/LOT","GRAPH_RECONCILIATION/UDP/GRAPH");

  static ObjectNode binding(JsonNode model) {
    ObjectNode basis = model.deepCopy();
    basis.remove("result");
    return JSON.createObjectNode().put("basisHash",hash(basis)).put("planHash",hash(model.get("plan")))
        .put("profileHash",hash(model.get("source")));
  }

  static Map<String,JsonNode> index(JsonNode items, String key) {
    Map<String,JsonNode> out = new LinkedHashMap<>();
    for (var item : items) require(out.put(item.get(key).asText(),item) == null, "DUPLICATE_"+key);
    return out;
  }

  static Set<String> strings(JsonNode list) {
    Set<String> result = new HashSet<>();
    list.forEach(k -> result.add(k.asText()));
    return result;
  }

  static void validate(JsonNode model, JsonNode manifest) {
    validate(model,manifest,false);
  }

  /** CSV version comparison only, after the identity plan has checked the approved discriminators. */
  static void validateVersion(JsonNode model,JsonNode manifest,JsonNode identityPlan) {
    require(RowV2.is(model) && "CSV".equals(model.at("/source/mode").asText()),"CSV_PROFILE");
    CsvIdentityPlan.check(model,identityPlan);
    validate(model,manifest,true);
  }

  static void validate(JsonNode model,JsonNode manifest,boolean enabled) {
    canonical(model);
    boolean local=enabled && RowLocalKey.present(model);
    RowSchema.csvModel(model,local);
    if(local) {
      RowLocalKey.plan(model);
      RowLocalKey.binding(model);
      if ("PASS".equals(model.at("/result/status").textValue())) RowLocalKey.requireClass(model);
    }
    var src = model.get("source");
    var projection = src.get("projection");
    var plan = model.get("plan");
    var result = model.get("result");
    require(SourceApiSchemaV2.fingerprint(src.get("schemaVersion").asText(),projection).equals(src.get("schemaHash").asText()),"SCHEMA_HASH");
    var catalog = model.get("catalog");
    require(catalog.get("version").equals(manifest.get("version"))
        && catalog.get("publicationSetId").equals(manifest.get("publicationSetId"))
        && hash(manifest).equals(catalog.get("hash").asText()), "CATALOG_HASH");
    require(binding(model).equals(result.get("binding")), "STALE_BINDING");
    if (result.has("approval")) {
      var approval = result.get("approval");
      require(approval.get("basisHash").equals(result.at("/binding/basisHash")), "STALE_APPROVAL");
      require(approval.get("rulesHash").asText().equals(hash(result.get("rules"))), "STALE_RULES");
    }
    boolean schema = src.get("mode").asText().equals("SCHEMA");
    var layout = schema ? SourceApiSchemaV2.layout(projection,RowV2.is(model)) : csv(src);
    var leaves = index(plan.get("leaves"),"field");
    var fields = layout.columns.keySet();
    require(fields.equals(leaves.keySet()),"LEAF_COVERAGE");
    var groups = index(plan.get("groups"),"id");
    var nodes = index(plan.get("nodes"),"id");
    var roots = plan.get("roots");
    for (String id : nodes.keySet()) require(!roots.has(id),"ROOT_SHADOW");
    var evidence = index(model.get("evidence"),"id");
    var maps = maps(plan,manifest,schema);
    Set<String> included = new HashSet<>();
    leaves.forEach((f,l) -> { if ("INCLUDE".equals(l.get("action").asText())) included.add(f); });
    boolean csvV2=!schema && RowV2.is(model);
    groups(groups.values(),projection,layout,included,csvV2);
    if (csvV2) RowCsvKeyPlan.check(plan,leaves);
    for (var entry : nodes.entrySet()) {
      var n = entry.getValue();
      proof(n,evidence);
      var seen = new HashSet<String>();
      String id = entry.getKey();
      while (!roots.has(id)) {
        require(nodes.containsKey(id),"UNKNOWN_PARENT");
        require(seen.add(id),"NODE_CYCLE");
        id = nodes.get(id).get("parent").asText();
      }
      String portion = n.get("portion").asText();
      require(schema ? layout.contexts.containsKey(portion) : portion.isEmpty(),"NODE_PORTION");
      var parent = nodes.get(n.get("parent").asText());
      if (parent != null) {
        String ancestor = parent.get("portion").asText();
        require(ancestor.equals(portion) || portion.startsWith(ancestor+"/"),"NODE_SCOPE");
      }
      for (var step : n.get("path")) {
        var key = strings(step.get("key"));
        require(included.containsAll(key),"NODE_KEY");
        for (String f : key) scope(layout,portion,f,"KEY_SCOPE");
        if (step.has("recordGroup")) {
          var group = groups.get(step.get("recordGroup").asText());
          require(group != null && group.has("key") && group.get("key").size() == key.size(),"RECORD_GROUP_REF");
        }
      }
    }
    for (var entry : leaves.entrySet()) {
      String f = entry.getKey();
      var l = entry.getValue();
      proof(l,evidence);
      for (String dep : strings(l.get("dependsOn"))) {
        require(!dep.equals(f) && fields.contains(dep),"DEPENDENCY_REF");
        scope(layout,f,dep,"ARRAY_DEPENDENCY");
      }
      var choices = new ArrayList<JsonNode>();
      choices.add(l);
      l.get("alternatives").forEach(choices::add);
      for (var choice : choices) if (choice.has("target")) {
        String owner = choice.at("/target/node").asText();
        require(roots.has(owner) || nodes.containsKey(owner),"UNKNOWN_TARGET");
        if (nodes.containsKey(owner)) scope(layout,f,nodes.get(owner).get("portion").asText(),"TARGET_SCOPE");
      }
      if (l.has("valueMapRef") && !CodelistPractice.verified(l)) {
        var codes = maps.get(l.get("valueMapRef").asText());
        for (var x : layout.columns.get(f).path("enum"))
          require(x.isNull() || x.isTextual() && codes.contains(x.asText()),"ENUM_COVERAGE");
      }
    }
    if (RowV2.is(model)) RowV2.validate(model,layout,leaves,included,evidence,maps);
    if (plan.has("change")) {
      var change = plan.get("change");
      var recheck = strings(change.get("recheck"));
      require(change.get("previousRevision").intValue() < model.get("revision").intValue()
          && recheck.containsAll(strings(change.get("fields"))) && fields.containsAll(recheck),"REVIEW_SCOPE");
      for (var pair : change.get("newCollisions")) require(fields.containsAll(strings(pair)),"COLLISION_REF");
    }
    var pending = new HashSet<String>();
    for (var rule : result.get("rules")) {
      require(fields.containsAll(strings(rule.get("fields"))),"RULE_FIELD");
      boolean deferred = "DEFERRED".equals(rule.get("status").asText());
      for (String ref : strings(rule.path("proof"))) {
        require(evidence.containsKey(ref),"RULE_PROOF");
        require(deferred == "DEFERRED".equals(evidence.get(ref).get("kind").asText()),"PROOF_KIND");
      }
      if (deferred) pending.add(rule.get("code").asText()+"/"+rule.get("owner").asText()+"/"+rule.get("phase").asText());
    }
    require(!schema || pending.containsAll(OBLIGATIONS),"LOT_OBLIGATIONS");
  }

  private static void groups(Collection<JsonNode> groups, JsonNode projection, SourceApiSchemaV2.Layout layout, Set<String> included,
                             boolean csvV2) {
    var keys = new HashSet<String>();
    int defaults = 0;
    boolean any = false;
    for (var g : groups) {
      if (g.get("when").isEmpty()) defaults++;
      if (g.has("key")) {
        any = true;
        keys.addAll(strings(g.get("key")));
        if (!projection.path("key").isEmpty()) require(g.get("key").equals(projection.get("key")),"DECLARED_KEY_ORDER");
      }
    }
    require(any,"NO_RECORD_GROUP");
    require(defaults <= 1,"DUPLICATE_DEFAULT");
    require(layout.mandatory.containsAll(keys) && included.containsAll(keys),"RECORD_KEY");
    for (var g : groups) for (var condition : g.get("when")) {
      String f = condition.get("field").asText();
      require(layout.columns.containsKey(f) && (csvV2 || !keys.contains(f)),"GROUP_CONDITION");
    }
  }

  private static void scope(SourceApiSchemaV2.Layout layout, String outer, String inner, String error) {
    require(layout.contexts.get(outer).containsAll(layout.contexts.get(inner)),error);
  }

  private static void proof(JsonNode row, Map<String,JsonNode> evidence) {
    for (String ref : strings(row.get("evidenceRefs"))) {
      require(evidence.containsKey(ref),"EVIDENCE_REF");
      require(!"DEFERRED".equals(evidence.get(ref).get("kind").asText()),"PENDING_EVIDENCE");
    }
  }

  // Only for the owner's complete source. A missing measurement is never a measured zero.
  static Set<String> csvCounts(JsonNode src) {
    var p = src.path("projection");
    var obs = src.path("observed");
    var header = strings(p.path("header"));
    require(!header.isEmpty() && header.size() == p.path("columns").size()
        && header.size() == obs.path("columns").size(),"CSV_HEADER");
    var rows = obs.path("rowCount");
    require(rows.isInt() && rows.intValue()>0,"CSV_COUNTS");
    for (var f : header) {
      var stats = obs.path("columns").path(f);
      require(stats.isObject() && p.path("columns").has(f),"CSV_HEADER");
      var missing = stats.path("nullCount");
      var distinct = stats.path("distinctCount");
      require(missing.isInt() && missing.intValue()>=0 && missing.intValue()<=rows.intValue()
          && distinct.isInt() && distinct.intValue()>=0,"CSV_COUNTS");
      int remaining = rows.intValue() - missing.intValue();
      require(distinct.intValue()<=remaining && (remaining==0)==(distinct.intValue()==0),"CSV_COUNTS");
    }
    return header;
  }

  static SourceApiSchemaV2.Layout csv(JsonNode src) {
    var p = src.get("projection");
    var layout = new SourceApiSchemaV2.Layout();
    layout.contexts.put("",Set.of());
    require(!p.get("delimiter").equals(p.get("quote")),"CSV_DIALECT");
    for (var f : csvCounts(src)) {
      layout.mandatory.add(f);
      layout.columns.put(f,(ObjectNode)p.get("columns").get(f));
      layout.contexts.put(f,Set.of());
    }
    return layout;
  }

  static Map<String,Set<String>> maps(JsonNode plan, JsonNode manifest, boolean schema) {
    var pinned = index(plan.get("valueMaps"),"valueMapRef");
    var used = new HashSet<String>();
    for (var l : plan.get("leaves")) if (l.has("valueMapRef")) used.add(l.get("valueMapRef").asText());
    require(used.equals(pinned.keySet()),"MAP_REFERENCE");
    Map<String,Set<String>> maps = new HashMap<>();
    int total = 0;
    for (var pin : pinned.values()) {
      var def = pin.get("definition");
      String previous = null;
      var codes = new HashSet<String>();
      boolean indexed = "INDEX_REF".equals(def.path("kind").asText());
      if (indexed)
        for (var leaf:plan.get("leaves")) if (pin.get("valueMapRef").equals(leaf.get("valueMapRef")))
          require(CodelistPractice.verified(leaf)
              && leaf.at(CodelistCsvV2.published(leaf.at("/codelist/contract").asText())
                  ?"/codelist/rule/revisionId":"/codelist/rule/vocabulary/revisionId").equals(pin.get("revisionId")),"CODELIST_PIN");
      for (var e : def.path("entries")) {
        String code = e.get("code").asText();
        require((previous == null || previous.compareTo(code) < 0)
            && code.equals(schema ? code.strip() : CellWhitespace.trim(code)),"MAP_CODES");
        codes.add(code);
        previous = code;
      }
      require(def.get("targetVocabulary").equals(pin.get("targetVocabulary")),"MAP_VOCABULARY");
      require(hash(def).substring(7).equals(pin.get("definitionSha256").asText()),"MAP_DIGEST");
      int size = canonical(def).getBytes(StandardCharsets.UTF_8).length;
      require(size <= 786432,"MAP_SIZE");
      total += size;
      // The manifest lists local maps. CodelistPractice.binding ties an index to its verified rule.
      boolean found = indexed;
      for (var m : manifest.path("valueMaps")) if (m.equals(pin)) found = true;
      require(found,"MAP_PIN");
      maps.put(pin.get("valueMapRef").asText(),codes);
    }
    require(total <= 1048576,"MAP_BUNDLE");
    return maps;
  }

  // Receipts are bound to a revision. Reverification alone does not change the
  // human choice. Keep the content of the rule, mapping and dependencies in scope.
  private static JsonNode decisionLeaves(JsonNode model) {
    var leaves=model.at("/plan/leaves");
    if (!CodelistPractice.present(model)) return leaves;
    var copy=leaves.deepCopy();
    for (var leaf:copy) if (CodelistPractice.verified(leaf))
      ((ObjectNode)leaf).set("codelist",CodelistPractice.decision(leaf));
    return copy;
  }

  static void checkChange(JsonNode current, JsonNode prior) {
    var change = current.at("/plan/change");
    require(change.path("previousRevision").equals(prior.get("revision"))
        && change.path("previousBasisHash").equals(binding(prior).get("basisHash")),"PREVIOUS_BASIS");
    for (String key : List.of("tenant","analysisId","source","catalog"))
      require(current.get(key).equals(prior.get(key)),"PREVIOUS_BASIS");
    require(strings(change.get("recheck")).containsAll(dependencies(current,prior)),"RECHECK_DEPENDENCIES");
    require(change.get("newCollisions").equals(collisions(current,prior)),"RECHECK_COLLISIONS");
    if ("UNKNOWN".equals(change.get("kind").asText()))
      require(decisionLeaves(current).equals(decisionLeaves(prior))
          && current.at("/plan/nodes").equals(prior.at("/plan/nodes")),"UNKNOWN_CHANGE");
  }

  static Set<String> dependencies(JsonNode current, JsonNode prior) {
    var change = current.at("/plan/change");
    var before = index(decisionLeaves(prior),"field");
    var after = index(decisionLeaves(current),"field");
    var affected = new TreeSet<>(strings(change.get("fields")));
    for (String field : before.keySet()) if (!before.get(field).equals(after.get(field))) affected.add(field);
    Map<String,Set<String>> adjacency = new HashMap<>();
    for (var fields : List.of(before,after)) fields.forEach((f,l) -> {
      for (var other : strings(l.get("dependsOn"))) {
        adjacency.computeIfAbsent(f,k -> new HashSet<>()).add(other);
        adjacency.computeIfAbsent(other,k -> new HashSet<>()).add(f);
      }
    });
    var pending = new ArrayDeque<>(affected);
    while (!pending.isEmpty()) {
      for (var neighbor : adjacency.getOrDefault(pending.removeFirst(),Set.of()))
        if (affected.add(neighbor)) pending.addLast(neighbor);
    }
    return affected;
  }

  static JsonNode collisions(JsonNode current, JsonNode prior) {
    var before=index(prior.at("/plan/leaves"),"field");
    var after=index(current.at("/plan/leaves"),"field");
    var added=JSON.createArrayNode();
    var seen=new HashMap<JsonNode,List<String>>();
    for (String field : after.keySet()) {
      var target=after.get(field).get("target");
      if (target==null || RowLocalKey.technical(after.get(field))) continue;
      var peers=seen.computeIfAbsent(target,k -> new ArrayList<>());
      for (String peer : peers) {
        if (!before.get(peer).has("target") || !before.get(peer).get("target").equals(before.get(field).get("target"))) {
          require(added.size()<4096,"ROW_SIZE");
          added.addArray().add(peer).add(field);
        }
      }
      peers.add(field);
    }
    return added;
  }
}
