package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import it.comune.trieste.ouf.onboarding.application.RowCsvTermCommands.Refusal;

/** One authenticated request, no ambient credentials or redirects. */
final class RowCsvTermGateway implements RowCsvTermCommands.Gateway {
  @FunctionalInterface
  interface Exchange {
    WorkflowThsApi.OwnerResponse send(HttpRequest.Builder request) throws IOException,InterruptedException;
  }
  private final Exchange exchange;
  private final ObjectMapper json;
  private final URI gateway;
  private static final String THS="/api/trusted-human/v1/semantic-approval-challenges/";

  RowCsvTermGateway(HttpClient http,ObjectMapper json,URI gateway,String bearer) {
    this(json,gateway,request->WorkflowThsApi.send(http,json,request,bearer,
        CsvResponseTime.limit(timeout(request))));
  }

  static Duration timeout(HttpRequest.Builder request) {
    return Duration.ofSeconds(request.build().uri().getPath().startsWith("/api/trusted-human/")?15:20);
  }

  RowCsvTermGateway(ObjectMapper json,URI gateway,Exchange exchange) {
    this.exchange=exchange;
    this.json=json;
    this.gateway=gateway;
  }

  static Refusal failure(int status,String code,String after) {
    if(status>=500 && (code.contains("INTEGRITY") || code.contains("INVALID") || code.contains("MISMATCH")))
      return new Refusal("CSV_TERM_INTEGRITY",null);
    if(Set.of(408,425,429,500,502,503,504).contains(status))
      return new Refusal("WAITING",Duration.ofSeconds(ThsRetryAfter.seconds(after)));
    if(status==401) return new Refusal("LOGIN_REQUIRED",null);
    if(status==403) return new Refusal("REVOKED",null);
    if(status==404 && "PROPOSAL_RECEIPT_NOT_FOUND".equals(code)) return new Refusal(code,null);
    if(status==409 && "SEM_REVIEW_BATCH_DISABLED".equals(code)) return new Refusal(code,null);
    if(status==409 && "SEMANTIC_ID_CONFLICT".equals(code)) return new Refusal("CSV_TERM_DUPLICATE",null);
    if(status==409 && "IDEMPOTENCY_KEY_REUSE".equals(code)) return new Refusal(code,null);
    if(status==409 && Set.of("PROPOSAL_RECONCILE_REQUIRED","SEM_REVIEW_BATCH_ALREADY_DECIDED",
        "APPROVAL_CHALLENGE_NOT_OPEN","SEM_REVIEW_BATCH_CHANGED","SEM_REVIEW_BATCH_ALREADY_RESUBMITTED",
        "SEM_REVIEW_BATCH_NOT_COLLECTING","DRAFT_VERSION_CONFLICT","CURRENT_GREEN_VALIDATION_REQUIRED",
        "SEM_REVIEW_BATCH_ITEMS_NOT_READY").contains(code)
        || status==412 && Set.of("SEM_REVIEW_BATCH_STALE_CARD","DRAFT_VERSION_CONFLICT").contains(code)
        || status==422 && Set.of("SEM_REVIEW_BATCH_ITEMS_NOT_READY","CURRENT_GREEN_VALIDATION_REQUIRED").contains(code))
      return new Refusal(code,Duration.ofSeconds(ThsRetryAfter.seconds(after)));
    if((status==409 || status==422) && "SEM_REVIEW_BATCH_ENUM_INCOMPLETE".equals(code))
      return new Refusal("CSV_TERM_VALUES_INCOMPLETE",null);
    if(status==422) return new Refusal("SEM_REVIEW_BATCH_TOO_LARGE".equals(code)?"CSV_TERM_GROUP_LIMIT":"CSV_TERM_INCOMPATIBLE",null);
    return new Refusal("CSV_TERM_INTEGRITY",null);
  }

