package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;

/** Only service-to-service material. The original, description and date form one observation. */
final class CodelistEvidence {
  static ObjectNode context(JsonNode basis,UUID practice,int pin,JsonNode generation,String field) {
    var source=basis.required("source");
    var e=JSON.createObjectNode().put("contract","ouf.codelist.evidence.v1")
        .put("practiceRef",practice.toString()).put("field",field).put("pinVersion",pin)
        .put("profileHash",hash(source)).put("catalogHash",basis.at("/catalog/hash").asText());
    e.set("generation",generation);
    for (String key:List.of("tenant","analysisId","revision")) e.set(key,basis.required(key));
    for (String key:List.of("sourceId","schemaHash")) e.set(key,source.required(key));
    return e;
  }

  static ObjectNode csv(ObjectNode e,JsonNode source,JsonNode proposal,JsonNode columns,String observedDate) {
    e.put("basis","CSV_FILE").set("inputHash",source.at("/observed/fileHash"));
    var codes=columns.required(e.path("field").asText());
    var desc=proposal.at("/match/descriptionField");
    var clock=proposal.required("validity");
    var observations=new LinkedHashMap<JsonNode,Integer>();
    require(codes.size()==source.at("/observed/rowCount").asInt(),"CODELIST_COVERAGE");
    for (int i=0;i<codes.size();i++) {
      var item=JSON.createObjectNode();
      item.set("original",codes.get(i));
      if (desc.isTextual()) item.set("description",columns.required(desc.asText()).required(i));
      String date=switch(clock.path("clock").asText()) {
        case "FIELD_DATE" -> columns.required(clock.required("field").asText()).required(i).asText("");
        case "FIXED_DATE" -> clock.required("date").asText();
        default -> observedDate;
      };
      try { item.put("referenceDate",java.time.LocalDate.parse(date).toString()); }
      catch (java.time.DateTimeException invalid) { item.putNull("referenceDate"); }
      observations.merge(item,1,Math::addExact);
    }
    var items=e.putArray("observations");
    observations.forEach((item,n)->items.add(((ObjectNode)item).deepCopy().put("frequency",n)));
    return e.put("evidenceRef","urn:ouf:csv:"+hash(e).substring(7));
  }

  /** The whole exchange of one column. Evidence that does not fit in a request goes ahead in pages. */
  static ObjectNode exchange(String tenant,ObjectNode request,ObjectNode evidence,String digest,
                             CodelistCheckpoint checkpoint,RowSemantic semantic,Runnable authority) {
    request.set("evidence",evidence);
    boolean paged=canonical(request).getBytes(java.nio.charset.StandardCharsets.UTF_8).length>MAX_BYTES;
    while (true) {
      try {
        if (paged) transfer(tenant,request,evidence,digest,checkpoint,semantic,authority);
        authority.run();
        return semantic.codelistCsv(tenant,request,authority);
      } catch (DomainFailure refused) {
        if (!paged || !conflict(refused) || !checkpoint.again()) throw refused;
      }
    }
  }

  // Whatever code names it. A reason that the agent or a new proof must answer is not about the pages.
  private static boolean conflict(DomainFailure refused) {
    return refused.getCause() instanceof SourceApiFetchPort.Failure f && "SOURCE_REQUEST_REJECTED".equals(f.code())
        && RowRefusal.of(refused,false).outcome()==RowRefusal.Outcome.WAIT;
  }

