package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.web.util.UriComponentsBuilder;

/** Transport for the table review. Owner routes and resource budgets are installation settings. */
final class TableReviewOwner {
  // MCP sizes command receipts independently from the 8 KiB table page.
  private static final int MCP_RECEIPT_BYTES = 128 * 1024;
  static final String MCP_PATH = "/api/internal/v1/mcp/table-review";

  @ConfigurationProperties("ouf.workflow.table-review")
  public record Settings(URI mcpUrl,
      @DefaultValue("PT3S") Duration connectTimeout, @DefaultValue("PT15S") Duration requestTimeout,
      @DefaultValue("8") int pageColumns, @DefaultValue("8192") int pageBytes,
      @DefaultValue("8192") int commandBytes, @DefaultValue("8388608") int semanticReadBytes,
      @DefaultValue("61440") int semanticDecisionBytes) {
    public Settings {
      if (mcpUrl == null || mcpUrl.getHost() == null || !Set.of(MCP_PATH, MCP_PATH + "/").contains(mcpUrl.getRawPath()))
        throw new IllegalArgumentException("THS_TABLE_REVIEW_OWNER_URL_INVALID");
      WorkflowThsApi.gatewayOrigin(mcpUrl.resolve("/").toString());
      if (mcpUrl.getRawQuery() != null || mcpUrl.getRawFragment() != null)
        throw new IllegalArgumentException("THS_TABLE_REVIEW_OWNER_URL_INVALID");
      if (connectTimeout.isNegative() || connectTimeout.isZero()
          || requestTimeout.compareTo(connectTimeout) < 0 || requestTimeout.compareTo(Duration.ofMinutes(1)) > 0
          || !bounded(pageColumns, 8) || !bounded(pageBytes, 8192) || !bounded(commandBytes, 8192)
          || !bounded(semanticReadBytes, 8 * 1024 * 1024) || !bounded(semanticDecisionBytes, 60 * 1024))
        throw new IllegalArgumentException("THS_TABLE_REVIEW_LIMIT_INVALID");
    }

    private static boolean bounded(int value, int maximum) {
      return value > 0 && value <= maximum;
    }
  }

  static final class Failure extends RuntimeException {
    final int status;
    final String code;
    final String retryAfter;
    final boolean retryable;

    Failure(int status, String code) {
      this(status, code, "");
    }

    Failure(int status, String code, String retryAfter) {
      this(status, code, retryAfter, RowRetry.temporary(status) && !code.endsWith("_INVALID")
          && !code.endsWith("_TOO_LARGE"));
    }

    Failure(int status, String code, String retryAfter, boolean retryable) {
      super(code);
      this.retryable = retryable;
      this.status = status;
      this.code = code;
      this.retryAfter = retryAfter;
    }
  }

  private final Settings settings;
  private final ObjectMapper json;
  private final HttpClient http;

  TableReviewOwner(Settings settings, ObjectMapper json) {
    this(settings, json, HttpClient.newBuilder().connectTimeout(settings.connectTimeout())
        .followRedirects(HttpClient.Redirect.NEVER).build());
  }

  TableReviewOwner(Settings settings, ObjectMapper json, HttpClient http) {
    this.settings = settings;
    this.json = json;
    this.http = http;
  }

  JsonNode page(String id, String cursor, String bearer) {
    var uri = collection(settings.mcpUrl()).pathSegment("{id}")
        .queryParam("limit", settings.pageColumns()).queryParam("maxBytes", settings.pageBytes());
    if (cursor != null) uri.queryParam("cursor", "{cursor}");
    return send(uri.encode().buildAndExpand(cursor == null ? Map.of("id", id) : Map.of("id", id, "cursor", cursor)).toUri(),
        bearer, null, settings.pageBytes());
  }

  JsonNode command(String id, String action, byte[] body, String bearer) {
    var uri = collection(settings.mcpUrl()).pathSegment("{id}", action).encode().buildAndExpand(id).toUri();
    return send(uri, bearer, body, MCP_RECEIPT_BYTES);
  }

