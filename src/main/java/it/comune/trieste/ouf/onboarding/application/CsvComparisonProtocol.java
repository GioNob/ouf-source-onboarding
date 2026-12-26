package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.onboarding.application.CsvComparison.*;
import java.time.*;

/** The checkpoint contains pins and the next request, never the rows. */
final class CsvComparisonProtocol {
  final ObjectNode start,log;
  final Manifest manifest;

  CsvComparisonProtocol(ObjectNode start,Manifest manifest,ObjectNode log) {
    this.start=start;
    this.manifest=manifest;
    this.log=log;
  }

  String op() { return log.required("op").asText(); }
  String ref() { return log.path("comparisonRef").textValue(); }

  ObjectNode request(ObjectNode group) {
    var pin=JSON.createObjectNode().put("comparisonRef",ref());
    return switch(op()) {
      case "start" -> start.deepCopy();
      case "resume" -> pin.put("after",log.path("after").asInt());
      case "group" -> withRef(group,ref());
      case "finish" -> manifest.finish(ref());
      case "lookup" -> pin;
      case "differences" -> log.required("query").deepCopy();
      default -> throw new IllegalStateException("CSV_DRIFT");
    };
  }

  /** After loss of a group response ask about that gap. Start itself is the idempotent reservation. */
  void reconcile() {
    switch(op()) {
      case "group" -> log.put("op","resume").put("after",log.required("number").intValue()-1);
      case "finish" -> log.put("op","lookup");
      default -> { }
    }
  }

  boolean expired(Instant time) {
    return log.has("expiresAt") && !"APPLIED".equals(log.at("/result/state").asText())
        && !time.isBefore(Instant.parse(log.get("expiresAt").asText()));
  }

  void stop(String state,String code) {
    log.put("state",state).put("code",code);
    log.remove("page");
  }

  /** A non-null return is a page of acknowledgements to verify and save in the same transaction. */
  JsonNode accept(JsonNode response,Instant now) {
    if(op().equals("differences")) {
      verifyPage(log.get("query"),response,log.get("result"));
      log.set("page",response);
      log.put("state",log.at("/result/state").asText());
      return null;
    }
    String state=response.path("state").asText();
    boolean progress="RECEIVING".equals(state);
    check(progress?"progress":"result",response,progress?PAGE:MAX_BYTES);
    require(ref()==null || ref().equals(response.get("comparisonRef").asText()),"CSV_REF");
    log.set("comparisonRef",response.get("comparisonRef"));
    if(response.has("code")) {
      stop(state,response.required("code").asText());
      return null;
    }
    for(String name:List.of("openedAt","expiresAt")) {
      require(!log.has(name) || log.get(name).equals(response.required(name)),"CSV_DRIFT");
      log.set(name,response.required(name));
    }
    Instant opened=Instant.parse(response.get("openedAt").asText());
    require(opened.plus(Duration.ofDays(7)).equals(Instant.parse(response.get("expiresAt").asText())),"CSV_EXPIRED");
    if(!"APPLIED".equals(state) && expired(now)) {
      stop("EXPIRED","CSV_EXPIRED");
      return null;
    }
    if(!progress) {
      verifyResult(start,manifest,response);
      if(log.has("result")) {
        var old=log.get("result");
        for(String pin:List.of("comparisonHash","candidateHash","generationRef"))
          require(!old.has(pin) || old.get(pin).equals(response.get(pin)),"CSV_DRIFT");
      }
      log.set("result",response);
      log.put("state",state);
      return null;
    }
    require(!log.has("result") && !op().equals("finish"),"CSV_DRIFT");
    var pairs=response.get("received");
    int last=op().equals("resume")?log.get("after").intValue():0;
    boolean acknowledged=false;
    for(var pair:pairs) {
      int n=pair.get("groupNo").intValue();
      require(n>last && n<=manifest.count(),"CSV_GROUP_CONFLICT");
      last=n;
      if(n==log.path("number").asInt()) acknowledged=true;
    }
    boolean more=response.get("more").booleanValue();
    require(!more || (!pairs.isEmpty() && last<manifest.count()),"CSV_DRIFT");
    if(op().equals("group")) {
      require(acknowledged || more && log.get("number").asInt()>last,"CSV_GROUP_CONFLICT");
      // A group reply always carries the first page. It must not reset a completed scan.
      log.put("accepted",log.get("number").intValue());
    } else {
      log.put("after",last);
      if(more) {
        log.put("op","resume").put("state","PENDING");
        return pairs;
      }
    }
    log.put("op","missing").put("state","PENDING");
    return pairs;
  }
}
