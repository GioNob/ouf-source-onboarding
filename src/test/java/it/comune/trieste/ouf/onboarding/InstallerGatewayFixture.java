package it.comune.trieste.ouf.onboarding;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Independent listeners let the test swap the Gateway routes between boots. */
final class InstallerGatewayFixture implements AutoCloseable {
  static final byte[] CSV = ("code,other\n" + IntStream.range(1000, 1200)
      .mapToObj(i -> "v".repeat(90) + i + ",z\n").collect(Collectors.joining()))
      .getBytes(StandardCharsets.UTF_8);
  static final String REF = "object://fixture/input.csv";
  static final String PATH = "/fixture/staged";
  final AtomicInteger staging = new AtomicInteger();
  final AtomicInteger semantic = new AtomicInteger();
  final AtomicInteger udp = new AtomicInteger();
  final AtomicInteger unexpected = new AtomicInteger();
  volatile boolean deny;
  volatile byte[] content = CSV;
  final String origin;
  private final HttpServer server;
  private final String jwks;

  InstallerGatewayFixture() throws Exception {
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    var publicKey = (RSAPublicKey) generator.generateKeyPair().getPublic();
    jwks = new com.nimbusds.jose.jwk.JWKSet(new com.nimbusds.jose.jwk.RSAKey.Builder(publicKey)
        .keyID("fixture").build()).toString();
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    origin = new URI("http", null, server.getAddress().getAddress().getHostAddress(),
        server.getAddress().getPort(), null, null, null).toString();
    server.createContext("/", this::handle);
    server.start();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      String path = exchange.getRequestURI().getPath();
      String auth = exchange.getRequestHeaders().getFirst("Authorization");
      if (path.equals(PATH) && ("ref=" + REF).equals(exchange.getRequestURI().getQuery())
          && "Bearer fixture-staging".equals(auth)) {
        staging.incrementAndGet();
        if (deny) {
          exchange.getResponseHeaders().set("Location", origin + "/owner");
          send(exchange, 403, "private-denial".getBytes(StandardCharsets.UTF_8));
        } else {
          send(exchange, 200, content);
        }
      } else if (path.equals("/api/semantic/v1/references:resolve") && "Bearer fixture-semantic".equals(auth)) {
        semantic.incrementAndGet();
        json(exchange, "{\"resolved\":true}");
      } else if (path.equals("/api/udp/v1/governance/internal/identity/preflight") && "Bearer fixture-udp".equals(auth)) {
        udp.incrementAndGet();
        json(exchange, """
            {"valid":true,"configurationHash":"hash","sourceId":"fixture","tenantId":"tenant",
             "canonicalClass":"class","policyRef":"policy","policyVersion":"1","coverageRef":"coverage://fixture"}
            """);
      } else if (path.equals("/.well-known/openid-configuration") && auth == null) {
        json(exchange, """
            {"issuer":"%1$s","jwks_uri":"%1$s/keys","authorization_endpoint":"%1$s/authorize",
             "token_endpoint":"%1$s/token","response_types_supported":["code"],
             "subject_types_supported":["public"],"id_token_signing_alg_values_supported":["RS256"]}
            """.formatted(origin));
      } else if (path.equals("/keys") && auth == null) {
        json(exchange, jwks);
      } else {
        unexpected.incrementAndGet();
        send(exchange, 403, new byte[0]);
      }
    }
  }

  private static void json(HttpExchange exchange, String value) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    send(exchange, 200, value.getBytes(StandardCharsets.UTF_8));
  }

  private static void send(HttpExchange exchange, int status, byte[] bytes) throws IOException {
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  @Override public void close() {
    server.stop(0);
  }
}