  RowCsvTermGateway semantic(String bearer) {
    return new RowCsvTermGateway(json, settings.mcpUrl().resolve("/"),
        request -> exchange(request, bearer, settings.semanticReadBytes()));
  }

  private static UriComponentsBuilder collection(URI uri) {
    return UriComponentsBuilder.fromUriString(uri.toString().replaceAll("/+$", ""));
  }

  private JsonNode send(URI uri, String bearer, byte[] body, int maximumBytes) {
    var builder = HttpRequest.newBuilder(uri);
    if (body != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
    var response = exchange(builder, bearer, maximumBytes);
    int status = response.statusCode();
    JsonNode result = readJson(response.body());
    if (status == 200 && result != null && result.isObject()) return result;
    if (status < 400 || status > 599) throw new Failure(502, "THS_TABLE_REVIEW_OWNER_INVALID");
    String code = result == null ? "" : result.path("code").asText("");
    if (!code.matches("[A-Z][A-Z0-9_]{1,159}")) code = "THS_TABLE_REVIEW_OWNER_ERROR";
    if (status >= 500 && result != null && result.path("retryable").isBoolean() && !result.get("retryable").asBoolean())
      throw new Failure(502, code, "", false);
    throw new Failure(status, code, response.retryAfter());
  }

  private WorkflowThsApi.OwnerResponse exchange(HttpRequest.Builder builder, String bearer, int maximumBytes) {
    builder.timeout(settings.requestTimeout()).header("Accept", "application/json").header("Authorization", "Bearer " + bearer);
    var received = new ByteArrayOutputStream();
    var exchange = http.sendAsync(builder.build(), info -> HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk ->
        chunk.ifPresent(bytes -> {
          if (bytes.length > maximumBytes - received.size())
            throw new Failure(502, "THS_TABLE_REVIEW_OWNER_RESPONSE_TOO_LARGE");
          received.writeBytes(bytes);
        })));
    HttpResponse<Void> response;
    try {
      // Bound the entire call, including an owner that stalls after sending its headers.
      response = exchange.get(settings.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException timeout) {
      exchange.cancel(true);
      throw new Failure(504, "THS_TABLE_REVIEW_OWNER_TIMEOUT");
    } catch (InterruptedException stopped) {
      exchange.cancel(true);
      Thread.currentThread().interrupt();
      throw new Failure(503, "THS_TABLE_REVIEW_OWNER_UNAVAILABLE");
    } catch (ExecutionException failed) {
      for (Throwable cause = failed.getCause(); cause != null; cause = cause.getCause()) {
        if (cause instanceof Failure rejection) throw rejection;
        if (cause instanceof java.net.http.HttpTimeoutException)
          throw new Failure(504, "THS_TABLE_REVIEW_OWNER_TIMEOUT");
      }
      if (RowRetry.interruptedTransport(failed)) throw new Failure(503, "THS_TABLE_REVIEW_OWNER_UNAVAILABLE");
      throw new Failure(502, "THS_TABLE_REVIEW_OWNER_INVALID");
    }
    String retryAfter = response.headers().firstValue("Retry-After").orElse("");
    String body;
    try {
      body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(received.toByteArray())).toString();
    } catch (CharacterCodingException invalid) {
      if (response.statusCode() == 200) throw new Failure(502, "THS_TABLE_REVIEW_OWNER_INVALID");
      body = "";
    }
    return new WorkflowThsApi.OwnerResponse(response.statusCode(), body, validRetryAfter(retryAfter) ? retryAfter : "");
  }

  private static boolean validRetryAfter(String value) {
    if (value.matches("[0-9]{1,10}")) return true;
    if (value.length() < 20 || value.length() > 40) return false;
    try {
      ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
      return true;
    } catch (DateTimeParseException invalid) {
      return false;
    }
  }

  private JsonNode readJson(String body) {
    try {
      return json.readerFor(JsonNode.class)
          .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .readValue(body);
    } catch (IOException malformed) {
      return null;
    }
  }
}
