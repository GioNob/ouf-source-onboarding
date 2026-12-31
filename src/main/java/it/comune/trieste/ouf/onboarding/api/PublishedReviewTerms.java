package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Request-scoped join of the frozen mapping to exact, active Registry revisions. */
final class PublishedReviewTerms {
  private static final int TERMS_PER_REQUEST=64;
  private final Map<String,String> required=new LinkedHashMap<>();
  private final Map<String,JsonNode> pins=new LinkedHashMap<>();
  private final Set<String> ambiguous=new HashSet<>();
  private final Map<String,Issue> issues=new LinkedHashMap<>();
  private final ObjectNode verified;
  private boolean valid=true;
  private boolean registryRead;

  private enum Issue {
    INVALID_BINDINGS, MISSING_BINDING, AMBIGUOUS_BINDING, REGISTRY_UNAVAILABLE,
    INCOMPLETE_RESPONSE, NOT_PUBLISHED, REVISION_MISMATCH, VERSION_MISMATCH,
    TYPE_MISMATCH, ITALIAN_LABEL_MISSING
  }

  static boolean definitive(String reason) {
    return switch (Issue.valueOf(reason)) {
      case REGISTRY_UNAVAILABLE, INCOMPLETE_RESPONSE -> false;
      case INVALID_BINDINGS, MISSING_BINDING, AMBIGUOUS_BINDING, NOT_PUBLISHED, REVISION_MISMATCH,
           VERSION_MISMATCH, TYPE_MISMATCH, ITALIAN_LABEL_MISSING -> true;
    };
  }

  private final Set<String> discovery;

  PublishedReviewTerms(ObjectNode card) { this(card,null); }

  PublishedReviewTerms(ObjectNode card,Set<String> discovery) {
    this.discovery=discovery;
    verified=card.objectNode();
    var config=card.path("configuration");
    var mapping=config.path("semanticMapping");
    requireMapping(mapping.path("targetClasses"),"classIri","CLASS");
    requireMapping(mapping.path("propertyMappings"),"targetPropertyIri","PROPERTY");
    if (card.path("csvPractice").asBoolean()) {
      for (var row:mapping.path("propertyMappings")) if (row.has("intermediateType")) {
        var type=text(row,"intermediateType");
        if (!Set.of("PROPERTY","RELATIONSHIP").contains(type)) valid=false;
        required.put(text(row,"targetPropertyIri"),type);
      }
    }
    if(mapping.has("compositions"))requireMapping(mapping.path("compositions"),"targetPropertyIri","PROPERTY");
    var bindings=config.path("semanticReferenceBindings");
    if(!bindings.isArray()){valid=false;return;}
    var pinnedIris=new HashSet<String>();
    for(var binding:bindings){
      var id=text(binding,"revisionId");
      if(!id.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
          ||text(binding,"semanticId").isBlank()||text(binding,"semanticVersion").isBlank()
          ||text(binding,"publicationSetId").isBlank()){valid=false;return;}
      var prior=pins.putIfAbsent(id,binding);
      if(prior!=null&&!prior.equals(binding)){valid=false;return;}
      if(prior==null&&!pinnedIris.add(text(binding,"semanticId")))ambiguous.add(text(binding,"semanticId"));
    }
  }

  private void requireMapping(JsonNode rows,String key,String kind){
    if(!rows.isArray()){valid=false;return;}
    for(var row:rows){
      String iri=text(row,key);
      String other=required.put(iri,kind);
      if(iri.isBlank()||other!=null&&!other.equals(kind))valid=false;
    }
  }

  List<List<String>> batches(){
    if(!valid||required.isEmpty())return List.of();
    var ids=pins.entrySet().stream().filter(entry->required.containsKey(text(entry.getValue(),"semanticId")))
        .map(Map.Entry::getKey).toList();
    return batches(ids);
  }

  static List<List<String>> batches(List<String> ids){
    var batches=new ArrayList<List<String>>();
    for(int offset=0;offset<ids.size();offset+=TERMS_PER_REQUEST)
      batches.add(ids.subList(offset,Math.min(offset+TERMS_PER_REQUEST,ids.size())));
    return batches;
  }

