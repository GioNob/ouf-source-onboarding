package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class RowCsvExecution {
  static String publicState(String phase) {
    return switch(phase) {
      case "DRAFT" -> "PINNED";
      case "PASS" -> "VERIFIED";
      case "PREFLIGHT" -> "CANDIDATE_FROZEN";
      case "CHECKING" -> "RESERVED";
      case "INSTALLING" -> "PUBLISHED";
      case "EXECUTING" -> "AUTHORIZED";
      case "PROMOTING" -> "DELIVERED";
      default -> phase;
    };
  }

  static void describe(Map<String,Object> out,String state,JsonNode scope,JsonNode outcome) {
    var msg=switch(state) {
      case "APPROVED" -> "Hai approvato questa revisione. Sto preparando il caricamento.";
      case "PREFLIGHT","CHECKING" -> "Sto verificando che i servizi possano caricare il file.";
      case "PUBLISHED","INSTALLING" -> "Configurazione pubblicata. Attendo la conferma di installazione.";
      case "INSTALLED" -> "Installazione confermata. Attendo l’avvio del caricamento.";
      case "EXECUTING" -> "Caricamento autorizzato. Attendo la ricevuta delle righe elaborate.";
      case "PROMOTING" -> "Elaborazione conclusa. Sto verificando la disponibilità dei dati.";
      case "VISIBLE" -> "I dati sono consultabili.";
      case "HELD" -> "Un servizio è temporaneamente indisponibile. Il controllo riprenderà automaticamente.";
      case "BLOCKED" -> "Caricamento sospeso. Chiedi al responsabile della fonte di verificare il blocco.";
      default -> throw new IllegalArgumentException("CSV_STATE");
    };
    require(!"VISIBLE".equals(state) || scope!=null && outcome!=null && "COMPLETE".equals(outcome.path("status").asText()),"CSV_VISIBLE");
    state=publicState(state);
    out.put("state",state);
    if(scope!=null) {
      out.put("publicationRef",text(scope,"bundleRef"));
      out.put("canonicalType",text(scope,"typeCode"));
    }
    if(outcome!=null) {
      long excluded=0,anomalies=0;
      for(var entry:outcome.required("excluded")) excluded=Math.addExact(excluded,counter(entry,"count",0));
      for(var entry:outcome.required("anomalies")) anomalies=Math.addExact(anomalies,counter(entry,"count",0));
      long represented=counter(outcome,"represented",0);
      int blocks=outcome.required("blocks").size();
      out.put("represented",represented);
      out.put("excluded",excluded);
      out.put("anomalies",anomalies);
      out.put("blocks",blocks);
      msg+=" Righe rappresentate "+represented+", escluse "+excluded+", anomalie "+anomalies+", blocchi "+blocks+".";
    }
    out.put("message",msg);
    if ("BLOCKED".equals(state)) out.put("next",SourceApiNext.blocked("CSV_BLOCKED","OPERATOR",List.of(),msg));
    else if ("VISIBLE".equals(state)) out.put("next",SourceApiConversation.done("CSV_VISIBLE",msg,"SUCCEEDED"));
    else {
      var next=SourceApiNext.step("POLL","CSV_"+state,msg);
      next.put("tool","source.onboarding.read");
      next.put("arguments",Map.of("sourceId",Objects.toString(out.get("sourceId"),""),
          "onboardingVersionId",Objects.toString(out.get("onboardingVersionId"),"")));
      next.put("terminalStates",List.of("VISIBLE","BLOCKED"));
      next.put("pollAfterSeconds",15);
      out.put("next",next);
    }
  }

  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowControlGateway transport;
  private final org.springframework.beans.factory.ObjectProvider<RowPublication> publication;
  private final PublishedBundleCompiler compiler;
  private final RuntimePublicationEnvelope envelopes;
  private final AuthorizationPolicyRegistry registry;
  private final RowSemantic semantic;
  private final org.springframework.beans.factory.ObjectProvider<ManagedFileStagingStore> storage;
  @Value("${ouf.onboarding.row-model.ingestion-client:}") private String reader;
  @Value("${ouf.onboarding.row-model.udp-client:}") private String udp;
  @Value("${ouf.onboarding.row-model.csv-policy-version:}") private String policy;
  @Value("${ouf.onboarding.row-model.csv-environment:}") private String environment;
  @Value("${ouf.onboarding.row-model.workload-tenant:}") private String tenant;

  RowCsvExecution(JdbcClient db,TransactionTemplate tx,Optional<RowControlGateway> channel,
                  org.springframework.beans.factory.ObjectProvider<RowPublication> publication,
                  PublishedBundleCompiler compiler,RuntimePublicationEnvelope envelopes,AuthorizationPolicyRegistry registry,
                  RowSemantic semantic,org.springframework.beans.factory.ObjectProvider<ManagedFileStagingStore> storage) {
    this.db=db;
    this.tx=tx;
    this.transport=channel.orElse(null);
    this.publication=publication;
    this.compiler=compiler;
    this.envelopes=envelopes;
    this.registry=registry;
    this.semantic=semantic;
    this.storage=storage;
  }

  private static ObjectNode doc(Map<String,Object> row,String key) {
    var value=(String)row.get(key);
    return value==null?null:parse(value.getBytes(StandardCharsets.UTF_8));
  }

  void progress(UUID practice,Map<String,Object> out) {
    var rows=db.sql("""
        select x.*,o.artifact,b.bundle_ref,v.state native_state,
            exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=b.bundle_ref)
            or exists(select from ouf_onboarding.row_control_event where bundle_ref=b.bundle_ref and not allowed)
            or exists(select from ouf_authorization.row_iam_revocation where tenant_id=b.tenant_id and source_id=b.source_id)
            or exists(select from ouf_onboarding.row_lot_conflict where lot_key=o.lot_key)
            or (x.phase<>'VISIBLE' and (x.started_at+interval '24 hours'<=clock_timestamp()
                or (x.facts::jsonb->>'expiresAt')::timestamptz<=clock_timestamp()
                or (x.pair::jsonb->'grant'->>'expiresAt')::timestamptz<=clock_timestamp())) veto
        from ouf_onboarding.csv_execution x
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id
        left join ouf_onboarding.row_mapping_bundle b on b.publication_id=x.publication_id
        left join ouf_onboarding.row_lot_outcome o on o.receipt_id=x.receipt_id
        where x.practice_id=:p
        """).param("p",practice).query().listOfRows();
    if(rows.isEmpty()) { describe(out,"BLOCKED",null,null); return; }
    var row=rows.getFirst();
    String state=(String)row.get("phase");
    if(row.get("incident")!=null || Boolean.TRUE.equals(row.get("veto")) || "REVOKED".equals(row.get("native_state"))) state="BLOCKED";
    boolean waiting=row.get("next_at") instanceof java.sql.Timestamp at && at.toInstant().isAfter(Instant.now());
    if(transport==null && !"VISIBLE".equals(state)) state="BLOCKED";
    else if(!"VISIBLE".equals(state) && !"BLOCKED".equals(state)) {
      try {
        String source=(String)out.get("sourceId");
        transport.requirePreparation(tenant,source);
        if(row.get("binding")!=null && !row.get("binding").equals(transport.csvProfile(tenant,source).binding())) state="BLOCKED";
      } catch(SecurityException | IllegalArgumentException denied) { state="BLOCKED"; }
    }
    var outcome=doc(row,"artifact");
    var facts=doc(row,"facts");
    var scope=row.get("bundle_ref")==null?null:facts.required("scope");
    if(scope!=null) require(row.get("bundle_ref").equals(text(scope,"bundleRef")),"CSV_REF");
    if("VISIBLE".equals(state)) require(RowCsvGrant.promoted(outcome,doc(row,"visible_head")),"CSV_VISIBLE");
    describe(out,state,scope,outcome);
    if(row.get("receipt_id")!=null) out.put("outcomeReceiptRef",row.get("receipt_id"));
    if(out.get("next") instanceof Map<?,?> next && "POLL".equals(next.get("action"))) {
      var poll=new LinkedHashMap<String,Object>();
      next.forEach((k,v)->poll.put(k.toString(),v));
      var deadline=((java.sql.Timestamp)row.get("started_at")).toInstant().plusSeconds(86400);
      if(facts!=null && instant(facts,"expiresAt").isBefore(deadline)) deadline=instant(facts,"expiresAt");
      var pair=doc(row,"pair");
      if(pair!=null && instant(pair.get("grant"),"expiresAt").isBefore(deadline))
        deadline=instant(pair.get("grant"),"expiresAt");
      if(waiting) {
        String message="Un servizio è temporaneamente indisponibile. Il controllo riprenderà automaticamente.";
        out.put("message",message);
        poll.put("message",message);
        long seconds=Duration.between(Instant.now(),((java.sql.Timestamp)row.get("next_at")).toInstant()).toSeconds();
        poll.put("pollAfterSeconds",Math.max(5,Math.min(seconds,900)));
      }
      poll.put("deadline",deadline.toString());
      out.put("next",poll);
    }
  }

  private record Work(UUID id,UUID publication,UUID fence,String source,String phase,int attempt,Map<String,Object> row) {}

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay=2000,
      initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void resume() {
    if(transport==null || tenant.isBlank()) return;
    db.sql("""
        update ouf_onboarding.csv_execution x set incident='BUDGET',fence=null,lease_until=null
        from ouf_onboarding.csv_practice p where p.practice_id=x.practice_id and p.tenant_id=:t
          and incident is null and phase not in ('VISIBLE','BLOCKED')
          and (started_at+interval '24 hours'<=clock_timestamp()
            or attempts>=128 and (lease_until is null or lease_until<=clock_timestamp()))
        """).param("t",tenant).update();
    var rows=db.sql("""
        with pending as (
          select x.practice_id from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
          where p.tenant_id=:t and incident is null and phase not in ('VISIBLE','BLOCKED','EXECUTING','INSTALLED')
            and next_at<=clock_timestamp() and (lease_until is null or lease_until<=clock_timestamp())
            and attempts<128 and started_at+interval '24 hours'>clock_timestamp()
          order by next_at,x.practice_id limit 1 for update of x skip locked
        )
        update ouf_onboarding.csv_execution x set fence=gen_random_uuid(),attempts=attempts+1,
          lease_until=least(clock_timestamp()+interval '90 seconds',started_at+interval '24 hours')
        from pending k,ouf_onboarding.csv_practice p where k.practice_id=x.practice_id and p.practice_id=k.practice_id
        returning x.*,p.source_id,p.staging_ref,p.tenant_id
        """).param("t",tenant).query().listOfRows();
    if(rows.isEmpty()) return;
    var r=rows.getFirst();
    var w=new Work((UUID)r.get("practice_id"),(UUID)r.get("publication_id"),(UUID)r.get("fence"),
        (String)r.get("source_id"),(String)r.get("phase"),(int)r.get("attempts"),r);
    try {
      process(w);
    } catch(RuntimeException failure) {
      var delay=failure instanceof org.springframework.dao.TransientDataAccessException ? Duration.ZERO : RowCsvPractice.retryDelay(failure);
      int base=new int[]{5,15,60,300,900}[Math.min(4,w.attempt-1)];
      long wait=delay==null?0:Math.max(delay.toSeconds(),base+java.util.concurrent.ThreadLocalRandom.current().nextInt(base/5+1));
      db.sql("""
          update ouf_onboarding.csv_execution set fence=null,lease_until=null,
            incident=case when :stop then 'INTERVENTION' when attempts>=128 or
              clock_timestamp()+make_interval(secs=>:wait)>=started_at+interval '24 hours' then 'BUDGET' end,
            next_at=clock_timestamp()+make_interval(secs=>:wait)
          where practice_id=:p and fence=:f and lease_until>clock_timestamp()
          """).param("wait",Math.min(wait,86400)).param("stop",delay==null).param("p",w.id).param("f",w.fence).update();
    }
  }

  private boolean current(Work w) {
    return db.sql("""
        select exists(select from ouf_onboarding.csv_execution x
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id
          join ouf_onboarding.source s on s.source_id=v.source_id
          join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id
          where x.practice_id=:p and x.fence=:f and x.lease_until>clock_timestamp() and incident is null
            and x.phase=:phase and c.status='CONFIRMED' and s.status<>'DISABLED' and v.state in ('DRAFT','ACTIVE')
            and (x.facts is null or (x.facts::jsonb->>'expiresAt')::timestamptz>clock_timestamp())
            and ouf_onboarding.row_withdrawal_head(:t,s.source_id)=0
            and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=s.source_id)
            and not exists(select from ouf_onboarding.row_control_event where source_id=s.source_id and not allowed))
        """).param("t",tenant).param("p",w.id).param("f",w.fence).param("phase",w.phase).query(Boolean.class).single();
  }

  private void transition(Work w,String next,String extra,Map<String,Object> params) {
    require(db.sql("update ouf_onboarding.csv_execution set phase=:next,lease_until=null,fence=null,next_at=clock_timestamp()"+extra+
        " where practice_id=:id and fence=:f and phase=:phase and lease_until>clock_timestamp() and incident is null")
        .param("id",w.id).param("f",w.fence).param("phase",w.phase).param("next",next).params(params).update()==1,"CSV_FENCE");
  }

  private static DomainFailure pending() { return pending(5); }

  private static DomainFailure pending(long seconds) {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_PENDING","Controllo in corso",
        Map.of("retryable",true,"retryAfter",Math.max(5,seconds)));
  }

  private void process(Work w) {
    require(current(w) && tenant.equals(envelopes.tenant()) && !reader.isBlank() && !udp.isBlank() && !reader.equals(udp),"CSV_AUTHORITY");
    transport.requirePreparation(tenant,w.source);
    var route=transport.csvProfile(tenant,w.source);
    if("APPROVED".equals(w.phase)) {
      var row=db.sql("""
          select d.decision_id,d.config_revision,d.target_hash,r.term_configuration,c.model,c.manifest,c.receipt_id,
            b.batch_id,k.document,x.started_at
          from ouf_onboarding.csv_execution x
          join ouf_onboarding.csv_review r using(practice_id,challenge_id)
          join ouf_onboarding.csv_receipt c using(practice_id,revision)
          join ouf_onboarding.csv_revision v using(practice_id,revision)
          join ouf_onboarding.row_csv_binding b using(practice_id)
          join ouf_onboarding.csv_pin k on k.practice_id=x.practice_id and k.version=v.pin_version
          join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
            and d.onboarding_version_id=x.practice_id and d.config_revision=r.review_version
          where x.practice_id=:p and not exists(select from ouf_onboarding.published_configuration where source_id=:s)
          """).param("p",w.id).param("s",w.source).query().singleRow();
      var model=doc(row,"model");
      var pin=doc(row,"document");
      var terms=doc(row,"term_configuration");
      require(semantic.catalog(tenant).matches(pin) && tenant.equals(text(model,"tenant"))
          && w.source.equals(model.at("/source/sourceId").asText()),"CSV_DRIFT");
      var cfg=JSON.createObjectNode().put("batchId",row.get("batch_id").toString()).put("receiptRef",row.get("receipt_id").toString());
      cfg.set("model",model);
      cfg.set("pin",pin);
      cfg.set("configuration",terms);
      require(hash(cfg).equals(row.get("target_hash")),"CSV_CONFIGURATION");
      var approved=new RowCsvCompiler.Approval(w.id,(UUID)w.row.get("challenge_id"),(UUID)row.get("decision_id"),
          hash(cfg),((Number)row.get("config_revision")).intValue(),model,doc(row,"manifest"),terms,
          text(pin,"generation"),(String)w.row.get("staging_ref"),((java.sql.Timestamp)row.get("started_at")).toInstant(),
          environment,policy);
      require(current(w) && route.binding().equals(transport.csvProfile(tenant,w.source).binding()),"CSV_FENCE");
      transport.requirePreparation(tenant,w.source);
      var candidate=RowCsvCompiler.compile(compiler,approved,storage.getObject().get(approved.staging()));
      envelopes.measure(w.publication,w.source,w.id,1,candidate.at("/publication/checksum").asText(),
          canonical(candidate.get("publication"))).requireFits();
      var profile=route.profile();
      var until=profile.policyUntil();
      String ref=candidate.at("/mapping/scope/bundleRef").asText();
      for(String client:List.of(reader,udp)) {
        var current=registry.csvRead(tenant,w.source,ref,client);
        var proof=current.proof();
        if(proof==null || proof.grant().isBlank() || proof.revision()<1 || !proof.expiresAt().isAfter(Instant.now()))
          throw new SecurityException();
        if(proof.expiresAt().isBefore(until)) until=proof.expiresAt();
      }
      var p=RowCsvGrant.preflight(candidate,new Profile(profile.onboardingClient(),profile.gatewayCertificateSha256(),
          profile.fetchScope(),until),approved.time());
      require(current(w) && instant(p,"expiresAt").isAfter(Instant.now()),"CSV_AUTHORITY");
      transition(w,"PREFLIGHT",",candidate=:c,facts=:p,binding=:b,scope_hash=:h",
          Map.of("c",canonical(candidate),"p",canonical(p),"b",route.binding(),"h",hash(p.get("scope")).substring(7)));
      return;
    }
    ObjectNode candidate=doc(w.row,"candidate");
    var p=doc(w.row,"facts");
    require(route.binding().equals(w.row.get("binding")) && hash(candidate).equals(text(p,"candidateHash")),"CSV_DRIFT");
    switch(w.phase) {
      case "PREFLIGHT" -> {
        transport.csvCall(tenant,w.source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT",p,()->current(w));
        transition(w,"CHECKING","",Map.of());
      }
      case "CHECKING" -> {
        var proofs=JSON.createArrayNode();
        for(String to:List.of("INGESTION_RUNTIME","UDP")) {
          var proof=transport.csvCall(tenant,w.source,"ONBOARDING",to,"CHECK",candidate,()->current(w));
          require(to.equals(text(proof,"consumer")) && proof.path("compatible").booleanValue(),"CSV_CHECK");
          if("INGESTION_RUNTIME".equals(to)) require(("ingestion:"+hash(candidate).substring(7)).equals(text(proof,"attestationRef"))
              && p.get("attestationExpiresAt").equals(proof.get("expiresAt")),"CSV_CHECK");
          else uuid(text(proof,"attestationRef"));
          proofs.add(proof);
        }
        RowGateway.verify(proofs,candidate.get("mapping"));
        tx.executeWithoutResult(status->publish(w,candidate,p,proofs));
      }
      case "PUBLISHED" -> {
        for(String client:List.of(reader,udp)) {
          var ref=p.at("/scope/bundleRef").asText();
          var current=registry.csvRead(tenant,w.source,ref,client);
          if(!registry.csvMapping(current.principal(),w.source,ref).allowed()) throw new SecurityException();
        }
        transition(w,"INSTALLING","",Map.of());
      }
      case "INSTALLING" -> {
        acknowledged(p);
        var proofs=doc(w.row,"proofs").required("items");
        var installed=transport.csvCall(tenant,w.source,"ONBOARDING","UDP","INSTALLED",
            RowCsvGrant.installedQuery(p,proofs),()->current(w));
        verifyJob(installed,p,proofs.at("/1/attestationRef"));
        transition(w,"INSTALLED","",Map.of());
      }
      case "PROMOTING" -> {
        var event=db.sql("select artifact from ouf_onboarding.row_lot_outcome where receipt_id=:r")
            .param("r",w.row.get("receipt_id")).query(String.class).single();
        var outcome=parse(event.getBytes(StandardCharsets.UTF_8));
        var head=transport.csvCall(tenant,w.source,"ONBOARDING","UDP","HEAD",
            RowCsvGrant.headQuery(outcome.get("lot")),()->current(w));
        if(head.equals(doc(w.row,"request_body").get("base"))) throw pending();
        require(RowCsvGrant.promoted(outcome,head) && current(w),"CSV_PROMOTION");
        tx.executeWithoutResult(status->{
          lock(w.source);
          authorizeCurrent(w.source,w.row);
          require(current(w) && transport.csvProfile(tenant,w.source).binding().equals(w.row.get("binding"))
              && instant(doc(w.row,"pair").required("grant"),"expiresAt").isAfter(Instant.now()),"CSV_PROMOTION");
          transition(w,"VISIBLE",",visible_head=:h",Map.of("h",canonical(head)));
        });
      }
      default -> throw new IllegalStateException("CSV_STATE");
    }
  }

  private void publish(Work w,ObjectNode candidate,ObjectNode facts,JsonNode proofs) {
    lock(w.source);
    require(current(w) && transport.csvProfile(tenant,w.source).binding().equals(w.row.get("binding")),"CSV_FENCE");
    var evidence=(ObjectNode)candidate.get("evidence").deepCopy();
    evidence.set("attestations",proofs);
    var ref=text(evidence,"configurationHash");
    var args=Map.<String,Object>of("p",w.id,"s",w.source,"pub",w.publication,"hash",ref,
        "c",w.row.get("challenge_id"),"tenant",tenant);
    db.sql("""
        insert into ouf_onboarding.managed_onboarding_review(tenant_id,subject_id,command_key,request_hash,
          source_id,onboarding_version_id,challenge_id,configuration_hash,readiness_generation,readiness_phase)
        select :tenant,subject_id,command_key,request_hash,:s,:p,:c,:hash,1,'ACTIVE'
        from ouf_onboarding.csv_review where practice_id=:p and challenge_id=:c
        """).params(args).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_check(challenge_id,generation,candidate_hash,archive,publication_id)
        values(:c,1,:digest,:archive,:pub)
        """).params(args).param("digest",hash(candidate)).param("archive",canonical(evidence)).update();
    db.sql("update ouf_onboarding.csv_execution set proofs=:proofs where practice_id=:p")
        .param("p",w.id).param("proofs",canonical(JSON.createObjectNode().set("items",proofs))).update();
    require(db.sql("""
        update ouf_onboarding.onboarding_version set state='ACTIVE',configuration_hash=:hash,frozen_at=clock_timestamp()
        where onboarding_version_id=:p and source_id=:s and state='DRAFT' and lock_version=:version
        """).params(args).param("version",evidence.path("configRevision").longValue()+1).update()==1,"CSV_VERSION");
    db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
          bundle,checksum,active,effective_from) values(:pub,:s,:p,1,cast(:body as jsonb),:checksum,true,clock_timestamp())
        """).params(args).param("body",canonical(candidate.get("publication")))
        .param("checksum",candidate.at("/publication/checksum").asText()).update();
    db.sql("insert into ouf_onboarding.row_control_limits values(:tenant,:s,40,4,48) on conflict do nothing").params(args).update();
    publication.getObject().archivePublication(tenant,w.publication,candidate,proofs,Collections.min(List.of(instant(facts,"expiresAt"),
        instant(proofs.get(0),"expiresAt"),instant(proofs.get(1),"expiresAt"))),candidate.get("asset"));
    transition(w,"PUBLISHED","",Map.of());
  }

  private void lock(String source) {
    db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).single();
    db.sql("select source_id from ouf_onboarding.source where source_id=:s and status<>'DISABLED' for update")
        .param("s",source).query(String.class).optional().orElseThrow(SecurityException::new);
  }

  private void acknowledged(ObjectNode p) {
    var state=db.sql("""
        select state from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
        where j.operation='INSTALL' and j.bundle_ref=:ref and j.fresh_until>clock_timestamp() and d.recipient='UDP'
        """).param("ref",text(p.get("scope"),"bundleRef")).query(String.class).optional().orElseThrow(SecurityException::new);
    if(Set.of("READY","SENDING","PAUSED").contains(state)) throw pending();
    if(!"ACK".equals(state)) throw new SecurityException();
  }


  private record Observation(String role,ObjectNode installed,ObjectNode head) {}

  private Observation observe(String role,String source,ObjectNode p,JsonNode proofs,JsonNode request) {
    var installed=transport.csvCall(tenant,source,role,"UDP","INSTALLED",RowCsvGrant.installedQuery(p,proofs),()->true);
    verifyJob(installed,p,proofs.at("/1/attestationRef"));
    var head=transport.csvCall(tenant,source,role,"UDP","HEAD",RowCsvGrant.headQuery(request.get("lot")),()->true);
    validateBase(head);
    if(!request.get("base").equals(head)) {
      var lot=request.required("lot");
      for(String k:List.of("scope","partitionKey","sequenceNo","lotId","ingestionRunId"))
        if(!lot.required(k).equals(head.get(k))) throw new DomainFailure(HttpStatus.CONFLICT,"CSV_HEAD","CSV_HEAD");
      var outcomes=db.sql("""
          select o.artifact from ouf_onboarding.csv_execution x join ouf_onboarding.row_lot_outcome o using(receipt_id)
          where x.ingestion_run_id=:run and x.publication_id=:pub and x.request_body=:body
          """).param("run",uuid(text(lot,"ingestionRunId"))).param("pub",uuid(text(request,"publicationId")))
          .param("body",canonical(request)).query(String.class).list();
      if(outcomes.isEmpty()) throw pending();
      require(RowCsvGrant.promoted(parse(outcomes.getFirst().getBytes(StandardCharsets.UTF_8)),head),"CSV_HEAD");
    }
    return new Observation(role,installed,head);
  }

  private void authorize(PrincipalContext actor,String source,String capability) {
    if(transport==null || reader.isBlank() || reader.equals(udp) || !reader.equals(actor.servicePrincipalId())
        || !actor.tenantId().equals(tenant) || actor.actorType()!=PrincipalContext.ActorType.SERVICE
        || !actor.scopes().equals(Set.of(capability)) || source==null || source.isBlank()) throw new SecurityException();
    registry.requireExecution(actor,source,capability);
  }

  private Optional<Map<String,Object>> find(String source,String digest) {
    return db.sql("""
        select x.* from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        where p.tenant_id=:t and p.source_id=:s and x.scope_hash=:h
        """).param("t",tenant).param("s",source).param("h",digest).query().listOfRows().stream().findFirst();
  }

  boolean owns(String source,String digest) { return find(source,digest).isPresent(); }

  Optional<ObjectNode> answer(PrincipalContext actor,String source,String digest,String role) {
    if(!tenant.equals(actor.tenantId()) || !digest.matches("[a-f0-9]{64}")) throw new SecurityException();
    var found=find(source,digest);
    if(found.isEmpty()) return Optional.empty();
    var row=found.get();
    authorize(actor,source,"ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read");
    var stored=doc(row,"pair");
    if(stored==null) throw new SecurityException();
    ObjectNode grant=stored.required("grant").deepCopy();
    try {
      verify(source,row,doc(row,"request_body"),List.of(role));
      return Optional.of(RowIngestionDecision.response(grant,role,true));
    } catch(SecurityException denied) {
      return Optional.of(RowIngestionDecision.response(grant,role,false));
    }
  }

  ObjectNode issue(PrincipalContext actor,String source,ObjectNode request) {
    RowCsvGrant.validate(request);
    authorize(actor,source,"ouf.onboarding.lot-grant.request");
    var row=find(source,hash(request.at("/lot/scope")).substring(7)).orElseThrow(SecurityException::new);
    if(!row.get("publication_id").toString().equals(text(request,"publicationId"))) throw new SecurityException();
    return verify(source,row,request,List.of("ONBOARDING","AUTHORIZATION"));
  }

  private ObjectNode verify(String source,Map<String,Object> row,ObjectNode request,List<String> roles) {
    ObjectNode p=doc(row,"facts"),check=doc(row,"candidate");
    String ref=text(p.get("scope"),"bundleRef");
    require(tenant.equals(p.at("/scope/tenant").asText()) && source.equals(p.at("/scope/sourceId").asText())
        && p.get("scope").equals(request.at("/lot/scope")) && hash(check).equals(text(p,"candidateHash"))
        && transport.csvProfile(tenant,source).binding().equals(row.get("binding")),"CSV_BINDING");
    if(row.get("incident")!=null || !instant(p,"expiresAt").isAfter(Instant.now())
        || row.get("pair")!=null && !instant(doc(row,"pair").required("grant"),"expiresAt").isAfter(Instant.now()))
      throw new SecurityException();
    if(row.get("request_body")!=null && !canonical(request).equals(row.get("request_body")))
      throw new DomainFailure(HttpStatus.CONFLICT,"CSV_CONFLICT","È già stato richiesto un altro caricamento.");
    if(List.of("PUBLISHED","INSTALLING").contains(row.get("phase"))) throw pending();
    if(!Set.of("INSTALLED","EXECUTING","PROMOTING","VISIBLE","BLOCKED").contains(row.get("phase"))) throw new SecurityException();
    acknowledged(p);
    var proofs=doc(row,"proofs").required("items");
    RowGateway.verify(proofs,check.required("mapping"));
    var observations=new ArrayList<Observation>();
    try {
      for(String role:roles) observations.add(observe(role,source,p,proofs,request));
    } catch(SourceApiFetchPort.Failure failure) {
      if(failure.transientFailure()) throw pending(RowCsvPractice.retryDelay(failure).toSeconds());
      veto(row);
      throw new SecurityException();
    } catch(SecurityException | IllegalArgumentException invalid) {
      veto(row);
      throw new SecurityException();
    }
    var ingestion=registry.csvRead(tenant,source,ref,reader);
    var resolver=registry.csvRead(tenant,source,ref,udp);
    var pair=tx.execute(status->{
      lock(source);
      authorizeCurrent(source,row);
      if(!instant(p,"expiresAt").isAfter(Instant.now())) throw new SecurityException();
      if(!transport.csvProfile(tenant,source).binding().equals(row.get("binding"))) throw new SecurityException();
      var stored=db.sql("""
          select * from ouf_onboarding.csv_execution where practice_id=:p and incident is null
            and phase in ('INSTALLED','EXECUTING','PROMOTING','VISIBLE','BLOCKED') for update
          """).param("p",row.get("practice_id")).query().listOfRows();
      if(stored.size()!=1) throw new SecurityException();
      var current=stored.getFirst();
      if(db.sql("""
          select exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s)
            or exists(select from ouf_onboarding.row_control_event where source_id=:s and not allowed)
            or ouf_onboarding.row_withdrawal_head(:t,:s) is distinct from 0
          """).param("s",source).param("t",tenant).query(Boolean.class).single()) throw new SecurityException();
      var active=registry.active().orElseThrow(SecurityException::new);
      var policyBundle=registry.load(active.bundleId(),active.version());
      var deadlines=db.sql("""
          select fresh_until,exists(select from ouf_onboarding.row_control_delivery d
              where d.event_id=e.event_id and d.recipient='UDP' and d.state in ('READY','SENDING','PAUSED'))
          from ouf_onboarding.row_live_decision e where e.bundle_ref=:r and
            (operation='PUBLISH' or stream=jsonb_build_array('MAPPING_READ',bundle_ref,cast(:i as text))::text
              or stream=jsonb_build_array('MAPPING_READ',bundle_ref,cast(:u as text))::text)
          """).param("r",ref).param("i",reader).param("u",udp).query((r,i)->{
            if(r.getBoolean(2)) throw pending();
            return r.getTimestamp(1).toInstant();
          }).list();
      if(deadlines.size()!=3) throw new SecurityException();
      var until=Collections.min(List.of(Collections.min(deadlines),instant(p,"expiresAt")));
      if(registry.refused(ingestion,registry.periodicReader(tenant,source,ref,reader,until),tenant,source,ref,until,policyBundle)
          || registry.refused(resolver,registry.periodicReader(tenant,source,ref,udp,until),tenant,source,ref,until,policyBundle))
        return null;
      var history=db.sql("""
          select e.*,l.event_id is not null and
            (select count(*)=2 from ouf_onboarding.row_control_delivery d where d.event_id=e.event_id and d.state='ACK') live
          from ouf_onboarding.row_control_event e left join ouf_onboarding.row_live_decision l using(event_id)
          where e.bundle_ref=:ref and (e.operation='PUBLISH' or
            e.stream=jsonb_build_array('MAPPING_READ',e.bundle_ref,cast(:reader as text))::text)
          order by e.sequence
          """).param("ref",ref).param("reader",reader)
          .query((r,n)->new RowPeriodicControl.Event(RowDelivery.control(r),r.getBoolean("live"))).list();
      var o=new ArrayList<RowPeriodicControl.Event>();
      var a=new ArrayList<RowPeriodicControl.Event>();
      for(var e:history) {
        if(!e.wire().path("allowed").booleanValue()) throw new SecurityException();
        ("ONBOARDING".equals(text(e.wire(),"producer"))?o:a).add(e);
      }
      if(o.isEmpty() || a.isEmpty() || !o.getLast().live() || !a.getLast().live()) throw pending();
      var facts=p.deepCopy().put("expiresAt",until.toString());
      var events=RowPeriodicControl.events(facts,check.required("mapping"),reader,
          new RowPeriodicControl.History(0L,false,o,a),Instant.now());
      var result=RowCsvGrant.pair(p,request,check,proofs,events,until,Instant.now());
      if(canonical(result).getBytes(StandardCharsets.UTF_8).length>1048576)
        throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","Limite della risposta superato");
      if(current.get("pair")!=null) {
        if(!canonical(request).equals(current.get("request_body")))
          throw new DomainFailure(HttpStatus.CONFLICT,"CSV_CONFLICT","È già stato richiesto un altro caricamento.");
        if(!canonical(result).equals(current.get("pair")))
          throw new SecurityException();
        return doc(current,"pair");
      }
      require("INSTALLED".equals(current.get("phase")) && observations.size()==2,"CSV_ASSENT");
      String run=text(request.get("lot"),"ingestionRunId");
      db.sql("select pg_advisory_xact_lock(hashtextextended(:run,125))").param("run",run).query().singleRow();
      if(db.sql("select exists(select from ouf_onboarding.csv_execution where ingestion_run_id=:run)")
          .param("run",uuid(run)).query(Boolean.class).single())
        throw new DomainFailure(HttpStatus.CONFLICT,"CSV_CONFLICT","Esecuzione già associata a un lotto.");
      for(var proof:observations) {
        var answer=RowIngestionDecision.response((ObjectNode)result.get("grant"),proof.role,true);
        db.sql("""
            insert into ouf_onboarding.csv_assent(practice_id,producer,installed,partition_head,decision)
            values(:p,:role,:installed,:head,:answer)
            """).param("p",row.get("practice_id")).param("role",proof.role).param("installed",canonical(proof.installed))
            .param("head",canonical(proof.head)).param("answer",canonical(answer)).update();
      }
      require(db.sql("""
          update ouf_onboarding.csv_execution set pair=:pair,request_body=:body,phase='EXECUTING'
          where practice_id=:p and phase='INSTALLED' and pair is null and clock_timestamp()<:until
          """).param("p",row.get("practice_id")).param("pair",canonical(result)).param("body",canonical(request))
          .param("until",java.sql.Timestamp.from(until)).update()==1,"CSV_GRANT");
      return result;
    });
    if(pair==null) {
      veto(row);
      throw new SecurityException();
    }
    return pair;
  }

  private void authorizeCurrent(String source,Map<String,Object> row) {
    if(!db.sql("""
        select exists(select from ouf_onboarding.csv_execution x
          join ouf_onboarding.published_configuration p on p.publication_id=x.publication_id and p.active
          join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id and c.status='CONFIRMED'
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id and v.state='ACTIVE'
          where x.practice_id=:p and p.source_id=:s and p.onboarding_version_id=x.practice_id
            and c.configuration_hash=v.configuration_hash and x.binding=:b and x.incident is null
            and x.started_at+interval '24 hours'>clock_timestamp())
        """).param("p",row.get("practice_id")).param("s",source).param("b",row.get("binding"))
        .query(Boolean.class).single()) throw new SecurityException();
  }

  private void veto(Map<String,Object> row) {
    db.sql("update ouf_onboarding.csv_execution set incident='VETO' where practice_id=:p and incident is null")
        .param("p",row.get("practice_id")).update();
  }

  void outcome(ObjectNode event,UUID receipt) {
    var lot=event.required("lot");
    var row=find(lot.at("/scope/sourceId").asText(),hash(lot.get("scope")).substring(7));
    if(row.isEmpty()) return;
    var state=row.get();
    var pair=doc(state,"pair");
    require(pair!=null && lot.equals(pair.at("/command/lot")) && instant(pair.get("grant"),"expiresAt").isAfter(Instant.now()),
        "CSV_OUTCOME");
    var asset=doc(state,"candidate").required("asset");
    boolean complete="COMPLETE".equals(text(event,"status"));
    long count=counter(event,"rows",0);
    require(count<=asset.get("rowGroups").size() && (!complete || count==asset.get("rowGroups").size()),"CSV_ROWS");
    require(db.sql("""
        update ouf_onboarding.csv_execution set phase=:phase,receipt_id=:r,next_at=clock_timestamp()
        where practice_id=:p and phase='EXECUTING' and incident is null and receipt_id is null
        """).param("r",receipt).param("phase",complete?"PROMOTING":"BLOCKED")
        .param("p",state.get("practice_id")).update()==1,"CSV_OUTCOME");
  }
}
