package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.State.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice.TermContext;
import it.comune.trieste.ouf.onboarding.application.RowCsvTermCommands.Gateway;
import it.comune.trieste.ouf.onboarding.application.RowCsvTermCommands.Refusal;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},
    havingValue="true")
public final class RowCsvTermPlans {
  private final RowCsvPractice csv;
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final String namespace,owner,authority;

  RowCsvTermPlans(RowCsvPractice csv,JdbcClient db,TransactionTemplate tx,
      @Value("${ouf.onboarding.csv-terms.namespace:}") String namespace,
      @Value("${ouf.onboarding.csv-terms.owner-ref:}") String owner,
      @Value("${ouf.onboarding.csv-terms.authority-ref:}") String authority) {
    this.csv=csv;
    this.db=db;
    this.tx=tx;
    this.namespace=namespace;
    this.owner=owner;
    this.authority=authority;
  }

  private boolean allowed(PrincipalContext actor,String capability) {
    String op=Set.of("search","proposal.read","review").contains(capability)?"READ":"COMMAND";
    return csv.termPermission(actor,capability,op);
  }

  private record Rights(boolean search,boolean propose,boolean review,boolean publish,boolean reject) {}
  private Rights rights(PrincipalContext actor) {
    boolean review=allowed(actor,"review");
    boolean propose=!namespace.isBlank() && !owner.isBlank() && !authority.isBlank() && allowed(actor,"propose")
        && allowed(actor,"review.prepare") && allowed(actor,"approval.request") && allowed(actor,"proposal.read");
    return new Rights(review && allowed(actor,"search"),propose,review,review && allowed(actor,"approve")
        && allowed(actor,"publish"),review && allowed(actor,"reject"));
  }

  private static void permit(boolean ok) { if(!ok) throw new SecurityException(); }

  private ObjectNode latest(UUID practice) {
    return latest(db,practice);
  }

  static ObjectNode latest(JdbcClient db,UUID practice) {
    return db.sql("""
        select document::text,version from ouf_onboarding.csv_term_plan
        where practice_id=:p order by version desc limit 1
        """).param("p",practice).query((r,i)->parse(r.getString(1).getBytes(java.nio.charset.StandardCharsets.UTF_8))
            .put("version",r.getLong(2))).optional().orElseGet(()->empty().put("version",0L));
  }

  private static boolean ended(ObjectNode p) { return state(p)==CANCELLED || state(p)==DONE; }
  private static boolean leased(ObjectNode p) {
    return p.has("busyUntil") && Instant.now().isBefore(Instant.parse(p.get("busyUntil").asText()));
  }

  private static boolean unresolved(ObjectNode p) {
    return state(p)==PUBLISHING && p.has("sent") && !p.has("decisionProof");
  }

  private static boolean sameContent(ObjectNode p,TermContext c) {
    return c.editable() && c.binding().equals(p.path("binding").asText())
        && c.revision()==p.path("originRevision").asInt() && c.basis().equals(p.path("originBasisHash").asText());
  }

  private static boolean bound(ObjectNode p,TermContext c) {
    return sameContent(p,c) && c.version()==p.path("practiceVersion").asInt()
        && c.challenge().toString().equals(p.path("challenge").asText());
  }

  // Also project renewals that predate automatic plan transfer. GET never writes.
  static boolean reopen(JdbcClient db,ObjectNode p,TermContext c) {
    if(ended(p) || p.has("meaningTargets") || !sameContent(p,c) || c.version()<=p.path("practiceVersion").asInt()
        || !CsvReviewRenewal.continues(db,c,UUID.fromString(p.required("challenge").asText()),p.get("practiceVersion").asInt())) return false;
    bind(p,c);
    if(state(p)==PUBLISHING && !p.has("sent")) {
      p.remove(List.of("choice","decision"));
      p.put("reconfirm",true);
      move(p,READY);
    }
    return true;
  }

  static void matches(ObjectNode p,TermContext c) {
    require(bound(p,c),CONTEXT);
  }

