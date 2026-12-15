package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Projects the verified V62 streams. V61 is a separate source-wide withdrawal fence. */
final class RowPeriodicControl {
  enum Producer { ONBOARDING, AUTHORIZATION }
  record Event(ObjectNode wire,boolean live) {}
  record History(Long withdrawalSequence,boolean withdrawn,List<Event> onboarding,List<Event> authorization) {}

  private static final Set<String> V62=Set.of("eventId","tenant","sourceId","bundleRef","sequence","version",
      "effectiveAt","producer","operation","scope","authorityVersion","decisionRef","allowed","configRevision",
      "withdrawalHead","freshUntil");
  private static final Set<String> REPLY=Set.of("producer","recipient","grantHash","allowed","sequence","version",
      "scope","effectiveAt","expiresAt");

  private record Assent(Producer producer,String recipient,String grantHash,boolean allowed,long sequence,long version,
                        JsonNode scope,String effectiveAt,String expiresAt) {
    ObjectNode json() {
      return JSON.createObjectNode().put("producer",producer.name()).put("recipient",recipient).put("grantHash",grantHash)
          .put("allowed",allowed).put("sequence",sequence).put("version",version)
          .put("effectiveAt",effectiveAt).put("expiresAt",expiresAt).set("scope",scope.deepCopy());
    }
  }

  private RowPeriodicControl() {}

  static ObjectNode events(JsonNode facts,JsonNode mapping,String reader,History history,Instant now) {
    check(history.withdrawalSequence()!=null && !history.withdrawn()
        && history.withdrawalSequence()==counter(facts,"withdrawalSequence",0));
    var events=JSON.createObjectNode();
    var eventIds=new HashSet<String>();
    stream(events,Producer.ONBOARDING,history.onboarding(),facts,mapping,reader,now,eventIds);
    stream(events,Producer.AUTHORIZATION,history.authorization(),facts,mapping,reader,now,eventIds);
    return events;
  }

  private static void stream(ObjectNode events,Producer producer,List<Event> history,JsonNode facts,JsonNode mapping,
                             String reader,Instant now,Set<String> ids) {
    check(history!=null && !history.isEmpty());
    var stream=events.putArray(producer.name());
    var scope=facts.get("scope");
    var configRevision=counter(mapping,"configRevision",1);
    var versionId=text(mapping,"onboardingVersionId");
    var withdrawal=counter(facts,"withdrawalSequence",0);
    long version=0;
    for (var event:history) {
      var wire=event.wire().deepCopy();
      var entry=project(wire,producer,scope,reader,versionId);
      long next=counter(entry,"version",1);
      check(ids.add(text(entry,"eventId")) && counter(entry,"sequence",1)==stream.size()+1L && next>version
          && counter(wire,"configRevision",1)==configRevision && counter(wire,"withdrawalHead",0)<=withdrawal
          && !instant(entry,"effectiveAt").isAfter(now));
      version=next;
      stream.add(entry);
      if (stream.size()==history.size()) {
        var expiry=instant(facts,"expiresAt");
        check(event.live() && !entry.get("revoked").booleanValue() && counter(wire,"withdrawalHead",0)==withdrawal
            && expiry.isAfter(now) && !expiry.isAfter(instant(wire,"freshUntil"))
            && !expiry.isAfter(instant(entry,"effectiveAt").plus(1,ChronoUnit.DAYS)));
      }
    }
  }

  private static ObjectNode project(JsonNode wire,Producer producer,JsonNode scope,String reader,String versionId) {
    fields(wire,V62);
    check(producer.name().equals(text(wire,"producer")) && versionId.equals(text(wire,"version"))
        && wire.get("allowed").isBoolean());
    uuid(text(wire,"eventId"));
    uuid(text(wire,"version"));
    text(wire,"decisionRef");
    instant(wire,"effectiveAt");
    instant(wire,"freshUntil");
    for (String key:List.of("tenant","sourceId","bundleRef")) check(wire.get(key).equals(scope.get(key)));
    var ref=text(scope,"bundleRef");
    var nativeScope=text(wire,"scope");
    if (producer==Producer.ONBOARDING) {
      check("PUBLISH".equals(text(wire,"operation")) && ("PUBLISH:"+ref).equals(nativeScope));
    } else {
      check("MAPPING_READ".equals(text(wire,"operation")) && reader!=null && !reader.isBlank());
      // V62 stores the MAPPING_READ stream as a PostgreSQL jsonb string representation.
      var parsed=parse(("{\"stream\":"+nativeScope+"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
      fields(parsed,Set.of("stream"));
      check(JSON.createArrayNode().add("MAPPING_READ").add(ref).add(reader).equals(parsed.get("stream")));
    }
    var entry=JSON.createObjectNode().put("eventId",text(wire,"eventId")).put("tenant",text(wire,"tenant"))
        .put("sourceId",text(wire,"sourceId")).put("sequence",counter(wire,"sequence",1))
        .put("version",counter(wire,"authorityVersion",1)).put("revoked",!wire.get("allowed").booleanValue())
        .put("effectiveAt",text(wire,"effectiveAt"));
    return entry.set("scope",scope.deepCopy());
  }

  private static JsonNode head(JsonNode grant,Producer producer) {
    var stream=grant.path("events").path(producer.name());
    check(stream.isArray() && !stream.isEmpty());
    return stream.get(stream.size()-1);
  }

  private static ObjectNode response(JsonNode grant,String digest,Producer producer,JsonNode head,boolean allowed) {
    return new Assent(producer,"INGESTION_RUNTIME",digest,allowed,counter(head,"sequence",1),counter(head,"version",1),
        head.required("scope"),text(head,"effectiveAt"),text(grant,"expiresAt")).json();
  }

  // Expected C4 wire form. Serving it requires independent owner approval and final fencing.
  static ObjectNode yes(JsonNode grant,Producer producer) {
    var head=head(grant,producer);
    check(head.path("revoked").isBoolean() && !head.get("revoked").booleanValue());
    return response(grant,completeHash(grant),producer,head,true);
  }

  static void verifyYes(JsonNode grant,Producer producer,JsonNode reply,Instant now) {
    fields(reply,REPLY);
    check(reply.get("allowed").isBoolean() && reply.get("allowed").booleanValue()
        && !instant(head(grant,producer),"effectiveAt").isAfter(now)
        && canonical(yes(grant,producer)).equals(canonical(reply)));
  }

  // Only for a known original grant and a new authenticated negative head. A gap does not suppress a veto.
  static ObjectNode denial(JsonNode grant,Producer producer,ObjectNode veto,String reader,String versionId,Instant now) {
    var entry=project(veto,producer,grant.required("scope"),reader,versionId);
    var prior=head(grant,producer);
    check(entry.get("revoked").booleanValue() && !instant(entry,"effectiveAt").isAfter(now)
        && counter(entry,"sequence",1)>counter(prior,"sequence",1) && counter(entry,"version",1)>counter(prior,"version",1));
    return response(grant,completeHash(grant),producer,entry,false);
  }
}
