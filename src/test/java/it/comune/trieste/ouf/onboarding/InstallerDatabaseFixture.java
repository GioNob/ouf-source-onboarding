package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Properties;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;

/** Dedicated local test cluster. Only the freshly created database receives migrations and grants. */
final class InstallerDatabaseFixture implements AutoCloseable {
  private final Properties config = new Properties();
  private final String database = "onb_fixture_" + UUID.randomUUID().toString().replace("-", "");
  final String url;
  final String appUser;

  InstallerDatabaseFixture() throws Exception {
    String path = System.getenv("OUF_ONB_TEST_DB_PROPERTIES");
    if (path == null || path.isBlank()) {
      String ci = System.getenv("CI");
      if ("true".equalsIgnoreCase(System.getenv("GITHUB_ACTIONS"))
          || "true".equalsIgnoreCase(ci) || "1".equals(ci)) {
        throw new IllegalStateException("OUF_ONB_TEST_DB_PROPERTIES is required in CI");
      }
      Assumptions.abort("Local PostgreSQL fixture not configured (OUF_ONB_TEST_DB_PROPERTIES)");
    }
    try (var stream = Files.newInputStream(Path.of(path))) {
      config.load(stream);
    }
    String control = config.getProperty("url");
    if (!control.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException("Expected local PostgreSQL");
    URI base = URI.create(control.substring(5));
    if (base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
        || base.getPort() < 1 || base.getHost() == null || !base.getHost().matches("[0-9a-fA-F.:\\[\\]]+")
        || !InetAddress.getByName(base.getHost()).isLoopbackAddress()) {
      throw new IllegalArgumentException("Expected isolated loopback database");
    }
    url = "jdbc:" + base.resolve("/" + database);
    appUser = config.getProperty("appUser");
    if (!appUser.matches("[a-z][a-z0-9_]{0,62}") || appUser.equals(config.getProperty("migrationUser"))
        || appPassword().isBlank()) throw new IllegalArgumentException("Separate application role required");
    control("CREATE DATABASE " + database + " TEMPLATE template0");
  }

  String appPassword() {
    return config.getProperty("appPassword");
  }

  void migrate() throws Exception {
    String owner = config.getProperty("migrationUser");
    String password = config.getProperty("migrationPassword");
    try (var connection = DriverManager.getConnection(url, owner, password);
         var sql = connection.createStatement()) {
      try (var rows = sql.executeQuery("SELECT to_regnamespace('ouf_onboarding') IS NULL")) {
        assertThat(rows.next() && rows.getBoolean(1)).isTrue();
      }
      var flyway = Flyway.configure().dataSource(url, owner, password)
          .schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load();
      assertThat(flyway.migrate().migrationsExecuted).isPositive();
      flyway.validate();
      for (String schema : new String[]{"ouf_onboarding", "ouf_authorization", "ouf_installation"}) {
        sql.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + appUser);
        sql.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA " + schema + " TO " + appUser);
        sql.execute("GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA " + schema + " TO " + appUser);
      }
      sql.execute("REVOKE INSERT, UPDATE, DELETE ON ouf_onboarding.flyway_schema_history FROM " + appUser);
    }
  }

  String history() throws Exception {
    try (var connection = DriverManager.getConnection(url, appUser, appPassword());
         var sql = connection.createStatement()) {
      try (var permissions = sql.executeQuery("""
          SELECT NOT has_schema_privilege('ouf_onboarding','CREATE')
              AND NOT has_table_privilege('ouf_onboarding.flyway_schema_history','UPDATE')
              AND NOT has_database_privilege(current_database(),'CREATE')
          """)) {
        assertThat(permissions.next() && permissions.getBoolean(1)).isTrue();
      }
      try (var rows = sql.executeQuery("""
          SELECT json_agg(json_build_array(version, checksum, success) ORDER BY installed_rank)::text,
                 bool_and(success AND checksum IS NOT NULL)
          FROM ouf_onboarding.flyway_schema_history WHERE version IS NOT NULL
          """)) {
        assertThat(rows.next() && rows.getBoolean(2)).isTrue();
        return rows.getString(1);
      }
    }
  }

  private void control(String command) throws Exception {
    try (var connection = DriverManager.getConnection(config.getProperty("url"),
             config.getProperty("migrationUser"), config.getProperty("migrationPassword"));
         Statement sql = connection.createStatement()) {
      sql.execute(command);
    }
  }

  @Override public void close() throws Exception {
    control("DROP DATABASE " + database);
  }
}
