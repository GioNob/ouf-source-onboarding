package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Build the executable subset from the authenticated model. Native pins come from the publication. */
final class MappingBundleCompiler {
  record Publication(JsonNode scope, String onboardingVersionId, String configurationHash, long configRevision,
                     String generation, String sourceSchemaRef, String authorityPolicyRef, String changeRepresentationProfile,
                     JsonNode projections) {}

  static ObjectNode compile(JsonNode model,JsonNode manifest,Publication p) {
    return compile(model,manifest,p,false);
  }

  static ObjectNode compile(JsonNode model,JsonNode manifest,Publication p,boolean enabled) {
    return compile(model,manifest,p,enabled,false);
  }

  static ObjectNode compile(JsonNode model,JsonNode manifest,Publication p,boolean enabled,boolean links) {
    require(RowV2.is(model),"ROW_CONTRACT");
    boolean local=enabled && RowLocalKey.present(model);
    RowModel.validate(model,manifest,local);
    if(local) require("FULL_SNAPSHOT".equals(p.changeRepresentationProfile),"ROW_EXECUTION_PINS");
    var result=model.required("result");
    var source=model.required("source");
    var plan=model.required("plan");
    var status="SCHEMA".equals(source.path("mode").asText())?"ATTESA_LOTTO":"PASS";
    require(status.equals(result.path("status").asText()) && result.has("approval"),"NOT_APPROVED");
    require(model.get("tenant").equals(p.scope.get("tenant")) && source.get("sourceId").equals(p.scope.get("sourceId")),
        "BUNDLE_SCOPE");
    require(p.authorityPolicyRef!=null && !p.authorityPolicyRef.isBlank(),"ACCESS_POLICY_REQUIRED");
    var b=JSON.createObjectNode().put("contract",RowV2.BUNDLE).put("onboardingVersionId",p.onboardingVersionId)
        .put("configurationHash",p.configurationHash).put("generation",p.generation)
        .put("authorityPolicyRef",p.authorityPolicyRef).put("changeRepresentationProfile",p.changeRepresentationProfile);
    b.set("configRevision",RowDecimal.exact(LongNode.valueOf(p.configRevision)));
    b.set("scope",p.scope);
    var m=b.putObject("model");
    for (String k:List.of("contract","analysisId","revision","catalog")) m.set(k,model.required(k));
    for (String k:List.of("binding","status","approval")) m.set(k,result.required(k));
    var s=b.putObject("source").put("sourceSchemaRef",p.sourceSchemaRef);
    for (String k:List.of("mode","schemaHash","schemaVersion","unitProfileRef")) s.set(k,source.required(k));
    for (String k:List.of("roots","groups","valueMaps")) b.set(k,plan.required(k));
    var live=new HashSet<String>();
    live.add("record");
    var nodes=RowModel.index(plan.get("nodes"),"id");
    var include=b.putArray("include");
    boolean readers=RowCsvReaderBinding.present(model);
    var ordinals=new HashMap<String,Integer>();
    if (readers) for (var field:source.at("/projection/header")) ordinals.put(field.asText(),ordinals.size());
    for (var leaf:plan.get("leaves")) if ("INCLUDE".equals(leaf.path("action").asText())) {
      ObjectNode copy=leaf.deepCopy();
      copy.putArray("alternatives");
      if (CodelistPractice.verified(copy)) {
        var c=(ObjectNode)copy.required("codelist");
        c.remove("evidenceRef");
        c.set("approval",approval(result.required("approval")));
        if (CodelistCsvV2.PUBLISHED.equals(c.path("contract").asText())) {
          require("CSV".equals(source.path("mode").asText()) && p.generation.equals(c.at("/rule/generation").asText()),"CODELIST_PIN");
          RowSchema.CodesV2.BUNDLE.descriptor(c);
        } else RowSchema.Codes.RULE.verify(c);
      }
      if (readers && Set.of("INTEGER_V1","DATE_ISO_V1").contains(copy.path("reader").asText())) {
        var ordinal=ordinals.get(copy.path("field").asText());
        require(ordinal!=null && copy.path("evidenceRefs").equals(JSON.valueToTree(List.of(
            "file",RowCsvReaderBinding.MARKER,"assessment-"+ordinal,"reader-"+ordinal))),RowCsvReaderProofs.BINDING);
      }
      include.add(copy);
      String id=leaf.at("/target/node").asText();
      while (live.add(id) && nodes.containsKey(id)) id=nodes.get(id).get("parent").asText();
    }
    var selected=b.putArray("nodes");
    nodes.forEach((id,n) -> { if (live.contains(id)) selected.add(n); });
    var obligations=b.putArray("obligations");
    for (var rule:result.get("rules")) if ("DEFERRED".equals(rule.path("status").asText())) {
      require(Set.of("INGESTION","UDP").contains(rule.path("owner").asText()),"UNKNOWN_OWNER");
      obligations.add(rule);
    }
    var projections=b.putArray("projections");
    var types=new HashSet<String>();
    plan.get("roots").fields().forEachRemaining(e -> {
      if (live.contains(e.getKey())) project(p,projections,types,e.getKey(),0,e.getValue(),"SOURCE");
    });
    for (var n:selected) {
      int i=0;
      for (var step:n.get("path")) project(p,projections,types,n.get("id").asText(),++i,step.get("classIri"),
          step.get("key").isEmpty()?"OCCURRENCE":"CANONICAL_KEY");
    }
    require(p.projections.size()==projections.size(),"PROJECTION_SET");
    var checks=b.putObject("verification").put("preRun","CHECK_BINDINGS_V1");
    checks.putArray("warn").add("REQUIRED").add("TYPE").add("FORMAT").add("ENUM").add("UNRESOLVED_CODE");
    checks.putArray("blockScope").add("INCOMPATIBLE_DRIFT").add("UNUSABLE_IDENTITY");
    if (links) {
      require(RowCsvLinks.labels(b,true).containsValue("OPEN"),RowCsvLinks.INVALID);
      b.put(RowCsvLinks.FIELD,true);
    }
    b.put("bundleHash",hash(b));
    RowSchema.csvBundle(b,local);
    return b.deepCopy();
  }

