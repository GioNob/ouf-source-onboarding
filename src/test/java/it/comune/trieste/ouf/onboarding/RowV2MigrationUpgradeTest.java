package it.comune.trieste.ouf.onboarding;

import java.net.URI;
import java.sql.*;
import java.util.Objects;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RowV2MigrationUpgradeTest {
  @Test void v61KeepsPopulatedV59AndV60HistoryAndAcceptsPredecessorWrites() throws Exception {
    String url=required("OUF_ONB_DB_URL"),user=required("OUF_ONB_DB_USER"),password=required("OUF_ONB_DB_PASSWORD");
    String database="ouf_row_v60_"+UUID.randomUUID().toString().replace("-","");
    URI base=URI.create(url.substring("jdbc:".length()));
    String isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+database,base.getQuery(),base.getFragment());
    try (var control=DriverManager.getConnection(url,user,password); var admin=control.createStatement()) {
      admin.execute("CREATE DATABASE "+database);
      try {
        flyway(isolated,user,password,"59").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("insert into ouf_onboarding.row_model_catalog_event values('fixture','old','sha256:'||repeat('a',64),true)");
        }
        flyway(isolated,user,password,"60").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("insert into ouf_onboarding.row_model_intent values('fixture','issuer','subject',repeat('b',64),'PROJECT',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'sha256:'||repeat('c',64))");
        }
        flyway(isolated,user,password,"61").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("insert into ouf_onboarding.row_model_intent values('fixture','issuer','subject',repeat('e',64),'PROJECT',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'sha256:'||repeat('c',64))");
          sql.execute("insert into ouf_onboarding.row_model_catalog_event values('fixture','predecessor','sha256:'||repeat('d',64),false)");
          assertThat(one(sql,"select count(*) from ouf_onboarding.row_model_catalog_event")).isEqualTo("2");
          assertThat(one(sql,"select count(*) from ouf_onboarding.row_model_intent where event_id is null")).isEqualTo("2");
          assertThat(one(sql,"select count(*) from ouf_onboarding.published_configuration where active")).isEqualTo("0");
        }
      } finally { admin.execute("DROP DATABASE "+database+" WITH (FORCE)"); }
    }
  }

  private static Flyway flyway(String url,String user,String password,String version) {
    return Flyway.configure().dataSource(url,user,password).schemas("ouf_onboarding").defaultSchema("ouf_onboarding")
        .target(version).load();
  }

  private static String one(Statement sql,String query) throws SQLException {
    try (var rows=sql.executeQuery(query)) {
      assertThat(rows.next()).isTrue();
      String value=rows.getString(1);
      assertThat(rows.next()).isFalse();
      return value;
    }
  }

  private static String required(String name) { return Objects.requireNonNull(System.getenv(name),name+" required"); }
}
