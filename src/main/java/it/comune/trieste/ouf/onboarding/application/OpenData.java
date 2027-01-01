package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.OpenDataWire.*;
import static it.comune.trieste.ouf.onboarding.application.OpenDataDelivery.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.uuid;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name="ouf.onboarding.open-data.enabled",havingValue="true")
public final class OpenData {
  private final OpenDataDelivery delivery;
  private final RowVisibility visibility;
  private final RowCsvPractice csv;
  @org.springframework.beans.factory.annotation.Value(ReviewCardLifetime.PROPERTY)
  private Duration lifetime=Duration.ofHours(8);
  OpenData(OpenDataDelivery delivery,RowCsvPractice csv) {
    this.delivery=delivery;
    this.csv=csv;
    visibility=delivery.visibility;
  }

  private static void fresh(boolean ok) {
    if(!ok) throw new DomainFailure(HttpStatus.CONFLICT,"OPEN_DATA_DRAFT_CHANGED","OPEN_DATA_DRAFT_CHANGED");
  }

  private RowVisibility.Publication owner(PrincipalContext actor,UUID practice,boolean lock) {
    if(!delivery.tenant.equals(actor.tenantId())) throw new SecurityException();
    return visibility.publisher(actor,practice,lock);
  }

  private JsonNode visible(RowVisibility.Publication p,boolean lock) {
    var m=new VisibilityStore(delivery.db).read(delivery.tenant,p.source(),lock).orElse(null);
    fresh(m!=null && m.current()!=null && !m.busy() && !m.log.has("hidden") && !m.log.has("confirm")
        && !m.current().path("withdrawn").asBoolean() && p.ref().equals(m.current().path("bundleRef").asText()));
    return m.current();
  }

  static boolean prepared(JsonNode j) {
    return j.has("prepared") && OpenDataRule.current(j) && j.has("draftHash") && !j.has("flight")
        && "READY".equals(j.at("/state/draft/status").asText())
        && j.get("draftHash").equals(j.at("/state/draft/draftHash"))
        && Instant.now().isBefore(Instant.parse(j.required("expires").asText()));
  }

  public ObjectNode page(PrincipalContext actor,UUID practice) {
    return page(actor,practice,false);
  }

  public ObjectNode page(PrincipalContext actor,UUID practice,boolean force) {
    var p=owner(actor,practice,false);
    delivery.ensure(p.source());
    delivery.refresh(p.source(),force);
    var j=delivery.read(p.source(),false,true);
    var out=JSON.createObjectNode().put("name",p.name()).put("pending",j.has("flight") || j.has("stop"))
        .put("publishing","APPROVE".equals(j.at("/flight/action").asText()) || j.has("unsettled")
            || "ACTIVE".equals(j.at("/state/status").asText()) || j.path("state").hasNonNull("published"))
        .put("verifying",j.has("verifying")).put("stopping",stopping(j)).put("result",j.path("result").asText());
    var history=out.putArray("history");
    delivery.db.sql("""
        select actor,kind,recorded_at,review_office from ouf_onboarding.csv_open_data_history
        where tenant_id=:t and source_id=:s order by id desc limit 101
        """).param("t",delivery.tenant).param("s",p.source()).query((r,i)->JSON.createObjectNode()
            .put("actor",r.getString(1)).put("kind",r.getString(2)).put("at",r.getTimestamp(3).toInstant().toString())
            .put("reviewOffice",r.getString(4))).list().forEach(history::add);
    if(history.size()>100) {
      history.remove(100);
      out.put("historyTruncated",true);
    }
    if(!j.has("state") || !p.ref().equals(j.at("/state/bundleRef").asText()) || !delivery.imported())
      return out.put("waiting",true);
    out.set("state",j.get("state"));
    out.set("signals",j.path("signals").isArray()?j.get("signals"):JSON.createArrayNode());
    if(j.has("input") || j.has("exclusions")) out.set("input",OpenDataRows.answers(j));
    if(j.has("rule")) out.set("rule",j.get("rule"));
    if(j.has("paused")) out.put("waiting",true);
    if(j.has("reason")) out.set("reason",j.get("reason"));
    if(j.has("verifying") || j.has("paused") || out.path("pending").asBoolean()) return out;
    if(j.has("prepared") && OpenDataRule.current(j) && "COMPUTING".equals(j.at("/state/draft/status").asText())) return out.put("pending",true);
    // Keep removal available during a Semantic outage or a visibility change.
    try {
      var plan=visibility.plan(p);
      OpenDataFamilies model;
      try { model=delivery.families(plan.model); }
      catch(SecurityException unavailable) { return out.put("waiting",true); }
      var state=visible(p,false);
      var choices=new OpenDataRule(plan,state,model,j.path("signals"));
      out.set("form",choices.form);
      out.put("draftVersion",draftVersion(j));
      out.put("visibilityHash",state.required("stateHash").asText());
      if(prepared(j) && OpenDataObjects.compatible(j,delivery.config) && model.generation.equals(j.path("generation").asText()) && !model.unsafe(j.get("rule")) && state.get("stateHash").equals(j.get("visibilityHash"))) {
        out.set("input",j.required("input"));
        if(j.has("removed")) out.set("removed",j.get("removed"));
        out.put("cardHash",card(j)).put("expires",j.get("expires").asText())
            .put("ready",OpenDataRule.ready(j.at("/state/draft")));
      } else if(j.has("prepared") && !"REFUSED".equals(j.at("/state/draft/status").asText()))
        out.put("result","REFUSED");
      owner(actor,practice,false);
    } catch(DomainFailure unavailable) {
      if(!unavailable.status().is5xxServerError() && !"OPEN_DATA_DRAFT_CHANGED".equals(unavailable.code())) throw unavailable;
      out.put("waiting",true);
    } catch(IllegalArgumentException invalid) { out.put("waiting",true); }
    return out;
  }

