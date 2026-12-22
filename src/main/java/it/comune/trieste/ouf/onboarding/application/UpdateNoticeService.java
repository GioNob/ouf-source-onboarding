package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.UpdateProposal.*;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name="UPDATE_NOTICE_STORE_ENABLED",havingValue="true")
@Transactional
public class UpdateNoticeService {
  private final JdbcClient db;
  final UpdateAccess access;
  final ObjectMapper json;
  final CanonicalHash hash;
  public UpdateNoticeService(JdbcClient db,UpdateAccess access,ObjectMapper json,CanonicalHash hash) {
    this.db=db;
    this.access=access;
    this.json=json;
    this.hash=hash;
  }

  record Notice(String id,int revision,JsonNode p,String state,UUID challenge,Instant expiry,UUID decision,Instant seen) {
    String value(String key) { return p.path(key).asText(); }
    Instant until() { return time(p,"candidateExpiresAt"); }
  }
  static final String SCOPE=" tenant=:tenant and installation=:site ";
  static final String HEAD=SCOPE+" and notice_id=:id and is_head ";
  JdbcClient.StatementSpec sql(String query) {
    return db.sql(query).param("tenant",access.tenant).param("site",access.installation);
  }
  Instant now() { return access.clock.instant(); }
  JsonNode parse(String text) {
    if (text==null) return null;
    try { return json.readTree(text); }
    catch (java.io.IOException ex) { throw new IllegalStateException("UPDATE_STORAGE_INVALID"); }
  }
  Notice row(ResultSet r,int i) throws SQLException {
    var expires=r.getTimestamp("expires_at");
    return new Notice(r.getString("notice_id"),r.getInt("revision"),parse(r.getString("proposal")),r.getString("state"),
        r.getObject("challenge",UUID.class),expires==null?null:expires.toInstant(),r.getObject("decision_ref",UUID.class),
        r.getTimestamp("last_seen").toInstant());
  }
  Notice get(String id) {
    var found=sql("select * from ouf_onboarding.update_notice where "+HEAD+" for update")
        .param("id",ref(id)).query(this::row).optional();
    current(found.isPresent());
    return refresh(found.get());
  }

  // Expiry is derived from the durable deadline even if the owner was offline throughout the interval.
  Notice refresh(Notice n) {
    Instant now=now();
    if (Set.of("IN_REVIEW","EXCEPTED").contains(n.state) && !now.isBefore(n.expiry)) {
      transition(n,"EXPIRED",null,null,null,"CLOCK",Map.of());
      return get(n.id);
    }
    if (Set.of("READY_FOR_REVIEW","EXPIRED","DISPATCH_PENDING").contains(n.state) && !now.isBefore(n.until())
        && (n.decision==null || !consumed(n))) {
      transition(n,"BLOCKED",null,null,n.decision,"CLOCK",Map.of("reason","CANDIDATE_EXPIRED"));
      return get(n.id);
    }
    return n;
  }
  boolean consumed(Notice n) {
    return db.sql("select consumed_at is not null from ouf_onboarding.update_release_outbox where decision_ref=:d")
        .param("d",n.decision).query(Boolean.class).optional().orElse(false);
  }

