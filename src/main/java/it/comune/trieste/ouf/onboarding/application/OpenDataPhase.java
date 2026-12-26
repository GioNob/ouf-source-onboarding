package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.OpenDataDelivery.*;
import static it.comune.trieste.ouf.onboarding.application.OpenDataWire.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.require;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.UUID;

/** V111 derives the phase from the durable journal, including after an offline restore. */
enum OpenDataPhase {
  READ, PREPARE, COMPUTING, APPROVE, STOP_BASE, STOP,
  /**
   * Not in the journal: the disabled source says it, and it wins over every other phase. It ends when UDP says withdrawn,
   * or that it has no such data set: UDP has the withdrawal already, so an older copy of it cannot bring them back.
   */
  WITHDRAWING;

  boolean removing() { return this==STOP_BASE || this==STOP || this==WITHDRAWING; }

  boolean lookup(long attempt) { return this!=STOP || attempt>1; }

  long delay(RuntimeException failure,long attempt) {
    int step=(int)Math.min(attempt,Integer.MAX_VALUE);
    // Reading never gives up: a source that stays blocked would be hidden at its next renewal, even if never published.
    if(removing() || this==READ) {
      // The shared closure scheduler caps a single sleep at a day. Keep a longer valid UDP hint.
      var hint=RowCsvPractice.retryDelay(failure);
      return Math.max(VisibilityDelivery.pause(step,failure),hint==null?0:hint.toSeconds());
    }
    return OpenDataVersion.delay(failure,step);
  }

  enum Next { IDLE, POLL_DRAFT, SEND_STOP, RETRY_STOP }

  // An absent receipt is not a refusal. Only an authenticated negative receipt consumes a STOP.
  Next receive(ObjectNode j,ObjectNode peer,boolean applied,String tenant,String source,Instant now) {
    if(peer==null) { // Only WITHDRAWING.
      j.put("absent",true);
      return Next.IDLE;
    }
    var before=j.path("state");
    var event=j.get("flight");
    OpenDataRows.remember(j,before.path("rule"));
    OpenDataRows.remember(j,peer.path("rule"));
    j.set("state",peer);
    j.remove("unsettled");
    if(peer.path("withdrawn").asBoolean()) {
      j.remove("stop");
      forget(j);
      j.put("result","STOP");
      return Next.IDLE;
    }
    switch(this) {
      case WITHDRAWING -> { return Next.RETRY_STOP; }
      case STOP_BASE -> {
        stop(j,tenant,source,VisibilityWire.uuid(j.remove("stop")),now);
        return Next.SEND_STOP;
      }
      case STOP -> {
        if(!applied) {
          var decision=VisibilityWire.uuid(event.get("decisionRef"));
          forget(j);
          j.put("minimum",event.required("number").asLong());
          stop(j,tenant,source,decision,now);
          return Next.RETRY_STOP;
        }
        require("STOPPED".equals(peer.path("status").asText())
            && peer.path("number").asLong()>=event.path("number").asLong(),"OPEN_DATA_STOP");
        forget(j);
        j.put("result","STOP");
        return Next.IDLE;
      }
      case APPROVE -> {
        var removed=j.path("removed");
        forget(j);
        j.put("result",applied?"APPROVE":"REFUSED");
        if(applied && peer.path("number").asLong()==event.path("number").asLong()
            && peer.path("rule").equals(j.get("rule"))) {
          for(var id:removed) j.withObject("/exclusions").remove(id.asText());
          return Next.IDLE;
        }
      }
      case PREPARE -> {
        j.remove("flight");
        if(applied && same(before,peer)) j.put("prepared",true).put("result","PREPARE");
        else {
          forget(j);
          j.put("result","REFUSED");
        }
      }
      case COMPUTING, READ -> { }
    }
    if(requiresStop(before,peer)) {
      j.put("minimum",Math.addExact(before.path("number").asLong(),1));
      stop(j,tenant,source,UUID.randomUUID(),now);
      return Next.SEND_STOP;
    }
    if(j.has("prepared")) {
      var draft=peer.path("draft");
      if(!same(before,peer) || !draft.isObject() || draft.path("number").asLong()!=peer.path("number").asLong()+1
          || !before.path("bundleRef").equals(peer.get("bundleRef"))
          || !now.isBefore(Instant.parse(j.get("expires").asText()))
          || j.has("draftHash") && !j.get("draftHash").equals(draft.get("draftHash"))) {
        forget(j);
        j.put("result","REFUSED");
      } else {
        if("COMPUTING".equals(draft.path("status").asText())) return Next.POLL_DRAFT;
        j.set("signals",draft.required("signals"));
        if(draft.hasNonNull("draftHash")) j.set("draftHash",draft.get("draftHash"));
      }
    }
    return Next.IDLE;
  }
}