  // Never journal the error text, headers or arbitrary owner fields.
  static ObjectNode details(JsonNode problem) {
    var out=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    if(problem.path("versionChanged").isBoolean()) out.set("versionChanged",problem.get("versionChanged"));
    var count=problem.path("fittingItemCount");
    if(count.isInt() && count.intValue()>=0 && count.intValue()<=100) out.set("fittingItemCount",count);
    if(identifier(problem.path("successorBatchId"))) out.set("successorBatchId",problem.get("successorBatchId"));
    for(var key:List.of("missingItems","extraItems")) {
      var rows=problem.path(key);
      if(!rows.isArray() || rows.size()>100) continue;
      var safe=out.putArray(key);
      for(var row:rows) {
        var v=row.path("expectedRowVersion");
        if(identifier(row.path("revisionId")) && identifier(row.path("validationRunId"))
            && v.isIntegralNumber() && v.canConvertToLong() && v.longValue()>=0)
          safe.add(((ObjectNode)row).deepCopy().retain("revisionId","validationRunId","expectedRowVersion"));
      }
    }
    return out;
  }

  private static boolean identifier(JsonNode n) {
    return n.isTextual() && n.asText().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
  }

  private JsonNode call(String path,String key,ObjectNode body) {
    try {
      var builder=HttpRequest.newBuilder(gateway.resolve(path));
      if(key!=null) builder.header("Idempotency-Key",key);
      if(body==null) builder.GET();
      else builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(RowCsvTermCommands.payload(body)));
      var reply=exchange.send(builder);
      int status=reply.statusCode();
      if(status<200 || status>=300) {
        JsonNode problem=json.createObjectNode();
        try { problem=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(reply.body()); } catch(IOException ignored) { }
        if(problem==null) problem=json.createObjectNode();
        var error=failure(status,problem.path("code").asText(""),reply.retryAfter());
        throw new Refusal(error.reason,error.delay,details(problem));
      }
      return json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(reply.body());
    } catch(IOException failure) {
      if(RowRetry.interruptedTransport(failure)) throw new Refusal("WAITING",Duration.ZERO);
      throw new Refusal("CSV_TERM_INTEGRITY",null);
    } catch(InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new Refusal("WAITING",Duration.ZERO);
    }
  }

  @Override public JsonNode command(String operation,String key,ObjectNode body) {
    if(!Set.of("create","validate","review","read","adopt").contains(operation)) throw new IllegalArgumentException();
    if(RowCsvTermCommands.payload(body).length>65536) throw new Refusal("CSV_TERM_GROUP_LIMIT",null);
    return call("/api/semantic/v1/proposal-commands/"+operation,key,body);
  }
  @Override public JsonNode card(String batch) { return call(THS+batch,null,null); }
  @Override public JsonNode decide(String batch,ObjectNode body) { return call(THS+batch+"/decision",null,body); }
  @Override public JsonNode search(String query,String domain) {
    return call("/api/semantic/v1/search?q="+URLEncoder.encode(query,StandardCharsets.UTF_8)
        +"&domain="+URLEncoder.encode(domain,StandardCharsets.UTF_8)+"&type=PROPERTY&status=ACTIVE&limit="+SEARCH_LIMIT,null,null);
  }
  @Override public JsonNode published(List<String> revisions) {
    var out=json.createObjectNode();
    var terms=out.putArray("terms");
    var missing=out.putArray("missing");
    for(var batch:PublishedReviewTerms.batches(revisions)) {
      var page=call("/api/trusted-human/v1/semantic-published-terms?revisionIds="+String.join(",",batch),null,null);
      var expected=new HashSet<>(batch);
      if(!page.path("terms").isArray() || !page.path("missing").isArray()) throw new Refusal("CSV_TERM_INTEGRITY",null);
      for(var term:page.get("terms")) {
        if(!expected.remove(term.path("revisionId").asText())) throw new Refusal("CSV_TERM_INTEGRITY",null);
        terms.add(term);
      }
      for(var id:page.get("missing")) {
        if(!expected.remove(id.asText())) throw new Refusal("CSV_TERM_INTEGRITY",null);
        missing.add(id);
      }
      if(!expected.isEmpty()) throw new Refusal("CSV_TERM_INTEGRITY",null);
    }
    return out;
  }
}
