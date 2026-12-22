package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.UpdateNoticeService.*;
import static it.comune.trieste.ouf.onboarding.application.UpdateProposal.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Pull outbox. Only deploy dispatches, reconciles and verifies the active image. */
@Service
@Transactional
@ConditionalOnProperty(name="UPDATE_NOTICE_STORE_ENABLED",havingValue="true")
public class UpdateReleaseService {
  private final UpdateNoticeService store;
  private final UpdateAccess access;
  private final JdbcClient db;
  private final ObjectMapper json;
  private final CanonicalHash hash;
  private final boolean mandate;
  public UpdateReleaseService(UpdateNoticeService store,UpdateAccess access,JdbcClient db,ObjectMapper json,
      CanonicalHash hash,@Value("${THS_RELEASE_MANDATE_ENABLED:false}") boolean mandate) {
    this.store=store;
    this.access=access;
    this.db=db;
    this.json=json;
    this.hash=hash;
    this.mandate=mandate;
  }
  private record Entry(Notice notice,String key,PrincipalContext human,String grant,boolean reserved,
                       String run,String plan,boolean consumed,JsonNode receipt) {}
  private static final String JOIN="""
      select n.*,o.delivery_key,o.approver,o.grant_ref,o.reserved_at,o.run_ref,o.plan_hash,o.consumed_at,o.receipt
      from ouf_onboarding.update_notice n join ouf_onboarding.update_release_outbox o using(decision_ref)
      where is_head and
      """+SCOPE;
  private Entry entry(java.sql.ResultSet r,int i) throws java.sql.SQLException {
    return new Entry(store.row(r,i),r.getString("delivery_key"),
        json.convertValue(store.parse(r.getString("approver")),PrincipalContext.class),r.getString("grant_ref"),
        r.getTimestamp("reserved_at")!=null,r.getString("run_ref"),r.getString("plan_hash"),
        r.getTimestamp("consumed_at")!=null,store.parse(r.getString("receipt")));
  }
  private Entry find(JsonNode input) {
    String key=ref(input.path("key").textValue());
    var result=store.sql(JOIN+" and delivery_key=:key for update").param("key",key).query(this::entry).optional();
    current(result.isPresent());
    var e=result.get();
    current((!input.has("proposalHash") || e.notice.value("proposalHash").equals(input.path("proposalHash").textValue()))
        && fingerprint(e.notice.p(),json,hash).equals(e.notice.value("proposalHash")));
    return e;
  }
  private void authorize(Entry e) {
    UpdateAccess.require(access.dispatch && access.ths && !e.consumed);
    current(e.notice.until().isAfter(store.now()));
    access.human(e.human,false);
    UpdateAccess.require(access.human(e.human,true).equals(e.grant));
  }
  private ObjectNode envelope(Entry e,boolean includeDecision) {
    var n=e.notice;
    ObjectNode notice=n.p().deepCopy();
    notice.put("state",n.state()).put("decisionRef",n.decision().toString()).put("lastSeenAt",n.seen().toString());
    if (e.run!=null) notice.put("releaseRunRef",e.run);
    var result=json.createObjectNode();
    result.set("notice",notice);
    result.put("delivery",e.run!=null?"RUNNING":e.reserved?"RESERVED":"PENDING");
    if (!includeDecision) return result;
    var decision=result.putObject("decision");
    decision.put("action","CONFIRM_INSTALLATION").put("revoked",false).put("expiresAt",n.until().toString());
    for (String k:List.of("decisionRef","noticeId","revision","proposalHash")) decision.set(k,notice.get(k));
    decision.set("actor",json.valueToTree(Map.of("kind","HUMAN","verified",true,"subjectRef",e.human.subjectId(),
        "tenantId",access.tenant,"issuer",e.human.issuer(),"channel","THS","externalRoleRefs",List.of(access.confirmer),
        "scopes",List.of(UpdateAccess.CONFIRM),"activeGrants",List.of(UpdateAccess.CONFIRM))));
    return result;
  }

