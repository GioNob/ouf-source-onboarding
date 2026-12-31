package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.onboarding.application.RowRetry;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import it.comune.trieste.ouf.onboarding.application.Configured;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;

final class KeycloakMandateIam implements MandateIam, Configured.Owner {
  private final AnalysisMandateSettings settings;
  private final AnalysisMandateSettings.Keycloak config;
  private final ObjectReader reader;
  private final Configured<HttpClient> http;
  private final Configured<String> basic;
  private final UnaryOperator<URI> endpoint;
  private final Semaphore lookups = new Semaphore(8);
  private final Semaphore revocations = new Semaphore(2);

  KeycloakMandateIam(AnalysisMandateSettings settings, ObjectMapper json, SslBundles bundles) {
    this(settings, json, client(settings.local().keycloak(), bundles), UnaryOperator.identity());
  }

  // The bundle must be declared. The files it names are read at the first use.
  private static Configured<HttpClient> client(AnalysisMandateSettings.Keycloak config, SslBundles bundles) {
    bundles.getBundle(config.sslBundle());
    var client = Configured.once("CURRENT_RIGHTS", () -> client(config, bundles.getBundle(config.sslBundle())));
    bundles.addBundleUpdateHandler(config.sslBundle(), updated -> client.invalidate());
    return client;
  }

