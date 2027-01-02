package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;

final class RowCodelist {
  private static final Set<String> RESPONSE=Set.of("assessmentRef","matched","unmatched","ambiguous","rejected","candidate");

  static ObjectNode request(JsonNode bundle,JsonNode leaf,JsonNode review,ArrayNode values) {
    var c=leaf.required("codelist");
    require(leaf.get("field").equals(review.get("field")) && !values.isEmpty(),"VALUE_EVIDENCE_MISSING");
    var distinct=population(values,"PAIR".equals(c.path("criterion").asText()),true);
    require(hash(distinct).equals(review.required("distinctHash").asText()),"VALUE_EVIDENCE_MISSING");
    var request=JSON.createObjectNode();
    request.set("analysisId",bundle.at("/model/analysisId"));
    request.set("sourceId",bundle.at("/scope/sourceId"));
    request.set("profileHash",bundle.at("/model/binding/profileHash"));
    request.set("catalog",bundle.at("/model/catalog"));
    request.set("generation",bundle.required("generation"));
    request.set("field",leaf.get("field"));
    for (String key:List.of("propertyIri","criterion","period")) request.set(key,c.required(key));
    request.set("values",values);
    require(canonical(request).getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=MAX_BYTES,"ROW_SIZE");
    return request;
  }

  private static String clean(JsonNode value) {
    require(value.isTextual(),"VALUE_EVIDENCE_MISSING");
    var text=value.asText().replaceAll("(?U)^\\s+|\\s+$","");
    require(!text.isEmpty(),"VALUE_EVIDENCE_MISSING");
    return text;
  }

  static ArrayNode population(ArrayNode values,boolean pair,boolean counted) {
    var codes=JSON.createArrayNode();
    String last=null,description=null;
    for (var item:values) {
      String code=clean(item.path("code"));
      String desc=pair?clean(item.path("description")):"";
      var count=item.path("count");
      require(code.equals(item.path("code").asText()) && (!pair || desc.equals(item.path("description").asText()))
          && (last==null || last.compareTo(code)<0 || last.equals(code) && pair && description.compareTo(desc)<0)
          && (!counted || count.isIntegralNumber() && count.canConvertToLong() && count.longValue()>0)
          && item.size()==1+(pair?1:0)+(counted?1:0),"VALUE_EVIDENCE_MISSING");
      if (!code.equals(last)) codes.add(code);
      last=code;
      description=desc;
    }
    require(!codes.isEmpty(),"VALUE_EVIDENCE_MISSING");
    return codes;
  }

  private static ArrayNode relation(JsonNode basis,JsonNode profile,JsonNode leaf,JsonNode generation) {
    var c=leaf.required("codelist");
    var proof=profile.path("pairRelations").path(leaf.path("field").asText());
    var source=basis.required("source");
    var id=c.required("evidenceRef").asText();
    var evidence=RowModel.index(basis.required("evidence"),"id").get(id);
    require(proof.path("authorized").isBoolean() && proof.path("authorized").booleanValue()
        && evidence!=null && "ATTESTED".equals(evidence.path("kind").asText())
        && RowModel.strings(leaf.required("evidenceRefs")).contains(id)
        && evidence.required("ref").equals(proof.get("ref")) && !id.equals(proof.path("ref").asText())
        && proof.path("values").isArray()
        && hash(proof.get("values")).equals(proof.path("pairsHash").asText())
        && hash(source).equals(proof.path("profileHash").asText())
        && generation.equals(proof.get("generation")) && basis.required("catalog").equals(proof.get("catalog"))
        && source.required("sourceId").equals(proof.get("sourceId"))
        && source.required("unitProfileRef").equals(proof.get("unitProfileRef"))
        && leaf.required("field").equals(proof.get("field"))
        && leaf.required("valueMapRef").equals(proof.get("valueMapRef")),"PAIR_EVIDENCE");
    for (var k:List.of("descriptionField","evidenceRef","propertyIri","period","rangeIri","branch","level","edition","sentinels"))
      require(c.required(k).equals(proof.get(k)),"PAIR_EVIDENCE");
    return (ArrayNode)proof.get("values");
  }

  static ObjectNode pairEvidence(JsonNode basis,JsonNode profile,JsonNode leaf,JsonNode generation) {
    var values=relation(basis,profile,leaf,generation);
    var field=leaf.required("field").asText();
    ObjectNode out=profile.required("pairRelations").required(field).deepCopy();
    var layout=SourceApiSchemaV2.layout(basis.at("/source/projection"),true);
    var desc=out.required("descriptionField").asText();
    require(layout.contexts.containsKey(field) && layout.contexts.get(field).equals(layout.contexts.get(desc)),
        "PAIR_FIELD");
    out.set("enum",layout.columns.get(field).required("enum"));
    out.set("descriptionEnum",layout.columns.get(desc).required("enum"));
    out.set("context",JSON.valueToTree(new TreeSet<>(layout.contexts.get(field))));
    require(population(values,true,false).size()==values.size(),"PAIR_EVIDENCE");
    return out;
  }

