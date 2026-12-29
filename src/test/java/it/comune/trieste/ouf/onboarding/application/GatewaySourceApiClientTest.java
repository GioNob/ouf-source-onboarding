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

  @Test void aTemporaryStatusWaitsWhateverItsBodySays() throws Exception {
    var bodies = new java.util.ArrayList<byte[]>();
    bodies.add(new byte[0]);
    bodies.add("{".getBytes(StandardCharsets.UTF_8));
    bodies.add(new byte[65_537]);
    for (String code : SourceApiFetchPort.Failure.CODES) bodies.add(("{\"code\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8));
    headers = Map.of("Retry-After", "12");
    for (int temporary : java.util.List.of(408, 425, 429, 500, 501, 502, 503, 504, 599)) for (var body : bodies) {
      status = temporary;
      response = body;
      String told = new String(body, 0, Math.min(body.length, 60), StandardCharsets.UTF_8);
      assertThatThrownBy(() -> client(1000).fetch("gateway://sources/test", Map.of("resource","COLLECTIONS"), "c"))
          .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> {
            assertThat(f.transientFailure()).as(temporary + " " + told).isTrue();
            assertThat(f.code()).isEqualTo(temporary == 429 ? "SOURCE_RATE_LIMITED" : "SOURCE_UNAVAILABLE");
            assertThat(f.httpStatus()).isEqualTo(temporary);
            assertThat(f.retryAfter()).isEqualTo(Duration.ofSeconds(12));
            // The only answer that a person can act on.
            assertThat(f.reason()).isEqualTo(told.contains("SOURCE_CREDENTIAL_REJECTED") ? "SOURCE_CREDENTIAL_REJECTED" : null);
          });
    }
  }

  @Test void aDelayInTheBodyFollowsTheRuleOfTheHeader() throws Exception {
    status = 503;
    int cap = 2678400;
    var expected = Map.of("172800", 172800, "2678400", 2678400, "2678401", cap, "9000000000", cap, "99999999999999999999", cap,
        "9".repeat(5000), cap, "1e400", cap, "-5", 0, "-99999999999999999999", 0, "\"later\"", 0);
    expected.forEach((asked, seconds) -> {
      response = ("{\"code\":\"SOURCE_UNAVAILABLE\",\"retryAfter\":" + asked + "}").getBytes(StandardCharsets.UTF_8);
      assertThatThrownBy(() -> client(1000).fetch("gateway://sources/test", Map.of("resource","COLLECTIONS"), "c"))
          .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,
              f -> assertThat(f.retryAfter()).as(asked.substring(0, Math.min(30, asked.length()))).isEqualTo(Duration.ofSeconds(seconds)));
    });
  }

  @Test void aTokenFileThatIsMissingIsAWait() throws Exception {
    var gateway = client(1000);
    Files.delete(dir.resolve("token"));
    assertThatThrownBy(() -> gateway.fetch("gateway://sources/test", Map.of("resource","COLLECTIONS"), "c"))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class, f -> assertThat(f.transientFailure()).isTrue());
    Files.writeString(dir.resolve("token"), SENTINEL);
    assertThat(gateway.fetch("gateway://sources/test", Map.of("resource","COLLECTIONS"), "c").body()).isEqualTo(response);
  }

  @Test void gatewayPermanentFailuresRemainTyped() throws Exception {
    for (var entry : Map.of("SOURCE_REQUEST_REJECTED",422,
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
