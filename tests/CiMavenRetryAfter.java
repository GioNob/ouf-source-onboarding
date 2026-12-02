import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class CiMavenRetryAfter {
    private static final Duration RETRY_AFTER = Duration.ofSeconds(360);
    private static final String PARENT_PATH = "/repo/test/retry/parent/1/parent-1.pom";
    private static final String PARENT_POM = """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>test.retry</groupId>
              <artifactId>parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
            </project>
            """;

    public static void main(String[] args) throws Exception {
        int retryStatus = Integer.parseInt(args[0]);
        var project = Files.createTempDirectory("maven-retry-after-");
        Files.writeString(project.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>test.retry</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                    <relativePath/>
                  </parent>
                  <artifactId>retry-test</artifactId>
                </project>
                """);

        byte[] pom = PARENT_POM.getBytes(StandardCharsets.UTF_8);
        byte[] checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(pom))
                .getBytes(StandardCharsets.UTF_8);
        var requests = new AtomicInteger();
        var firstRequest = new AtomicLong();
        var retryRequest = new AtomicLong();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repo/", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath();
                if (!exchange.getRequestMethod().equals("GET")) {
                    exchange.sendResponseHeaders(405, -1);
                } else if (path.equals(PARENT_PATH)) {
                    if (requests.incrementAndGet() == 1) {
                        firstRequest.set(System.nanoTime());
                        exchange.getResponseHeaders().set("Retry-After", Long.toString(RETRY_AFTER.toSeconds()));
                        exchange.sendResponseHeaders(retryStatus, -1);
                    } else {
                        retryRequest.compareAndSet(0, System.nanoTime());
                        exchange.sendResponseHeaders(200, pom.length);
                        exchange.getResponseBody().write(pom);
                    }
                } else if (path.equals(PARENT_PATH + ".sha1")) {
                    exchange.sendResponseHeaders(200, checksum.length);
                    exchange.getResponseBody().write(checksum);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            } finally {
                exchange.close();
            }
        });
        Files.writeString(project.resolve("settings.xml"), """
                <settings>
                  <mirrors>
                    <mirror>
                      <id>retry-fixture</id>
                      <mirrorOf>*</mirrorOf>
                      <url>http://127.0.0.1:%d/repo/</url>
                    </mirror>
                  </mirrors>
                </settings>
                """.formatted(server.getAddress().getPort()));
        Files.writeString(project.resolve("global-settings.xml"), "<settings/>");

        server.start();
        try {
            Process maven = new ProcessBuilder("mvn", "-B", "-ntp", "-C",
                    "-gs", "global-settings.xml", "-s", "settings.xml",
                    "-Dmaven.repo.local=" + project.resolve("repository"), "validate")
                    .directory(project.toFile()).inheritIO().start();
            if (!maven.waitFor(420, TimeUnit.SECONDS)) {
                maven.destroyForcibly();
                throw new AssertionError("Maven exceeded the HTTP " + retryStatus + " test deadline");
            }
            Duration elapsed = Duration.ofNanos(retryRequest.get() - firstRequest.get());
            if (maven.exitValue() != 0 || requests.get() != 2 || elapsed.compareTo(RETRY_AFTER) < 0) {
                throw new AssertionError("HTTP %d: Maven exit %d, parent requests %d, retry delay %s"
                        .formatted(retryStatus, maven.exitValue(), requests.get(), elapsed));
            }
            System.out.printf("HTTP %d: Maven resumed successfully after %s%n", retryStatus, elapsed);
        } finally {
            server.stop(0);
        }
    }
}
