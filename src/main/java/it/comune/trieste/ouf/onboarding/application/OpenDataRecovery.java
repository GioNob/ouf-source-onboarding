package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Runs only inside the serializable offline import/export of visibility. No draft or approval is replayed. */
record OpenDataRecovery(JdbcClient db,String tenant) {
  ObjectNode snapshot(String source) {
    var local=read(source);
    var j=local.journal;
    var state=j.path("state");
    var out=JSON.createObjectNode().put("number",state.path("number").asLong())
        .put("status",state.path("status").asText("OFF")).put("stop",OpenDataDelivery.stopping(j))
        .put("unsettled","APPROVE".equals(j.at("/flight/action").asText()));
    out.set("rule",state.get("rule"));
    if(j.has("exclusions")) out.set("exclusions",j.get("exclusions"));
    if(OpenDataDelivery.stopping(j)) {
      if(j.has("flight")) out.set("removal",j.get("flight"));
      else {
        out.set("decision",j.get("stop"));
        if(j.has("minimum")) out.set("minimum",j.get("minimum"));
      }
      out.set("progress",local.progress);
    }
    return out;
  }

  private record Saved(ObjectNode journal,ObjectNode progress) {}

  private Saved read(String source) {
    return db.sql("""
        select journal,attempts,first_at,due_at,waiting from ouf_onboarding.csv_open_data
        where tenant_id=:t and source_id=:s
        """).param("t",tenant).param("s",source).query((r,i)->{
          var progress=JSON.createObjectNode().put("attempts",r.getLong(2)).put("waiting",r.getString(5));
          if(r.getTimestamp(3)!=null) progress.put("firstAt",r.getTimestamp(3).toInstant().toString());
          if(r.getTimestamp(4)!=null) progress.put("dueAt",r.getTimestamp(4).toInstant().toString());
          return new Saved(parseFile(r.getString(1)),progress);
        }).optional().orElseGet(()->new Saved(JSON.createObjectNode(),JSON.createObjectNode()));
  }

  private static UUID decision(JsonNode j) {
    return VisibilityWire.uuid(j.has("stop")?j.get("stop"):j.at("/flight/decisionRef"));
  }

  private static final String INVALID="OPEN_DATA_RESTORE";

  // Accept only a canonical closing event for the publication selected by VisibilityRecovery.
  private ObjectNode removal(JsonNode item,String source,JsonNode saved) {
    var event=saved.get("removal");
    var pending=JSON.createObjectNode();
    if(event==null) {
      pending.put("stop",VisibilityWire.uuid(saved.required("decision")).toString());
      if(saved.has("minimum")) pending.set("minimum",saved.get("minimum"));
    } else {
      VisibilityWire.base(event,"baseNumber","baseHash");
      var state=JSON.createObjectNode().put("bundleRef",item.required("bundleRef").asText())
          .put("number",event.get("baseNumber").asLong()).put("stateHash",event.get("baseHash").asText());
      long number=event.required("number").asLong();
      var expected=OpenDataWire.event(VisibilityWire.uuid(event.get("eventId")),tenant,source,state,number,"STOP",
          null,null,VisibilityWire.uuid(event.get("decisionRef")),Instant.parse(event.required("effectiveAt").asText()));
      require(number>state.get("number").asLong() && hash(expected).equals(hash(event)),INVALID);
      pending.set("flight",event);
    }
    return pending;
  }

  private static void retain(ObjectNode j,JsonNode saved) {
    OpenDataRows.remember(j,j.at("/state/rule"));
    OpenDataRows.remember(j,j.path("rule"));
    if(saved==null) return;
    OpenDataRows.remember(j,saved.path("rule"));
    if(saved.has("exclusions")) {
      var rows=saved.get("exclusions");
      require(rows.isObject(),INVALID);
      rows.fields().forEachRemaining(e->{
        VisibilityWire.uuid(JSON.getNodeFactory().textNode(e.getKey()));
        require(e.getValue().asText().matches("sha256:[a-f0-9]{64}"),INVALID);
        j.withObject("/exclusions").set(e.getKey(),e.getValue());
      });
    }
  }

