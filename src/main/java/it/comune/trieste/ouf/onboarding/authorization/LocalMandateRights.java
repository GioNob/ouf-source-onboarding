package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;

import it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.Instant;
import java.util.function.LongSupplier;

final class LocalMandateRights implements MandateAuthority {
  private final AnalysisMandateSettings settings;
  private final MandateIam iam;
  private final MandateClock clock;
  private final AuthorizationPolicyRegistry policies;
  private final CanonicalHash hashes;

  LocalMandateRights(AnalysisMandateSettings settings, MandateIam iam, MandateClock clock,
                     AuthorizationPolicyRegistry policies, CanonicalHash hashes) {
    this.settings = settings;
    this.iam = iam;
    this.clock = clock;
    this.policies = policies;
    this.hashes = hashes;
  }

  public TimedEvidence fetchClock() { return new LocalEvidence(clock.start(), null, null); }

  public TimedEvidence fetch(Binding binding, long version, long generation, String action, Admit dispatch, String bearer) {
    var sample = clock.start();
    var local = settings.local();
    require(binding.issuer().equals(settings.issuer()) && binding.tenant().equals(local.tenant())
        && binding.workload().equals(settings.mcpWorkload()), MANDATE_BINDING_MISMATCH);
    if ("revoke".equals(action)) {
      var authentication = iam.authenticate(bearer);
      var actor = authentication.person();
      require(actor.tenant().equals(binding.tenant()) && identity(actor.subject()) && validTokens(actor.roles())
          && (binding.subject().equals(actor.subject()) && local.planClient().equals(authentication.client())
              || settings.thsClient().equals(authentication.client()) && actor.roles().contains(local.operatorRole())
                  && authentication.scopes().contains(local.revokeScope())), REVOCATION_DENIED);
      return new LocalEvidence(sample, actor, authentication);
    }
    require("issue".equals(action) || "dispatch".equals(action), OPERATION_DENIED);
    require(binding.client().equals(local.planClient()), MANDATE_BINDING_MISMATCH);
    var person = iam.current(binding.subject(), binding.tenant(), binding.scope());
    require(binding.subject().equals(person.subject()) && binding.tenant().equals(person.tenant()), CURRENT_RIGHTS_DENIED);
    return new LocalEvidence(sample, person, null);
  }

  final class LocalEvidence implements TimedEvidence {
    private final MandateClock.Sample sample;
    private final MandateIam.Person person;
    private final MandateIam.Authentication authentication;

    LocalEvidence(MandateClock.Sample sample, MandateIam.Person person, MandateIam.Authentication authentication) {
      this.sample = sample;
      this.person = person;
      this.authentication = authentication;
    }

    public long validUntilMs() { return sample.deadline(); }

    void requireCertainDeadline(long expiresAtMs) { sample.requireCertainDeadline(expiresAtMs); }

    public long check(Long writerMs, long skewMs) {
      long now = sample.verify(writerMs);
      if (authentication != null) require(now < authentication.expiresAtMs(), HUMAN_AUTHENTICATION_REQUIRED);
      return now;
    }

    Actor revoker() {
      require(authentication != null, REVOCATION_DENIED);
      return new Actor("HUMAN", settings.issuer(), person.tenant(), person.subject());
    }

    /**
     * Consent is given under the active policy. Only a renewal may name an earlier version, the one that names the
     * analysis, if the rights of the mandate that it replaces are all still there.
     */
    AnalysisMandateRights.Snapshot issue(Binding binding, Proof proof, Row previous, LongSupplier writer) {
      var active = lock(proof, writer);
      boolean current = binding.policyEpoch().equals(LocalMandatePolicy.epoch(active.bundleId(), active.version(), hashes));
      require(current || previous != null && previous.binding().policyEpoch().equals(binding.policyEpoch()), POLICY_EPOCH_CHANGED);
      var snapshot = LocalMandatePolicy.evaluate(active, binding, proof.consent(), person.roles(), settings.local().audience(),
          sample.earliestMs(), hashes);
      if (!current) change(active, previous).require();
      return snapshot;
    }

    /** Names the version that decides before deciding, so that the audit of a denial has it too. */
    AnalysisMandateRights.Snapshot admit(Row row, LongSupplier writer, java.util.function.Consumer<String> decided) {
      var active = lock(null, writer);
      decided.accept(LocalMandatePolicy.epoch(active.bundleId(), active.version(), hashes));
      return LocalMandatePolicy.admit(active, change(active, row), row, person.roles(), settings.local().audience(),
          sample.earliestMs(), hashes);
    }

    private LocalMandatePolicy.Change change(PolicyBundle active, Row row) {
      return policies.mandateChange(active, row, Instant.ofEpochMilli(sample.earliestMs()), person.roles());
    }

    private PolicyBundle lock(Proof proof, LongSupplier writer) {
      require(person != null && authentication == null, RIGHTS_EVIDENCE_INVALID);
      var active = policies.lockMandatePolicy();
      if (proof != null) sample.gateway(proof.observedAtMs());
      // Decisions start at the earliest supported instant. The registry checks the next change against the latest.
      sample.verify(writer.getAsLong());
      return active;
    }
  }
}
