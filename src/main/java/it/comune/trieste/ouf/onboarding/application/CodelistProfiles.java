package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** A selected profile is a pin, never a list of fallback choices. */
final class CodelistProfiles {
  static final String V2="ouf.codelist.v2";
  static final String V3="ouf.codelist.v3";
  static boolean jointProfile(String profile) { return V2.equals(profile) || V3.equals(profile); }
  static boolean third(JsonNode message) { return message!=null && V3.equals(message.at("/extensions/0").textValue()); }
  static String version(JsonNode message) { return third(message)?V3:V2; }
  static boolean enabled(RowSemantic service,JsonNode pin) {
    return third(pin)?service.thirdEnabled():service.jointEnabled();
  }
  static RowSemantic.Release catalog(RowSemantic service,JsonNode selection,String tenant,boolean typed,boolean queued) {
    return third(selection)?service.thirdCatalog(tenant,typed,queued):service.jointCatalog(tenant,typed,queued);
  }
  enum Stage { PIN, VERIFY, CHECK, INSTALL, GRANT }

  static void requireVersion(JsonNode message,String selected) {
    require(message!=null && message.isObject(),"ROW_COMPATIBILITY");
    var extensions=message.path("extensions");
    for (var profile:extensions)
      if (profile.asText().startsWith("ouf.codelist."))
        require(selected.equals(profile.asText()),"CODELIST_VERSION_UNSUPPORTED");
    require(JSON.createArrayNode().add(selected).equals(extensions),"ROW_COMPATIBILITY");
  }

  static void negotiate(Stage stage,JsonNode message,String pinned,boolean supportsV2) {
    negotiate(stage,message,pinned,supportsV2,false);
  }

  static void negotiate(Stage stage,JsonNode message,String pinned,boolean supportsV2,boolean supportsV3) {
    require(CodelistPractice.PROFILE.equals(pinned) || (supportsV2 && V2.equals(pinned)) || (supportsV3 && V3.equals(pinned)),
        "CODELIST_VERSION_UNSUPPORTED");
    requireVersion(message,pinned);
    (V3.equals(pinned)?RowSchema.CodesV3.V3:RowSchema.CodesV2.V2).part("negotiation",message);
    require(stage.name().equals(message.path("stage").asText()),"CODELIST_STAGE_MISMATCH");
  }

  static boolean joint(JsonNode message) {
    return message!=null && jointProfile(message.at("/extensions/0").textValue());
  }

  static String profile(JsonNode model) {
    if (model==null) return null;
    String result=null;
    for (var leaf:model.has("include")?model.path("include"):model.at("/plan/leaves")) {
      if (!CodelistPractice.verified(leaf)) continue;
      String next=CodelistCsvV2.PUBLISHED3.equals(leaf.at("/codelist/contract").asText())?V3:
          CodelistCsvV2.PUBLISHED.equals(leaf.at("/codelist/contract").asText())?V2:CodelistPractice.PROFILE;
      require(result==null || next.equals(result),"CODELIST_VERSION_UNSUPPORTED");
      result=next;
    }
    return result;
  }

  static void attach(com.fasterxml.jackson.databind.node.ObjectNode message,JsonNode model) {
    String selected=profile(model);
    if (selected!=null) {
      if (message.has("extensions")) requireVersion(message,selected);
      message.putArray("extensions").add(selected);
    }
  }

  static void expect(JsonNode message,String selected) {
    if (selected!=null || message.has("extensions"))
      requireVersion(message,selected==null?CodelistPractice.PROFILE:selected);
    require((selected!=null)==message.has("extensions"),"ROW_COMPATIBILITY");
  }

  static String selected(JsonNode message) {
    if (!message.has("extensions")) return null;
    String profile=joint(message)?version(message):CodelistPractice.PROFILE;
    requireVersion(message,profile);
    return profile;
  }

  static void checkCandidate(JsonNode candidate,boolean install) {
    var mapping=candidate.path("mapping");
    var model=candidate.at("/evidence/model");
    String profile=profile(mapping);
    require(java.util.Objects.equals(profile,profile(model)),"CODELIST_VERSION_UNSUPPORTED");
    for (String part:List.of("publication","evidence")) expect(candidate.path(part),profile);
    if (jointProfile(profile)) {
      var unsigned=mapping.<com.fasterxml.jackson.databind.node.ObjectNode>deepCopy();
      var digest=unsigned.remove("bundleHash");
      require(digest!=null && hash(unsigned).equals(digest.textValue()) && digest.equals(candidate.at("/evidence/bundleHash"))
          && RowModel.binding(model).equals(mapping.at("/model/binding"))
          && mapping.at("/model/approval").equals(model.at("/result/approval"))
          && mapping.at("/model/approval/receiptRef").asText().startsWith("ths:row-model:"),"CODELIST_PIN");
      require("CSV".equals(mapping.at("/source/mode").textValue())
          && mapping.required("generation").equals(candidate.at("/evidence/generation")),"CODELIST_PIN");
      var fields=RowModel.index(model.at("/plan/leaves"),"field");
      var maps=RowModel.index(mapping.required("valueMaps"),"valueMapRef");
      var checked=new java.util.HashSet<String>();
      for (var leaf:mapping.required("include")) if (CodelistPractice.verified(leaf)) {
        var original=fields.get(leaf.required("field").asText());
        var published=RowSchema.CodesV2.BUNDLE.descriptor(leaf.required("codelist"));
        require(original!=null && published.equals(RowSchema.CodesV2.MODEL.descriptor(original.required("codelist")))
            && MappingBundleCompiler.approval(model.at("/result/approval")).equals(leaf.at("/codelist/approval"))
            && mapping.get("generation").equals(leaf.at("/codelist/rule/generation")),"CODELIST_PIN");
        CodelistCsvV2.binding(leaf,maps.get(leaf.path("valueMapRef").asText()),model.at("/catalog/publicationSetId"));
        require(checked.add(leaf.get("field").asText()),"CODELIST_PIN");
      }
      for (var leaf:fields.values()) if (CodelistPractice.verified(leaf))
        require(checked.contains(leaf.get("field").asText()),"CODELIST_PIN");
    }
    if (install) {
      var proofs=candidate.at("/evidence/attestations");
      if (profile!=null) require(proofs.isArray() && proofs.size()==2,"ROW_COMPATIBILITY");
      for (var proof:proofs) expect(proof,profile);
      if (jointProfile(profile)) RowGateway.verify(proofs,mapping);
    }
  }
}
