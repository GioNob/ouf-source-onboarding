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
import java.util.Comparator;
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

  static AnalysisMandateRights.Snapshot evaluate(PolicyBundle bundle, Binding binding, Consent consent,
      List<String> roles, String audience, long nowMs, CanonicalHash hashes) {
    require(consent.acr() != null && consent.amr() != null, REAUTHENTICATION_REQUIRED);
    consent.validate();
    require(validTokens(roles) && validScopes(binding.scope()), RIGHTS_EVIDENCE_INVALID);
    String epoch = epoch(bundle.bundleId(), bundle.version(), hashes);
    require(binding.policyEpoch().equals(epoch), POLICY_EPOCH_CHANGED);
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
