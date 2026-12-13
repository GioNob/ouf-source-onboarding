package it.comune.trieste.ouf.onboarding;

import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import java.io.IOException;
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
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;

@Configuration(proxyBeanMethods = false)
@Profile("install")
class OnboardingInstallConfiguration {
  // Validate before the pool, IAM discovery or any scheduled consumer can start.
  @Bean
  static BeanFactoryPostProcessor installPreflight(ConfigurableEnvironment env) {
    return factory -> validate(env);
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
    verifyPasswordSource(env);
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
    int limit = number(env, PREFIX + "files.csv.max-bytes", 1, ManagedFileContentInspector.MAX_BYTES);
    require(number(env, PREFIX + "object-store.max-bytes", 1, ManagedFileContentInspector.MAX_BYTES) == limit);
    number(env, PREFIX + "preview.max-response-bytes", 8192, 786432);
    endpoint(required(env, PREFIX + "object-store.gateway-base-url"), false);
    String route = required(env, PREFIX + "object-store.read-path");
    require(route.matches("/[a-zA-Z0-9._~:/-]+") && !route.contains("//")
        && !List.of(route.split("/")).contains("..") && URI.create(route).normalize().getRawPath().equals(route));
    endpoint(required(env, PREFIX + "semantic.gateway-url"), false);
    endpoint(required(env, PREFIX + "udp-identity.gateway-url"), false);

    var credentials = new HashSet<String>();
    for (String role : List.of("object-store", "semantic", "udp-identity")) {
      String token = readPrivateFile(env, PREFIX + role + ".token-file");
      require(!token.isEmpty() && token.length() <= 16384 && token.chars().allMatch(c -> c >= 33 && c <= 126)
          && credentials.add(token));
    }
    String key = readPrivateFile(env, PREFIX + "preview.cursor-key-file");
    require(key.matches("[a-fA-F0-9]{64}") && !credentials.contains(key));
  }

  private void verifyPasswordSource(ConfigurableEnvironment env) throws IOException {
    String location = required(env, "spring.config.additional-location");
    require(location.startsWith("file:") && !location.contains(",") && !location.contains(";"));
    Path file = Path.of(URI.create(location));
    checkPrivateFile(file);
    String password = required(env, "spring.datasource.password");
    var name = ConfigurationPropertyName.of("spring.datasource.password");
    for (var source : ConfigurationPropertySources.get(env)) {
      var property = source.getConfigurationProperty(name);
      if (property == null) continue;
      require(property.getOrigin() instanceof TextResourceOrigin origin
          && Files.isSameFile(file, origin.getResource().getFile().toPath())
          && password.equals(property.getValue()));
      return;
    }
    throw new IllegalArgumentException();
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