  void event(String id,int revision,String state,String actor,Object detail) {
    sql("""
        insert into ouf_onboarding.update_history(tenant,installation,notice_id,revision,state,actor,detail)
        values(:tenant,:site,:id,:rev,:state,:actor,cast(:detail as jsonb))
        """).param("id",id).param("rev",revision).param("state",state).param("actor",actor)
        .param("detail",json.valueToTree(detail).toString()).update();
  }
  void transition(Notice n,String state,UUID challenge,Instant expiry,UUID decision,String actor,Object detail) {
    boolean allowed=switch (n.state) {
      case "READY_FOR_REVIEW","EXPIRED" -> Set.of("IN_REVIEW","BLOCKED").contains(state);
      case "IN_REVIEW" -> Set.of("APPROVED","REJECTED","EXCEPTED","CHANGES_REQUESTED","EXPIRED").contains(state);
      case "EXCEPTED" -> "EXPIRED".equals(state);
      case "APPROVED" -> "DISPATCH_PENDING".equals(state);
      case "DISPATCH_PENDING" -> Set.of("RELEASE_RUNNING","BLOCKED","EXPIRED").contains(state);
      case "RELEASE_RUNNING" -> Set.of("INSTALLED","RECOVERED","RELEASE_FAILED").contains(state);
      default -> false;
    };
    current(allowed || ("SUPERSEDED".equals(state) && !("RELEASE_RUNNING".equals(n.state) && consumed(n))));
    current(sql("""
        update ouf_onboarding.update_notice set state=:state,challenge=:challenge,expires_at=:expiry,
        decision_ref=:decision,is_head=(:state <> 'SUPERSEDED') where
        """+HEAD+" and revision=:rev and state=:old")
        .param("id",n.id).param("rev",n.revision).param("old",n.state).param("state",state)
        .param("challenge",challenge).param("expiry",expiry==null?null:Timestamp.from(expiry))
        .param("decision",decision).update()==1);
    event(n.id,n.revision,state,actor,detail);
  }

  public Map<String,String> publishOnce(PrincipalContext actor,String key,JsonNode p) {
    access.service(actor,true);
    String signature=fingerprintForCommand(p);
    var old=sql("select request_hash from ouf_onboarding.update_command where "+SCOPE+
        " and actor=:actor and command_key=:key").param("actor",actor.servicePrincipalId()).param("key",key)
        .query(String.class).optional();
    var ack=Map.of("commandKey",key);
    if (old.isPresent()) current(old.get().equals(signature));
    else {
      publish(actor,p);
      sql("""
          insert into ouf_onboarding.update_command(tenant,installation,actor,command_key,request_hash,response)
          values(:tenant,:site,:actor,:key,:hash,cast(:response as jsonb))
          """).param("actor",actor.servicePrincipalId()).param("key",key).param("hash",signature)
          .param("response",json.valueToTree(ack).toString()).update();
    }
    return ack;
  }

  private String fingerprintForCommand(JsonNode p) {
    check(p.isObject());
    return hash.ofDefinition(json.convertValue(p,Map.class));
  }

  public Map<String,Object> publish(PrincipalContext actor,JsonNode p) {
    access.service(actor,true);
    UpdateAccess.require(access.tenant.equals(p.path("tenantId").textValue())
        && access.installation.equals(p.path("installationRef").textValue()));
    validate(p,now(),json,hash);
    String id=p.get("noticeId").asText(), key=p.get("dedupKey").asText(), state=p.get("state").asText();
    int rev=p.get("revision").intValue();
    var seen=Timestamp.from(time(p,"lastSeenAt"));
    // Compare at PostgreSQL precision, including rounding across a second boundary.
    record Previous(Notice notice,boolean inOrder) {}
    var previous=sql("select *,last_seen<=cast(:seen as timestamptz) as in_order from ouf_onboarding.update_notice where "+SCOPE+
        " and (notice_id=:id or dedup_key=:key) and is_head for update")
        .param("id",id).param("key",key).param("seen",seen)
        .query((r,i)->new Previous(row(r,i),r.getBoolean("in_order"))).list();
    current(previous.size()<=1);
    if (!previous.isEmpty()) {
      var head=previous.getFirst();
      var old=refresh(head.notice());
      current(old.id.equals(id) && old.value("dedupKey").equals(key)
          && old.value("componentRef").equals(p.get("componentRef").asText())
          && time(old.p,"firstSeenAt").equals(time(p,"firstSeenAt")));
      if (rev==old.revision) {
        String stamp=fingerprint(p,json,hash);
        current(stamp.equals(fingerprint(old.p,json,hash)) && (!p.has("proposalHash") || stamp.equals(p.path("proposalHash").asText())));
        if (head.inOrder() && scanChange(old,state)) {
          current(sql("""
              update ouf_onboarding.update_notice set state=:state,proposal=cast(:p as jsonb) where
              """+HEAD+" and revision=:rev and state=:old and decision_ref is null")
              .param("id",id).param("rev",rev).param("old",old.state).param("state",state)
              .param("p",p.toString()).update()==1);
          event(id,rev,state,actor.subjectId(),Map.of("scanRunRef",p.get("scanRunRef")));
        }
        sql("update ouf_onboarding.update_notice set last_seen=greatest(last_seen,:seen) where "+HEAD)
            .param("seen",seen).param("id",id).update();
        return summary(get(id));
      }
      current(rev>old.revision && !(old.state.equals("RELEASE_RUNNING") && consumed(old))
          && head.inOrder());
      transition(old,"SUPERSEDED",null,null,old.decision,actor.subjectId(),Map.of("replacement",rev));
    }
    var deadline=due(p);
    sql("""
        insert into ouf_onboarding.update_notice(tenant,installation,notice_id,dedup_key,revision,proposal,state,last_seen,due_at)
        values(:tenant,:site,:id,:key,:rev,cast(:p as jsonb),:state,:seen,:due)
        """).param("id",id).param("key",key).param("rev",rev).param("p",p.toString()).param("state",state)
        .param("seen",seen).param("due",deadline==null?null:Timestamp.from(deadline)).update();
    event(id,rev,state,actor.subjectId(),Map.of("scanRunRef",p.get("scanRunRef")));
    return summary(get(id));
  }

