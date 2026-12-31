package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import java.text.Normalizer;
import java.util.function.IntFunction;
import java.util.concurrent.ThreadLocalRandom;

/** Private journal. Only view() and targets() may leave the owner, on different channels. */
final class RowCsvTermPlan {
  static final String CONTRACT="ouf.csv.term-plan.v1";
  static final String INTEGER="http://www.w3.org/2001/XMLSchema#integer";
  static final String INVALID="CSV_TERM_INCOMPATIBLE", INCOMPLETE="CSV_TERM_VALUES_INCOMPLETE",
      LIMIT="CSV_TERM_GROUP_LIMIT", CHANGED="CSV_TERM_PLAN_CHANGED", CONTEXT="CSV_TERM_CONTEXT_CHANGED";
  enum State { EDITING, PREPARING, READY, PUBLISHING, REFRESHING, DONE, CANCELLED }
  private static final Map<State,Set<State>> TRANSITIONS=Map.of(
      State.EDITING,Set.of(State.PREPARING,State.REFRESHING,State.CANCELLED),
      State.PREPARING,Set.of(State.READY,State.CANCELLED),
      State.READY,Set.of(State.PUBLISHING,State.CANCELLED,State.PREPARING),
      State.PUBLISHING,Set.of(State.REFRESHING,State.CANCELLED,State.READY,State.PREPARING),
      State.REFRESHING,Set.of(State.DONE,State.CANCELLED),
      State.DONE,Set.of(),State.CANCELLED,Set.of());

  static State state(ObjectNode p) { return State.valueOf(p.required("state").asText()); }
  static void move(ObjectNode p,State next) {
    require(TRANSITIONS.get(state(p)).contains(next),CHANGED);
    p.put("state",next.name());
    clearWait(p);
  }

  static void clearWait(ObjectNode p) {
    p.remove(List.of("reason","attempt","retryAt","since","alertOpen","repair"));
  }

  // One signal per unfinished step. Its age includes time spent in the owner call.
  static boolean slow(ObjectNode p,Instant now) {
    return p.path("attempt").asInt()>=128 || p.has("since") &&
        !now.isBefore(Instant.parse(p.get("since").asText()).plus(Duration.ofDays(1)));
  }

  static void beginAttempt(ObjectNode p,Instant now) {
    if(!p.has("since")) p.put("since",now.toString());
    p.put("attempt",p.path("attempt").asInt()+1);
  }

  static void pause(ObjectNode p,Instant now,Duration minimum) {
    int n=p.required("attempt").asInt()-1;
    if(slow(p,now)) p.put("alertOpen",true);
    int seconds=p.path("alertOpen").asBoolean()?900:new int[]{5,15,60,300,900}[Math.min(n,4)];
    long delay=Math.min(900000,seconds*1000L+ThreadLocalRandom.current().nextLong(seconds*200L+1));
    var backoff=Duration.ofMillis(delay);
    var due=now.plus(minimum.compareTo(backoff)>0?minimum:backoff);
    if(slow(p,due)) p.put("alertOpen",true);
    p.put("reason","WAITING").put("retryAt",due.toString());
  }

