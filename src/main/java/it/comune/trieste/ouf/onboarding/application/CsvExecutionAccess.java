package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Resolve only metadata first. Every decision is made again under the policy and source fences. */
@Service
public class CsvExecutionAccess {
  public static final String CANDIDATE="ouf.onboarding.lot-candidate.read", RUN="ouf.onboarding.lot-run.read";
  private final JdbcClient db;
  private final AuthorizationPolicyRegistry policies;
  private final Optional<RowControlGateway> channel;
  @org.springframework.beans.factory.annotation.Autowired private RowCsvReadings readings=RowCsvReadings.none();

  CsvExecutionAccess(JdbcClient db,AuthorizationPolicyRegistry policies,Optional<RowControlGateway> channel) {
    this.db=db;
    this.policies=policies;
    this.channel=channel;
  }

  public boolean practice(String source) {
    return db.sql("select exists(select from ouf_onboarding.csv_practice where source_id=:s)")
        .param("s",source).query(Boolean.class).single();
  }

  public boolean protectedFile(String ref) {
    return db.sql("select exists(select from ouf_onboarding.csv_practice where staging_ref=:r)")
        .param("r",ref).query(Boolean.class).single();
  }

  private static void allow(boolean ok) {
    if(!ok) throw new SecurityException();
  }

  private enum Selector {
    SCOPE("x.scope_hash"), RECHECK("x.scope_hash"), RUN("x.ingestion_run_id"), FILE("p.staging_ref"),
    BUNDLE("x.facts::jsonb#>>'{scope,bundleRef}'"), PUBLICATION("x.publication_id");
    final String column;
    Selector(String column) { this.column=column; }
  }

  private record Evidence(String source,UUID publication,String phase,ObjectNode facts,RowCsvFrozen.Key text,ObjectNode candidate,
                          ObjectNode pair,String staging,ObjectNode outcome,Instant until,Instant consent,
                          JsonNode proofs,Object generation,boolean refreshing) {}

  // Every table of the query is reached by a key of the one before it, so the written order is already the good one.
  // Looking for a better one among so many tables took the database far longer than the query itself.
  private <T> T joinedAsWritten(java.util.function.Supplier<T> query) {
    String usual=db.sql("select current_setting('join_collapse_limit'),set_config('join_collapse_limit','1',true)")
        .query((r,i)->r.getString(1)).single();
    var found=query.get();
    // Only for that query. A failure ends the transaction, and this choice with it.
    db.sql("select set_config('join_collapse_limit',:usual,true)").param("usual",usual).query(String.class).single();
    return found;
  }

  private static ObjectNode document(Map<String,Object> row,String column) {
    return parse(((String)row.get(column)).getBytes(StandardCharsets.UTF_8));
  }

