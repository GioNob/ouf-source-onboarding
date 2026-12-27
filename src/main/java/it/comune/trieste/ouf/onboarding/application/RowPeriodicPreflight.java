package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowPeriodicPreflight {
  private final JdbcClient db;
  private final RowControlGateway control;
  private final boolean enabled;
  private final String peer;
  @Value("${ouf.onboarding.row-control.periodic-installation-generation:1}")
  private long installation=1;

  RowPeriodicPreflight(JdbcClient db,RowControlGateway control,
      @Value("${ouf.onboarding.row-control.periodic-enabled:false}") boolean onboarding,
      @Value("${ouf.authorization.row-control.periodic-enabled:false}") boolean authorization,
      @Value("${ouf.onboarding.source-api.time-zero-publication-enabled:false}") boolean timeZero,
      @Value("${ouf.onboarding.row-control.periodic-gateway-sha256:}") String peer) {
    this.db=db;
    this.control=control;
    this.peer=peer;
    enabled=onboarding && authorization && timeZero;
  }

  record Frozen(ObjectNode candidate,ObjectNode facts,Profile profile,boolean acknowledged) {}

  // INSTALL is checked against the locally published, verified archive. P precedes that archive.
  boolean currentInstall(ObjectNode command) {
    var tenant=text(command,"tenant");
    var source=text(command,"sourceId");
    var publication=db.sql("""
        select b.publication_id from ouf_onboarding.row_lot_command j
        join ouf_onboarding.row_mapping_bundle b using(tenant_id,source_id,bundle_ref)
        join ouf_onboarding.published_configuration p using(publication_id,source_id)
        join ouf_onboarding.row_mapping_check c using(publication_id)
        join ouf_onboarding.managed_onboarding_review r on r.challenge_id=c.challenge_id
          and r.readiness_generation=c.generation and r.onboarding_version_id=p.onboarding_version_id
        where j.event_id=:id and j.tenant_id=:t and j.source_id=:s and j.operation='INSTALL'
          and j.payload=:payload and j.fresh_until>clock_timestamp() and (p.active or exists(select from ouf_onboarding.row_install_pending i
            where i.publication_id=p.publication_id and i.is_head)) and r.readiness_phase='ACTIVE'
          and (c.archive::jsonb-'attestations')=(cast(:archive as jsonb)-'attestations')
          and (j.replaces is null and c.archive=:archive or exists(
            select from ouf_onboarding.row_periodic_attestation a where a.id=j.event_id and a.valid_until>clock_timestamp()
              and a.preflight_hash=(select preflight_hash from ouf_onboarding.row_periodic_preflight_issue
                where publication_id=b.publication_id order by sequence_no desc limit 1)))
          and not exists(select from ouf_onboarding.row_periodic_stopped z where z.publication_id=b.publication_id)
          and not exists(select from ouf_onboarding.approval_decision d where d.challenge_id=c.challenge_id and d.consent_until<=clock_timestamp())
          and b.bundle_ref=:ref and ouf_onboarding.row_lot_ready(b.bundle_ref,'UDP')
        """).param("id",uuid(text(command,"eventId"))).param("t",tenant).param("s",source)
        .param("payload",canonical(command)).param("archive",canonical(command.at("/candidate/evidence")))
        .param("ref",text(command,"bundleRef")).query(UUID.class).optional();
    if (publication.isEmpty()) return false;
    var frozen=read(tenant,source,publication.get());
    var bare=(ObjectNode)command.required("candidate").deepCopy();
    var proofs=((ObjectNode)bare.required("evidence")).remove("attestations");
    verifyAttestations(proofs,bare,frozen.facts());
    return frozen.acknowledged() && frozen.candidate().equals(bare)
        && text(frozen.facts().get("scope"),"bundleRef").equals(text(command,"bundleRef"));
  }

  private RowControlGateway.PreflightRoute route(String tenant,String source) {
    if (!enabled || installation<1
        || !peer.matches("sha256:[a-f0-9]{64}")) throw new SecurityException();
    var installed=control.preflightRoute(tenant,source);
    if (installed==null || installed.profile()==null || installed.binding()==null || installed.binding().isBlank()
        || !peer.equals(installed.profile().gatewayCertificateSha256())) throw new SecurityException();
    return installed;
  }

  static ObjectNode facts(ObjectNode bare,Profile profile,long head,Instant now) {
    var limit=now.plus(1,ChronoUnit.DAYS);
    var expiry=(profile.policyUntil().isBefore(limit)?profile.policyUntil():limit).truncatedTo(ChronoUnit.MICROS);
    var p=JSON.createObjectNode().put("withdrawalSequence",head)
        .put("expiresAt",expiry.toString()).put("attestationExpiresAt",expiry.toString())
        .put("reserved",true).put("policyVerified",true).put("historyVerified",true).put("newPractice",true)
        .put("candidateHash",hash(bare)).put("evidenceHash",hash(bare.required("evidence")))
        .put("onboardingClient",profile.onboardingClient()).put("gatewayCertificateSha256",profile.gatewayCertificateSha256());
    for (String field:java.util.List.of("scope","bundleHash","generation"))
      p.set(field,bare.required("mapping").required(field).deepCopy());
    if (CodelistPractice.present(bare.required("mapping"))) CodelistPractice.negotiate(p);
    return preflight(p,bare,profile,now);
  }

  // The immutable reservation binds all renewals to one candidate and authority.
  // Concurrent issuers compete for the same next sequence, or for the same digest
  // when their facts are equal, then read the winner.
  Frozen deliver(String tenant,UUID publication,ObjectNode bare,ManagedOnboardingReviewService.ActivationClaim claim) {
    return deliver(tenant,claim.source(),publication,bare,()->active(tenant,publication,bare,claim),null);
  }

  /**
   * A new reservation for the lot that is still waiting when the previous one has expired: same candidate, same source,
   * same identities. {@code standing} gives the withdrawal position, or fails if the approval no longer holds.
   */
  Frozen renew(String tenant,String source,UUID publication,java.sql.Timestamp lease,java.util.function.LongSupplier standing) {
    var bare=db.sql("""
        select candidate from ouf_onboarding.row_periodic_preflight where publication_id=:p and tenant_id=:t and source_id=:s
        """).param("p",publication).param("t",tenant).param("s",source).query(String.class).optional()
        .map(text->parse(text.getBytes(StandardCharsets.UTF_8))).orElseThrow(SecurityException::new);
    return deliver(tenant,source,publication,bare,standing,lease);
  }

  /** Compare the current installation with the latest immutable generation, even before expiry. */
  boolean changed(UUID publication) {
    return db.sql("""
        select f.tenant_id,f.source_id,coalesce(i.binding_hash,f.binding_hash) binding,i.installation,
          ouf_onboarding.row_install_advance(f.publication_id,(i.facts::jsonb->>'withdrawalSequence')::bigint,
            ouf_onboarding.row_withdrawal_head(f.tenant_id,f.source_id)) advanced
        from ouf_onboarding.row_periodic_preflight f join ouf_onboarding.row_periodic_preflight_issue i using(publication_id)
        where f.publication_id=:p order by i.sequence_no desc limit 1
        """).param("p",publication).query((r,n)->{
          if (installation<r.getLong(4)) throw new SecurityException();
          return r.getBoolean("advanced") || installation>r.getLong(4) || !binding(route(r.getString(1),r.getString(2))).equals(r.getString(3));
        })
        .optional().orElse(false);
  }

  boolean due(UUID publication) {
    return db.sql("""
        select (i.facts::jsonb->>'expiresAt')::timestamptz<=clock_timestamp() or a.preflight_hash is null
        from ouf_onboarding.row_periodic_preflight_issue i left join ouf_onboarding.row_periodic_ack a using(preflight_hash)
        where i.publication_id=:p order by i.sequence_no desc limit 1
        """).param("p",publication).query(Boolean.class).optional().orElse(true) || changed(publication);
  }

  boolean enabled() { return enabled; }
  long installation() { return installation; }

  boolean currentRoute(String tenant,String source,String ref) {
    return db.sql("""
        select f.publication_id from ouf_onboarding.row_periodic_preflight f
        join ouf_onboarding.row_mapping_bundle b using(publication_id,tenant_id,source_id)
        where f.tenant_id=:t and f.source_id=:s and b.bundle_ref=:ref
        """).param("t",tenant).param("s",source).param("ref",ref).query(UUID.class).optional()
        .map(id->!changed(id)).orElse(true);
  }

  private Frozen deliver(String tenant,String source,UUID publication,ObjectNode bare,java.util.function.LongSupplier active,java.sql.Timestamp lease) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("ROW_PREFLIGHT_TX");
    var route=route(tenant,source);
    var p=facts(bare,route.profile(),active.getAsLong(),Instant.now());
    db.sql("""
        select d.consent_until from ouf_onboarding.api_conversation_cadence k
        join ouf_onboarding.managed_onboarding_review r on r.onboarding_version_id=k.version_id
        join ouf_onboarding.approval_decision d on d.challenge_id=r.challenge_id and d.decision='APPROVE'
        where k.publication_id=:p and d.consent_until is not null
        """).param("p",publication).query(java.sql.Timestamp.class).optional().map(java.sql.Timestamp::toInstant)
        .filter(end->end.isBefore(instant(p,"expiresAt"))).ifPresent(end->p.put("expiresAt",end.toString())
            .put("attestationExpiresAt",end.toString()));
    // A ceiling shared by several routes can make P byte-identical. An ACK belongs to one route
    // only. Shorten the new reservation within the ceiling, never extend the old one.
    if (lease!=null) {
      db.sql("""
          select max(sequence_no) from ouf_onboarding.row_periodic_preflight_issue i
          join ouf_onboarding.row_periodic_preflight f using(publication_id)
          where publication_id=:p having bool_or(preflight_hash=:digest) and (max(installation)<:generation
            or (array_agg(coalesce(i.binding_hash,f.binding_hash) order by sequence_no desc))[1]<>:binding)
          """).param("p",publication).param("generation",installation).param("digest",hash(p)).param("binding",binding(route))
          .query(Long.class).optional().ifPresent(sequence->{
            var end=instant(p,"expiresAt").minus(sequence,ChronoUnit.MICROS);
            p.put("expiresAt",end.toString()).put("attestationExpiresAt",end.toString());
          });
    }
    reserve(tenant,source,publication,bare,p,binding(route),route.profile().fetchScope(),lease);
    var frozen=read(tenant,source,publication);
    check(canonical(bare).equals(canonical(frozen.candidate())));
    if (!frozen.acknowledged()) {
      control.deliverPreflight(tenant,source,frozen.facts().deepCopy(),()->valid(tenant,source,publication,frozen,active));
      check(valid(tenant,source,publication,frozen,active));
      db.sql("insert into ouf_onboarding.row_periodic_ack(preflight_hash) values(:h) on conflict do nothing")
          .param("h",hash(frozen.facts())).update();
    }
    check(valid(tenant,source,publication,frozen,active));
    return new Frozen(frozen.candidate(),frozen.facts(),frozen.profile(),true);
  }

  private void reserve(String tenant,String source,UUID publication,ObjectNode bare,ObjectNode facts,String binding,String fetch,java.sql.Timestamp lease) {
    var scope=hash(facts.get("scope")).substring(7);
    db.sql("""
        insert into ouf_onboarding.row_periodic_preflight
          (publication_id,tenant_id,source_id,scope_hash,binding_hash,candidate)
        values(:id,:t,:s,:scope,:binding,:candidate) on conflict do nothing
        """).param("id",publication).param("t",tenant).param("s",source).param("scope",scope)
        .param("binding",binding).param("candidate",canonical(bare)).update();
    db.sql("""
        insert into ouf_onboarding.row_periodic_preflight_issue(publication_id,sequence_no,facts,preflight_hash,binding_hash,fetch_scope,installation)
        select f.publication_id,coalesce(last.sequence_no,0)+1,:facts,:digest,:binding,:fetch,:installation
        from ouf_onboarding.row_periodic_preflight f
        left join lateral (
          select sequence_no,installation,fetch_scope,facts::jsonb as prior,coalesce(binding_hash,f.binding_hash) binding from ouf_onboarding.row_periodic_preflight_issue
          where publication_id=f.publication_id order by sequence_no desc limit 1
        ) last on true
        cross join lateral (select :renewal and ouf_onboarding.row_install_advance(f.publication_id,
          (last.prior->>'withdrawalSequence')::bigint,(cast(:facts as jsonb)->>'withdrawalSequence')::bigint) advanced) position_check
        where f.publication_id=:id and f.tenant_id=:t and f.source_id=:s and f.scope_hash=:scope
          and (f.binding_hash=:binding or :renewal) and f.candidate=:candidate
          and (last.fetch_scope is null or last.fetch_scope=:fetch)
          and (not :renewal or exists(
            select from ouf_onboarding.row_periodic_renewal w
            where w.publication_id=f.publication_id and w.preflight_at=:lease
              and w.preflight_at>clock_timestamp() and w.vetoed_at is null for update))
          and cast(cast(:facts as jsonb)->>'expiresAt' as timestamptz)>clock_timestamp()
          and (last.sequence_no is null or (
            ((last.installation=:installation and last.binding=:binding
              and (position_check.advanced or cast(last.prior->>'expiresAt' as timestamptz)<=clock_timestamp()))
              -- A route never seen in this generation goes on by itself. Going back to one needs the next generation.
              or :renewal and (last.installation<:installation or last.installation=:installation and not exists(
                select from ouf_onboarding.row_periodic_preflight_issue old where old.publication_id=f.publication_id
                  and old.installation=:installation and coalesce(old.binding_hash,f.binding_hash)=:binding)))
            and (case when position_check.advanced then jsonb_set(last.prior,'{withdrawalSequence}',
                   cast(:facts as jsonb)->'withdrawalSequence') else last.prior end)
                -'expiresAt'-'attestationExpiresAt'-'gatewayCertificateSha256'
                =cast(:facts as jsonb)-'expiresAt'-'attestationExpiresAt'-'gatewayCertificateSha256'))
        on conflict do nothing
        """).param("id",publication).param("t",tenant).param("s",source).param("scope",scope)
        .param("binding",binding).param("candidate",canonical(bare)).param("facts",canonical(facts))
        .param("installation",installation).param("digest",hash(facts)).param("fetch",fetch).param("renewal",lease!=null)
        .param("lease",lease,java.sql.Types.TIMESTAMP).update();
  }

  boolean valid(String tenant,UUID publication,Frozen frozen,ManagedOnboardingReviewService.ActivationClaim claim) {
    return valid(tenant,claim.source(),publication,frozen,()->active(tenant,publication,frozen.candidate(),claim));
  }

  private boolean valid(String tenant,String source,UUID publication,Frozen frozen,java.util.function.LongSupplier active) {
    return instant(frozen.facts(),"expiresAt").isAfter(Instant.now())
        && frozen.facts().equals(read(tenant,source,publication).facts())
        && active.getAsLong()==counter(frozen.facts(),"withdrawalSequence",0);
  }

  long active(String tenant,UUID publication,ObjectNode bare,ManagedOnboardingReviewService.ActivationClaim claim) {
    return db.sql("""
        select ouf_onboarding.row_withdrawal_head(c.tenant_id,k.source_id)
        from ouf_onboarding.api_conversation_cadence k
        join ouf_onboarding.api_conversation c using(practice_id)
        join ouf_onboarding.api_conversation_selection s using(practice_id,collection,source_id)
        join ouf_onboarding.managed_onboarding_review r on r.onboarding_version_id=k.version_id
          and r.source_id=k.source_id and r.tenant_id=c.tenant_id and r.configuration_hash=k.configuration_hash
        join ouf_onboarding.source src on src.source_id=k.source_id and src.status<>'DISABLED'
        where k.publication_id=:p and k.publication_ref=:ref and k.decision='CONFIRMED' and k.receipt_id is not null
          and k.configuration_hash=:cfg and k.version_id=:v and k.source_id=:s and c.tenant_id=:t
          and k.decided_by=c.subject_id and k.decided_at<=clock_timestamp()
          and coalesce(k.quota_expires_at,k.expires_at)>clock_timestamp()
          and c.binding_ref=:binding and k.collection=:collection
          and c.credential_state='BINDING_AVAILABLE' and s.completed_at is null
          and (not s.already_bound or exists(
            select from ouf_onboarding.onboarding_version v
            join ouf_onboarding.published_configuration previous using(source_id)
            join ouf_onboarding.row_periodic_preflight prior on prior.publication_id=previous.publication_id
            where v.onboarding_version_id=k.version_id and prior.tenant_id=c.tenant_id
              and previous.bundle_version<v.version and previous.bundle->>'bindingRef'=c.binding_ref
              and previous.bundle#>>'{extractionProfile,selection,collection}'=k.collection
              and v.configuration#>>'{rowModel,practiceRef}'=k.practice_id::text
              and v.configuration#>>'{rowModel,model,source,mode}'='SCHEMA'))
          and s.profile_id=:profile and r.challenge_id=:challenge and r.readiness_generation=:g
          and r.readiness_phase='CHECKING_IDENTITY' and r.readiness_lease_until>clock_timestamp()
          and exists(select from ouf_authorization.active_policy_bundle where singleton_key)
          and not exists(select from ouf_authorization.row_iam_revocation
              where tenant_id=:t and source_id=:s and closes)
          and not exists(select from ouf_onboarding.published_configuration p where p.source_id=:s
            and (p.bundle_version >= (select version from ouf_onboarding.onboarding_version where onboarding_version_id=:v)
              or not exists(select from ouf_onboarding.row_periodic_preflight prior
                where prior.publication_id=p.publication_id and prior.tenant_id=:t)))
          and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=:ref)
        """).param("p",publication).param("t",tenant).param("s",claim.source()).param("v",claim.version())
        .param("cfg",claim.hash()).param("challenge",claim.challenge()).param("g",claim.generation())
        .param("ref",text(bare.at("/mapping/scope"),"bundleRef"))
        .param("binding",text(bare.get("publication"),"bindingRef"))
        .param("collection",text(bare.at("/publication/extractionProfile/selection"),"collection"))
        .param("profile",uuid(text(bare.at("/mapping/source/unitProfileRef"),"profileId")))
        .query(Long.class).optional().orElseThrow(SecurityException::new);
  }

  // The policy is not part of it: every step is authorized against the active one, and a permission that has nothing
  // to do with this source must not hide what is already recorded.
  private String binding(RowControlGateway.PreflightRoute route) {
    return hash(JSON.createArrayNode().add(route.binding()).add("INGESTION_RUNTIME").add("UDP").add(peer));
  }

  Frozen read(String tenant,String source,UUID publication) {
    var route=route(tenant,source);
    return db.sql("""
        select f.*,i.facts,i.preflight_hash,a.preflight_hash is not null acknowledged,
          ouf_onboarding.row_withdrawal_head(f.tenant_id,f.source_id) withdrawal
        from ouf_onboarding.row_periodic_preflight f
        join ouf_onboarding.row_periodic_preflight_issue i using(publication_id)
        left join ouf_onboarding.row_periodic_ack a using(preflight_hash)
        where f.publication_id=:p and f.tenant_id=:t and f.source_id=:s
          and i.installation=:installation and coalesce(i.binding_hash,f.binding_hash)=:binding and (i.fetch_scope is null or i.fetch_scope=:fetch)
          and not exists(select from ouf_onboarding.row_periodic_preflight_issue newer
              where newer.publication_id=f.publication_id and newer.sequence_no>i.sequence_no)
          and not exists(select from ouf_authorization.row_iam_revocation
              where tenant_id=:t and source_id=:s and closes)
        order by i.sequence_no desc limit 1
        """).param("p",publication).param("t",tenant).param("s",source).param("binding",binding(route))
        .param("installation",installation).param("fetch",route.profile().fetchScope()).query((r,n)->{
          var candidate=parse(r.getString("candidate").getBytes(StandardCharsets.UTF_8));
          var p=parse(r.getString("facts").getBytes(StandardCharsets.UTF_8));
          check(hash(p).equals(r.getString("preflight_hash")) && hash(p.get("scope")).substring(7).equals(r.getString("scope_hash"))
              && Long.valueOf(counter(p,"withdrawalSequence",0)).equals(r.getObject("withdrawal"))
              && tenant.equals(text(p.get("scope"),"tenant")) && source.equals(text(p.get("scope"),"sourceId")));
          return new Frozen(candidate,preflight(p,candidate,route.profile(),Instant.now()),route.profile(),r.getBoolean("acknowledged"));
        }).optional().orElseThrow(SecurityException::new);
  }
}