  public List<ObjectNode> outbox(PrincipalContext actor) {
    access.service(actor,false);
    var entries=store.sql(JOIN+"""
        and state in ('DISPATCH_PENDING','RELEASE_RUNNING')
        order by last_polled nulls first, created_at, delivery_key limit 32
        """).query(this::entry).list();
    var items=new ArrayList<ObjectNode>();
    for (var e:entries) {
      // Rotate a bounded batch. Losing the response only defers the next observation.
      db.sql("update ouf_onboarding.update_release_outbox set last_polled=:now where decision_ref=:d")
          .param("now",Timestamp.from(store.now())).param("d",e.notice.decision()).update();
      if (!e.reserved) {
        if (!access.dispatch || !access.ths || !"DISPATCH_PENDING".equals(store.refresh(e.notice).state())) continue;
        try { authorize(e); }
        catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure revoked) {
          // Detach only unreserved deliveries. A new HUMAN decision reuses the same delivery budget.
          store.transition(e.notice,"EXPIRED",null,null,null,actor.subjectId(),
              Map.of("reason","UPDATE_AUTHORITY_CHANGED","decisionRef",e.notice.decision()));
          continue;
        }
      }
      items.add(envelope(e,!e.reserved));
    }
    return items;
  }

  public Object execute(PrincipalContext actor,String operation,JsonNode input) {
    access.service(actor,false);
    var e=find(input);
    var n=e.notice;
    if (!"authorize".equals(operation)) current(n.value("proposalHash").equals(input.path("proposalHash").textValue()));
    var run=input.path("releaseRunRef").asText();
    String subject=actor.subjectId();
    if ("reserve".equals(operation)) {
      if (e.reserved) return Map.of("reserved",false);
      current(n.state().equals("DISPATCH_PENDING"));
      authorize(e);
      current(db.sql("""
          update ouf_onboarding.update_release_outbox set reserved_at=:now,
            first_reserved=coalesce(first_reserved,:now), attempts=attempts+1,
            reconcile_after=cast(:now as timestamptz)+interval '5 minutes'*(1+random()*0.2)
          where decision_ref=:d and reserved_at is null and attempts<2
            and (first_reserved is null or :now<first_reserved+interval '24 hours')
          """).param("now",Timestamp.from(store.now())).param("d",n.decision()).update()==1);
      store.event(n.id(),n.revision(),n.state(),subject,Map.of("delivery","RESERVED"));
      return Map.of("reserved",true);
    }
    if ("unobserved".equals(operation)) {
      // Only deploy can assert a complete negative GitHub lookup. A timeout alone never re-arms a claim.
      current(e.run==null && n.state().equals("DISPATCH_PENDING"));
      if (!e.reserved) return Map.of("reserved",false);
      var action=db.sql("""
          select case when :now<reconcile_after then 'WAIT'
            when attempts>=2 or :now>=first_reserved+interval '24 hours' then 'EXHAUSTED'
            else 'RECONCILED' end from ouf_onboarding.update_release_outbox where decision_ref=:d
          """).param("now",Timestamp.from(store.now())).param("d",n.decision()).query(String.class).single();
      if ("EXHAUSTED".equals(action)) {
        store.transition(n,"BLOCKED",null,null,n.decision(),subject,Map.of("reason","UPDATE_DISPATCH_EXHAUSTED"));
      } else if ("RECONCILED".equals(action)) {
        // Negative evidence closes the reservation even after revocation. Both the next
        // outbox poll and reserve recheck the HUMAN grant before any new dispatch.
        current(db.sql("""
            update ouf_onboarding.update_release_outbox set reserved_at=null
            where decision_ref=:d and attempts=1 and run_ref is null and consumed_at is null
            """).param("d",n.decision()).update()==1);
        store.event(n.id(),n.revision(),n.state(),subject,Map.of("delivery",action));
      }
      return Map.of("delivery",action);
    }
    current(e.reserved && run.matches("[1-9][0-9]{0,19}"));
    if ("run".equals(operation)) {
      if (e.run==null) {
        current(n.state().equals("DISPATCH_PENDING"));
        db.sql("update ouf_onboarding.update_release_outbox set run_ref=:run where decision_ref=:d")
            .param("run",run).param("d",n.decision()).update();
        store.transition(n,"RELEASE_RUNNING",n.challenge(),null,n.decision(),subject,Map.of("releaseRunRef",run));
      } else current(run.equals(e.run));
      if (endedBeforeApply(e.consumed,input)) {
        var running=store.get(n.id());
        if (running.state().equals("RELEASE_RUNNING"))
          store.transition(running,"RELEASE_FAILED",running.challenge(),null,n.decision(),subject,
              Map.of("reason","UPDATE_RUN_ENDED_BEFORE_APPLY","releaseRunRef",run));
      }
      return Map.of("releaseRunRef",run);
    }
    current(run.equals(e.run) && n.decision().toString().equals(input.path("decisionRef").asText(n.decision().toString())));
    String plan=input.path("releasePlanHash").asText();
    current(plan.matches("[a-f0-9]{64}") && java.util.stream.StreamSupport
        .stream(n.p().get("evidenceRefs").spliterator(),false).anyMatch(v->v.asText().equals("plan:"+plan)));
    current(n.value("deployCommit").equals(input.path("deployCommit").textValue()));
    if ("receipt".equals(operation)) return receipt(e,input,subject);
    current(n.state().equals("RELEASE_RUNNING"));
    authorize(e);
    if ("authorize".equals(operation)) {
      var result=envelope(e,true);
      if (mandate) {
        var proof=result.putObject("mandate");
        proof.put("contract","ouf.ths-release-mandate.v1").put("revoked",false).put("expiresAt",n.until().toString())
            .put("releasePlanHash",plan).set("releaseRunRef",input.get("releaseRunRef"));
        proof.putArray("phases").add("apply");
        for (String k:List.of("tenantId","installationRef","componentRef","decisionRef","proposalHash","deployCommit",
            "workflowRef","currentImageId","targetImageId")) proof.set(k,result.get("notice").get(k));
      }
      return result;
    }
    current("consume".equals(operation) && n.decision().toString().equals(input.path("decisionRef").textValue()));
    current(db.sql("""
        update ouf_onboarding.update_release_outbox set consumed_at=:now,plan_hash=:plan
        where decision_ref=:d and consumed_at is null and run_ref=:run
        """).param("now",Timestamp.from(store.now())).param("d",n.decision()).param("run",run).param("plan",plan).update()==1);
    store.event(n.id(),n.revision(),n.state(),subject,Map.of("delivery","CONSUMED","releasePlanHash",plan));
    ObjectNode response=input.deepCopy();
    return response.put("consumed",true);
  }

  static boolean endedBeforeApply(boolean consumed,JsonNode input) {
    return !consumed && "completed".equals(input.path("status").textValue());
  }

  static void validateReceipt(JsonNode input) {
    String state=input.path("state").asText();
    check(Set.of("INSTALLED","RECOVERED","RELEASE_FAILED").contains(state));
    if (!"RELEASE_FAILED".equals(state) || input.has("receiptRef"))
      check(input.path("receiptRef").isTextual() && input.get("receiptRef").asText().matches("[a-f0-9]{64}"));
    input.fieldNames().forEachRemaining(k->check(Set.of("key","releaseRunRef","releasePlanHash","deployCommit",
        "decisionRef","proposalHash","state","receiptRef","activeImageId","ready").contains(k)));
  }

  private Object receipt(Entry e,JsonNode input,String actor) {
    validateReceipt(input);
    String state=input.path("state").asText();
    var n=e.notice;
    current(n.decision().toString().equals(input.path("decisionRef").asText()));
    if (e.receipt!=null) {
      current(e.receipt.equals(input));
      return Map.of("key",e.key,"state",state);
    }
    boolean alreadyFailed="RELEASE_FAILED".equals(state) && state.equals(n.state());
    current(alreadyFailed || n.state().equals("RELEASE_RUNNING"));
    if (!"RELEASE_FAILED".equals(state)) {
      current(e.consumed && input.path("releasePlanHash").asText().equals(e.plan)
          && input.path("ready").isBoolean() && input.get("ready").booleanValue()
          && n.value(state.equals("INSTALLED")?"targetImageId":"currentImageId").equals(input.path("activeImageId").asText()));
    }
    db.sql("update ouf_onboarding.update_release_outbox set receipt=cast(:receipt as jsonb) where decision_ref=:d")
        .param("receipt",input.toString()).param("d",n.decision()).update();
    if (!alreadyFailed) store.transition(n,state,n.challenge(),null,n.decision(),actor,input);
    return Map.of("key",e.key,"state",state);
  }
}