  private Evidence resolve(PrincipalContext actor,String capability,Selector selector,Object key,boolean published) {
    String tenant=actor.tenantId();
    String client=actor.servicePrincipalId();
    allow(actor.actorType()==PrincipalContext.ActorType.SERVICE && client!=null && !client.isBlank());
    var route=channel.orElseThrow(SecurityException::new);
    var runs=db.sql("""
        select p.source_id,p.practice_id from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
        where p.tenant_id=:t and
        """+selector.column+"=:key").param("t",tenant).param("key",key).query().listOfRows();
    allow(runs.size()==1);
    var source=(String)runs.getFirst().get("source_id");
    var permission=policies.requireExecution(actor,source,capability);
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for share")
        .param("s",source).query(String.class).optional().orElseThrow(SecurityException::new);
    String binding=route.csvProfile(tenant,source).binding();
    // Do not rely on the query planner to order row locks or upgrade a shared version lock after x.
    boolean writing=RowExchange.WRITE.equals(capability) || selector==Selector.RECHECK;
    db.sql("""
        select v.onboarding_version_id from ouf_onboarding.csv_practice p
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id
        where p.tenant_id=:t and p.practice_id=:p
        """+(writing?"for update of v":"for share of v"))
        .param("t",tenant).param("p",runs.getFirst().get("practice_id")).query(UUID.class).optional().orElseThrow(SecurityException::new);
    var query=db.sql("""
        select %s,o.artifact,o.outcome_hash,p.staging_ref,p.profile_id,a.content_hash,c.configuration_hash,d.decision_id,d.consent_until,
               pub.bundle::text live_bundle,
               (x.reissue is not null or x.proof_generation=0 and x.started_at+interval '24 hours'<=clock_timestamp()
                 or (x.facts::jsonb->>'expiresAt')::timestamptz<=clock_timestamp()
                 or (x.proofs::jsonb#>>'{items,0,expiresAt}')::timestamptz<=clock_timestamp()
                 or (x.proofs::jsonb#>>'{items,1,expiresAt}')::timestamptz<=clock_timestamp()
                 or coalesce(x.technical::jsonb->>'expiresAt',x.pair::jsonb#>>'{grant,expiresAt}')::timestamptz<=clock_timestamp()) refreshing
        from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.source s on s.source_id=p.source_id and s.status<>'DISABLED'
          and s.owner_ref=p.subject_id and ouf_onboarding.csv_source_file(p.practice_id,s.metadata)
        join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id and a.status='PROFILED'
          and a.staging_ref=p.staging_ref and a.tenant_id=p.tenant_id and a.uploaded_by=p.subject_id
          and a.content_hash=p.source_document::jsonb#>>'{observed,fileHash}'
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.source_id=p.source_id
        join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version and t.phase='APPROVED'
        join ouf_onboarding.csv_review r on r.practice_id=p.practice_id and r.challenge_id=x.challenge_id and r.revision=t.revision
        join ouf_onboarding.approval_challenge c on c.challenge_id=r.challenge_id and c.status='CONFIRMED'
        join ouf_onboarding.approval_decision d on d.challenge_id=c.challenge_id and d.decision='APPROVE'
          and d.onboarding_version_id=x.practice_id and d.target_hash=c.configuration_hash and (d.config_revision=r.review_version or exists(
              select from ouf_onboarding.csv_meaning_command m where m.practice_id=r.practice_id
                and m.challenge_id=r.challenge_id and m.revision=r.revision and m.version=d.config_revision
                and m.outcome='CONFIRMED'))
        left join ouf_onboarding.row_lot_outcome o on o.receipt_id=x.receipt_id
        left join ouf_onboarding.published_configuration pub on pub.publication_id=x.publication_id
          and pub.source_id=p.source_id and pub.onboarding_version_id=x.practice_id
          and (pub.active or ouf_onboarding.csv_preparing(pub.publication_id))
        where p.source_id=:s and p.tenant_id=:t and coalesce(x.routes_binding,:b)=:b and x.incident is null
          and (d.consent_until is null or d.consent_until>clock_timestamp())
          and (x.phase in ('PUBLISHED','INSTALLING','INSTALLED','EXECUTING','PROMOTING')
            or (x.facts::jsonb->>'expiresAt')::timestamptz>clock_timestamp()
              and (x.pair is null or coalesce(x.technical::jsonb->>'expiresAt',x.pair::jsonb#>>'{grant,expiresAt}')::timestamptz>clock_timestamp()))
          and ((not :published and v.state='DRAFT' and x.phase in ('PREFLIGHT','CHECKING'))
            or (v.state='ACTIVE' and v.configuration_hash=d.target_hash and pub.publication_id is not null and exists(
              select from ouf_onboarding.row_mapping_bundle b where b.publication_id=x.publication_id
              and b.tenant_id=:t and b.source_id=:s and b.bundle_ref=x.facts::jsonb#>>'{scope,bundleRef}'
              and b.bundle_hash=x.facts::jsonb->>'bundleHash')))
          and ouf_onboarding.row_withdrawal_head(:t,:s)=0
          -- Without its source, every withdrawal in the database would be compared, reading the facts again for each.
          and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where tenant_id=:t and source_id=:s
            and scope=x.facts::jsonb#>>'{scope,bundleRef}')
          and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s and (closes or principal=:client))
          and not exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=:s and not allowed)
          and not exists(select from ouf_onboarding.row_lot_conflict k join ouf_onboarding.row_lot_outcome o using(lot_key)
                         where o.receipt_id=x.receipt_id)
          and
        """.formatted(RowCsvFrozen.COLUMNS)+selector.column+"=:key "+(writing
             ? "for update of x for share of c,a,d" : "for share of x,c,a,d"))
        .param("s",source).param("t",tenant).param("b",binding).param("client",client)
        .param("published",published).param("key",key);
    var rows=joinedAsWritten(()->query.query().listOfRows());
    allow(rows.size()==1);
    var row=rows.getFirst();
    var frozen=RowCsvFrozen.view(db,readings,row);
    var check=frozen.document();
    var facts=document(row,"facts");
    var staging=(String)row.get("staging_ref");
    allow(source.equals(facts.at("/scope/sourceId").textValue()) && tenant.equals(facts.at("/scope/tenant").textValue())
        && hash(facts.get("scope")).equals("sha256:"+row.get("scope_hash"))
        && row.get("practice_id").toString().equals(check.at("/mapping/onboardingVersionId").textValue())
        && row.get("decision_id").toString().equals(check.at("/evidence/nativeDecision/decisionId").textValue())
        && row.get("configuration_hash").equals(check.at("/mapping/configurationHash").textValue())
        && row.get("content_hash").equals(check.at("/asset/fileHash").textValue())
        && row.get("profile_id").toString().equals(check.at("/asset/unitProfileRef/profileId").textValue())
        && (row.get("live_bundle")==null || document(row,"live_bundle").equals(check.get("publication"))));
    verifyCandidate(frozen,facts,staging);
    if(Boolean.TRUE.equals(row.get("refreshing")) &&
        !(CANDIDATE.equals(capability) && row.get("reissue")!=null && instant(facts,"expiresAt").isAfter(Instant.now())))
      throw RowCsvExecution.pending();
    ObjectNode pair=null;
    if(row.get("pair")!=null && row.get("reissue")==null) {
      pair=document(row,"pair");
      verifyPair(row,frozen,facts,pair);
    }
    String phase=(String)row.get("phase");
    ObjectNode outcome=null;
    if(pair!=null) {
      allow(RowCsvFlow.admits(phase,true,row.get("receipt_id")!=null));
      if(row.get("receipt_id")!=null) {
        outcome=document(row,"artifact");
        verifyOutcome(phase,pair,outcome,(String)row.get("outcome_hash"));
      }
    }
    var consent=(java.sql.Timestamp)row.get("consent_until");
    var until=pair==null?instant(facts,"expiresAt"):RowCsvExecution.validity(row);
    if(permission.isPresent() && permission.get().isBefore(until)) until=permission.get();
    if(consent!=null && consent.toInstant().isBefore(until)) until=consent.toInstant();
    return new Evidence(source,(UUID)row.get("publication_id"),phase,facts,
        RowCsvFrozen.key(row),check,pair,staging,outcome,until,
        consent==null?null:consent.toInstant(),row.get("proofs")==null?null:document(row,"proofs").required("items"),
        row.get("proof_generation"),row.get("reissue")!=null);
  }

