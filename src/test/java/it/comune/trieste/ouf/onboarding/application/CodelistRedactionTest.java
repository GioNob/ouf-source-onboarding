package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.net.URI;
import java.sql.DriverManager;
import java.time.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CodelistRedactionTest {
  @Test void v87IsolatesProtectedValuesFromPredecessorReaders() throws Exception {
    String url=System.getenv("OUF_ONB_DB_URL"),user=System.getenv("OUF_ONB_DB_USER"),password=System.getenv("OUF_ONB_DB_PASSWORD");
    URI base=URI.create(url.substring(5));
    String name="ouf_codelist_"+UUID.randomUUID().toString().replace("-","");
    String local="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
    try(var control=DriverManager.getConnection(url,user,password);var admin=control.createStatement()) {
      admin.execute("create database "+name);
      try {
        var ds=new DriverManagerDataSource(local,user,password);
        var db=JdbcClient.create(ds);
        Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target("81").load().migrate();
        var hashes=new CanonicalHash(JSON);
        var cursors=new DistinctValuesCursors(JSON,new byte[32],Clock.systemUTC(),Duration.ofMinutes(15));
        var files=new ManagedFileService(db,JSON,hashes,new ManagedFileProfiler(),
            new TransactionTemplate(new DataSourceTransactionManager(ds)),null,null,
            new ManagedPreviewPaging(JSON,hashes,cursors,786432),null,null,null);
        byte[] csv="code,unused\nprivate,1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        UUID asset=(UUID)files.registerOwned(null,"object://staging/test",hashes.ofBytes(csv),"text/csv",
            csv.length,"owner","retention://test","tenant").get("asset_id");
        db.sql("""
            insert into ouf_onboarding.file_profile
              (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref)
            values(gen_random_uuid(),:a,1,'CSV','{}','[]','[]','profile://legacy')
            """).param("a",asset).update();
        Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target("82").load().migrate();
        db.sql("""
            insert into ouf_onboarding.file_profile
              (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,
               distinct_cell_values,redacted_sample,codelist_protected)
            values(gen_random_uuid(),:a,2,'CSV','{}','[]','[]','profile://existing','private','["private"]',true)
            """).param("a",asset).update();
        // A call lost before the upgrade, not yet paused and without a recorded cause.
        for (String binding:List.of("codelist-v1:tenant","other:tenant"))
          db.sql("""
              insert into ouf_onboarding.api_fetch_recovery(tenant_id,binding_ref,resource_key,attempts,fence,deadline,retry_at)
              values('tenant',:b,'lost',1,gen_random_uuid(),clock_timestamp(),clock_timestamp())
              """).param("b",binding).update();
        Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target("87").load().migrate();
        assertEquals("codelist-v1:tenant=SOURCE_OUTCOME_UNKNOWN,other:tenant=",db.sql("""
            select string_agg(binding_ref||'='||coalesce(last_code,''),',' order by binding_ref)
            from ouf_onboarding.api_fetch_recovery where resource_key='lost'
            """).query(String.class).single());
        assertTrue(db.sql("select bool_and(codelist_protected and distinct_cell_values is null and redacted_sample='[]'::jsonb) from ouf_onboarding.file_profile")
            .query(Boolean.class).single());

        Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target("89").load().migrate();
        assertEquals(java.util.List.of("87","88","89"),db.sql("""
            select version from ouf_onboarding.flyway_schema_history
            where version in ('87','88','89') and success order by installed_rank
            """).query(String.class).list());
        db.sql("select reader_revision,reader_scope,proposal_hash from ouf_onboarding.csv_revision limit 0").query().listOfRows();

        // Keep the historical migration checks above. Current profiling also uses Excel provenance and header decisions.
        Flyway.configure().dataSource(ds).schemas("ouf_onboarding").load().migrate();
        ReflectionTestUtils.setField(files,"codelistEnabled",true);
        UUID id=(UUID)files.profile(asset,csv,"profile://protected").get("profile_id");
        ChatUnitFixture.confirmCsv(files,asset,id,"tenant","owner");
        ReflectionTestUtils.setField(files,"codelistEnabled",false);
        // The predecessor reads these columns directly, without using the marker.
        assertTrue(db.sql("""
            select distinct_cell_values is null and redacted_sample='[]'::jsonb
              and position('private' in row_to_json(f)::text)=0
            from ouf_onboarding.file_profile f where profile_id=:p
            """).param("p",id).query(Boolean.class).single());
        assertTrue(db.sql("select distinct_cell_values like '%private%' from ouf_onboarding.codelist_profile_values where profile_id=:p")
            .param("p",id).query(Boolean.class).single());
        assertTrue(db.sql("select codelist_protected from ouf_onboarding.file_profile where profile_id=:p")
            .param("p",id).query(Boolean.class).single());
        var failure=assertThrows(org.springframework.dao.DataAccessException.class,()->db.sql(
            "update ouf_onboarding.file_profile set codelist_protected=false where profile_id=:p").param("p",id).update());
        assertEquals("23001",((java.sql.SQLException)failure.getMostSpecificCause()).getSQLState());
        for(var page:List.of(files.previewProfile(asset,id,"tenant","owner"),
            files.previewProfile(asset,id,"tenant","owner",Map.of("status","SUCCEEDED","resultRef",id)),
            files.previewColumns(asset,id,"tenant","owner",null,0,1,null))) {
          assertTrue(page.containsKey("columns"));
          assertFalse(page.containsKey("redactedSample"));
          assertFalse(page.toString().contains("private"));
          assertFalse(page.toString().contains("distinctValues"));
        }
        assertEquals("ONB_DISTINCT_VALUES_CURSOR_INVALID",assertThrows(DomainFailure.class,
            ()->files.previewColumns(asset,id,"tenant","owner",null,0,1,"legacy")).code());
        // A later V80 practice promotes its pinned profile and protects subsequent profiling.
        UUID practice=UUID.randomUUID();
        UUID later=(UUID)files.registerOwned(null,"object://staging/later",hashes.ofBytes(csv),"text/csv",
            csv.length,"owner","retention://test","tenant").get("asset_id");
        files.profile(later,csv,"profile://before");
        assertTrue(db.sql("select distinct_cell_values like '%private%' and not codelist_protected from ouf_onboarding.file_profile where asset_id=:a")
            .param("a",later).query(Boolean.class).single());
        db.sql("""
            insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
            values('csv','CSV','INTERNAL_MANAGED','MANAGED','owner')
            """).update();
        db.sql("""
            insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state)
            values(:p,'csv',1,'DRAFT')
            """).param("p",practice).update();
        db.sql("""
            insert into ouf_onboarding.csv_practice(practice_id,tenant_id,issuer,subject_id,source_id,
              asset_id,profile_id,staging_ref,source_document,policy_hash,command_key,request_hash)
            select :p,'tenant','issuer','owner','csv',asset_id,profile_id,'object://staging/later','{}',
              :hash,gen_random_uuid(),:hash from ouf_onboarding.file_profile where asset_id=:a and version=1
            """).param("a",later).param("p",practice).param("hash",hashes.ofBytes(csv)).update();
        db.sql("""
            insert into ouf_onboarding.codelist_practice(tenant_id,practice_id,analysis_id,revision,field_name,
              expected_version,profile,checkpoint,evidence_ref,evidence_hash,receipt_hash,receipt,candidate)
            values('tenant',:p,gen_random_uuid(),1,'code',1,'ouf.codelist.v1','VERIFIED','ref',:hash,:hash,'{}','{}')
            """).param("p",practice).param("hash",hashes.ofBytes(csv)).update();
        files.profile(later,csv,"profile://repeated");
        // Even a writer using the predecessor column list inherits protection for this asset.
        db.sql("""
            insert into ouf_onboarding.file_profile
              (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,distinct_cell_values)
            values(gen_random_uuid(),:a,3,'CSV','{}','[]','[]','profile://old','private')
            """).param("a",later).update();
        assertTrue(db.sql("select bool_and(distinct_cell_values is null and redacted_sample='[]'::jsonb) from ouf_onboarding.file_profile")
            .query(Boolean.class).single());
        assertTrue(db.sql("select bool_and(codelist_protected) from ouf_onboarding.file_profile").query(Boolean.class).single());
      } finally { admin.execute("drop database "+name+" with (force)"); }
    }
  }

  @Test void disabledSwitchCannotExposeRetainedValues() {
    Map<String,Object> cached=Map.of("status","SUCCEEDED","samples",List.of("private"),
        "columns",List.of(Map.of("name","field","distinctValues",List.of("private"),
            "distinctValuesCursor","private","distinctValuesComplete",false)));
    for (var view:List.of(ManagedMcpObservation.profile(cached),
        ManagedMcpObservation.preview(cached,ManagedMcpObservation.State.PROFILE_COLUMNS,
            ManagedMcpObservation.Reason.COLUMN_PAGE))) {
      assertFalse(view.toString().contains("private"));
      assertFalse(view.toString().contains("READ_DISTINCT_VALUES"));
      assertEquals(List.of(Map.of("dataAccessLabel","RESTRICTED")),view.get("columns"));
    }
  }

  @Test void invalidatingBeforeAssessmentConsumesTheSavedReceiptRevision() {
    var projected=JSON.createObjectNode().put("revision",0).put("state","PROJECTED");
    projected.putArray("codelists").addObject();
    projected.putObject("pending").put("revision",1).putObject("plan").putArray("leaves")
        .addObject().putObject("codelist").put("contract","ouf.codelist.rule.v1");
    var invalid=RowReview.invalidate(projected);
    assertEquals(1,invalid.required("revision").asInt());
    assertFalse(invalid.has("pending"));
    assertEquals(0,projected.required("revision").asInt());
  }

  @Test void cachedAndPagedPreviewsReleaseStructureOnly() {
    var column=Map.of("name","field","distinctValues",List.of("private"),"distinctValuesCursor","private",
        "examples",List.of("private"),"distribution",Map.of("private",1),"distinctValuesComplete",false);
    var view=ManagedMcpObservation.preview(Map.of("metadata",Map.of("layers",List.of(Map.of("columns",List.of(column)))),
        "columns",List.of(column),"message","private","unknown","private","nextOffset",2),
        ManagedMcpObservation.State.PROFILE_COLUMNS,ManagedMcpObservation.Reason.COLUMN_PAGE);
    assertFalse(view.toString().contains("private"));
    assertFalse(view.toString().contains("READ_DISTINCT_VALUES"));
    assertEquals(2,view.get("nextOffset"));
    assertEquals(List.of(Map.of("dataAccessLabel","RESTRICTED")),view.get("columns"));
  }
}