  static void bind(ObjectNode p,TermContext c) {
    p.put("binding",c.binding()).put("practiceVersion",c.version()).put("originRevision",c.revision())
        .put("originBasisHash",c.basis()).put("challenge",c.challenge().toString());
  }

  // The decision and the plan share the caller's practice lock and commit together.
  UUID discovery(PrincipalContext actor,TermContext c,int ordinal,ObjectNode verified) {
    var prior=latest(c.practice());
    if(prior.path("version").asLong()!=0 && !ended(prior))
      throw SourceApiConversation.conflict("DISCOVERY_SELECTION_CONFLICT");
    if(verified.hasNonNull("published")) permit(rights(actor).search());
    else permit(adoptionRights(actor,verified.required("analysisId").textValue()));
    var plan=CsvDiscoveryTargetBridge.plan(c,ordinal,verified);
    plan.set("version",prior.required("version"));
    persist(db,c.practice(),plan,true);
    return UUID.fromString(plan.required("targetRequestId").textValue());
  }

  private boolean adoptionRights(PrincipalContext actor,String analysis) {
    return csv.adoptionPermission(actor,analysis) && allowed(actor,"review.prepare")
        && allowed(actor,"approval.request") && allowed(actor,"proposal.read") && allowed(actor,"review");
  }

  // The practice lock orders insert vs replace. No HTTP or file scan inside this transaction.
  private void save(PrincipalContext actor,TermContext context,ObjectNode p,Runnable enqueue) {
    long v=p.get("version").asLong();
    tx.executeWithoutResult(status->{
      var current=csv.termContext(actor,context.challenge(),true);
      var old=latest(context.practice());
      reopen(db,old,current);
      // A sent decision can be observed independently of the CSV card. Never enqueue on this path.
      if(unresolved(old) && enqueue==null) {
        permit(allowed(actor,"review"));
        require(old.path("challenge").equals(p.path("challenge")),CHANGED);
        if(!bound(old,current) && !unresolved(p)) {
          if(!ended(p)) move(p,CANCELLED);
          p.put("detached",true);
          if(!p.has("conflictingCard")) p.remove("correction");
        }
      } else if(!ended(p) || p.has("decisionProof") && !p.has("detached")) matches(p,current);
      require(v==old.get("version").asLong(),CHANGED);
      persist(db,context.practice(),p,v==0 || ended(old));
      if(enqueue!=null) enqueue.run();
    });
    p.put("version",v+1);
  }

