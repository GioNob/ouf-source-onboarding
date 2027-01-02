package it.comune.trieste.ouf.onboarding;

import static it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv;

import static org.assertj.core.api.Assertions.*;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.*;
import java.util.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

@SpringBootTest
class ManagedUnitBindingRuntimeTest {
  @DynamicPropertySource static void database(DynamicPropertyRegistry props) {
    props.add("spring.datasource.url",()->System.getenv("OUF_ONB_DB_URL"));
    props.add("spring.datasource.username",()->System.getenv("OUF_ONB_DB_USER"));
    props.add("spring.datasource.password",()->System.getenv("OUF_ONB_DB_PASSWORD"));
  }
  @Autowired ManagedFileService files;
  @Autowired OnboardingService onboarding;
  @Autowired CanonicalHash hashes;
  @Autowired JdbcClient db;
  @Autowired ApplicationContext context;
  static final String TENANT="fixture-tenant", SUBJECT="human:test", XLSX="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
  final OnboardingService.Actor actor=new OnboardingService.Actor(SUBJECT,"HUMAN_USER");

  @BeforeEach void resetFixtures() {
    db.sql("truncate ouf_onboarding.source,ouf_onboarding.managed_file_asset,ouf_onboarding.file_profile_job cascade").update();
  }

  private UUID register(byte[] bytes,String media) {
    return (UUID)files.registerOwned(null,"object://staging/"+UUID.randomUUID(),hashes.ofBytes(bytes),media,
        bytes.length,SUBJECT,"retention://fixture",TENANT).get("asset_id");
  }

  private Map<String,Object> create(ManagedFileService service,UUID asset,UUID profile,SourceUnitProfiles.Reference pin,String source,String key) {
    var fields=List.of(new ManagedFileService.FieldDecision("id","INCLUDE","RESTRICTED","urn:fixture:id","IDENTITY",null,null,null));
    if (pin!=null && pin.unitRef().startsWith("sheet:")) {
      // A raw workbook has no public header. Exercise replay and custody at the native draft boundary.
      var selected=service.resolve(asset,profile,null,pin,TENANT,SUBJECT);
      return ReflectionTestUtils.invokeMethod(service,"createIdempotent",selected.assetId(),selected.profileId(),source,
          "Fixture","owner","urn:fixture:class",List.of("core@1"),List.of("id"),fields,null,actor,"fixture",key,
          TENANT,null,null,null,null,selected.pin());
    }
    return service.onboardIdempotent(asset,profile,source,"Fixture","owner","urn:fixture:class",List.of("core@1"),
        List.of("id"),fields,null,actor,"fixture",key,TENANT,null,null,null,null,pin);
  }

  @Test void directDraftNeedsTheSameConfirmedCsvHeaderAsChat() {
    var bytes="id\n1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    UUID asset=register(bytes,"text/csv");
    UUID profile=(UUID)files.profile(asset,bytes,"object://samples/fixture").get("profile_id");
    var fields=List.of(new ManagedFileService.FieldDecision("id","INCLUDE","RESTRICTED","urn:fixture:id","IDENTITY",null,null,null));
    Runnable direct=()->files.onboard(asset,profile,"fixture-direct","Fixture","owner","urn:fixture:class",
        List.of("core@1"),List.of("id"),fields,null,actor,"fixture",TENANT);
    assertCode(()->direct.run(),"ONB_HEADER_NOT_CONFIRMED");
    assertCode(()->create(files,asset,profile,null,"fixture-direct","first"),"ONB_HEADER_NOT_CONFIRMED");
    assertThat(files.asset(asset).get("source_id")).isNull();
    for(var table:List.of("source","onboarding_version","managed_file_onboarding_attempt"))
      assertThat(db.sql("select count(*) from ouf_onboarding."+table).query(Integer.class).single()).isZero();
    confirmCsv(files,asset,profile,TENANT,SUBJECT);
    direct.run();
    assertThat(firstSource(asset)).isEqualTo("fixture-direct");
  }

