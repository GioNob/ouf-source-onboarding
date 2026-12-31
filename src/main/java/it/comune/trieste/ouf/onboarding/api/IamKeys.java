package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
  private record Verified(JwtDecoder decoder, JWKSet keys, Instant expires) {}
  private volatile Verified active;
  private final Clock clock;
  private final Duration maxAge;
  private java.util.function.Consumer<JsonNode> registration = ignored -> {};
  private volatile String function = "IAM";

  IamKeys(String issuer, String audience, Clock clock, Duration maxAge) {
    this(issuer, audience, clock, new Transport(clock), maxAge);
  }

  IamKeys(String issuer, String audience, Clock clock, Fetch fetch) {
    this(issuer, audience, clock, fetch, Duration.ofMinutes(15));
  }

  IamKeys(String issuer, String audience, Clock clock, Fetch fetch, Duration maxAge) {
    if (!maxAge.isPositive()) throw new IllegalStateException("IAM key max age must be positive");
    this.clock = clock;
    this.maxAge = maxAge;
    this.issuer = endpoint(issuer);
    if (issuer.contains("?")) throw new IllegalStateException("Invalid IAM issuer");
    this.audience = audience;
    this.fetch = fetch;
    check = new StartupCheck("IAM", clock, 60, this::refresh);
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
    try {
      loadKeys();
    } catch (StartupCheck.Waiting unavailable) {
      throw unavailable;
    } catch (RuntimeException invalid) {
      // Verified keys keep their own expiry: whoever can falsify an answer can also block it, so closing early protects nobody.
      if (invalid instanceof StartupCheck.Invalid response) throw response;
      throw new StartupCheck.Invalid();
    }
  }

  private void loadKeys() {
    function = "IAM";
    var document = fetch.get(issuer.replaceFirst("/$", "") + "/.well-known/openid-configuration");
    if (!issuer.equals(document.path("issuer").asText())) throw new IllegalStateException("IAM issuer mismatch");
    function = "IAM_PUBLIC_KEYS";
    var keys = fetch.get(providerEndpoint(document.path("jwks_uri").asText()));

    try {
      var set = JWKSet.parse(keys.toString());
      var signing = new JWKSet(set.getKeys().stream().filter(k -> k instanceof RSAKey && !k.isPrivate()
          && (k.getKeyUse() == null || KeyUse.SIGNATURE.equals(k.getKeyUse()))
          && (k.getAlgorithm() == null || "RS256".equals(k.getAlgorithm().getName()))).toList());
      if (signing.isEmpty()) {
        // The verified issuer itself says that no key can sign any more.
        active = null;
        throw new IllegalStateException("IAM signing key missing");
      }
      var decoder = NimbusJwtDecoder.withJwkSource(new ImmutableJWKSet<>(signing)).build();
      decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer),
          IamSecurityConfiguration.requiredAudienceValidator(audience)));
      function = "IAM";
      registration.accept(document);
      active = new Verified(decoder, signing, clock.instant().plus(maxAge));
    } catch (java.text.ParseException invalid) {
      throw new IllegalStateException("Invalid IAM public keys");
    }
  }

  private Verified usable() {
    var snapshot = active;
    return snapshot != null && clock.instant().isBefore(snapshot.expires()) ? snapshot : null;
  }

  boolean ready() { return usable() != null; }

  @Override public Jwt decode(String token) {
    var snapshot = usable();
    if (snapshot == null) throw new JwtException("IAM unavailable");
    try {
      return snapshot.decoder().decode(token);
    } catch (JwtException rejected) {
      try {
        var header = com.nimbusds.jwt.SignedJWT.parse(token).getHeader();
        var kid = header.getKeyID();
        if (kid != null && !kid.isBlank() && snapshot.keys().getKeyByKeyId(kid) == null)
          check.requestRefresh();
      } catch (java.text.ParseException ignored) { }
      throw rejected;
    }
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
        if (status != 200) {
          var now = clock.instant();
          var until = now.plusSeconds(RowRetry.hint(response.headers("Retry-After"), now));
          if (RowRetry.temporary(status)) throw new StartupCheck.Waiting(until);
          throw new StartupCheck.Invalid(until);
        }
        body = response.body().byteStream().readNBytes(1048577);
      } catch (javax.net.ssl.SSLHandshakeException refused) {
        throw new StartupCheck.Waiting(refused);
      } catch (javax.net.ssl.SSLException invalid) {
        throw new StartupCheck.Invalid(invalid);
      } catch (IOException | NumberFormatException unavailable) {
        throw new StartupCheck.Waiting(unavailable);
      }
      try {
        if (body.length <= 1048576) return json.readTree(body);
      } catch (IOException ignored) { }
      throw new IllegalStateException("Invalid IAM document");
    }
  }
}
