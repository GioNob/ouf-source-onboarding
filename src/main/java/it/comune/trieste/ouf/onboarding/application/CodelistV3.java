package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CodelistIndexV2.*;
import static it.comune.trieste.ouf.onboarding.application.RowSchema.CodesV3.V3;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;
import ouf.codelist.v3.*;
import ouf.codelist.v3.Projection.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Offline reference. The live CSV path receives the authenticated Semantic receipt. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-model.codelist-v3-enabled",havingValue="true")
final class CodelistV3 {
  private final G14.Tables tables;

  CodelistV3() throws IOException {
    try (var in=CodelistV3.class.getResourceAsStream("/contracts/g14.txt")) {
      tables=G14.tables(Objects.requireNonNull(in).readAllBytes());
    }
  }

  Resolver verify(JsonNode manifest,JsonNode pages,JsonNode published,JsonNode receipt,JsonNode evidence) {
    V3.part("published",published);
    var rule=published.get("rule");
    require(hash(rule).equals(published.get("ruleHash").asText()),"CODELIST_RULE_HASH");
    require(rule.get("valueMapRef").asText().endsWith("@"+rule.get("publicationSetId").asText()),"CODELIST_PIN");
    var entries=reconstruct(manifest,pages,rule,V3);
    V3.part("receipt",receipt);
    require(hash(receipt).equals(published.at("/verification/receiptHash").asText()),"CODELIST_RECEIPT_HASH");
    require(receipt.get("assessmentRef").equals(published.at("/verification/assessmentRef"))
        && receipt.get("ruleHash").equals(published.get("ruleHash")),"CODELIST_PIN");
    for (String key:List.of("field","indexHash","generation"))
      require(rule.get(key).equals(receipt.get(key)),"CODELIST_PIN");
    V3.part("evidence",evidence);
    require(hash(evidence).equals(receipt.get("evidenceHash").asText()),"CODELIST_EVIDENCE");
    var context=evidence.get("context");
    context.fields().forEachRemaining(e->require(e.getValue().equals(receipt.get(e.getKey())),"CODELIST_PIN"));
    require(date(context.get("observedDate").textValue())!=null,"CODELIST_DATE");
    var validity=rule.get("validity");
    if (validity.has("observedDate")) require(context.get("sourceCurrent").booleanValue()
        && context.get("observedDate").equals(validity.get("observedDate")),"CODELIST_DATE");
    var resolver=new Resolver(rule.deepCopy(),entries);
    CodelistCsvV2.summary(receipt);
    var seen=new HashSet<Map<String,String>>();
    var totals=new HashMap<String,Long>();
    for (var observation:evidence.get("observations")) {
      var input=observation.get("input");
      require(seen.add(resolver.originals(input)),"CODELIST_EVIDENCE");
      var value=resolver.resolve(input);
      String key="FIELD_MISSING".equals(value.get("reason").asText())?"missing":
          switch(value.get("class").asText()) {
            case "POSITIVE" -> "positive";
            case "DOUBT" -> "doubt";
            default -> "negative";
          };
      totals.merge("distinct/"+key,1L,Math::addExact);
      totals.merge("rows/"+key,observation.get("frequency").asLong(),Math::addExact);
    }
    for (String bucket:List.of("distinct","rows")) for (String name:List.of("positive","negative","doubt","missing")) {
      String path=bucket+"/"+name;
      require(receipt.at("/"+path).asLong()==totals.getOrDefault(path,0L),"CODELIST_COVERAGE");
    }
    require(!"INCOMPATIBLE".equals(receipt.get("status").asText()),"CODELIST_ABSTAIN");
    return resolver;
  }

  private static List<String> list(JsonNode values) {
    var result=new ArrayList<String>();
    for (var value:values) result.add(value.textValue());
    return result;
  }

  private static IdentifierType type(JsonNode t) {
    return new IdentifierType(t.path("predicate").textValue(),t.path("value").textValue(),
        t.path("language").textValue(),t.path("datatype").textValue());
  }

  private static RowIndex.Period period(Period p) {
    return new RowIndex.Period(p.from(),p.until());
  }

  private static Item item(Entry entry,boolean required) {
    var c=entry.concept();
    var labels=new ArrayList<Label>();
    for (var l:c.get("labels")) labels.add(new Label(l.get("kind").asText(),l.get("language").textValue(),l.get("value").asText()));
    var ids=new ArrayList<Identifier>();
    for (var id:c.get("identifiers")) ids.add(new Identifier(type(id.get("identifierType")),id.get("value").asText()));
    var time=entry.period()!=null?period(entry.period()):
        !required && c.get("intervals").isEmpty()?new RowIndex.Period(null,null):null;
    return new Item(entry.iri(),list(c.get("types")),list(c.get("branches")),list(c.get("levels")),
        list(c.get("notations")),ids,labels,list(c.path("parents")),time);
  }

