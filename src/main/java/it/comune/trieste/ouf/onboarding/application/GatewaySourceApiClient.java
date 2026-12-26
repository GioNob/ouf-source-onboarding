package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Workload client of the Gateway fetch route. One attempt, no redirects, bounded bytes and one deadline.
 * Retries and budgets stay with the caller (ouf.source-api.v1 §2.2). The bearer is the Onboarding workload
 * token read from a file; it never appears in errors or logs.
 */
public class GatewaySourceApiClient implements SourceApiFetchPort {
  private static final java.util.concurrent.ScheduledThreadPoolExecutor DEADLINES = deadlines();
  private static java.util.concurrent.ScheduledThreadPoolExecutor deadlines() {
    var executor = new java.util.concurrent.ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("source-api-deadline").factory());
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }
  // What the source itself has answered. The Gateway reports it with 502, and repeating the request changes nothing.
  private static final java.util.Set<String> ANSWERED = java.util.Set.of("SOURCE_CREDENTIAL_REJECTED",
      "SOURCE_RESPONSE_TOO_LARGE", "SOURCE_RESPONSE_INVALID");
  private final ObjectMapper json;
  private final URI endpoint;
  private final Path tokenFile;
  private final Duration timeout;
  private final int maxBytes;
  private final HttpClient http;

  public GatewaySourceApiClient(ObjectMapper json, String baseUrl, String path, Path tokenFile, Duration timeout, int maxBytes) {
    if (baseUrl == null || baseUrl.isBlank() || path == null || !path.startsWith("/"))
      throw new IllegalStateException("ONB_API_FETCH_UNCONFIGURED");
    if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(60)) > 0 || maxBytes < 1 || maxBytes > 50_000_000)
      throw new IllegalStateException("ONB_API_FETCH_LIMITS_INVALID");
    this.json = json.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    this.endpoint = URI.create(baseUrl.replaceFirst("/+$", "") + path);
    this.tokenFile = tokenFile;
    this.timeout = timeout;
    this.maxBytes = maxBytes;
    this.http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(timeout).build();
  }

  @Override public Response fetch(String bindingRef, Map<String,Object> parameters, String correlationId) {
    var body = new LinkedHashMap<String,Object>();
    body.put("bindingRef", bindingRef);
    body.put("parameters", parameters);
    body.put("correlationId", correlationId == null ? UUID.randomUUID().toString() : correlationId);
    return post(endpoint, body);
  }

  @Override public Map<String,Object> control(String operation, Map<String,Object> arguments) {
    var path = switch (operation) {
      case "resolve" -> "/internal/sources/v1/registration/resolve";
      case "confirm" -> "/internal/sources/v1/registration/confirm";
      case "quota" -> "/internal/sources/v1/quota";
      default -> throw new Failure("SOURCE_REQUEST_INVALID", null);
    };
    try {
      var response = post(endpoint.resolve(path), arguments);
      return json.readerForMapOf(Object.class).readValue(response.body());
    } catch (IOException malformed) {
      throw new Failure("SOURCE_RESPONSE_INVALID", null);
    }
  }

  private Response post(URI destination, Map<String,Object> body) {
    long deadline = System.nanoTime() + timeout.toNanos();
    String bearer = token();
    HttpResponse<InputStream> response;
    try {
      byte[] payload=json.writeValueAsBytes(body);
      long remaining=deadline-System.nanoTime();
      if (remaining<=0) throw new Failure("SOURCE_UNAVAILABLE",null);
      var request = HttpRequest.newBuilder(destination).timeout(Duration.ofNanos(remaining))
          .header("Content-Type", "application/json").header("Accept", "application/json")
          .header("Authorization", "Bearer " + bearer)
          .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
      response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new Failure("SOURCE_REQUEST_REJECTED", null);
    } catch (javax.net.ssl.SSLException identity) {
      throw new Failure("SOURCE_RESPONSE_INVALID", null);
    } catch (IOException network) {
      throw new Failure("SOURCE_UNAVAILABLE", null);
    }
    byte[] bytes;
    var closeAtDeadline = DEADLINES.schedule(() -> {
      try { response.body().close(); } catch(IOException ignored) { /* the reading thread classifies the failure */ }
    }, Math.max(0,deadline-System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
    try (InputStream stream = response.body()) {
      try { bytes = bounded(stream, response.statusCode() == 200 ? maxBytes : 65_536, deadline); }
      catch (Failure oversized) {
        if (!RowRetry.serverError(response.statusCode())) throw oversized;
        bytes = new byte[0];
      }
    } catch (IOException interruptedBody) {
      throw new Failure("SOURCE_UNAVAILABLE", null);
    } finally {
      closeAtDeadline.cancel(false);
    }
    if (response.statusCode() == 200) {
      var headers = response.headers();
      return new Response(bytes, headers.firstValue("X-Ouf-Source-Schema-Version").orElse(null),
          headers.firstValue("X-Ouf-Source-Epoch").orElse(null),
          "true".equals(headers.firstValue("X-Ouf-Catalog-Filtered").orElse(null)));
    }
    String code = null;
    String reason = null, schemaVersion = null, epoch = null;
    Duration retryAfter = Duration.ofSeconds(RowRetry.hint(response.headers().allValues("Retry-After")));
    try {
      JsonNode error = json.readTree(bytes);
      if (error != null && error.path("code").isTextual()) code = error.get("code").textValue();
      if (error!=null) {
        reason=SourceApiSchema.text(error,"reason");
        schemaVersion=SourceApiSchema.text(error,"schemaVersion");
        epoch=SourceApiSchema.text(error,"epoch");
      }
      if (error != null && error.path("retryAfter").canConvertToLong() && error.get("retryAfter").asLong() > 0)
        retryAfter = Duration.ofSeconds(Math.max(retryAfter==null?0:retryAfter.toSeconds(),error.get("retryAfter").asLong()));
    } catch (IOException | RuntimeException unreadable) {
      // An untyped error uses the HTTP fallback from contract §2.2.
    }
    if (RowRetry.serverError(response.statusCode()) && !(response.statusCode()==502 && code!=null && ANSWERED.contains(code)))
      code="SOURCE_UNAVAILABLE";
    if (code == null || !Failure.CODES.contains(code)) {
      code = switch (response.statusCode()) {
        case 429 -> "SOURCE_RATE_LIMITED";
        default -> "SOURCE_RESPONSE_INVALID";
      };
    }
    throw new Failure(code, retryAfter, reason, schemaVersion, epoch);
  }

  private String token() {
    try {
      String value = Files.readString(tokenFile).strip();
      if (value.isEmpty() || value.contains("\n")) throw new Failure("SOURCE_ADMISSION_DENIED",null);
      return value;
    } catch (IOException unavailable) {
      throw new Failure("SOURCE_ADMISSION_DENIED",null);
    }
  }


  /** Counts actual bytes, chunked or not, against the limit and the overall deadline. */
  private static byte[] bounded(InputStream stream, int limit, long deadline) throws IOException {
    var out = new ByteArrayOutputStream();
    byte[] buffer = new byte[16_384];
    for (;;) {
      if (System.nanoTime() - deadline >= 0) throw new IOException("deadline");
      int count = stream.read(buffer, 0, (int)Math.min(buffer.length, (long)limit + 1 - out.size()));
      if (System.nanoTime() - deadline >= 0) throw new IOException("deadline");
      if (count < 0) return out.toByteArray();
      out.write(buffer, 0, count);
      if (out.size() > limit) throw new Failure("SOURCE_RESPONSE_TOO_LARGE", null);
    }
  }
}
