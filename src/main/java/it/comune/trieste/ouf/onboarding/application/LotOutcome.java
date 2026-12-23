package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

final class LotOutcome {
  static String key(JsonNode lot) {
    var scope=lot.required("scope");
    return hash(JSON.createArrayNode().add(scope.required("tenant")).add(scope.required("sourceId"))
        .add(scope.required("typeCode")).add(lot.required("partitionKey")).add(lot.required("lotId")));
  }

  static void validate(ObjectNode event,JsonNode bundle) {
    RowSchema.outcome(event);
    boolean codes=CodelistPractice.present(bundle);
    require(codes==event.has("pendingSummary"),"PENDING_SUMMARY");
    var body=event.deepCopy();
    require(body.remove("outcomeHash").asText().equals(hash(body)),"OUTCOME_HASH");
    var lot=event.get("lot");
    require(lot.get("scope").equals(bundle.get("scope")) && lot.get("bundleHash").equals(bundle.get("bundleHash"))
        && lot.get("revision").equals(bundle.at("/model/revision")),"LOT_BINDING");
    long sum=event.get("represented").longValue();
    var excluded=new HashSet<String>();
    for (var x:event.get("excluded")) {
      require(excluded.add(x.path("reason").asText()),"ROW_BALANCE");
      sum=Math.addExact(sum,x.get("count").longValue());
    }
    boolean complete="COMPLETE".equals(event.get("status").asText());
    long duplicates=event.get("duplicateRows").longValue();
    require(sum==event.get("rows").longValue() && duplicates<=sum && (!complete || duplicates==0),"ROW_BALANCE");
    var expected=new HashSet<String>();
    for (var rule:bundle.get("obligations")) if ("INGESTION".equals(rule.get("owner").asText())) expected.add(hash(rule));
    var results=RowModel.index(event.get("results"),"ruleHash");
    require(expected.containsAll(results.keySet()) && (!complete || expected.equals(results.keySet())),"RULE_SET");
    boolean blocked=false;
    for (var block:event.get("blocks")) blocked|="OBLIGATION_FAILED".equals(block.path("code").asText());
    require(blocked==results.values().stream().anyMatch(x -> "FAIL".equals(x.path("status").asText())),"RULE_FAILURE");
    var fields=RowModel.index(bundle.get("include"),"field");
    var measures=RowModel.index(event.get("measures"),"field");
    require(fields.keySet().containsAll(measures.keySet()) && (!complete || fields.keySet().equals(measures.keySet())),"MEASURE_SET");
    var reviewed=new HashSet<String>();
    for (var review:event.get("reviews")) reviewed.add(review.get("field").asText());
    require(fields.keySet().containsAll(reviewed),"REPORT_FIELD");
    var anomalies=new HashSet<List<String>>();
    var unresolved=new HashMap<String,Long>();
    for (var a:event.get("anomalies")) {
      String f=a.get("field").asText(), code=a.get("code").asText();
      require(fields.containsKey(f) && anomalies.add(List.of(f,code)),"REPORT_FIELD");
      if ("UNRESOLVED_CODE".equals(code)) {
        if (!CodelistPractice.verified(fields.get(f))) require(reviewed.contains(f),"REVIEW_MISSING");
        unresolved.put(f,a.get("count").longValue());
      }
    }
    if (codes) {
      long occurrences=0;
      for (var entry:unresolved.entrySet()) if (CodelistPractice.verified(fields.get(entry.getKey())))
        occurrences=Math.addExact(occurrences,entry.getValue());
      long pending=event.at("/pendingSummary/codes").asLong();
      require(occurrences==event.at("/pendingSummary/occurrences").asLong()
          && pending<=occurrences && (pending==0)==(occurrences==0),"PENDING_SUMMARY");
    }
    measures.forEach((field,measure) -> {
      long count=0;
      String previous="";
      for (var bucket:measure.get("distribution")) {
        String digest=bucket.get("bucketHash").asText();
        require(previous.compareTo(digest)<0,"DISTRIBUTION");
        previous=digest;
        count=Math.addExact(count,bucket.get("count").longValue());
      }
      var c=measure.get("coverage");
      long matched=c.get("matched").longValue(), unmatched=c.get("unmatched").longValue();
      long ok=c.get("matchedRows").longValue(), missing=c.get("unmatchedRows").longValue();
      long observations=measure.get("observations").longValue(), distinct=measure.get("distinct").longValue();
      // LotQuality omits enumerable bucket hashes only for verified vocabulary fields.
      boolean redacted=CodelistPractice.verified(fields.get(field)) && measure.get("distribution").isEmpty();
      require((redacted ? distinct<=observations && (distinct==0)==(observations==0)
              : count==observations && distinct==measure.get("distribution").size())
          && observations==ok+missing && matched<=ok && unmatched<=missing
          && c.get("ambiguous").longValue()<=unmatched && c.get("ambiguousRows").longValue()<=missing
          && matched+unmatched==distinct,"COVERAGE");
      if ("VALUE_MAP_V2".equals(fields.get(field).path("reader").asText()))
        require(missing==unresolved.getOrDefault(field,0L),"UNRESOLVED_COUNT");
    });
  }
}
