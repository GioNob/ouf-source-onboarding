package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** One bounded exchange per call. Only the THS reader schedules retries. */
@Component
@ConditionalOnProperty(name="ouf.workflow.ths.gateway-base-url")
class RecoveryGateway {
  static final String JOBS="/api/udp/v1/governance/materialization/jobs";
  static final class CatalogUnavailable extends Failure {
    static final String CODE="UDP_MATERIALIZATION_CATALOG_UNAVAILABLE";
    CatalogUnavailable(int after) { super(503,after); }
  }

  static class Failure extends RuntimeException {
    final int status, after;
    Failure(int status, int after) { this.status=status; this.after=after; }
  }

  private final URI gateway;
  private final ObjectMapper json;
  private final HttpClient http;

  @org.springframework.beans.factory.annotation.Autowired
  RecoveryGateway(ObjectMapper json, @Value("${ouf.workflow.ths.gateway-base-url}") String origin) {
    this(json,origin,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build());
  }

  RecoveryGateway(ObjectMapper json,String origin,HttpClient http) {
    this.json=json;
    this.http=http;
    gateway=WorkflowThsApi.gatewayOrigin(origin);
  }

  JsonNode get(String token, String path) { return exchange(token,path,null); }

  JsonNode post(String token, String path, Map<String,?> body) { return exchange(token,path,body); }

  // Only the known catalogue signal can cross THS. An unreadable error still carries its retry hint.
  private boolean catalogUnavailable(byte[] bytes) {
    if (bytes==null || bytes.length==0) return false;
    try {
      JsonNode error=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(bytes);
      return CatalogUnavailable.CODE.equals(error.path("code").textValue());
    } catch (IOException invalid) { return false; }
  }

  private JsonNode exchange(String token, String path, Map<String,?> body) {
    // The session waits 30 s. Retain five seconds for projection and transport.
    var budget=OwnerWindow.nested(Duration.ofSeconds(65),25);
    var request=HttpRequest.newBuilder(gateway.resolve(path)).header("Authorization","Bearer "+token)
        .header("Accept","application/json").timeout(budget);
    if (body!=null) {
      try {
        request.header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
      } catch (IOException invalid) { throw new IllegalArgumentException(); }
    }
    var pending=http.sendAsync(request.build(),info->new ManagedProfileRecoveryThs.BoundedBody());
    try {
      var response=pending.get(budget.toNanos(),TimeUnit.NANOSECONDS);
      int status=response.statusCode();
      if (body!=null && status==204) return null;
      if (status==200) {
        JsonNode value=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(response.body());
        if (!value.isObject()) throw new Failure(424,0);
        return value;
      }
      if (response.headers().firstValue("X-OUF-Startup").filter("invalid"::equals).isPresent())
        throw new Failure(424,0);
      int after=ThsRetryAfter.seconds(response);
      if (body==null && status==503 && (path.startsWith(JOBS+"?") || path.startsWith(JOBS+"/"))
          && catalogUnavailable(response.body())) throw new CatalogUnavailable(after);
      throw new Failure(switch(status) {
        case 401,403 -> 403;
        case 400,404,409,412,422 -> status;
        default -> RowRetry.temporary(status) ? 503 : 424;
      },after);
    } catch (TimeoutException timeout) {
      throw new Failure(503,0);
    } catch (ExecutionException unavailable) {
      throw new Failure(RowRetry.interruptedTransport(unavailable) ? 503 : 424,0);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new Failure(503,0);
    } catch (IOException invalid) {
      throw new Failure(424,0);
    } finally {
      if (!pending.isDone()) pending.cancel(true);
    }
  }
}
