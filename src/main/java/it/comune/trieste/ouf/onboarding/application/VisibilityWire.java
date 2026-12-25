package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;

final class VisibilityWire {
  static final String INVALID="VISIBILITY_INVALID";
  static final String EMPTY="sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
  static final int LIMIT=262144;

  static UUID uuid(JsonNode value) {
    require(value.isTextual(),INVALID);
    UUID id=UUID.fromString(value.textValue());
    require(id.toString().equals(value.textValue()),INVALID);
    return id;
  }

  static void base(JsonNode node,String number,String hash) {
    var n=node.path(number);
    require(n.isIntegralNumber() && n.canConvertToLong() && n.longValue()>=0
        && node.path(hash).asText("").matches("sha256:[0-9a-f]{64}"),INVALID);
  }

  static SortedSet<String> iris(JsonNode values) {
    require(values.isArray(),INVALID);
    var out=new TreeSet<String>();
    for(var item:values) {
      require(item.isTextual() && item.textValue().matches("[a-zA-Z][a-zA-Z0-9+.-]*:\\S+")
          && (out.isEmpty() || out.last().compareTo(item.textValue())<0),INVALID);
      out.add(item.textValue());
    }
    return out;
  }

  static ObjectNode open(Collection<String> columns,Collection<String> links) {
    var out=JSON.createObjectNode();
    out.set("columns",JSON.valueToTree(new TreeSet<>(columns)));
    out.set("links",JSON.valueToTree(new TreeSet<>(links)));
    return out;
  }

  static ObjectNode intersect(JsonNode left,JsonNode right) { return combine(left,right,true); }
  static ObjectNode minus(JsonNode left,JsonNode right) { return combine(left,right,false); }
  private static ObjectNode combine(JsonNode left,JsonNode right,boolean intersection) {
    var out=JSON.createObjectNode();
    for(String key:List.of("columns","links")) {
      var values=iris(left.required(key));
      if(intersection) values.retainAll(iris(right.required(key)));
      else values.removeAll(iris(right.required(key)));
      out.set(key,JSON.valueToTree(values));
    }
    return out;
  }

  static boolean empty(JsonNode value) { return value.required("columns").isEmpty() && value.required("links").isEmpty(); }

  static ObjectNode lookup(String tenant,String source,String ref,UUID id,ObjectNode event) {
    return JSON.createObjectNode().put("eventId",event==null?id.toString():event.required("eventId").textValue())
        .put("bodyHash",event==null?EMPTY:hash(event)).put("tenant",tenant).put("sourceId",source)
        .put("bundleRef",event==null?ref:event.required("bundleRef").textValue());
  }

  static ObjectNode event(UUID id,String tenant,String source,JsonNode state,long number,JsonNode target,
                          UUID decision,Instant at) {
    return encode(id,tenant,source,state,number,target,minus(target,state.required("open")),decision,at);
  }

  static ObjectNode encode(UUID id,String tenant,String source,JsonNode state,long number,JsonNode target,
                           JsonNode opened,UUID decision,Instant at) {
    var body=JSON.createObjectNode().put("eventId",id.toString()).put("tenant",tenant).put("sourceId",source)
        .put("bundleRef",state.required("bundleRef").textValue()).put("number",number)
        .put("baseNumber",state.required("number").longValue()).put("baseHash",state.required("stateHash").textValue())
        .put("action",empty(opened)?"CLOSE":"OPEN").put("decisionRef",decision.toString()).put("effectiveAt",at.toString());
    body.set("open",target);
    body.set("opened",opened);
    require(size(body)<=LIMIT,INVALID);
    return body;
  }

  static void state(JsonNode s) {
    require(s.isObject() && s.size()==5 && !s.path("bundleRef").asText("").isBlank() && s.get("bundleRef").isTextual()
        && s.path("withdrawn").isBoolean() && s.path("open").size()==2,INVALID);
    base(s,"number","stateHash");
    iris(s.at("/open/columns"));
    iris(s.at("/open/links"));
    require(!s.get("withdrawn").booleanValue() || empty(s.get("open")),INVALID);
  }

  static ObjectNode verify(ObjectNode reply,ObjectNode query,boolean lookup) {
    require(size(reply)<=LIMIT && query.required("eventId").equals(reply.get("eventId"))
        && query.required("bodyHash").equals(reply.get("bodyHash")),INVALID);
    if(reply.has("status")) {
      require(lookup && reply.size()==4 && "ABSENT".equals(reply.path("status").textValue()),INVALID);
    } else {
      require(reply.size()==6 && reply.path("duplicate").isBoolean() && reply.path("applied").isBoolean(),INVALID);
      if(reply.get("applied").booleanValue()) uuid(reply.path("receiptRef"));
      else require(reply.path("receiptRef").isNull(),INVALID);
    }
    var s=reply.required("state");
    if(s.isNull()) {
      require(reply.has("status"),INVALID);
      return null;
    }
    state(s);
    return (ObjectNode)s;
  }
}
