package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingV1.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.fields;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.id;
import it.comune.trieste.ouf.onboarding.application.ReferenceReview.Card;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Intersect the confirmed record projection with two independently authorized catalogues. */
final class ReferenceDiscovery {
  record Column(int ordinal,String kind,String property) {}
  record Match(List<Integer> ordinals,JsonNode candidate) {}
  private final JdbcClient db;
  private final RowControlGateway gateway;
  private final CsvHumanDelegation signer;
  private final Card card;
  private final CsvHuman.Reviewer human;
  private final ReferenceWork work;
  private final Map<String,Column> columns;
  private final Map<String,UUID> rules=new LinkedHashMap<>();
  private final String recordType;

  ReferenceDiscovery(JdbcClient db,RowControlGateway gateway,CsvHumanDelegation signer,Card card,
                     CsvHuman.Reviewer human,ReferenceWork work) {
    this.db=db;
    this.gateway=gateway;
    this.signer=signer;
    this.card=card;
    this.human=human;
    this.work=work;
    columns=columns(card.model());
    recordType=iri(card.model().at("/plan/roots/record"));
  }

  static Map<String,Column> columns(JsonNode model) {
    var header=model.at("/source/projection/header");
    array(header,1,512);
    var leaves=RowModel.index(model.at("/plan/leaves"),"field");
    int indirect=0;
    var result=new LinkedHashMap<String,Column>();
    var duplicate=new HashSet<String>();
    var excluded=RowCsvLinks.materialized(model);
    for(int i=0;i<header.size();i++) {
      var leaf=leaves.get(header.get(i).asText());
      if(leaf==null || excluded.contains(header.get(i).asText())) continue;
      String kind=RowCsvMeanings.referenceKind(leaf);
      if(kind==null) continue;
      String property=iri(leaf.at("/target/propertyIri"));
      var target=leaf.at("/target/node").asText();
      if(!"record".equals(target)) {
        indirect++;
        continue;
      }
      if(!leaf.path("dependsOn").isEmpty()) continue;
      if(result.put(property,new Column(i,kind,property))!=null) duplicate.add(property);
    }
    if(indirect>0) org.slf4j.LoggerFactory.getLogger(ReferenceDiscovery.class).info(
        "Collegamenti: escluse {} proprietà su nodi figli. UDP legge solo proprietà dirette del record.",indirect);
    duplicate.forEach(result::remove);
    return result;
  }

  static void register(JdbcClient db,String tenant,String source,UUID practice,int revision,String type,
                       Collection<Column> columns,Map<String,UUID> rules) {
    if(columns.isEmpty()) return;
    var properties=JSON.createArrayNode();
    columns.forEach(c->properties.add(c.property));
    // Keep batches small and acquire unique keys in the same order across concurrent practices.
    db.sql("""
        with registered as (
          insert into ouf_onboarding.csv_reference_rule(tenant_id,source_id,role,property,rule_id)
          select :t,:s,'record.PROPERTY',property,gen_random_uuid()
          from jsonb_array_elements_text(cast(:props as jsonb)) as requested(property)
          order by property on conflict(tenant_id,source_id,role,property)
          do update set property=excluded.property returning rule_id,property
        ), dependencies as (
          insert into ouf_onboarding.csv_reference_dependency as d(tenant_id,practice_id,rule_id,revision,record_type,property)
          select :t,:p,rule_id,:rev,:type,property from registered
          on conflict(practice_id,rule_id,target_type) do update
          set revision=excluded.revision,record_type=excluded.record_type,examined=-1 where d.revision<excluded.revision
        )
        select property,rule_id from registered order by property
        """).param("t",tenant).param("s",source).param("props",canonical(properties)).param("p",practice)
        .param("rev",revision).param("type",type).query((r,i)->Map.entry(r.getString(1),r.getObject(2,UUID.class)))
        .list().forEach(entry->rules.put(entry.getKey(),entry.getValue()));
  }

  private static void label(JsonNode n) {
    var s=text(n,160);
    require(!s.isBlank() && java.text.Normalizer.isNormalized(s,java.text.Normalizer.Form.NFC),BAD);
  }

  private static List<String> key(JsonNode item) {
    fields(item,"sourceId","type","label","keyId","components");
    source(item.get("sourceId"));
    iri(item.get("type"));
    label(item.get("label"));
    digest(item.get("keyId"));
    array(item.get("components"),1,16);
    var keys=new ArrayList<String>();
    for(var part:item.get("components")) {
      fields(part,"property","kind");
      var name=iri(part.get("property"));
      require(!keys.contains(name) && Set.of("TEXT","INTEGER","DECIMAL","DATE","DATETIME","BOOLEAN")
          .contains(part.path("kind").asText("")),COMPONENT);
      keys.add(name);
    }
    return keys;
  }