  static void verifyOutcome(String phase,ObjectNode pair,ObjectNode outcome,String digest) {
    var unsigned=outcome.deepCopy();
    allow(pair.at("/command/lot").equals(outcome.get("lot"))
        && ("BLOCKED".equals(phase)?"BLOCKED":"COMPLETE").equals(text(outcome,"status"))
        && digest.equals(text(outcome,"outcomeHash")));
    unsigned.remove("outcomeHash");
    allow(digest.equals(hash(unsigned)));
  }

  static void verifyCandidate(ObjectNode check,ObjectNode facts,String ref) {
    verifyCandidate(RowCsvFrozen.View.of(check),facts,ref);
  }

  private static void verifyCandidate(RowCsvFrozen.View frozen,ObjectNode facts,String ref) {
    var check=frozen.document();
    allow("CSV".equals(check.at("/mapping/source/mode").textValue())
        && frozen.hash().equals(text(facts,"candidateHash")) && frozen.evidenceHash().equals(text(facts,"evidenceHash"))
        && facts.required("scope").equals(check.at("/mapping/scope"))
        && facts.required("bundleHash").equals(check.at("/mapping/bundleHash"))
        && ref.equals(check.at("/publication/extractionProfile/runtime/stagingRef").textValue())
        && check.at("/asset/fileHash").equals(check.at("/publication/extractionProfile/runtime/contentHash")));
  }

