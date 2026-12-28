package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** UDP as the shared contract describes it. It keeps its own state, which a restore can bring back in time. */
final class VisibilityPeer {
  record Copy(ObjectNode state,Map<String,ObjectNode> receipts) {}
  private ObjectNode state;
  private Map<String,ObjectNode> receipts=new HashMap<>();
  final List<ObjectNode> wire=new ArrayList<>();
  /** What the next events receive instead of an answer. The lookups still work. */
  final Deque<RuntimeException> refusals=new ArrayDeque<>();
  RuntimeException down;

  VisibilityPeer(String ref,Collection<String> columns) { state=state(ref,0,open(columns,List.of()),false); }

  private static ObjectNode state(String ref,long number,ObjectNode open,boolean withdrawn) {
    var seal=JSON.createObjectNode().put("contract","ouf.visibility.v1").put("withdrawn",withdrawn);
    seal.setAll(open);
    var out=JSON.createObjectNode().put("bundleRef",ref).put("number",number).put("stateHash",hash(seal)).put("withdrawn",withdrawn);
    out.set("open",open);
    return out;
  }

  Copy copy() { return new Copy(state.deepCopy(),new HashMap<>(receipts)); }
  void restore(Copy copy) {
    state=copy.state.deepCopy();
    receipts=new HashMap<>(copy.receipts);
  }
  SortedSet<String> columns() { return iris(state.at("/open/columns")); }
  /** A version of the same data becomes the visible one, or another revision is recorded. */
  void enter(String ref,Collection<String> columns) {
    state=state(ref,state.get("number").asLong()+1,open(columns,List.of()),false);
  }
  boolean withdrawn() { return state.get("withdrawn").asBoolean(); }
  ObjectNode current() { return state; }

  private ObjectNode answer(ObjectNode receipt,boolean duplicate) {
    var out=receipt.deepCopy().put("duplicate",duplicate);
    out.set("state",state.deepCopy());
    return out;
  }

  ObjectNode visibility(ObjectNode body,boolean lookup) {
    if(down!=null) throw down;
    String id=body.get("eventId").asText(),digest=lookup?body.get("bodyHash").asText():hash(body);
    var known=receipts.get(id);
    if(known!=null) {
      require(known.get("bodyHash").asText().equals(digest),INVALID);
      return answer(known,true);
    }
    if(lookup) {
      var out=JSON.createObjectNode().put("status","ABSENT").put("eventId",id).put("bodyHash",digest);
      out.set("state",state.deepCopy());
      return out;
    }
    if(!refusals.isEmpty()) throw refusals.pop();
    long number=body.get("number").asLong(),mine=state.get("number").asLong();
    boolean close=body.get("action").asText().equals("CLOSE"),same=body.get("baseNumber").asLong()==mine
        && body.get("baseHash").equals(state.get("stateHash"));
    var receipt=JSON.createObjectNode().put("eventId",id).put("bodyHash",digest);
    if(withdrawn() || number<=mine || !close && !same) return answer(receipt.putNull("receiptRef").put("applied",false),false);
    ObjectNode open=body.get("open").deepCopy();
    if(close) open=intersect(open,state.get("open"));
    state=state(state.get("bundleRef").asText(),number,open,false);
    wire.add(body.deepCopy());
    receipts.put(id,receipt.put("receiptRef",UUID.randomUUID().toString()).put("applied",true));
    return answer(receipt,false);
  }

  ObjectNode withdraw(ObjectNode body) {
    if(down!=null) throw down;
    if(!refusals.isEmpty()) throw refusals.pop();
    boolean before=withdrawn();
    if(!before) state=state(state.get("bundleRef").asText(),state.get("number").asLong()+1,open(List.of(),List.of()),true);
    return JSON.createObjectNode().put("eventId",body.get("eventId").asText()).put("bodyHash",hash(body))
        .put("receiptRef",UUID.randomUUID().toString()).put("duplicate",before);
  }
}
