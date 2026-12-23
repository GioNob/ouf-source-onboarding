package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CodelistIndexV2.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Offline reference implementation. The feature does not issue publications or grants. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-model.codelist-v2-enabled",havingValue="true")
final class CodelistV2 {
  private static final List<String> PRIORITY=List.of("NOTATION","IDENTIFIER","LABEL");
  private static final Pattern SPACES=Pattern.compile("\\p{IsWhite_Space}+");

  static String normalize(String criterion,String raw) {
    if (!"LABEL".equals(criterion)) return raw;
    require(Runtime.version().feature()==21,"CODELIST_UNICODE_VERSION");
    String compact=SPACES.matcher(Normalizer.normalize(raw,Normalizer.Form.NFC)).replaceAll(" ");
    int start=compact.startsWith(" ") ? 1 : 0;
    int end=compact.endsWith(" ") ? compact.length()-1 : compact.length();
    if (start>=end) return "";
    var result=new StringBuilder();
    compact.substring(start,end).codePoints().map(Character::toLowerCase).forEach(result::appendCodePoint);
    return result.toString();
  }

  void negotiate(CodelistProfiles.Stage stage,JsonNode message,String pinned) {
    CodelistProfiles.negotiate(stage,message,pinned,true);
  }

  Resolver verify(JsonNode manifest,JsonNode pages,JsonNode published,JsonNode receipt,JsonNode evidence) {
    RowSchema.CodesV2.V2.part("published",published);
    var rule=published.get("rule");
    require(hash(rule).equals(published.get("ruleHash").textValue()),"CODELIST_RULE_HASH");
    require(rule.get("valueMapRef").asText().endsWith("@"+rule.get("publicationSetId").asText()),"CODELIST_PIN");
    var entries=reconstruct(manifest,pages,rule);
    RowSchema.CodesV2.V2.part("receipt",receipt);
    require(hash(receipt).equals(published.at("/verification/receiptHash").textValue()),"CODELIST_RECEIPT_HASH");
    require(receipt.get("assessmentRef").equals(published.at("/verification/assessmentRef"))
        && receipt.get("ruleHash").equals(published.get("ruleHash")),"CODELIST_PIN");
    for (String key:List.of("field","indexHash","generation"))
      require(rule.get(key).equals(receipt.get(key)),"CODELIST_PIN");
    RowSchema.CodesV2.V2.part("evidence",evidence);
    require(hash(evidence).equals(receipt.get("evidenceHash").textValue()),"CODELIST_EVIDENCE");
    var context=evidence.get("context");
    context.fields().forEachRemaining(e->require(e.getValue().equals(receipt.get(e.getKey())),"CODELIST_PIN"));
    require(date(context.get("observedDate").textValue())!=null,"CODELIST_DATE");
    var validity=rule.get("validity");
    if (validity.has("observedDate"))
      require(context.get("sourceCurrent").booleanValue()
          && context.get("observedDate").equals(validity.get("observedDate")),"CODELIST_DATE");
    var resolver=new Resolver(rule.deepCopy(),published.get("ruleHash").asText(),entries);
    resolver.coverage(evidence.get("observations"),receipt);
    return resolver;
  }

  private static boolean contains(JsonNode values,JsonNode wanted) {
    for (var item:values) if (wanted.equals(item)) return true;
    return false;
  }

  private static boolean inScope(JsonNode target,JsonNode concept) {
    return contains(concept.get("types"),target.get("rangeIri"))
        && (target.get("branchIri").isNull() || contains(concept.get("branches"),target.get("branchIri")))
        && (target.get("level").isNull() || contains(concept.get("levels"),target.get("level")));
  }

  private static final class Route {
    final int number;
    final String criterion;
    final Set<String> placeholders=new HashSet<>();
    final Map<String,List<Entry>> lookup=new HashMap<>();

    Route(int number,JsonNode route) {
      this.number=number;
      criterion=route.get("criterion").textValue();
      for (var raw:route.get("placeholders")) placeholders.add(normalize(criterion,raw.textValue()));
    }

    void add(Entry entry,JsonNode value) {
      String key=normalize(criterion,value.textValue());
      if (!key.isEmpty() && !placeholders.contains(key))
        lookup.computeIfAbsent(key,k->new ArrayList<>()).add(entry);
    }

    void index(Entry entry,JsonNode route) {
      var concept=entry.concept();
      switch (criterion) {
        case "NOTATION" -> concept.get("notations").forEach(value->add(entry,value));
        case "IDENTIFIER" -> {
          for (var item:concept.get("identifiers"))
            if (route.get("identifierType").equals(item.get("identifierType"))) add(entry,item.get("value"));
        }
        case "LABEL" -> {
          var policy=route.get("labelPolicy");
          for (var item:concept.get("labels"))
            if (contains(policy.get("languages"),item.get("language")) && contains(policy.get("kinds"),item.get("kind")))
              add(entry,item.get("value"));
        }
        default -> throw new IllegalArgumentException("CODELIST_CRITERION");
      }
    }
  }