  private void verifyPair(Map<String,Object> row,RowCsvFrozen.View frozen,ObjectNode facts,ObjectNode pair) {
    var check=frozen.document();
    var grant=(ObjectNode)pair.required("grant");
    var until=RowCsvExecution.validity(row);
    var technical=row.get("technical")==null?null:document(row,"technical");
    var currentEvents=technical==null?grant.required("events"):technical.required("events");
    var proofs=document(row,"proofs").required("items");
    allow(row.get("publication_id").toString().equals(text(grant,"publicationId"))
        && row.get("ingestion_run_id").toString().equals(grant.at("/lot/ingestionRunId").textValue())
        && until.isAfter(Instant.now()));
    var request=document(row,"request_body");
    if(technical==null) {
      allow(pair.equals(RowCsvGrant.pair(facts,request,frozen,proofs,(ObjectNode)currentEvents,until,Instant.now())));
    } else {
      RowCsvGrant.verifyOriginal(pair,facts,request,frozen,currentEvents);
      RowGateway.verify(proofs,check.required("mapping"));
      allow(hash(grant).equals(text(technical,"grantHash")) && !until.isAfter(instant(facts,"expiresAt"))
          && grant.at("/attestationRefs/UDP").equals(proofs.at("/1/attestationRef"))
          && grant.at("/attestationRefs/INGESTION_RUNTIME").equals(proofs.at("/0/attestationRef")));
      for(var proof:proofs) allow(!until.isAfter(instant(proof,"expiresAt")));
    }
    String ref=text(facts.get("scope"),"bundleRef");
    var live=db.sql("""
        select event_id from ouf_onboarding.row_live_decision e where e.bundle_ref=:ref and not e.renewal and e.fresh_until>=:until
          and (e.operation='PUBLISH' or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'INGESTION_RUNTIME')
              or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP'))
          and exists(select from ouf_onboarding.row_control_delivery d where d.event_id=e.event_id and recipient='UDP' and state='ACK')
        """).param("ref",ref).param("until",java.sql.Timestamp.from(until))
        .query(UUID.class).list();
    allow(live.size()==3);
    // Also without a new policy a grant may end, or a denial begin: both readers must be allowed at this instant.
    String tenant=text(facts.get("scope"),"tenant"),source=text(facts.get("scope"),"sourceId");
    for(var readerRole:MappingReader.values()) policies.csvRoleRead(tenant,source,ref,readerRole);
    var votes=db.sql("select producer,decision from ouf_onboarding.csv_assent where practice_id=:p and proof_generation=:generation")
        .param("generation",row.get("proof_generation"))
        .param("p",row.get("practice_id")).query().listOfRows();
    allow(votes.size()==2);
    for(var vote:votes) {
      String role=(String)vote.get("producer");
      var events=currentEvents.required(role);
      allow(live.contains(uuid(text(events.required(events.size()-1),"eventId"))) &&
          document(vote,"decision").equals(RowIngestionDecision.response(grant,role,true)));
    }
  }

  private static long deadline(Evidence e) {
    var now=Instant.now();
    var until=e.until;
    allow(until.isAfter(now));
    return RowPeriodicGrant.recheckDeadline(now,until);
  }

  @org.springframework.beans.factory.annotation.Autowired
  org.springframework.transaction.support.TransactionTemplate transactions;

  @org.springframework.beans.factory.annotation.Autowired(required=false) RowPeriodicRecheck periodic;

