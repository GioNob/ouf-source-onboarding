package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Pure transitions. A decision creates another event, never edits the verified revision. */
final class RowReview {
  private RowReview() {}

  static ObjectNode project(JsonNode prior, JsonNode source, JsonNode extraction) {
    RowSchema.definition("source",source);
    require(source.path("mode").asText().equals("SCHEMA"), "API_MODE");
    if (prior != null) {
      require(prior.at("/source/sourceId").equals(source.get("sourceId")), "SOURCE_DRIFT");
      // A repeated observation must not erase a change request or renew a challenge.
      if (!"INVALIDATED".equals(prior.path("state").asText())
          && source.equals(prior.get("source")) && extraction.equals(prior.get("extraction"))) return prior.deepCopy();
    }
    var next = JSON.createObjectNode().put("state","PROJECTED").put("revision",prior == null ? 0 : prior.get("revision").intValue());
    next.set("source",source);
    next.set("extraction",extraction);
    return next;
  }

  static ObjectNode invalidate(ObjectNode prior) {
    var next = prior.deepCopy();
    next.remove(List.of("model","manifest","feedback","expiresAt"));
    return next.put("state","INVALIDATED");
  }

  static ObjectNode submit(ObjectNode prior, JsonNode model, JsonNode manifest) {
    require(!"INVALIDATED".equals(prior.get("state").asText()), "SOURCE_DRIFT");
    RowModel.validate(model,manifest);
    require(prior.get("source").equals(model.get("source")), "SOURCE_DRIFT");
    require(model.get("revision").intValue() == prior.get("revision").intValue()+1, "ROW_REVISION");
    require(!model.get("result").has("approval"), "THS_REQUIRED");
    for (var leaf : model.at("/plan/leaves"))
      require(Set.of("OPEN","ANONYMOUS").contains(leaf.get("dataAccessLabel").asText()), "ACCESS_POLICY_REQUIRED");
    var state = model.at("/result/status").asText();
    if (state.equals("VERIFICATO_SU_SCHEMA")) {
      boolean verified = false;
      for (var rule : model.at("/result/rules"))
        if ("SEMANTIC".equals(rule.get("owner").asText()) && "PASS".equals(rule.get("status").asText())) verified = true;
      require(verified,"SEMANTIC_REQUIRED");
    }
    boolean changes = "CHANGES_REQUESTED".equals(prior.get("state").asText());
    boolean sameCatalog = model.get("catalog").equals(prior.at("/model/catalog"));
    if (changes && sameCatalog) require(model.get("plan").has("change"),"CHANGE_REQUIRED");
    if (model.get("plan").has("change")) {
      require(changes, "CHANGE_NOT_REQUESTED");
      RowModel.checkChange(model,prior.get("model"));
    }
    var next = prior.deepCopy();
    next.remove(List.of("feedback","expiresAt"));
    next.put("state",state).put("revision",model.get("revision").intValue());
    next.set("manifest",manifest);
    next.set("model",model);
    return next;
  }

  static ObjectNode decide(ObjectNode prior, String action, String feedback, UUID receipt) {
    String state = prior.path("state").asText();
    boolean changes = "changes".equals(action);
    require(changes || "confirm".equals(action), "ROW_ACTION");
    require("VERIFICATO_SU_SCHEMA".equals(state) || changes && "ATTESA_LOTTO".equals(state), "ROW_NOT_PENDING");
    var next = prior.deepCopy();
    var model = (ObjectNode)next.get("model");
    var result = (ObjectNode)model.get("result");
    RowModel.validate(model,next.get("manifest"));
    if (changes) {
      require(feedback != null && !feedback.isBlank() && feedback.length() <= 1024, "ROW_FEEDBACK");
      next.put("state","CHANGES_REQUESTED").put("feedback",feedback);
      // The former receipt exists only on its immutable historical event.
      result.remove("approval");
      result.put("status","VERIFICATO_SU_SCHEMA");
    } else {
      require(feedback == null || feedback.isBlank(), "ROW_FEEDBACK");
      next.put("state","ATTESA_LOTTO");
      result.put("status","ATTESA_LOTTO");
      result.putObject("approval").put("channel","THS").put("receiptRef","ths:row-model:"+receipt)
          .put("basisHash",RowModel.binding(model).get("basisHash").asText()).put("rulesHash",hash(result.get("rules")));
      RowModel.validate(model,next.get("manifest"));
    }
    return next;
  }
}
