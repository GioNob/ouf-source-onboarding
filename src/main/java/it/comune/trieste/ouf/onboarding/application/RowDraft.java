package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Wave 1. Only a source/version with governed classifications and published term pins is eligible. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
class RowDraft {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowDraft.class);
  private final String file;
  @Value("${ouf.onboarding.row-model.v2-enabled:false}") private boolean v2;
  @Value("${ouf.onboarding.row-model.units-hash:}") private String unitsHash;

  RowDraft(@Value("${ouf.onboarding.row-model.profiles-file:}") String file) { this.file=file; }

  // Preserve the approved array order. Do not copy source identifiers or decisions into the MCP map.
  static ObjectNode units(JsonNode profiles) {
    require(profiles.isArray(),"ROW_PROFILE_REQUIRED");
    var selection=JSON.createObjectNode();
    var units=selection.putArray("units");
    var keys=new HashSet<List<String>>();
    for (var profile:profiles) {
      if (!profile.has("contract") || "ouf.row-model.v1".equals(profile.path("contract").textValue())) {
        require(!profile.has("contracts") && !profile.has("readers"),"ROW_CONTRACT");
        continue;
      }
      RowV2.negotiated(profile);
      var tenant=profile.path("tenant").textValue();
      var pin=SourceUnitProfiles.Reference.parse(profile.required("unitProfileRef"));
      require(tenant!=null && !tenant.isBlank() && profile.path("sourceId").isTextual()
          && !profile.path("sourceId").asText().isBlank() && profile.path("schemaVersion").isTextual()
          && !profile.path("schemaVersion").asText().isBlank()
          && profile.path("schemaHash").asText().matches("sha256:[0-9a-f]{64}")
          && profile.path("catalogHash").asText().matches("sha256:[0-9a-f]{64}")
          && Set.of("collection:0","table:0").contains(pin.unitRef())
          && pin.unitRef().equals(profile.has("source") && "CSV".equals(profile.at("/source/mode").asText())
              ?"table:0":"collection:0")
          && keys.add(List.of(tenant,pin.profileId().toString()))
          && profile.get("contracts").equals(profile.at("/readers/INGESTION"))
          && profile.get("contracts").equals(profile.at("/readers/UDP")),"ROW_PROFILE_DRIFT");
      try { java.time.Instant.parse(profile.path("eligibleFrom").asText()); }
      catch (java.time.DateTimeException invalid) { throw new IllegalArgumentException("ROW_PROFILE_DRIFT"); }
      var entry=units.addObject().put("tenant",tenant);
      entry.set("unitProfileRef",profile.get("unitProfileRef"));
      entry.putObject("contracts").put("model",RowV2.CONTRACT).put("bundle",RowV2.BUNDLE).put("outcome",RowV2.LOT);
    }
    return selection;
  }

  // A file missing, half written or not yet the configured one says nothing about a profile: it is a wait. Only a
  // whole file that no longer holds the approved profile is a change.
  private JsonNode profiles() {
    try (var in=Files.newInputStream(Path.of(file))) {
      var config=parse(in.readNBytes(MAX_BYTES+1));
      var profiles=config.required("profiles");
      if (v2) {
        var selected=units(profiles);
        if (!unitsHash.isBlank() || !selected.get("units").isEmpty())
          require(config.size()==1 && hash(selected).equals(unitsHash),"ROW_UNITS_HASH");
      }
      return profiles;
    } catch (IOException | IllegalArgumentException unreadable) {
      LOG.warn("ROW_PROFILES_UNREADABLE cause={}",unreadable.getClass().getSimpleName());
      throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
          "ROW_PROFILES_UNAVAILABLE","Profili delle fonti momentaneamente non leggibili",Map.of("retryable",true,"retryAfter",60));
    }
  }

  ObjectNode profile(String tenant, JsonNode source, JsonNode catalog) {
    require(!file.isBlank(),"ROW_PROFILE_REQUIRED");
    ObjectNode selected = null;
    for (var profile : profiles()) {
      if (tenant.equals(profile.path("tenant").textValue())
          && (!RowV2.is(profile) || source.required("unitProfileRef").equals(profile.get("unitProfileRef")))
          && source.get("sourceId").equals(profile.get("sourceId"))
          && source.get("schemaVersion").equals(profile.get("schemaVersion"))
          && source.get("schemaHash").equals(profile.get("schemaHash"))
          && catalog.get("hash").equals(profile.get("catalogHash"))) {
        require(selected==null,"ROW_AMBIGUOUS_PROFILE");
        selected=(ObjectNode)profile;
      }
    }
    require(selected!=null,"ROW_PROFILE_REQUIRED");
    return selected;
  }

  boolean fileUnit(String tenant,String id,JsonNode profileId) {
    if (file.isBlank()) return false;
    for (var profile:profiles())
      if (RowV2.is(profile) && tenant.equals(profile.path("tenant").asText())
          && id.equals(profile.path("sourceId").asText()) && profileId.equals(profile.at("/unitProfileRef/profileId"))) return true;
    return false;
  }

  Optional<ObjectNode> unit(String tenant,String id,JsonNode pin) {
    if (file.isBlank() || pin.isMissingNode()) return Optional.empty();
    ObjectNode chosen=null;
    for (var profile:profiles()) {
      if (RowV2.is(profile) && tenant.equals(profile.path("tenant").asText())
          && pin.path("profileId").equals(profile.at("/unitProfileRef/profileId"))) {
        require(id.equals(profile.path("sourceId").textValue())
            && pin.equals(profile.get("unitProfileRef")),"ROW_PROFILE_DRIFT");
        require(chosen==null,"ROW_AMBIGUOUS_PROFILE");
        RowV2.negotiated(profile);
        chosen=(ObjectNode)profile;
      }
    }
    return Optional.ofNullable(chosen);
  }

  static boolean current(JsonNode material,JsonNode rule) {
    if (!RowV2.is(material)) return !RowV2.is(rule) && hash(rule).equals(material.path("profileHash").textValue());
    return RowV2.is(rule) && hash(rule).equals(material.path("ruleHash").textValue())
        && hash(material.required("source")).equals(material.path("profileHash").textValue());
  }

  // A dynamic CSV pin carries no semantic plan. Only the authenticated analysis
  // supplies the plan and its observations. Rebuild all server-owned fields.
  static void readers(JsonNode model,RowCsvReaderProofs proofs) {
    RowCsvReaderBinding.verify(model,proofs);
  }

  static ObjectNode first(UUID analysis,JsonNode pin,JsonNode source,JsonNode proposal,JsonNode prior) {
    return first(analysis,pin,source,proposal,prior,false);
  }

  static ObjectNode first(UUID analysis,JsonNode pin,JsonNode source,JsonNode proposal,JsonNode prior,boolean enabled) {
    return checked(analysis,pin,source,proposal,prior,enabled,true);
  }

  static ObjectNode human(UUID analysis,JsonNode pin,JsonNode source,JsonNode proposal,JsonNode prior,boolean enabled) {
    require(RowV2.columnPolicy(proposal),"ACCESS_POLICY_REQUIRED");
    return checked(analysis,pin,source,proposal,prior,enabled,false);
  }

  private static ObjectNode checked(UUID analysis,JsonNode pin,JsonNode source,JsonNode proposal,JsonNode prior,
                                    boolean enabled,boolean restricted) {
    require(RowV2.is(proposal) && proposal.size()==8 && proposal.path("evidence").isArray()
        && !proposal.path("evidence").isEmpty() && proposal.path("plan").isObject(),"ROW_ARGUMENTS");
    require(pin.get("unitProfileRef").equals(source.get("unitProfileRef"))
        && pin.get("sourceId").equals(source.get("sourceId")) && hash(source).equals(pin.path("profileHash").textValue())
        && pin.get("fileHash").equals(source.at("/observed/fileHash")),"CSV_HASH");
    var basis=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("analysisId",analysis.toString())
        .put("revision",prior==null?1:Math.addExact(prior.required("revision").intValue(),1));
    basis.set("source",source);
    basis.set("tenant",pin.required("tenant"));
    basis.set("catalog",pin.required("catalog"));
    basis.set("plan",proposal.required("plan").deepCopy());
    basis.set("evidence",proposal.required("evidence").deepCopy());
    require(basis.equals(proposal),"ROW_PENDING_BASIS");
    boolean controlled=RowV2.columnPolicy(basis);
    if (enabled && RowLocalKey.present(basis)) {
      require(JSON.valueToTree(RowV2.CONTRACTS).equals(pin.path("contracts")),"ROW_COMPATIBILITY");
      for (var leaf:basis.at("/plan/leaves")) if (RowLocalKey.technical(leaf)) RowSchema.localLeaf(leaf);
    }
    if (controlled) RowV2.csvAccess(basis,restricted);
    // Report unavailable readers before schema enum/oneOf errors obscure the cause.
    for(var leaf:basis.at("/plan/leaves")) if("INCLUDE".equals(leaf.path("action").asText())
        && !(enabled && RowLocalKey.technical(leaf))) {
      RowCsvCompiler.leafDatatype(leaf);
      if("LIST".equals(leaf.at("/nativeList/kind").asText()))
        require(RowV2.LIST_IDENTIFIER.equals(leaf.at("/target/propertyIri").asText()),"LIST_TARGET");
    }
    RowSchema.csvPlan(basis,enabled);
    boolean observed=false;
    for (var proof:basis.get("evidence")) {
      RowSchema.V2.part("evidence",proof);
      require(!"ATTESTED".equals(proof.path("kind").asText()),"ROW_AUTHORITY_REQUIRED");
      observed|="OBSERVED".equals(proof.path("kind").asText()) && "table:0".equals(proof.path("ref").asText());
    }
    require(observed,"VALUE_EVIDENCE_MISSING");
    var proofs=RowModel.index(basis.get("evidence"),"id");
    var fields=RowModel.index(basis.at("/plan/leaves"),"field");
    require(fields.keySet().equals(RowModel.strings(source.at("/projection/header"))),"LEAF_COVERAGE");
    for (var leaf:fields.values()) {
      if (!controlled) RowV2.access(leaf);
      require(!leaf.path("reason").asText().isBlank() && proofs.keySet().containsAll(RowModel.strings(leaf.path("evidenceRefs")))
          && fields.keySet().containsAll(RowModel.strings(leaf.path("dependsOn"))),"ROW_LEAF");
    }
    if (prior==null) require(!basis.get("plan").has("change"),"CHANGE_NOT_REQUESTED");
    else if (basis.get("plan").has("change")) {
      RowModel.checkChange(basis,prior);
      var affected=RowModel.dependencies(basis,prior);
      boolean structural=false;
      for (String part:List.of("grain","roots","groups","nodes","valueMaps"))
        structural|=!basis.get("plan").path(part).equals(prior.get("plan").path(part));
      // A change to a key can reassign every property on a descendant,
      // including leaves with no explicit dependsOn edge.
      for (var group:basis.at("/plan/groups"))
        structural|=!Collections.disjoint(affected,RowModel.strings(group.path("key")));
      for (var node:basis.at("/plan/nodes")) for (var step:node.path("path"))
        structural|=!Collections.disjoint(affected,RowModel.strings(step.path("key")));
      boolean local=enabled && (RowLocalKey.present(prior) || RowLocalKey.present(basis));
      if (local) for(var group:prior.at("/plan/groups"))
        structural|=!Collections.disjoint(affected,RowModel.strings(group.path("key")));
      if (structural) {
        var recheck=basis.at("/plan/change/recheck");
        require(local ? recheck.equals(source.at("/projection/header")) : RowModel.strings(recheck).equals(fields.keySet()),
            "RECHECK_DEPENDENCIES");
      }
    }
    return basis;
  }

  // Complete the proposal before THS sees it. Never rewrite a signed plan or an INSTALL replay.
  static void periodicDependencies(JsonNode plan) {
    for (var leaf:plan.required("leaves")) {
      if (!"INCLUDE".equals(leaf.path("action").asText())) continue;
      var deps=(ArrayNode)leaf.required("dependsOn");
      var known=new LinkedHashSet<String>();
      for (var input:leaf.at("/constructor/inputs")) known.add(input.required("fieldName").textValue());
      for (var route:leaf.at("/codelist/rule/routes")) known.add(route.required("field").textValue());
      if (leaf.at("/nativeList/listField").isTextual()) known.add(leaf.at("/nativeList/listField").textValue());
      if ("PAIR".equals(leaf.at("/codelist/criterion").textValue()))
        known.add(leaf.at("/codelist/descriptionField").textValue());
      known.remove(leaf.required("field").textValue());
      known.removeAll(RowModel.strings(deps));
      for (String name:known) {
        require(name!=null && !name.isBlank(),"INPUT_DEPENDENCY");
        deps.add(name);
      }
    }
  }

  static ObjectNode first(UUID analysis, ObjectNode material, ObjectNode profile) {
    var source = material.required("source");
    var policy = profile.required("policy");
    for (String key : List.of("identity","temporal","changeRepresentation","authority","sync"))
      require(policy.hasNonNull(key) && !policy.path(key).asText("").isBlank() || policy.path(key).isObject()
          && !policy.path(key).isEmpty(),"ROW_POLICY_REQUIRED");
    material.set("policy",policy);
    material.put("profileHash",hash(profile));
    var basis = JSON.createObjectNode().put("contract","ouf.row-model.v1").put("tenant",profile.required("tenant").asText())
        .put("analysisId",analysis.toString()).put("revision",material.required("revision").intValue()+1);
    basis.set("source",source);
    basis.set("catalog",material.required("catalog"));
    if (profile.has("contract") && !"ouf.row-model.v1".equals(profile.path("contract").asText())) {
      RowV2.negotiated(profile);
      require(profile.get("contracts").equals(profile.at("/readers/INGESTION"))
          && profile.get("contracts").equals(profile.at("/readers/UDP")),"ROW_COMPATIBILITY");
      basis.put("contract",RowV2.CONTRACT);
      material.put("contract",RowV2.CONTRACT).put("ruleHash",hash(profile)).put("profileHash",hash(source));
      material.set("contracts",profile.required("contracts"));
      basis.set("evidence",profile.required("evidence").deepCopy());
      for (var proof:basis.get("evidence")) RowSchema.V2.part("evidence",proof);
      var configured=profile.required("plan");
      require(!CodelistPractice.present(profile),"CODELIST_PIN");
      if (CodelistPractice.proposed(profile)) {
        CodelistPractice.requireProfile(profile);
        require("SCHEMA".equals(source.path("mode").asText()),"CODELIST_PIN");
      } else RowSchema.V2.part("plan",configured);
      require(!configured.has("change"),"CHANGE_NOT_REQUESTED");
      var fields=new HashSet<String>();
      for (var leaf:configured.get("leaves")) {
        RowV2.access(leaf);
        require(fields.add(leaf.get("field").asText()),"LEAF_COVERAGE");
      }
      require(fields.equals("CSV".equals(source.path("mode").asText())
          ? RowModel.strings(source.at("/projection/header")) : SourceApiSchemaV2.layout(source.get("projection"),true).columns.keySet()),
          "LEAF_COVERAGE");
      basis.set("plan",configured.deepCopy());
      if ("SCHEMA".equals(source.path("mode").asText())) periodicDependencies(basis.get("plan"));
      return basis;
    }
    var evidence = basis.putArray("evidence");
    evidence.addObject().put("id","schema").put("kind","DECLARED").put("ref",source.at("/unitProfileRef/unitRef").asText())
        .put("detail","Tipo dichiarato e descrizioni.");
    evidence.addObject().put("id","lotto").put("kind","DEFERRED").put("ref","lot:next")
        .put("detail","Prima lettura autorizzata.");
    evidence.addObject().put("id","verifica").put("kind","DECLARED").put("ref","schema:"+analysis+":"+basis.get("revision"))
        .put("detail","Proiezione dichiarata dalla fonte.");
    var plan = basis.putObject("plan");
    for (String key : List.of("grain","roots","nodes")) plan.set(key,profile.required(key));
    var group = plan.putArray("groups").addObject().put("id","all").put("scope","LOT").put("action","INCLUDE")
        .put("reason",profile.required("recordReason").textValue());
    group.set("classIri",plan.at("/roots/record"));
    group.set("key",source.at("/projection/key"));
    group.putArray("when");
    var leaves = plan.putArray("leaves");
    var maps = plan.putArray("valueMaps");
    var used = new HashSet<String>();
    var fields = new LinkedHashSet<>(SourceApiSchemaV2.layout(source.get("projection")).columns.keySet());
    for (var rule : profile.required("fields")) {
      require(fields.remove(rule.path("field").textValue()),"LEAF_COVERAGE");
      var leaf = leaves.addObject();
      for (String k : List.of("field","action","reason","reader","target","alternatives","dependsOn","dataAccessLabel",
          "accessReason","valueMapRef")) if (rule.has(k)) leaf.set(k,rule.get(k));
      require(Set.of("OPEN","ANONYMOUS").contains(leaf.path("dataAccessLabel").asText())
          && !leaf.path("accessReason").asText().isBlank(),"ACCESS_POLICY_REQUIRED");
      leaf.put("verdict","INCLUDE".equals(rule.path("action").asText())?"FIT":"ABSTAIN");
      leaf.putArray("evidenceRefs").add("schema");
      if (leaf.has("valueMapRef") && used.add(leaf.get("valueMapRef").asText()))
        maps.add(profile.required("maps").required(leaf.get("valueMapRef").asText()));
    }
    require(fields.isEmpty(),"LEAF_COVERAGE");
    RowSchema.definition("plan",plan);
    return basis;
  }

  static ObjectNode basis(JsonNode model) {
    ObjectNode copy=model.deepCopy();
    copy.remove("result");
    return copy;
  }

  static ObjectNode successor(JsonNode model) {
    var next=basis(model);
    int revision=Math.addExact(model.required("revision").intValue(),1);
    next.put("revision",revision);
    for (var proof : next.required("evidence")) if ("verifica".equals(proof.path("id").asText()))
      ((ObjectNode)proof).put("ref","schema:"+model.get("analysisId").asText()+":"+revision);
    return next;
  }

  static String reading(JsonNode model,int index) {
    var tuple=JSON.createArrayNode().add(model.at("/result/binding/basisHash")).add(index);
    var choices=tuple.addArray();
    for (var leaf : model.at("/plan/leaves")) {
      var choice=leaf.path("alternatives").get(index);
      if (choice!=null) choices.addArray().add(leaf.get("field")).add(choice);
    }
    require(!choices.isEmpty(),"ROW_ALTERNATIVE");
    return hash(tuple);
  }

  static int choice(JsonNode model,String digest) {
    if (model.at("/result/binding/planHash").asText().equals(digest)) return -1;
    int count=0;
    for (var leaf : model.at("/plan/leaves")) count=Math.max(count,leaf.path("alternatives").size());
    for (int i=0;i<count;i++) if (reading(model,i).equals(digest)) return i;
    throw new IllegalArgumentException("ROW_READING");
  }

  // A proposal cannot change an attribution. Only the THS action applies a published alternative.
  static ObjectNode correct(JsonNode model,int index,String answer,UUID receipt) {
    return correct(model,index,answer,receipt,null);
  }

  static ObjectNode correct(JsonNode model,int index,String answer,UUID receipt,JsonNode input) {
    boolean v2=RowV2.is(model);
    if (v2) {
      require(input!=null && !input.path("question").asText().isBlank() && !input.path("source").asText().isBlank()
          && !input.path("fields").isEmpty() && Set.of("ATTESTED","ERROR","UNKNOWN").contains(input.path("kind").asText()),
          "ROW_CHANGE");
      var fields=RowModel.index(model.at("/plan/leaves"),"field");
      for (var field:input.path("fields")) require(field.isTextual() && fields.containsKey(field.textValue()),"ROW_CHANGE");
      if ("UNKNOWN".equals(input.path("kind").asText())) index=-1;
    }
    var next=successor(model);
    var plan=(ObjectNode)next.get("plan");
    var change=plan.putObject("change").put("event","CHANGES_REQUESTED").put("channel","THS")
        .put("kind",index<0?"UNKNOWN":"ATTESTED").put("answer",answer).put("source","ths:row-model:"+receipt)
        .put("question","Confermare la lettura proposta?").put("previousRevision",model.get("revision").intValue())
        .put("previousBasisHash",model.at("/result/binding/basisHash").asText());
    var affected=change.putArray("fields");
    if (v2) {
      for (String k:List.of("kind","source","question")) change.set(k,input.required(k));
      input.required("fields").forEach(affected::add);
    }
    Set<String> selected=v2?RowModel.dependencies(next,model):Set.of();
    boolean applied=false;
    String proof="ths"+next.get("revision").intValue();
    if (index>=0 && (!v2 || "ATTESTED".equals(change.path("kind").asText()))) ((ArrayNode)next.get("evidence")).addObject().put("kind","ATTESTED").put("id",proof)
        .put("ref",change.get("source").asText()).put("detail",answer);
    for (var item : plan.get("leaves")) {
      var leaf=(ObjectNode)item;
      if (index<0) { if (!v2) affected.add(leaf.get("field")); continue; }
      if (v2 && !selected.contains(leaf.get("field").asText())) continue;
      var alternative=leaf.path("alternatives").get(index);
      if (alternative==null) continue;
      require(leaf.has("target") && alternative.has("target"),"ROW_ALTERNATIVE");
      var reverse=alternative.deepCopy();
      ((ObjectNode)reverse).set("target",leaf.get("target"));
      ((ObjectNode)reverse).put("fact",leaf.get("reason").asText());
      ((ArrayNode)leaf.get("alternatives")).set(index,reverse);
      applied=true;
      leaf.set("target",alternative.get("target"));
      leaf.put("reason",answer);
      if (!v2 || "ATTESTED".equals(change.path("kind").asText())) ((ArrayNode)leaf.get("evidenceRefs")).add(proof);
      if (!v2) affected.add(leaf.get("field"));
    }
    require(!affected.isEmpty() && (index<0 || applied),"ROW_ALTERNATIVE");
    change.set("recheck",JSON.valueToTree(RowModel.dependencies(next,model)));
    change.set("newCollisions",RowModel.collisions(next,model));
    RowModel.checkChange(next,model);
    if (v2) RowSchema.csvPlan(next,false); else RowSchema.definition("plan",plan);
    return next;
  }
}