  static String uuid(JsonNode n) {
    require(n.isTextual() && n.asText().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),INVALID);
    return n.textValue();
  }
  static void fields(JsonNode obj,String... keys) {
    var allowed=Set.of(keys);
    require(obj.isObject(),INVALID);
    obj.fieldNames().forEachRemaining(k->require(allowed.contains(k),INVALID));
  }
  static String text(JsonNode n,int max) {
    require(n.isTextual() && !n.asText().isBlank() && n.asText().codePointCount(0,n.asText().length())<=max
        && n.asText().codePoints().noneMatch(c->Character.isISOControl(c) || Character.getType(c)==Character.FORMAT
            || Character.getType(c)==Character.SURROGATE),INVALID);
    return n.textValue();
  }
  private static void unique(Set<String> names,String s) {
    var key=Normalizer.normalize(s,Normalizer.Form.NFKC).replaceAll("(?U)\\s+"," ").strip().toUpperCase(Locale.ROOT);
    require(!key.isEmpty() && names.add(key),"CSV_TERM_DUPLICATE");
  }

  static void envelope(ObjectNode body) {
    require(CONTRACT.equals(body.path("contract").textValue()) && body.path("expectedVersion").isIntegralNumber()
        && body.path("expectedVersion").canConvertToLong() && body.get("expectedVersion").asLong()>=0,INVALID);
    uuid(body.path("requestId"));
  }

  static ObjectNode empty() {
    var p=JSON.createObjectNode().put("planId",UUID.randomUUID().toString()).put("state","EDITING");
    p.put("reviewContextRef",hash(JSON.valueToTree(UUID.randomUUID())).substring(7));
    p.put("targetRequestId",UUID.randomUUID().toString());
    p.putArray("items");
    return p;
  }

  static ObjectNode reference(JsonNode candidate,String ns,String owner,String authority) {
    require(!owner.isBlank() && !authority.isBlank() && java.net.URI.create(ns).isAbsolute()
        && ns.matches(".*[/#:]"),CONTEXT);
    var draft=candidate.required("draft");
    var identity=JSON.createArrayNode().add(draft.required("iri")).add(draft.required("domain")).add(draft.required("range"));
    var local="reference"+hash(identity).substring(7);
    var p=empty();
    add(p,"RELATIONSHIP",text(candidate.path("label"),160),(ObjectNode)draft,ns,owner,authority);
    var create=p.withObject("/items/0/create").put("semanticId",ns+local).put("localName",local);
    require(size(create)<=65536 && (ns+local).length()<=256,LIMIT);
    move(p,State.PREPARING);
    return p;
  }

  static ObjectNode prepare(ObjectNode body,int width,String domain,String namespace,String owner,String authority,
                            IntFunction<JsonNode> values) {
    envelope(body);
    fields(body,"contract","requestId","expectedVersion","columns");
    var columns=body.path("columns");
    require(columns.isArray() && !columns.isEmpty() && columns.size()<=100 && size(body)<=262144,INVALID);
    require(!owner.isBlank() && !authority.isBlank() && java.net.URI.create(namespace).isAbsolute()
        && namespace.matches(".*[/#:]"),CONTEXT);
    var p=empty();
    p.set("columns",columns);
    var ordinals=new HashSet<Integer>();
    var names=new HashSet<String>();
    for(var col:columns) {
      int ordinal=col.path("ordinal").asInt(-1);
      require(col.path("ordinal").isInt() && ordinal>=0 && ordinal<width && ordinals.add(ordinal),INVALID);
      var label=text(col.path("label"),90);
      unique(names,label);
      var property=JSON.createObjectNode();
      property.putArray("domainRefs").add(domain);
      if("QUANTITY".equals(col.path("kind").textValue())) {
        fields(col,"ordinal","kind","label","description","datatype","unit");
        require(INTEGER.equals(col.path("datatype").textValue()),INVALID);
        var unit=col.path("unit");
        fields(unit,"label","iri");
        text(unit.path("label"),128);
        if(unit.has("iri")) require(java.net.URI.create(text(unit.get("iri"),2048)).isAbsolute(),INVALID);
        if(col.has("description")) property.putObject("description").put("it",text(col.get("description"),1000));
        property.put("datatype",INTEGER).put("maxCardinality",1).set("unit",unit);
      } else {
        fields(col,"ordinal","kind","label","vocabularyLabel","entries");
        require("ENUM".equals(col.path("kind").textValue()),INVALID);
        var vocabulary=text(col.path("vocabularyLabel"),90);
        unique(names,vocabulary);
        var entries=col.path("entries");
        var source=values.apply(ordinal);
        require(entries.isArray() && !entries.isEmpty() && entries.size()<=RowCsvValues.VALUES
            && source.path("ordinal").asInt(-1)==ordinal && source.path("distinct").asInt()==entries.size()
            && source.path("values").size()==entries.size(),INCOMPLETE);
        var ref=add(p,"VOCABULARY",vocabulary,JSON.createObjectNode(),namespace,owner,authority);
        property.put("vocabularyRef",ref);
        var labels=new HashSet<String>();
        var codes=new HashSet<String>();
        var indices=new HashSet<Integer>();
        for(var e:entries) {
          fields(e,"sourceIndex","label","notation");
          int i=e.path("sourceIndex").asInt(-1);
          require(e.path("sourceIndex").isInt() && i>=0 && i<entries.size() && indices.add(i)
              && source.path("values").path(i).size()==2,INCOMPLETE);
          var name=text(e.path("label"),90);
          unique(labels,name);
          var concept=JSON.createObjectNode().put("vocabularyRef",ref);
          if(e.has("notation")) {
            var code=text(e.get("notation"),256);
            unique(codes,code);
            concept.put("notation",code);
          }
          add(p,"CONCEPT",name,concept,namespace,owner,authority);
        }
      }
      add(p,"PROPERTY",label,property,namespace,owner,authority);
      var items=p.withArray("items");
      ((ObjectNode)items.get(items.size()-1)).put("ordinal",ordinal);
    }
    return p;
  }

  private static String add(ObjectNode p,String type,String label,ObjectNode definition,String ns,String owner,String authority) {
    require(p.path("items").size()<100,LIMIT);
    var id=UUID.randomUUID().toString();
    var local="csv"+id.replace("-","");
    require((ns+local).length()<=2048,INVALID);
    var item=p.withArray("items").addObject().put("itemId",id);
    var create=item.putObject("create").put("artifactType",type).put("semanticId",ns+local)
        .put("namespace",ns).put("localName",local).put("ownerRef",owner).put("authorityRef",authority)
        .put("semanticVersion","1.0.0");
    create.putObject("labels").put("it",label);
    create.set("definition",definition);
    return ns+local;
  }

  static ObjectNode targets(ObjectNode p,JsonNode published) {
    var out=JSON.createObjectNode().put("contract","ouf.csv.meaning-targets.v1")
        .put("requestId",uuid(p.path("targetRequestId"))).put("originRevision",p.required("originRevision").intValue())
        .put("originBasisHash",p.required("originBasisHash").asText());
    require(out.get("originRevision").asInt()>0 && out.get("originBasisHash").asText().matches("[a-f0-9]{64}"),CONTEXT);
    var columns=out.putArray("columns");
    var ordinals=new HashSet<Integer>();
    var ids=new HashSet<String>();
    require(published.path("terms").isArray() && published.path("missing").isArray() && published.get("missing").isEmpty(),INVALID);
    for(var item:p.required("items")) if(item.has("ordinal")) {
      var revision=uuid(item.path("revisionId"));
      var found=published.get("terms").findValues("revisionId");
      require(Collections.frequency(found,item.get("revisionId"))==1 && ids.add(revision),INVALID);
      for(var term:published.get("terms")) if(revision.equals(term.path("revisionId").textValue())) {
        // publishedTerms reports the FIRST publication, not the current release.
        uuid(term.path("publicationSetId"));
        var iri=text(term.path("semanticId"),2048);
        var version=text(term.path("semanticVersion"),128);
        require(java.net.URI.create(iri).isAbsolute() && "ACTIVE".equals(term.path("status").asText())
            && "PROPERTY".equals(term.path("artifactType").asText()) && iri.equals(item.at("/create/semanticId").asText())
            && version.equals(item.at("/create/semanticVersion").asText())
            && ordinals.add(item.get("ordinal").intValue()),INVALID);
        if(p.has("publicationSetId")) out.set("publicationSetId",p.get("publicationSetId"));
        columns.addObject().put("ordinal",item.get("ordinal").intValue()).put("semanticId",iri)
            .put("semanticVersion",version).put("revisionId",revision);
      }
    }
    require(!columns.isEmpty() && columns.size()<=100 && columns.size()==ids.size()
        && published.get("terms").size()==ids.size(),INVALID);
    return out;
  }
}