  private static HttpClient client(AnalysisMandateSettings.Keycloak config, SslBundle bundle) {
    if (bundle.getStores().getTrustStore() == null) {
      throw new IllegalStateException("Mandate IAM requires explicit TLS trust anchors");
    }
    return HttpClient.newBuilder().sslContext(bundle.createSslContext())
        .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofMillis(config.timeoutMs())).build();
  }

  KeycloakMandateIam(AnalysisMandateSettings settings, ObjectMapper json, HttpClient http, UnaryOperator<URI> endpoint) {
    this(settings, json, Configured.once("CURRENT_RIGHTS", () -> http), endpoint);
  }

  private KeycloakMandateIam(AnalysisMandateSettings settings, ObjectMapper json, Configured<HttpClient> http,
                             UnaryOperator<URI> endpoint) {
    this.settings = settings;
    this.config = settings.local().keycloak();
    this.reader = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    this.http = http;
    this.endpoint = endpoint;
    this.basic = Configured.each("CURRENT_RIGHTS", this::basic);
  }

  @Override public List<Configured<?>> configured() {
    return List.of(basic, http);
  }

  /** Never a right granted without them: either a wait, or an error of the installation. */
  static <T> T needed(Configured<T> value) {
    try {
      return value.get();
    } catch (DomainFailure missing) {
      if (missing.properties().get("retryAfter") instanceof Number seconds) {
        throw new Failure(CURRENT_RIGHTS_UNAVAILABLE, seconds.toString());
      }
      throw new Failure(RIGHTS_EVIDENCE_INVALID);
    }
  }

  @Override public Person current(String subject, String tenant, List<String> scopes) {
    require(settings.local().tenant().equals(tenant), CURRENT_RIGHTS_DENIED);
    require(lookups.tryAcquire(), CURRENT_RIGHTS_UNAVAILABLE);
    try {
      return person(subject, tenant, scopes);
    } finally {
      lookups.release();
    }
  }

  @Override public Authentication authenticate(String bearer) {
    require(bearer != null && bearer.length() <= 8192 && bearer.matches("(?i:Bearer) [A-Za-z0-9._~+/-]+=*"),
        HUMAN_AUTHENTICATION_REQUIRED);
    require(revocations.tryAcquire(), CURRENT_RIGHTS_UNAVAILABLE);
    try {
      var token = post(config.introspectionUri(), "token=" + form(bearer.substring(7)) + "&token_type_hint=access_token");
      require(token.path("active").isBoolean(), RIGHTS_EVIDENCE_INVALID);
      require(token.path("active").booleanValue(), HUMAN_AUTHENTICATION_REQUIRED);
      String subject = token.path("sub").textValue();
      String client = token.path("client_id").textValue();
      String tenant = token.path(config.tenantClaim()).textValue();
      var exp = token.path("exp");
      require(settings.issuer().equals(token.path("iss").textValue()) && settings.local().tenant().equals(tenant)
          && identity(subject) && identity(client) && audience(token.path("aud"))
          && (!token.has("azp") || client.equals(token.path("azp").textValue()))
          && "Bearer".equalsIgnoreCase(token.path("token_type").textValue())
          && exp.isIntegralNumber() && exp.canConvertToLong() && exp.longValue() > 0
          && exp.longValue() <= Long.MAX_VALUE / 1000, REVOCATION_DENIED);
      long until = exp.longValue() * 1000;
      require(until > System.currentTimeMillis(), HUMAN_AUTHENTICATION_REQUIRED);
      String scope = token.path("scope").textValue();
      var scopes = scope == null || scope.isEmpty() ? List.<String>of() : List.of(scope.split(" ", -1));
      require(scopes.isEmpty() || validScopes(scopes), REVOCATION_DENIED);
      return new Authentication(person(subject, tenant, List.of()), client, scopes, until);
    } finally {
      revocations.release();
    }
  }

  private boolean audience(JsonNode aud) {
    String expected = settings.local().audience();
    if (aud.isTextual()) return expected.equals(aud.textValue());
    if (!aud.isArray()) return false;
    boolean match = false;
    for (var item : aud) {
      if (!item.isTextual()) return false;
      match |= expected.equals(item.textValue());
    }
    return match;
  }

  private Person person(String subject, String tenant, List<String> scopes) {
    require(identity(subject) && !subject.equals(".") && !subject.equals("..") && !subject.contains("/")
        && !subject.contains("\\") && !subject.contains("%"), CURRENT_RIGHTS_DENIED);
    var credentials = post(config.tokenUri(), "grant_type=client_credentials");
    var access = credentials.path("access_token").textValue();
    require("Bearer".equalsIgnoreCase(credentials.path("token_type").textValue()) && access != null
        && access.length() <= 16384 && access.matches("[A-Za-z0-9._~+/-]+=*"), RIGHTS_EVIDENCE_INVALID);
    String path = config.usersUri() + "/" + form(subject);
    var user = get(path, access, true);
    require(subject.equals(user.path("id").textValue()) && !user.hasNonNull("serviceAccountClientId"),
        CURRENT_RIGHTS_DENIED);
    require(user.path("enabled").isBoolean(), RIGHTS_EVIDENCE_INVALID);
    require(user.path("enabled").booleanValue(), PRINCIPAL_INACTIVE);
    var attributes = user.path("attributes");
    require(single(attributes.path(config.tenantAttribute()), tenant)
        && single(attributes.path(config.actorAttribute()), "HUMAN"), CURRENT_RIGHTS_DENIED);
    if (config.scopesAttribute() != null && !scopes.isEmpty()) {
      var allowed = attributes.path(config.scopesAttribute());
      require(allowed.isArray(), RIGHTS_CHANGED);
      var current = new ArrayList<String>();
      allowed.forEach(item -> current.add(item.textValue()));
      require(validScopes(current) && current.containsAll(scopes), RIGHTS_CHANGED);
    }
    var effective = get(path + "/role-mappings/realm/composite", access, false);
    require(effective.isArray() && effective.size() <= 32, RIGHTS_EVIDENCE_INVALID);
    var roles = new ArrayList<String>();
    for (var role : effective) {
      require(!role.has("clientRole") || role.path("clientRole").isBoolean() && !role.path("clientRole").booleanValue(),
          RIGHTS_EVIDENCE_INVALID);
      roles.add(role.path("name").textValue());
    }
    require(validTokens(roles), RIGHTS_EVIDENCE_INVALID);
    return new Person(subject, tenant, sorted(roles));
  }

  private static boolean single(JsonNode attribute, String expected) {
    return attribute.isArray() && attribute.size() == 1 && expected.equals(attribute.get(0).textValue());
  }

  private static String form(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

  private String basic() {
    String secret = new String(Configured.bytes(config.secretFile(), 4096), StandardCharsets.UTF_8).replaceFirst("\\r?\\n\\z", "");
    if (!secret.matches("[!-~]+")) throw new IllegalArgumentException("Invalid mandate IAM client credential");
    String pair = form(config.clientId()) + ":" + form(secret);
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.US_ASCII));
  }

  private JsonNode post(URI uri, String body) {
    return send(HttpRequest.newBuilder(endpoint.apply(uri)).header("Authorization", needed(basic))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(body)), false);
  }

  private JsonNode get(String path, String access, boolean user) {
    return send(HttpRequest.newBuilder(endpoint.apply(URI.create(path)))
        .header("Authorization", "Bearer " + access).GET(), user);
  }

  /** Never a stored answer. An origin may omit Date: the time of receipt then stands for it (RFC 9110, 6.6.1). */
  static boolean fresh(HttpHeaders headers, long before, long now, long skew) {
    var dates = headers.allValues("Date");
    if (dates.size() > 1 || !headers.allValues("Age").stream().allMatch("0"::equals)) return false;
    if (dates.isEmpty()) return true;
    try {
      long date = ZonedDateTime.parse(dates.getFirst(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
      return date + 999 >= before - skew && date <= now + skew;
    } catch (DateTimeParseException invalid) {
      return false;
    }
  }

  private JsonNode send(HttpRequest.Builder request, boolean user) {
    var body = new ByteArrayOutputStream();
    var message = request.header("Accept","application/json").header("Cache-Control","no-cache, no-store")
        .timeout(Duration.ofMillis(config.timeoutMs())).build();
    long before = System.currentTimeMillis();
    var pending = needed(http).sendAsync(message, info -> HttpResponse.BodySubscribers.ofByteArrayConsumer(
        chunk -> chunk.ifPresent(bytes -> {
          require(bytes.length <= config.maxBytes() - body.size(), RIGHTS_EVIDENCE_INVALID);
          body.writeBytes(bytes);
        })));
    HttpResponse<Void> response;
    try {
      response = pending.get(config.timeoutMs(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      pending.cancel(true);
      throw new Failure(CURRENT_RIGHTS_UNAVAILABLE);
    } catch (TimeoutException timeout) {
      pending.cancel(true);
      throw new Failure(CURRENT_RIGHTS_UNAVAILABLE);
    } catch (ExecutionException failed) {
      if (RowRetry.interruptedTransport(failed)) throw new Failure(CURRENT_RIGHTS_UNAVAILABLE);
      throw new Failure(RIGHTS_EVIDENCE_INVALID);
    }
    int status = response.statusCode();
    var headers = response.headers();
    if (RowRetry.temporary(status)) {
      throw new Failure(CURRENT_RIGHTS_UNAVAILABLE, headers.firstValue("Retry-After")
          .filter(AnalysisMandateRights::validRetryAfter).orElse(null));
    }
    if (status == 404 && user) throw new Failure(PRINCIPAL_INACTIVE);
    if (status == 401 || status == 403) throw new Failure(CURRENT_RIGHTS_DENIED);
    require(status == 200 && fresh(headers, before, System.currentTimeMillis(), settings.clockSkewMs()), RIGHTS_EVIDENCE_INVALID);
    try {
      JsonNode value = reader.readTree(body.toByteArray());
      require(value != null && (value.isArray() || value.isObject()), RIGHTS_EVIDENCE_INVALID);
      return value;
    } catch (IOException invalid) {
      throw new Failure(RIGHTS_EVIDENCE_INVALID);
    }
  }
}
