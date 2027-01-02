package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** The proposal is replaced before validating or hashing the executable basis. */
final class CodelistPractice {
  static final class Abstention extends IllegalArgumentException {
    /** The first column in plan order, the only one the closed exchange carries. */
    final ObjectNode summary;
    final List<ObjectNode> all;
    CsvContinuation csv;
    Abstention forPractice(CsvContinuation csv) { this.csv=csv; return this; }

    Abstention(ObjectNode summary) { this(List.of(summary)); }
    Abstention(List<ObjectNode> all) {
      super("CODELIST_ABSTAIN");
      this.all=List.copyOf(all);
      summary=this.all.getFirst();
    }
    Set<String> fields() {
      var fields=new HashSet<String>();
      for (var item:all) if (item.path("field").isTextual()) fields.add(item.get("field").textValue());
      return fields;
    }
  }

  static final String PROFILE="ouf.codelist.v1";
  static final String PROPOSAL="ouf.codelist.proposal.v1";

  static boolean verified(JsonNode leaf) {
    if (CodelistCsvV2.published(leaf.at("/codelist/contract").textValue())) {
      CodelistCsvV2.identity(leaf.at("/codelist/rule"));
      return true;
    }
    requireLegacy(leaf.path("codelist"));
    return "ouf.codelist.rule.v1".equals(leaf.at("/codelist/contract").asText());
  }

  static void requireLegacy(JsonNode document) {
    String contract=document.path("contract").asText();
    require(!contract.startsWith("ouf.codelist.") || contract.endsWith(".v1"),"CODELIST_VERSION_UNSUPPORTED");
  }

  static boolean present(JsonNode model) {
    return CodelistProfiles.profile(model)!=null;
  }

  static boolean proposed(JsonNode basis) {
    boolean found=false;
    for (var leaf:basis.at("/plan/leaves")) {
      requireLegacy(leaf.path("codelist"));
      found |= PROPOSAL.equals(leaf.at("/codelist/contract").asText());
    }
    return found;
  }

  static void negotiate(ObjectNode message) {
    if (message.has("extensions")) requireProfile(message);
    message.putArray("extensions").add(PROFILE);
  }

  static void requireProfile(JsonNode message) {
    CodelistProfiles.requireVersion(message,PROFILE);
  }

  static void dependencies(JsonNode proposal,JsonNode deps) {
    var required=new HashSet<String>();
    for (String path:List.of("/match/descriptionField","/validity/field")) {
      var field=proposal.at(path);
      if (field.isTextual()) require(required.add(field.asText()),"INPUT_DEPENDENCY");
    }
    require(!required.contains(proposal.path("field").asText()) && required.equals(RowModel.strings(deps))
        && required.size()==deps.size(),"INPUT_DEPENDENCY");
  }

  static void binding(JsonNode leaf,JsonNode map,JsonNode publication) {
    if (CodelistCsvV2.published(leaf.at("/codelist/contract").textValue())) {
      CodelistCsvV2.binding(leaf,map,publication);
      return;
    }
    var c=leaf.required("codelist");
    var rule=c.required("rule");
    var vocab=rule.required("vocabulary");
    var suffix="@"+publication.asText();
    require(map!=null && "INDEX_REF".equals(map.at("/definition/kind").asText())
        && !map.at("/definition").has("entries")
        && "VALUE_MAP_V2".equals(leaf.path("reader").asText())
        && "CONCEPT".equals(leaf.at("/target/role").asText())
        && rule.required("field").equals(leaf.get("field"))
        && rule.required("propertyIri").equals(leaf.at("/target/propertyIri"))
        && rule.required("node").equals(leaf.at("/target/node"))
        && publication.equals(rule.get("publicationSetId"))
        && rule.required("valueMapRef").equals(leaf.get("valueMapRef"))
        && leaf.get("valueMapRef").equals(map.get("valueMapRef"))
        && leaf.get("valueMapRef").asText().endsWith(suffix)
        && (vocab.required("schemeIri").asText()+suffix).equals(map.path("targetVocabulary").asText())
        && map.get("targetVocabulary").equals(map.at("/definition/targetVocabulary"))
        && vocab.required("indexHash").equals(map.at("/definition/indexHash"))
        && vocab.required("indexRef").equals(map.at("/definition/indexRef"))
        && hash(map.get("definition")).substring(7).equals(map.path("definitionSha256").asText())
        && hash(rule).equals(c.path("ruleHash").asText()),"CODELIST_PIN");
    dependencies(rule,leaf.required("dependsOn"));
  }