  // Page transport for oversized evidence. Only the complete evidence is hashed and assessed.
  static void transfer(String tenant,ObjectNode request,ObjectNode evidence,String digest,
                       CodelistCheckpoint checkpoint,RowSemantic semantic,Runnable authority) {
    request.remove("evidence");
    var items=evidence.required("observations");
    boolean joint=CodelistProfiles.joint(request);
    if (joint) request.set("context",evidence.required("context"));
    else {
      var context=evidence.deepCopy();
      context.remove("observations");
      request.set("context",context);
    }
    request.put("evidenceHash",digest).put("observationCount",items.size());
    while (checkpoint.offset()<items.size()) {
      int start=checkpoint.offset(),end=Math.min(start+512,items.size());
      var page=request.deepCopy().put("offset",start);
      var slice=page.putArray("observations");
      int bytes=canonical(page).getBytes(java.nio.charset.StandardCharsets.UTF_8).length+128;
      for (int i=start;i<end;i++) {
        bytes+=canonical(items.get(i)).getBytes(java.nio.charset.StandardCharsets.UTF_8).length+1;
        if (bytes>MAX_BYTES) break;
        slice.add(items.get(i));
      }
      if (joint && slice.isEmpty()) throw CodelistCsvV2.pending(request.get("proposal"),"PAGE_LIMIT");
      require(!slice.isEmpty(),"ROW_SIZE");
      String pageHash=hash(page);
      page.put("pageHash",pageHash);
      var ack=semantic.codelistCsv(tenant,page,authority);
      if (joint) authority.run();
      CodelistProfiles.requireVersion(ack,joint?CodelistProfiles.version(request):CodelistPractice.PROFILE);
      require(ack.size()==3,"CODELIST_PAGE");
      int next=start+slice.size();
      require(pageHash.equals(ack.path("pageHash").textValue()) && ack.path("nextOffset").isInt()
          && next==ack.get("nextOffset").asInt(),"CODELIST_PAGE");
      checkpoint.advance(evidence,digest,next,"VERIFYING");
    }
  }

  static ObjectNode summary(JsonNode receipt) {
    if ("ouf.codelist.receipt.v3".equals(receipt.path("contract").textValue()) || "ouf.codelist.receipt.v2".equals(receipt.path("contract").textValue())) return CodelistCsvV2.summary(receipt);
    RowSchema.Codes.RECEIPT.verify(receipt);
    var out=JSON.createObjectNode().put("contract","ouf.codelist.summary.v1");
    for (String k:List.of("field","status","distinct","rows")) out.set(k,receipt.required(k));
    return checkCounts(out);
  }

  private static ObjectNode checkCounts(ObjectNode out) {
    RowSchema.Codes.SUMMARY.verify(out);
    for (String key:List.of("rows","distinct")) {
      var c=out.get(key);
      long missing=c.path("missing").asLong();
      require(c.path("total").asLong()==c.path("matched").asLong()+c.path("unmatched").asLong()+missing
          && c.path("ambiguous").asLong()<=c.path("unmatched").asLong(),"CODELIST_COVERAGE");
    }
    for (String key:List.of("matched","unmatched","ambiguous"))
      require(out.get("distinct").get(key).asLong()<=out.get("rows").get(key).asLong(),"CODELIST_COVERAGE");
    return out;
  }

  static ObjectNode validate(JsonNode evidence,JsonNode receipt) {
    RowSchema.Codes.EVIDENCE.verify(evidence);
    var out=summary(receipt);
    for (String key:List.of("tenant","sourceId","practiceRef","analysisId","revision","field","profileHash",
        "pinVersion","catalogHash","generation","basis","evidenceRef"))
      require(evidence.required(key).equals(receipt.get(key)),"CODELIST_PIN");
    require(hash(evidence).equals(receipt.path("evidenceHash").asText()),"CODELIST_COVERAGE");
    return coverage(evidence,out);
  }

  static ObjectNode coverage(JsonNode evidence,ObjectNode out) {
    checkCounts(out);
    require(evidence.required("field").equals(out.get("field")),"CODELIST_PIN");
    long total=0,missing=0;
    var distinct=new HashSet<JsonNode>();
    for (var item:evidence.required("observations")) {
      long n=item.required("frequency").asLong();
      total=Math.addExact(total,n);
      if (item.get("original").isNull()) missing=Math.addExact(missing,n);
      else distinct.add(item.get("original"));
    }
    require(total==out.at("/rows/total").asLong() && missing==out.at("/rows/missing").asLong()
        && distinct.size()==out.at("/distinct/total").asLong(),"CODELIST_COVERAGE");
    return out;
  }
}
