package it.comune.trieste.ouf.onboarding;

import java.net.URI;
import java.sql.*;
import java.util.Objects;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaChangeMigrationUpgradeTest {
  @Test void v53KeepsV52RowsAndTheirIdentityAcrossOldShapeWrites() throws Exception {
    String url=required("OUF_ONB_DB_URL"),user=required("OUF_ONB_DB_USER"),password=required("OUF_ONB_DB_PASSWORD");
    String database="ouf_schema_v53_"+UUID.randomUUID().toString().replace("-","");
    URI base=URI.create(url.substring("jdbc:".length()));
    String isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+database,base.getQuery(),base.getFragment());
    try (var control=DriverManager.getConnection(url,user,password); var admin=control.createStatement()) {
      admin.execute("CREATE DATABASE "+database);
      try {
        flyway(isolated,user,password,"52").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("""
              insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
              values('fixture','Fixture','EXTERNAL_API','PULL','fixture-owner')
              """);
          sql.execute("""
              insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
              values(gen_random_uuid(),'fixture',1,'ACTIVE','sha256:'||repeat('a',64),clock_timestamp())
              """);
          sql.execute("""
              insert into ouf_onboarding.api_conversation_schema_notice
                (tenant_id,source_id,incident_key,collection,parent_version_id,publication_ref,frozen_checkpoint_ref,
                 observed_schema_ref,observed_fingerprint,observed_schema_version,state,observed_at,observation_polls,differences)
              select 'fixture-tenant','fixture','ingestion:fixture-tenant:fixture:incident','items',onboarding_version_id,
                'bundle:previous','position:frozen','schema:observed','digest','v2','OPEN',clock_timestamp(),7,'[]'
              from ouf_onboarding.onboarding_version where source_id='fixture'
              """);
          String retained=one(sql,"select to_jsonb(n)::text from ouf_onboarding.api_conversation_schema_notice n");
          String history=one(sql,"select jsonb_agg(to_jsonb(h) order by installed_rank)::text from ouf_onboarding.flyway_schema_history h");
          var candidate=flyway(isolated,user,password,"53");
          assertThat(candidate.migrate().migrationsExecuted).isEqualTo(1);
          candidate.validate();
          assertThat(one(sql,"""
              select (to_jsonb(n)-array['notice_id','expected_schema_ref','first_observed_at','observed_epoch','observed_schema',
                 'position_state','gap_from_checkpoint_ref','review_parent_version_id','resolution_reason'])::text
              from ouf_onboarding.api_conversation_schema_notice n
              """)).isEqualTo(retained);
          assertThat(one(sql,"""
              select jsonb_agg(to_jsonb(h) order by installed_rank)::text from ouf_onboarding.flyway_schema_history h
              where version is distinct from '53'
              """)).isEqualTo(history);
          String identity=one(sql,"select notice_id::text from ouf_onboarding.api_conversation_schema_notice");
          assertThat(UUID.fromString(identity)).isNotNull();
          sql.execute("update ouf_onboarding.api_conversation_schema_notice set expected_schema_ref='schema:approved'");
          sql.execute("""
              update ouf_onboarding.api_conversation_schema_notice
              set state='RESOLVED',observation_polls=8,observed_at=clock_timestamp()
              where incident_key='ingestion:fixture-tenant:fixture:incident'
              """);
          assertThat(one(sql,"select notice_id::text from ouf_onboarding.api_conversation_schema_notice")).isEqualTo(identity);
          assertThat(one(sql,"select expected_schema_ref from ouf_onboarding.api_conversation_schema_notice")).isEqualTo("schema:approved");
          assertThat(one(sql,"select state from ouf_onboarding.api_conversation_schema_notice")).isEqualTo("RESOLVED");
          assertThat(candidate.migrate().migrationsExecuted).isZero();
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
