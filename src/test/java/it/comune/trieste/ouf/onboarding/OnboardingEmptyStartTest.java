package it.comune.trieste.ouf.onboarding;

import static it.comune.trieste.ouf.onboarding.InstallerGatewayFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.support.StandardServletEnvironment;

@ExtendWith(OutputCaptureExtension.class)
class OnboardingEmptyStartTest {
  private static final String STORE = "ouf.onboarding.object-store.";
  private static final String PASSWORD = "spring.datasource.password";
  private static final String KEY = "ab".repeat(32);
  private static final String TENANT = "tenant";
  private static final String SUBJECT = "human:fixture";
  @TempDir Path temp;

  private Properties projection(String staging, String semantic, String password) throws Exception {
    var values = new Properties();
    values.setProperty(PASSWORD, password);
    values.setProperty(STORE + "gateway-base-url", staging);
    values.setProperty(STORE + "read-path", PATH);
    values.setProperty(STORE + "token-file", mounted("staging", "fixture-staging"));
    values.setProperty("OUF_ONB_SEMANTIC_TOKEN_FILE", mounted("semantic", "fixture-semantic"));
    values.setProperty("OUF_ONB_UDP_IDENTITY_TOKEN_FILE", mounted("udp", "fixture-udp"));
    values.setProperty("OUF_ONB_PREVIEW_CURSOR_KEY_FILE", mounted("cursor", KEY));
    values.setProperty("OUF_ONB_SEMANTIC_GATEWAY_URL", semantic);
    values.setProperty("OUF_ONB_UDP_IDENTITY_GATEWAY_URL", staging);
    values.setProperty("OUF_ONBOARDING_FILES_CSV_MAX_BYTES", Integer.toString(CSV.length));
    values.setProperty("OUF_ONB_PREVIEW_MAX_RESPONSE_BYTES", "8192");
    values.setProperty("OUF_ONBOARDING_SOURCE_TIME_ZONE", "UTC");
    values.setProperty("ouf.iam.enabled", "true");
    values.setProperty("ouf.iam.issuer", semantic);
    values.setProperty("ouf.iam.audience", "fixture");
    values.setProperty("server.address", InetAddress.getLoopbackAddress().getHostAddress());
    try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      values.setProperty("server.port", Integer.toString(socket.getLocalPort()));
    }
    return values;
  }

  private String mounted(String name, String content) throws Exception {
    Path file = temp.resolve(name);
    if (!Files.exists(file)) {
      Files.writeString(file, content);
      assertThat(file.toFile().setReadOnly()).isTrue();
    }
    return file.toString();
  }

  private Map<String,Object> bindings(Properties values) throws Exception {
    Path file = Files.createTempFile(temp, "install-", ".properties");
    try (var stream = Files.newOutputStream(file)) {
      values.store(stream, null);
    }
    assertThat(file.toFile().setReadOnly()).isTrue();
    return new HashMap<>(Map.of("SPRING_PROFILES_ACTIVE", "install",
        "SPRING_CONFIG_ADDITIONAL_LOCATION", file.toUri().toString(),
        "OUF_ONB_DB_URL", "jdbc:postgresql://db.invalid:6543/fixture", "OUF_ONB_DB_USER", "fixture_app"));
  }

  private static ConfigurableEnvironment environment(Map<String,Object> variables) {
    var env = new StandardServletEnvironment();
    env.getPropertySources().replace("systemEnvironment", new SystemEnvironmentPropertySource("systemEnvironment", variables));
    ConfigurationPropertySources.attach(env);
    return env;
  }

  private static ConfigurableEnvironment load(Map<String,Object> bindings) {
    var env = environment(bindings);
    ConfigDataEnvironmentPostProcessor.applyTo(env);
    OnboardingInstallConfiguration.validate(env);
    return env;
  }

  @Test void requiresPrivateFileAndRejectsCredentialOverrides(CapturedOutput output) throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    var variables = bindings(values);
    var env = load(variables);
    assertThat(env.matchesProfiles("install")).isTrue();
    assertThat("private-canary".equals(env.getProperty(PASSWORD))).isTrue();
    for (String name : List.of("OUF_ONB_DB_URL", "OUF_ONB_DB_USER", "SPRING_CONFIG_ADDITIONAL_LOCATION")) {
      var missing = new HashMap<>(variables);
      missing.remove(name);
      rejected(missing);
    }
    for (String name : List.of("OUF_ONB_DB_PASSWORD", "SPRING_DATASOURCE_PASSWORD", "SPRING_DATASOURCE_HIKARI_PASSWORD")) {
      var overridden = new HashMap<>(variables);
      overridden.put(name, "private-override");
      rejected(overridden);
    }
    var writable = Files.createTempFile(temp, "writable-", ".properties");
    try (var stream = Files.newOutputStream(writable)) {
      values.store(stream, null);
    }
    var unsafe = new HashMap<>(variables);
    unsafe.put("SPRING_CONFIG_ADDITIONAL_LOCATION", writable.toUri().toString());
    rejected(unsafe);
    unsafe = new HashMap<>(variables);
    unsafe.put("OUF_ONB_DB_URL", "jdbc:postgresql://db.invalid:6543/fixture?password=private-canary");
    rejected(unsafe);
    variables.compute("SPRING_CONFIG_ADDITIONAL_LOCATION", (key, location) -> "optional:" + location);
    rejected(variables);
    values.remove(PASSWORD);
    rejected(bindings(values));
    assertThat(output.getAll().contains("private-canary")).isFalse();
    assertThat(output.getAll().contains("private-override")).isFalse();
  }

  private static void rejected(Map<String,Object> variables) {
    assertThatThrownBy(() -> load(variables)).isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("ONB_INSTALL_INVALID field=").hasNoCause()
        .hasMessageNotContaining("private-").hasMessageNotContaining(KEY);
  }

  @Test void requiresEveryBindingAndRejectsInvalidOrSharedSecrets() throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    for (String name : values.stringPropertyNames()) {
      if (name.equals("server.address")) continue;
      var missing = (Properties) values.clone();
      missing.remove(name);
      rejected(bindings(missing));
      if (name.endsWith("_FILE") || name.endsWith("token-file")) {
        missing.setProperty(name, temp.resolve("private-absent").toString());
        rejected(bindings(missing));
      }
    }
    for (var entry : Map.ofEntries(
        Map.entry("server.port", "0"),
        Map.entry("OUF_ONBOARDING_FILES_CSV_MAX_BYTES", "10485761"),
        Map.entry("OUF_ONB_PREVIEW_MAX_RESPONSE_BYTES", "8191"),
        Map.entry("OUF_ONBOARDING_SOURCE_TIME_ZONE", "invalid"),
        Map.entry("OUF_ONB_PREVIEW_CURSOR_KEY_FILE", mounted("malformed", "private-canary")),
        Map.entry("OUF_ONB_SEMANTIC_TOKEN_FILE", mounted("malformedToken", "private-canary\nsecond")),
        Map.entry("OUF_ONB_UDP_IDENTITY_TOKEN_FILE", mounted("duplicate", "fixture-semantic")),
        Map.entry("ouf.onboarding.staging.bucket", "forbidden"),
        Map.entry("ouf.onboarding.source-api.gateway-base-url", "https://disabled.invalid"),
        Map.entry(STORE + "gateway-base-url", "https://private-canary@first.invalid"),
        Map.entry(STORE + "read-path", "//owner.invalid/path")).entrySet()) {
      var invalid = (Properties) values.clone();
      invalid.setProperty(entry.getKey(), entry.getValue());
      rejected(bindings(invalid));
    }
  }

  @Test void configuredTransportEnforcesExactLimitAndStopsOnDenial() throws Exception {
    try (var first = new InstallerGatewayFixture(); var second = new InstallerGatewayFixture()) {
      for (var gateway : List.of(first, second)) {
        var env = load(bindings(projection(gateway.origin, "https://semantic.invalid", "private-canary")));
        new ApplicationContextRunner().withInitializer(context -> {
          context.setEnvironment(env);
          context.getBeanFactory().setConversionService(new ApplicationConversionService());
          context.getBeanFactory().registerSingleton("managedFileService", mock(ManagedFileService.class));
        }).withUserConfiguration(ManagedFileReadTransport.class, ManagedFileContentInspector.class)
            .withBean(RestClient.Builder.class, RestClient::builder)
            .run(context -> {
              assertThat(context).hasNotFailed().hasSingleBean(ManagedFileProfileWorker.class);
              assertRead(context.getBean(GatewayManagedFileObjectStore.class),
                  context.getBean(ManagedFileContentInspector.class), gateway);
            });
      }
    }
  }

  private static void assertRead(GatewayManagedFileObjectStore store, ManagedFileContentInspector inspector,
      InstallerGatewayFixture gateway) {
    var format = inspector.requireFormat("text/csv");
    assertThat(format.maxBytes()).isEqualTo(CSV.length);
    byte[] read = store.read(REF, CSV.length);
    assertThat(read).isEqualTo(CSV);
    inspector.verify(format, read);
    assertThatThrownBy(() -> inspector.checkSize(format, CSV.length + 1)).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(() -> store.read(REF, CSV.length + 1)).hasMessageContaining("outside intake limits");
    assertThat(gateway.staging).hasValue(1);
    assertThatThrownBy(() -> store.read(REF, CSV.length - 1)).hasMessageContaining("registered size");
    gateway.deny = true;
    assertThatThrownBy(() -> store.read(REF, CSV.length)).isInstanceOfSatisfying(ManagedFileObjectReadFailure.class,
        failure -> {
          assertThat(failure.retryable()).isFalse();
          assertThat(failure.getMessage()).isEqualTo("Gateway object read failed with status 403");
        });
    gateway.deny = false;
    assertThat(gateway.staging).hasValue(3);
    assertThat(gateway.unexpected).hasValue(0);
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "OUF_ONB_TEST_DB_PROPERTIES", matches = ".+")
  void emptySchemaThenRestartWithApplicationRoleAndMovedGateways(CapturedOutput output) throws Exception {
    try (var database = new InstallerDatabaseFixture();
         var first = new InstallerGatewayFixture(); var second = new InstallerGatewayFixture()) {
      database.migrate();
      String history = database.history();
      UUID asset;
      UUID profile;
      String cursor;
      var json = new ObjectMapper();
      try (var context = boot(database, first, second)) {
        verifyRoutes(context, first, second);
        var files = context.getBean(ManagedFileService.class);
        byte[] bytes = context.getBean(GatewayManagedFileObjectStore.class).read(REF, CSV.length);
        asset = (UUID) files.registerOwned(null, REF, context.getBean(CanonicalHash.class).ofBytes(bytes),
            "text/csv", bytes.length, SUBJECT, "retention://fixture", TENANT).get("asset_id");
        profile = (UUID) files.profile(asset, bytes, "profile://fixture/sample").get("profile_id");
        var page = files.previewColumns(asset, profile, TENANT, SUBJECT, null, 0, 1, null);
        assertThat(json.writeValueAsBytes(page).length).isLessThanOrEqualTo(8192);
        cursor = json.valueToTree(page).path("columns").path(0).path("distinctValuesCursor").asText();
        assertThat(cursor).isNotBlank();
      }
      assertThat(database.history()).isEqualTo(history);
      try (var context = boot(database, second, first)) {
        verifyRoutes(context, second, first);
        var files = context.getBean(ManagedFileService.class);
        assertThat(files.asset(asset)).containsEntry("staging_ref", REF);
        var next = files.previewColumns(asset, profile, TENANT, SUBJECT, null, 0, 1, cursor);
        assertThat(json.valueToTree(next).path("columns").path(0).path("distinctValues").size()).isPositive();
        assertThat(json.writeValueAsBytes(next).length).isLessThanOrEqualTo(8192);
      }
      assertThat(database.history()).isEqualTo(history);
      for (String privateValue : List.of(database.appPassword(), KEY, "fixture-staging", "fixture-semantic", "fixture-udp")) {
        assertThat(output.getAll().contains(privateValue)).isFalse();
      }
    }
  }

  private ConfigurableApplicationContext boot(InstallerDatabaseFixture database,
      InstallerGatewayFixture staging, InstallerGatewayFixture semantic) throws Exception {
    var values = projection(staging.origin, semantic.origin, database.appPassword());
    var variables = bindings(values);
    variables.put("OUF_ONB_DB_URL", database.url);
    variables.put("OUF_ONB_DB_USER", database.appUser);
    var application = new SpringApplication(OnboardingApplication.class);
    application.setEnvironment(environment(variables));
    application.setRegisterShutdownHook(false);
    var context = application.run();
    try {
      assertThat(context.getBean(JdbcClient.class).sql("SELECT current_user").query(String.class).single())
          .isEqualTo(database.appUser);
      var uri = new URI("http", null, values.getProperty("server.address"), Integer.parseInt(values.getProperty("server.port")),
          "/actuator/health/readiness", null, null);
      var readiness = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build(),
          HttpResponse.BodyHandlers.ofString());
      assertThat(readiness.statusCode()).isEqualTo(200);
      assertThat(new ObjectMapper().readTree(readiness.body()).path("status").asText()).isEqualTo("UP");
      assertThat(readiness.body().contains(database.appPassword())).isFalse();
      assertThat(context.getBeansOfType(SourceApiFetchPort.class)).isEmpty();
      assertThat(context.getBeansOfType(SourceApiCustody.class)).isEmpty();
      assertThat(context.getBeansOfType(ManagedFileStagingStore.class)).isEmpty();
      return context;
    } catch (Exception | AssertionError failure) {
      context.close();
      throw failure;
    }
  }

  private static void verifyRoutes(ConfigurableApplicationContext context,
      InstallerGatewayFixture staging, InstallerGatewayFixture semantic) {
    assertRead(context.getBean(GatewayManagedFileObjectStore.class),
        context.getBean(ManagedFileContentInspector.class), staging);
    assertThat(context.getBean(DatatypeResolver.class).resolve("fixture", UUID.randomUUID().toString(),
        UUID.randomUUID().toString())).containsEntry("resolved", true);
    context.getBean(UdpIdentityActivationVerifier.class).requireCurrent("fixture", "hash",
        Map.of("tenantId", TENANT, "canonicalClass", "class", "ref", "policy", "version", "1"));
    assertThat(staging.udp).hasValue(1);
    assertThat(semantic.semantic).hasValue(1);
    assertThat(staging.unexpected).hasValue(0);
    assertThat(semantic.unexpected).hasValue(0);
  }
}
