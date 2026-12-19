package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** A separate read scope with no ordinary grant, cursor or activation claim. */
final class CodelistFirstLot {
  static ObjectNode read(RowSemantic gateway,ObjectNode context,JsonNode proposal,JsonNode source,String epoch) {
    require(epoch!=null && !epoch.isBlank(),"CODELIST_LOT_EPOCH");
    context.put("basis","FIRST_API_LOT").put("epoch",epoch);
    var request=JSON.createObjectNode().put("purpose","PRELIMINARY_READ_ONLY");
    CodelistPractice.negotiate(request);
    request.set("sourceId",context.required("sourceId"));
    request.set("unitProfileRef",source.required("unitProfileRef"));
    request.set("context",context);
    request.set("proposal",proposal);
    var answer=gateway.firstLot(context.required("tenant").asText(),request);
    CodelistPractice.requireProfile(answer);
    ObjectNode evidence=answer.required("evidence").deepCopy();
    RowSchema.Codes.EVIDENCE.verify(evidence);
    context.fields().forEachRemaining(entry->
        require(entry.getValue().equals(evidence.get(entry.getKey())),"CODELIST_LOT_DRIFT"));
    return evidence;
  }
}