  static boolean scanChange(Notice old,String state) {
    return old.decision==null && old.challenge==null && SCAN_STATES.contains(old.state)
        && old.state.equals(old.value("state")) && SCAN_STATES.contains(state) && !state.equals(old.state);
  }

  private Map<String,Object> summary(Notice n) {
    var out=new LinkedHashMap<String,Object>();
    for (String k:List.of("noticeId","revision","componentRef","title","severity","type","firstSeenAt"))
      out.put(k,n.p.get(k));
    out.put("state",n.state);
    out.put("lastSeenAt",n.seen.toString());
    if (due(n.p)!=null) out.put("dueAt",due(n.p).toString());
    return out;
  }

  public Map<String,Object> list(PrincipalContext actor,int limit,String cursor) {
    access.human(actor,false);
    check(limit>=1 && limit<=20 && cursor.matches("[0-9]{1,8}"));
    int offset=Integer.parseInt(cursor);
    var rows=sql("select * from ouf_onboarding.update_notice where "+SCOPE+"""
         and is_head and proposal->>'severity' in ('HIGH','CRITICAL','MEDIUM')
         and state <> 'INSTALLED' and (state <> 'EXCEPTED' or expires_at<=:now)
         order by case proposal->>'severity' when 'CRITICAL' then 0 when 'HIGH' then 1 else 2 end,
         due_at, (proposal->>'firstSeenAt')::timestamptz, notice_id limit :limit offset :offset
        """).param("now",Timestamp.from(now())).param("limit",limit+1).param("offset",offset).query(this::row).list();
    var notices=rows.stream().limit(limit).map(this::refresh).map(this::summary).toList();
    var out=new LinkedHashMap<String,Object>();
    out.put("notices",notices);
    out.put("partial",false);
    out.put("hasMore",rows.size()>limit);
    if (rows.size()>limit) out.put("nextCursor",String.valueOf(offset+limit));
    var next=SourceApiNext.step(notices.isEmpty()?"DONE":"CALL_TOOL","UPDATE_LIST",
        notices.isEmpty()?"Nessun avviso disponibile.":"Consulta i dettagli dell’avviso.");
    if (!notices.isEmpty()) {
      next.put("tool","ouf.operations.updates.read");
      next.put("arguments",Map.of("noticeId",notices.getFirst().get("noticeId")));
    } else next.put("outcome","SUCCEEDED");
    out.put("next",next);
    return out;
  }