  // The caller only knows the hash of the proposal it sent. Verification adds the rule,
  // so the stored change must refer to the verified basis of the same revision.
  static void previousBasis(JsonNode proposed,JsonNode prior,String proposalHash) {
    if (prior==null || !present(prior)) return;
    previousHash(proposed,prior,proposalHash);
  }

  static void previousHash(JsonNode proposed,JsonNode prior,String proposalHash) {
    if (proposed.at("/plan/change") instanceof ObjectNode change
        && change.path("previousRevision").equals(prior.get("revision"))
        && proposalHash.equals(change.path("previousBasisHash").textValue()))
      change.set("previousBasisHash",RowModel.binding(prior).get("basisHash"));
  }

  static ObjectNode candidate(JsonNode proposal,JsonNode evidence,JsonNode receipt,JsonNode rule) {
    RowSchema.Codes.PROPOSAL.verify(proposal);
    var summary=CodelistEvidence.validate(evidence,receipt);
    require(summary.at("/distinct/matched").asLong()>0 && summary.at("/rows/matched").asLong()>0
        && (summary.at("/distinct/unmatched").asLong()>0?"VERIFIED_PARTIAL":"VERIFIED")
            .equals(summary.path("status").asText()),"CODELIST_ABSTAIN");
    require(proposal.get("field").equals(evidence.get("field"))
        && proposal.get("schemeIri").equals(rule.at("/vocabulary/schemeIri"))
        && hash(rule).equals(receipt.path("ruleHash").asText()),"CODELIST_PIN");
    for (String key:List.of("field","node","propertyIri","rangeIri","match","normalization","validity"))
      require(proposal.required(key).equals(rule.get(key)),"CODELIST_PIN");
    dependencies(proposal,proposal.required("dependsOn"));
    var c=JSON.createObjectNode().put("contract","ouf.codelist.rule.v1").put("ruleHash",hash(rule));
    c.set("rule",rule);
    c.set("evidenceRef",evidence.required("evidenceRef"));
    c.putObject("verification").put("receiptHash",hash(receipt)).set("assessmentRef",receipt.required("assessmentRef"));
    RowSchema.Codes.MODEL.part("codelist",c);
    return c;
  }

  // Every revision gets its own rule version, hash and receipt. What the person decides
  // on is the content of the rule, so compare that and nothing derived from the revision.
  static JsonNode decision(JsonNode leaf) {
    var codelist=(ObjectNode)leaf.required("codelist").deepCopy();
    codelist.remove(List.of("verification","evidenceRef","ruleHash"));
    ((ObjectNode)codelist.required("rule")).remove("ruleVersion");
    return codelist;
  }

  static void copyVerification(ObjectNode next,JsonNode checked) {
    var refreshed=RowModel.index(checked.at("/plan/leaves"),"field");
    for (var item:next.at("/plan/leaves")) if (verified(item)) {
      var updated=refreshed.get(item.get("field").asText());
      require(updated!=null && decision(updated).equals(decision(item)),"CODELIST_REVERIFY_REQUIRED");
      ((ObjectNode)item).set("codelist",updated.required("codelist"));
    }
  }

  static void applyProposals(ObjectNode basis,JsonNode proposals) {
    require(proposals.isArray() && !proposals.isEmpty(),"ROW_ARGUMENTS");
    var fields=RowModel.index(basis.at("/plan/leaves"),"field");
    var seen=new HashSet<String>();
    for (var p:proposals) {
      RowSchema.Codes.PROPOSAL.verify(p);
      var field=p.get("field").asText();
      var leaf=(ObjectNode)fields.get(field);
      require(leaf!=null && seen.add(field) && !leaf.has("valueMapRef") && !leaf.has("constructor")
          && !leaf.has("nativeList") && !leaf.has("transformations")
          && "CONCEPT".equals(leaf.at("/target/role").asText())
          && p.get("propertyIri").equals(leaf.at("/target/propertyIri"))
          && p.get("node").equals(leaf.at("/target/node")),"CODELIST_PIN");
      leaf.put("reader","VALUE_MAP_V2");
      leaf.set("dependsOn",p.get("dependsOn"));
      leaf.set("codelist",p);
    }
  }

  static void reset(ObjectNode basis) { reset(basis,null); }

  /** What the person chose, before Semantic verifies the lists. The proof of a list names its revision, so it always changes. */
  static ObjectNode unverified(ObjectNode basis,JsonNode saved) {
    var copy=basis.deepCopy();
    // A model that already holds the proposals is returned as it is: the decision is checked before and after.
    for (var leaf:copy.at("/plan/leaves")) if (saved!=null && CodelistCsvV2.published(leaf.at("/codelist/contract").textValue())) {
      reset(copy,saved);
      break;
    }
    return copy;
  }

