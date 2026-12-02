package it.comune.trieste.ouf.onboarding.application;

import java.util.*;

/** Owner projections for ouf.next-step.v1. Only fixed Italian messages can instruct the agent. */
public final class SourceApiNext {
  private SourceApiNext() {}
  public static final String PREPARE = "source.api.prepare", COLLECTIONS = "source.api.collections.read";
  private static final String CHOOSE = "Chiedi all'utente quale collezione acquisire: ognuna diventa una sorgente distinta.";
  public static Map<String,Object> step(String action,String reason,String message) {
    var out = new LinkedHashMap<String,Object>();
    out.put("contract","ouf.next-step.v1");
    out.put("action",action);
    out.put("reasonCode",reason);
    out.put("userMessage",message);
    return out;
  }
  public static Map<String,Object> poll(String tool,Object arguments,String code,Object deadline,long delay) {
    var next=step("POLL",code,"Il verticale è temporaneamente indisponibile. Riprova dopo l’attesa indicata.");
    next.put("tool",tool);
    next.put("arguments",arguments);
    next.put("terminalStates",List.of("READY","REJECTED","COLLECTIONS"));
    next.put("pollAfterSeconds",Math.min(3600L,delay));
    next.put("deadline",deadline);
    return next;
  }
  public static Map<String,Object> blocked(String reason,String actor,List<?> alternatives,String message) {
    var out = step("BLOCKED",reason,message);
    out.put("actor",actor);
    out.put("alternatives",alternatives);
    return out;
  }
  private static Map<String,Object> choice(String tool,Map<?,?> args,String reason,String message) {
    return Map.of("action","CALL_TOOL","tool",tool,"arguments",args,"reasonCode",reason,"userMessage",message);
  }
  private static Map<String,Object> call(Map<String,Object> choice) {
    var out = new LinkedHashMap<>(choice);
    out.put("contract","ouf.next-step.v1");
    return out;
  }
  private static Map<String,Object> with(Map<String,Object> result,Map<String,Object> next) {
    var out = new LinkedHashMap<>(result);
    out.put("next",next);
    return out;
  }
  public static Map<String,Object> collections(Map<String,Object> result) {
    return collections(result,source -> true);
  }
  public static Map<String,Object> collections(Map<String,Object> result,java.util.function.Predicate<String> mayReadLatest) {
    String reason = (String)result.get("reasonCode");
    var entries = (List<?>)result.get("collections");
    var choices = new ArrayList<Map<String,Object>>();
    boolean allBound = SourceApiService.ALL_BOUND.equals(reason);
    boolean more = Boolean.TRUE.equals(result.get("hasMore"));
    for (var raw : entries) {
      var entry = (Map<?,?>)raw;
      if (entry.get("prepareArguments") instanceof Map<?,?> args) {
        var complete = new LinkedHashMap<Object,Object>(args);
        complete.put("commandKey",UUID.randomUUID().toString());
        choices.add(choice(PREPARE,complete,"SOURCE_API_COLLECTION_AVAILABLE","Prepara la sorgente per questa collezione."));
      } else if (allBound && entry.get("boundSourceId") instanceof String source && mayReadLatest.test(source)) {
        choices.add(choice("source.onboarding.read",Map.of("sourceId",source,"view","LATEST"),reason,"Leggi la sorgente già collegata."));
      }
    }
    if (more) {
      choices.add(choice(COLLECTIONS,Map.of("bindingRef",result.get("bindingRef"),"after",result.get("nextCursor")),
          "SOURCE_API_NEXT_PAGE","Leggi le altre collezioni."));
    }
    if (choices.size()==1 && !allBound && (!SourceApiService.COLLECTION_SELECTION_REQUIRED.equals(reason) ||
        COLLECTIONS.equals(choices.getFirst().get("tool")))) return with(result,call(choices.getFirst()));
    return with(result,blocked(reason,entries.isEmpty() && !allBound ? "OPERATOR" : "AGENT",choices,
        allBound ? "Le collezioni sono già collegate a una sorgente." : entries.isEmpty() ? "Nessuna collezione disponibile." : CHOOSE));
  }
  static Map<String,Object> plan(Map<?,?> ref,List<?> columns) {
    var column=(Map<?,?>)columns.getFirst();
    var work=List.of(Map.of("tool","semantic.discovery.request","columns",List.of(column.get("ordinal")),
        "arguments",Map.of("intent",column.get("name"),"requestedArtifactType","PROPERTY","preferredLanguages",List.of("it"))));
    return call(choice("source.analysis.plan",Map.of("unitProfileRef",ref,"work",work,"expectedRevision",0),"SOURCE_API_PREPARED_READY","Avvia l’analisi dello schema approvato."));
  }
  public static Map<String,Object> registration(Map<String,Object> result) {
    String reason = (String)result.get("reasonCode");
    var ready = (Map<?,?>)result.get("readiness");
    if ("READY".equals(ready.get("status"))) return result; // Prepared from the immutable columns by the owner.
    if (ready.get("correctedArguments") instanceof Map<?,?> args) {
      var complete = new LinkedHashMap<Object,Object>(args);
      complete.put("commandKey",ready.get("correctionCommandKey"));
      return with(result,blocked(reason,"AGENT",List.of(choice(PREPARE,complete,reason,"Prepara la sorgente con i parametri corretti.")),
          "I parametri di estrazione richiedono una modifica."));
    }
    return with(result,blocked(reason,"OPERATOR",List.of(),"Verifica le dichiarazioni della sorgente."));
  }
  public static Map<String,Object> unit(Map<String,Object> result) {
    if ("READY".equals(result.get("status"))) {
      var ref = new LinkedHashMap<String,Object>();
      for (var k : List.of("profileId","profileVersion","unitRef","schemaHash")) ref.put(k,result.get(k));
      return with(result,plan(ref,(List<?>)result.get("columns")));
    }
    return with(result,blocked("SOURCE_API_UNIT_REJECTED","OPERATOR",List.of(),"Lo schema della collezione richiede una verifica."));
  }

  public static Map<String,Object> conversationUnit(Map<String,Object> result) {
    if (!"READY".equals(result.get("status"))) return unit(result);
    var ref = new LinkedHashMap<String,Object>();
    for (var key : List.of("profileId","profileVersion","unitRef","schemaHash")) ref.put(key,result.get(key));
    var next = new LinkedHashMap<>(plan(ref,(List<?>)result.get("columns")));
    next.put("reasonCode", "PLAN_COLUMN_DISCOVERY");
    return with(result, next);
  }
}
