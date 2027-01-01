package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityStore.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name="ouf.onboarding.row-model.visibility-enabled",havingValue="true")
public final class RowVisibility {
  static final String OTHERS="ouf.onboarding.visibility.close-others";
  private final JdbcClient db;
  private final VisibilityStore store;
  private final TransactionTemplate tx;
  private final AuthorizationPolicyRegistry grants;
  private final long seconds;
  @Value("${ouf.onboarding.open-data.enabled:false}") private boolean openData;
  @Value(ReviewCardLifetime.PROPERTY) private Duration lifetime=Duration.ofHours(8);
  @Value("${ouf.onboarding.row-model.permits-not-before:1970-01-01T00:00:00Z}") private String cutoff=Instant.EPOCH.toString();

  RowVisibility(JdbcClient db,TransactionTemplate tx,AuthorizationPolicyRegistry grants,
                @Value("${ouf.onboarding.row-model.visibility-close-seconds:60}") long seconds) {
    require(seconds>0,INVALID);
    this.db=db;
    store=new VisibilityStore(db);
    this.tx=tx;
    this.grants=grants;
    this.seconds=seconds;
  }

  private static DomainFailure problem(int code,String reason) {
    return new DomainFailure(HttpStatus.valueOf(code),reason,reason);
  }
  private static DomainFailure stale() { return problem(409,"VISIBILITY_CARD_STALE"); }
  private static DomainFailure missing() { return problem(404,"VISIBILITY_NOT_FOUND"); }

  record Publication(UUID practice,String source,String ref,String issuer,String subject,String name,
                             boolean withdrawn,boolean active,boolean done) {
    boolean owner(PrincipalContext actor) { return issuer.equals(actor.issuer()) && subject.equals(actor.subjectId()); }
  }