  // The v2 rule may omit offered inputs, so only the saved intent can be replayed.
  static void reset(ObjectNode basis,JsonNode saved) {
    var maps=(ArrayNode)basis.at("/plan/valueMaps");
    for (int i=maps.size()-1;i>=0;i--)
      if ("INDEX_REF".equals(maps.get(i).at("/definition/kind").asText())) maps.remove(i);
    for (var item:basis.at("/plan/leaves")) if (verified(item)) {
      var leaf=(ObjectNode)item;
      var rule=leaf.at("/codelist/rule");
      if (CodelistCsvV2.published(leaf.at("/codelist/contract").textValue())) {
        require(saved!=null,"CODELIST_PIN");
        var entry=saved.required(leaf.required("field").asText());
        var proposal=entry.required("proposal");
        CodelistCsvV2.descendant(proposal,rule);
        leaf.set("codelist",proposal.deepCopy());
        leaf.set("dependsOn",entry.required("dependsOn").deepCopy());
        leaf.remove("valueMapRef");
        continue;
      }
      var proposal=JSON.createObjectNode().put("contract",PROPOSAL);
      for (String key:List.of("field","node","propertyIri","rangeIri","match","normalization","validity"))
        proposal.set(key,rule.required(key));
      proposal.set("schemeIri",rule.at("/vocabulary/schemeIri"));
      proposal.set("dependsOn",leaf.required("dependsOn"));
      leaf.remove("valueMapRef");
      leaf.set("codelist",proposal);
    }
  }

  private static Map<String,JsonNode> validatedFields(ObjectNode basis,JsonNode source,JsonNode columns) {
    var fields=RowModel.index(basis.at("/plan/leaves"),"field");
    var layout=columns==null?SourceApiSchemaV2.layout(source.required("projection"),true):RowModel.csv(source);
    for (var item:fields.values()) if (item.has("codelist")) {
      var leaf=(ObjectNode)item;
      var proposal=leaf.required("codelist");
      RowSchema.Codes.PROPOSAL.verify(proposal);
      var field=proposal.get("field").asText();
      require(leaf.required("field").equals(proposal.get("field")) && "INCLUDE".equals(leaf.path("action").asText())
          && layout.columns.containsKey(field) && !leaf.has("valueMapRef")
          && proposal.required("dependsOn").equals(leaf.get("dependsOn"))
          && proposal.get("propertyIri").equals(leaf.at("/target/propertyIri"))
          && proposal.get("node").equals(leaf.at("/target/node")),"CODELIST_PIN");
      dependencies(proposal,leaf.get("dependsOn"));
      for (String dep:RowModel.strings(leaf.get("dependsOn")))
        require(fields.containsKey(dep) && "INCLUDE".equals(fields.get(dep).path("action").asText())
            && layout.contexts.get(field).equals(layout.contexts.get(dep)),"INPUT_DEPENDENCY");
    }
    return fields;
  }

  record Readers(String batch,UUID analysis,Integer revision) {}

  static ArrayNode verifyCsv(ObjectNode basis,ObjectNode pin,JsonNode columns,RowSemantic semantic,
                             Runnable authority,Readers readers) {
    if (CodelistProfiles.joint(pin)) return CodelistCsvV2.verify(basis,pin,columns,semantic,authority,readers);
    requireProfile(pin);
    return verifyCsv(basis,UUID.fromString(pin.required("practiceRef").asText()),pin.required("version").asInt(),
        pin.required("generation"),columns,pin.required("observedDate").asText(),semantic,authority,readers);
  }

  static ArrayNode verifyCsv(ObjectNode basis,UUID practice,int pin,JsonNode generation,JsonNode columns,
      String observation,RowSemantic semantic,Runnable authority,Readers readers) {
    return verify(basis,practice,pin,generation,Objects.requireNonNull(columns),observation,semantic,authority,null,readers);
  }

  static ArrayNode verify(ObjectNode basis,UUID practice,int pin,JsonNode generation,JsonNode columns,
      String observation,RowSemantic semantic,Runnable authority,CodelistFirstLot.Authority api) {
    return verify(basis,practice,pin,generation,columns,observation,semantic,authority,api,null);
  }