  private static ObjectNode parseBody(byte[] bytes) {
    require(bytes.length<=VisibilityWire.LIMIT,OpenDataRule.INVALID);
    var body=parse(bytes);
    uuid(body.path("practice"));
    return body;
  }

  static void prepareBase(JsonNode body,JsonNode j,JsonNode visible) {
    var state=j.get("state");
    VisibilityWire.base(body,"baseNumber","baseHash");
    fresh(draftVersion(j).equals(body.path("draftVersion").textValue())
        && body.get("baseNumber").asLong()==state.path("number").asLong()
        && body.get("baseHash").equals(state.get("stateHash")) && visible.get("stateHash").equals(body.get("visibilityHash")));
  }

  ObjectNode post(PrincipalContext actor,String action,byte[] bytes) {
    return post(actor,action,bytes,id->null);
  }

  public ObjectNode post(PrincipalContext actor,String action,byte[] bytes,Function<UUID,JsonNode> verify) {
    return post(actor,action,bytes,verify,null);
  }

  public ObjectNode post(PrincipalContext actor,String action,byte[] bytes,Function<UUID,JsonNode> verify,
                         Function<ObjectNode,ObjectNode> fetch) {
    var body=parseBody(bytes);
    var practice=uuid(body.get("practice"));
    var id=uuid(body.path("commandId"));
    var initial=owner(actor,practice,false);
    var digest=hash(JSON.createArrayNode().add(action).add(body));
    boolean stop=action.equals("stop");
    boolean prepare=action.equals("prepare");
    boolean approve=action.equals("decide") && "APPROVE".equals(body.path("decision").asText());
    require(stop && body.size()==2 || prepare && body.size()==(body.has("removed")?8:7) || action.equals("decide") && body.size()==4
        && (approve || "REJECT".equals(body.path("decision").asText())),OpenDataRule.INVALID);
    var plan=prepare || approve?visibility.plan(initial):null;
    var families=plan==null?null:delivery.families(plan.model);
    var terms=plan==null?null:verify.apply(practice);
    var checkedCard=approve && delivery.config.objectUrlEnabled()?reviewedCard(actor,initial,body,fetch):null;
    var checked=prepare && fetch!=null && !body.at("/input/rows").isEmpty()
        ? recheck(actor,initial,body,fetch) : null;
    CsvResponseTime.check();
    return delivery.tx.execute(status->{
      var p=owner(actor,practice,true);
      fresh(delivery.imported() && p.ref().equals(initial.ref()));
      delivery.ensure(p.source());
      var result=JSON.createObjectNode().put("commandId",id.toString());
      var existing=delivery.db.sql("""
          select digest from ouf_onboarding.csv_open_data_history
          where tenant_id=:t and decision_id=:id and digest is not null and actor=:actor and practice_id=:p
          """).param("t",delivery.tenant).param("id",id).param("p",practice).param("actor",actor.subjectId())
          .query(String.class).optional();
      if(existing.isPresent()) {
        fresh(digest.equals(existing.get()));
        return result;
      }
      var visible=plan==null?null:visible(p,true);
      var j=delivery.read(p.source(),true);
      var now=Instant.now();
      String review=null;
      if(stop) {
        // An offline restore can bring back the UDP receipt without the original browser request.
        if(delivery.db.sql("""
            select exists(select from ouf_onboarding.csv_open_data_history
            where tenant_id=:t and source_id=:s and decision_id=:id and kind='STOP_DONE')
            """).param("t",delivery.tenant).param("s",p.source()).param("id",id).query(Boolean.class).single()) return result;
        if(!stopping(j)) {
          stop(j,delivery.tenant,p.source(),id,now);
          delivery.launch(p.source(),j);
        }
      } else {
        fresh(!stopping(j) && !j.has("flight") && !j.has("paused")
            && p.ref().equals(j.at("/state/bundleRef").asText()));
        var state=j.get("state");
        if(prepare) {
          CsvResponseTime.check();
          prepareBase(body,j,visible);
          var form=new OpenDataRule(plan,visible,families,j.path("signals"));
          var input=body.required("input");
          var removed=body.has("removed")?body.get("removed"):JSON.createArrayNode();
          if(checked!=null) fresh(prepared(j) && checked.card().equals(card(j)));
          var proofs=checked==null?j:checked.restore(j);
          var rule=form.build(input,OpenDataRows.proof(proofs,input,removed));
          if(terms!=null) OpenDataRule.bindTerms(rule,plan.model,terms);
          OpenDataRows.remember(j,rule);
          if("UNKNOWN".equals(input.path("territorial").asText()) || "UNKNOWN".equals(input.path("hvd").asText()))
            review=delivery.config.reviewOffice();
          forget(j);
          if(delivery.config.objectUrlEnabled()) j.put("objectBase",delivery.config.publicBaseUrl());
          j.set("removed",removed);
          var evidence=j.putObject("evidence");
          for(var row:rule.get("rows")) evidence.set(row.get("id").asText(),row.get("valueHash"));
          j.set("input",input);
          j.set("rule",rule);
          j.set("visibilityHash",visible.get("stateHash"));
          j.put("generation",families.generation).put("ruleVersion",OpenDataRule.VERSION);
          j.put("prepareId",id.toString()).put("expires",now.plus(ReviewCardLifetime.checked(lifetime)).toString());
          j.set("flight",event(UUID.randomUUID(),delivery.tenant,p.source(),state,Math.addExact(state.path("number").asLong(),1),
              "PREPARE",rule,null,id,now));
        } else {
          if(approve && (delivery.config.objectUrlEnabled() || j.has("objectBase")))
            OpenDataObjects.current(prepared(j) && OpenDataObjects.compatible(j,delivery.config)
                && card(j).equals(checkedCard) && visible.get("stateHash").equals(j.get("visibilityHash"))
                && families.generation.equals(j.path("generation").asText()));
          fresh(prepared(j) && card(j).equals(body.path("cardHash").asText()));
          if(approve) {
            fresh(OpenDataRows.reviewed(j) && visible.get("stateHash").equals(j.get("visibilityHash"))
                && families.generation.equals(j.path("generation").asText()));
            var input=j.required("input");
            var proof=OpenDataRows.proof(j,input,j.required("removed"));
            var rebuilt=new OpenDataRule(plan,visible,families,j.path("signals"))
                .build(input,proof);
            if(terms!=null) OpenDataRule.bindTerms(rebuilt,plan.model,terms);
            if(delivery.config.objectUrlEnabled()) OpenDataObjects.current(rebuilt.equals(j.get("rule")));
            fresh(rebuilt.equals(j.get("rule")) && OpenDataRule.ready(state.path("draft")));
            j.set("flight",event(UUID.randomUUID(),delivery.tenant,p.source(),state,state.at("/draft/number").asLong(),
                "APPROVE",null,j.get("draftHash").asText(),id,now));
          } else forget(j);
        }
        if(prepare || approve) j.put("policy",delivery.policy()).put("practice",practice.toString());
        j.put("revision",id.toString());
        j.put("result",!prepare && !approve?"REJECT":"");
        CsvResponseTime.check();
        delivery.launch(p.source(),j);
      }
      delivery.db.sql("""
          insert into ouf_onboarding.csv_open_data_history(tenant_id,source_id,practice_id,actor,kind,decision_id,digest,review_office)
          values(:t,:s,:p,:actor,:kind,:id,:digest,:review)
          """).param("t",delivery.tenant).param("s",p.source()).param("p",practice).param("actor",actor.subjectId())
          .param("kind",stop?"STOP":prepare?"PREPARE":approve?"APPROVE":"REJECT").param("id",id)
          .param("digest",digest).param("review",review,java.sql.Types.VARCHAR).update();
      return result;
    });
  }

