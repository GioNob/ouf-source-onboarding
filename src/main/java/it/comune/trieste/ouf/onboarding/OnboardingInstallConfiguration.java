package it.comune.trieste.ouf.onboarding;

import it.comune.trieste.ouf.onboarding.api.ManagedFileApi;
import it.comune.trieste.ouf.onboarding.api.SchemaNoticesApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiMcpApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiRecoveryApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiRunApi;
import it.comune.trieste.ouf.onboarding.api.SourceApiThs;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.origin.Origin;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.MethodParameter;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

@Configuration(proxyBeanMethods = false)
@Profile("install")
class OnboardingInstallConfiguration {
  // Native registration has the media type. A subsequent object read only has a reference and length.
  @Profile("install")
  @ControllerAdvice(assignableTypes = ManagedFileApi.class)
  static class RegistrationLimits extends RequestBodyAdviceAdapter {
    private final ManagedFileContentInspector inspector;

    RegistrationLimits(ManagedFileContentInspector inspector) { this.inspector = inspector; }

    @Override public boolean supports(MethodParameter parameter, Type type,
        Class<? extends HttpMessageConverter<?>> converter) {
      return type == ManagedFileApi.RegisterRequest.class;
    }

    @Override public Object afterBodyRead(Object body, HttpInputMessage input, MethodParameter parameter,
        Type type, Class<? extends HttpMessageConverter<?>> converter) {
      var request = (ManagedFileApi.RegisterRequest) body;
      // Other native formats (e.g. Shapefile) retain their existing profiling contract.
      if (request.mediaType() != null && Set.of(ManagedFileContentInspector.CSV, ManagedFileContentInspector.XLSX,
          ManagedFileContentInspector.GPKG).contains(request.mediaType())) {
        inspector.checkSize(inspector.requireFormat(request.mediaType()), request.sizeBytes());
      }
      return body;
    }
  }

  // Validate before the pool, IAM discovery or any scheduled consumer can start.
  @Bean
  static BeanDefinitionRegistryPostProcessor installPreflight(ConfigurableEnvironment env) {
    return registry -> {
      validate(env);
      // Remove only the dedicated controllers before MVC discovers request mappings.
      var vertical = Set.of(SchemaNoticesApi.class.getName(), SourceApiMcpApi.class.getName(),
          SourceApiRecoveryApi.class.getName(), SourceApiRunApi.class.getName(), SourceApiThs.class.getName());
      for (String name : registry.getBeanDefinitionNames()) {
        String type = registry.getBeanDefinition(name).getBeanClassName();
        if (type != null && vertical.contains(type)) registry.removeBeanDefinition(name);
      }
    };
  }

  @Bean
  SmartInitializingSingleton validateInstalledSchema(DataSource dataSource) {
    return () -> Flyway.configure().dataSource(dataSource).schemas("ouf_onboarding")
        .defaultSchema("ouf_onboarding").createSchemas(false).load().validate();
  }

  static void validate(ConfigurableEnvironment env) {
    var check = new InstallProjection();
    try {
      check.validateProjection(env);
    } catch (IOException | RuntimeException invalid) {
      // Never pass a binding/URI/IO exception (possibly containing private values) to Boot.
      throw new IllegalStateException("ONB_INSTALL_INVALID field=" + check.field());
    }
  }

}

/** Per-check state keeps errors limited to a structural field name. */
final class InstallProjection {
  private static final String PREFIX = "ouf.onboarding.";
  private String field;

  String field() { return field; }

