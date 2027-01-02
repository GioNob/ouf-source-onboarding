package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;

import it.comune.trieste.ouf.authorization.AuthorizationPolicy;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class LocalMandatePolicy {
  private LocalMandatePolicy() {}

  // Gateway analysis_batch_protocol.OPERATIONS and TABLE_OPERATIONS.
  private record Operation(String capability, String action, String scope) {}
  private static final String SEARCH = "ouf.semantic.search";
  private static final String DISCOVERY = "ouf.semantic.discovery";
  private static final Map<String,Operation> OPERATIONS_BY_NAME = Map.of(
      "semantic.search.batch", new Operation("ouf.semantic.search.batch", "READ", SEARCH),
      "semantic.discovery.request", new Operation(DISCOVERY, "COMMAND", DISCOVERY),
      "semantic.discovery.status", new Operation("ouf.semantic.discovery.status", "READ", DISCOVERY),
      "semantic.discovery.candidates", new Operation("ouf.semantic.discovery.candidates", "READ", DISCOVERY),
      "semantic.discovery.row-classes", new Operation("ouf.semantic.discovery.row-classes", "READ", DISCOVERY),
      "semantic.discovery.assess", new Operation("ouf.semantic.discovery.assess", "COMMAND", DISCOVERY));

  /**
   * What a later policy did to the rights recorded with a mandate. {@link AuthorizationPolicyRegistry#mandateChange}
   * is the only place that tells.
   *
   *   SAME     the active policy is the recorded one: the rights are compared exactly
   *   KEPT     another version, nothing taken from this person: the call is decided on what both versions grant
   *   REDUCED  a grant is gone or has other conditions, or a new prohibition exists: RIGHTS_CHANGED
   *   UNKNOWN  the recorded version cannot be read: POLICY_CHANGED
   *
   * Nothing is stored. Each call starts again from the recorded version, so a right that comes back resumes the
   * mandate, and the calls made in between stay denied.
   */
  enum Continuity { SAME, KEPT, REDUCED, UNKNOWN }

  record Change(Continuity continuity, PolicyBundle recorded) {
    void require() {
      if (continuity == Continuity.UNKNOWN) throw new Failure(POLICY_CHANGED);
      if (continuity == Continuity.REDUCED) throw new Failure(RIGHTS_CHANGED);
    }
  }

  /**
   * The rights of this person, for these operations, have not been reduced between the two policies. Dates and names
   * of the grants do not count, nor do the grants of other people: a policy changes for many reasons. Without the
   * roles of the person (null) the grants of every role count, which can only stop more.
   */
  static boolean keeps(PolicyBundle before, Instant then, PolicyBundle now, Instant at, String tenant, String subject,
      Collection<String> roles, List<String> operations) {
    for (String name : operations) {
      var op = OPERATIONS_BY_NAME.get(name);
      if (op == null || now.capabilities().stream().noneMatch(c -> c.capabilityId().equals(op.capability())
          && c.operation().equals(op.action()) && c.requiredScope().equals(op.scope())
          && c.allowedActors().contains(PrincipalContext.ActorType.HUMAN))) return false;
      var old = rights(before, then, tenant, subject, roles, op.capability());
      var current = rights(now, at, tenant, subject, roles, op.capability());
      if (old.stream().anyMatch(g -> !denies(g) && !current.contains(g))
          || current.stream().anyMatch(g -> denies(g) && !old.contains(g))) return false;
    }
    return true;
  }

  private static boolean denies(Grant grant) {
    return grant.constraints() != null && "DENY".equals(grant.constraints().effect());
  }

  private static Set<Grant> rights(PolicyBundle bundle, Instant at, String tenant, String subject, Collection<String> roles,
      String capability) {
    return bundle.grants().stream().filter(g -> g.capabilityId().equals(capability) && g.tenantId().equals(tenant)
            && (blank(g.subjectId()) || g.subjectId().equals(subject)) && blank(g.servicePrincipalId())
            && (roles == null || g.constraints() == null || g.constraints().externalRoleRef() == null
                || roles.contains(g.constraints().externalRoleRef()))
            && !at.isBefore(g.validFrom()) && at.isBefore(g.validUntil()))
        .map(LocalMandatePolicy::right).collect(java.util.stream.Collectors.toSet());
  }

  /** The grant without its name and dates. */
  private static Grant right(Grant g) {
    return new Grant("-", g.capabilityId(), g.tenantId(), blank(g.subjectId()) ? null : g.subjectId(), null,
        g.organizationId(), Instant.EPOCH, Instant.MAX, g.constraints());
  }

  /**
   * The active policy without what the person did not have when the mandate was recorded: a grant added later is left
   * out, a prohibition of either version counts.
   */
  private static PolicyBundle common(PolicyBundle before, Instant then, PolicyBundle now, Binding binding, List<String> roles) {
    var held = new HashSet<Grant>();
    for (String name : binding.operations())
      held.addAll(rights(before, then, binding.tenant(), binding.subject(), roles, OPERATIONS_BY_NAME.get(name).capability()));
    var capabilities = held.stream().map(Grant::capabilityId).collect(java.util.stream.Collectors.toSet());
    var grants = new ArrayList<Grant>();
    for (var g : now.grants()) if (capabilities.contains(g.capabilityId()) && (denies(g) || held.contains(right(g)))) grants.add(g);
    int n = 0;
    for (var g : before.grants()) if (capabilities.contains(g.capabilityId()) && denies(g))
      grants.add(new Grant("recorded/" + n++ + "/" + g.grantId(), g.capabilityId(), g.tenantId(), g.subjectId(),
          g.servicePrincipalId(), g.organizationId(), g.validFrom(), g.validUntil(), g.constraints()));
    return new PolicyBundle(now.bundleId(), now.version(), now.publishedAt(), now.capabilities(), grants);
  }

  /** Decides one call of a recorded mandate, with the active policy and the current roles of the person. */
  static AnalysisMandateRights.Snapshot admit(PolicyBundle active, Change change, Row row, List<String> roles,
      String audience, long nowMs, CanonicalHash hashes) {
    var current = evaluate(active, row.binding(), row.consent(), roles, audience, nowMs, hashes);
    change.require();
    if (change.continuity() == Continuity.SAME) {
      AnalysisMandate.require(row.rightsHash().equals(current.rightsHash()), RIGHTS_CHANGED);
      return current;
    }
    AnalysisMandateRights.Snapshot recorded, common;
    try {
      // The recorded policy gives the recorded fingerprint only with the same roles, scope and authentication.
      recorded = evaluate(change.recorded(), row.binding(), row.consent(), roles, audience, row.issuedAtMs(), hashes);
      common = evaluate(common(change.recorded(), Instant.ofEpochMilli(row.issuedAtMs()), active, row.binding(), roles),
          row.binding(), row.consent(), roles, audience, nowMs, hashes);
    } catch (Failure notHeldBefore) {
      throw new Failure(RIGHTS_CHANGED);
    }
    AnalysisMandate.require(row.rightsHash().equals(recorded.rightsHash()), RIGHTS_CHANGED);
    return new AnalysisMandateRights.Snapshot(current.policyEpoch(), current.policyBundleHash(), common.rightsHash(),
        common.scope(), common.decisionRef(), common.acr(), common.roles(), common.validUntilMs());
  }

  private static boolean blank(String value) { return value == null || value.isBlank(); }

  static AnalysisMandateRights.Snapshot evaluate(PolicyBundle bundle, Binding binding, Consent consent,
      List<String> roles, String audience, long nowMs, CanonicalHash hashes) {
    require(consent.acr() != null && consent.amr() != null, REAUTHENTICATION_REQUIRED);
    consent.validate();
    require(validTokens(roles) && validScopes(binding.scope()), RIGHTS_EVIDENCE_INVALID);
    String epoch = epoch(bundle.bundleId(), bundle.version(), hashes);
    var claims = new PrincipalContext.IdentityClaims(Set.copyOf(roles), consent.acr(), Set.copyOf(consent.amr()),
        Instant.ofEpochMilli(consent.authenticatedAtMs()));
    var principal = new PrincipalContext(binding.subject(), binding.tenant(), PrincipalContext.ActorType.HUMAN,
        null, binding.startRef(), binding.issuer(), audience, Set.copyOf(binding.scope()), claims);
    var now = Instant.ofEpochMilli(nowMs);
    var until = now.plusMillis(EVIDENCE_MS);
    var fingerprints = new TreeMap<String,String>();
    for (String name : binding.operations()) {
      var op = OPERATIONS_BY_NAME.get(name);
      require(op != null && bundle.capabilities().stream().anyMatch(c ->
          c.capabilityId().equals(op.capability()) && c.requiredScope().equals(op.scope())), CURRENT_RIGHTS_DENIED);
      var resource = new ResourceContext("capability", binding.analysisId(), binding.tenant(), null,
          Map.of("module","SEMANTIC","operation",name,"profileId",binding.profileId(),"assetId",binding.assetId(),
              "schemaHash",binding.schemaHash(),"client",binding.client(),"workload",binding.workload()));
      var result = AuthorizationPolicy.evaluateWithGrants(bundle, principal, resource, op.capability(), op.action(), now);
      require(result.decision().allowed(), CURRENT_RIGHTS_DENIED);
      var grants = result.applicableGrants().stream().sorted(Comparator.comparing(Grant::grantId)).toList();
      fingerprints.put(name, hashes.of(List.of(name, grants)).substring(7));

      if (result.nextChange().isBefore(until)) until = result.nextChange();
    }
    var sortedRoles = sorted(roles);
    String rights = hashes.of(Map.of("acr",consent.acr(),"amr",consent.amr(),"authenticatedAtMs",consent.authenticatedAtMs(),
        "grants",fingerprints,"scope",binding.scope(),"roles",sortedRoles)).substring(7);
    return new AnalysisMandateRights.Snapshot(epoch, hashes.of(bundle).substring(7), rights, binding.scope(),
        "mandate:" + rights, consent.acr(), sortedRoles, until.toEpochMilli());
  }

  /** MCP Digest uses Go encoding/json.Marshal, including HTML escaping and lower-case hex. */
  static String epoch(String id, long version, CanonicalHash hashes) {
    var json = new StringBuilder("[\"");
    for (int i = 0; i < id.length(); i++) {
      char c = id.charAt(i);
      switch (c) {
        case '"', '\\' -> json.append('\\').append(c);
        case '\b' -> json.append("\\b");
        case '\f' -> json.append("\\f");
        case '\n' -> json.append("\\n");
        case '\r' -> json.append("\\r");
        case '\t' -> json.append("\\t");
        default -> {
          if (c < 32 || c == '<' || c == '>' || c == '&' || c == 0x2028 || c == 0x2029) {
            json.append("\\u").append(java.util.HexFormat.of().toHexDigits(c));
          } else json.append(c);
        }
      }
    }
    return hashes.ofBytes(json.append("\",").append(version).append(']').toString()
        .getBytes(StandardCharsets.UTF_8)).substring(7);
  }
}
