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
    var distinct=JSON.createArrayNode();
    String last=null;
    for (var item:values) {
      var code=item.path("code").textValue();
      var n=item.path("count");
      boolean pair="PAIR".equals(c.path("criterion").asText());
      require(code!=null && !code.isBlank() && (last==null || last.compareTo(code)<0)
          && n.isIntegralNumber() && n.longValue()>0 && item.size()==(pair?3:2)
          && (!pair || item.path("description").isTextual()),"VALUE_EVIDENCE_MISSING");
      distinct.add(code);
      last=code;
    }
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

  static ArrayNode proposals(PrincipalContext actor,JsonNode event,JsonNode bundle,RowDistinctEvidence evidence,RowSemantic semantic) {
    var out=JSON.createArrayNode();
    if (evidence==null || event.path("reviews").isEmpty()) return out;
    var fields=RowModel.index(bundle.get("include"),"field");
    var release=semantic.catalog(actor.tenantId());
    if (!release.catalog().equals(bundle.at("/model/catalog")) || !release.generation().equals(bundle.get("generation"))) return out;
    for (var review:event.get("reviews")) {
      var leaf=fields.get(review.get("field").asText());
      if (!leaf.has("codelist")) continue;
      RowV2.access(leaf);
      var values=evidence.authorized(actor,event.get("lot"),review,leaf.get("codelist"));
      if (values.isEmpty()) continue;
      var req=request(bundle,leaf,review,values.get());
      var result=semantic.codelist(actor.tenantId(),req);
      require(result.size()==RESPONSE.size() && RESPONSE.stream().allMatch(result::has)
          && result.path("assessmentRef").isTextual() && result.path("rejected").isArray(),"CODELIST_RESPONSE");
      for (String key:List.of("matched","unmatched","ambiguous"))
        require(result.get(key).isIntegralNumber() && result.get(key).asLong()>=0,"CODELIST_RESPONSE");
      require(result.get("matched").asLong()+result.get("unmatched").asLong()==values.get().size()
          && result.get("ambiguous").asLong()<=result.get("unmatched").asLong(),"CODELIST_COVERAGE");
      var candidate=result.required("candidate");
      if (!candidate.isNull()) {
        require(candidate.size()==2 && req.get("propertyIri").equals(candidate.at("/codelist/propertyIri"))
            && result.get("assessmentRef").equals(candidate.at("/codelist/assessmentRef")),"CODELIST_PIN");
        RowSchema.V2.part("codelist",candidate.required("codelist"));
        RowSchema.V2.part("valueMap",candidate.required("valueMap"));
        require(hash(candidate.at("/valueMap/definition")).substring(7).equals(candidate.at("/valueMap/definitionSha256").asText()),
            "MAP_DIGEST");
      }
      var item=out.addObject();
      item.set("field",leaf.get("field"));
      item.set("assessment",result);
    }
    return out;
  }
}
