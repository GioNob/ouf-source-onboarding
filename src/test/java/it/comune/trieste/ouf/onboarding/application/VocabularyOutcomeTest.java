package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class VocabularyOutcomeTest {
  private ObjectNode fixture(String name) throws Exception {
    try (var stream=getClass().getResourceAsStream("/voc22/"+name+".json")) {
      return RowModelService.request(stream.readAllBytes());
    }
  }

  @Test void unknownPendingIsAbsentAndKnownZeroIsFalse() throws Exception {
    var plain=HeldRowsTest.outcome("C3");
    LotOutcome.validate(plain,RowV2ContractTest.fixture("esempi/bundle-attesa"));
    assertThat(plain.has("pendingSummary")).isFalse();
    var card=new LinkedHashMap<String,Object>();
    RowCsvExecution.describe(card,"VISIBLE",plain.at("/lot/scope"),plain);
    var load=CodelistChatProjection.workflow(card).required("loadOutcome");
    assertThat(load.has("hasPending")).isFalse();
    assertThat(load.size()).isEqualTo(7);
    for(var key:List.of("hasExcluded","hasAnomalies","hasUnreadable","hasBlocks"))
      assertThat(load.path(key).isBoolean()).isTrue();
    for(var key:List.of("anomalyOrdinals","unreadableOrdinals","pendingOrdinals"))
      assertThat(load.path(key).isArray()).isTrue();

    var known=fixture("outcome");
    LotOutcome.validate(known,fixture("mapping"));
    RowCsvExecution.describe(card,"VISIBLE",known.at("/lot/scope"),known);
    assertThat(CodelistChatProjection.workflow(card).at("/loadOutcome/hasPending")).isEqualTo(BooleanNode.FALSE);
  }

  @Test void voc22() throws Exception {
    var event=fixture("outcome");
    RowSchema.outcome(event);
    SourceApiService.checkRowMetadata(event);
    LotOutcome.validate(event,fixture("mapping"));
  }

  private static void sign(ObjectNode event) {
    event.remove("outcomeHash");
    event.put("outcomeHash",hash(event));
  }

  @Test void unresolvedAndAmbiguousStayAggregateAndPromotable() throws Exception {
    var event=fixture("outcome");
    var mapping=fixture("mapping");
    ((ObjectNode)event.at("/measures/1/coverage")).put("matched",4).put("matchedRows",21)
        .put("unmatched",1).put("unmatchedRows",3).put("ambiguous",1).put("ambiguousRows",3);
    event.withArray("anomalies").addObject().put("field","finitura").put("code","UNRESOLVED_CODE")
        .put("count",3).put("evidenceRef","restricted-proof");
    ((ObjectNode)event.get("pendingSummary")).put("codes",1).put("occurrences",3);
    sign(event);
    LotOutcome.validate(event,mapping);
    var lot=event.get("lot");
    var head=RowCsvGrant.headQuery(lot);
    for(String key:List.of("sequenceNo","lotId","ingestionRunId")) head.set(key,lot.get(key));
    head.set("outcomeHash",event.get("outcomeHash"));
    head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
    assertThat(RowCsvGrant.promoted(event,head)).isTrue();
    var card=new LinkedHashMap<String,Object>();
    RowCsvExecution.describe(card,"PROMOTING",lot.get("scope"),event);
    assertThat(card).containsEntry("state","OUTCOME_READY")
        .containsEntry("pendingSummary",Map.of("codes",1L,"occurrences",3L));
    assertThat(card.toString()).doesNotContain("restricted-proof","finitura","distribution","bucketHash");
    ((ObjectNode)event.get("pendingSummary")).put("occurrences",2);
    sign(event);
    assertThatThrownBy(()->LotOutcome.validate(event,mapping)).hasMessage("PENDING_SUMMARY");
  }

  // In a free column the list of hashes is as long as the file. UDP compares the counts with the rows.
  @Test void aFreeFieldCanOmitItsBuckets() throws Exception {
    var mapping=fixture("mapping");
    var event=fixture("outcome");
    var measure=(ObjectNode)event.at("/measures/0");
    var leaf=RowModel.index(mapping.get("include"),"field").get(measure.get("field").asText());
    assertThat(leaf.has("codelist")).isFalse();
    measure.putArray("distribution");
    sign(event);
    RowSchema.outcome(event);
    LotOutcome.validate(event,mapping);
    // A list that a person decided is compared value by value: it cannot be omitted.
    var decided=mapping.deepCopy();
    ((ObjectNode)RowModel.index(decided.get("include"),"field").get(measure.get("field").asText())).putObject("codelist");
    assertThatThrownBy(()->LotOutcome.validate(event,decided)).hasMessage("COVERAGE");
    for(String change:List.of("none","many")) {
      var wrong=event.deepCopy();
      var counts=(ObjectNode)wrong.at("/measures/0");
      long distinct="none".equals(change)?0:counts.get("observations").asLong()+1;
      ((ObjectNode)counts.put("distinct",distinct).get("coverage")).put("matched",distinct);
      sign(wrong);
      assertThatThrownBy(()->LotOutcome.validate(wrong,mapping)).as(change).hasMessage("COVERAGE");
    }
  }

  @Test void bucketsAreAllOrNoneAndCountsStillBalance() throws Exception {
    var mapping=fixture("mapping");
    for(String change:List.of("shorter","partial","rows","distinct","ambiguous")) {
      var event=fixture("outcome");
      var measure=(ObjectNode)event.at("/measures/1");
      var coverage=(ObjectNode)measure.get("coverage");
      switch(change) {
        case "shorter" -> ((ArrayNode)event.at("/measures/0/distribution")).remove(0);
        case "partial" -> measure.withArray("distribution").add(event.at("/measures/0/distribution/0"));
        case "rows" -> coverage.put("matchedRows",23);
        case "distinct" -> measure.put("distinct",4);
        case "ambiguous" -> coverage.put("ambiguous",1);
      }
      sign(event);
      assertThatThrownBy(()->LotOutcome.validate(event,mapping)).as(change).hasMessage("COVERAGE");
    }
  }

  /** Written by Ingestion from the candidates of csv-agreement-v3, and shared with UDP. */
  @Test void everyLotWithThreeClassesIsAccepted() throws Exception {
    var root=java.nio.file.Path.of("src/test/resources");
    var outcomes=JSON.readTree(root.resolve("csv-lot-outcomes-v3.json").toFile());
    assertThat(outcomes.size()).isEqualTo(27);
    int doubts=0;
    for (var entry:outcomes.properties()) {
      var bundle=JSON.readTree(root.resolve("csv-agreement-v3/"+entry.getKey()+".json").toFile()).at("/candidate/mapping");
      ObjectNode event=(ObjectNode)entry.getValue();
      LotOutcome.validate(event.deepCopy(),bundle);
      SourceApiService.checkRowMetadata(event);
      doubts+=event.at("/pendingSummary/occurrences").asInt();
      for (int i=0;i<event.get("measures").size();i++) {
        if (!event.at("/measures/"+i).has("summary")) continue;
        for (String change:List.of("doubt","negative","total","status","extra","absent")) {
          var wrong=event.deepCopy();
          var summary=(ObjectNode)wrong.at("/measures/"+i+"/summary");
          var rows=(ObjectNode)summary.get("rows");
          switch (change) {
            case "status" -> summary.put("status","ABSTAINED");
            case "extra" -> summary.put("value","x");
            case "absent" -> ((ObjectNode)wrong.at("/measures/"+i)).remove("summary");
            default -> rows.put(change,rows.get(change).asLong()+1);
          }
          sign(wrong);
          assertThatThrownBy(()->LotOutcome.validate(wrong,bundle)).as(entry.getKey()+" "+change)
              .isInstanceOf(RuntimeException.class);
        }
      }
    }
    assertThat(doubts).isPositive();
  }
}