  void read(JsonNode response,List<String> batch){
    if(response==null||!response.path("terms").isArray()||!response.path("missing").isArray())return;
    registryRead=true;
    Set<String> missing=new HashSet<>(),seen=new HashSet<>();
    Set<String> requested=Set.copyOf(batch);
    for(var id:response.get("missing"))missing.add(id.textValue());
    for (var revision:batch) {
      var iri=text(pins.get(revision),"semanticId");
      issues.put(iri,missing.contains(revision)?Issue.NOT_PUBLISHED:Issue.INCOMPLETE_RESPONSE);
    }
    for(var term:response.get("terms")){
      String revision=text(term,"revisionId");
      if (!requested.contains(revision)) continue;
      var pin=pins.get(revision);
      var iri=text(pin,"semanticId");
      // Revisions are immutable and publication sets are cumulative: a later publication moves an
      // unchanged revision into a newer set, so the pinned set is not compared with the current one.
      if (ambiguous.contains(iri) || missing.contains(revision)) continue;
      var problem=seen.add(revision)?check(term,pin,iri):Issue.INCOMPLETE_RESPONSE;
      if (problem!=null) {
        verified.remove(iri);
        issues.put(iri,problem);
        continue;
      }
      issues.remove(iri);
      var entry=verified.putObject(iri);
      for(String key:List.of("artifactType","revisionId","semanticVersion","license","licenseWarning"))
        entry.put(key,text(term,key));
      entry.put("publicationSetId",text(pin,"publicationSetId"));
      entry.put("labelIt",text(term.path("label"),"it"));
      String description=text(term.path("description"),"it");
      entry.put("descriptionIt",description.isBlank()?text(term.at("/definition/description"),"it"):description);
      if("PROPERTY".equals(text(term,"artifactType")) && !details(term,entry)) {
        verified.remove(iri);
        issues.put(iri,Issue.TYPE_MISMATCH);
        continue;
      }
      if(discovery!=null && Set.of("CLASS","PROPERTY").contains(text(term,"artifactType"))) {
        for(String language:List.of("it","en")) {
          var label=text(term.path("label"),language);
          if(!label.isEmpty() && label.length()<=64) discovery.add(label);
        }
      }
      var publisher=text(term,"publisher");
      entry.put("publisher",publisher.isBlank()?text(term,"authority_ref"):publisher);
    }
  }

  private static boolean details(JsonNode term,ObjectNode out) {
    var type=term.path("datatype");
    var list=term.path("vocabularyRef");
    var unit=term.path("unit");
    if(term.hasNonNull("vocabularyRef")) {
      if(term.hasNonNull("datatype") || term.hasNonNull("unit") || !iri(list)) return false;
      out.set("vocabularyRef",list);
    }
    if(term.hasNonNull("datatype")) {
      if(!iri(type)) return false;
      out.set("datatype",type);
    }
    if(term.hasNonNull("unit")) {
      var label=text(unit,"label");
      if(!type.asText().matches("http://www[.]w3[.]org/2001/XMLSchema#(integer|decimal|double|float|int|long|short|nonNegativeInteger|positiveInteger)")
          || label.isBlank() || label.codePointCount(0,label.length())>128 || label.chars().anyMatch(Character::isISOControl)
          || !unit.isObject() || unit.size()!=(unit.has("iri")?2:1) || unit.has("iri") && !iri(unit.get("iri"))) return false;
      out.set("unit",unit);
    }
    return true;
  }

  private static boolean iri(JsonNode n) {
    try { return n.isTextual() && n.asText().length()<=2048 && java.net.URI.create(n.asText()).isAbsolute(); }
    catch(IllegalArgumentException invalid) { return false; }
  }

  static String caption(JsonNode term) {
    if(term.has("vocabularyRef")) return "Elenco · "+term.get("vocabularyRef").asText();
    if(!term.has("datatype")) return "";
    var type=switch(term.get("datatype").asText().replaceFirst("^.*#","")) {
      case "integer","int","long","short","nonNegativeInteger","positiveInteger" -> "Numero intero";
      case "decimal","double","float" -> "Numero decimale";
      case "date" -> "Data";
      case "dateTime" -> "Data e ora";
      case "boolean" -> "Sì o no";
      case "string" -> "Testo";
      default -> "Altro tipo";
    };
    return type+(term.has("unit")?" · Unità "+term.at("/unit/label").asText():"");
  }

  private Issue check(JsonNode term,JsonNode pin,String iri) {
    if (!iri.equals(text(term,"semanticId"))) return Issue.REVISION_MISMATCH;
    if (!text(pin,"semanticVersion").equals(text(term,"semanticVersion"))) return Issue.VERSION_MISMATCH;
    if (!"ACTIVE".equals(text(term,"status"))) return Issue.NOT_PUBLISHED;
    var type=text(term,"artifactType");
    if (!type.equals(required.get(iri)) || pin.has("artifactType") && !type.equals(text(pin,"artifactType")))
      return Issue.TYPE_MISMATCH;
    if (text(term.path("label"),"it").isBlank()) return Issue.ITALIAN_LABEL_MISSING;
    return null;
  }

  boolean attachTo(ObjectNode card){
    boolean complete=valid&&verified.size()==required.size();
    card.set("verifiedTerms",verified);
    var diagnostics=card.putObject("termVerificationIssues");
    var pinned=new HashSet<String>();
    for (var pin:pins.values()) pinned.add(text(pin,"semanticId"));
    for (var iri:required.keySet()) {
      if (iri.isBlank() || verified.has(iri)) continue;
      var issue=!valid?Issue.INVALID_BINDINGS:ambiguous.contains(iri)?Issue.AMBIGUOUS_BINDING:
          !pinned.contains(iri)?Issue.MISSING_BINDING:issues.getOrDefault(iri,Issue.REGISTRY_UNAVAILABLE);
      diagnostics.put(iri,issue.name());
    }
    card.put("termVerification",complete?"COMPLETE":!batches().isEmpty()&&!registryRead?"UNAVAILABLE":"INCOMPLETE");
    return complete;
  }

  private static String text(JsonNode node,String field){
    var value=node.path(field).textValue();
    return value==null||value.isBlank()?"":value;
  }
}