  public ObjectNode preview(PrincipalContext actor,byte[] bytes,Function<ObjectNode,ObjectNode> fetch) {
    var body=parseBody(bytes);
    var practice=uuid(body.get("practice"));
    var p=owner(actor,practice,false);
    var part=body.path("part").asText();
    var cursor=body.required("cursor");
    require(body.size()==5 && Set.of("FILE","HELD","OUT").contains(part)
        && (cursor.isNull() || cursor.isTextual() && !cursor.asText().isBlank() && cursor.asText().length()<=4096),OpenDataRule.INVALID);
    var j=delivery.read(p.source(),false);
    boolean matches=prepared(j) && card(j).equals(body.path("cardHash").textValue())
        && body.path("draftHash").equals(j.get("draftHash")) && p.ref().equals(j.at("/state/bundleRef").asText());
    if(delivery.config.objectUrlEnabled() || j.has("objectBase"))
      OpenDataObjects.current(matches && OpenDataObjects.compatible(j,delivery.config));
    else fresh(matches);
    var page=readPage(actor,p,j,part,cursor,fetch);
    delivery.tx.executeWithoutResult(status->{
      var current=owner(actor,practice,true);
      var visibilityState=delivery.config.objectUrlEnabled()?visible(current,true):null;
      var journal=delivery.read(p.source(),true);
      fresh(current.ref().equals(p.ref()) && prepared(journal) && card(journal).equals(card(j)));
      var items=page.get("items");
      boolean first=cursor.isNull();
      if(delivery.config.objectUrlEnabled()) {
        OpenDataObjects.current(visibilityState.get("stateHash").equals(journal.get("visibilityHash")));
        first=OpenDataObjects.seen(journal,page,part,cursor);
      }
      OpenDataRows.view(journal,part,first,items);
      if(!"OUT".equals(part) && !items.isEmpty()) {
        var ids=new StringJoiner(",","{","}");
        for(var row:items) ids.add(row.get("id").asText());
        delivery.db.sql("""
            insert into ouf_onboarding.csv_open_data_preview
              (tenant_id,source_id,card_hash,part,page_hash,page_cursor,row_ids)
            values(:t,:s,:card,:part,:hash,:cursor,cast(:ids as uuid[]))
            on conflict do nothing
            """).param("t",delivery.tenant).param("s",p.source()).param("card",card(journal))
            .param("part",part).param("hash",OpenDataRows.pageHash(items))
            .param("cursor",cursor.textValue(),java.sql.Types.VARCHAR).param("ids",ids.toString()).update();
      }
      delivery.db.sql("update ouf_onboarding.csv_open_data set journal=cast(:j as jsonb) where tenant_id=:t and source_id=:s")
          .param("j",canonical(journal)).param("t",delivery.tenant).param("s",p.source()).update();
    });
    return page;
  }