  private static ArrayNode fileValues(JsonNode columns,String field,String description) {
    var codes=columns.required(field);
    var counts=new TreeMap<String,TreeMap<String,Integer>>();
    var descriptions=description==null?null:columns.required(description);
    require(descriptions==null || descriptions.size()==codes.size(),"PAIR_FIELD");
    for (int i=0;i<codes.size();i++) if (!codes.get(i).isNull()) {
      var text=descriptions==null?"":clean(descriptions.get(i));
      counts.computeIfAbsent(clean(codes.get(i)),k->new TreeMap<>()).merge(text,1,Integer::sum);
    }
    var values=JSON.createArrayNode();
    counts.forEach((code,rows)->rows.forEach((text,n)->{
      var item=values.addObject().put("code",code).put("count",n);
      if (description!=null) item.put("description",text);
    }));
    return values;
  }

  // The installed decision is a constraint, never permission to adopt a different candidate.
  static void requireClassification(JsonNode basis,JsonNode pin) {
    if (pin.path("classifications").isArray() && !pin.get("classifications").isEmpty()) return;
    for (var leaf:basis.at("/plan/leaves"))
      require(!leaf.has("codelist") && !leaf.has("valueMapRef") && !"VALUE_MAP_V2".equals(leaf.path("reader").asText()),
          "Il vocabolario non è ancora verificato. Mantieni il valore originale della colonna.");
  }

  static void verifyDraft(JsonNode basis,JsonNode profile,RowSemantic.Release release,JsonNode columns,RowSemantic semantic) {
    verifyDraft(basis,profile,release,columns,semantic,null);
  }

  static void verifyDraft(JsonNode basis,JsonNode profile,RowSemantic.Release release,JsonNode columns,
                          RowSemantic semantic,Runnable csvAuthority) {
    var source=basis.required("source");
    var schema="SCHEMA".equals(source.path("mode").asText());
    if (!schema && !CodelistPractice.present(basis)) requireClassification(basis,profile);
    boolean controlled=RowV2.columnPolicy(basis);
    if (controlled) RowV2.csvAccess(basis,false);
    var layout=schema?SourceApiSchemaV2.layout(source.required("projection"),true):RowModel.csv(source);
    var leaves=RowModel.index(basis.at("/plan/leaves"),"field");
    var maps=RowModel.index(basis.at("/plan/valueMaps"),"valueMapRef");
    for (var leaf:leaves.values()) if (leaf.has("codelist") && !CodelistPractice.verified(leaf)) {
      var field=leaf.required("field").asText();
      var c=leaf.required("codelist");
      var pair="PAIR".equals(c.path("criterion").asText());
      var desc=pair?c.required("descriptionField").asText():null;
      require("INCLUDE".equals(leaf.path("action").asText()) && "VALUE_MAP_V2".equals(leaf.path("reader").asText())
          && c.required("propertyIri").equals(leaf.at("/target/propertyIri"))
          && RowModel.strings(leaf.required("evidenceRefs")).contains(c.required("evidenceRef").asText()),"CODELIST_PIN");
      if (pair) {
        require(!field.equals(desc) && leaves.containsKey(desc) && "INCLUDE".equals(leaves.get(desc).path("action").asText())
            && RowModel.strings(leaf.required("dependsOn")).contains(desc)
            && layout.contexts.get(field).equals(layout.contexts.get(desc))
            && "string".equals(layout.columns.get(desc).path("type").asText()),"PAIR_FIELD");
        if (!controlled) RowV2.access(leaves.get(desc));
      }
      ArrayNode values;
      if (schema) {
        var codes=new TreeSet<String>();
        for (var code:layout.columns.get(field).path("enum")) if (!code.isNull())
          require(codes.add(clean(code)) && clean(code).equals(code.asText()),"CODELIST_CODES");
        values=pair?relation(basis,profile,leaf,release.generation()):JSON.createArrayNode();
        if (!pair) for (String code:codes) values.addObject().put("code",code);
        require(JSON.valueToTree(codes).equals(population(values,pair,false)) && codes.size()==values.size(),"PAIR_EVIDENCE");
      } else values=fileValues(columns,field,desc);
      var req=JSON.createObjectNode().put("profileHash",hash(source)).put("field",field);
      req.set("sourceId",source.required("sourceId"));
      req.set("analysisId",basis.required("analysisId"));
      req.set("catalog",release.catalog());
      req.set("generation",release.generation());
      for (String k:List.of("propertyIri","criterion","period")) req.set(k,c.required(k));
      req.set("values",values);
      var codes=population(values,pair,!schema);
      String tenant=basis.required("tenant").asText();
      var result=csvAuthority==null?semantic.codelist(tenant,req):semantic.codelistCsv(tenant,req,csvAuthority);
      validate(result,req,codes);
      require(c.equals(result.at("/candidate/codelist"))
          && result.at("/candidate/valueMap").equals(maps.get(leaf.required("valueMapRef").asText())),"CODELIST_DECISION_REQUIRED");
    }
  }