  private boolean allowed(PrincipalContext actor,String capability,String source,String operation,boolean write) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || !actor.scopes().contains(capability)) return false;
    var resource=new ResourceContext("source",source,actor.tenantId(),null,Map.of("sourceRef",source));
    if(write) return grants.authorizeActive(actor,resource,capability,operation,Instant.now()).allowed();
    return grants.permitted(actor,resource,capability,operation);
  }

  private List<Publication> available(PrincipalContext actor,UUID id,boolean lock) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN) throw new SecurityException();
    return db.sql("""
        select p.practice_id,p.source_id,b.bundle_ref,p.issuer,p.subject_id,a.display_name,
          w.event_id is not null withdrawn,(true
        """+ACTIVE+") eligible,w.event_id is not null and "+RECEIVED+" done "+PUBLICATION+"""
        left join ouf_onboarding.row_mapping_withdrawal_outbox w on w.scope=b.bundle_ref
        left join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id
        where p.tenant_id=:t and x.phase='VISIBLE' and p.column_access_enabled
          and (cast(:id as uuid) is null or p.practice_id=:id)
          and ((p.issuer=:i and p.subject_id=:u) or :others)
        order by p.practice_id
        """+(lock?" for update of s":"")).param("t",actor.tenantId()).param("id",id,java.sql.Types.OTHER)
        .param("i",actor.issuer()).param("u",actor.subjectId()).param("others",actor.scopes().contains(OTHERS))
        .param("epoch",java.sql.Timestamp.from(Instant.parse(cutoff)))
        .query((r,i)->new Publication(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4),
            r.getString(5),Objects.toString(r.getString(6),"Pubblicazione"),r.getBoolean(7),r.getBoolean(8),r.getBoolean(9)))
        .list().stream().filter(p->p.owner(actor)?(p.active || p.withdrawn) &&
            allowed(actor,ManagedOnboardingReviewService.READ,p.source,"READ",lock):
            p.active && allowed(actor,OTHERS,p.source,"COMMAND",lock)).toList();
  }

  private DomainFailure unavailable(PrincipalContext actor,UUID practice,boolean lock) {
    // Only the owner who can still read this source may learn that the version was replaced.
    var source=db.sql("select p.source_id "+PUBLICATION+"""
        where p.tenant_id=:t and p.practice_id=:p and p.issuer=:i and p.subject_id=:u
          and p.column_access_enabled and v.state='SUPERSEDED' and not c.active
        """).param("t",actor.tenantId()).param("p",practice).param("i",actor.issuer()).param("u",actor.subjectId())
        .query(String.class).optional();
    if(source.isPresent() && allowed(actor,ManagedOnboardingReviewService.READ,source.get(),"READ",lock))
      return problem(409,"WITHDRAW_VERSION_CHANGED");
    return missing();
  }

  public JsonNode publications(PrincipalContext actor) {
    var result=JSON.createArrayNode();
    var counts=new HashMap<String,Long>();
    var stopped=new HashSet<String>();
    if(openData) db.sql("""
        select p.source_id,(j.journal->'state'->'waiting'->>'rows')::bigint,
          j.journal->'state'->'waiting'->>'code' in ('ROWS_TO_DECIDE','TOO_MANY_HELD','EXCLUDED_ROWS_UNKNOWN')
        from ouf_onboarding.csv_practice p join ouf_onboarding.csv_open_data j using(tenant_id,source_id)
        where p.tenant_id=:t and p.issuer=:i and p.subject_id=:u
          and (j.journal->'state'->'waiting'->>'code' in ('ROWS_TO_DECIDE','TOO_MANY_HELD','EXCLUDED_ROWS_UNKNOWN')
            or j.journal->'state'->'waiting'->>'code' is not null and j.journal->'state'->>'status' in ('ACTIVE','HELD'))
        """).param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId())
        .query((r,i)->r.getBoolean(3)?counts.put(r.getString(1),r.getLong(2)):stopped.add(r.getString(1))).list();
    for(var p:available(actor,null,false)) {
      var item=result.addObject().put("practice",p.practice.toString()).put("name",p.name)
          .put("owner",p.owner(actor)).put("withdrawn",p.withdrawn).put("done",p.done);
      if(p.owner(actor) && p.active && counts.containsKey(p.source)) item.put("toDecide",counts.get(p.source));
      if(p.owner(actor) && p.active && stopped.contains(p.source)) item.put("internetStopped",true);
    }
    return result;
  }

  Publication publisher(PrincipalContext actor,UUID practice,boolean lock) {
    if(lock) db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).optional().orElseThrow(SecurityException::new);
    var p=available(actor,practice,lock).stream().findFirst().orElseThrow(RowVisibility::missing);
    if(!p.active || !p.owner(actor) || !allowed(actor,RowModelService.REVIEW,p.source,"COMMAND",lock))
      throw new SecurityException();
    return p;
  }

  VisibilityPlan plan(Publication p) {
    return approved(p).orElseThrow(RowVisibility::stale);
  }

  private Optional<VisibilityPlan> approved(Publication p) {
    return db.sql("""
        select c.model,r.personal_warnings from ouf_onboarding.onboarding_version v
        join ouf_onboarding.csv_transition t on t.practice_id=v.onboarding_version_id and t.version=v.lock_version
        join ouf_onboarding.csv_receipt c on c.practice_id=t.practice_id and c.revision=t.revision
        join ouf_onboarding.csv_revision r on r.practice_id=t.practice_id and r.revision=t.revision
        where t.practice_id=:p and t.phase='APPROVED'
        """).param("p",p.practice).query((r,i)->new VisibilityPlan(parseFile(r.getString(1)),
            r.getString(2)==null?null:parseFile(r.getString(2)))).optional();
  }

  private static boolean baseMatches(JsonNode request,JsonNode state) {
    return request.path("baseNumber").asLong()==state.path("number").asLong()
        && request.path("baseHash").equals(state.get("stateHash"));
  }

  private ObjectNode card(Publication p,VisibilityMachine m,VisibilityPlan plan,boolean confirm,Instant now) {
    var seed=m.log.path(confirm?"confirm":"card");
    if(seed.isMissingNode()) return null;
    var state=m.current();
    var target=confirm?state.required("open"):seed.required("open");
    var out=plan.description().put("practice",p.practice.toString()).put("name",p.name).put("confirm",confirm);
    var facts=state.deepCopy().without(List.of("number","stateHash"));
    out.put("tenant",m.tenant).put("source",p.source).put("issuer",p.issuer).put("subject",p.subject);
    out.set("state",facts);
    out.set("open",target);
    out.set("opened",minus(target,state.required("open")));
    if(confirm) {
      // Read-only, deterministic eight-hour windows anchored at restore.
      var start=Instant.parse(seed.asText());
      var span=ReviewCardLifetime.checked(lifetime);
      long slot=Duration.between(start,now).dividedBy(span);
      out.put("expiresAt",start.plus(span.multipliedBy(slot+1)).toString());
      out.put("cardId",UUID.nameUUIDFromBytes(hash(out).getBytes(java.nio.charset.StandardCharsets.US_ASCII)).toString());
    } else {
      out.set("expiresAt",seed.required("expiresAt"));
      out.set("cardId",seed.required("cardId"));
      if(!now.isBefore(Instant.parse(out.get("expiresAt").asText()))) return null;
    }
    out.put("cardHash",hash(out));
    out.remove(List.of("tenant","source","issuer","subject"));
    out.set("state",state);
    return out;
  }

  // Bind the owner and the approved meanings without exposing internal authority fields.
  private ObjectNode withdrawal(String tenant,Publication p,VisibilityMachine m,ObjectNode description,ObjectNode request) {
    var state=m==null || m.current()==null || !p.ref.equals(m.current().path("bundleRef").asText())?null:m.current();
    var out=db.sql("""
        select d.decided_at,o.artifact from ouf_onboarding.csv_execution x
        join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id
        join ouf_onboarding.row_lot_outcome o on o.receipt_id=x.receipt_id where x.practice_id=:p
        """).param("p",p.practice).query((r,i)->JSON.createObjectNode().put("approvedAt",r.getTimestamp(1).toInstant().toString())
            .put("rows",parseFile(r.getString(2)).required("represented").asLong())).single();
    out.put("practice",p.practice.toString()).put("name",p.name).put("bundleRef",p.ref).put("approver",p.subject);
    out.set("open",state==null?null:state.get("open"));
    if("PUBLIC".equals(internet(tenant,p,request!=null))) out.put("internet","PUBLIC");
    out.put("tenant",tenant).put("source",p.source).put("issuer",p.issuer);
    if(state!=null) {
      var labels=out.putObject("labels");
      for(String kind:List.of("columns","links")) {
        var names=description.required(kind.equals("columns")?"fields":"links");
        var selected=labels.putObject(kind);
        for(var id:state.at("/open/"+kind)) selected.set(id.asText(),names.get(id.asText()));
      }
    }
    return withdrawalProof(out,state,request);
  }

  static ObjectNode withdrawalProof(ObjectNode out,ObjectNode state,ObjectNode request) {
    seal(out);
    if(request!=null && !matches(request,out)) {
      // Diagnose an internet-only change by proving the opposite effect against the same locked facts.
      if(out.has("internet")) out.remove("internet"); else out.put("internet","PUBLIC");
      seal(out);
      if(matches(request,out)) throw problem(409,"WITHDRAW_INTERNET_CHANGED");
      if(state==null || !baseMatches(request,state)) throw problem(409,"WITHDRAW_COLUMNS_CHANGED");
      throw stale();
    }
    out.remove(List.of("tenant","source","issuer","labels"));
    return out.put("baseNumber",state==null?0:state.get("number").asLong())
        .put("baseHash",state==null?EMPTY:state.get("stateHash").asText());
  }

  private static void seal(ObjectNode facts) {
    facts.remove(List.of("cardId","cardHash"));
    facts.put("cardId",UUID.nameUUIDFromBytes(hash(facts).getBytes(java.nio.charset.StandardCharsets.US_ASCII)).toString());
    facts.put("cardHash",hash(facts));
  }

  private static boolean matches(ObjectNode request,ObjectNode card) {
    return request.get("cardId").equals(card.get("cardId")) && request.get("cardHash").equals(card.get("cardHash"));
  }

  /** Null if nothing ever left for the internet. OUT only after UDP has confirmed it, also after a recovery. */
  private String internet(String tenant,Publication p,boolean lock) {
    if(!openData) return null;
    return db.sql("""
        select journal,coalesce(last_read>=:epoch,false) from ouf_onboarding.csv_open_data where tenant_id=:t and source_id=:s
        """+(lock?" for share":"")).param("t",tenant).param("s",p.source).param("epoch",java.sql.Timestamp.from(Instant.parse(cutoff))).query((r,i)->{
          var j=parseFile(r.getString(1));
          var state=j.path("state");
          boolean exposed=j.has("leaving")?j.get("leaving").asBoolean():OpenDataDelivery.exposed(j);
          if(p.withdrawn && (state.path("withdrawn").asBoolean() || j.has("absent")) && r.getBoolean(2))
            return exposed || state.hasNonNull("rule")?"OUT":"";
          return exposed?p.withdrawn?"LEAVING":"PUBLIC":"";
        }).optional().filter(s->!s.isEmpty()).orElse(null);
  }

  public ObjectNode page(PrincipalContext actor,UUID practice) {
    var p=available(actor,practice,false).stream().findFirst().orElseThrow(()->unavailable(actor,practice,false));
    var out=JSON.createObjectNode().put("practice",practice.toString()).put("name",p.name)
        .put("owner",p.owner(actor)).put("withdrawn",p.withdrawn).put("done",p.done);
    var history=out.putArray("history");
    db.sql("""
        select actor,recorded_at,kind,before_state,after_state,actor_name from ouf_onboarding.csv_visibility_history
        where tenant_id=:t and source_id=:s order by id desc
        """).param("t",actor.tenantId()).param("s",p.source).query((r,i)->{
          var item=JSON.createObjectNode().put("actor",r.getString(1)).put("name",r.getString(6)).put("at",r.getTimestamp(2).toInstant().toString())
              .put("kind",r.getString(3));
          if(!"null".equals(r.getString(4))) item.set("before",parseFile(r.getString(4)));
          item.set("after",parseFile(r.getString(5)));
          return item;
        }).list().forEach(history::add);
    if(p.withdrawn) {
      // Only the names that the history needs.
      approved(p).map(VisibilityPlan::description).ifPresent(names->out.setAll(names.retain("fields","links")));
      db.sql("""
          select w.effective_at,k.actor,k.reason,k.actor_name
          from ouf_onboarding.row_mapping_withdrawal_outbox w left join ouf_onboarding.csv_withdrawal_check k using(event_id)
          where w.scope=:ref
          """).param("ref",p.ref)
          .query((r,i)->out.put("at",r.getTimestamp(1).toInstant().toString())
              .put("actor",r.getString(2)).put("reason",r.getString(3)).put("actorName",r.getString(4))).single();
      return out.put("internet",internet(actor.tenantId(),p,false));
    }
    var m=store.read(actor.tenantId(),p.source,false).orElse(null);
    var plan=m!=null && m.current()!=null && p.ref.equals(m.current().path("bundleRef").asText())?plan(p):null;
    if(plan!=null) out.setAll(plan.description());
    if(p.owner(actor)) out.set("withdrawal",withdrawal(actor.tenantId(),p,m,out,null));
    if(plan==null) return out;
    var now=Instant.now();
    out.set("state",m.current());
    var selected=m.selected();
    for(String section:List.of("sending","pending")) for(var item:m.log.path(section)) selected.removeAll(iris(item.get("columns")));
    out.set("selected",JSON.valueToTree(selected)); // As it will be: what is being closed is no longer chosen.
    out.put("busy",m.busy()).put("closing",m.log.has("closingSince")).put("hidden",m.hidden(now,seconds))
        .put("confirmation",m.log.has("confirm"));
    out.put("delayed",db.sql("select exists(select from ouf_onboarding.csv_visibility_pauses "
        +"where alert and withdrawal is null and tenant_id=:t and source_id=:s)")
        .param("t",actor.tenantId()).param("s",p.source).query(Boolean.class).single());
    if(!p.owner(actor)) out.remove("warnings");
    var projection=VisibilityPlan.projected(plan.model,iris(m.current().at("/open/columns")));
    var reasons=RowCsvLinks.outside(projection,false,iris(m.current().at("/open/links")));
    var outside=out.putArray("outside");
    for(var reason:reasons) {
      var cause=outside.addObject().put("reason",reason.reason().name()).put("local",reason.local());
      cause.set("columns",JSON.valueToTree(reason.fields()));
      cause.set("missing",JSON.valueToTree(reason.missing()));
    }
    if(p.owner(actor)) {
      if(m.log.has("notice")) out.set("notice",m.log.get("notice"));
      if(m.log.has("review")) out.set("review",m.log.get("review"));
      if(!m.busy() && !m.log.has("hidden")) out.set("card",card(p,m,plan,m.log.has("confirm"),now));
      if(m.log.has("card") && !out.hasNonNull("card")) out.set("review",m.log.at("/card/open/columns"));
    }
    return out;
  }

  static ObjectNode command(String action,byte[] bytes) {
    try {
      require(bytes.length<=LIMIT,INVALID);
      var body=parse(bytes);
      uuid(body.path("practice"));
      uuid(body.path("commandId"));
      base(body,"baseNumber","baseHash");
      switch(action) {
        case "seen" -> {
          require(body.size()==5,INVALID);
          var at=body.path("closedAt").asText("");
          require(Instant.parse(at).toString().equals(at),INVALID);
        }
        case "visibility" -> {
          require(body.size()==(body.has("closing")?6:5),INVALID);
          iris(body.path("openColumns"));
          if(body.has("closing")) iris(body.get("closing"));
        }
        case "confirm","decide" -> {
          uuid(body.path("cardId"));
          require(body.path("cardHash").asText("").matches("sha256:[0-9a-f]{64}"),INVALID);
          if(action.equals("decide")) require(body.size()==7 &&
              Set.of("APPROVE","REJECT").contains(body.path("decision").asText("")),INVALID);
          else require(body.size()==6,INVALID);
        }
        case "withdraw" -> {
          uuid(body.path("cardId"));
          // Text pasted from a document can carry control characters, or half of a pair cut at the limit.
          String reason=body.path("reason").asText("").replaceAll("(?![\\t\\n\\r])[\\p{Cc}\\p{Cs}]"," ");
          require(body.size()==7 && body.path("cardHash").asText("").matches("sha256:[0-9a-f]{64}")
              && body.path("reason").isTextual() && !reason.isBlank() && reason.length()<=500,INVALID);
          body.put("reason",reason);
        }
        default -> throw new IllegalArgumentException();
      }
      return body;
    } catch(IllegalArgumentException | java.time.format.DateTimeParseException ex) { throw problem(400,INVALID); }
  }

  /** The name is only shown, next to the identifier: it grants nothing and can be missing. */
  public ObjectNode post(PrincipalContext actor,String name,String action,byte[] bytes) {
    var body=command(action,bytes);
    UUID practice=uuid(body.get("practice")),key=uuid(body.get("commandId"));
    return tx.execute(status->{
      var epoch=Instant.parse(cutoff);
      if(!epoch.equals(Instant.EPOCH) && !db.sql("""
          select exists(select from ouf_onboarding.csv_visibility_import where tenant_id=:t and epoch=:epoch)
          """).param("t",actor.tenantId()).param("epoch",java.sql.Timestamp.from(epoch)).query(Boolean.class).single())
        throw problem(409,action.equals("withdraw")?"WITHDRAW_RESTORE_PENDING":"VISIBILITY_CHANGE_IN_PROGRESS");
      db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
          .query(String.class).optional().orElseThrow(SecurityException::new);
      // A second window waits here, and only then reads: it finds the withdrawal of the first one.
      db.sql("""
          select s.source_id from ouf_onboarding.source s join ouf_onboarding.csv_practice p using(source_id)
          where p.practice_id=:p and p.tenant_id=:t for update of s
          """).param("p",practice).param("t",actor.tenantId()).query(String.class).optional();
      var p=available(actor,practice,true).stream().findFirst()
          .orElseThrow(()->action.equals("withdraw")?unavailable(actor,practice,true):missing());
      if(p.owner(actor) && !allowed(actor,RowModelService.REVIEW,p.source,"COMMAND",true)) throw new SecurityException();
      if(!p.owner(actor) && !action.equals("visibility")) throw new SecurityException();
      var digest=hash(body);
      var intent=body.deepCopy();
      intent.remove("commandId");
      UUID card=body.has("cardId")?uuid(body.get("cardId")):null;
      int inserted=db.sql("""
          insert into ouf_onboarding.csv_visibility_command(tenant_id,issuer,subject_id,command_id,digest,practice_id,card_id,intent)
          values(:t,:i,:s,:k,:d,:p,:c,:intent) on conflict do nothing
          """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
          .param("k",key).param("d",digest).param("p",practice).param("c",card,java.sql.Types.OTHER)
          .param("intent",hash(intent)).update();
      if(inserted==0) return db.sql("""
          select digest,response from ouf_onboarding.csv_visibility_command
          where tenant_id=:t and issuer=:i and subject_id=:s and command_id=:k
          """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId()).param("k",key)
          .query((r,i)->{
            if(!digest.equals(r.getString(1))) throw problem(409,"VISIBILITY_COMMAND_REUSED");
            return parseFile(r.getString(2));
          }).single();
      if(!p.active && !action.equals("withdraw")) throw stale();
      var response=JSON.createObjectNode().put("commandId",key.toString()).putNull("cardId").putNull("cardHash");
      var prior=card==null?Optional.<String>empty():db.sql("""
          select response->>'result' from ouf_onboarding.csv_visibility_command where practice_id=:p and card_id=:c
          and intent=:h and response is not null and tenant_id=:t and subject_id=:s and issuer=:i limit 1
          """).param("p",practice).param("c",card).param("h",hash(intent)).param("t",actor.tenantId())
          .param("s",actor.subjectId()).param("i",actor.issuer()).query(String.class).optional();
      if(action.equals("seen")) {
        // It neither opens nor closes: no base, no card, and a delivery in progress goes on. A newer notice stays.
        db.sql("""
            update ouf_onboarding.csv_visibility set journal=journal-'notice'
            where tenant_id=:t and source_id=:s and journal->'notice'->>'at'=:at
            """).param("t",actor.tenantId()).param("s",p.source).param("at",body.get("closedAt").asText()).update();
        response.put("result","SEEN");
      } else if(prior.isPresent()) response.put("result",prior.get());
      else if(action.equals("withdraw")) {
        if(!p.active) throw problem(409,p.withdrawn?"WITHDRAW_ALREADY_REQUESTED":"WITHDRAW_VERSION_CHANGED");
        withdraw(actor,name,p,body);
        response.put("result","WITHDRAWING");
      } else {
        var m=store.read(actor.tenantId(),p.source,true).orElseThrow(RowVisibility::stale);
        if(m.current()==null || !p.ref.equals(m.current().path("bundleRef").asText())) throw stale();
        var before=m.log.deepCopy();
        var plan=plan(p);
        String result=action.equals("visibility")?change(actor,name,p,m,plan,body,response):decide(actor,name,p,m,plan,body);
        response.put("result",result);
        if(!before.equals(m.log)) store.save(m);
      }
      db.sql("""
          update ouf_onboarding.csv_visibility_command set response=cast(:r as jsonb)
          where tenant_id=:t and issuer=:i and subject_id=:s and command_id=:k
          """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
          .param("k",key).param("r",canonical(response)).update();
      return response;
    });
  }

  /**
   * PUBLISHED -> WITHDRAWING: the disabled source, as for every other withdrawal. From there the deliveries go on by
   * themselves. WITHDRAWING -> WITHDRAWN: the receipts of every version. There is no way back.
   */
  private void withdraw(PrincipalContext actor,String name,Publication p,ObjectNode body) {
    store.ensure(actor.tenantId(),p.source);
    var m=store.read(actor.tenantId(),p.source,true).orElseThrow();
    if(m.current()!=null && !p.ref.equals(m.current().path("bundleRef").asText()))
      throw problem(409,"WITHDRAW_VERSION_CHANGED");
    if(m.current()!=null && m.current().path("withdrawn").asBoolean())
      throw problem(409,"WITHDRAW_ALREADY_REQUESTED");
    // Always reconstruct under the source and journal locks, including on a base mismatch.
    var card=withdrawal(actor.tenantId(),p,m,m.current()==null?null:plan(p).description(),body);
    m.withdraw();
    store.save(m);
    store.history(m,actor.subjectId(),name,"WITHDRAW",card.get("open"),open(List.of(),List.of()),uuid(body.get("commandId")));
    long before=db.sql("select coalesce(max(sequence),0) from ouf_onboarding.row_mapping_withdrawal_outbox where tenant_id=:t and source_id=:s")
        .param("t",actor.tenantId()).param("s",p.source).query(Long.class).single();
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",p.source).update();
    require(db.sql("""
        insert into ouf_onboarding.csv_withdrawal_check(event_id,actor,actor_name,reason,card_hash)
        select event_id,:a,:name,:r,:h from ouf_onboarding.row_mapping_withdrawal_outbox
        where tenant_id=:t and source_id=:s and sequence>:n
        """).param("a",actor.subjectId()).param("name",name,java.sql.Types.VARCHAR).param("r",body.get("reason").asText())
        .param("h",card.get("cardHash").asText()).param("t",actor.tenantId()).param("s",p.source).param("n",before).update()>0,INVALID);
  }

  private String change(PrincipalContext actor,String name,Publication p,VisibilityMachine m,VisibilityPlan plan,
                        ObjectNode body,ObjectNode response) {
    var now=Instant.now();
    UUID key=uuid(body.get("commandId"));
    var requested=iris(body.get("openColumns"));
    if(!plan.fields.keySet().containsAll(requested)) throw problem(400,INVALID);
    var target=plan.target(requested);
    var state=m.current();
    var current=state.required("open");
    var closing=m.selected();
    var wanted=iris(target.get("columns"));
    wanted.removeAll(closing); // Neither public nor being opened: a new request.
    closing.removeAll(iris(target.get("columns")));
    var opened=minus(target,current);
    boolean owner=p.owner(actor),fresh=baseMatches(body,state);
    boolean opening=owner && !empty(opened) && !m.log.has("confirm");
    if(m.busy() && !closing.isEmpty()) opening=false;
    if(!owner && closing.isEmpty() && !iris(opened.get("columns")).isEmpty()) throw new SecurityException();
    if(!closing.isEmpty()) {
      if(body.has("closing") ? !iris(body.get("closing")).containsAll(closing) : !fresh || m.flight()!=null)
        throw stale();
      // Never restore another person's closure, even when the submitted base is old.
      var kept=m.selected();
      kept.removeAll(closing);
      var closed=plan.target(kept);
      var removed=iris(minus(current,closed).get("links"));
      if(m.flight()!=null) removed.addAll(iris(minus(m.flight().get("open"),closed).get("links")));
      m.close(closing,removed,key,now);
      m.launch();
      store.history(m,actor.subjectId(),name,"CLOSE",current,intersect(current,closed),key);
      if(!owner) m.log.set("notice",JSON.createObjectNode().put("actor",actor.subjectId()).put("name",name).put("at",now.toString()));
      if(!opening) {
        // No card during a delivery or before a confirmation. Never drop the request in silence.
        if(!owner || wanted.isEmpty()) return "CLOSING";
        m.log.set("review",target.get("columns"));
        return "CLOSING_REVIEW";
      }
      m.log.set("review",target.get("columns"));
      if(!fresh) return "CLOSING_REVIEW";
    } else {
      if(!opening) return "UNCHANGED";
      if(!fresh) throw stale();
      if(m.busy()) throw problem(409,"VISIBILITY_CHANGE_IN_PROGRESS");
    }
    var seed=JSON.createObjectNode().put("cardId",UUID.randomUUID().toString())
        .put("expiresAt",now.plus(ReviewCardLifetime.checked(lifetime)).toString());
    seed.set("open",target);
    m.log.set("card",seed);
    if(closing.isEmpty()) m.log.remove("review");
    var made=card(p,m,plan,false,now);
    response.set("cardId",made.get("cardId"));
    response.set("cardHash",made.get("cardHash"));
    return closing.isEmpty()?"CARD":"CLOSING_CARD";
  }

  private String decide(PrincipalContext actor,String name,Publication p,VisibilityMachine m,VisibilityPlan plan,ObjectNode body) {
    var now=Instant.now();
    boolean confirm=!body.has("decision");
    if(m.busy() || m.log.has("hidden") || confirm!=m.log.has("confirm") || m.current().path("withdrawn").asBoolean()
        || !baseMatches(body,m.current()) && body.get("baseNumber").asLong()>=m.current().get("number").asLong()) throw stale();
    var expected=card(p,m,plan,confirm,now);
    if(expected==null || !matches(body,expected)) throw stale();
    UUID key=uuid(body.get("commandId"));
    String result=confirm?"CONFIRMED":body.get("decision").asText().equals("APPROVE")?"APPROVED":"REJECTED";
    var before=m.current().get("open");
    var after="APPROVED".equals(result)?expected.get("open"):before;
    if("APPROVED".equals(result)) m.send(after,key,now,m.current().get("number").asLong()+1);
    m.log.remove(List.of("card","review","confirm"));
    store.history(m,actor.subjectId(),name,result,before,after,key);
    return result;
  }
}