  // Check UDP before taking any lock. A replay after consumption still reaches its durable receipt.
  private String reviewedCard(PrincipalContext actor,RowVisibility.Publication p,ObjectNode body,
                              Function<ObjectNode,ObjectNode> fetch) {
    var draft=delivery.read(p.source(),false);
    if(!prepared(draft) || !card(draft).equals(body.path("cardHash").textValue())) return null;
    OpenDataObjects.current(fetch!=null && draft.has("objectFirst") && OpenDataRows.reviewed(draft));
    var cursor=JSON.nullNode();
    var visited=new HashSet<JsonNode>();
    while(true) {
      CsvResponseTime.check();
      OpenDataObjects.current(visited.add(cursor) && visited.size()<=CsvLimits.ROWS);
      var page=readPage(actor,p,draft,"FILE",cursor,fetch);
      if(!page.get("items").isEmpty()) {
        OpenDataObjects.current(hash(page.at("/items/0")).equals(draft.path("objectFirst").textValue()));
        return card(draft);
      }
      cursor=page.get("nextCursor");
      OpenDataObjects.current(cursor.isTextual());
    }
  }

  private OpenDataRows.Rechecked recheck(PrincipalContext actor,RowVisibility.Publication p,ObjectNode body,
                                          Function<ObjectNode,ObjectNode> fetch) {
    var j=delivery.read(p.source(),false);
    // A replay of an already accepted command must reach its receipt even after the draft changed.
    if(!prepared(j) || !draftVersion(j).equals(body.path("draftVersion").textValue())) return null;
    prepareBase(body,j,visible(p,false));
    var missing=OpenDataRows.missing(j,body.required("input"));
    // A concurrent preview can evict a second proof before the command acquires the lock.
    var checked=new OpenDataRows.Rechecked(card(j),j.deepCopy().retain("FILE","HELD"));
    if(missing.isEmpty()) return checked;
    var pages=delivery.db.sql("""
        select part,page_cursor,page_hash,array_to_string(row_ids,',') from ouf_onboarding.csv_open_data_preview
        where tenant_id=:t and source_id=:s and card_hash=:card and row_ids && cast(:ids as uuid[])
        """).param("t",delivery.tenant).param("s",p.source()).param("card",checked.card())
        .param("ids","{"+String.join(",",missing)+"}")
        .query((r,i)->new OpenDataRows.Page(r.getString(1),r.getString(2),r.getString(3),List.of(r.getString(4).split(",")))).list();
    for(var page:pages) checked.accept(page,missing,cursor->{
      var current=owner(actor,p.practice(),false);
      var latest=delivery.read(p.source(),false);
      fresh(current.ref().equals(p.ref()) && prepared(latest) && checked.card().equals(card(latest)));
      return readPage(actor,p,j,page.part(),cursor,fetch);
    });
    return checked;
  }