  static final class Resolver {
    private final JsonNode rule,validity;
    private final String ruleHash;
    private final Period period;
    private final Map<String,Entry> entries;
    private final Map<String,List<Route>> columns=new LinkedHashMap<>();
    private final Set<String> fields=new HashSet<>(),optional=new HashSet<>();

    private Resolver(JsonNode rule,String ruleHash,Map<String,Entry> entries) {
      this.rule=rule;
      this.ruleHash=ruleHash;
      this.entries=entries;
      validity=rule.get("validity");
      period=readPeriod(validity);
      require(period!=null && (period.from()==null || !period.from().equals(period.until()))
          && (!validity.has("date") || date(validity.get("date").asText())!=null),"CODELIST_DATE");
      if (rule.has("identityPolicy")) {
        var authority=origin(rule.at("/identityPolicy/authority").asText());
        require(authority!=null && authority.equals(rule.at("/identityPolicy/authority").asText()),"CODELIST_AUTHORITY");
      }
      String primary=rule.get("field").textValue();
      fields.add(primary);
      for (var field:rule.get("dependsOn")) require(fields.add(field.textValue()),"INPUT_DEPENDENCY");
      for (var field:rule.at("/combination/ignoreEmpty")) optional.add(field.textValue());
      int index=0;
      for (var spec:rule.get("routes")) {
        var route=new Route(index++,spec);
        columns.computeIfAbsent(spec.get("field").textValue(),k->new ArrayList<>()).add(route);
        for (var entry:entries.values()) if (inScope(rule.get("target"),entry.concept())) route.index(entry,spec);
      }
      var required=new HashSet<>(columns.keySet());
      require(required.contains(primary) && required.containsAll(optional) && !optional.contains(primary),"INPUT_DEPENDENCY");
      if (validity.has("field")) require(required.add(validity.get("field").textValue()),"INPUT_DEPENDENCY");
      require(required.equals(fields),"INPUT_DEPENDENCY");
      columns.values().forEach(list->list.sort(Comparator.comparingInt(r->PRIORITY.indexOf(r.criterion))));
    }

    private static String origin(String value) {
      try {
        URI uri=URI.create(value);
        if (uri.getHost()!=null && uri.getRawUserInfo()==null) return uri.getScheme()+"://"+uri.getRawAuthority();
      } catch (IllegalArgumentException invalid) { /* Unusable proof. */ }
      return null;
    }

    private void stable(ObjectNode out,JsonNode concept) {
      var policy=rule.get("identityPolicy");
      if (policy==null) return;
      var targets=new HashSet<String>();
      for (var link:concept.get("identities"))
        if (link.get("predicate").equals(policy.get("predicate")) && link.get("source").equals(policy.get("source")))
          targets.add(link.get("iri").textValue());
      if (targets.size()!=1) return;
      String iri=targets.iterator().next();
      if (policy.get("authority").asText().equals(origin(iri))) {
        out.put("stableIri",iri);
        out.set("stablePredicate",policy.get("predicate"));
        out.set("stableSource",policy.get("source"));
      }
    }

    private static ObjectNode miss(ObjectNode out,String reason,String field) {
      if (field!=null) out.put("failedField",field);
      return out.put("status","UNRESOLVED").put("reason",reason);
    }

    private record Matches(Map<String,Route> hits,String reason) {}

    private Matches union(List<Route> routes,String original,LocalDate date) {
      var hits=new HashMap<String,Route>();
      boolean applicable=false,placeholder=false,invalid=false,expired=false;
      for (Route route:routes) {
        String key=normalize(route.criterion,original);
        if (key.isEmpty()) continue;
        if (route.placeholders.contains(key)) {
          placeholder=true;
          continue;
        }
        applicable=true;
        for (Entry entry:route.lookup.getOrDefault(key,List.of())) {
          String problem=entry.unavailable(date,validity.get("requireInterval").booleanValue());
          if (problem==null) hits.putIfAbsent(entry.iri(),route);
          else if ("OUT_OF_PERIOD".equals(problem)) expired=true;
          else invalid=true;
        }
      }
      return new Matches(hits,expired?"OUT_OF_PERIOD":invalid?"INVALID_INTERVAL":placeholder?"PLACEHOLDER":
          applicable?"NOT_FOUND":"FIELD_MISSING");
    }

