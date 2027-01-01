package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry.CurrentRead;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry.ReaderAudit;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Keep authenticated reader acquisition outside transactions. Lock policy then source as in revokeMapping. */
final class RowPeriodicEvidence {
  private final JdbcClient db;
  private final AuthorizationPolicyRegistry registry;

  RowPeriodicEvidence(JdbcClient db,AuthorizationPolicyRegistry registry) {
    this.db=db;
    this.registry=registry;
  }

  void lock(Key key) {
    db.sql("""
        select pg_advisory_xact_lock(hashtextextended('api-conversation:practice:'||k.practice_id::text,0))
        from ouf_onboarding.row_lot_command j
        join ouf_onboarding.api_conversation_cadence k on k.publication_ref=j.bundle_ref and k.source_id=j.source_id
        where j.operation='INSTALL' and j.replaces is null and j.scope_hash=:h and j.tenant_id=:t and j.source_id=:s
        """).param("h",key.scopeHash()).param("t",key.tenant()).param("s",key.source()).query().singleRow();
    db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).optional().orElseThrow(RowCsvExecution::pending);
    lockSource(key);
  }

  private void lockSource(Key key) {
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for update")
        .param("s",key.source()).query(String.class).optional().orElseThrow(SecurityException::new);
  }

  void caller(it.comune.trieste.ouf.authorization.PrincipalContext actor,Key key) {
    registry.requirePeriodicReader(actor,key.source(),MappingReader.INGESTION_RUNTIME);
  }

  void authorizeRequest(it.comune.trieste.ouf.authorization.PrincipalContext actor,Key key) {
    var resource=new it.comune.trieste.ouf.authorization.ResourceContext(
        "source",key.source(),key.tenant(),null,Map.of());
    if (!registry.authorizeActive(actor,resource,"ouf.onboarding.lot-grant.request","COMMAND",Instant.now()).allowed())
      throw new SecurityException();
  }

  void invalidate(Key key,String producer,String operation,String queryHash) {
    lockSource(key);
    db.sql("""
        insert into ouf_onboarding.row_periodic_veto(tenant_id,source_id,scope_hash,producer,operation,query_hash)
        values(:t,:s,:h,:p,:op,:q) on conflict do nothing
        """).param("t",key.tenant()).param("s",key.source()).param("h",key.scopeHash())
        .param("p",producer).param("op",operation).param("q",queryHash).update();
  }

  // Only an admitted V52 attempt advances the fence. Commit before contacting U.
  long beginProbe(Key key,String producer,String operation) {
    lockSource(key);
    return db.sql("""
        insert into ouf_onboarding.row_periodic_probe as probe(tenant_id,source_id,producer,operation,generation)
        values(:t,:s,:p,:op,1)
        on conflict(tenant_id,source_id,producer,operation) do update set generation=probe.generation+1
        returning generation
        """).param("t",key.tenant()).param("s",key.source()).param("p",producer).param("op",operation)
        .query(Long.class).single();
  }

  // Under the source lock at publication, even a completed takeover must fence earlier proofs.
  void requireCurrent(Key key,Approval approval) {
    boolean current=db.sql("""
        select count(*)=2 from ouf_onboarding.row_periodic_probe
        where tenant_id=:t and source_id=:s and producer=:p
          and ((operation='INSTALLED' and generation=:i) or (operation='HEAD' and generation=:h))
        """).param("t",key.tenant()).param("s",key.source()).param("p",approval.producer().name())
        .param("i",approval.installedGeneration()).param("h",approval.headGeneration()).query(Boolean.class).single();
    if (!current) throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_PROBE_SUPERSEDED","Verifica superata");
  }

  // Every remaining V52 row blocks publication, including backoff without a fence.
  // Fresh probes must still be able to resume recovery.
  void requireSettled(Key key) {
    boolean pending=db.sql("""
        select exists(select from ouf_onboarding.api_fetch_recovery
          where tenant_id=:t and binding_ref in (:o,:a) and resource_key in (:i,:h))
        """).param("t",key.tenant()).param("o",RowControlGateway.recoveryBinding("ONBOARDING"))
        .param("a",RowControlGateway.recoveryBinding("AUTHORIZATION"))
        .param("i",RowControlGateway.recoveryResource("INSTALLED",key.source()))
        .param("h",RowControlGateway.recoveryResource("HEAD",key.source())).query(Boolean.class).single();
    if (pending) throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_PROBE_PENDING","Verifica in corso di riconciliazione");
  }

  // Zero is the only admissible generation. An identical query cannot clear a recorded veto.
  long generation(Key key,String producer,ObjectNode installed,ObjectNode head) {
    return db.sql("""
        select coalesce(max(generation),0) from ouf_onboarding.row_periodic_veto
        where tenant_id=:t and source_id=:s and scope_hash=:h and producer=:p
          and ((operation='INSTALLED' and query_hash=:i) or (operation='HEAD' and query_hash=:q))
        """).param("t",key.tenant()).param("s",key.source()).param("h",key.scopeHash())
        .param("p",producer).param("i",hash(installed)).param("q",hash(head)).query(Long.class).single();
  }

  private static ObjectNode document(Map<String,Object> row,String name) {
    return parse(((String)row.get(name)).getBytes(StandardCharsets.UTF_8));
  }

  record Local(ObjectNode archive,RowPeriodicControl.History history,ReaderAudit ingestionAudit,ReaderAudit udpAudit,
               AuthorizationPolicyRegistry.ActiveBundle policy) {}

  record Readers(CurrentRead ingestion,CurrentRead udp) {}

  // A grant can be requested before the next renewal or UDP check has examined the new policy.
  void refresh(Key key,String ref,org.springframework.transaction.support.TransactionTemplate tx) {
    if(!db.sql("""
        select exists(select from ouf_onboarding.row_pending_read_confirmation
          where tenant_id=:t and source_id=:s and bundle_ref=:ref and not renewal)
        """).param("t",key.tenant()).param("s",key.source()).param("ref",ref).query(Boolean.class).single()) return;
    var current=current(key,ref);
    tx.executeWithoutResult(status->{
      lock(key);
      registry.periodicLimits(current.ingestion(),current.udp(),key.tenant(),key.source(),ref);
    });
  }

  Readers current(Key key,Basis basis) {
    return current(key,text(basis.facts().get("scope"),"bundleRef"));
  }

  private Readers current(Key key,String ref) {
    return new Readers(registry.periodicRoleRead(key.tenant(),key.source(),ref,MappingReader.INGESTION_RUNTIME),
        registry.periodicRoleRead(key.tenant(),key.source(),ref,MappingReader.UDP));
  }

  boolean refused(Key key,Basis basis,Local local,Readers readers) {
    if (!registry.active().orElseThrow(RowCsvExecution::pending).equals(local.policy())) throw new SecurityException();
    var bundle=registry.load(local.policy().bundleId(),local.policy().version());
    String ref=text(basis.facts().get("scope"),"bundleRef");
    var until=instant(basis.facts(),"expiresAt");
    // Both workload streams need their own authenticated negative, even if the first already blocks admission.
    boolean i=registry.refused(readers.ingestion(),local.ingestionAudit(),key.tenant(),key.source(),ref,until,bundle);
    boolean u=registry.refused(readers.udp(),local.udpAudit(),key.tenant(),key.source(),ref,until,bundle);
    return i || u;
  }

  // Neither live decisions nor an available IAM reader are required to recognise a durable no.
  boolean denied(Key key,JsonNode lot) {
    return db.sql("""
        select exists(select from ouf_onboarding.row_periodic_stopped where bundle_ref=:ref)
          or ouf_onboarding.row_periodic_refusal(:t,:s,:ref,:h) is not null
          or exists(select from ouf_onboarding.row_periodic_veto where tenant_id=:t and source_id=:s
            and scope_hash=:h and operation='HEAD' and query_hash=:q)
        """).param("t",key.tenant()).param("s",key.source()).param("ref",text(lot.get("scope"),"bundleRef"))
        .param("h",key.scopeHash()).param("q",hash(headQuery(lot))).query(Boolean.class).single();
  }

  Local load(Key key,Basis basis) {
    if (denied(key,basis.request().required("lot"))) throw new SecurityException();
    var facts=basis.facts();
    String ref=text(facts.get("scope"),"bundleRef");
    if (db.sql("""
        select exists(select from ouf_onboarding.row_lot_command j
          join ouf_onboarding.row_lot_delivery d using(event_id)
          where j.operation='INSTALL' and j.scope_hash=:h and d.state in ('READY','PAUSED','SENDING'))
          or exists(select from ouf_onboarding.row_live_decision e
            join ouf_onboarding.row_control_delivery d using(event_id)
            where e.bundle_ref=:ref and not e.renewal and d.state in ('READY','PAUSED','SENDING')
              and (e.operation='PUBLISH' or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'INGESTION_RUNTIME')
                or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP')))
        """).param("h",key.scopeHash()).param("ref",ref)
        .query(Boolean.class).single()) throw SourceApiConversation.unavailable("ROW_CONTROLS_PENDING");
    var pinned=RowPeriodicAttestations.find(db,basis.slot().publicationId(),hash(basis.request()),hash(facts));
    // A changed generation between CHECK and commit requires another CHECK. Never issue from
    // the initial decisions just because they still overlap the renewal.
    if (pinned.isEmpty() && db.sql("""
        select exists(select from ouf_onboarding.row_periodic_attestation a
          where a.publication_id=:p and a.request_hash=:r)
        """).param("p",basis.slot().publicationId()).param("r",hash(basis.request()))
        .query(Boolean.class).single()) throw RowCsvExecution.pending();
    var approved=approved(key,facts.get("scope"),basis.slot().publicationId(),basis.slot().receiptId(),pinned.isEmpty());
    if (Set.of("READY","SENDING","PAUSED").contains(approved.install()))
      throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_INSTALL_PENDING","INSTALL in corso");
    if (!"ACK".equals(approved.install())) throw new SecurityException();
    var mapping=approved.archive().required("mapping");
    var evidence=approved.archive().required("evidence");

    if (pinned.isPresent()) {
      var fresh=pinned.get();
      ((ObjectNode)evidence).set("attestations",fresh.items());
      facts.put("expiresAt",fresh.until().toString());
    }
    // P remains immutable. Shorter actual CHECK or live stream deadlines only shorten the grant.
    for (var proof:evidence.required("attestations")) {
      if (instant(proof,"expiresAt").isBefore(instant(facts,"attestationExpiresAt"))) {
        facts.set("attestationExpiresAt",proof.get("expiresAt"));
        if (instant(proof,"expiresAt").isBefore(instant(facts,"expiresAt"))) facts.set("expiresAt",proof.get("expiresAt"));
      }
    }
    var deadlines=db.sql("""
        select fresh_until from ouf_onboarding.row_live_decision e
        where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:ref
          and (cast(:publish as uuid) is null and not e.renewal or e.event_id in (:publish,:ingestion,:udp)) and
          (e.operation='PUBLISH' or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'INGESTION_RUNTIME')
            or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP'))
        """).param("t",key.tenant()).param("s",key.source()).param("ref",ref)
        .param("publish",pinned.map(RowPeriodicAttestations.Proof::publish).orElse(null),java.sql.Types.OTHER)
        .param("ingestion",pinned.map(RowPeriodicAttestations.Proof::ingestion).orElse(null),java.sql.Types.OTHER)
        .param("udp",pinned.map(RowPeriodicAttestations.Proof::udp).orElse(null),java.sql.Types.OTHER)
        .query((r,n)->r.getTimestamp(1).toInstant()).list();
    if (deadlines.size()!=3) throw RowCsvExecution.pending();
    for (var deadline:deadlines) if (deadline.isBefore(instant(facts,"expiresAt")))
      facts.put("expiresAt",deadline.toString());
    var until=instant(facts,"expiresAt");
    var i=pinned.isPresent()?registry.periodicReader(key.tenant(),key.source(),ref,MappingReader.INGESTION_RUNTIME,until,pinned.get().ingestion())
        :registry.periodicReader(key.tenant(),key.source(),ref,MappingReader.INGESTION_RUNTIME,until);
    var u=pinned.isPresent()?registry.periodicReader(key.tenant(),key.source(),ref,MappingReader.UDP,until,pinned.get().udp())
        :registry.periodicReader(key.tenant(),key.source(),ref,MappingReader.UDP,until);
    var events=db.sql("""
        with acknowledged as (
          select e.event_id,e.producer,e.sequence,e.authority_version,coalesce(e.ingestion_sequence,e.sequence) wire,
                 e.allowed,e.config_revision,e.version_id,e.withdrawal_head,e.effective_at,
                 row_number() over stream ordinal,lag(e.authority_version,1,0) over stream previous_version
          from ouf_onboarding.row_control_event e
          join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id
            and d.recipient='INGESTION_RUNTIME' and d.state='ACK'
          where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:ref
            and (cast(:publish as uuid) is null and not e.renewal or exists(
              select from ouf_onboarding.row_control_event pin where pin.event_id in (:publish,:ingestion)
                and pin.stream=e.stream and pin.sequence>=e.sequence))
            and (e.stream='PUBLISH:'||e.bundle_ref or
                 e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'INGESTION_RUNTIME'))
          window stream as (partition by e.producer,e.stream order by e.sequence)
        )
        select e.*,a.ordinal-1 previous_sequence,a.previous_version,l.event_id is not null and
          exists(select from ouf_onboarding.row_control_delivery d where d.event_id=e.event_id
            and d.recipient='UDP' and d.state='ACK') live
        from acknowledged a join ouf_onboarding.row_control_event e using(event_id)
        left join ouf_onboarding.row_live_decision l using(event_id)
        where (cast(:publish as uuid) is null or e.event_id in (:publish,:ingestion))
          and not exists(select from acknowledged p where p.producer=e.producer and
            (p.wire<>p.ordinal or p.authority_version<=p.previous_version or not p.allowed
              or p.config_revision is distinct from e.config_revision or p.version_id<>e.version_id
              or p.withdrawal_head>e.withdrawal_head or p.effective_at>clock_timestamp() or p.sequence>e.sequence))
        """).param("t",key.tenant()).param("s",key.source()).param("ref",ref)
        .param("publish",pinned.map(RowPeriodicAttestations.Proof::publish).orElse(null),java.sql.Types.OTHER)
        .param("ingestion",pinned.map(RowPeriodicAttestations.Proof::ingestion).orElse(null),java.sql.Types.OTHER)
        .query((r,n)->new RowPeriodicControl.Event(RowDelivery.ingestionControl(r),r.getBoolean("live"),
            r.getLong("previous_sequence"),r.getLong("previous_version"))).list();
    var oEvents=new ArrayList<RowPeriodicControl.Event>();
    var aEvents=new ArrayList<RowPeriodicControl.Event>();
    for (var event:events) {
      if (!event.wire().path("allowed").booleanValue()) throw new SecurityException();
      if ("ONBOARDING".equals(text(event.wire(),"producer"))) oEvents.add(event);
      else aEvents.add(event);
    }
    check(oEvents.size()==1 && aEvents.size()==1 && !i.id().equals(u.id())
        && i.id().toString().equals(text(aEvents.getLast().wire(),"eventId"))
        && approved.decision().equals(text(oEvents.getLast().wire(),"decisionRef")));
    var history=new RowPeriodicControl.History(approved.withdrawal(),false,oEvents,aEvents);
    RowPeriodicControl.events(facts,mapping,history,Instant.now());
    return new Local(approved.archive(),history,i,u,registry.active().orElseThrow(RowCsvExecution::pending));
  }

  /** What the person approved and Onboarding published, with the attestations it was installed with. */
  record Approved(ObjectNode archive,String decision,Long withdrawal,String install) {}

  /**
   * The approved publication, verified again piece by piece against its archive. {@code fresh}: also within the day of
   * its attestations. Without it nothing new may start from here, but what was approved can still be recognised.
   */
  Approved approved(Key key,JsonNode scope,UUID publication,UUID receipt,boolean fresh) {
    String ref=text(scope,"bundleRef");
    var rows=db.sql("""
        select j.payload,j.event_id,j.replaces,jd.state,jd.body_hash,p.bundle::text publication,b.artifact,b.manifest,b.approved_model,
               c.archive,c.candidate_hash,d.decision_id,d.challenge_id,d.config_revision,m.material,m.material_hash,
               ouf_onboarding.row_withdrawal_head(b.tenant_id,b.source_id) withdrawal
        from ouf_onboarding.row_lot_command j
        join ouf_onboarding.row_lot_delivery jd on jd.event_id=j.event_id and jd.recipient='UDP'
        join ouf_onboarding.row_mapping_bundle b on (b.bundle_ref,b.tenant_id,b.source_id)=(j.bundle_ref,j.tenant_id,j.source_id)
        join ouf_onboarding.published_configuration p on p.publication_id=b.publication_id and p.source_id=b.source_id
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id and v.source_id=p.source_id
        join ouf_onboarding.api_conversation_cadence k on k.publication_id=p.publication_id and k.version_id=v.onboarding_version_id
          and k.source_id=b.source_id and k.publication_ref=b.bundle_ref and k.configuration_hash=v.configuration_hash
          and k.decision='CONFIRMED' and k.receipt_id=:receipt and k.canonical_type=:type
          and k.collection=p.bundle#>>'{extractionProfile,selection,collection}'
        join ouf_onboarding.api_conversation o on o.practice_id=k.practice_id and o.tenant_id=b.tenant_id
          and o.credential_state='BINDING_AVAILABLE'
        join ouf_onboarding.managed_onboarding_review r on r.onboarding_version_id=v.onboarding_version_id
          and r.tenant_id=b.tenant_id and r.source_id=b.source_id and r.readiness_phase='ACTIVE'
        join ouf_onboarding.row_mapping_check c on c.challenge_id=r.challenge_id and c.generation=r.readiness_generation
          and c.publication_id=p.publication_id
        join ouf_onboarding.row_model_history m on m.tenant_id=b.tenant_id and m.analysis_id=b.analysis_id
          and m.practice_id=k.practice_id and m.event_id::text=c.archive::jsonb#>>'{thsApproval,decisionId}'
          and m.version::text=c.archive::jsonb#>>'{thsApproval,version}'
          and not exists(select from ouf_onboarding.row_model_history newer where newer.tenant_id=m.tenant_id
            and newer.analysis_id=m.analysis_id and newer.version>m.version)
        join ouf_onboarding.approval_decision d on d.challenge_id=c.challenge_id and d.decision='APPROVE'
          and d.onboarding_version_id=v.onboarding_version_id and d.target_hash=v.configuration_hash
        join ouf_onboarding.approval_challenge a on a.challenge_id=d.challenge_id and a.status='CONFIRMED'
          and a.config_revision=d.config_revision and a.configuration_hash=d.target_hash
        where j.operation='INSTALL' and j.scope_hash=:h and j.tenant_id=:t and j.source_id=:s and j.bundle_ref=:ref
          and not exists(select from ouf_onboarding.row_lot_command next where next.replaces=j.event_id)
          and (not :fresh or j.fresh_until>clock_timestamp()) and p.publication_id=:pub and (p.active and v.state='ACTIVE' or not :fresh and exists(
            select from ouf_onboarding.row_install_pending i where i.publication_id=p.publication_id and i.is_head))
          and p.effective_from<=clock_timestamp() and (d.consent_until is null or d.consent_until>clock_timestamp())
          and not exists(select from ouf_onboarding.row_periodic_renewal w
            where w.publication_id=p.publication_id and w.vetoed_at is not null)
          and not exists(select from ouf_onboarding.row_lot_outcome o join ouf_onboarding.row_lot_conflict using(lot_key)
            where o.bundle_ref=b.bundle_ref)
          and exists(select from ouf_onboarding.source s where s.source_id=p.source_id and s.status<>'DISABLED'
            and s.source_kind='EXTERNAL_API' and s.acquisition_mode='PULL')
          and p.checksum=p.bundle->>'checksum' and v.configuration_hash=p.bundle->>'configurationHash'
          and b.bundle_hash=b.artifact::jsonb->>'bundleHash' and b.receipt_ref=c.archive::jsonb->>'receiptRef'
          and not exists(select from ouf_onboarding.published_configuration other
            where p.active and other.source_id=p.source_id and other.active and other.publication_id<>p.publication_id)
          and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=b.bundle_ref)
        for share of p,v,k,r,a,o
        """).param("t",key.tenant()).param("s",key.source()).param("h",key.scopeHash()).param("ref",ref)
        .param("pub",publication).param("receipt",receipt).param("fresh",fresh)
        .param("type",text(scope,"typeCode")).query().listOfRows();
    if (rows.size()!=1) throw new SecurityException();
    var row=rows.getFirst();
    var mapping=document(row,"artifact");
    var evidence=document(row,"archive");
    var material=document(row,"material");
    check(hash(material).equals(row.get("material_hash")) && material.required("model").equals(evidence.get("model"))
        && material.required("manifest").equals(evidence.get("manifest"))
        && material.required("generation").equals(mapping.get("generation"))
        && material.at("/decision/configurationHash").equals(evidence.at("/thsApproval/configurationHash"))
        && "confirm".equals(material.at("/decision/action").textValue())
        && "THS".equals(material.at("/decision/channel").textValue()));
    var published=document(row,"publication");
    var install=document(row,"payload");
    var installHash=hash(install);
    var archive=RowExchange.checkedCandidate(published,mapping,evidence,(String)row.get("candidate_hash"),null,fresh);
    RowPublication.executionPins(published,mapping,document(row,"manifest"));
    archive.set("evidence",evidence);
    if (row.get("replaces")!=null) {
      // The immutable approval still contains the original pair. Verify the successor against its own record.
      var proof=db.sql("""
          select proofs from ouf_onboarding.row_periodic_attestation where id=:id and publication_id=:p and ingestion_id is null
          """).param("id",row.get("event_id")).param("p",publication).query(String.class).single();
      check(canonical(install.at("/candidate/evidence/attestations")).equals(proof));
      ((ObjectNode)install.at("/candidate/evidence")).set("attestations",evidence.required("attestations"));
    }
    check(install.size()==5 && row.get("event_id").toString().equals(text(install,"eventId"))
        && key.tenant().equals(text(install,"tenant")) && key.source().equals(text(install,"sourceId"))
        && ref.equals(text(install,"bundleRef")) && (installHash.equals(row.get("body_hash"))
            || row.get("body_hash")==null && !"ACK".equals(row.get("state"))) // Not sent yet.
        && archive.equals(install.get("candidate")) && evidence.get("model").equals(document(row,"approved_model"))
        && evidence.get("manifest").equals(document(row,"manifest"))
        && row.get("decision_id").toString().equals(evidence.at("/nativeDecision/decisionId").textValue())
        && row.get("challenge_id").toString().equals(evidence.at("/nativeDecision/challengeId").textValue())
        && ((Number)row.get("config_revision")).longValue()==counter(mapping,"configRevision",1));
    return new Approved(archive,row.get("decision_id").toString(),(Long)row.get("withdrawal"),(String)row.get("state"));
  }

  // Read a verified veto even when an earlier V62 event is absent or the live view is empty.
  Optional<ObjectNode> denial(Key key,ObjectNode grant,RowPeriodicControl.Producer producer) {
    if (producer!=RowPeriodicControl.Producer.AUTHORIZATION) return Optional.empty();
    var veto=db.sql("""
        select e.*,p.onboarding_version_id from ouf_onboarding.row_control_event e
        join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id and not a.allowed
          and a.decision_ref=e.decision_ref and a.tenant_id=e.tenant_id and a.service_principal_id is not null
          and a.operation='READ' and a.capability_id='ouf.onboarding.configuration.read'
        join ouf_onboarding.published_configuration p on p.publication_id=:pub and p.onboarding_version_id=e.version_id
          and p.source_id=e.source_id
        where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:ref and e.operation='MAPPING_READ' and not e.allowed
          and e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'INGESTION_RUNTIME')
        order by e.sequence desc limit 1
        """).param("t",key.tenant()).param("s",key.source())
        .param("ref",text(grant.get("scope"),"bundleRef")).param("pub",uuid(text(grant,"publicationId")))
        .query((r,n)->RowPeriodicControl.denial(grant,producer,RowDelivery.ingestionControl(r),
            r.getString("onboarding_version_id"),registry.revocationTime())).optional();
    return veto;
  }

  Optional<String> outcome(JsonNode lot) {
    return outcome(db,lot);
  }

  static Optional<String> outcome(JdbcClient db,JsonNode lot) {
    var key=LotOutcome.key(lot);
    var rows=db.sql("""
        select o.artifact,o.outcome_hash,exists(select from ouf_onboarding.row_lot_conflict c where c.lot_key=o.lot_key) conflict
        from ouf_onboarding.row_lot_outcome o where o.lot_key=:key
        """).param("key",key).query().listOfRows();
    if (rows.isEmpty()) return Optional.empty();
    var row=rows.getFirst();
    var event=document(row,"artifact");
    var digest=digest(event,"outcomeHash");
    event.remove("outcomeHash");
    check(Boolean.FALSE.equals(row.get("conflict")) && "COMPLETE".equals(text(event,"status"))
        && canonical(lot).equals(canonical(event.required("lot"))) && digest.equals(row.get("outcome_hash"))
        && hash(event).equals(digest));
    return Optional.of(digest);
  }

  void retain(Approval approval,boolean issue) {
    var grant=approval.draft().grant();
    var events=grant.path("events").path(approval.producer().name());
    var head=events.get(events.size()-1);
    var params=Map.of("h",approval.draft().grantHash(),"p",approval.producer().name(),"r",approval.requestHash(),
        "b",approval.binding(),"id",uuid(text(head,"eventId")),"v",counter(head,"version",1),
        "proof",canonical(approval.proof()),"digest",hash(approval.proof()),"base",canonical(grant.get("base")));
    if (issue) db.sql("""
        insert into ouf_onboarding.row_periodic_owner_proof(grant_hash,producer,request_hash,binding_hash,
          control_id,control_version,proof,proof_hash,base_proof)
        values(:h,:p,:r,:b,:id,:v,:proof,:digest,:base) on conflict do nothing
        """).params(params).update();
    check(db.sql("""
        select exists(select from ouf_onboarding.row_periodic_owner_proof
          where grant_hash=:h and producer=:p and request_hash=:r and binding_hash=:b and control_id=:id
          and control_version=:v and proof=:proof and proof_hash=:digest and base_proof=:base)
        """).params(params).query(Boolean.class).single());
  }
}