  static void validate(JsonNode result,JsonNode req,ArrayNode codes) {
    require(result!=null && result.size()==RESPONSE.size() && RESPONSE.stream().allMatch(result::has)
        && result.path("assessmentRef").isTextual() && !result.path("assessmentRef").asText().isBlank()
        && result.path("rejected").isArray(),"CODELIST_RESPONSE");
    for (String key:List.of("matched","unmatched","ambiguous"))
      require(result.get(key).isIntegralNumber() && result.get(key).canConvertToInt() && result.get(key).asInt()>=0,"CODELIST_RESPONSE");
    var unmatched=result.get("unmatched").asLong();
    var ambiguous=result.get("ambiguous").asLong();
    var repeated=new HashSet<String>();
    var seen=new HashSet<String>();
    for (var item:req.required("values")) if (!seen.add(item.path("code").asText())) repeated.add(item.path("code").asText());
    require(result.get("matched").asLong()+unmatched==codes.size() && ambiguous<=unmatched && ambiguous>=repeated.size(),"CODELIST_COVERAGE");
    var candidate=result.required("candidate");
    if (candidate.isNull()) return;
    var c=candidate.required("codelist");
    var map=candidate.required("valueMap");
    RowSchema.V2.part("codelist",c);
    RowSchema.V2.part("valueMap",map);
    for (var k:List.of("propertyIri","criterion","period")) require(req.required(k).equals(c.get(k)),"CODELIST_PIN");
    for (var k:List.of("matched","unmatched","ambiguous","assessmentRef","rejected"))
      require(result.get(k).equals(c.get(k)),"CODELIST_PIN");
    boolean counted=req.at("/values/0").has("count");
    require((counted?"DISTINCT":"ENUM").equals(c.path("basis").asText()),"CODELIST_COVERAGE");
    if (counted) {
      long total=0;
      for (var item:req.required("values")) total=Math.addExact(total,item.required("count").asLong());
      require(c.at("/rows/matched").asLong(-1)==total,"CODELIST_COVERAGE");
    } else require(!c.has("rows"),"CODELIST_COVERAGE");
    var suffix="@"+req.at("/catalog/publicationSetId").asText();
    require(unmatched==0 && candidate.size()==2 && map.path("valueMapRef").asText().endsWith(suffix)
        && (c.path("codelistRef").asText()+suffix).equals(map.path("targetVocabulary").asText())
        && map.get("targetVocabulary").equals(map.at("/definition/targetVocabulary"))
        && hash(map.required("definition")).substring(7).equals(map.path("definitionSha256").asText()),"CODELIST_PIN");
    var covered=RowModel.index(map.at("/definition/entries"),"code").keySet();
    require(covered.containsAll(RowModel.strings(codes)) && covered.containsAll(RowModel.strings(c.get("sentinels"))),"CODELIST_COVERAGE");
  }

  static ArrayNode proposals(PrincipalContext actor,JsonNode event,JsonNode bundle,RowDistinctEvidence evidence,RowSemantic semantic) {
    var out=JSON.createArrayNode();
    if (evidence==null || event.path("reviews").isEmpty()) return out;
    var fields=RowModel.index(bundle.get("include"),"field");
    boolean controlled=RowV2.columnPolicy(bundle);
    if (controlled) RowV2.csvAccess(bundle,false);
    var release=semantic.catalog(actor.tenantId());
    if (!release.catalog().equals(bundle.at("/model/catalog")) || !release.generation().equals(bundle.get("generation"))) return out;
    for (var review:event.get("reviews")) {
      var leaf=fields.get(review.get("field").asText());
      if (!leaf.has("codelist")) continue;
      if (!controlled) RowV2.access(leaf);
      var values=evidence.authorized(actor,event,review,leaf.get("codelist"));
      require(values.isPresent(),"VALUE_EVIDENCE_MISSING");
      var req=request(bundle,leaf,review,values.get());
      var codes=population(values.get(),"PAIR".equals(req.path("criterion").asText()),true);
      var measure=RowModel.index(event.get("measures"),"field").get(leaf.path("field").asText());
      require(measure!=null && measure.at("/coverage/unmatched").asLong(-1)==codes.size(),"CODELIST_COVERAGE");
      var frequencies=new HashMap<String,Long>();
      for (var v:values.get()) frequencies.merge(v.get("code").asText(),v.get("count").asLong(),Math::addExact);
      var buckets=RowModel.index(measure.get("distribution"),"bucketHash");
      long total=0;
      for (var entry:frequencies.entrySet()) {
        var bucket=buckets.get(hash(JSON.valueToTree(entry.getKey())));
        require(bucket!=null && bucket.get("count").asLong()==entry.getValue(),"CODELIST_COVERAGE");
        total=Math.addExact(total,entry.getValue());
      }
      require(total==measure.at("/coverage/unmatchedRows").asLong(-1),"CODELIST_COVERAGE");
      var result=semantic.codelist(actor.tenantId(),req);
      validate(result,req,codes);
      if (!result.path("candidate").isNull())
        require(leaf.at("/codelist/descriptionField").equals(result.at("/candidate/codelist/descriptionField")),"PAIR_FIELD");
      var item=out.addObject();
      item.set("field",leaf.get("field"));
      item.set("assessment",result);
    }
    return out;
  }
}
