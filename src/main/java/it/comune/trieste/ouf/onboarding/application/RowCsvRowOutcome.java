package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/**
 * What the caller of a practice reads about the rows of its file, so that nobody takes a number out of a sentence:
 * ouf.csv-row-outcome.v1. The numbers are the {@link RowCsvRows.Counts} of the page. Codes, counts and names of columns
 * only: never a cell nor the number of a row, which are for the page of the person.
 */
final class RowCsvRowOutcome {
  static final String CONTRACT="ouf.csv-row-outcome.v1", FIELD="rowOutcome";
  /** Questions sent. questionCount tells if there are more: the page has all of them. */
  static final int QUESTIONS=8;

  // Preserve the full THS document. Only owner-produced decisions can cross
  // the response advice, never a URL or an outcome supplied in an error map.
  static final class Decision extends ObjectNode {
    final ObjectNode summary;
    final String reviewUrl;

    final CsvContinuation csv;

    Decision(JsonNode basis,ObjectNode told,String reviewUrl) { this(basis,told,reviewUrl,null); }

    Decision(JsonNode basis,ObjectNode told,String reviewUrl,CsvContinuation csv) {
      super(JSON.getNodeFactory());
      this.csv=csv;
      setAll(told);
      this.reviewUrl=reviewUrl;
      var header=basis.at("/source/projection/header");
      var ordinals=ordinals(header);
      int held=told.required("held").intValue();
      summary=JSON.createObjectNode().put("status",held==0?"NONE":told.required("entered").intValue()==0?"ALL":"PARTIAL")
          .put("hasExcluded",told.required("excluded").intValue()>0 || told.path("notRecords").asInt()>0)
          .put("hasIdenticalCopies",told.path("identicalCopies").asInt()>0);
      var reasons=summary.putArray("reasons");
      // A frequency ranking would itself be an observation.
      for (var code:RowCsvRows.Code.values()) for (var reason:told.path("reasons"))
        if (code.held && code.name().equals(reason.path("code").textValue())) reasons.add(code.name());
      // Counts identify the class of key to check, not a particular group or a bad cell.
      var keys=new TreeSet<Integer>();
      for (var reason:reasons) switch (reason.textValue()) {
        case "KEY_MISSING","KEY_REPEATED" -> {
          for (var group:basis.at("/plan/groups")) if ("INCLUDE".equals(group.path("action").asText()))
            indices(group.path("key"),ordinals).forEach(i->keys.add(i.intValue()));
        }
        case "NODE_KEY_MISSING" -> {
          for (var node:basis.at("/plan/nodes")) for (var step:node.path("path"))
            indices(step.path("key"),ordinals).forEach(i->keys.add(i.intValue()));
        }
      }
      if (!keys.isEmpty()) summary.set("keyOrdinals",JSON.valueToTree(keys));
      var questions=summary.putArray("questions");
      for (var q:told.path("questions")) {
        var code=q.required("code").asText();
        RowJson.require(Set.of(RowCsvRows.REDUNDANT,RowCsvRows.INCOMPLETE,"IDENTICAL_ROWS").contains(code),"ROW_ARGUMENTS");
        var item=questions.addObject().put("code",code).put("answeredIn","IDENTICAL_ROWS".equals(code)?"THS":"CHAT");
        item.set("ordinals",indices(q.required("key"),ordinals));
        if (q.path("alternative").isTextual())
          item.put("alternativeOrdinal",Objects.requireNonNull(ordinals.get(q.get("alternative").asText())).intValue());
      }
      summary.put("hasMoreQuestions",told.required("questionCount").intValue()>questions.size());
    }
  }

  static Map<String,Integer> ordinals(JsonNode header) {
    var out=new HashMap<String,Integer>();
    for (var field:header) out.put(field.asText(),out.size());
    return out;
  }

  static ArrayNode indices(JsonNode fields,Map<String,Integer> ordinals) {
    var out=JSON.createArrayNode();
    for (var field:fields) out.add(Objects.requireNonNull(ordinals.get(field.asText())).intValue());
    return out;
  }

  /**
   * @param counts the document of {@link RowCsvRows.Counts#json()}
   * @param questionCount all of them, also those beyond the limit
   */
  static ObjectNode of(JsonNode counts,JsonNode questions,int questionCount) {
    var codes=counts.required("codes");
    var out=JSON.createObjectNode().put("contract",CONTRACT).put("rows",counts.required("rows").intValue())
        .put("entered",counts.required("entered").intValue()).put("held",counts.required("held").intValue())
        .put("identicalCopies",codes.path(RowCsvRows.Code.IDENTICAL_COPY.id).asInt())
        .put("notRecords",codes.path(RowCsvRows.Code.NOT_A_RECORD.id).asInt())
        .put("excluded",counts.required("excluded").intValue());
    var held=Arrays.stream(RowCsvRows.Code.values()).filter(code->code.held && codes.path(code.id).asInt()>0)
        .sorted(Comparator.comparing((RowCsvRows.Code code)->-codes.get(code.id).asInt())).toList();
    var reasons=out.putArray("reasons");
    for (var code:held) reasons.addObject().put("code",code.name()).put("count",codes.get(code.id).intValue());
    out.put("questionCount",questionCount).set("questions",questions.deepCopy());
    return out;
  }

  static ObjectNode of(RowCsvRows.Counts counts,List<RowCsvRows.Question> questions,int questionCount) {
    return of(counts.json(),json(questions),questionCount);
  }

  /** With the questions about identical rows, the only ones that the person answers on the page. */
  static ObjectNode of(JsonNode plan,RowCsvRows rows) {
    return of(RowCsvRows.counts(plan,rows.outcome()),rows.questions(QUESTIONS),rows.identical().size());
  }

  /** Keep the closed row document unchanged. Only the aggregate crosses the chat boundary. */
  static Decision reviewed(JsonNode model,ObjectNode told,JsonNode counts) {
    var decision=new Decision(model,told,null);
    if (counts.has("relations")) decision.summary.put("heldRelations",counts.requiredAt("/relations/held").longValue());
    return decision;
  }

  static ArrayNode json(List<RowCsvRows.Question> questions) {
    var out=JSON.createArrayNode();
    for (var question:questions.subList(0,Math.min(QUESTIONS,questions.size()))) {
      var one=out.addObject().put("code",question.code()).put("answeredIn",question.page()?"PAGE":"CHAT");
      one.set("key",JSON.valueToTree(question.key()));
      one.put("alternative",question.alternative()).put("rows",question.rows()).put("groups",question.groups())
          .put("confirmed",question.confirmed());
      one.putObject("yes").put("effect",question.yes().effect()).put("entered",question.yes().entered());
      one.putObject("no").put("effect",question.no().effect()).put("entered",question.no().entered());
    }
    return out;
  }
}