  private static void page(JsonNode page,boolean keys) {
    String digest=keys?"snapshotHash":"catalogHash";
    fields(page,"contract",digest,"items","nextCursor");
    require((keys?"ReferenceKeysPageV1":"ReferenceCandidatesPageV1").equals(page.path("contract").textValue()),BAD);
    digest(page.get(digest));
    array(page.get("items"),0,50);
    if(!page.get("nextCursor").isNull()) text(page.get("nextCursor"),512);
  }

  static List<Match> match(Map<String,Column> columns,JsonNode offer,JsonNode page) {
    page(page,false);
    var keys=key(offer);
    var result=new ArrayList<Match>();
    for(var c:page.get("items")) {
      fields(c,"state","relation","inverse","label","direction","targetType","from","to","evidence",
          "definitionId","definitionVersion","definitionHash","profileIds","draft");
      iri(c.get("relation"));
      iri(c.get("inverse"));
      label(c.get("label"));
      require(Set.of("OUTBOUND","INBOUND").contains(c.path("direction").asText("")) &&
          Set.of("APPROVED_PATH","PROPERTY_IDENTITY","APPROVED_EQUIVALENCE","QUALIFIED_LABEL","HUMAN_MAPPING")
              .contains(c.path("evidence").asText("")),DEFINITION);
      array(c.get("profileIds"),1,32);
      var profiles=new HashSet<String>();
      for(var p:c.get("profileIds"))
        require(p.asText("").matches("[a-z][a-z0-9_-]{0,31}") && profiles.add(p.asText()),PROFILE);
      if("ACTIVE".equals(c.get("state").textValue())) {
        id(c.get("definitionId").textValue());
        CsvHuman.number(c.get("definitionVersion"),1,CsvHuman.MAX);
        digest(c.get("definitionHash"));
        require(c.get("draft").isNull(),DEFINITION);
      } else {
        require("PROPOSABLE".equals(c.get("state").textValue()) && c.get("definitionId").isNull()
            && c.get("definitionVersion").isNull() && c.get("definitionHash").isNull(),DEFINITION);
        fields(c.get("draft"),"contract","origin","iri","inverseIri","domain","range","maxOut","maxIn","profiles");
      }
      require(offer.get("type").equals(c.get("targetType")),COMPONENT);
      array(c.get("from"),keys.size(),keys.size());
      array(c.get("to"),keys.size(),keys.size());
      var seen=new HashSet<String>();
      var ordinals=new ArrayList<Integer>();
      for(int i=0;i<keys.size();i++) {
        String from=iri(c.get("from").get(i));
        require(seen.add(from) && keys.get(i).equals(iri(c.get("to").get(i))),COMPONENT);
        var col=columns.get(from);
        if(col!=null && col.kind.equals(offer.at("/components/"+i+"/kind").textValue())) ordinals.add(col.ordinal);
      }
      if(ordinals.size()==keys.size()) result.add(new Match(List.copyOf(ordinals),c));
    }
    return result;
  }

  private List<ObjectNode> pages(ObjectNode query,boolean keys) {
    var out=new ArrayList<ObjectNode>();
    var seen=new HashSet<String>();
    String digest=keys?"snapshotHash":"catalogHash";
    String cursor=null,scope=null;
    int fetched=0;
    long yieldAt=System.nanoTime()+Duration.ofSeconds(20).toNanos();
    do {
      require(seen.add(cursor),"REFERENCE_CURSOR_STALE");
      if(scope!=null) {
        var saved=db.sql("""
            select page from ouf_onboarding.csv_reference_scan where scope=? and position=? and expires_at>clock_timestamp()
            """).param(scope).param(out.size()).query(String.class).optional();
        if(saved.isPresent()) {
          var prior=parseFile(saved.get());
          page(prior,keys);
          require(out.getFirst().get(digest).equals(prior.get(digest)),ReferenceOptions.STALE);
          out.add(prior);
          cursor=prior.path("nextCursor").textValue();
          continue;
        }
      }
      if(++fetched>128 || fetched>2 && System.nanoTime()>=yieldAt) throw new ReferenceWork.MorePages();
      var request=query.deepCopy().put("cursor",cursor);
      work.dependency=keys?"UDP":"SEMANTIC";
      ObjectNode reply;
      try {
        reply=gateway.reference(card.tenant(),card.source(),keys?RowControlGateway.PREVIEW:RowControlGateway.DEFINITION,
            request,false,()->{ human.active(); work.check(); return true; },
            keys?(bytes,client)->signer.reference(human,request,bytes,client,true):null);
      } catch(IllegalArgumentException failure) {
        if(scope!=null && ReferenceOptions.STALE.equals(failure.getMessage()))
          db.sql("delete from ouf_onboarding.csv_reference_scan where scope=?").param(scope).update();
        throw failure;
      }
      page(reply,keys);
      require(out.isEmpty() || out.getFirst().get(digest).equals(reply.get(digest)),"REFERENCE_CURSOR_STALE");
      if(out.isEmpty() && reply.hasNonNull("nextCursor")) {
        scope=hash(JSON.createArrayNode().add(query).add(card.id().toString()).add(card.version()).add(card.config())
            .add(ReferenceDelivery.proof(human.actor())).add(human.client()).add(reply.get(digest)));
      } else if(scope!=null) {
        work.check();
        db.sql("""
            insert into ouf_onboarding.csv_reference_scan values(?,?,?,clock_timestamp()+interval '14 minutes')
            on conflict(scope,position) do update set page=excluded.page,expires_at=excluded.expires_at
              where csv_reference_scan.expires_at<=clock_timestamp()
            """).param(scope).param(out.size()).param(canonical(reply)).update();
      }
      out.add(reply);
      cursor=reply.path("nextCursor").textValue();
    } while(cursor!=null);
    return out;
  }

