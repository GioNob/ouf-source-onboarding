package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** A separate read scope with no ordinary grant, cursor or activation claim. */
final class CodelistFirstLot {
  record Authority(String batch,JsonNode profile,JsonNode catalog,JsonNode generation,
                   String collection,String fieldsSha256,java.time.Instant expires,UUID mandateRef,long mandateGeneration) {}

  static ObjectNode read(RowSemantic gateway,ObjectNode context,JsonNode proposal,JsonNode source,String epoch,
      CodelistCheckpoint checkpoint,Authority api) {
    require(api!=null && epoch!=null && !epoch.isBlank(),"CODELIST_LOT_EPOCH");
    CodelistPractice.requireProfile(api.profile());
    context.put("basis","FIRST_API_LOT").put("epoch",epoch);
    var unit=source.required("unitProfileRef");
    var pin=JSON.createObjectNode().put("version",context.required("pinVersion").asInt())
        .put("state","ACTIVE").put("eligibleFrom",api.profile().required("eligibleFrom").asText());
    pin.set("catalog",api.catalog());
    pin.set("generation",api.generation());
    pin.set("unitProfileRef",unit);
    pin.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
    for (String k:List.of("tenant","sourceId","profileHash","practiceRef")) pin.set(k,context.required(k));
    for (String k:List.of("classifications","sharedLists","points")) pin.putArray(k);
    CodelistPractice.negotiate(pin);

    var lot=context.deepCopy();
    lot.remove("field");
    lot.set("unitProfileRef",unit);
    lot.put("schemaVersion",source.required("schemaVersion").asText())
        .put("collection",api.collection()).put("fieldsSha256",api.fieldsSha256());
    String ref="urn:ouf:lot:"+hash(lot).substring(7);
    context.put("lotRef",ref);
    context.put("evidenceRef","urn:ouf:evidence:"+hash(context).substring(7));
    var request=lot.put("purpose","PRELIMINARY_READ_ONLY").put("lotRef",ref);
    for (String k:List.of("field","evidenceRef")) request.set(k,context.required(k));
    CodelistPractice.negotiate(request);
    request.set("proposal",proposal);
    checkpoint.reserve(request,pin,api);
    var answer=gateway.firstLot(context.required("tenant").asText(),request);
    CodelistPractice.requireProfile(answer);
    require(answer.size()==3 && hash(request).equals(answer.path("requestHash").asText())
        && java.time.Instant.now().isBefore(api.expires()),"CODELIST_LOT_DRIFT");
    ObjectNode evidence=answer.required("evidence").deepCopy();
    RowSchema.Codes.EVIDENCE.verify(evidence);
    context.fields().forEachRemaining(entry->
        require(entry.getValue().equals(evidence.get(entry.getKey())),"CODELIST_LOT_DRIFT"));
    return evidence;
  }
}