  final class Resolver {
    private final JsonNode rule,validity;
    private final Map<String,Entry> entries;
    private final List<RowIndex.Concept> concepts;
    private final List<RowIndex.Route> routes;
    private final RowIndex.Period range;
    private final Set<String> fields=new HashSet<>(),optional;
    private RowIndex index;
    private final String digest;

    Resolver(JsonNode rule,Map<String,Entry> entries) {
      this.rule=rule;
      digest=hash(rule);
      this.entries=entries;
      validity=rule.get("validity");
      var p=readPeriod(validity);
      require(p!=null && (p.from()==null || !p.from().equals(p.until()))
          && (!validity.has("date") || date(validity.get("date").asText())!=null),"CODELIST_DATE");
      range=period(p);
      var filters=new ArrayList<Filter>();
      for (var r:rule.get("routes")) {
        String field=r.get("field").asText();
        fields.add(field);
        var route=new RowIndex.Route(field,RowIndex.Criterion.valueOf(r.get("criterion").asText()),list(r.get("placeholders")));
        filters.add(new Filter(route,type(r.path("identifierType")),list(r.at("/labelPolicy/languages")),list(r.at("/labelPolicy/kinds"))));
      }
      var primary=rule.get("field").asText();
      optional=Set.copyOf(list(rule.at("/combination/ignoreEmpty")));
      require(fields.contains(primary) && fields.containsAll(optional) && !optional.contains(primary),"INPUT_DEPENDENCY");
      if (validity.has("field")) require(fields.add(validity.get("field").asText()),"INPUT_DEPENDENCY");
      var dependencies=new HashSet<>(fields);
      dependencies.remove(primary);
      require(dependencies.equals(RowModel.strings(rule.get("dependsOn"))),"INPUT_DEPENDENCY");
      routes=filters.stream().map(Filter::route).toList();
      var t=rule.get("target");
      var target=new Target(t.get("rangeIri").asText(),t.get("branchIri").textValue(),t.get("level").textValue());
      boolean required=validity.get("requireInterval").asBoolean();
      concepts=Projection.project(target,filters,entries.values().stream().map(e->item(e,required)).toList());
      if (rule.has("identityPolicy")) {
        var policy=rule.get("identityPolicy");
        Projection.stable(List.of(),policy.get("predicate").asText(),policy.get("source").asText(),policy.get("authority").asText());
      }
    }

    private void stable(ObjectNode out,String iri) {
      var policy=rule.get("identityPolicy");
      if (policy==null) return;
      var links=new ArrayList<Identity>();
      for (var l:entries.get(iri).concept().get("identities"))
        links.add(new Identity(l.get("predicate").asText(),l.get("source").asText(),l.get("iri").asText()));
      Projection.stable(links,policy.get("predicate").asText(),policy.get("source").asText(),policy.get("authority").asText())
          .ifPresent(id->out.put("stableIri",id.iri()).put("stablePredicate",id.predicate()).put("stableSource",id.source()));
    }

    private Map<String,String> originals(JsonNode input) {
      var originals=new HashMap<String,String>();
      for (var item:input) {
        String name=item.required("field").asText();
        require(fields.contains(name) && !originals.containsKey(name),"INPUT_DEPENDENCY");
        originals.put(name,item.required("original").textValue());
      }
      return originals;
    }

    ObjectNode resolve(JsonNode input) {
      V3.part("input",input);
      var originals=originals(input);
      var out=JSON.createObjectNode().put("contract","ouf.codelist.value.v3").put("ruleHash",digest);
      for (String key:List.of("ruleId","ruleVersion","revisionId","target","indexHash","dependsOn"))
        out.set(key,rule.get(key).deepCopy());
      out.set("originals",input.deepCopy());
      out.putArray("routesUsed");
      String raw=validity.has("field")?originals.get(validity.get("field").asText()):
          validity.get(validity.has("date")?"date":"observedDate").textValue();
      var day=date(raw);
      if (day==null) return out.putNull("referenceDate").put("class","NEGATIVE")
          .put("reason",raw==null || raw.isEmpty()?"REFERENCE_DATE_MISSING":"REFERENCE_DATE_INVALID");
      out.put("referenceDate",raw);
      if (index==null || !index.covers(day))
        index=new RowIndex(tables,rule.get("field").asText(),routes,optional,range,concepts,day);
      var resolution=index.resolve(originals,day);
      var result=resolution.result();
      out.put("class",result.kind().name()).put("reason",result.reason().name());
      out.set("routesUsed",JSON.valueToTree(resolution.routesUsed()));
      if (result.kind()==G14.Kind.DOUBT) out.set("alternatives",JSON.valueToTree(result.alternatives()));
      if (result.iri()!=null) stable(out.put("iri",result.iri()),result.iri());
      return out;
    }
  }
}
