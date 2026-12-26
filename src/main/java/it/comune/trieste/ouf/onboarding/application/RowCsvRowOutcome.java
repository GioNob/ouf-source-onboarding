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