  static void persist(JdbcClient db,UUID practice,ObjectNode p,boolean insert) {
    long v=p.required("version").asLong();
    var sql=insert?"""
        insert into ouf_onboarding.csv_term_plan(practice_id,plan_id,challenge_id,version,state,reason,retry_at,document)
        values(:p,:id,:c,:v+1,:s,:reason,:due,cast(:doc as jsonb))
        """:"""
        update ouf_onboarding.csv_term_plan set version=version+1,challenge_id=:c,state=:s,reason=:reason,retry_at=:due,document=cast(:doc as jsonb)
        where practice_id=:p and plan_id=:id and version=:v
        """;
    require(db.sql(sql).param("p",practice).param("id",UUID.fromString(p.get("planId").asText()))
        .param("c",UUID.fromString(p.required("challenge").asText())).param("v",v).param("s",state(p).name())
        .param("reason",p.path("reason").textValue(),java.sql.Types.VARCHAR)
        .param("due",p.has("retryAt")?OffsetDateTime.parse(p.get("retryAt").asText()):null,java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
        .param("doc",canonical(p)).update()==1,CHANGED);
  }

  private static ObjectNode view(ObjectNode p,Rights r) {
    var out=p.deepCopy().retain("planId","version","state","reason","attempt","retryAt","expiresAt","hash",
        "replacementChallengeId","detached","targetStop","choice","alertOpen","busyUntil","reconfirm","correction","pendingDuplicate","publishedDuplicates");
    if(p.at("/problem/fittingItemCount").isInt()) out.set("fittingItemCount",p.at("/problem/fittingItemCount"));
    if(!leased(p) && p.has("reason") && !p.has("meaningTargets") && (state(p)==REFRESHING
        || state(p)==PUBLISHING && !p.has("sent"))) out.put("canDetach",true);
    if(unresolved(p)) out.put("reconciling",true);
    if(p.has("meaningTargets") && !ended(p)) out.put("awaitingCsv",true);
    if(p.has("decisionProof") && "APPROVED".equals(p.path("choice").asText())) out.put("published",true);
    if(p.has("conflictingCard")) {
      out.remove("choice");
      out.put("correction","CSV_TERM_DECISION_CONFLICT");
    }
    if(p.has("challenge")) out.set("originalChallenge",p.get("challenge"));
    if((!ended(p) || p.has("correction") && !p.has("detached")) && p.has("columns")) out.set("columns",p.get("columns"));
    if(!ended(p) && p.at("/items/0/adopt").isObject()) {
      var item=p.at("/items/0");
      var proof=item.get("discovery");
      var draft=item.get("create");
      var col=out.putArray("columns").addObject().put("ordinal",item.get("ordinal").intValue())
          .put("label",draft.at("/labels/it").asText(proof.get("label").textValue()))
          .put("description",draft.at("/definition/description/it").asText(proof.get("definition").textValue()));
      var datatype=draft.at("/definition/datatype");
      if(datatype.isTextual()) col.set("datatype",datatype);
      var unit=draft.at("/definition/unit/label");
      if(unit.isTextual()) col.putObject("unit").set("label",unit);
    }
    int completed=0;
    for(var item:p.get("items")) if(item.has("added")) completed++;
    return out.put("contract",CONTRACT).put("itemCount",p.get("items").size()).put("completedCount",completed)
        .put("canEdit",state(p)==EDITING || ended(p)).put("canPropose",r.propose()).put("canSearch",r.search())
        .put("canPublish",r.publish()).put("canReject",r.reject()).put("canReview",r.review())
        .put("canDecide",state(p)==READY && !p.has("reason") && (r.publish() || r.reject()));
  }

  private static void column(TermContext c,int ordinal) {
    require(ordinal>=0 && "VALUE".equals(c.columns().path(ordinal).path("use").asText()),INVALID);
  }

  static JsonNode search(Gateway g,String domain,String query) {
    var found=g.search(text(JSON.valueToTree(query),256),domain);
    var hits=found.isArray()?found:found.path("items");
    require(hits.isArray() && hits.size()<=Gateway.SEARCH_LIMIT,INVALID);
    var result=JSON.createObjectNode().put("mayBeIncomplete",hits.size()==Gateway.SEARCH_LIMIT);
    var results=result.putArray("items");
    var ids=new LinkedHashSet<String>();
    for(var hit:hits) {
      var revision=hit.has("revision_id")?hit.get("revision_id"):hit.path("revisionId");
      require(!hit.has("revisionId") || revision.equals(hit.get("revisionId")),INVALID);
      ids.add(uuid(revision));
    }
    if(ids.isEmpty()) return result;
    var page=g.published(List.copyOf(ids));
    require(page.path("missing").isArray() && page.get("missing").isEmpty() && page.path("terms").size()==ids.size(),INVALID);
    for(var term:page.get("terms")) {
      require(ids.remove(uuid(term.path("revisionId"))),INVALID);
      if(!"ACTIVE".equals(term.path("status").asText()) || !"PROPERTY".equals(term.path("artifactType").asText())) continue;
      var row=results.addObject().put("revisionId",term.get("revisionId").asText())
          .put("label",text(term.at("/label/it"),90)).put("description",term.at("/description/it").asText(""));
      for(String key:List.of("datatype","vocabularyRef")) if(term.path(key).isTextual()) row.set(key,term.get(key));
      if(term.at("/unit/label").isTextual()) row.putObject("unit").set("label",term.at("/unit/label"));
    }
    return result;
  }

  static ObjectNode reuse(ObjectNode input,TermContext c) {
    fields(input,"contract","requestId","expectedVersion","ordinal","revisionId","refresh");
    require(input.path("ordinal").isInt() && input.path("refresh").isBoolean() && input.get("refresh").booleanValue(),INVALID);
    int ordinal=input.get("ordinal").intValue();
    column(c,ordinal);
    var revision=uuid(input.path("revisionId"));
    // Persist the selected revision before the first remote read, including for reuse.
    var p=empty();
    p.withArray("items").addObject().put("ordinal",ordinal).put("revisionId",revision);
    bind(p,c);
    move(p,REFRESHING);
    return p;
  }

  public ObjectNode handle(PrincipalContext actor,UUID challenge,String action,byte[] bytes,Gateway gateway) {
    try { return execute(actor,challenge,action,bytes,gateway); }
    catch(IllegalArgumentException conflict) {
      // The other window may have won the CAS after both read the same initial version.
      if(bytes==null || !CHANGED.equals(conflict.getMessage())) throw conflict;
      var body=parse(bytes);
      var current=latest(csv.termContext(actor,challenge,false).practice());
      if(!body.path("requestId").equals(current.path("lastRequest"))) throw conflict;
      require(hash(JSON.createArrayNode().add(action).add(body)).equals(current.path("lastDigest").asText()),
          "IDEMPOTENCY_KEY_REUSE");
      return view(current,rights(actor));
    }
  }

  private ObjectNode execute(PrincipalContext actor,UUID challenge,String action,byte[] bytes,Gateway gateway) {
    var c=csv.termContext(actor,challenge,false);
    var p=latest(c.practice());
    reopen(db,p,c);
    var r=rights(actor);
    if(!ended(p) && p.at("/items/0/adopt").isObject())
      r=new Rights(r.search(),adoptionRights(actor,p.at("/items/0/adopt/Arguments/analysisId").textValue()),r.review(),r.publish(),r.reject());
    // Older journals may have no due time after reaching the former cutoff.
    if("RETRY_EXHAUSTED".equals(p.path("reason").asText()))
      p.put("reason","WAITING").put("retryAt",Instant.EPOCH.toString());
    if("get".equals(action)) {
      if(slow(p,Instant.now()) && "WAITING".equals(p.path("reason").asText())) p.put("alertOpen",true);
      if(ended(p) && !challenge.toString().equals(p.path("challenge").asText()))
        p.remove(List.of("correction","pendingDuplicate","publishedDuplicates"));
      if(!ended(p) && !unresolved(p) && p.has("binding") && !p.has("meaningTargets")) {
        try { matches(p,c); }
        catch(IllegalArgumentException changed) { p.put("reason",CONTEXT); }
      }
      return view(p,r);
    }
    var body=parse(bytes);
    envelope(body);
    var request=body.get("requestId").asText();
    var digest=hash(JSON.createArrayNode().add(action).add(body));
    if(request.equals(p.path("lastRequest").textValue())) {
      require(digest.equals(p.path("lastDigest").textValue()),"IDEMPOTENCY_KEY_REUSE");
      return view(p,r);
    }
    long expected=body.get("expectedVersion").longValue();
    require(expected==p.get("version").asLong() && !leased(p),CHANGED);
    if("save".equals(action) && body.has("query")) {
      fields(body,"contract","requestId","expectedVersion","query");
      permit(r.search() && c.editable());
      var found=search(gateway,c.domain(),text(body.get("query"),256));
      require(c.equals(csv.termContext(actor,challenge,false)),CONTEXT);
      return view(p,r).set("results",found);
    }
    if("save".equals(action)) {
      require(c.editable() && (state(p)==EDITING || ended(p)),CHANGED);
      ObjectNode fresh;
      if(body.has("revisionId")) {
        permit(r.search());
        require(!p.has("columns") || ended(p),CHANGED);
        fresh=reuse(body,c);
      } else {
        permit(r.propose());
        fresh=prepare(body,c.columns().size(),c.domain(),namespace,owner,authority,
            ordinal->csv.values(actor,challenge,c.practice(),ordinal).at("/columns/0"));
        for(var col:body.get("columns")) column(c,col.get("ordinal").intValue());
      }
      if(!ended(p) && expected>0) {
        matches(p,c);
        fresh.set("planId",p.get("planId"));
      }
      p=fresh.put("version",expected);
      bind(p,c);
    } else {
      require(!ended(p) && p.has("binding") && !p.has("meaningTargets"),CHANGED);
      if("advance".equals(action)) {
        fields(body,"contract","requestId","expectedVersion","start","cancel","confirmRetry");
        if(body.has("confirmRetry")) require(body.size()==4 && body.path("confirmRetry").isBoolean()
            && body.get("confirmRetry").booleanValue() && "CONFIRM_RETRY".equals(p.path("reason").textValue()),INVALID);
        require(!body.has("cancel") || !body.has("start") && body.get("cancel").isBoolean() && body.get("cancel").booleanValue(),INVALID);
      }
      if("advance".equals(action) && body.path("cancel").isBoolean() && body.get("cancel").booleanValue()) {
        // Never abandon a decision with an unknown outcome or a queued CSV refresh.
        require(!p.has("sent") || p.has("decisionProof"),CHANGED);
        require((state(p)!=PUBLISHING && state(p)!=REFRESHING) || p.has("reason") || !c.editable()
            || !c.binding().equals(p.path("binding").asText())
            || !challenge.toString().equals(p.path("challenge").asText()),CHANGED);
        if(p.has("decisionProof")) p.put("detached",true);
        move(p,CANCELLED);
      } else {
        if(unresolved(p)) {
          require("advance".equals(action) && body.size()==3,CHANGED);
          permit(r.review());
          if(p.has("retryAt") && Instant.now().isBefore(Instant.parse(p.get("retryAt").asText()))) return view(p,r);
          return run(actor,c,p,r,gateway,request,digest,false);
        }
        matches(p,c);
        for(var item:p.get("items")) if(p.has("columns")) {
          var create=item.get("create");
          require(namespace.equals(create.path("namespace").asText()) && owner.equals(create.path("ownerRef").asText())
              && authority.equals(create.path("authorityRef").asText()),CONTEXT);
        }
        if("decision".equals(action)) {
          permit("APPROVED".equals(body.path("decision").asText())?r.publish():r.reject());
          require(!p.has("reason"),CHANGED);
          RowCsvTermCommands.decide(p,body);
        } else if(state(p)==EDITING) {
          permit(r.propose());
          require(body.path("start").isBoolean() && body.get("start").booleanValue(),INVALID);
          move(p,PREPARING);
        } else {
          require(!body.has("start"),CHANGED);
          if(state(p)==READY) {
            require(!Instant.now().isBefore(Instant.parse(p.required("expiresAt").asText())),CHANGED);
            permit(r.propose() && r.review());
            RowCsvTermCommands.renew(p);
            p.put("lastRequest",request).put("lastDigest",digest);
            save(actor,c,p,null);
            return view(p,r);
          }
          if(body.has("confirmRetry")) {
            permit(r.propose() && state(p)==PREPARING && p.has("pending"));
            p.remove("reason");
          }
          if(p.has("reason") && !Set.of("WAITING","LOGIN_REQUIRED","REVIEW_REQUIRED").contains(p.get("reason").asText())) return view(p,r);
          if(p.has("retryAt") && Instant.now().isBefore(Instant.parse(p.get("retryAt").asText()))) return view(p,r);
          return run(actor,c,p,r,gateway,request,digest,body.has("confirmRetry"));
        }
      }
    }
    p.put("lastRequest",request).put("lastDigest",digest);
    save(actor,c,p,null);
    return view(p,r);
  }

  private static void refused(ObjectNode p,String reason) {
    if(state(p)==PREPARING && Set.of(INVALID,INCOMPLETE,LIMIT,"CSV_TERM_DUPLICATE").contains(reason)) {
      move(p,CANCELLED);
      p.put("correction",reason);
    } else p.put("reason",reason);
  }

  private ObjectNode run(PrincipalContext actor,TermContext c,ObjectNode p,Rights r,Gateway gateway,String request,String digest,boolean confirmRetry) {
    boolean permitted=switch(state(p)) {
      case PREPARING -> r.propose() && (!p.has("submitted") || r.review());
      case PUBLISHING -> unresolved(p)?r.review():"APPROVED".equals(p.path("choice").asText())?r.publish():r.reject();
      case REFRESHING -> p.has("decisionProof")?r.review():r.search();
      default -> false;
    };
    p.put("lastRequest",request).put("lastDigest",digest);
    if(!permitted) {
      clearWait(p);
      p.put("reason",state(p)==PREPARING && r.propose()?"REVIEW_REQUIRED":"REVOKED");
      save(actor,c,p,null);
      return view(p,r);
    }
    var now=Instant.now();
    beginAttempt(p,now);
    p.put("busyUntil",now.plusSeconds(120).toString());
    save(actor,c,p,null);
    Runnable enqueue=null;
    try {
      if(confirmRetry) p.put("confirmedRetry",true);
      if(!p.has("verifiedTargets")) RowCsvTermCommands.step(p,gateway,checkpoint->{
        require(leased(checkpoint),CHANGED);
        save(actor,c,checkpoint,null);
      });
      if(p.has("meaningTargets")) {
        p.set("verifiedTargets",p.remove("meaningTargets"));
        save(actor,c,p,null);
      }
      if(p.has("verifiedTargets")) {
        ObjectNode targets=p.required("verifiedTargets").deepCopy();
        enqueue=Objects.requireNonNull(csv.requestTargets(actor,c,targets));
        p.set("meaningTargets",targets);
        p.remove("verifiedTargets");
      }
      if(!p.has("repair")) clearWait(p);
      else p.remove(List.of("retryAt","reason"));
    } catch(Refusal f) {
      try {
        RowCsvTermCommands.reconcile(p,f);
        if(f.delay!=null) pause(p,Instant.now(),f.delay);
        else refused(p,f.reason);
      } catch(IllegalArgumentException invalid) {
        p.put("reason",RowCsvTermCommands.INTEGRITY);
      }
    } catch(SecurityException revoked) {
      p.put("reason","REVOKED");
    } catch(RuntimeException failure) {
      if(CHANGED.equals(failure.getMessage())) throw failure;
      var delay=RowCsvPractice.dependencyDelay(failure);
      if(delay!=null) pause(p,Instant.now(),delay);
      else {
        String code=Objects.toString(failure.getMessage(),"");
        if("SEMANTIC_ID_CONFLICT".equals(code)) code="CSV_TERM_DUPLICATE";
        refused(p,Set.of(INVALID,LIMIT,CONTEXT,INCOMPLETE,"CSV_TERM_DUPLICATE").contains(code)?
            code:RowCsvTermCommands.INTEGRITY);
      }
    }
    if(!leased(p)) throw new IllegalArgumentException(CHANGED);
    p.remove(List.of("busyUntil","confirmedRetry"));
    if(p.has("reason") && !"WAITING".equals(p.path("reason").asText())) p.remove("alertOpen");
    if(enqueue==null) p.remove("meaningTargets");
    try { save(actor,c,p,enqueue); }
    catch(RowDelivery.Transient moved) {
      // Nothing was saved. The published terms are already verified: only their release is read again.
      p.set("verifiedTargets",p.remove("meaningTargets"));
      now=Instant.now();
      beginAttempt(p,now);
      pause(p,now,Duration.ofSeconds(moved.retryAfter));
      save(actor,c,p,null);
    }
    return view(p,r);
  }
}