    ObjectNode resolve(JsonNode input) {
      RowSchema.CodesV2.V2.part("input",input);
      var originals=new HashMap<String,JsonNode>();
      for (var item:input) {
        String field=item.get("field").textValue();
        require(fields.contains(field) && originals.putIfAbsent(field,item.get("original"))==null,"INPUT_DEPENDENCY");
      }
      var out=JSON.createObjectNode().put("contract","ouf.codelist.value.v2").put("ruleHash",ruleHash);
      for (String key:List.of("ruleId","ruleVersion","revisionId","target","indexHash","dependsOn"))
        out.set(key,rule.get(key).deepCopy());
      out.set("originals",input.deepCopy());
      var used=out.putArray("routesUsed");
      String clock=validity.path("field").textValue();
      var raw=clock==null ? validity.get(validity.has("date")?"date":"observedDate") : originals.get(clock);
      out.putNull("referenceDate");
      if (raw==null || raw.asText("").isEmpty()) return miss(out,"REFERENCE_DATE_MISSING",clock);
      var date=date(raw.textValue());
      if (date==null) return miss(out,"REFERENCE_DATE_INVALID",clock);
      out.put("referenceDate",raw.textValue());
      if (!period.contains(date)) return miss(out,"RULE_OUT_OF_PERIOD",null);

      var evidence=new LinkedHashMap<String,Map<String,Route>>();
      Set<String> intersection=null;
      for (var column:columns.entrySet()) {
        String field=column.getKey();
        var value=originals.get(field);
        var matches=union(column.getValue(),value==null?"":value.asText(""),date);
        if (matches.hits().isEmpty()) {
          if (optional.contains(field) && "FIELD_MISSING".equals(matches.reason())) continue;
          return miss(out,matches.reason(),field);
        }
        evidence.put(field,matches.hits());
        if (intersection==null) intersection=new HashSet<>(matches.hits().keySet());
        else intersection.retainAll(matches.hits().keySet());
      }
      if (intersection==null || intersection.isEmpty()) return miss(out,"CONFLICTING_EVIDENCE",null);
      if (intersection.size()!=1) return miss(out,"AMBIGUOUS",null);
      String iri=intersection.iterator().next();
      evidence.forEach((field,hits)->{
        var proof=hits.get(iri);
        used.addObject().put("field",field).put("route",proof.number).put("criterion",proof.criterion);
      });
      stable(out,entries.get(iri).concept());
      return out.put("status","RESOLVED").put("iri",iri);
    }

    private void coverage(JsonNode observations,JsonNode receipt) {
      var distinct=new Counts();
      var rows=new Counts();
      var seen=new HashSet<Map<String,JsonNode>>();
      for (var observation:observations) {
        var input=observation.get("input");
        var value=resolve(input);
        var tuple=new HashMap<String,JsonNode>();
        for (var field:input) tuple.put(field.get("field").textValue(),field.get("original"));
        require(seen.add(tuple),"CODELIST_EVIDENCE");
        distinct.add(value,1);
        rows.add(value,observation.get("frequency").asLong());
      }
      String status=rows.matched==0?"INCOMPATIBLE":rows.unmatched==0?"VERIFIED":"VERIFIED_PARTIAL";
      require(status.equals(receipt.get("status").asText()) && rows.matches(receipt.get("rows"))
          && distinct.matches(receipt.get("distinct")),"CODELIST_COVERAGE");
      require(rows.matched>0,"CODELIST_ABSTAIN");
    }
  }

  private static final class Counts {
    long total,matched,unmatched,missing,ambiguous,conflicting,outOfPeriod;
    void add(JsonNode value,long n) {
      require(total<=9007199254740991L-n,"CODELIST_COVERAGE");
      total+=n;
      if (value.has("iri")) matched+=n;
      else if ("FIELD_MISSING".equals(value.path("reason").textValue())) missing+=n;
      else {
        unmatched+=n;
        switch (value.get("reason").asText()) {
          case "AMBIGUOUS" -> ambiguous+=n;
          case "CONFLICTING_EVIDENCE" -> conflicting+=n;
          case "OUT_OF_PERIOD","RULE_OUT_OF_PERIOD" -> outOfPeriod+=n;
        }
      }
    }
    boolean matches(JsonNode counts) {
      return total==counts.get("total").asLong() && matched==counts.get("matched").asLong()
          && unmatched==counts.get("unmatched").asLong() && missing==counts.get("missing").asLong()
          && ambiguous==counts.get("ambiguous").asLong() && conflicting==counts.get("conflicting").asLong()
          && outOfPeriod==counts.get("outOfPeriod").asLong();
    }
  }
}