  void validateProjection(ConfigurableEnvironment env) throws IOException {
    for (String forbidden : List.of("OUF_ONB_DB_PASSWORD", "spring.datasource.hikari.password",
        "spring.datasource.hikari.username", "spring.datasource.hikari.jdbc-url", "spring.datasource.jndi-name",
        "spring.datasource.hikari.data-source-class-name", "spring.datasource.hikari.data-source-properties.password",
        "spring.datasource.hikari.data-source-properties.user",
        PREFIX + "staging.bucket", PREFIX + "source-api.gateway-base-url", PREFIX + "source-api.custody-directory")) {
      field = forbidden;
      require(!env.containsProperty(forbidden));
    }
    require("false".equals(required(env, "spring.flyway.enabled")));
    Path projection = privateProjection(env);
    verifyPrivateProperty(env, projection, "spring.datasource.password");
    String jdbc = required(env, "OUF_ONB_DB_URL");
    require(jdbc.startsWith("jdbc:postgresql://"));
    URI database = URI.create(jdbc.substring(5));
    require(database.getHost() != null && database.getRawUserInfo() == null && database.getRawFragment() == null
        && database.getPort() > 0 && database.getPort() <= 65535 && database.getPath().matches("/[^/]+"));
    if (database.getQuery() != null) {
      for (String parameter : database.getQuery().split("&")) {
        require(!parameter.matches("(?i)(user|password|sslpassword|service)(=.*)?"));
      }
    }
    require(jdbc.equals(required(env, "spring.datasource.url")));
    String user = required(env, "OUF_ONB_DB_USER");
    require(user.equals(required(env, "spring.datasource.username")));
    number(env, "server.port", 1, 65535);
    require("true".equals(required(env, "ouf.iam.enabled")));
    endpoint(required(env, "ouf.iam.issuer"), true);
    required(env, "ouf.iam.audience");
    require(ZoneId.getAvailableZoneIds().contains(required(env, PREFIX + "source-time-zone")));
    // Native Access and Shapefile registrations can use the full profiling limit.
    int ceiling = number(env, PREFIX + "object-store.max-bytes",
        ManagedFileContentInspector.MAX_BYTES, ManagedFileContentInspector.MAX_BYTES);
    for (String format : List.of("csv", "xlsx", "gpkg")) {
      number(env, PREFIX + "files." + format + ".max-bytes", 1, ceiling);
    }
    number(env, PREFIX + "preview.max-response-bytes", 8192, 786432);
    endpoint(required(env, PREFIX + "object-store.gateway-base-url"), false);
    String route = required(env, PREFIX + "object-store.read-path");
    require(route.matches("/[a-zA-Z0-9._~:/-]+") && !route.contains("//")
        && !List.of(route.split("/")).contains("..") && URI.create(route).normalize().getRawPath().equals(route));
    endpoint(required(env, PREFIX + "semantic.gateway-url"), false);
    endpoint(required(env, PREFIX + "udp-identity.gateway-url"), false);

    verifyPrivateProperty(env, projection, PREFIX + "object-store.token-file");
    verifyTokenReference(env, projection, "OUF_ONB_SEMANTIC_TOKEN_FILE", "semantic");
    verifyTokenReference(env, projection, "OUF_ONB_UDP_IDENTITY_TOKEN_FILE", "udp-identity");
    var credentials = new HashSet<String>();
    for (String role : List.of("object-store", "semantic", "udp-identity")) {
      String token = readPrivateFile(env, PREFIX + role + ".token-file");
      require(!token.isEmpty() && token.length() <= 16384 && token.chars().allMatch(c -> c >= 33 && c <= 126)
          && credentials.add(token));
    }
    String key = readPrivateFile(env, PREFIX + "preview.cursor-key-file");
    require(key.matches("[a-fA-F0-9]{64}") && !credentials.contains(key));
  }

  private Path privateProjection(ConfigurableEnvironment env) throws IOException {
    String location = required(env, "spring.config.additional-location");
    require(location.startsWith("file:") && !location.contains(",") && !location.contains(";"));
    Path file = Path.of(URI.create(location));
    checkPrivateFile(file);
    return file;
  }

  private void verifyPrivateProperty(ConfigurableEnvironment env, Path file, String key) throws IOException {
    String value = required(env, key);
    var name = ConfigurationPropertyName.of(key);
    for (var source : ConfigurationPropertySources.get(env)) {
      var property = source.getConfigurationProperty(name);
      if (property == null) continue;
      // Relaxed binding decides precedence. Only the literal key on that source can prove custody.
      require(value.equals(property.getValue()) && !value.contains("${"));
      verifyFileOrigin(file, OriginLookup.getOrigin(source.getUnderlyingSource(), key));
      return;
    }
    throw new IllegalArgumentException();
  }

  // The uppercase C3 aliases are literal keys in the private file, resolved by application.yml.
  private void verifyTokenReference(ConfigurableEnvironment env, Path file, String alias, String role) throws IOException {
    String path = required(env, PREFIX + role + ".token-file");
    field = alias;
    for (var source : env.getPropertySources()) {
      if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) continue;
      Object raw = source.getProperty(alias);
      if (raw == null) continue;
      require(path.equals(raw));
      verifyFileOrigin(file, OriginLookup.getOrigin(source, alias));
      return;
    }
    throw new IllegalArgumentException();
  }

  private static void verifyFileOrigin(Path file, Origin origin) throws IOException {
    // A Spring Resource can expose a local URI without implementing Resource.getFile().
    if (!(origin instanceof TextResourceOrigin text)) throw new IllegalArgumentException();
    URI uri = text.getResource().getURI();
    require("file".equals(uri.getScheme()) && uri.getRawAuthority() == null
        && Files.isSameFile(file, Path.of(uri)));
  }

  private String readPrivateFile(ConfigurableEnvironment env, String name) throws IOException {
    Path file = Path.of(required(env, name));
    checkPrivateFile(file);
    return Files.readString(file).strip();
  }

  private static void checkPrivateFile(Path file) throws IOException {
    require(file.isAbsolute() && Files.isRegularFile(file) && Files.isReadable(file));
    // Check access and POSIX mode locally. The mount identity and ro flag are A2 evidence.
    if (Files.isWritable(file)) {
      var mode = Files.getPosixFilePermissions(file);
      require(!mode.contains(PosixFilePermission.OWNER_WRITE) && !mode.contains(PosixFilePermission.GROUP_WRITE)
          && !mode.contains(PosixFilePermission.OTHERS_WRITE));
    }
  }

  private static void endpoint(String value, boolean issuer) {
    URI uri = URI.create(value);
    require(Set.of("http", "https").contains(uri.getScheme()) && uri.getHost() != null
        && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
        && uri.getPort() != 0 && uri.getPort() <= 65535
        && (issuer || Set.of("", "/").contains(uri.getRawPath())));
  }

  private int number(ConfigurableEnvironment env, String name, int min, int max) {
    int value = Integer.parseInt(required(env, name));
    require(value >= min && value <= max);
    return value;
  }

  private String required(ConfigurableEnvironment env, String name) {
    field = name;
    String value = env.getRequiredProperty(name);
    require(!value.isBlank());
    return value;
  }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException();
  }
}
