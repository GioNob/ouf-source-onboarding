package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.*;
import java.util.*;

/** Closed selectors. No Jackson scalar coercion, browser-supplied names, identity or authority. */
public final class CsvHuman {
  static final long MAX=9007199254740991L;
  static final String BAD="ROW_ARGUMENTS";
  static final Set<String> REASONS=Set.of("RETRY_AFTER_SERVICE_RECOVERY","RETRY_AFTER_CAPACITY_RECOVERY",
      "RETRY_AFTER_CONFIGURATION_RECOVERY","RETRY_RECONCILIATION");

  public static UUID id(String s) {
    require(s!=null && s.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") && !s.equals(new UUID(0,0).toString()),BAD);
    return UUID.fromString(s);
  }

  static void fields(JsonNode body,String... keys) {
    require(body.isObject() && body.size()==keys.length && Arrays.stream(keys).allMatch(body::has),BAD);
  }

  static long number(JsonNode node,long min,long max) {
    require(node.isIntegralNumber() && node.canConvertToLong() && node.longValue()>=min && node.longValue()<=max,BAD);
    return node.longValue();
  }

  static ObjectNode selector(String op,byte[] raw) {
    var b=parse(raw);
    switch(op) {
      case "selection" -> {
        if(b.has("selectionRef")) {
          fields(b,"selectionRef");
          id(b.get("selectionRef").textValue());
        } else {
          fields(b,"analysisId","selectionRevision","commandKey");
          id(b.get("commandKey").textValue());
          require(b.path("analysisId").asText("").matches("[a-f0-9]{64}") && b.get("analysisId").isTextual(),BAD);
          number(b.get("selectionRevision"),1,MAX);
        }
        return b;
      }
      case "choose" -> {
        fields(b,"expectedVersion","commandKey","mode","optionId");
        id(b.get("commandKey").textValue());
        number(b.get("expectedVersion"),1,MAX);
        if("REPLACE".equals(b.get("mode").textValue())) id(b.get("optionId").textValue());
        else require("NEW".equals(b.get("mode").textValue()) && b.get("optionId").isNull(),BAD);
        return b;
      }
      case "lookup" -> fields(b,"revision");
      case "differences" -> {
        fields(b,"revision","offset","limit","comparisonHash");
        require(b.path("comparisonHash").asText("").matches("sha256:[a-f0-9]{64}"),BAD);
        number(b.get("offset"),0,Integer.MAX_VALUE);
        number(b.get("limit"),1,100);
      }
      case "renew" -> {
        fields(b,"revision","version","decisionRef","reason","attempts","seconds");
        number(b.get("version"),0,MAX);
        id(b.get("decisionRef").textValue());
        try {
          number(b.get("seconds"),1,86400);
          number(b.get("attempts"),1,128);
          require(REASONS.contains(b.get("reason").asText("")),BAD);
        } catch(IllegalArgumentException invalid) { throw new IllegalArgumentException("CSV_RENEWAL_INVALID"); }
      }
      case "rename" -> {
        fields(b,"revision","configurationHash","commandKey","pairs");
        require(b.path("configurationHash").asText("").matches("sha256:[a-f0-9]{64}"),BAD);
        id(b.get("commandKey").textValue());
        var pairs=b.get("pairs");
        require(pairs.isArray() && !pairs.isEmpty() && pairs.size()<=512,BAD);
        var from=new HashSet<Long>();
        var to=new HashSet<Long>();
        for(var pair:pairs) {
          fields(pair,"fromOrdinal","toOrdinal");
          require(from.add(number(pair.get("fromOrdinal"),0,511)) && to.add(number(pair.get("toOrdinal"),0,511)),"CSV_RENAME");
        }
      }
      default -> throw new IllegalArgumentException(BAD);
    }
    number(b.get("revision"),1,Integer.MAX_VALUE);
    return b;
  }

  static ObjectNode page(int revision,JsonNode page) {
    var result=JSON.createObjectNode().put("revision",revision);
    for(String name:List.of("comparisonHash","offset","nextOffset")) result.set(name,page.required(name));
    var items=result.putArray("items");
    for(var change:page.required("items")) {
      var item=items.addObject();
      for(String name:List.of("action","ordinal","uncertain")) item.set(name,change.required(name));
      item.set("previousOrdinal",change.required("previous").get("ordinal"));
      item.set("previousSequenceNo",change.required("previous").get("sequenceNo"));
    }
    return result;
  }

  public static boolean rateLimited(RuntimeException failure) {
    return failure instanceof RowDelivery.Transient wait && wait.status==429;
  }

  public static long retry(RuntimeException failure) {
    var cause=CsvComparisons.classified(failure);
    return cause instanceof CsvComparisons.Wait w?Math.clamp(w.delay.plusMillis(999).toSeconds(),5,86400):0;
  }

  /** Only request-scoped identity metadata, never a token. */
  public record Reviewer(PrincipalContext actor,String client,Instant expiresAt) {
    void active() {
      if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null
          || client==null || client.isBlank() || expiresAt==null || !Instant.now().isBefore(expiresAt))
        throw new SecurityException();
    }
  }
}