  private static void project(Publication p,ArrayNode output,Set<String> types,String id,int step,JsonNode cls,String strategy) {
    var pin=p.projections.path(output.size());
    var type=pin.path("typeCode").asText();
    require(types.add(type) && (!id.equals("record") || type.equals(p.scope.path("typeCode").asText())),"PROJECTION_SET");
    var expected=output.addObject().put("node",id).put("step",step).put("typeCode",type)
        .put("resolutionStrategy",strategy).put("onNoMatch","CANONICAL_KEY".equals(strategy)?"QUARANTINE_RELATION":"NONE");
    expected.set("classIri",cls);
    require(expected.equals(pin),"PROJECTION_RULE");
  }

  static void verify(JsonNode bundle,JsonNode model,JsonNode manifest,Publication p) {
    verify(bundle,model,manifest,p,false);
  }

  static void verify(JsonNode bundle,JsonNode model,JsonNode manifest,Publication p,boolean enabled) {
    verify(bundle,model,manifest,p,enabled,false);
  }

  static void verify(JsonNode bundle,JsonNode model,JsonNode manifest,Publication p,boolean enabled,boolean links) {
    RowSchema.csvBundle(bundle,enabled && RowLocalKey.present(model));
    ObjectNode unsigned=bundle.deepCopy();
    var digest=unsigned.remove("bundleHash");
    require(hash(unsigned).equals(digest.textValue()),"BUNDLE_HASH");
    require(compile(model,manifest,p,enabled,links).equals(bundle),"MODEL_PROJECTION");
  }
  static ObjectNode approval(JsonNode decision) {
    ObjectNode approval=decision.deepCopy();
    var receipt=approval.required("receiptRef").asText();
    require(receipt.startsWith("ths:row-model:"),"STALE_APPROVAL");
    return approval.put("decisionId",UUID.fromString(receipt.substring("ths:row-model:".length())).toString())
        .put("decision","APPROVE").put("delegateAdditiveUpdates",false);
  }
}