  private String firstSource(UUID asset) {
    return db.sql("select source_id from ouf_onboarding.managed_file_asset where asset_id=:a")
        .param("a",asset).query(String.class).single();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void f1_07_csvCrossReplayAndPredecessorWrites(boolean referenceFirst) {
    byte[] bytes="id\n1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    UUID asset=UUID.fromString("00000000-0000-4000-8000-000000000011");
    UUID profile=UUID.fromString("00000000-0000-4000-8000-000000000012");
    db.sql("""
        insert into ouf_onboarding.managed_file_asset(asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,tenant_id,status)
        values(:a,'object://staging/f1.csv',:h,'text/csv',:size,:owner,'retention://fixture',:tenant,'PROFILED')
        """).param("a",asset).param("h",hashes.ofBytes(bytes)).param("size",bytes.length).param("owner",SUBJECT).param("tenant",TENANT).update();
    db.sql("""
        insert into ouf_onboarding.file_profile(profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample)
        values(:p,:a,1,'CSV','{"delimiter":",","encoding":"UTF-8","headerRow":1,"rows":1,"columns":1}',
        '[{"name":"id","dataType":"LONG","nullable":false,"distinctValues":1}]','["id"]','object://samples/f1','[{"id":"1"}]')
        """).param("a",asset).param("p",profile).update();
    confirmCsv(files,asset,profile,TENANT,SUBJECT);
    var pin=ChatUnitFixture.reference(files,asset,profile,TENANT,SUBJECT,"table:0");
    var internal=files.unitView(asset,profile,TENANT,SUBJECT,"UNIT","table:0",0,1,null);
    assertCode(()->files.resolve(asset,profile,null,new SourceUnitProfiles.Reference(profile,1,"table:0",
        (String)internal.get("schemaHash")),TENANT,SUBJECT),"ONB_UNIT_SCHEMA_CHANGED");
    var created=create(files,referenceFirst?null:asset,referenceFirst?null:profile,referenceFirst?pin:null,"fixture-csv","first");
    assertThat(create(files,referenceFirst?asset:null,referenceFirst?profile:null,referenceFirst?null:pin,"fixture-csv","first")).isEqualTo(created);
    var config=(Map<?,?>)onboarding.version("fixture-csv",(UUID)created.get("onboardingVersionId")).get("configuration");
    assertThat(((Map<?,?>)((Map<?,?>)config.get("extractionProfile")).get("selection")).get("unitProfileRef")).isNull();
    assertThat(hashes.of(config)).isEqualTo("sha256:6c5ba4b429cf21757d17303673d2dc74c9c7dfbabe16f7129026cb62da44c3f7");
    var legacy=new LinkedHashMap<Object,Object>(config);
    legacy.put("dataAccessPolicies",List.of(Map.of("target","urn:fixture:id","label","OPEN","scope","PROPERTY")));
    assertThat(hashes.of(legacy)).isEqualTo("sha256:98f9f32ccbd928d51b1de91cfb1e960e46095042284ca5b53b80901f50ed423c");
    assertThat(hashes.of(config.get("bundle"))).isEqualTo("sha256:1dda54268ef6cb86a1baab49b47afb6528837f72970127936b8024654114949a");
    assertThat(firstSource(asset)).isEqualTo("fixture-csv");
    assertThat(db.sql("""
        select v.onboarding_version_id from ouf_onboarding.onboarding_version v
        join ouf_onboarding.managed_file_asset a using(source_id)
        where v.source_id=:source and a.asset_id=:asset and v.state='DRAFT'
        """).param("source","fixture-csv").param("asset",asset).query(UUID.class).single()).isEqualTo(created.get("onboardingVersionId"));
    assertThat(db.sql("select count(*) from ouf_onboarding.managed_file_unit_binding where asset_id=:a").param("a",asset).query(Integer.class).single()).isOne();

    // After rollback the predecessor only writes the asset column.
    UUID later=register(bytes,"text/csv");
    db.sql("update ouf_onboarding.managed_file_asset set source_id=:s where asset_id=:a and source_id is null")
        .param("s","fixture-csv").param("a",later).update();
    assertThat(db.sql("select unit_ref from ouf_onboarding.managed_file_effective_binding where asset_id=:a and source_id=:s")
        .param("a",later).param("s","fixture-csv").query(String.class).single()).isEqualTo("table:0");
    var missing=UUID.randomUUID();
    assertCode(()->files.resolve(null,null,null,new SourceUnitProfiles.Reference(missing,1,"table:0",pin.schemaHash()),TENANT,SUBJECT),"ONB_FILE_PROFILE_NOT_FOUND");
    assertCode(()->files.resolve(null,null,null,pin,"other",SUBJECT),"ONB_FILE_PROFILE_NOT_FOUND");
    assertCode(()->files.resolve(later,null,null,pin,TENANT,SUBJECT),"ONB_UNIT_SELECTION_CHANGED");
  }

  private byte[] workbook(boolean merged,String... names) throws IOException {
    try(var book=new XSSFWorkbook();var output=new ByteArrayOutputStream()){
      for(String name:names){
        var sheet=book.createSheet(name);
        sheet.createRow(0).createCell(0).setCellValue("id");
        sheet.createRow(1).createCell(0).setCellValue("example");
        if(merged) sheet.addMergedRegion(CellRangeAddress.valueOf("A1:F1"));
      }
      book.write(output);
      return output.toByteArray();
    }
  }
  @Test void f1_08_twoUnitsHaveDistinctCustodyOnlyWhenEnabled() throws IOException {
    byte[] bytes=workbook(false,"Data0","Data1");
    UUID asset=register(bytes,XLSX);
    UUID profile=(UUID)files.profile(asset,bytes,"object://samples/fixture").get("profile_id");
    var first=ChatUnitFixture.sheet(files,asset,profile,"sheet:0");var second=ChatUnitFixture.sheet(files,asset,profile,"sheet:1");
    assertCode(()->files.onboardIdempotent(null,null,"fixture-one","Fixture","owner","urn:fixture:class",
        List.of("core@1"),List.of("id"),List.of(),null,actor,"fixture","first",TENANT,null,null,null,null,first),
        "ONB_HEADER_NOT_CONFIRMED");
    var created=create(files,null,null,first,"fixture-one","first");
    assertThat(create(files,null,null,first,"fixture-one","first")).isEqualTo(created);
    assertCode(()->create(files,null,null,second,"fixture-two","other"),"ONB_UNIT_ASSET_ALREADY_BOUND");
    ManagedFileService enabled=context.getAutowireCapableBeanFactory().createBean(ManagedFileService.class);
    ReflectionTestUtils.setField(enabled,"multipleSourcesPerAsset",true);
    create(enabled,null,null,second,"fixture-two","other");
    assertCode(()->create(enabled,null,null,second,"fixture-three","again"),"ONB_UNIT_ALREADY_BOUND");
    enabled.requireManagedSourceOwner("fixture-two",TENANT,SUBJECT);
    assertThat(firstSource(asset)).isEqualTo("fixture-one");
    assertThat(db.sql("select source_id from ouf_onboarding.managed_file_unit_binding where asset_id=:a order by unit_ref")
        .param("a",asset).query(String.class).list()).containsExactly("fixture-one","fixture-two");
  }

  @Test void f1_09_completedJobRetainsAllRejectedSheets() throws IOException {
    byte[] bytes=workbook(true,"Notes0","Notes1");
    UUID asset=register(bytes,XLSX);
    var job=files.requestProfile(asset,"fixture");
    var lease=files.claimProfile("test",Duration.ofMinutes(2),Instant.now()).orElseThrow();
    var done=files.completeProfile((UUID)job.get("jobId"),"test",((Number)lease.get("generation")).longValue(),bytes,"object://samples/fixture");
    var summary=Map.of("unitCount",2,"readyUnits",0);
    assertThat(done).containsEntry("status","SUCCEEDED").containsEntry("unitSummary",summary);
    UUID id=(UUID)done.get("resultRef");
    assertThat(files.unitView(null,id,TENANT,SUBJECT,"UNITS",null,null,null,null)).containsEntry("unitSummary",summary);
    assertThat(files.profileWithUnitSummary(asset,id)).containsEntry("unitSummary",summary);
  }

  @Test void f1_10_legacySheetRequiresReprofiling() throws IOException {
    UUID asset=register(workbook(false,"Data"),XLSX);
    UUID profile=UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.file_profile(profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample)
        values(:p,:a,1,'XLSX','{"sheet":"Data","workbookSheets":1,"headerRow":1,"rows":1}',
        '[{"name":"id","dataType":"STRING","nullable":false,"distinctValues":1}]','["id"]','object://samples/legacy','[]')
        """).param("a",asset).param("p",profile).update();
    db.sql("update ouf_onboarding.managed_file_asset set status='PROFILED' where asset_id=:a").param("a",asset).update();
    var reference=ChatUnitFixture.sheet(files,asset,profile,"sheet:0");
    assertCode(()->files.resolve(null,null,null,reference,TENANT,SUBJECT),"ONB_UNIT_PROFILE_OUTDATED");
    assertCode(()->files.resolve(UUID.randomUUID(),null,null,reference,TENANT,SUBJECT),"ONB_UNIT_SELECTION_CHANGED");
  }

  private void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable work,String code) {
    assertThatExceptionOfType(DomainFailure.class).isThrownBy(work).satisfies(f->assertThat(f.code()).isEqualTo(code));
  }
}