  private static final String RECHECK="ouf.lot-recheck.v1";
  private record Review(Evidence evidence,ObjectNode denial,long deadline) {}

  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NEVER)
  public ObjectNode recheck(PrincipalContext actor,ObjectNode body) {
    fields(body,Set.of("contract","effect","attestationRef","candidateHash","publicationHash","scope",
        "onboardingVersionId","configurationHash","configRevision","bundleHash"));
    allow(RECHECK.equals(text(body,"contract"))
        && actor.actorType()==PrincipalContext.ActorType.SERVICE && actor.scopes().contains(CANDIDATE));
    uuid(text(body,"attestationRef"));
    String effect=text(body,"effect");
    allow("INSTALL".equals(effect) || effect.matches("PROMOTE:sha256:[a-f0-9]{64}"));
    String source=text(body.get("scope"),"sourceId");
    allow(actor.tenantId().equals(text(body.get("scope"),"tenant")));
    // The same question for a source that is not a file. Its approval has its own archive.
    if(periodic!=null && !practice(source)) {
      return periodic.recheck(actor,body);
    }
    var first=transactions.execute(status->review(actor,body));
    if(first.denial!=null) return first.denial;
    var e=first.evidence;
    final ObjectNode checked;
    try {
      checked=channel.orElseThrow(SecurityException::new).csvCall(actor.tenantId(),e.source,
          "ONBOARDING","INGESTION_RUNTIME","CHECK",RowCsvFrozen.whole(db,e.text),()->first.deadline>System.currentTimeMillis());
    } catch(RowRetry.Definitive refusal) {
      String code=refusal.getMessage();
      if(!RowCsvExecution.LIMITS.containsKey(code)) throw refusal;
      return transactions.execute(status->{
        var last=review(actor,body);
        if(last.denial!=null) return last.denial;
        if(!e.equals(last.evidence) || db.sql("""
            update ouf_onboarding.csv_execution set incident=:code,fence=null,lease_until=null
            where publication_id=:p and phase=:phase and incident is null and reissue is null
            """).param("code",code).param("p",e.publication).param("phase",e.phase).update()!=1)
          throw RowCsvExecution.pending();
        RowCsvExecution.warnLimit(e.phase,code);
        return denied(body,"VETO").denial;
      });
    }
    // The answer takes longer for a larger file. What follows verifies everything again, so its time starts here.
    return transactions.execute(status->{
      var last=review(actor,body);
      if(last.denial!=null) return last.denial;
      if(!e.equals(last.evidence)) throw RowCsvExecution.pending();
      var expected=e.proofs.required(0);
      if(checked!=null && checked.path("compatible").isBoolean() && !checked.path("compatible").booleanValue()
          && checked.deepCopy().put("compatible",true).equals(expected)) {
        db.sql("update ouf_onboarding.csv_execution set incident='VETO_CONFIRMED' where publication_id=:p and incident is null")
            .param("p",e.publication).update();
        return denied(body,"VETO").denial;
      }
      if(!expected.equals(checked)) throw RowCsvExecution.pending();
      long end=last.deadline;
      if(end<=System.currentTimeMillis()) throw RowCsvExecution.pending();
      if("INSTALL".equals(effect)) expectResult("INSTALLING","publication_id",e.publication);
      return JSON.createObjectNode().put("state","APPROVED").put("proofRef",UUID.randomUUID().toString())
          .put("validUntil",end).put("consentExpiresAt",e.consent==null?null:e.consent.toString())
          .<ObjectNode>set("request",body.deepCopy());
    });
  }

  private static Review denied(ObjectNode body,String reason) {
    var answer=JSON.createObjectNode().put("state",reason);
    answer.set("request",body.deepCopy());
    return new Review(null,answer,0);
  }

  private Review review(PrincipalContext actor,ObjectNode body) {
    String digest=hash(body.required("scope")).substring(7);
    String source=text(body.get("scope"),"sourceId");
    allow(actor.tenantId().equals(text(body.get("scope"),"tenant")));
    policies.requireUdpCandidate(actor,source,CANDIDATE);
    var state=db.sql("""
        select (%s) as reason from ouf_onboarding.csv_execution run join ouf_onboarding.csv_practice p using(practice_id)
        where p.tenant_id=:t and p.source_id=:s and run.scope_hash=:h
        """.formatted(RowCsvExecution.CLOSURE.formatted("run.practice_id")))
        .param("t",actor.tenantId()).param("s",source).param("h",digest).param("passing",RowCsvExecution.PASSING)
        .query().listOfRows();
    allow(state.size()==1);
    if(state.getFirst().get("reason") instanceof String reason) return denied(body,switch(reason) {
      case "REVOKED","SUPERSEDED","CONSENT_EXPIRED","CONTENT_CHANGED","CONFLICT" -> reason;
      default -> "VETO";
    });
    var e=resolve(actor,CANDIDATE,Selector.RECHECK,digest,true);
    if(e.refreshing || e.proofs==null) throw RowCsvExecution.pending();
    allow(Set.of("INSTALLING","PUBLISHED","PROMOTING").contains(e.phase));
    var mapping=e.candidate.required("mapping");
    for(String k:List.of("scope","onboardingVersionId","configurationHash","configRevision","bundleHash"))
      if(!mapping.required(k).equals(body.get(k))) return denied(body,"CONTENT_CHANGED");
    if(!text(e.facts,"candidateHash").equals(text(body,"candidateHash"))
        || !hash(e.candidate.required("publication")).equals(text(body,"publicationHash"))
        || !e.proofs.at("/1/attestationRef").equals(body.get("attestationRef")))
      return denied(body,"CONTENT_CHANGED");
    RowGateway.verify(e.proofs,mapping);
    allow(("ingestion:"+text(e.facts,"candidateHash").substring(7)).equals(e.proofs.at("/0/attestationRef").textValue()));
    long end=deadline(e);
    for(var proof:e.proofs) end=Math.min(end,instant(proof,"expiresAt").toEpochMilli());
    String ref=text(mapping.required("scope"),"bundleRef");
    for(var readerRole:MappingReader.values()) {
      var proof=policies.csvRoleRead(actor.tenantId(),source,ref,readerRole).proof();
      allow(proof!=null && proof.revision()>0 && !proof.grant().isBlank());
      if(proof.expiresAt().isBefore(Instant.ofEpochMilli(end))) end=proof.expiresAt().toEpochMilli();
    }
    if("INSTALL".equals(text(body,"effect"))) {
      allow(e.pair==null && Set.of("PUBLISHED","INSTALLING").contains(e.phase));
      var decisions=db.sql("""
          select e.fresh_until from ouf_onboarding.row_live_decision e
          join ouf_onboarding.row_control_delivery d using(event_id)
          where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:r and not e.renewal
            and d.recipient='UDP' and d.state='ACK' and (e.operation='PUBLISH'
              or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP'))
          """).param("t",actor.tenantId()).param("s",source).param("r",ref)
          .query(java.sql.Timestamp.class).list();
      if(decisions.size()!=2) throw RowCsvExecution.pending();
      for(var expiry:decisions) end=Math.min(end,expiry.getTime());
    } else {
      allow("PROMOTING".equals(e.phase) && e.pair!=null && e.outcome!=null);
      if(!("PROMOTE:"+text(e.outcome,"outcomeHash")).equals(text(body,"effect"))) return denied(body,"CONFLICT");
    }
    if(end<=System.currentTimeMillis()) throw RowCsvExecution.pending();
    return new Review(e,null,end);
  }

  @Transactional public ObjectNode candidate(PrincipalContext actor,ObjectNode body) {
    fields(body,Set.of("scope","candidateHash","evidenceHash"));
    var e=resolve(actor,CANDIDATE,Selector.SCOPE,hash(body.required("scope")).substring(7),false);
    allow(!"BLOCKED".equals(e.phase));
    for(String k:List.of("scope","candidateHash","evidenceHash")) allow(e.facts.required(k).equals(body.get(k)));
    return body.deepCopy().put("contract","ouf.lot-candidate.v1").put("mode","CSV").put("state","APPROVED")
        .put("validUntil",deadline(e));
  }

  @Transactional public ObjectNode run(PrincipalContext actor,ObjectNode body) {
    fields(body,Set.of("ingestionRunId","sourceId","operation"));
    String op=text(body,"operation");
    allow(Set.of("RAW","HANDOFF","OUTCOME","PROMOTE").contains(op));
    var e=resolve(actor,RUN,Selector.RUN,uuid(text(body,"ingestionRunId")),true);
    allow(e.source.equals(text(body,"sourceId")) && e.pair!=null);
    RowCsvFlow.requireRun(e.phase,RowCsvFlow.Operation.valueOf(op),e.outcome);
    if("PROMOTE".equals(op)) expectResult("PROMOTING","ingestion_run_id",uuid(text(body,"ingestionRunId")));
    var grant=e.pair.get("grant");
    return body.deepCopy().put("contract","ouf.lot-run.v1").put("mode","CSV").put("state","ACTIVE")
        .put("grantHash",hash(grant)).put("publicationId",e.publication.toString())
        .put("lotId",text(grant.get("lot"),"lotId")).put("bundleRef",text(grant.get("scope"),"bundleRef"))
        .put("validUntil",deadline(e));
  }

  // UDP asks for the last time before an installation or a promotion: read its result shortly after, not at the next
  // step of a long wait, and grow again from there.
  // The caller already shares this row, so a concurrent confirmation is skipped instead of deadlocking.
  private void expectResult(String phase,String column,UUID key) {
    db.sql("""
        update ouf_onboarding.csv_execution set failures=0,waiting_reason=null,waiting_since=null,
          next_at=least(next_at,clock_timestamp()+interval '1 second')
        where practice_id in (select practice_id from ouf_onboarding.csv_execution
          where %s=:key and phase=:phase and incident is null and fence is null for update skip locked)
        """.formatted(column)).param("key",key).param("phase",phase).update();
  }

  @Transactional public String file(PrincipalContext actor,String ref) {
    var e=resolve(actor,RowCsvGrant.CONTENT,Selector.FILE,ref,true);
    allow(e.pair!=null && e.staging.equals(ref));
    RowCsvFlow.requireRun(e.phase,RowCsvFlow.Operation.READ,e.outcome);
    deadline(e);
    return text(e.candidate.get("asset"),"fileHash");
  }

  @Transactional public String grant(PrincipalContext actor,ObjectNode request) {
    var e=resolve(actor,"ouf.onboarding.lot-grant.request",Selector.PUBLICATION,uuid(text(request,"publicationId")),true);
    allow(e.facts.get("scope").equals(request.at("/lot/scope")));
    return e.source;
  }

  @Transactional public String decision(PrincipalContext actor,String role,String digest) {
    // A closed run answers "no": a missing answer would make Ingestion wait for something that will never come.
    var closed=db.sql("""
        select p.source_id from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution run using(practice_id)
        where p.tenant_id=:t and run.scope_hash=:h and run.pair is not null
          and (%s) is not null
        """.formatted(RowCsvExecution.CLOSURE.formatted("run.practice_id"))).param("t",actor.tenantId()).param("h",digest).param("passing",RowCsvExecution.PASSING).query(String.class).optional();
    if(closed.isPresent()) {
      policies.requireExecution(actor,closed.get(),"ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read");
      return closed.get();
    }
    var e=resolve(actor,"ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read",Selector.SCOPE,digest,true);
    RowCsvFlow.requirePermission(e.phase,RowCsvFlow.Operation.RECONCILE);
    allow(e.pair!=null);
    return e.source;
  }

  /**
   * What Ingestion tells about its lot. It is only shown, so it asks for the caller, its permission and its practice,
   * not for a decision that can be given now: a stopped lot is often one for which none can be given any more.
   * Never an error: the decision that follows gives its own answer.
   */
  public void notice(PrincipalContext actor,String digest,String header) {
    var notice=RowCsvExecution.notice(header);
    if(notice==null) return;
    try {
      var told=db.sql("""
          select x.practice_id,p.source_id,x.receipt_id,x.lot_notice
          from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
          where p.tenant_id=:t and x.scope_hash=:h
          """).param("t",actor.tenantId()).param("h",digest).query().listOfRows();
      if(told.size()!=1) return;
      var row=told.getFirst();
      // Only a receipt already seen here can precede this notice. Never trust a caller's clock or receipt.
      var receipt=(UUID)row.get("receipt_id");
      if(receipt!=null) notice.put("receiptId",receipt.toString());
      String value=canonical(notice);
      if(value.equals(row.get("lot_notice"))) return;
      transactions.executeWithoutResult(status->{
        policies.requireExecution(actor,(String)row.get("source_id"),"ouf.onboarding.ingestion-decision.read");
        db.sql("""
            update ouf_onboarding.csv_execution set lot_notice=:n where practice_id in (
              select practice_id from ouf_onboarding.csv_execution where practice_id=:p and scope_hash=:h
                and receipt_id is not distinct from :r and lot_notice is not distinct from :old for update skip locked)
            """).param("n",value).param("p",row.get("practice_id")).param("h",digest)
            .param("r",receipt).param("old",row.get("lot_notice")).update();
      });
    } catch(SecurityException denied) { /* Nothing is kept from a caller without permission. */
    } catch(org.springframework.dao.DataAccessException later) { /* It comes again with the next request. */ }
  }

  @Transactional public void publication(PrincipalContext actor,String source,String ref,String cap) {
    var e=resolve(actor,cap,Selector.BUNDLE,ref,true);
    // A blocking outcome may still need the receipt for an identical delivery.
    allow(e.source.equals(source) && (!"BLOCKED".equals(e.phase) || RowExchange.WRITE.equals(cap) && e.pair!=null));
  }

  @Transactional public void outcome(PrincipalContext actor,JsonNode lot) {
    var e=resolve(actor,RowExchange.WRITE,Selector.RUN,uuid(text(lot,"ingestionRunId")),true);
    allow(e.pair!=null && lot.equals(e.pair.at("/command/lot")));
    RowCsvFlow.requireRun(e.phase,RowCsvFlow.Operation.OUTCOME,e.outcome);
  }
}
