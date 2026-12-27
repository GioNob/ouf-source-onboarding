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

  // An error body is short, but a number in it may be as long as the whole body: too long is a delay too.
  private static final ObjectMapper ERRORS = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
      .streamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder().maxNumberLength(65_536).build()).build());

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
    } catch (javax.net.ssl.SSLHandshakeException refused) {
      throw new Failure("SOURCE_UNAVAILABLE",null);
    } catch (javax.net.ssl.SSLException identity) {
      throw new Failure("SOURCE_RESPONSE_INVALID", null);
    } catch (IOException network) {
      throw new Failure("SOURCE_UNAVAILABLE", null);
    }
    // Decided before the body: whatever it says, or fails to say, cannot turn a wait into a refusal.
    int status = response.statusCode();
    boolean waits = RowRetry.temporary(status);
    byte[] bytes;
    var closeAtDeadline = DEADLINES.schedule(() -> {
      try { response.body().close(); } catch(IOException ignored) { /* the reading thread classifies the failure */ }
    }, Math.max(0,deadline-System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
    try (InputStream stream = response.body()) {
      bytes = bounded(stream, status == 200 ? maxBytes : 65_536, deadline);
    } catch (Failure oversized) {
      if (!waits) throw oversized;
      bytes = new byte[0];
    } catch (IOException interruptedBody) {
      if (!waits) throw new Failure("SOURCE_UNAVAILABLE", null);
      bytes = new byte[0];
    } finally {
      closeAtDeadline.cancel(false);
    }
    if (status == 200) {
      var headers = response.headers();
      return new Response(bytes, headers.firstValue("X-Ouf-Source-Schema-Version").orElse(null),
          headers.firstValue("X-Ouf-Source-Epoch").orElse(null),
          "true".equals(headers.firstValue("X-Ouf-Catalog-Filtered").orElse(null)));
    }
    String code = null;
    String reason = null, schemaVersion = null, epoch = null;
    Duration retryAfter = Duration.ofSeconds(RowRetry.hint(response.headers().allValues("Retry-After")));
    try {
      JsonNode error = ERRORS.readTree(bytes);
      if (error != null && error.path("code").isTextual()) code = error.get("code").textValue();
      if (error!=null) {
        reason=SourceApiSchema.text(error,"reason");
        schemaVersion=SourceApiSchema.text(error,"schemaVersion");
        epoch=SourceApiSchema.text(error,"epoch");
      }
      if (error != null) retryAfter = Duration.ofSeconds(Math.max(retryAfter.toSeconds(),RowRetry.hint(error.path("retryAfter"))));
    } catch (IOException | RuntimeException unreadable) {
      // An untyped error uses the HTTP fallback from contract §2.2.
    }
    // Of all the answers of the source that the Gateway reports with 502, a person can act only on this one, during the wait.
    if (waits) throw new Failure(status == 429 ? "SOURCE_RATE_LIMITED" : "SOURCE_UNAVAILABLE", retryAfter,
        Failure.CREDENTIAL_REJECTED.equals(code) ? code : null, schemaVersion, epoch, status);
    if (code == null || !Failure.CODES.contains(code)) code = "SOURCE_RESPONSE_INVALID";
    throw new Failure(code, retryAfter, reason, schemaVersion, epoch);
  }

  // The identity provider rotates the file: until it is there, whole, the reading waits.
  private String token() {
    try {
      String value = Files.readString(tokenFile).strip();
      if (value.isEmpty() || value.contains("\n")) throw new Failure("SOURCE_UNAVAILABLE",null);
      return value;
    } catch (IOException unavailable) {
      throw new Failure("SOURCE_UNAVAILABLE",null);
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