  public Map<String,Object> read(PrincipalContext actor,String id) {
    access.human(actor,false);
    return project(get(id));
  }

  Map<String,Object> project(Notice n) {
    var out=summary(n);
    for (String k:List.of("reason","currentVersion","targetVersion","severityReason","affectedDependencies",
        "advisoryRefs","expectedImpact","serviceInterruption","compatibility","migrationSummary","recoveryStrategy",
        "candidateExpiresAt","incidentRef","riskRef","pullRequest","ciRunRef"))
      if (n.p.hasNonNull(k)) out.put(k,n.p.get(k));
    if (n.decision!=null) {
      out.put("decisionRef",n.decision.toString());
      if (n.state.equals("EXCEPTED")) {
        out.put("exceptionRef",n.decision.toString());
        out.put("exceptionUntil",n.expiry.toString());
      }
      sql("select detail->'decision'->'comments' from ouf_onboarding.update_history where "+SCOPE+
          " and notice_id=:id and revision=:rev and state='CHANGES_REQUESTED'")
          .param("id",n.id).param("rev",n.revision).query(String.class).optional()
          .ifPresent(value->out.put("comments",parse(value)));
      db.sql("select run_ref,plan_hash,receipt from ouf_onboarding.update_release_outbox where decision_ref=:d")
          .param("d",n.decision).query((r,i)->{
            if (r.getString(1)!=null) {
              out.put("releaseRunRef",r.getString(1));
              out.put("releasePlanHash",r.getString(2));
            }
            var receipt=parse(r.getString(3));
            if (receipt!=null && receipt.hasNonNull("receiptRef")) out.put("receiptRef",receipt.get("receiptRef"));
            return true;
          }).optional();
    }
    String action=switch(n.state) {
      case "READY_FOR_REVIEW","EXPIRED" -> access.ths && !HISTORY.contains(n.value("severity"))?"CALL_TOOL":"BLOCKED";
      case "IN_REVIEW" -> access.ths?"WAIT_FOR_HUMAN":"BLOCKED";
      case "DISPATCH_PENDING","RELEASE_RUNNING" -> "POLL";
      case "INSTALLED","REJECTED","EXCEPTED" -> "DONE";
      default -> "BLOCKED";
    };
    var next=SourceApiNext.step(action,"UPDATE_"+n.state,"Consulta lo stato dell’aggiornamento.");
    switch(action) {
      case "CALL_TOOL" -> {
        next.put("tool","ouf.operations.updates.review.prepare");
        next.put("arguments",Map.of("noticeId",n.id,"expectedRevision",n.revision,"commandKey",UUID.randomUUID().toString()));
      }
      case "POLL","WAIT_FOR_HUMAN" -> {
        next.put("tool","ouf.operations.updates.read");
        next.put("arguments",Map.of("noticeId",n.id));
        next.put("pollAfterSeconds",15);
        if (n.state.equals("IN_REVIEW")) {
          out.put("challengeId",n.challenge.toString());
          out.put("reviewUrl","/trusted-human/updates/?challenge="+n.challenge);
          out.put("expiresAt",n.expiry.toString());
          next.put("reviewUrl",out.get("reviewUrl"));
          next.put("deadline",out.get("expiresAt"));
          next.put("decision","REVIEW_UPDATE");
        } else {
          next.put("terminalStates",List.of("INSTALLED","RECOVERED","RELEASE_FAILED","BLOCKED","SUPERSEDED","EXPIRED"));
          next.put("deadline",n.until().toString());
        }
      }
      case "DONE" -> next.put("outcome",n.state.equals("INSTALLED")?"SUCCEEDED":"CANCELLED");
      default -> next=SourceApiNext.blocked("UPDATE_"+n.state,"OPERATOR",List.of(),
          "Il responsabile deve riesaminare la proposta e le eventuali segnalazioni.");
    }
    out.put("next",next);
    return out;
  }
}
