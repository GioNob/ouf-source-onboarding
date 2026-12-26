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

  private static final List<String> COUNTS=List.of("positive","negative","doubt","missing");

  /** The packaged schema precedes the three classes. Their part is closed here, as Ingestion writes it and UDP reads it. */
  static ObjectNode withoutClasses(JsonNode event) {
    ObjectNode base=event.deepCopy();
    for (var measure:base.path("measures")) {
      var summary=measure instanceof ObjectNode m?m.remove("summary"):null;
      if (summary==null) continue;
      require(summary.size()==7 && "ouf.codelist.summary.v3".equals(summary.path("contract").textValue())
          && Set.of("VERIFIED","VERIFIED_PARTIAL").contains(summary.path("status").asText()),"OUTCOME_SCHEMA");
      for (String key:List.of("route","meaning","explanation")) require(summary.path(key).isTextual(),"OUTCOME_SCHEMA");
      for (String key:List.of("rows","distinct")) RowSchema.CodesV3.V3.part("counts",summary.path(key));
    }
    for (var anomaly:base.path("anomalies"))
      if ("DOUBT".equals(anomaly.path("code").textValue())) ((ObjectNode)anomaly).put("code","UNRESOLVED_CODE");
    return base;
  }

  /** Every row is recognized, absent from the list or in doubt. Only the doubts wait for a person. */
  private static void classes(JsonNode measure,long doubts) {
    var summary=measure.get("summary");
    for (String key:List.of("distinct","rows")) {
      boolean rows="rows".equals(key);
      String suffix=rows?"Rows":"";
      var counts=summary.get(key);
      long total=0;
      for (String name:COUNTS) total=Math.addExact(total,counts.get(name).longValue());
      long positive=counts.get("positive").longValue(), negative=counts.get("negative").longValue(),
          doubt=counts.get("doubt").longValue(), missing=counts.get("missing").longValue();
      var coverage=measure.get("coverage");
      require(total==counts.get("total").longValue()
          && total-missing==measure.get(rows?"observations":"distinct").longValue()
          && positive==coverage.get("matched"+suffix).longValue()
          && negative+doubt==coverage.get("unmatched"+suffix).longValue()
          && coverage.get("ambiguous"+suffix).longValue()==0,"COVERAGE");
      if (rows) require(missing==measure.get("missing").longValue() && doubt==doubts
          && (negative+doubt==0?"VERIFIED":"VERIFIED_PARTIAL").equals(summary.get("status").asText()),"COVERAGE");
    }
  }

  private static boolean third(JsonNode leaf) {
    return CodelistPractice.verified(leaf) && CodelistCsvV2.third(leaf.get("codelist"));
  }

  static void envelope(ObjectNode event,JsonNode bundle) {
    require("SCHEMA".equals(bundle.at("/source/mode").asText())==event.has("heldRows"),"OUTCOME_SCHEMA");
    RowSchema.outcome(event);
    var held=event.get("heldRows");
    if (held==null) return;

    long rows=0;
    for (var entry:event.get("excluded")) {
      String reason=entry.get("reason").asText();
      if (reason.startsWith("QUARANTINE_") && !reason.equals("QUARANTINE_DUPLICATE_OBJECT")
          && !reason.equals("QUARANTINE_OLDER_OBJECT")) rows=Math.addExact(rows,entry.get("count").longValue());
    }
    long withoutId=held.get("withoutId").longValue();
    var ids=held.get("ids");
    var excluded=held.get("excludedIds");
    require(rows==held.get("rows").longValue() && withoutId<=rows && ids.size()<=rows-withoutId
        && ids.size()+excluded.size()<=10_000
        && (withoutId>0 || !held.get("complete").booleanValue() || excluded.isEmpty()),"ROW_BALANCE");
    var seen=new HashSet<String>();
    for (var list:List.of(ids,excluded)) {
      String previous="";
      for (var item:list) {
        String id=item.textValue();
        require(previous.compareTo(id)<0 && seen.add(id),"OUTCOME_SCHEMA");
        previous=id;
      }
    }
  }

  static void validate(ObjectNode event,JsonNode bundle) {
    envelope(event,bundle);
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
    var doubts=new HashMap<String,Long>();
    for (var a:event.get("anomalies")) {
      String f=a.get("field").asText(), code=a.get("code").asText();
      require(fields.containsKey(f) && anomalies.add(List.of(f,code)),"REPORT_FIELD");
      boolean third=third(fields.get(f));
      if ("DOUBT".equals(code)) {
        require(third && !reviewed.contains(f),"REPORT_FIELD");
        doubts.put(f,a.get("count").longValue());
      }
      if ("UNRESOLVED_CODE".equals(code)) {
        require(!third,"REPORT_FIELD");
        if (!CodelistPractice.verified(fields.get(f))) require(reviewed.contains(f),"REVIEW_MISSING");
        unresolved.put(f,a.get("count").longValue());
      }
    }
    if (codes) {
      long occurrences=0;
      for (var entry:unresolved.entrySet()) if (CodelistPractice.verified(fields.get(entry.getKey())))
        occurrences=Math.addExact(occurrences,entry.getValue());
      for (long rows:doubts.values()) occurrences=Math.addExact(occurrences,rows);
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
      // In a free column of a file the list grows with the file. Omitted, UDP compares the counts with the rows.
      boolean redacted=(CodelistPractice.verified(fields.get(field))
              || "CSV".equals(bundle.at("/source/mode").asText()) && !fields.get(field).has("codelist"))
          && measure.get("distribution").isEmpty();
      require((redacted ? distinct<=observations && (distinct==0)==(observations==0)
              : count==observations && distinct==measure.get("distribution").size())
          && observations==ok+missing && matched<=ok && unmatched<=missing
          && c.get("ambiguous").longValue()<=unmatched && c.get("ambiguousRows").longValue()<=missing
          && matched+unmatched==distinct,"COVERAGE");
      boolean third=third(fields.get(field));
      require(third==measure.has("summary"),"COVERAGE");
      if (third) classes(measure,doubts.getOrDefault(field,0L));
      else if ("VALUE_MAP_V2".equals(fields.get(field).path("reader").asText()))
        require(missing==unresolved.getOrDefault(field,0L),"UNRESOLVED_COUNT");
    });
  }
}