  private ObjectNode readPage(PrincipalContext actor,RowVisibility.Publication p,ObjectNode j,String part,
                              JsonNode cursor,Function<ObjectNode,ObjectNode> fetch) {
    var practice=p.practice();
    var saved=csv.published(actor,practice);
    fresh(p.ref().equals(saved.publicationRef()) && p.source().equals(saved.sourceId()));
    var query=JSON.createObjectNode().put("contract",CONTRACT).put("practiceRef",practice.toString())
        .put("publicationRef",p.ref()).put("sourceId",p.source()).put("canonicalType",saved.canonicalType()).put("part",part);
    query.set("cursor",cursor);
    query.set("draftHash",j.get("draftHash"));
    require(size(query)<=4096,OpenDataRule.INVALID);
    OpenDataObjects.current(OpenDataObjects.compatible(j,delivery.config));
    if(delivery.config.objectUrlEnabled())
      return OpenDataObjects.validate(j,fetch.apply(query),part,cursor);
    return page(fetch.apply(query),j.at("/rule/columns"),part,cursor,query.get("draftHash"));
  }

  static ObjectNode page(ObjectNode page,JsonNode columns,String part,JsonNode cursor,JsonNode draftHash) {
    var headers=JSON.createArrayNode().add("id");
    for(var column:columns) {
      String name=column.required("header").asText();
      headers.add(name);
      // A controlled column is always represented by three consecutive fields.
      if(page.path("header").path(headers.size()).asText().equals(name+"_uri")
          && page.path("header").path(headers.size()+1).asText().equals(name+"_fino_al")) {
        headers.add(name+"_uri").add(name+"_fino_al");
      }
    }
    return checkedPage(page,headers,part,cursor,draftHash);
  }

  static ObjectNode checkedPage(ObjectNode page,JsonNode headers,String part,JsonNode cursor,JsonNode draftHash) {
    fresh(headers.equals(page.get("header")) && CONTRACT.equals(page.path("contract").asText()) && draftHash.equals(page.get("draftHash"))
        && page.size()==6 && page.path("partial").isBoolean() && page.path("header").isArray() && page.path("items").isArray() && page.get("items").size()<=50
        && (page.path("nextCursor").isNull() || page.path("nextCursor").isTextual()
            && !page.path("nextCursor").asText().isBlank() && page.path("nextCursor").asText().length()<=4096
            && !cursor.equals(page.get("nextCursor")))
        // UDP stopped at its deadline: the reading continues only from its cursor.
        && (!page.get("partial").booleanValue() || page.get("nextCursor").isTextual()));
    for(var row:page.get("items")) {
      uuid(row.path("id"));
      fresh(row.size()==4 && row.path("values").isArray() && row.path("signals").isArray()
          && row.get("values").size()+1==page.get("header").size()
          && (row.path("valueHash").asText().matches("sha256:[a-f0-9]{64}") || part.equals("OUT") && row.path("valueHash").isNull()));
    }
    return page;
  }
}