  private static ArrayNode verify(ObjectNode basis,UUID practice,int pin,JsonNode generation,JsonNode columns,
      String observation,RowSemantic semantic,Runnable authority,CodelistFirstLot.Authority api,Readers readers) {
    require(semantic.codesEnabled(),"ROW_COMPATIBILITY");
    var receipts=JSON.createArrayNode();
    var maps=(ArrayNode)basis.required("plan").required("valueMaps");
    var known=RowModel.index(maps,"valueMapRef");
    var source=basis.required("source");
    var fields=validatedFields(basis,source,columns);
    JsonNode first=null;
    for (var item:fields.values()) if (item.has("codelist")) {
      var leaf=(ObjectNode)item;
      var proposal=leaf.required("codelist");
      var field=proposal.get("field").asText();
      var context=CodelistEvidence.context(basis,practice,pin,generation,field);
      authority.run();
      require(context.path("pinVersion").asInt()>0 && context.path("revision").asInt()>0
          && observation!=null && !observation.isBlank(),"CODELIST_PIN");
      var checkpoint=semantic.checkpoint(context,proposal,columns==null,observation);
      var evidence=columns==null?CodelistFirstLot.read(semantic,context,proposal,source,observation,checkpoint,api)
          :CodelistEvidence.csv(context,source,proposal,columns,observation);
      RowSchema.Codes.EVIDENCE.verify(evidence);
      if (columns==null) {
        if (first!=null) for (String key:List.of("lotRef","inputHash","epoch"))
          require(first.required(key).equals(evidence.get(key)),"CODELIST_LOT_DRIFT");
        first=evidence;
      }
      var unit=source.required("unitProfileRef");
      var request=JSON.createObjectNode().put("contract",PROFILE);
      for (String k:List.of("profileId","profileVersion")) request.set(k,unit.required(k));
      negotiate(request);
      request.set("sourceId",source.get("sourceId"));
      request.set("proposal",proposal);
      if (readers!=null) {
        request.set("practiceRef",context.required("practiceRef"));
        request.set("analysisId",context.required("analysisId"));
        request.put("batchId",readers.batch()).put("expectedRevision",readers.revision());
        RowCsvReaderBinding.check(request,practice,readers.batch(),readers.analysis(),readers.revision());
      }
      String tenant=basis.required("tenant").asText();
      String digest=hash(evidence);
      checkpoint.advance(evidence,digest,checkpoint.offset(),"VERIFYING");
      ObjectNode reply;
      if (columns==null) {
        request.set("evidence",evidence);
        authority.run();
        reply=semantic.codelist(tenant,request);
      } else reply=CodelistEvidence.exchange(tenant,request,evidence,digest,checkpoint,semantic,authority);
      authority.run();
      if (reply.has("extensions")) requireProfile(reply);
      for (String part:List.of("summary","receipt","candidate")) requireLegacy(reply.path(part));
      require(reply.path("summary").isObject(),"CODELIST_ABSTENTION");
      var summary=CodelistEvidence.coverage(evidence,(ObjectNode)reply.required("summary"));
      if (!reply.has("receipt")) {
        require(reply.size()==1 && Set.of("AMBIGUOUS_SCHEME","INCOMPATIBLE","STALE").contains(summary.path("status").asText()),
            "CODELIST_ABSTENTION");
        require(summary.at("/rows/matched").asLong()==0 && summary.at("/distinct/matched").asLong()==0,"CODELIST_COVERAGE");
        checkpoint.advance(evidence,digest,checkpoint.offset(),"ABSTAINED");
        throw new Abstention(summary);
      }
      var receipt=reply.required("receipt");
      require(summary.equals(CodelistEvidence.summary(receipt)),"CODELIST_COVERAGE");
      if (!Set.of("VERIFIED","VERIFIED_PARTIAL").contains(receipt.path("status").asText())) {
        require(reply.size()==2,"CODELIST_ABSTENTION");
        CodelistEvidence.validate(evidence,receipt);
        checkpoint.advance(evidence,digest,checkpoint.offset(),"ABSTAINED");
        throw new Abstention(CodelistEvidence.summary(receipt));
      }
      var descriptor=reply.required("descriptor");
      RowSchema.Codes.MODEL.part("valueMap",descriptor);
      var checked=candidate(proposal,evidence,receipt,reply.required("candidate").required("rule"));
      require(reply.size()==4 && checked.equals(reply.get("candidate"))
          && descriptor.required("revisionId").equals(checked.at("/rule/vocabulary/revisionId")),"CODELIST_PIN");
      leaf.set("codelist",checked);
      leaf.set("valueMapRef",descriptor.required("valueMapRef"));
      binding(leaf,descriptor,basis.at("/catalog/publicationSetId"));
      var old=known.putIfAbsent(descriptor.get("valueMapRef").asText(),descriptor);
      if (old==null) maps.add(descriptor);
      else require(old.equals(descriptor),"CODELIST_PIN");
      checkpoint.advance(evidence,digest,checkpoint.offset(),"VERIFIED");
      receipts.add(receipt);
    }
    return receipts;
  }
}
