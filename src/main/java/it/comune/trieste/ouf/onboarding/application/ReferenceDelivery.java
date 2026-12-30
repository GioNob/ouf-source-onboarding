package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;

import org.springframework.stereotype.Component;

/** Reserve before transport. An expired lease can only lead to lookup, never a blind POST. */
@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class ReferenceDelivery {
  private final JdbcClient db;
  private final RowControlGateway gateway;
  private final CsvHumanDelegation signer;
  private final RowCsvPractice practices;

  ReferenceDelivery(JdbcClient db,RowControlGateway gateway,CsvHumanDelegation signer,RowCsvPractice practices) {
    this.db=db;
    this.gateway=gateway;
    this.signer=signer;
    this.practices=practices;
  }

  static ObjectNode proof(PrincipalContext actor) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null || actor.claims()==null)
      throw new SecurityException();
    var doc=JSON.createObjectNode().put("subject",actor.subjectId()).put("issuer",actor.issuer())
        .put("acr",actor.authenticationContextRef()).put("tenant",actor.tenantId()).put("audience",actor.audience());
    doc.set("roles",JSON.valueToTree(new TreeSet<>(actor.claims().externalRoleRefs())));
    doc.set("scopes",JSON.valueToTree(new TreeSet<>(actor.scopes())));
    return doc;
  }
  private static Set<String> strings(JsonNode array) {
    var values=new HashSet<String>();
    array.forEach(s->values.add(s.textValue()));
    return values;
  }
  static PrincipalContext principal(JsonNode doc) {
    var acr=doc.get("acr").asText();
    return new PrincipalContext(doc.get("subject").asText(),doc.get("tenant").asText(),PrincipalContext.ActorType.HUMAN,
        null,acr,doc.get("issuer").asText(),doc.get("audience").asText(),strings(doc.get("scopes")),
        new PrincipalContext.IdentityClaims(strings(doc.get("roles")),acr,Set.of(),null));
  }

  record Claim(UUID event,UUID fence,String body,String hash,int attempts,boolean lookup,Instant began) {}
  private Optional<Claim> reserve() {
    db.sql("""
        update ouf_onboarding.csv_reference_delivery set state='WAITING',due=null,fence=null,reason='REFERENCE_INSTALL_WAIT',incident_open=true
        where due is not null and (created_at<=clock_timestamp()-interval '24 hours' or attempts>=128 and due<=clock_timestamp())
        """).update();
    return db.sql("""
        with next as (
          select q.event_id,q.lookup_required from ouf_onboarding.csv_reference_delivery q
          join ouf_onboarding.csv_reference_decision d using(decision_ref)
          where q.due<=clock_timestamp() and q.attempts<128 and q.created_at>clock_timestamp()-interval '24 hours'
            and not exists(select from ouf_onboarding.csv_reference_delivery f
              join ouf_onboarding.csv_reference_decision x using(decision_ref)
              where x.tenant_id=d.tenant_id and f.fence is not null and f.due>clock_timestamp())
          order by q.due,q.event_id limit 1 for update of q skip locked
        )
        update ouf_onboarding.csv_reference_delivery q set fence=:f,attempts=attempts+1,state='WAITING',
          lookup_required=true,due=clock_timestamp()+interval '90 seconds'
        from next where next.event_id=q.event_id
        returning q.event_id,q.fence,q.body,q.body_hash,q.attempts,next.lookup_required,q.created_at
        """).param("f",UUID.randomUUID()).query((r,i)->new Claim(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
            r.getString(3),r.getString(4),r.getInt(5),r.getBoolean(6),r.getTimestamp(7).toInstant())).optional();
  }

  private CsvHuman.Reviewer authority(Claim claim,ObjectNode event) {
    var b=event.required("binding");
    var human=db.sql("""
        select d.actor,d.client_id,d.binding,d.evidence_hash,d.decision_ref,d.choice,p.subject_id,p.issuer
        from ouf_onboarding.csv_reference_delivery q join ouf_onboarding.csv_reference_decision d using(decision_ref)
        join ouf_onboarding.csv_practice p using(practice_id,tenant_id,source_id)
        join ouf_onboarding.source s on s.source_id=p.source_id and s.status<>'DISABLED' and s.owner_ref=p.subject_id
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state in ('DRAFT','ACTIVE')
        join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
        where q.event_id=:e and q.fence=:f and q.due>clock_timestamp() and q.created_at>clock_timestamp()-interval '24 hours'
          and t.revision=:v and t.phase in ('IN_REVIEW','APPROVED') and not d.needs_review
          and exists(select from ouf_onboarding.csv_review review
            join ouf_onboarding.approval_challenge challenge using(challenge_id)
            where review.practice_id=p.practice_id and review.revision=t.revision
              and challenge.configuration_hash=:config and challenge.status in ('CREATED','CONFIRMED','EXPIRED'))
          and ouf_onboarding.row_withdrawal_head(p.tenant_id,p.source_id)=0
          and not exists(select from ouf_authorization.row_iam_revocation r
            where r.tenant_id=p.tenant_id and r.source_id=p.source_id and r.closes)
          and not exists(select from ouf_onboarding.csv_reference_decision later where later.tenant_id=d.tenant_id
              and later.rule_id=d.rule_id and later.sequence_no>d.sequence_no)
        """).param("e",claim.event).param("f",claim.fence).param("config",b.get("configurationHash").asText())
        .param("v",b.get("revision").intValue()).query((r,i)->{
      var actor=principal(parseFile(r.getString(1)));
      var ref=r.getObject(5,UUID.class);
      var action="CONFIRM".equals(r.getString(6))?"INSTALL":"REVOKE";
      if(!b.equals(parseFile(r.getString(3))) || !ref.toString().equals(event.get("decisionRef").asText())
          || !actor.tenantId().equals(b.get("tenant").asText()) || !actor.subjectId().equals(r.getString(7))
          || !actor.issuer().equals(r.getString(8)) || !action.equals(event.get("action").asText())
          || !ReferenceReview.evidence(b,action,event.get("previewHash").asText(),ref).equals(r.getString(4)))
        throw new SecurityException();
      return new CsvHuman.Reviewer(actor,r.getString(2),Instant.now().plusSeconds(30));
    }).optional().orElseThrow(SecurityException::new);
    practices.referenceAuthority(human.actor(),b.get("sourceId").asText());
    return human;
  }

  static ObjectNode lookup(ObjectNode event) {
    return JSON.createObjectNode().put("tenant",event.at("/binding/tenant").asText())
        .put("sourceId",event.at("/binding/sourceId").asText()).put("eventId",event.get("eventId").asText())
        .put("bodyHash",hash(event));
  }

  static boolean accepted(ObjectNode event,ObjectNode reply,boolean lookup) {
    final String code="REFERENCE_EVENT_CONFLICT";
    require(event.get("eventId").equals(reply.get("eventId")) && hash(event).equals(reply.path("bodyHash").textValue()),code);
    var state=reply.path("state");
    if(lookup && "ABSENT".equals(reply.path("status").asText())) {
      fields(reply,"eventId","bodyHash","status","state");
      require(state.isNull(),code);
      return false;
    }
    fields(reply,"eventId","bodyHash","duplicate","applied","receiptRef","state");
    id(reply.get("receiptRef").textValue());
    require(reply.get("duplicate").isBoolean() && (!lookup || reply.get("duplicate").booleanValue()) &&
        reply.get("applied").isBoolean() && reply.get("applied").booleanValue(),code);
    fields(state,"ruleId","version","activeVersion","status","code");
    long version=event.at("/binding/expectedVersion").longValue()+1;
    require(event.at("/binding/ruleId").equals(state.get("ruleId")) && number(state.get("version"),1,MAX)==version &&
        (state.get("code").isNull() || state.get("code").asText("").matches("[A-Z][A-Z0-9_]{1,63}")),code);
    String status=state.get("status").asText("");
    require(Set.of("WAITING_TARGET","PREPARING","ACTIVE","WAITING","NEEDS_REVIEW","REVOKED","SUPERSEDED").contains(status),code);
    var active=state.get("activeVersion");
    if(!active.isNull()) number(active,1,version);
    require(!"ACTIVE".equals(status) || active.longValue()==version,code);
    require(!"REVOKE".equals(event.get("action").asText()) || active.isNull() && "REVOKED".equals(status),code);
    return true;
  }

  static boolean exhausted(int attempts,Instant began,Instant now,long delay) {
    return attempts>=128 || !now.plusSeconds(delay).isBefore(began.plusSeconds(86400));
  }

  private void deliver(Claim claim) {
    String state="WAITING",reason=null,receipt=null;
    boolean lookup=true;
    Long delay=0L;
    try {
      var event=parseFile(claim.body);
      require(claim.hash.equals(hash(event)) && claim.event.toString().equals(event.get("eventId").textValue()),"REFERENCE_EVENT_CONFLICT");
      var body=claim.lookup?lookup(event):event;
      var response=gateway.reference(event.at("/binding/tenant").asText(),event.at("/binding/sourceId").asText(),
          RowControlGateway.REFERENCES,body,claim.lookup,()->{
            if(!claim.lookup) authority(claim,event);
            return true;
          },claim.lookup?null:(bytes,client)->signer.reference(authority(claim,event),event,bytes,client,false));
      if(accepted(event,response,claim.lookup)) {
        receipt=canonical(response);
        state="DELIVERED";
        delay=null;
      } else lookup=false;
    } catch(RuntimeException failure) {
      long minimum=CsvHuman.retry(failure);
      if(minimum>0) {
        long backoff=claim.attempts<=4?RowRetry.seconds(claim.attempts-1):
            900+java.util.concurrent.ThreadLocalRandom.current().nextLong(181);
        delay=Math.max(minimum,Math.max(backoff,failure instanceof RowDelivery.Transient t?t.retryAfter:0));
        reason="REFERENCE_INSTALL_WAIT";
      } else {
        state="NEEDS_REVIEW";
        reason=failure instanceof SecurityException?"REFERENCE_AUTHORITY":"REFERENCE_EVENT_CONFLICT";
        delay=null;
      }
    }
    if(delay!=null && exhausted(claim.attempts,claim.began,Instant.now(),delay)) {
      reason="REFERENCE_INSTALL_WAIT";
      delay=null;
    }
    db.sql("""
        update ouf_onboarding.csv_reference_delivery set state=:s,reason=:r,receipt=:receipt,lookup_required=:lookup,
          fence=null,incident_open=:incident,due=clock_timestamp()+cast(:delay as bigint)*interval '1 second'
        where event_id=:e and fence=:f and due>clock_timestamp() and created_at>clock_timestamp()-interval '24 hours'
        """).param("s",state).param("r",reason).param("receipt",receipt).param("lookup",lookup).param("delay",delay)
        .param("incident",delay==null && receipt==null).param("e",claim.event).param("f",claim.fence).update();
  }

  // The scheduler admits one worker only after database startup.
  private final java.util.concurrent.atomic.AtomicBoolean warned=new java.util.concurrent.atomic.AtomicBoolean();

  void drain() {
    try {
      reserve().ifPresent(this::deliver);
      warned.set(false);
    }
    catch(RuntimeException unavailable) {
      // The persisted lease remains for reconciliation. Never let JDBC details reach scheduler logs.
      if(warned.compareAndSet(false,true))
        org.slf4j.LoggerFactory.getLogger(ReferenceDelivery.class).warn("REFERENCE_INSTALL_WAIT");
    }
  }
}
