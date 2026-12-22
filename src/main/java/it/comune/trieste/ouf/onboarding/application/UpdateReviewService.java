package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.UpdateNoticeService.*;
import static it.comune.trieste.ouf.onboarding.application.UpdateProposal.*;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name="UPDATE_NOTICE_STORE_ENABLED",havingValue="true")
@Transactional
public class UpdateReviewService {
  private final UpdateNoticeService store;
  private final UpdateAccess access;
  private final CanonicalHash hash;
  private final ObjectMapper json;
  public UpdateReviewService(UpdateNoticeService store,UpdateAccess access,CanonicalHash hash,ObjectMapper json) {
    this.store=store;
    this.access=access;
    this.hash=hash;
    this.json=json;
  }

  public record Prepare(String noticeId,int expectedRevision,String commandKey) {}
  public record Decision(int expectedRevision,String proposalHash,String action,String commandKey,
                         Map<String,String> comments,String reason,String evidence,Instant exceptionUntil) {}

  private JsonNode command(PrincipalContext actor,String key,Object request,Supplier<Object> work) {
    String signature=hash.of(request);
    var old=store.sql("select request_hash,response from ouf_onboarding.update_command where "+SCOPE+
        " and actor=:actor and command_key=:key").param("actor",actor.subjectId()).param("key",ref(key))
        .query((r,i)->{
          current(signature.equals(r.getString(1)));
          return store.parse(r.getString(2));
        }).optional();
    if (old.isPresent()) return old.get();
    JsonNode response=json.valueToTree(work.get());
    store.sql("""
        insert into ouf_onboarding.update_command(tenant,installation,actor,command_key,request_hash,response)
        values(:tenant,:site,:actor,:key,:hash,cast(:response as jsonb))
        """).param("actor",actor.subjectId()).param("key",key).param("hash",signature)
        .param("response",response.toString()).update();
    return response;
  }

  private void valid(Notice n,int revision) {
    current(n.revision()==revision && !HISTORY.contains(n.value("severity"))
        && n.until().isAfter(store.now()) && fingerprint(n.p(),json,hash).equals(n.value("proposalHash")));
  }
  public JsonNode prepare(PrincipalContext actor,Prepare request) {
    UpdateAccess.require(access.ths);
    access.human(actor,false);
    return command(actor,request.commandKey(),request,()->{
      var n=store.get(request.noticeId());
      current(Set.of("READY_FOR_REVIEW","EXPIRED","IN_REVIEW").contains(n.state()));
      valid(n,request.expectedRevision());
      if (!"IN_REVIEW".equals(n.state())) {
        var challenge=UUID.randomUUID();
        var limit=store.now().plus(Duration.ofHours(8));
        var expiry=n.until().isBefore(limit)?n.until():limit;
        store.transition(n,"IN_REVIEW",challenge,expiry,null,actor.subjectId(),
            Map.of("challengeId",challenge,"expiresAt",expiry.toString(),"proposalHash",n.value("proposalHash")));
      }
      return store.project(store.get(n.id()));
    });
  }

  private Notice challenge(UUID id) {
    var found=store.sql("select notice_id from ouf_onboarding.update_notice where "+SCOPE+
        " and challenge=:c and is_head").param("c",id).query(String.class).optional();
    current(found.isPresent());
    var n=store.get(found.get());
    current(id.equals(n.challenge()));
    return n;
  }

  public void session(PrincipalContext actor) {
    UpdateAccess.require(access.ths && actor!=null && actor.servicePrincipalId()==null);
    access.human(actor,false);
  }

  public Map<String,Object> card(PrincipalContext actor,UUID id) {
    session(actor);
    var n=challenge(id);
    var out=new LinkedHashMap<String,Object>();
    out.put("proposal",n.p());
    out.put("state",n.state());
    out.put("dispatchEnabled",access.dispatch);
    out.put("canConfirm",access.canConfirm(actor));
    if (n.expiry()!=null) out.put("expiresAt",n.expiry().toString());
    store.sql("select proposal from ouf_onboarding.update_notice where "+SCOPE+
        " and notice_id=:id and revision<:rev order by revision desc limit 1")
        .param("id",n.id()).param("rev",n.revision()).query(String.class).optional()
        .ifPresent(value->out.put("previous",store.parse(value)));
    return out;
  }

  public JsonNode decide(PrincipalContext actor,UUID id,Decision d) {
    session(actor);
    String grant=access.human(actor,true);
    return command(actor,d.commandKey(),List.of(id,d),()->{
      var n=challenge(id);
      current("IN_REVIEW".equals(n.state()) && n.expiry().isAfter(store.now())
          && n.value("proposalHash").equals(d.proposalHash()));
      valid(n,d.expectedRevision());
      var decision=UUID.randomUUID();
      check(d.action()!=null);
      switch(d.action()) {
        case "APPROVED" -> UpdateAccess.require(access.dispatch);
        case "REJECTED" -> { }
        case "CHANGES_REQUESTED" -> {
          check(d.comments()!=null && !d.comments().isEmpty() && d.comments().size()<=32);
          d.comments().forEach((key,value)->check(n.p().has(key) && text(value)));
        }
        case "EXCEPTED" -> check(text(d.reason()) && text(d.evidence()) && d.exceptionUntil()!=null
            && d.exceptionUntil().isAfter(store.now()));
        default -> check(false);
      }
      var detail=Map.of("decisionRef",decision,"challengeId",id,"grant",grant,"decision",d);
      store.transition(n,d.action(),id,"EXCEPTED".equals(d.action())?d.exceptionUntil():null,
          decision,actor.subjectId(),detail);
      if ("APPROVED".equals(d.action())) {
        current(store.sql("""
            insert into ouf_onboarding.update_release_outbox as o
              (decision_ref,delivery_key,approver,grant_ref,tenant_id,installation_id,finding_id,finding_revision)
            select decision_ref,:key,cast(:actor as jsonb),:grant,tenant,installation,notice_id,revision
            from ouf_onboarding.update_notice where
            """+HEAD+"""
            on conflict (delivery_key) do update set decision_ref=excluded.decision_ref,
              approver=excluded.approver,grant_ref=excluded.grant_ref,last_polled=null
            where o.reserved_at is null and o.run_ref is null and o.consumed_at is null and o.receipt is null
              and (o.tenant_id,o.installation_id,o.finding_id,o.finding_revision)=
                  (excluded.tenant_id,excluded.installation_id,excluded.finding_id,excluded.finding_revision)
            """).param("id",n.id()).param("key",digest(List.of(n.id(),n.revision()),hash))
            .param("actor",json.valueToTree(actor).toString()).param("grant",grant).update()==1);
        store.transition(store.get(n.id()),"DISPATCH_PENDING",id,null,decision,actor.subjectId(),Map.of("decisionRef",decision));
      }
      return store.project(store.get(n.id()));
    });
  }
  private static boolean text(String s) { return s!=null && !s.isBlank() && s.length()<=2048; }
}
