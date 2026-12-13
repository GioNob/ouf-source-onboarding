package it.comune.trieste.ouf.onboarding;

import static it.comune.trieste.ouf.onboarding.InstallerGatewayFixture.CSV;
import static it.comune.trieste.ouf.onboarding.InstallerGatewayFixture.REF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.onboarding.api.ManagedFileApi;
import it.comune.trieste.ouf.onboarding.api.ProblemHandler;
import it.comune.trieste.ouf.onboarding.api.SchemaNoticesApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiMcpApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiRecoveryApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiRunApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiThs;
import it.comune.trieste.ouf.onboarding.api.TrustedActorResolver;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.core.env.*;
import org.springframework.core.io.AbstractResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.context.support.StandardServletEnvironment;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@ExtendWith(OutputCaptureExtension.class)
class OnboardingEmptyStartTest {
  private static final String STORE = "ouf.onboarding.object-store.";
  private static final String PASSWORD = "spring.datasource.password";
  private static final String KEY = "ab".repeat(32);
  private static final String TENANT = "tenant";
  private static final String SUBJECT = "human:fixture";
  private static final String UPLOAD = "ouf.managed-source.file.upload";
  @TempDir Path temp;

  private Properties projection(String staging, String semantic, String password) throws Exception {
    var values = new Properties();
    values.setProperty(PASSWORD, password);
    values.setProperty(STORE + "gateway-base-url", staging);
    values.setProperty(STORE + "read-path", InstallerGatewayFixture.PATH);
    values.setProperty(STORE + "token-file", mounted("staging", "fixture-staging"));
    values.setProperty("OUF_ONB_SEMANTIC_TOKEN_FILE", mounted("semantic", "fixture-semantic"));
    values.setProperty("OUF_ONB_UDP_IDENTITY_TOKEN_FILE", mounted("udp", "fixture-udp"));
    values.setProperty("OUF_ONB_PREVIEW_CURSOR_KEY_FILE", mounted("cursor", KEY));
    values.setProperty("OUF_ONB_SEMANTIC_GATEWAY_URL", semantic);
    values.setProperty("OUF_ONB_UDP_IDENTITY_GATEWAY_URL", semantic);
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
    applyBindings(env, variables);
    ConfigurationPropertySources.attach(env);
    return env;
  }

  private static void applyBindings(ConfigurableEnvironment env, Map<String,Object> variables) {
    // Boot may cache the property names of a system environment source.
    env.getPropertySources().replace("systemEnvironment",
        new SystemEnvironmentPropertySource("systemEnvironment", Map.copyOf(variables)));
  }

  private static ConfigurableEnvironment load(Map<String,Object> bindings) {
    var env = environment(bindings);
    ConfigDataEnvironmentPostProcessor.applyTo(env);
    OnboardingInstallConfiguration.validate(env);
    return env;
  }

  @Test void configDataMustUseTheDeclaredFileEvenWhenAnotherFileHasIdenticalValues() throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    var variables = bindings(values);
    var env = environment(variables);
    ConfigDataEnvironmentPostProcessor.applyTo(env);
    assertThat(env.matchesProfiles("install")).isTrue();
    assertThat(env.containsProperty("OUF_ONB_DB_PASSWORD")).isFalse();
    assertThat(values.getProperty(PASSWORD).equals(env.getProperty(PASSWORD)))
        .as("ConfigData loaded the private password before preflight").isTrue();
    Path declared = Path.of(URI.create((String) variables.get("SPRING_CONFIG_ADDITIONAL_LOCATION")));
    for (String key : List.of(PASSWORD, STORE + "token-file")) {
      var name = ConfigurationPropertyName.of(key);
      var winner = StreamSupport.stream(ConfigurationPropertySources.get(env).spliterator(), false)
          .filter(source -> source.getConfigurationProperty(name) != null).findFirst().orElseThrow();
      assertThat(values.getProperty(key).equals(winner.getConfigurationProperty(name).getValue()))
          .as("raw binding for %s", key).isTrue();
      var origin = OriginLookup.getOrigin(winner.getUnderlyingSource(), key);
      assertThat(origin instanceof TextResourceOrigin).as("literal origin for %s", key).isTrue();
      var resource = ((TextResourceOrigin) origin).getResource();
      try {
        assertThat(Files.isSameFile(declared, Path.of(resource.getURI()))).isTrue();
      } catch (IOException | RuntimeException invalid) {
        throw new AssertionError("Cannot identify private file from " + resource.getClass().getName());
      }
    }
    OnboardingInstallConfiguration.validate(env);

