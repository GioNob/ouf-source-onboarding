package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;

final class RowPeriodicSlot {
  private RowPeriodicSlot() {}
  record Cadence(UUID receipt,long seconds,Instant published,Instant now,UUID run,String position) {}

  static String partition(JsonNode lot) {
    var scope=lot.required("scope");
    return hash(JSON.createArrayNode().add(scope.required("tenant")).add(scope.required("sourceId"))
        .add(scope.required("typeCode")).add(lot.required("partitionKey")));
  }

  // I alone observes insertion of its schedule. The authenticated first dueAt binds t0 exactly once.
  static long advance(Cadence cadence,ObjectNode request,ObjectNode previous,Optional<String> outcome) {
    var due=instant(request,"dueAt");
    long generation=counter(request,"snapshotGeneration",1);
    check(cadence.seconds()>=60 && cadence.seconds()<=2678400 && !due.isAfter(cadence.now()) && !due.isBefore(cadence.published())
        && cadence.receipt().toString().equals(text(request,"receiptId")));
    if (previous==null) {
      check(generation==1 && counter(request.get("base"),"sequenceNo",0)==0);
      return 0;
    }
    check(cadence.position()!=null && cadence.run()!=null && outcome.isPresent()
        && (generation!=2 || cadence.run().toString().equals(text(previous.get("lot"),"ingestionRunId")))
        && generation==counter(previous,"snapshotGeneration",1)+1
        && request.get("scopeId").equals(previous.get("scopeId"))
        && request.get("publicationId").equals(previous.get("publicationId"))
        && request.at("/lot/partitionKey").equals(previous.at("/lot/partitionKey")));
    var elapsed=Duration.between(instant(previous,"dueAt"),due);
    check(elapsed.isPositive() && elapsed.getNano()==0 && elapsed.getSeconds()%cadence.seconds()==0);
    var expected=previous.at("/lot");
    var base=request.required("base");
    for (String field:List.of("scope","partitionKey","sequenceNo","lotId","ingestionRunId"))
      check(base.get(field).equals(expected.get(field)));
    check(outcome.get().equals(text(base,"outcomeHash")));
    return elapsed.getSeconds()/cadence.seconds()-1;
  }
}
