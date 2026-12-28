package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;

import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.application.SourceApiService;
import it.comune.trieste.ouf.onboarding.application.SourceUnitProfiles.Reference;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRights.Evidence;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRights.Snapshot;
import it.comune.trieste.ouf.onboarding.authorization.MandateAuthority.TimedEvidence;
import it.comune.trieste.ouf.onboarding.authorization.LocalMandateRights.LocalEvidence;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name = "ouf.authorization.analysis-mandate.enabled", havingValue = "true")
public class AnalysisMandateRegistry {
  private static final String FILE_TABLE = "ouf_authorization.analysis_mandate";
  private static final String API_TABLE = "ouf_authorization.analysis_mandate_api";
  private static final String FILE_UNIT_TABLE = "ouf_authorization.analysis_mandate_file_unit";
  private static final String ABSOLUTE_DEADLINE = "ABSOLUTE_DEADLINE";
  private final JdbcClient db;
  private final TransactionTemplate transaction;
  private final AnalysisMandateSettings settings;
  private final MandateAuthority rights;
  private final AuthorizationPolicyRegistry policies;
  private final SourceApiService apiSources;
  private final ManagedFileService files;
  private final CanonicalHash hashes;
  private final Actor gateway;
  private final boolean rowModel;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.v2-enabled:false}")
  private boolean v2;

  private boolean supported(Binding binding) {
    return binding.tableDiscoveryVersion()==null || rowModel && v2;
  }

  AnalysisMandateRegistry(JdbcClient db, PlatformTransactionManager transactions,
                          AnalysisMandateSettings settings, MandateAuthority rights,
                          AuthorizationPolicyRegistry policies, CanonicalHash hashes,
                          SourceApiService apiSources, ManagedFileService files,
                          @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.enabled:false}") boolean rowModel) {
    this.rowModel = rowModel;
    this.db = db;
    this.transaction = new TransactionTemplate(transactions);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setTimeout(5);
    this.settings = settings;
    this.rights = rights;
    this.policies = policies;
    this.apiSources = apiSources;
    this.files = files;
    this.hashes = hashes;
    this.gateway = new Actor("SERVICE", null, null, "gateway");
  }

  public View issue(Issue request) {
    long started = System.nanoTime();
    request.validate();
    var binding = request.binding();
    require(supported(binding) && (binding.discoveryKind() == null || rowModel), OPERATION_DENIED);
    var event = new Event(null, request.generation(), binding.analysisId(), binding.policyEpoch(),
        null, request.issueKey());
    String issueHash = hashes.of(List.of(binding, request.generation(), request.expectedVersion(),
        request.previousMandateRef() == null ? "" : request.previousMandateRef())).substring(7);

    boolean installed = installed(binding);
    var preview = installed ? byKey(request, false) : null;
    var issueCheck = installed && preview == null && request.proof() != null
        ? acquire(() -> rights.fetch(binding, request.expectedVersion(), request.generation(), "issue", null, null))
        : null;
    // An issuance that races with another commit can use the time evidence it already fetched.
    return auditedWithDeadline(event, issueCheck, replayCheck -> {
      require(installed, MANDATE_BINDING_MISMATCH);
      // The analysis may not have a row yet. Serialize issuance before consulting the latest generation.
      lockAnalysis(binding.analysisId());
      // The issuance key also spans analyses and both target types.
      lockIssueKey(request);
      var replay = byKey(request, true);
      if (replay != null) return replay(event, replay, issueHash, replayCheck);

      var previous = latest(binding.analysisId());
      validateGeneration(request, binding, previous);
      var proof = request.proof();
      require(proof != null, HUMAN_PROOF_REQUIRED);
      if (settings.isLocal()) proof.consent().validate();
      else require(proof.acr() == null && proof.amr() == null, INVALID_REQUEST);
      if (!settings.isLocal()) validateProof(proof, now(), started);
      event.actor = binding.holder();
      if (previous != null) {
        require(proof.authenticatedAtMs() > Math.max(previous.consent().authenticatedAtMs(), previous.issuedAtMs()),
            REAUTHENTICATION_REQUIRED);
      }
      require(issueCheck != null, CURRENT_RIGHTS_UNAVAILABLE);
      verifyUnitProfile(binding);
      var currentEvidence = issueCheck.get();
      long initialTime = currentEvidence.check(now(), settings.clockSkewMs());
      if (settings.isLocal()) validateProof(proof, initialTime, started);
      var snapshot = issueRights(currentEvidence, binding, proof, previous);
      event.decided = snapshot.policyEpoch();
      long issueTime = now();
      var created = insert(request, binding, snapshot, issueHash, issueTime, () -> {
        long verified = currentEvidence.check(issueTime, settings.clockSkewMs());
        validateProof(proof, settings.isLocal() ? verified : issueTime, started);
        if (settings.isLocal()) require(verified < snapshot.validUntilMs(), RIGHTS_EVIDENCE_INVALID);
      });
      if (created == null) {
        // A concurrent request on a different analysis can commit the same issuance key.
        var winner = byKey(request, true);
        require(winner != null, ISSUE_KEY_CONFLICT);
        return replay(event, winner, issueHash, replayCheck);
      }
      event.row = created;
      audit(event, "ISSUED", previous == null ? "VERIFIED_BATCH_PLAN" : "VERIFIED_REAUTHENTICATION");
      return created.view();
    });
  }

  public Admission admit(Admit request) {
    request.validate();
    var event = new Event(request.mandateRef(), request.generation(), request.analysisId(), request.policyEpoch(),
        operation(request.operation()), request.correlationId());
    Row preview = find(request.mandateRef(), false);
    RightsCheck check = preview != null && installed(preview.binding()) && matchesAdmit(request, preview)
        && preview.view().version() == request.expectedVersion() && active(preview) && hasConsent(preview)
        && preview.binding().policyEpoch().equals(request.policyEpoch())
        && supported(preview.binding()) && preview.binding().discoveryKind() == null && preview.operations().contains(request.operation())
        ? acquire(() -> rights.fetch(preview.binding(), request.expectedVersion(), request.generation(),
            "dispatch", request, null)) : null;
    return audited(event, () -> {
      var row = locked(request, event);
      require(installed(row.binding()) && matchesAdmit(request, row), MANDATE_BINDING_MISMATCH);
      event.actor = row.binding().holder();
      denyIfTerminal(row);
      require(row.view().version() == request.expectedVersion(), MANDATE_VERSION_CHANGED);
      require(supported(row.binding()) && row.binding().discoveryKind() == null && row.operations().contains(request.operation()), OPERATION_DENIED);
      require(row.binding().policyEpoch().equals(request.policyEpoch()), POLICY_EPOCH_CHANGED);
      require(hasConsent(row), REAUTHENTICATION_REQUIRED);
      require(check != null, CURRENT_RIGHTS_UNAVAILABLE);
      if (settings.isLocal()) require(row.binding().equals(preview.binding()), MANDATE_BINDING_MISMATCH);
      var evidence = check.get();
      denyIfTerminal(expireForDispatch(event, row, checkDeadline(row, evidence, now())));
      verifyUnitProfile(row.binding());
      var snapshot = admitRights(evidence, row, event);
      long dbNow = now();
      long verifiedNow = checkDeadline(row, evidence, dbNow);
      denyIfTerminal(expireForDispatch(event, row, verifiedNow));
      var binding = row.binding();
      long until = Math.min(snapshot.validUntilMs(), evidence.validUntilMs());
      require(verifiedNow < until, RIGHTS_EVIDENCE_INVALID);
      long deadline = Math.min(row.view().expiresAtMs(), dbNow + (until - verifiedNow));
      var receipt = new ReceiptContext(binding.issuer(), binding.tenant(), binding.subject(), binding.client(),
          binding.workload(), "HUMAN", snapshot.decisionRef(), snapshot.acr(), snapshot.scope(), snapshot.roles(),
          deadline);
      audit(event, "ADMITTED", "CURRENT_RIGHTS_VERIFIED");
      return new Admission(row.view(), receipt);
    });
  }

  public View revoke(Revoke request, String bearer) {
    request.validate();
    var event = new Event(request.mandateRef(), request.generation(), null, null, null, request.correlationId());
    Row preview = bearer == null ? null : find(request.mandateRef(), false);
    RightsCheck check = preview != null && preview.view().generation() == request.generation()
        ? acquire(() -> rights.fetch(preview.binding(), request.expectedVersion(), request.generation(),
            "revoke", null, bearer)) : null;
    return audited(event, () -> {
      require(bearer != null, HUMAN_AUTHENTICATION_REQUIRED);
      var row = locked(request, event);
      require(check != null, CURRENT_RIGHTS_UNAVAILABLE);
      if (settings.isLocal()) require(row.binding().equals(preview.binding()), MANDATE_BINDING_MISMATCH);
      var proof = check.get();
      // The external authority's answer identifies nobody once it has gone stale.
      if (!settings.isLocal()) proof.check(null, settings.clockSkewMs());
      event.actor = proof instanceof LocalEvidence local ? local.revoker() : revoker(row.binding(), (Evidence) proof);
      require(row.view().version() == request.expectedVersion() && active(row), MANDATE_VERSION_CHANGED);
      proof.check(settings.isLocal() ? now() : null, settings.clockSkewMs());
      return terminate(event, row, "REVOKED", "HUMAN_REVOCATION").view();
    });
  }

  public View expire(Expire request) {
    request.validate();
    var event = new Event(request.mandateRef(), request.generation(), request.analysisId(), null,
        null, request.correlationId());
    boolean absoluteDeadline = ABSOLUTE_DEADLINE.equals(request.reason());
    var time = settings.isLocal() ? acquire(rights::fetchClock) : null;
    return auditedWithDeadline(event, time, check -> {
      boolean closesAnalysis = closed(request.reason());
      // Serialize closure with issuance even when the request targets an older generation.
      if (closesAnalysis) lockAnalysis(request.analysisId());
      var row = locked(request, event);
      require(row.binding().analysisId().equals(request.analysisId())
          && java.util.Objects.equals(row.binding().tableDiscoveryVersion(), request.tableDiscoveryVersion())
          && java.util.Objects.equals(row.binding().discoveryKind(), request.discoveryKind())
          && java.util.Objects.equals(row.binding().discoveryVersion(), request.discoveryVersion()), MANDATE_BINDING_MISMATCH);
      if (!active(row)) {
        if (closesAnalysis && "REVOKED".equals(row.view().state()) && !closed(row.terminalReason())) {
          if (time != null) time.get().check(now(), settings.clockSkewMs());
          recordRevokedClosure(event, row, request.reason());
        }
        return row.view();
      }
      require(row.view().version() == request.expectedVersion(), MANDATE_VERSION_CHANGED);
      if (absoluteDeadline) {
        var expired = expireAtDeadline(event, row, check);
        require(!active(expired), DEADLINE_NOT_REACHED);
        return expired.view();
      }
      if (time != null) time.get().check(now(), settings.clockSkewMs());
      return terminate(event, row, "EXPIRED", request.reason()).view();
    });
  }

  public View read(Read request) {
    request.validate();
    var event = new Event(request.mandateRef(), request.generation(), null, null, null, null);
    return auditedWithDeadline(event, null, check -> expireAtDeadline(event, locked(request, event), check).view());
  }

  private View auditedWithDeadline(Event event, RightsCheck check, Function<RightsCheck, View> work) {
    try {
      return audited(event, () -> work.apply(check));
    } catch (DeadlineClockRequired required) {
      // Fetch outside the registry locks, then recheck the row and deadline in a fresh transaction.
      var clock = acquire(rights::fetchClock);
      return audited(event, () -> work.apply(clock));
    }
  }

  private <T> T audited(Event event, Supplier<T> work) {
    T result = transaction.execute(status -> {
      db.sql("set local lock_timeout = '2s'").update();
      require(db.sql("select not pg_is_in_recovery() and current_setting('transaction_read_only') = 'off'")
          .query(Boolean.class).single(), REGISTRY_UNAVAILABLE);
      try {
        return work.get();
      } catch (Failure rejection) {
        // Return the rejection through the transaction so both denial and any expiry commit.
        event.failure = rejection;
        audit(event, "DENIED", rejection.error.name());
        return null;
      }
    });
    if (event.failure != null) throw event.failure;
    return result;
  }

  private void validateGeneration(Issue request, Binding binding, Row previous) {
    if (previous == null) {
      require(request.generation() == 1, MANDATE_GENERATION_CHANGED);
      return;
    }
    require(previous.view().generation() == request.generation() - 1, MANDATE_GENERATION_CHANGED);
    require(previous.binding().samePlan(binding) && previous.view().mandateRef().equals(request.previousMandateRef()),
        MANDATE_BINDING_MISMATCH);
    require(previous.view().version() == request.expectedVersion(), MANDATE_VERSION_CHANGED);
    require(!active(previous) && !analysisClosed(binding), MANDATE_NOT_RENEWABLE);
  }

  private void validateProof(Proof proof, long now, long started) {
    require("HUMAN".equals(proof.actorType()) && "BATCH_V1".equals(proof.mode())
        && "FIRST_ROUND".equals(proof.phase()) && proof.authenticatedAtMs() > 0
        && proof.authenticatedAtMs() <= proof.observedAtMs() && proof.observedAtMs() > 0
        && proof.validUntilMs() > proof.observedAtMs() && proof.validUntilMs() - proof.observedAtMs() <= EVIDENCE_MS
        && proof.observedAtMs() <= now + settings.clockSkewMs() && now < proof.validUntilMs()
        && MandateClock.project(proof.observedAtMs(), System.nanoTime() - started) < proof.validUntilMs(),
        HUMAN_PROOF_INVALID);
  }

  private boolean hasConsent(Row row) {
    return !settings.isLocal() || row.consent().acr() != null && row.consent().amr() != null;
  }

  private boolean installed(Binding binding) {
    return settings.issuer().equals(binding.issuer()) && settings.mcpWorkload().equals(binding.workload());
  }

  private void lockAnalysis(String analysisId) {
    db.sql("select pg_advisory_xact_lock(hashtextextended(:key, 104))")
        .param("key", settings.installation() + ":" + analysisId).query((rs, n) -> true).single();
  }

  private void lockIssueKey(Issue request) {
    // Keep this lock identical to the V56 guard used by the V49 writer.
    db.sql("""
        select pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
          cast(:installation as text), cast(:issuer as text), cast(:tenant as text), cast(:subject as text),
          cast(:issueKey as text))::text, 105))
        """).param("installation", settings.installation()).param("issuer", request.issuer())
        .param("tenant", request.tenant()).param("subject", request.subject()).param("issueKey", request.issueKey())
        .query((rs, n) -> true).single();
  }

  private boolean analysisClosed(Binding binding) {
    return db.sql("""
        select exists (select 1 from %s
          where installation=:installation and analysis_id=:analysis
            and terminal_reason in ('FIRST_ROUND_COMPLETE', 'CLOSED', 'CANCELLED'))
        """.formatted(table(binding))).param("installation", settings.installation()).param("analysis", binding.analysisId())
        .query(Boolean.class).single();
  }

  private void verifyUnitProfile(Binding binding) {
    try {
      if (binding.unitProfileRef() == null) {
        if (settings.isLocal()) files.verifyMandateProfile(id(binding.assetId()), id(binding.profileId()),
            "sha256:" + binding.schemaHash(), binding.tenant(), binding.subject());
      } else if (binding.api()) {
        apiSources.verify(binding.unitProfileRef(), binding.tenant(), binding.subject());
      } else {
        files.resolve(id(binding.assetId()), id(binding.profileId()), null, binding.unitProfileRef(),
            binding.tenant(), binding.subject());
      }
    } catch (DomainFailure failure) {
      throw new Failure(CURRENT_RIGHTS_DENIED);
    }
  }

  private Snapshot issueRights(TimedEvidence evidence, Binding binding, Proof proof, Row previous) {
    require(evidence instanceof LocalEvidence == settings.isLocal(), RIGHTS_EVIDENCE_INVALID);
    if (evidence instanceof LocalEvidence local) return scoped(binding, local.issue(binding, proof, previous, this::now));
    var snapshot = AnalysisMandateRights.snapshot((Evidence) evidence, hashes, binding.operations());
    // The authority does not tell which version it recorded for the previous mandate, so a renewal needs the same one.
    require(binding.policyEpoch().equals(snapshot.policyEpoch()), POLICY_EPOCH_CHANGED);
    return external(binding, snapshot);
  }

  /** The rights of now for a recorded mandate. LocalMandatePolicy.Continuity says what a new policy version means. */
  private Snapshot admitRights(TimedEvidence evidence, Row row, Event event) {
    require(evidence instanceof LocalEvidence == settings.isLocal(), RIGHTS_EVIDENCE_INVALID);
    var binding = row.binding();
    if (evidence instanceof LocalEvidence local) return scoped(binding, local.admit(row, this::now, epoch -> event.decided = epoch));
    var snapshot = AnalysisMandateRights.snapshot((Evidence) evidence, hashes, binding.operations());
    boolean sameEpoch = binding.policyEpoch().equals(snapshot.policyEpoch());
    boolean sameBundle = row.policyBundleHash().equals(snapshot.policyBundleHash());
    require(sameEpoch || !sameBundle, POLICY_EPOCH_CHANGED);
    external(binding, snapshot);
    event.decided = snapshot.policyEpoch();
    if (!sameBundle) {
      require(!sameEpoch, POLICY_CHANGED);
      var active = policies.lockMandatePolicy();
      policies.mandateChange(active, row, java.time.Instant.ofEpochMilli(now()), snapshot.roles()).require();
    }
    // The fingerprints come from the authority: equal ones also exclude a right added later.
    require(row.rightsHash().equals(snapshot.rightsHash()), RIGHTS_CHANGED);
    return snapshot;
  }

  private Snapshot scoped(Binding binding, Snapshot snapshot) {
    require(binding.scope().equals(snapshot.scope()) && snapshot.scope().contains("ouf.semantic.search")
        && snapshot.scope().contains("ouf.semantic.discovery"), RIGHTS_CHANGED);
    return snapshot;
  }

  // The local evaluator locks and checks the bundle by itself.
  private Snapshot external(Binding binding, Snapshot snapshot) {
    scoped(binding, snapshot);
    String activeHash = db.sql("""
        select b.content_hash from ouf_authorization.active_policy_bundle a
        join ouf_authorization.policy_bundle b on (a.bundle_id, a.version) = (b.bundle_id, b.version)
        where a.singleton_key for share of a
        """).query(String.class).optional().orElseThrow(() -> new Failure(CURRENT_RIGHTS_UNAVAILABLE));
    require(activeHash.equals("sha256:" + snapshot.policyBundleHash()), POLICY_CHANGED);
    return snapshot;
  }

  private Actor revoker(Binding binding, Evidence proof) {
    var value = proof.value();
    String issuer = AnalysisMandateRights.text(value, "issuer");
    String tenant = AnalysisMandateRights.text(value, "tenant");
    String subject = AnalysisMandateRights.text(value, "subject");
    String client = AnalysisMandateRights.text(value, "client");
    require(value.path("active").booleanValue() && value.path("allowed").booleanValue()
        && "HUMAN".equals(AnalysisMandateRights.text(value, "actorType"))
        && binding.issuer().equals(issuer) && binding.tenant().equals(tenant)
        && identity(subject) && identity(client)
        && (binding.subject().equals(subject)
            || (settings.thsClient().equals(client) && value.path("operatorAuthorized").isBoolean()
                && value.path("operatorAuthorized").booleanValue())), REVOCATION_DENIED);
    return new Actor("HUMAN", issuer, tenant, subject);
  }

  private static boolean matchesAdmit(Admit request, Row row) {
    return row.view().generation() == request.generation() && row.binding().analysisId().equals(request.analysisId())
        && row.binding().workload().equals(request.workload());
  }

  private Row locked(Target request, Event event) {
    var row = find(request.mandateRef(), true);
    require(row != null, MANDATE_NOT_FOUND);
    require(row.view().generation() == request.generation(), MANDATE_GENERATION_CHANGED);
    event.row = row;
    return row;
  }

  private View replay(Event event, Row row, String issueHash, RightsCheck check) {
    require(row.issueHash().equals(issueHash), ISSUE_KEY_CONFLICT);
    event.row = row;
    return expireAtDeadline(event, row, check).view();
  }

  private static boolean active(Row row) { return "ACTIVE".equals(row.view().state()); }

  private static void denyIfTerminal(Row row) {
    if (!active(row)) throw new Failure("REVOKED".equals(row.view().state()) ? MANDATE_REVOKED : MANDATE_EXPIRED);
  }

  private Row expireAtDeadline(Event event, Row row, RightsCheck check) {
    if (!active(row)) return row;
    long dbNow = now();
    if (dbNow < row.view().expiresAtMs()) return row;
    if (check == null) throw new DeadlineClockRequired();
    checkDeadline(row, check.get(), dbNow);
    return terminate(event, row, "EXPIRED", ABSOLUTE_DEADLINE);
  }

  private long checkDeadline(Row row, TimedEvidence evidence, long writer) {
    long verified = evidence.check(writer, settings.clockSkewMs());
    if (evidence instanceof LocalEvidence local) local.requireCertainDeadline(row.view().expiresAtMs());
    return verified;
  }

  private Row expireForDispatch(Event event, Row row, long verifiedNow) {
    return verifiedNow >= row.view().expiresAtMs()
        ? terminate(event, row, "EXPIRED", ABSOLUTE_DEADLINE) : row;
  }

  private Row terminate(Event event, Row row, String state, String reason) {
    String table = table(row.binding());
    var changed = db.sql("""
        update %s set state=:state, version=version+1, terminal_reason=:reason
        where mandate_ref=:ref and version=:version and state='ACTIVE' returning *
        """.formatted(table)).param("state", state).param("reason", reason)
        .param("ref", id(row.view().mandateRef())).param("version", row.view().version())
        .query(mapper(table)).single();
    event.row = changed;
    audit(event, state, reason);
    return changed;
  }

  private void recordRevokedClosure(Event event, Row row, String reason) {
    // The row is locked. Keep the revocation state and version while recording permanent closure.
    db.sql("update " + table(row.binding()) + " set terminal_reason=:reason where mandate_ref=:ref")
        .param("reason", reason).param("ref", id(row.view().mandateRef())).update();
    audit(event, "EXPIRED", reason);
  }

  private long now() {
    return db.sql("select floor(extract(epoch from clock_timestamp()) * 1000)::bigint").query(Long.class).single();
  }

  private Row find(String ref, boolean lock) {
    return acrossTables(table -> db.sql("select * from " + table + " where installation=:installation and mandate_ref=:ref"
            + (lock ? " for update" : ""))
        .param("installation", settings.installation()).param("ref", id(ref))
        .query(mapper(table)).optional().orElse(null));
  }

  private Row latest(String analysisId) {
    return acrossTables(table -> db.sql("select * from " + table
            + " where installation=:installation and analysis_id=:analysis order by generation desc limit 1 for update")
        .param("installation", settings.installation()).param("analysis", analysisId)
        .query(mapper(table)).optional().orElse(null));
  }

  private Row byKey(Issue request, boolean lock) {
    return acrossTables(table -> db.sql("select * from " + table + """
         where installation=:installation and issuer=:issuer and tenant=:tenant and subject_id=:subject
           and issue_key=:issueKey
        """ + (lock ? " for update" : ""))
        .param("installation", settings.installation()).param("issuer", request.issuer())
        .param("tenant", request.tenant()).param("subject", request.subject()).param("issueKey", id(request.issueKey()))
        .query(mapper(table)).optional().orElse(null));
  }

  private Row insert(Issue request, Binding binding, Snapshot snapshot, String issueHash, long now, Runnable verify) {
    var pin = binding.unitProfileRef();
    String table = table(binding);
    String targetColumns = binding.api() ? "unit_ref, profile_version, discovery_kind, discovery_version"
        : pin == null ? "asset_id" : "asset_id, unit_ref, profile_version, table_discovery_version";
    String targetValues = binding.api() ? ":unitRef, :profileVersion, :kind, :discovery"
        : pin == null ? ":asset" : ":asset, :unitRef, :profileVersion, :tableVersion";
    var insert = db.sql("""
        insert into %s (
          mandate_ref, installation, analysis_id, %s, profile_id, schema_hash, issuer, tenant, subject_id,
          client_id, mcp_workload, operations, policy_epoch, policy_bundle_hash, rights_hash, scopes, start_ref,
          command_key, issue_key, issue_hash, generation, state, version, authenticated_at_ms, issued_at_ms, expires_at_ms,
          acr, amr)
        values (:ref, :installation, :analysis, %s, :profile, :schemaHash, :issuer, :tenant, :subject,
          :client, :workload, string_to_array(:operations, ' '), :epoch, :bundleHash, :rightsHash,
          string_to_array(:scopes, ' '), :startRef, :commandKey, :issueKey, :issueHash, :generation, 'ACTIVE', 1,
          :authenticatedAt, :issuedAt, :expiresAt, :acr, string_to_array(:amr, ' '))
        on conflict (installation, issuer, tenant, subject_id, issue_key) do nothing returning *
        """.formatted(table, targetColumns, targetValues))
        .param("ref", UUID.randomUUID()).param("installation", settings.installation())
        .param("analysis", binding.analysisId())
        .param("profile", id(binding.profileId())).param("schemaHash", binding.schemaHash())
        .param("issuer", binding.issuer()).param("tenant", binding.tenant()).param("subject", binding.subject())
        .param("client", binding.client()).param("workload", binding.workload())
        .param("operations", String.join(" ", binding.operations())).param("epoch", binding.policyEpoch())
        .param("bundleHash", snapshot.policyBundleHash()).param("rightsHash", snapshot.rightsHash())
        .param("scopes", String.join(" ", binding.scope())).param("startRef", id(binding.startRef()))
        .param("commandKey", id(binding.commandKey())).param("issueKey", id(request.issueKey()))
        .param("issueHash", issueHash).param("generation", request.generation())
        .param("acr", request.proof().acr(), java.sql.Types.VARCHAR)
        .param("amr", settings.isLocal() ? String.join(" ", request.proof().consent().amr()) : null, java.sql.Types.VARCHAR)
        .param("authenticatedAt", request.proof().authenticatedAtMs()).param("issuedAt", now)
        .param("expiresAt", now + TTL_MS);
    if (binding.api()) insert.param("kind", binding.discoveryKind(), java.sql.Types.VARCHAR)
        .param("discovery", binding.discoveryVersion(), java.sql.Types.INTEGER);
    else insert.param("asset", id(binding.assetId()));
    if (!binding.api() && pin != null) insert.param("tableVersion",binding.tableDiscoveryVersion(),java.sql.Types.INTEGER);
    if (pin != null) insert.param("unitRef", pin.unitRef()).param("profileVersion", pin.profileVersion());
    verify.run();
    return insert.query(mapper(table)).optional().orElse(null);
  }

  private static String table(Binding binding) {
    if (binding.unitProfileRef() == null) return FILE_TABLE;
    return binding.api() ? API_TABLE : FILE_UNIT_TABLE;
  }

  private static Row acrossTables(Function<String, Row> query) {
    Row file = query.apply(FILE_TABLE);
    if (file != null) return file;
    Row api = query.apply(API_TABLE);
    return api == null ? query.apply(FILE_UNIT_TABLE) : api;
  }

  private static RowMapper<Row> mapper(String table) {
    return (rs, n) -> map(rs, table);
  }

  private static Row map(ResultSet rs, String table) throws SQLException {
    var view = new View(rs.getString("mandate_ref"), rs.getLong("generation"), rs.getLong("version"),
        rs.getString("state"), rs.getString("analysis_id"), rs.getLong("expires_at_ms"),
        FILE_UNIT_TABLE.equals(table) ? rs.getObject("table_discovery_version", Integer.class) : null);
    String profile = rs.getString("profile_id");
    String schemaHash = rs.getString("schema_hash");
    var pin = FILE_TABLE.equals(table) ? null : new Reference(id(profile), rs.getInt("profile_version"),
        rs.getString("unit_ref"), "sha256:" + schemaHash);
    var binding = new Binding(view.analysisId(), API_TABLE.equals(table) ? "" : rs.getString("asset_id"), profile, schemaHash,
        rs.getString("issuer"), rs.getString("tenant"), rs.getString("subject_id"),
        rs.getString("client_id"), rs.getString("mcp_workload"), rs.getString("start_ref"), rs.getString("command_key"),
        rs.getString("policy_epoch"), strings(rs, "scopes"), pin,
        API_TABLE.equals(table) ? rs.getString("discovery_kind") : null,
        API_TABLE.equals(table) ? rs.getObject("discovery_version", Integer.class) : null,
        view.tableDiscoveryVersion());
    var consent = new Consent(rs.getString("acr"), strings(rs, "amr"), rs.getLong("authenticated_at_ms"));
    return new Row(view, binding, rs.getString("issue_hash"), rs.getString("rights_hash"),
        rs.getString("policy_bundle_hash"), strings(rs, "operations"), consent,
        rs.getLong("issued_at_ms"), rs.getString("terminal_reason"));
  }

  private static List<String> strings(ResultSet rs, String column) throws SQLException {
    var array = rs.getArray(column);
    if (array == null) return null;
    try {
      return List.copyOf(Arrays.asList((String[]) array.getArray()));
    } finally {
      array.free();
    }
  }

  private void audit(Event event, String outcome, String reason) {
    var row = event.row;
    var actor = event.actor;
    db.sql("""
        insert into ouf_authorization.analysis_mandate_audit (
          installation, mandate_ref, analysis_id, generation, policy_epoch, actor_type, actor_issuer,
          actor_tenant, actor_id, operation, correlation_id, outcome, reason)
        values (:installation,:ref,:analysis,:generation,:epoch,:actorType,:actorIssuer,:actorTenant,:actor,
          :operation,:correlation,:outcome,:reason)
        """).param("installation", settings.installation())
        .param("ref", id(row == null ? event.ref : row.view().mandateRef()))
        .param("analysis", row == null ? event.analysis : row.binding().analysisId())
        .param("generation", event.generation).param("epoch", event.decided != null ? event.decided
            : row == null ? event.epoch : row.binding().policyEpoch())
        .param("actorType", actor.type()).param("actorIssuer", actor.issuer()).param("actorTenant", actor.tenant())
        .param("actor", actor.id()).param("operation", event.operation).param("correlation", id(event.correlation))
        .param("outcome", outcome).param("reason", reason).update();
  }

  private static RightsCheck acquire(Supplier<TimedEvidence> request) {
    try {
      return new RightsCheck(request.get(), null);
    } catch (Failure failure) {
      return new RightsCheck(null, failure);
    }
  }

  private record RightsCheck(TimedEvidence value, Failure failure) {
    TimedEvidence get() {
      if (failure != null) throw failure;
      return value;
    }
  }

  private static final class DeadlineClockRequired extends RuntimeException {}

  private final class Event {
    final String ref;
    final long generation;
    final String analysis;
    final String epoch;
    final String operation;
    final String correlation;
    String decided; // The version that decided the call. The registry row keeps the one of the opening.
    Actor actor = gateway;
    Row row;
    Failure failure;

    Event(String ref, long generation, String analysis, String epoch, String operation, String correlation) {
      this.ref = ref;
      this.generation = generation;
      this.analysis = analysis;
      this.epoch = epoch;
      this.operation = operation;
      this.correlation = correlation;
    }
  }
}
