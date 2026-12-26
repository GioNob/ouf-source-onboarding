package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** The fetch client against a local Gateway fixture conforming to ouf.source-api.v1 §2.2. */
class GatewaySourceApiClientTest {
  static final String SENTINEL = "sentinel-workload-token-61j";
  HttpServer server;
  final AtomicReference<String> lastBody = new AtomicReference<>(), lastAuthorization = new AtomicReference<>();
  volatile int status = 200;
  volatile java.util.List<String> hints = java.util.List.of();
  volatile byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
  volatile Map<String,String> headers = Map.of();
  @TempDir Path dir;

  @BeforeEach void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/internal/sources/v1/fetch", exchange -> {
      lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      headers.forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
      hints.forEach(value -> exchange.getResponseHeaders().add("Retry-After",value));
      exchange.sendResponseHeaders(status, 0); // chunked: the client counts actual bytes
      exchange.getResponseBody().write(response);
      exchange.close();
    });
    server.start();
  }

  @AfterEach void stop() { server.stop(0); }

  GatewaySourceApiClient client(int maxBytes) throws Exception {
    Path token = dir.resolve("token");
    Files.writeString(token, SENTINEL + "\n");
    return new GatewaySourceApiClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(), "/internal/sources/v1/fetch",
        token, Duration.ofSeconds(5), maxBytes);
  }

  @Test void okKeepsBytesAndDeclaredHeaders() throws Exception {
    response = "{\"collections\":[]}".getBytes(StandardCharsets.UTF_8);
    headers = Map.of("X-Ouf-Source-Schema-Version", "cat", "X-Ouf-Source-Epoch", "e1", "X-Ouf-Catalog-Filtered", "true");
    var out = client(1000).fetch("gateway://sources/lab-mock", Map.of("resource", "COLLECTIONS"), "corr-1");
    assertThat(out.body()).isEqualTo(response);
    assertThat(out.schemaVersion()).isEqualTo("cat");
    assertThat(out.epoch()).isEqualTo("e1");
    assertThat(out.catalogFiltered()).isTrue();
    assertThat(lastBody.get()).isEqualTo("{\"bindingRef\":\"gateway://sources/lab-mock\",\"parameters\":{\"resource\":\"COLLECTIONS\"},\"correlationId\":\"corr-1\"}");
    assertThat(lastAuthorization.get()).isEqualTo("Bearer " + SENTINEL);
  }

  @Test void typedErrorsKeepCodeAndRetryAfter() throws Exception {
    status = 429;
    response = "{\"code\":\"SOURCE_RATE_LIMITED\",\"retryAfter\":7,\"schemaVersion\":\"cat\"}".getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() -> client(1000).fetch("gateway://sources/lab-mock", Map.of("resource", "COLLECTIONS"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> {
          assertThat(f.code()).isEqualTo("SOURCE_RATE_LIMITED");
          assertThat(f.retryAfter()).isEqualTo(Duration.ofSeconds(7));
          assertThat(f.transientFailure()).isTrue();
          assertThat(f.getMessage()).doesNotContain(SENTINEL);
        });
    status = 404;
    response = "{\"code\":\"SOURCE_BINDING_NOT_ALLOWED\"}".getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() -> client(1000).fetch("gateway://sources/unknown", Map.of("resource", "COLLECTIONS"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> assertThat(f.code()).isEqualTo("SOURCE_BINDING_NOT_ALLOWED"));
    status = 500;
    response = "not json".getBytes(StandardCharsets.UTF_8);
    headers = Map.of("Retry-After", "12");
    assertThatThrownBy(() -> client(1000).fetch("gateway://sources/lab-mock", Map.of("resource", "COLLECTIONS"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> {
          assertThat(f.code()).isEqualTo("SOURCE_UNAVAILABLE");
          assertThat(f.retryAfter()).isEqualTo(Duration.ofSeconds(12));
        });
    status = 403;
    response = "{\"code\":\"SOMETHING_ELSE\"}".getBytes(StandardCharsets.UTF_8);
    headers = Map.of();
    assertThatThrownBy(() -> client(1000).fetch("gateway://sources/lab-mock", Map.of("resource", "COLLECTIONS"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> assertThat(f.code()).isEqualTo("SOURCE_RESPONSE_INVALID"));
  }

  @Test void untypedGatewayOutageUsesOnlyTheContractHttpFallback() throws Exception {
    response = "{}".getBytes(StandardCharsets.UTF_8);
    for (int fallbackStatus : java.util.List.of(429, 500, 501, 502, 503, 504, 599)) {
      status = fallbackStatus;
      assertThatThrownBy(() -> client(1000).fetch("gateway://sources/test", Map.of("resource","COLLECTIONS"), "c"))
          .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, failure -> {
            assertThat(failure.transientFailure()).isTrue();
            assertThat(failure.code()).isEqualTo(fallbackStatus == 429 ? "SOURCE_RATE_LIMITED" : "SOURCE_UNAVAILABLE");
          });
    }
  }

  @Test void everyServerFailureWaitsEvenWithAnAmbiguousDelayThenRepeatsTheSameHttpRequest() throws Exception {
    var gateway=client(1000);
    for (int code : java.util.List.of(500,501,503)) {
      for (var values : java.util.List.of(java.util.List.<String>of(),java.util.List.of("later"),java.util.List.of("12","60"))) {
        status=code;
        hints=values;
        response="{\"code\":\"SOURCE_ADMISSION_DENIED\"}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(()->gateway.fetch("gateway://sources/test",Map.of("resource","COLLECTIONS"),"same"))
            .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,f->{
              assertThat(f.transientFailure()).isTrue();
              assertThat(f.retryAfter()).isEqualTo(Duration.ZERO);
            });
        var request=lastBody.get();
        status=200;
        response="{}".getBytes(StandardCharsets.UTF_8);
        assertThat(gateway.fetch("gateway://sources/test",Map.of("resource","COLLECTIONS"),"same").body()).isEqualTo(response);
        assertThat(lastBody.get()).isEqualTo(request);
      }
    }
  }

  @Test void gatewayPermanentFailuresRemainTyped() throws Exception {
    // The Gateway answers 502 also when the source itself has given a definitive answer.
    for (var entry : Map.of("SOURCE_RESPONSE_INVALID",502, "SOURCE_CREDENTIAL_REJECTED",502,
        "SOURCE_RESPONSE_TOO_LARGE",502, "SOURCE_REQUEST_REJECTED",422,
        "SOURCE_ADMISSION_DENIED",403, "SOURCE_REQUEST_INVALID",400).entrySet()) {
      status = entry.getValue();
      response = ("{\"code\":\"" + entry.getKey() + "\"}").getBytes(StandardCharsets.UTF_8);
      assertThatThrownBy(() -> client(1000).fetch("gateway://sources/test", Map.of("resource","COLLECTIONS"), "c"))
          .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> {
            assertThat(f.code()).isEqualTo(entry.getKey());
            assertThat(f.transientFailure()).isFalse();
          });
    }
  }

  @Test void responseAboveTheLimitHasNoPartialBodyAndRedirectsAreNotFollowed() throws Exception {
    response = new byte[1001];
    assertThatThrownBy(() -> client(1000).fetch("gateway://sources/lab-mock", Map.of("resource", "SCHEMA", "collection", "edicole"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> assertThat(f.code()).isEqualTo("SOURCE_RESPONSE_TOO_LARGE"));
    response = new byte[1000];
    assertThat(client(1000).fetch("gateway://sources/lab-mock", Map.of("resource", "SCHEMA", "collection", "edicole"), "c").body()).hasSize(1000);
    status = 302;
    response = new byte[0];
    headers = Map.of("Location", "http://127.0.0.1:1/elsewhere");
    assertThatThrownBy(() -> client(1000).fetch("gateway://sources/lab-mock", Map.of("resource", "COLLECTIONS"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> assertThat(f.code()).isEqualTo("SOURCE_RESPONSE_INVALID"));
  }

  @Test void unreachableGatewayIsATransientFailure() throws Exception {
    var c = client(1000);
    server.stop(0);
    assertThatThrownBy(() -> c.fetch("gateway://sources/lab-mock", Map.of("resource", "COLLECTIONS"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> assertThat(f.transientFailure()).isTrue());
    start();
  }
}
