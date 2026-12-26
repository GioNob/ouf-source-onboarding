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
    var j=read(source);
    var state=j.path("state");
    var out=JSON.createObjectNode().put("number",state.path("number").asLong())
        .put("status",state.path("status").asText("OFF")).put("stop",OpenDataDelivery.stopping(j))
        .put("unsettled","APPROVE".equals(j.at("/flight/action").asText()));
    out.set("rule",state.get("rule"));
    if(OpenDataDelivery.stopping(j) && j.has("flight")) out.set("removal",j.get("flight"));
    return out;
  }

  private ObjectNode read(String source) {
    return db.sql("select journal from ouf_onboarding.csv_open_data where tenant_id=:t and source_id=:s")
        .param("t",tenant).param("s",source).query((r,i)->parseFile(r.getString(1))).optional().orElseGet(JSON::createObjectNode);
  }

  static void reconcile(ObjectNode j,JsonNode saved,String tenant,String source,Instant epoch) {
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
    var j=read(source);
    boolean stopping=OpenDataDelivery.stopping(j);
    reconcile(j,item==null?null:item.get("openData"),tenant,source,epoch);
    boolean newStop=!stopping && OpenDataDelivery.stopping(j);
    db.sql("""
        insert into ouf_onboarding.csv_open_data as d(tenant_id,source_id,journal)
        values(:t,:s,cast(:j as jsonb)) on conflict(tenant_id,source_id) do update
        set journal=excluded.journal,checked_at=null,fence=null,
            first_at=case when not :newStop then d.first_at end,
            attempts=case when :newStop then 0 else d.attempts end,
            waiting=case when not :newStop then d.waiting end,blocked=d.blocked and not :newStop,
            due_at=case when :newStop or d.attempts=0 then clock_timestamp() else d.due_at end
        """).param("t",tenant).param("s",source).param("j",canonical(j)).param("newStop",newStop).update();
  }
}