  private ObjectNode query(UUID rule,JsonNode offer,JsonNode candidate) {
    var query=JSON.createObjectNode().put("contract","ReferenceKeysV1").put("recordType",recordType);
    query.putObject("binding").put("tenant",card.tenant()).put("sourceId",card.source())
        .put("practiceRef",card.id().toString()).put("revision",card.revision())
        .put("configurationHash",card.config()).put("ruleId",rule.toString());
    query.set("targetType",offer==null?null:offer.get("type"));
    query.set("targetSourceId",offer==null?null:offer.get("sourceId"));
    query.set("relationIri",candidate==null?null:candidate.get("relation"));
    return query;
  }

  private List<ObjectNode> candidates(JsonNode offer) {
    var query=JSON.createObjectNode().put("contract","ReferenceCandidatesV1").put("recordType",recordType);
    query.set("properties",JSON.valueToTree(columns.keySet()));
    query.putArray("links");
    query.set("targetType",offer.get("type"));
    query.set("key",JSON.valueToTree(key(offer)));
    return pages(query,false);
  }

  String verify(UUID rule,JsonNode offer,JsonNode candidate) {
    for(var page:pages(query(rule,offer,candidate),true))
      for(var authorized:page.get("items")) if(offer.equals(authorized)) return page.get("snapshotHash").textValue();
    return null;
  }

  ObjectNode definition(JsonNode candidate) {
    if(candidate.hasNonNull("draft")) return candidate.get("draft").deepCopy();
    var query=JSON.createObjectNode().put("definitionId",candidate.path("definitionId").textValue())
        .put("version",candidate.path("definitionVersion").longValue());
    work.dependency="SEMANTIC";
    var result=gateway.reference(card.tenant(),card.source(),RowControlGateway.DEFINITION,query,false,
        ()->{human.active(); work.check(); return true;},null);
    fields(result,"definition","definitionHash");
    require(result.get("definition").isObject() && result.get("definitionHash").equals(candidate.get("definitionHash"))
        && hash(result.get("definition")).equals(result.path("definitionHash").textValue()),DEFINITION);
    return (ObjectNode)result.get("definition");
  }

  void recheck(JsonNode option,boolean publishing) {
    var offer=option.get("offer");
    var candidate=option.get("candidate");
    var rule=id(option.path("ruleId").textValue());
    require(option.path("snapshotHash").asText().equals(verify(rule,offer,candidate)),CHANGED);
    if(publishing) return; // the selected draft may now have become ACTIVE
    for(var page:candidates(offer)) {
      require(option.get("catalogHash").equals(page.get("catalogHash")),CHANGED);
      for(var match:match(columns,offer,page)) if(match.candidate.equals(candidate)) return;
    }
    throw new IllegalArgumentException(CHANGED);
  }

  List<ObjectNode> find() {
    var eligible=List.copyOf(columns.values());
    for(int i=0;i<eligible.size();i+=200)
      register(db,card.tenant(),card.source(),card.id(),card.revision(),recordType,
          eligible.subList(i,Math.min(i+200,eligible.size())),rules);
    var generation=db.sql("""
        select coalesce(max(generation),0) from ouf_onboarding.csv_reference_dependency where practice_id=? and revision=?
        """).param(card.id()).param(card.revision()).query(Long.class).single();
    if(columns.isEmpty()) {
      work.scope(generation,ReferenceOptions.owner(human),"");
      return List.of();
    }
    // UDP authenticates the current viewer, policy and visible generations on every resumption.
    var keys=pages(query(rules.values().iterator().next(),null,null),true);
    String scope=work.scope(generation,ReferenceOptions.owner(human),keys.getFirst().get("snapshotHash").asText());
    var offers=new ArrayList<JsonNode>();
    for(var page:keys) for(var offer:page.get("items"))
      if(!card.source().equals(offer.path("sourceId").textValue())) offers.add(offer);
    var result=new Search(scope,offers).run();
    work.check();
    return result;
  }

