package it.comune.trieste.ouf.onboarding.authorization;

import java.net.URI;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ouf.authorization.analysis-mandate")
public record AnalysisMandateSettings(String installation, String issuer, String mcpWorkload, String thsClient,
                                      String gatewayCertSha256, URI rightsUri, String rightsSslBundle,
                                      @DefaultValue(AnalysisMandateSettings.DEFAULT_SKEW_MS + "") long clockSkewMs,
                                      @DefaultValue("EXTERNAL") Mode mode, Local local) {
  static final long DEFAULT_SKEW_MS=2000;
  static long checkedSkew(long ms) {
    if(ms<1 || ms>5000) throw new IllegalStateException("Invalid clock-skew-ms");
    return ms;
  }

  public enum Mode { EXTERNAL, LOCAL }

  public boolean isLocal() { return mode == Mode.LOCAL; }

  public AnalysisMandateSettings {
    checkedSkew(clockSkewMs);
    if (!AnalysisMandate.identity(installation) || !AnalysisMandate.identity(issuer)
        || !AnalysisMandate.identity(mcpWorkload) || !AnalysisMandate.identity(thsClient)
        || !AnalysisMandate.hash(gatewayCertSha256)) {
      throw new IllegalStateException("Invalid analysis mandate installation configuration");
    }
    if (mode == Mode.EXTERNAL) {
      if (local != null) throw new IllegalStateException("EXTERNAL mandate mode forbids local settings");
    } else {
      if (mode != Mode.LOCAL || rightsUri != null || rightsSslBundle != null || local == null) {
        throw new IllegalStateException("LOCAL mandate mode requires local settings and forbids rights-uri/rights-ssl-bundle");
      }
      local.validate(issuer, mcpWorkload, thsClient);
    }
  }

  public record Local(String tenant, String planClient, String audience, String operatorRole,
                      String revokeScope, @DefaultValue("kernel") String probe,
                      long freshnessMs, Keycloak keycloak) {
    private void validate(String issuer, String workload, String ths) {
      if (!AnalysisMandate.identity(tenant) || !AnalysisMandate.identity(planClient)
          || !AnalysisMandate.identity(audience) || !AnalysisMandate.token(operatorRole)
          || !AnalysisMandate.identity(revokeScope) || planClient.equals(workload) || ths.equals(workload)
          || keycloak == null || planClient.equals(keycloak.clientId()) || workload.equals(keycloak.clientId())
          || ths.equals(keycloak.clientId())) {
        throw new IllegalStateException("Incomplete LOCAL mandate IAM identity, clients or operator authority");
      }
      if (!AnalysisMandate.token(probe) || freshnessMs < 1 || freshnessMs > AnalysisMandate.EVIDENCE_MS) {
        throw new IllegalStateException("Invalid mandate sync probe or evidence lifetime");
      }
      keycloak.validate(issuer, freshnessMs);
    }
  }

  public record Keycloak(String realm, URI tokenUri, URI introspectionUri, URI usersUri,
                         String clientId, Path secretFile, String sslBundle, String tenantAttribute,
                         String actorAttribute, String scopesAttribute, String tenantClaim,
                         long timeoutMs, int maxBytes) {
    private void validate(String issuer, long freshness) {
      if (realm == null || !realm.matches("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")
          || !https(URI.create(issuer)) || !issuer.endsWith("/realms/" + realm)
          || !https(tokenUri) || !https(introspectionUri) || !https(usersUri)
          || !tokenUri.getPath().contains("/realms/" + realm + "/")
          || !introspectionUri.getPath().contains("/realms/" + realm + "/")
          || !usersUri.getPath().endsWith("/realms/" + realm + "/users")
          || tokenUri.equals(introspectionUri)) {
        throw new IllegalStateException("Invalid mandate Keycloak realm, issuer or HTTPS endpoints");
      }
      if (!AnalysisMandate.identity(clientId) || secretFile == null || !secretFile.isAbsolute()
          || !AnalysisMandate.identity(sslBundle) || !AnalysisMandate.token(tenantAttribute)
          || !AnalysisMandate.token(actorAttribute) || (scopesAttribute != null && !AnalysisMandate.token(scopesAttribute))
          || !AnalysisMandate.token(tenantClaim) || tenantAttribute.equals(actorAttribute)
          || tenantAttribute.equals(scopesAttribute) || actorAttribute.equals(scopesAttribute)) {
        throw new IllegalStateException("Missing mandate Keycloak credentials, trust or attribute mapping");
      }
      if (timeoutMs < 1 || timeoutMs > 10000 || timeoutMs > freshness || maxBytes < 512 || maxBytes > 262144) {
        throw new IllegalStateException("Invalid mandate Keycloak timeout or response size");
      }
    }

    private static boolean https(URI uri) {
      return uri != null && "https".equals(uri.getScheme()) && uri.getHost() != null
          && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
          && uri.normalize().equals(uri) && uri.getPort() != 0 && uri.getPort() <= 65535;
    }
  }
}
