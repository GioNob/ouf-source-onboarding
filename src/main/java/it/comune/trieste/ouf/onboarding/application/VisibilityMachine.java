package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;

/** Mutated only while holding the dataset row. Never persist a proposed target as the peer state. */
final class VisibilityMachine {
  final String tenant,source;
  final ObjectNode log;

  VisibilityMachine(String tenant,String source,ObjectNode log) {
    this.tenant=tenant;
    this.source=source;
    this.log=log;
  }

  ObjectNode current() { return (ObjectNode)log.get("state"); }
  ObjectNode flight() { return (ObjectNode)log.get("flight"); }
  boolean busy() { return flight()!=null || log.has("pending"); }
  boolean hidden(Instant now,long seconds) {
    return log.has("hidden") || log.has("confirm") || log.has("closingSince")
        && !Instant.parse(log.get("closingSince").asText()).plusSeconds(seconds).isAfter(now);
  }

  // Include a column being opened in the set that a later command can close.
  SortedSet<String> selected() {
    var values=iris(current().at("/open/columns"));
    if(flight()!=null) values.addAll(iris(flight().at("/open/columns")));
    return values;
  }

  void close(Collection<String> columns,Collection<String> links,UUID request,Instant at) {
    if(log.has("card")) log.set("review",log.at("/card/open/columns"));
    log.remove("card");
    if(!log.has("closingSince")) log.put("closingSince",at.toString());
    var pending=log.withObject("/pending");
    var item=open(columns,links).put("at",at.toString());
    pending.set(request.toString(),item);
  }

  private ObjectNode restrict(JsonNode target) {
    var result=(ObjectNode)target.deepCopy();
    for(var item:log.path("pending")) result=minus(result,item);
    return result;
  }

  void launch() {
    if(flight()!=null || !log.has("pending") || current()==null || log.has("restoreLimit")) return;
    var first=log.required("pending").fields().next();
    send(restrict(current().get("open")),UUID.fromString(first.getKey()),Instant.parse(first.getValue().required("at").asText()),
        current().get("number").asLong()+1);
  }

  void send(JsonNode target,UUID decision,Instant at,long number) {
    require(flight()==null,INVALID);
    log.set("flight",event(UUID.randomUUID(),tenant,source,current(),number,target,decision,at));
    if(log.has("pending")) log.set("sending",log.remove("pending"));
    log.remove("card");
  }

  /** No card and no closure outlives the publication. A delivery already in flight loses its turn. */
  void withdraw() {
    log.remove(List.of("pending","sending","card","confirm","closingSince","review"));
    log.put("hidden",true);
  }

  /** Reconcile an idle lookup, or settle exactly the event looked up by the worker. */
  void receive(ObjectNode remote,boolean applied,UUID approval,Instant now) {
    var before=current();
    var sent=flight();
    log.set("state",remote);
    log.remove("flight");
    if(remote.path("withdrawn").asBoolean()) {
      withdraw();
      return;
    }
    boolean version=before!=null && !remote.get("bundleRef").equals(before.get("bundleRef"));
    boolean same=before!=null && before.get("number").asLong()==remote.get("number").asLong()
        && before.get("stateHash").equals(remote.get("stateHash"));
    // Only an idle forward observation can carry a pending review across a technical advance.
    if((log.has("card") || log.has("confirm")) && !version && before!=null && !before.path("withdrawn").asBoolean() && sent==null && !busy()
        && !log.has("restoreLimit") && !log.has("ceiling") && !log.has("hidden")
        && remote.get("number").asLong()>before.get("number").asLong()
        && remote.get("open").equals(before.get("open"))) same=true;
    if(log.has("restoreLimit")) {
      // UDP behind: the approvals kept here still hold. Otherwise the most closed of all copies.
      boolean behind=before!=null && remote.get("number").asLong()<before.get("number").asLong();
      var limited=intersect(behind?before.get("open"):remote.get("open"),log.remove("restoreLimit"));
      if(before!=null) limited=intersect(limited,before.get("open"));
      var removed=minus(remote.get("open"),limited);
      if(!empty(removed)) close(iris(removed.get("columns")),iris(removed.get("links")),UUID.randomUUID(),now);
      log.set("ceiling",limited);
    }
    if(!same || version || sent!=null) {
      if(log.has("card")) log.set("review",log.at("/card/open/columns"));
      log.remove("card");
    }
    boolean settled=sent!=null && applied && remote.get("number").asLong()>=sent.get("number").asLong()
        && (version || empty(minus(remote.get("open"),sent.get("open"))));
    if(!settled && log.has("sending")) log.withObject("/pending").setAll((ObjectNode)log.remove("sending"));
    log.remove("sending");
    if(sent!=null && !settled && "OPEN".equals(sent.path("action").asText()))
      log.set("review",restrict(sent.get("open")).get("columns")); // Lost, not approved again: the person is asked.
    // Nothing to send for a lost opening when both sides already agree on the state before it.
    if(before!=null && !version && !settled && (!same || sent!=null && (log.has("pending") || log.has("ceiling")))) {
      // A refused opening is not an approval to open again. Retain the last confirmed ceiling.
      log.put("hidden",true);
      long old=before.get("number").asLong(), peer=remote.get("number").asLong();
      var ceiling=log.has("ceiling")?log.get("ceiling"):before.get("open");
      var target=restrict(peer<old && !log.has("confirm")?ceiling:intersect(ceiling,remote.get("open")));
      log.set("ceiling",target);
      boolean closes=empty(minus(target,remote.get("open"))); // What opens again always cites its approval.
      UUID decision=closes && log.has("pending")?UUID.fromString(log.get("pending").fieldNames().next()):approval;
      send(target,decision,now,Math.max(old,peer)+1);
      return;
    }
    if(settled && "OPEN".equals(sent.path("action").asText())) log.put("approval",sent.get("decisionRef").textValue());
    if(version) log.remove("approval");
    log.remove("ceiling");
    launch();
    if(!busy()) log.remove(List.of("hidden","closingSince"));
  }
}
