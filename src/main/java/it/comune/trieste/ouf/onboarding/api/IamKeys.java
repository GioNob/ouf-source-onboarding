package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;

/** Only the observer fetches OIDC metadata and public keys, including on key rotation. */
final class IamKeys implements JwtDecoder {
  interface Fetch { JsonNode get(String url); }
  private final String issuer;
  private final String audience;
  private final Fetch fetch;
  final StartupCheck check;
  private volatile JwtDecoder active;
  private java.util.function.Consumer<JsonNode> registration = ignored -> {};
  private volatile String function = "IAM";

  IamKeys(String issuer, String audience) {
    this(issuer, audience, Clock.systemUTC(), new Transport(Clock.systemUTC()));
  }

  IamKeys(String issuer, String audience, Clock clock, Fetch fetch) {
    this.issuer = endpoint(issuer);
    if (issuer.contains("?")) throw new IllegalStateException("Invalid IAM issuer");
    this.audience = audience;
    this.fetch = fetch;
    check = new StartupCheck(clock, 60, this::refresh);
  }

  String function() { return function; }
  void onDiscovery(java.util.function.Consumer<JsonNode> registration) { this.registration = registration; }

  private static String endpoint(String value) {
    try {
      var uri = URI.create(value);
      if (uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null
          && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) return value;
    } catch (IllegalArgumentException ignored) { }
    throw new IllegalStateException("Invalid IAM endpoint");
  }

  String providerEndpoint(String value) {
    if (issuer.startsWith("https:") && !value.startsWith("https:"))
      throw new IllegalStateException("IAM endpoint requires HTTPS");
    return endpoint(value);
  }

  private void refresh() {
    function = "IAM";
    var document = fetch.get(issuer.replaceFirst("/$", "") + "/.well-known/openid-configuration");
    if (!issuer.equals(document.path("issuer").asText())) throw new IllegalStateException("IAM issuer mismatch");
    function = "IAM_PUBLIC_KEYS";
    var keys = fetch.get(providerEndpoint(document.path("jwks_uri").asText()));
    if (keys.path("keys").isArray() && keys.path("keys").isEmpty()) throw new StartupCheck.Waiting();
    try {
      var set = JWKSet.parse(keys.toString());
      if (set.getKeys().stream().noneMatch(k -> k instanceof RSAKey && !k.isPrivate()
          && (k.getKeyUse() == null || KeyUse.SIGNATURE.equals(k.getKeyUse()))
          && (k.getAlgorithm() == null || "RS256".equals(k.getAlgorithm().getName()))))
        throw new IllegalStateException("IAM signing key missing");
      var decoder = NimbusJwtDecoder.withJwkSource(new ImmutableJWKSet<>(set.toPublicJWKSet())).build();
      decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer),
          IamSecurityConfiguration.requiredAudienceValidator(audience)));
      registration.accept(document);
      active = decoder;
    } catch (java.text.ParseException invalid) {
      throw new IllegalStateException("Invalid IAM public keys");
    }
  }

  @Override public Jwt decode(String token) {
    if (check.state() != StartupCheck.State.READY) throw new JwtException("IAM unavailable");
    return active.decode(token);
  }

  record Transport(Clock clock, OkHttpClient client, ObjectMapper json) implements Fetch {
    Transport(Clock clock) {
      this(clock, new OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).followRedirects(false)
          .retryOnConnectionFailure(false).build(), new ObjectMapper());
    }

    @Override public JsonNode get(String url) {
      byte[] body;
      try (var response = client.newCall(new Request.Builder().url(url).build()).execute()) {
        int status = response.code();
        if (RowRetry.temporary(status)) {
          var now = clock.instant();
          throw new StartupCheck.Waiting(now.plusSeconds(RowRetry.hint(response.headers("Retry-After"), now)));
        }
        if (status != 200) throw new IllegalStateException("IAM discovery refused HTTP " + status);
        body = response.body().byteStream().readNBytes(1048577);
      } catch (javax.net.ssl.SSLPeerUnverifiedException invalid) {
        throw new IllegalStateException("Invalid IAM TLS identity");
      } catch (javax.net.ssl.SSLHandshakeException handshake) {
        if (handshake.getCause() instanceof java.security.cert.CertificateException)
          throw new IllegalStateException("Invalid IAM TLS certificate");
        throw new StartupCheck.Waiting();
      } catch (IOException | NumberFormatException unavailable) {
        throw new StartupCheck.Waiting();
      }
      try {
        if (body.length <= 1048576) return json.readTree(body);
      } catch (IOException ignored) { }
      throw new IllegalStateException("Invalid IAM document");
    }
  }
}
