package it.comune.trieste.ouf.onboarding;

import java.net.URI;
import java.sql.*;
import java.util.Objects;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RowV2MigrationUpgradeTest {
  @Test void v62KeepsPopulatedV59AndV60HistoryAndAcceptsPredecessorWrites() throws Exception {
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
                version,authenticated_at_ms,issued_at_ms,expires_at_ms,unit_ref,profile_version,discovery_kind,discovery_version)
              select gen_random_uuid(),'fixture',repeat('c',64),profile_id,repeat('b',64),'issuer','fixture',
                'subject','client','workload',array['semantic.search.batch','semantic.discovery.request',
                  'semantic.discovery.status','semantic.discovery.candidates'],repeat('d',64),repeat('e',64),
                repeat('f',64),array['ouf.semantic.search','ouf.semantic.discovery'],gen_random_uuid(),k,k,
                repeat('a',64),1,'ACTIVE',1,ms,ms,ms+86400000,'collection:0',1,'API_SCHEMA',1
              from pin cross join (select gen_random_uuid() k,
                floor(extract(epoch from clock_timestamp())*1000)::bigint as ms) seed
              """);
        }
        flyway(isolated,user,password,"60").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
          sql.execute("insert into ouf_onboarding.row_model_intent values('fixture','issuer','subject',repeat('b',64),'PROJECT',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'sha256:'||repeat('c',64))");
        }
        flyway(isolated,user,password,"61").migrate();
        flyway(isolated,user,password,"62").migrate();
        try (var data=DriverManager.getConnection(isolated,user,password); var sql=data.createStatement()) {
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