    // Change the declared mount after ConfigData has read the original.
    applyBindings(env, bindings(values));
    assertThatThrownBy(() -> OnboardingInstallConfiguration.validate(env))
        .hasMessage("ONB_INSTALL_INVALID field=" + PASSWORD).hasNoCause();
  }

  @Test void identicalOverridesCannotBorrowThePrivateFileOrigin(CapturedOutput output) throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    var env = load(bindings(values));
    for (String key : List.of(PASSWORD, STORE + "token-file")) {
      env.getPropertySources().addAfter("systemEnvironment",
          new MapPropertySource("shadow", Map.of(key, values.getProperty(key))));
      assertThatThrownBy(() -> OnboardingInstallConfiguration.validate(env))
          .hasMessage("ONB_INSTALL_INVALID field=" + key).hasNoCause();
      env.getPropertySources().remove("shadow");
      OnboardingInstallConfiguration.validate(env);
    }
    assertThat(output.getAll().contains(values.getProperty(PASSWORD))).isFalse();
  }

  @Test void privateLocationIsMandatoryBeforeAndAfterConfigData() throws Exception {
    var variables = bindings(projection("https://first.invalid", "https://second.invalid", "private-canary"));
    var env = load(variables);
    variables.remove("SPRING_CONFIG_ADDITIONAL_LOCATION");
    applyBindings(env, variables);
    String message = "ONB_INSTALL_INVALID field=spring.config.additional-location";
    assertThatThrownBy(() -> OnboardingInstallConfiguration.validate(env))
        .isInstanceOf(IllegalStateException.class).hasMessage(message).hasNoCause();

    // At bootstrap the mandatory import can stop ConfigData before preflight runs.
    assertThatThrownBy(() -> load(variables)).isInstanceOf(RuntimeException.class)
        .hasMessageNotContaining("private-").hasMessageNotContaining(KEY)
        .satisfiesAnyOf(
            error -> assertThat(error).hasStackTraceContaining("SPRING_CONFIG_ADDITIONAL_LOCATION"),
            error -> assertThat(error).isInstanceOf(IllegalStateException.class).hasMessage(message).hasNoCause());
  }

  @Test void privateConfigResourceWithFileUriDoesNotNeedJavaFileAccess() throws Exception {
    var variables = bindings(projection("https://first.invalid", "https://second.invalid", "private-canary"));
    var env = environment(variables);
    ConfigDataEnvironmentPostProcessor.applyTo(env);
    URI location = URI.create((String) variables.get("SPRING_CONFIG_ADDITIONAL_LOCATION"));
    var resource = new AbstractResource() {
      @Override public String getDescription() { return "private projection"; }
      @Override public String getFilename() { return "install.properties"; }
      @Override public URI getURI() { return location; }
      @Override public InputStream getInputStream() throws IOException { return Files.newInputStream(Path.of(location)); }
    };
    var source = new PropertiesPropertySourceLoader().load("privateProjection", resource).getFirst();
    env.getPropertySources().addAfter("systemEnvironment", source);
    OnboardingInstallConfiguration.validate(env);
  }

  @Test void requiresPrivateFileAndRejectsCredentialOverrides(CapturedOutput output) throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    var variables = bindings(values);
    var env = load(variables);
    assertThat(env.matchesProfiles("install")).isTrue();
    assertThat("private-canary".equals(env.getProperty(PASSWORD))).isTrue();
    var sameValue = new HashMap<>(variables);
    sameValue.put("SPRING_DATASOURCE_PASSWORD", values.getProperty(PASSWORD));
    assertThatThrownBy(() -> load(sameValue)).hasMessage("ONB_INSTALL_INVALID field=" + PASSWORD).hasNoCause();
    var placeholder = (Properties) values.clone();
    placeholder.setProperty(PASSWORD, "${OUF_ONB_DB_USER}");
    var indirect = bindings(placeholder);
    assertThatThrownBy(() -> load(indirect)).hasMessage("ONB_INSTALL_INVALID field=" + PASSWORD).hasNoCause();
    for (String name : List.of("OUF_ONB_DB_URL", "OUF_ONB_DB_USER")) {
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

  @Test void tokenReferencesMustComeFromThePrivateProjection() throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    for (String name : List.of("OUF_ONB_SEMANTIC_TOKEN_FILE", "OUF_ONB_UDP_IDENTITY_TOKEN_FILE", STORE + "token-file")) {
      var missing = (Properties) values.clone();
      var path = missing.remove(name);
      var variables = bindings(missing);
      variables.put(name, path);
      rejected(variables);
    }
    var variables = bindings(values);
    variables.put("OUF_ONBOARDING_SEMANTIC_TOKENFILE", mounted("override", "fixture-other"));
    rejected(variables);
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
        var udp = gateway == first ? second : first;
        var values = projection(gateway.origin, gateway.origin, "private-canary");
        values.setProperty("OUF_ONB_UDP_IDENTITY_GATEWAY_URL", udp.origin);
        var env = load(bindings(values));
        transport(env).withUserConfiguration(UdpIdentityActivationVerifier.class)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .run(context -> {
              assertThat(context).hasNotFailed().hasSingleBean(ManagedFileProfileWorker.class);
              assertRead(context.getBean(GatewayManagedFileObjectStore.class),
                  context.getBean(ManagedFileContentInspector.class), gateway);
              verifyUdp(context, gateway, udp);
            });
      }
    }
  }

  private static ApplicationContextRunner transport(ConfigurableEnvironment env) {
    return new ApplicationContextRunner().withInitializer(context -> {
      context.setEnvironment(env);
      context.getBeanFactory().setConversionService(new ApplicationConversionService());
      context.getBeanFactory().registerSingleton("managedFileService", mock(ManagedFileService.class));
    }).withUserConfiguration(ManagedFileReadTransport.class, ManagedFileContentInspector.class)
        .withBean(RestClient.Builder.class, RestClient::builder);
  }

  @Test void transportAcceptsDistinctFormatLimitsWithoutInferringTypeFromTheReference() throws Exception {
    byte[] csv = "id\n1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    byte[] xlsx = ManagedIntakeFixtures.workbook();
    Path file = temp.resolve("fixture.gpkg");
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
      sql.execute("PRAGMA application_id=1196444487");
      sql.execute("CREATE TABLE gpkg_contents (table_name TEXT PRIMARY KEY)");
    }
    byte[] gpkg = Files.readAllBytes(file);
    assertThat(xlsx.length).isGreaterThan(csv.length);
    assertThat(gpkg.length).isGreaterThan(xlsx.length);
    try (var gateway = new InstallerGatewayFixture()) {
      var values = projection(gateway.origin, "https://semantic.invalid", "private-canary");
      values.setProperty("OUF_ONBOARDING_FILES_CSV_MAX_BYTES", Integer.toString(csv.length));
      values.setProperty("OUF_ONBOARDING_FILES_XLSX_MAX_BYTES", Integer.toString(xlsx.length));
      values.setProperty("OUF_ONBOARDING_FILES_GPKG_MAX_BYTES", Integer.toString(gpkg.length));
      transport(load(bindings(values))).run(context -> {
        var store = context.getBean(GatewayManagedFileObjectStore.class);
        var inspector = context.getBean(ManagedFileContentInspector.class);
        var samples = Map.of(ManagedFileContentInspector.CSV, csv,
            ManagedFileContentInspector.XLSX, xlsx, ManagedFileContentInspector.GPKG, gpkg);
        samples.forEach((type, bytes) -> {
          var format = inspector.requireFormat(type);
          assertThat(format.maxBytes()).isEqualTo(bytes.length);
          inspector.checkSize(format, bytes.length);
          gateway.content = bytes;
          var read = store.read(REF, bytes.length);
          assertThat(read).isEqualTo(bytes);
          inspector.verify(format, read);
          assertThatThrownBy(() -> inspector.checkSize(format, bytes.length + 1))
              .isInstanceOfSatisfying(DomainFailure.class, e -> assertThat(e.code()).isEqualTo("ONB_FILE_LIMIT_EXCEEDED"));
        });
        assertThat(gateway.staging).hasValue(3);
      });
      values.setProperty(STORE + "max-bytes", Integer.toString(xlsx.length));
      rejected(bindings(values));
    }
  }

  private static MockMvc registration(ManagedFileContentInspector inspector, ManagedFileService files) {
    var actors = mock(TrustedActorResolver.class);
    when(actors.requireHuman(any(), eq(UPLOAD))).thenReturn(new OnboardingService.Actor("alice", "HUMAN_USER"));
    when(files.registerOwned(isNull(), anyString(), anyString(), anyString(), anyLong(), eq("alice"),
        anyString(), eq("tenant-a"))).thenReturn(Map.of("asset_id", UUID.randomUUID()));
    return MockMvcBuilders.standaloneSetup(new ManagedFileApi(files, actors))
        .setControllerAdvice(new ProblemHandler(), new OnboardingInstallConfiguration.RegistrationLimits(inspector)).build();
  }

  private static ResultActions register(MockMvc mvc, String mediaType, long size) throws Exception {
    var input = new ManagedFileApi.RegisterRequest(null, REF, "sha256:" + "a".repeat(64),
        mediaType, size, "retention://fixture");
    return mvc.perform(post("/api/onboarding/v1/managed-files").contentType("application/json")
        .requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL, TestAuthorization.principal("alice", "HUMAN", Set.of(UPLOAD)))
        .content(new ObjectMapper().writeValueAsBytes(input)));
  }

  @Test void transportCoversNativeAccessAndShapefileWithSmallIntakeLimits() throws Exception {
    try (var gateway = new InstallerGatewayFixture()) {
      var values = projection(gateway.origin, "https://semantic.invalid", "private-canary");
      for (String format : List.of("CSV", "XLSX", "GPKG")) {
        values.setProperty("OUF_ONBOARDING_FILES_" + format + "_MAX_BYTES", Integer.toString(1 << 20));
      }
      for (int limit : List.of(1 << 20, (10 << 20) - 1, (10 << 20) + 1)) {
        values.setProperty(STORE + "max-bytes", Integer.toString(limit));
        var invalid = bindings(values);
        assertThatThrownBy(() -> load(invalid)).hasMessage("ONB_INSTALL_INVALID field=" + STORE + "max-bytes");
      }
      values.remove(STORE + "max-bytes");
      var env = load(bindings(values));
      gateway.content = new byte[2 << 20]; // Opaque to the transport. Profiling is a separate step.
      transport(env).run(context -> {
        var inspector = context.getBean(ManagedFileContentInspector.class);
        assertThat(inspector.formats().values()).hasSize(3).allMatch(format -> format.maxBytes() == 1 << 20);
        var mvc = registration(inspector, context.getBean(ManagedFileService.class));
        var store = context.getBean(GatewayManagedFileObjectStore.class);
        for (String type : List.of("application/x-msaccess", "application/vnd.ms-access", "application/zip")) {
          register(mvc, type, gateway.content.length).andExpect(status().isCreated());
          assertThat(store.read(REF, gateway.content.length)).isEqualTo(gateway.content);
        }
        assertThat(gateway.staging).hasValue(3);
        assertThat(gateway.unexpected).hasValue(0);
      });
    }
  }

  @Test void nativeRegistrationChecksSizeAgainstDeclaredMediaBeforePersisting() throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    values.setProperty("OUF_ONBOARDING_FILES_CSV_MAX_BYTES", "10");
    values.setProperty("OUF_ONBOARDING_FILES_XLSX_MAX_BYTES", "20");
    values.setProperty("OUF_ONBOARDING_FILES_GPKG_MAX_BYTES", "30");
    var inspector = new ManagedFileContentInspector(load(bindings(values)));
    var files = mock(ManagedFileService.class);
    var mvc = registration(inspector, files);
    for (var format : inspector.formats().values()) {
      for (int extra : List.of(0, 1)) {
        var result = register(mvc, format.mediaType(), format.maxBytes() + extra);
        if (extra == 0) result.andExpect(status().isCreated());
        else result.andExpect(status().is(422)).andExpect(jsonPath("$.title").value("ONB_FILE_LIMIT_EXCEEDED"));
      }
    }
    org.mockito.Mockito.verify(files, org.mockito.Mockito.times(3))
        .registerOwned(isNull(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(), anyString());
  }

  private static void assertRead(GatewayManagedFileObjectStore store, ManagedFileContentInspector inspector,
      InstallerGatewayFixture gateway) {
    var format = inspector.requireFormat("text/csv");
    assertThat(format.maxBytes()).isEqualTo(CSV.length);
    byte[] read = store.read(REF, CSV.length);
    assertThat(read).isEqualTo(CSV);
    inspector.verify(format, read);
    assertThatThrownBy(() -> inspector.checkSize(format, CSV.length + 1)).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(() -> store.read(REF, ManagedFileContentInspector.MAX_BYTES + 1L))
        .hasMessageContaining("outside intake limits");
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

  @Test void onlyInstallExcludesVerticalMappingsEvenWithThsEnabled() throws Exception {
    var values = projection("https://first.invalid", "https://second.invalid", "private-canary");
    values.setProperty("ouf.authorization.ths.enabled", "true");
    for (String profile : List.of("install", "development")) {
      var variables = bindings(values);
      variables.put("SPRING_PROFILES_ACTIVE", profile);
      var env = environment(variables);
      ConfigDataEnvironmentPostProcessor.applyTo(env);
      try (var context = new GenericWebApplicationContext(new org.springframework.mock.web.MockServletContext())) {
        context.setEnvironment(env);
        new AnnotatedBeanDefinitionReader(context).register(OnboardingInstallConfiguration.class,
            ManagedFileApi.class, SchemaNoticesApi.class, SourceApiMcpApi.class, SourceApiRecoveryApi.class,
            SourceApiRunApi.class, SourceApiThs.class);
        // Inspect real handler metadata without constructing services or connecting to a DB.
        context.addBeanFactoryPostProcessor(factory -> {
          for (String name : factory.getBeanDefinitionNames()) factory.getBeanDefinition(name).setLazyInit(true);
        });
        context.registerBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
        context.refresh();
        var paths = mappings(context);
        if ("install".equals(profile)) assertFileOnly(paths);
        else assertThat(paths).contains("/api/onboarding/v1/schema-notices",
            "/source.api/read", "/api/internal/v1/onboarding/source-api/read",
            "/api/onboarding/v1/source-api/recovery/{incidentId}/budget",
            "/api/internal/v1/onboarding/source-api/run-receipts/{sourceId}", "/trusted-human/onboarding/source-api/notices");
      }
    }
  }

  private static List<String> mappings(ConfigurableApplicationContext context) {
    return context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class)
        .getHandlerMethods().keySet().stream().flatMap(info -> info.getPatternValues().stream()).toList();
  }

  private static void assertFileOnly(List<String> paths) {
    assertThat(paths).contains("/api/onboarding/v1/managed-files/{assetId}/preview")
        .doesNotContain("/api/onboarding/v1/schema-notices")
        .noneMatch(path -> path.contains("/source-api") || path.startsWith("/source.api"));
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
      assertFileOnly(mappings(context));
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
    int other = staging.semantic.get();
    assertThat(context.getBean(DatatypeResolver.class).resolve("fixture", UUID.randomUUID().toString(),
        UUID.randomUUID().toString())).containsEntry("resolved", true);
    assertThat(semantic.semantic).hasValue(1);
    assertThat(staging.semantic).hasValue(other);
    verifyUdp(context, staging, semantic);
  }

  private static void verifyUdp(ConfigurableApplicationContext context,
      InstallerGatewayFixture staging, InstallerGatewayFixture udp) {
    int before = udp.udp.get();
    int other = staging.udp.get();
    context.getBean(UdpIdentityActivationVerifier.class).requireCurrent("fixture", "hash",
        Map.of("tenantId", TENANT, "canonicalClass", "class", "ref", "policy", "version", "1"));
    assertThat(udp.udp).hasValue(before + 1);
    assertThat(staging.udp).hasValue(other);
    assertThat(staging.unexpected).hasValue(0);
    assertThat(udp.unexpected).hasValue(0);
  }
}