  static void reconcile(ObjectNode j,JsonNode saved,String tenant,String source,Instant epoch) {
    retain(j,saved);
    // An existing removal keeps its identity and budget, including after a lost response.
    if(OpenDataDelivery.stopping(j)) return;
    var state=j.path("state");
    boolean unproven=saved==null || !saved.isObject() || !saved.path("number").isIntegralNumber()
        || saved.path("stop").asBoolean() || saved.path("unsettled").asBoolean()
        || "STOPPED".equals(saved.path("status").asText()) || "STOPPED".equals(state.path("status").asText())
        || "APPROVE".equals(j.at("/flight/action").asText())
        || saved.path("number").asLong()!=state.path("number").asLong()
        || !saved.path("rule").equals(state.path("rule"));
    OpenDataDelivery.forget(j);
    if(unproven) {
      if(saved!=null && saved.path("number").isIntegralNumber()) {
        long highest=Math.max(saved.path("number").asLong(),saved.at("/removal/number").asLong());
        j.put("minimum",Math.addExact(highest,1));
      }
      OpenDataDelivery.stop(j,tenant,source,UUID.randomUUID(),epoch);
    }
  }

  void restore(String source,JsonNode item,Instant epoch) {
    var local=read(source);
    var j=local.journal;
    var saved=item==null?null:item.get("openData");
    boolean stopping=OpenDataDelivery.stopping(j);
    boolean resume=saved!=null && saved.path("stop").asBoolean() && (saved.has("removal") || saved.has("decision"));
    var progress=local.progress;
    if(resume) {
      retain(j,saved);
      require(source.equals(item.required("sourceId").asText()),INVALID);
      var pending=removal(item,source,saved);
      var incoming=saved.path("progress");
      // A legacy exported flight may already have reached UDP. Always look it up before sending.
      if(incoming.isMissingNode()) incoming=JSON.createObjectNode().put("attempts",1).put("firstAt",epoch.toString());
      var count=incoming.required("attempts");
      require(count.isIntegralNumber() && count.canConvertToLong() && count.longValue()>=0
          && (count.longValue()==0 || incoming.hasNonNull("firstAt")),INVALID);
      boolean same=stopping && decision(j).equals(decision(pending));
      long attempts=count.longValue(),localAttempts=progress.path("attempts").asLong();
      if(!stopping || same && (attempts>localAttempts || attempts==localAttempts && j.has("stop") && pending.has("flight"))) {
        OpenDataDelivery.forget(j);
        j.remove(List.of("stop","result","evidence","rule","input","signals","minimum"));
        j.setAll(pending);
        j.put("revision",decision(j).toString());
        progress=(ObjectNode)incoming;
      }
    } else {
      reconcile(j,saved,tenant,source,epoch);
      if(!stopping && OpenDataDelivery.stopping(j)) progress=JSON.createObjectNode();
    }
    boolean closing=OpenDataDelivery.stopping(j);
    db.sql("""
        insert into ouf_onboarding.csv_open_data as d(tenant_id,source_id,journal,attempts,first_at,due_at,waiting)
        values(:t,:s,cast(:j as jsonb),:attempts,:first,coalesce(:due,clock_timestamp()),:waiting)
        on conflict(tenant_id,source_id) do update set journal=excluded.journal,checked_at=null,fence=null,
          attempts=excluded.attempts,first_at=excluded.first_at,waiting=excluded.waiting,
          blocked=d.blocked and not :closing,due_at=excluded.due_at
        """).param("t",tenant).param("s",source).param("j",canonical(j)).param("closing",closing)
        .param("attempts",progress.path("attempts").asLong())
        .param("first",time(progress,"firstAt"),java.sql.Types.TIMESTAMP)
        .param("due",time(progress,"dueAt"),java.sql.Types.TIMESTAMP)
        .param("waiting",progress.path("waiting").textValue(),java.sql.Types.VARCHAR).update();
  }

  private static java.sql.Timestamp time(JsonNode progress,String name) {
    return progress.hasNonNull(name)?java.sql.Timestamp.from(Instant.parse(progress.get(name).asText())):null;
  }
}
