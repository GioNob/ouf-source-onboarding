package it.comune.trieste.ouf.onboarding;

import java.net.URI;
import java.sql.*;
import java.util.Objects;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RowV2MigrationUpgradeTest {
  @Test void v63KeepsPopulatedV56ThroughV62HistoryAndAcceptsPredecessorWrites() throws Exception {
    String url=required("OUF_ONB_DB_URL"),user=required("OUF_ONB_DB_USER"),password=required("OUF_ONB_DB_PASSWORD");
    String database="ouf_row_v60_"+UUID.randomUUID().toString().replace("-","");
    URI base=URI.create(url.substring("jdbc:".length()));
    String isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+database,base.getQuery(),base.getFragment());
    try (var control=DriverManager.getConnection(url,user,password); var admin=control.createStatement()) {
      admin.execute("CREATE DATABASE "+database);
      try {
        flyway(isolated,user,password,"56").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("""
              with pin as (
                insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,
                  profile_version,prepared_by,schema_version,fields_sha256,source_schema,unit_profile,schema_hash,
                  extraction,readiness,status)
                values(gen_random_uuid(),'fixture','gateway://sources/fixture','items','fixture',1,'subject','v1',
                  repeat('a',64),'{}','{}','sha256:'||repeat('b',64),'{}','{}','READY')
                returning profile_id)
              insert into ouf_authorization.analysis_mandate_api(mandate_ref,installation,analysis_id,
                profile_id,schema_hash,issuer,tenant,subject_id,client_id,mcp_workload,operations,policy_epoch,
                policy_bundle_hash,rights_hash,scopes,start_ref,command_key,issue_key,issue_hash,generation,state,
                version,authenticated_at_ms,issued_at_ms,expires_at_ms,unit_ref,profile_version)
              select gen_random_uuid(),'fixture',repeat('c',64),profile_id,repeat('b',64),'issuer','fixture',
                'subject','client','workload',array['semantic.search.batch','semantic.discovery.request',
                  'semantic.discovery.status','semantic.discovery.candidates'],repeat('d',64),repeat('e',64),
                repeat('f',64),array['ouf.semantic.search','ouf.semantic.discovery'],gen_random_uuid(),k,k,
                repeat('a',64),1,'ACTIVE',1,ms,ms,ms+86400000,'collection:0',1
              from pin cross join (select gen_random_uuid() k,
                floor(extract(epoch from clock_timestamp())*1000)::bigint as ms) seed
              """);
        }
        flyway(isolated,user,password,"59").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("insert into ouf_onboarding.row_model_catalog_event values('fixture','old','sha256:'||repeat('a',64),true)");
          sql.execute("""
              insert into ouf_authorization.analysis_mandate_api
              select gen_random_uuid(),installation,repeat('9',64),profile_id,schema_hash,issuer,tenant,subject_id,
                client_id,mcp_workload,operations,policy_epoch,policy_bundle_hash,rights_hash,scopes,gen_random_uuid(),
                gen_random_uuid(),gen_random_uuid(),issue_hash,generation,state,version,terminal_reason,authenticated_at_ms,
                issued_at_ms,expires_at_ms,unit_ref,profile_version,'API_SCHEMA',1
              from ouf_authorization.analysis_mandate_api where discovery_kind is null
              """);
        }
        flyway(isolated,user,password,"60").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("insert into ouf_onboarding.row_model_intent values('fixture','issuer','subject',repeat('b',64),'PROJECT',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'sha256:'||repeat('c',64))");
        }
        flyway(isolated,user,password,"61").migrate();
        flyway(isolated,user,password,"62").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("""
              insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
                stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at)
              values(gen_random_uuid(),'fixture','old','old','ONBOARDING','PUBLISH','PUBLISH:old',1,
                gen_random_uuid(),1,'old',true,clock_timestamp())
              """);
        }
        flyway(isolated,user,password,"63").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          assertThat(one(sql,"select count(*) from ouf_onboarding.row_unproven_control")).isEqualTo("1");
          assertThat(one(sql,"select count(*) from ouf_onboarding.row_live_decision")).isEqualTo("0");
          assertThat(one(sql,"select count(*) from ouf_authorization.analysis_mandate_api where discovery_kind is null"))
              .isEqualTo("1");
          assertThat(one(sql,"""
              select count(*) from ouf_authorization.analysis_mandate_api
              where state='ACTIVE' and discovery_kind='API_SCHEMA' and discovery_version=1
                and unit_ref='collection:0' and expires_at_ms>extract(epoch from clock_timestamp())*1000
              """)).isEqualTo("1");
          sql.execute("insert into ouf_onboarding.row_model_intent values('fixture','issuer','subject',repeat('e',64),'PROJECT',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'sha256:'||repeat('c',64))");
          sql.execute("insert into ouf_onboarding.row_model_catalog_event values('fixture','predecessor','sha256:'||repeat('d',64),false)");
          assertThat(one(sql,"select count(*) from ouf_onboarding.row_model_catalog_event")).isEqualTo("2");
          assertThat(one(sql,"select count(*) from ouf_onboarding.row_model_intent where event_id is null")).isEqualTo("2");
          assertThat(one(sql,"select count(*) from ouf_onboarding.published_configuration where active")).isEqualTo("0");
          var json=new com.fasterxml.jackson.databind.ObjectMapper();
          var root=java.nio.file.Path.of("contracts","row-qualification");
          var doc=json.readTree(java.nio.file.Files.readAllBytes(root.resolve("envelope.json")));
          var publication=doc.required("publication");
          var mapping=doc.required("mapping");
          try (var seed=data.prepareStatement("""
              with source as (
                insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
                values(?,'Fixture','EXTERNAL_API','PULL','test') returning source_id
              ), version as (
                insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,
                  configuration_hash,configuration,frozen_at)
                select ?,source_id,1,'ACTIVE',?,cast(? as jsonb),now() from source returning *
              )
              insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,
                bundle_version,bundle,checksum,active,effective_from)
              select gen_random_uuid(),source_id,onboarding_version_id,1,cast(? as jsonb),?,true,now() from version
              """)) {
            seed.setString(1,mapping.at("/scope/sourceId").asText());
            seed.setObject(2,UUID.fromString(mapping.get("onboardingVersionId").asText()));
            seed.setString(3,mapping.get("configurationHash").asText());
            seed.setString(4,java.nio.file.Files.readString(root.resolve("configuration.json")));
            seed.setString(5,publication.toString());
            seed.setString(6,publication.get("checksum").asText());
            assertThat(seed.executeUpdate()).isEqualTo(1);
          }
          assertThat(json.readTree(one(sql,"select bundle::text from ouf_onboarding.published_configuration where active")))
              .isEqualTo(publication);
          sql.execute("""
              update ouf_authorization.analysis_mandate_api set state='REVOKED',version=2,terminal_reason='TEST'
              where discovery_kind='API_SCHEMA'
              """);
          assertThat(one(sql,"select count(*) from ouf_authorization.analysis_mandate_api where state='ACTIVE'"))
              .isEqualTo("1");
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