  private enum Stage { COMBINATION, VERIFY, DEFINITION, COMPLETE }

  private final class Search {
    private final String scope;
    private final List<JsonNode> offers;
    private final List<ObjectNode> result=new ArrayList<>();
    private final Map<List<Object>,List<ObjectNode>> cache=new HashMap<>();
    private final Map<String,ObjectNode> definitions=new HashMap<>();
    private int offerIndex,pageIndex,matchIndex;
    private Stage stage=Stage.COMBINATION;
    private String catalog;
    private ObjectNode pending;
    private List<Match> matches;

    Search(String scope,List<JsonNode> offers) {
      this.scope=scope;
      this.offers=offers;
      var saved=work.load(scope);
      if(saved.isEmpty()) return;
      var step=saved.getFirst();
      stage=Stage.valueOf(step.required("stage").asText());
      offerIndex=step.required("offer").intValue();
      pageIndex=step.required("page").intValue();
      matchIndex=step.required("match").intValue();
      catalog=step.path("catalog").textValue();
      if(stage==Stage.VERIFY || stage==Stage.DEFINITION) pending=(ObjectNode)step.required("pending");
      require(saved.size()==step.required("count").intValue()+1,ReferenceOptions.STALE);
      result.addAll(saved.subList(1,saved.size()));
      for(var option:result) definitions.put(hash(option.required("candidate")),(ObjectNode)option.required("definition"));
    }

    private void save(ObjectNode choice) {
      var step=JSON.createObjectNode().put("stage",stage.name()).put("offer",offerIndex).put("page",pageIndex)
          .put("match",matchIndex).put("catalog",catalog).put("count",result.size());
      if(pending!=null) step.set("pending",pending);
      work.save(scope,step,choice);
    }

    List<ObjectNode> run() {
      while(stage!=Stage.COMPLETE) {
        human.active();
        ObjectNode choice=null;
        switch(stage) {
          case COMBINATION -> selectNext();
          case VERIFY -> {
            var proof=verify(id(pending.get("ruleId").asText()),pending.get("offer"),pending.get("candidate"));
            if(proof==null) advance();
            else {
              pending.put("snapshotHash",proof);
              stage=Stage.DEFINITION;
            }
          }
          case DEFINITION -> {
            var candidate=pending.required("candidate");
            pending.set("definition",definitions.computeIfAbsent(hash(candidate),k->definition(candidate)));
            ReferenceOptions.validateOption(card,pending);
            choice=pending;
            result.add(choice);
            advance();
          }
          case COMPLETE -> throw new IllegalStateException();
        }
        save(choice);
        if(stage!=Stage.COMPLETE && work.yieldDue()) throw new ReferenceWork.MorePages();
      }
      return result;
    }

    private void advance() {
      pending=null;
      matchIndex++;
      stage=Stage.COMBINATION;
    }

    private void selectNext() {
      if(offerIndex==offers.size()) {
        stage=Stage.COMPLETE;
        return;
      }
      var offer=offers.get(offerIndex);
      var shape=List.<Object>of(offer.required("type"),key(offer));
      var pages=cache.computeIfAbsent(shape,k->candidates(offer));
      require(pageIndex<pages.size(),ReferenceOptions.STALE);
      var page=pages.get(pageIndex);
      if(catalog==null) catalog=page.required("catalogHash").asText();
      require(catalog.equals(page.required("catalogHash").textValue()),ReferenceOptions.STALE);
      if(matches==null) matches=match(columns,offer,page);
      require(matchIndex<=matches.size(),ReferenceOptions.STALE);
      if(matchIndex==matches.size()) {
        matchIndex=0;
        matches=null;
        if(++pageIndex==pages.size()) {
          offerIndex++;
          pageIndex=0;
          catalog=null;
        }
        return;
      }
      var match=matches.get(matchIndex);
      var c=match.candidate;
      var rule=rules.get(c.at("/from/0").asText());
      pending=JSON.createObjectNode().put("ruleId",rule.toString()).put("catalogHash",catalog);
      pending.set("ordinals",JSON.valueToTree(match.ordinals));
      pending.set("offer",offer);
      pending.set("candidate",c);
      stage=Stage.VERIFY;
    }
  }
}
