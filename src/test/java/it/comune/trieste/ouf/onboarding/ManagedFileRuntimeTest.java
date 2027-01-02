package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.io.*;
import java.time.*;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class ManagedFileRuntimeTest {
  @DynamicPropertySource static void properties(DynamicPropertyRegistry r){r.add("spring.datasource.url",()->required("OUF_ONB_DB_URL"));r.add("spring.datasource.username",()->required("OUF_ONB_DB_USER"));r.add("spring.datasource.password",()->required("OUF_ONB_DB_PASSWORD"));}
  @Autowired SemanticGapService gaps; @Autowired ManagedFileService files; @Autowired ManagedFileProfiler profiler; @Autowired OnboardingService onboarding; @Autowired CanonicalHash hashes; @Autowired JdbcClient db;
  OnboardingService.Actor human=new OnboardingService.Actor("human:test","HUMAN_USER");OnboardingService.Actor ingestion=new OnboardingService.Actor("service:ingestion","SERVICE",Set.of("ouf.ingestion.configuration.attest"));
  @BeforeEach void clean(){db.sql("truncate table ouf_onboarding.audit_event,ouf_onboarding.consumer_compatibility_attestation,ouf_onboarding.approval_decision,ouf_onboarding.approval_challenge,ouf_onboarding.published_configuration,ouf_onboarding.file_profile_job,ouf_onboarding.onboarding_version,ouf_onboarding.file_profile,ouf_onboarding.managed_file_asset,ouf_onboarding.source restart identity cascade").update();}
  @Test void humanCapabilityDoesNotRevealAnotherUsersStagedAsset(){
    byte[] csv="cinema,indirizzo\nA,Trieste\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    UUID asset=(UUID)files.register(null,"object://staging/owned.csv",hashes.ofBytes(csv),"text/csv",csv.length,"human:alice","retention://30d").get("asset_id");
    files.requireOwner(asset,"human:alice");
    assertThatThrownBy(()->files.requireOwner(asset,"human:bob"))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class)
        .hasMessageContaining("not owned");
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={ManagedFileContentInspector.CSV,ManagedFileContentInspector.XLSX})
  void delegatedUploadRetryKeepsOneAssetAndRejectsChangedBytes(String mediaType) throws Exception {
    byte[] csv="cinema,indirizzo\nA,Trieste\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    byte[] content=mediaType.equals(ManagedFileContentInspector.CSV) ? csv : ManagedIntakeFixtures.workbook();
    String hash=hashes.ofBytes(content);
    java.util.concurrent.atomic.AtomicInteger puts=new java.util.concurrent.atomic.AtomicInteger();
    java.util.function.Supplier<String> put=()->"object://staging/upload-"+puts.incrementAndGet();
    var first=files.registerDelegatedUpload("tenant-a","human:alice","file_123","upload:file_123",hash,content.length,mediaType,put);
    var retry=files.registerDelegatedUpload("tenant-a","human:alice","file_123","upload:file_123",hash,content.length,mediaType,put);
    assertThat(files.asset((UUID)first.get("assetId"))).containsEntry("media_type",mediaType);
    assertThat(retry).isEqualTo(first).containsEntry("status","STAGED");
    assertThat(puts).hasValue(1);
    assertThat(db.sql("select count(*) from ouf_onboarding.managed_file_upload_attempt").query(Long.class).single()).isOne();
    assertThatThrownBy(()->files.registerDelegatedUpload("tenant-a","human:alice","file_123","upload:file_123","sha256:"+"0".repeat(64),content.length,mediaType,put))
        .hasMessageContaining("different file content");
    assertThat(puts).hasValue(1);
    String otherType=mediaType.equals(ManagedFileContentInspector.CSV) ? ManagedFileContentInspector.XLSX : ManagedFileContentInspector.CSV;
    assertThatThrownBy(()->files.registerDelegatedUpload("tenant-a","human:alice","file_123","upload:file_123",hash,content.length,otherType,put)).hasMessageContaining("media type");
    var other=files.registerDelegatedUpload("tenant-b","human:alice","file_123","upload:file_123",hash,content.length,mediaType,put);
    assertThat(other.get("assetId")).isNotEqualTo(first.get("assetId"));
    assertThat(puts).hasValue(2);
  }
  @Test void managedFileDraftRetryReturnsOneVersionAndRejectsChangedArguments(){
    byte[] csv="cinema,indirizzo\nA,Trieste\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    UUID asset=(UUID)files.registerOwned(null,"object://staging/idempotent.csv",hashes.ofBytes(csv),"text/csv",csv.length,"human:test","retention://30d","test-tenant").get("asset_id");
    UUID profile=(UUID)files.profile(asset,csv,"object://samples/idempotent.json").get("profile_id");
    it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv(files,asset,profile,"test-tenant",human.subject());
    var first=files.onboardIdempotent(asset,profile,"cinema-test","Cinema","Comune","https://example.org/Cinema",List.of("core@1"),List.of(),List.of(),null,human,"corr-1","create-1");
    var retry=files.onboardIdempotent(asset,profile,"cinema-test","Cinema","Comune","https://example.org/Cinema",List.of("core@1"),List.of(),List.of(),null,human,"corr-2","create-1");
    assertThat(retry).isEqualTo(first).containsEntry("state","DRAFT");
    UUID nextAsset=(UUID)files.registerOwned(null,"object://staging/second.csv",hashes.ofBytes(csv),"text/csv",csv.length,"human:test","retention://30d","test-tenant").get("asset_id");
    UUID nextProfile=(UUID)files.profile(nextAsset,csv,"object://samples/second.json").get("profile_id");
    it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv(files,nextAsset,nextProfile,"test-tenant",human.subject());
    assertThatThrownBy(()->files.onboardIdempotent(nextAsset,nextProfile,"cinema-test","Cinema","Comune","https://example.org/Cinema",List.of("core@1"),List.of(),List.of(),null,human,"c","create-2"))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,error->{
          assertThat(error.status().value()).isEqualTo(409);
          assertThat(error.code()).isEqualTo("ONB_SOURCE_ID_OCCUPIED");
          assertThat(error.properties()).containsEntry("sourceId","cinema-test")
              .containsEntry("nextActions",List.of("REVISION_PREPARE_WITH_NEW_FILE","USE_DIFFERENT_SOURCE_ID"));
        });
    var second=files.onboardIdempotent(nextAsset,nextProfile,"cinema-second","Cinema","Comune","https://example.org/Cinema",List.of("core@1"),List.of(),List.of(),null,human,"c","create-3");
    assertThat(second.get("onboardingVersionId")).isNotEqualTo(first.get("onboardingVersionId"));
    assertThat(first).doesNotContainKeys("configuration","stagingRef","contentHash");
    assertThat(db.sql("select count(*) from ouf_onboarding.onboarding_version where source_id='cinema-test'").query(Long.class).single()).isEqualTo(1);
    assertThatThrownBy(()->files.onboardIdempotent(asset,profile,"cinema-test","Changed","Comune","https://example.org/Cinema",List.of("core@1"),List.of(),List.of(),null,human,"corr-3","create-1"))
        .hasMessageContaining("different onboarding arguments");
    assertThatThrownBy(()->files.onboardIdempotent(asset,profile,"cinema-test","Cinema","Comune","https://example.org/Cinema",List.of("core@1"),List.of(),List.of(),null,new OnboardingService.Actor("human:other","HUMAN_USER"),"corr-4","create-1"))
        .hasMessageContaining("not owned");
  }
  @Test @SuppressWarnings("unchecked") void accessTableWithoutGeometryCreatesDraftWithCompositeKeysAndRelationshipEvidence(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory)throws Exception{
    it.comune.trieste.ouf.pairwise.ManagedFormatsPublisherFixture.main(new String[]{directory.toString()});
    for(String filename:List.of("assets.mdb","assets.accdb")){
      byte[] bytes=java.nio.file.Files.readAllBytes(directory.resolve(filename));
      UUID asset=(UUID)files.register(null,"object://staging/"+filename,hashes.ofBytes(bytes),"application/x-msaccess",bytes.length,"human:test","retention://30d").get("asset_id");
      UUID profile=(UUID)files.profile(asset,bytes,"object://samples/"+filename).get("profile_id");
      var fields=List.of("ID","CODE","NAME","DISTRICT").stream().map(n->new ManagedFileService.FieldDecision(n,"INCLUDE","RESTRICTED","https://example.org/"+n,"IDENTITY",null,null,null)).toList();
      var draft=files.onboard(asset,profile,filename,"Assets","Comune","https://example.org/Asset",List.of("core@1"),List.of("DISTRICT","CODE"),fields,"Assets",human,"r2f");
      var config=(Map<String,Object>)draft.get("configuration");
      assertThat((Map<String,Object>)config.get("sourceObjectIdentityPolicy")).containsEntry("sourceFields",List.of("DISTRICT","CODE"));
      assertThat(String.valueOf(config.get("sourceSchemaEvidence"))).contains("asset_children","PENDING_HUMAN_REVIEW","ASSET_CODE");
      UUID version=(UUID)draft.get("onboarding_version_id");
      assertThatThrownBy(()->gaps.proposeAccessSchema(filename,version,human)).hasMessageContaining("capability");
      var proposer=new OnboardingService.Actor("human:test","HUMAN_USER",Set.of("ouf.source-onboarding.semantic-gap.create"));
      var proposals=gaps.proposeAccessSchema(filename,version,proposer);
      assertThat(proposals).hasSize(2);
      assertThat(gaps.proposeAccessSchema(filename,version,proposer).stream().map(x->x.get("gap_id")).toList()).containsExactlyElementsOf(proposals.stream().map(x->x.get("gap_id")).toList());
      var relation=proposals.stream().filter(x->String.valueOf(x.get("source_evidence")).contains("RELATIONSHIP")).findFirst().orElseThrow();
      assertThat(relation).containsEntry("state","OPEN");
      assertThat(String.valueOf(relation.get("source_evidence"))).contains("DISTRICT", "ASSET_CODE", "PROPOSAL_ONLY", "profile://managed-files/");
      UUID gap=(UUID)relation.get("gap_id");
      gaps.requestSearch(filename,version,gap,"semantic-discovery://access/"+gap);
      var registry=new OnboardingService.Actor("service:semantic","SERVICE",Set.of("ouf.semantic.discovery.result.report"));
      var candidate=gaps.recordCandidates(filename,version,gap,List.of(Map.of("semanticRef","core@1","status","ADOPTED","evidence",Map.of("predicate","https://example.org/belongsTo","domain","Child","range","Asset","direction","REFERENCING_TO_REFERENCED"))),registry);
      UUID candidateId=(UUID)((Map<?,?>)((List<?>)candidate.get("candidates")).getFirst()).get("candidate_id");
      assertThat(gaps.select(filename,version,gap,candidateId)).containsEntry("state","SELECTED");
      assertThat(gaps.recordCandidates(filename,version,gap,List.of(Map.of("semanticRef","core@1","status","PUBLISHED")),registry)).containsEntry("state","RESOLVED");
      assertThat(onboarding.version(filename,version)).containsEntry("state","DRAFT");
      db.sql("update ouf_onboarding.onboarding_version set state='IN_REVIEW',configuration_hash='sha256:test',frozen_at=transaction_timestamp() where onboarding_version_id=:v").param("v",version).update();
      assertThatThrownBy(()->gaps.proposeAccessSchema(filename,version,proposer)).hasMessageContaining("DRAFT");
      assertThat(db.sql("select count(*) from ouf_onboarding.published_configuration").query(Long.class).single()).isZero();
    }
  }
  @Test @SuppressWarnings("unchecked") void geoPackageRegistrationRequiresLayerAndStableKeys()throws Exception{
    byte[] bytes=getClass().getResourceAsStream("/geopackage/cameras.gpkg").readAllBytes();
    var baseline=profiler.profile(bytes,"application/geopackage+sqlite3");
    // Pin the complete ouf.geopackage.v1 profile, including stable unit refs and declared column metadata.
    assertThat(hashes.of(new com.fasterxml.jackson.databind.ObjectMapper().convertValue(baseline,Map.class))).isEqualTo("sha256:e323cb5b0abbb10c67fa5a12a674091758750fc9e11fbff08041682c1bd9a45a");
    var layers=(List<Map<String,Object>>)baseline.metadata().get("layers");
    assertThat(layers).extracting(layer->layer.get("layer")).containsExactly("cabinets","cameras");
    assertThat(layers).allSatisfy(layer->assertThat(layer).containsEntry("sourceCrs","EPSG:4326").containsEntry("primaryKey","fid"));
    UUID asset=(UUID)files.register(null,"object://staging/cameras.gpkg",hashes.ofBytes(bytes),"application/geopackage+sqlite3",bytes.length,"human:test","retention://30d").get("asset_id");
    UUID profile=(UUID)files.profile(asset,bytes,"object://samples/cameras.json").get("profile_id");
    assertThat(String.valueOf(files.preview(asset,profile))).contains("cameras","cabinets","EPSG:4326","LAYER_AND_STABLE_KEYS_REQUIRED");
    var fields=List.of("fid","code","cabinet","geom").stream().map(n->new ManagedFileService.FieldDecision(n,"INCLUDE","RESTRICTED","https://example.org/"+n,"IDENTITY",null,null,null)).toList();
    assertThatThrownBy(()->files.onboard(asset,profile,"gpkg","Cameras","Comune","https://example.org/Camera",List.of("core@1"),List.of("code"),fields,human,"r2e")).hasMessageContaining("Choose one");
    assertThatThrownBy(()->files.onboard(asset,profile,"gpkg","Cameras","Comune","https://example.org/Camera",List.of("core@1"),List.of(),fields,"cameras",human,"r2e")).hasMessageContaining("stable keys");
    var draft=files.onboard(asset,profile,"gpkg","Cameras","Comune","https://example.org/Camera",List.of("core@1"),List.of("code"),fields,"cameras",human,"r2e");
    var config=(Map<String,Object>)draft.get("configuration");var extraction=(Map<String,Object>)config.get("extractionProfile");
    assertThat((Map<String,Object>)extraction.get("runtime")).containsEntry("layer","cameras").containsEntry("sourceCrs","EPSG:4326").containsEntry("recordModel","ONE_FEATURE_ONE_SOURCE_OBJECT");
    assertThat((Map<String,Object>)config.get("sourceObjectIdentityPolicy")).containsEntry("sourceFields",List.of("code"));
  }

  @Test @SuppressWarnings("unchecked") void csvProducesDeterministicSchemaAndCandidateKey(){byte[] csv="id;name;active;observed\n1;Alpha;true;2026-01-01\n2;Beta;false;2026-01-02\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);var asset=files.register(null,"object://staging/a.csv",hashes.ofBytes(csv),"text/csv",csv.length,"human:test","retention://30d");UUID assetId=(UUID)asset.get("asset_id");var profile=files.profile(assetId,csv,"object://samples/a.json");assertThat(profile.get("format")).isEqualTo("CSV");assertThat((List<?>)profile.get("inferred_schema")).hasSize(4);assertThat((List<String>)profile.get("candidate_keys")).contains("id","name","observed");Map<String,Object> preview=files.preview(assetId,(UUID)profile.get("profile_id"));List<Map<String,String>> sample=(List<Map<String,String>>)preview.get("redactedSample");assertThat(sample).hasSize(2);assertThat(sample.get(0)).containsEntry("id","1").containsEntry("name","[REDACTED]");assertThat(preview).doesNotContainKeys("stagingRef","contentHash").containsEntry("recordModel","ONE_ROW_ONE_SOURCE_OBJECT").containsEntry("proposalStatus","PENDING_HUMAN_REVIEW");assertThat(db.sql("select count(*) from information_schema.columns where table_schema='ouf_onboarding' and table_name='managed_file_asset' and data_type='bytea'").query(Long.class).single()).isZero();}
  @Test @SuppressWarnings("unchecked") void xlsxIsProfiledWithoutExecutingFormulas() throws Exception {byte[] bytes;try(var workbook=new XSSFWorkbook();var out=new ByteArrayOutputStream()){var sheet=workbook.createSheet("objects");var header=sheet.createRow(0);header.createCell(0).setCellValue("id");header.createCell(1).setCellValue("value");var row=sheet.createRow(1);row.createCell(0).setCellValue("1");row.createCell(1).setCellValue(42);workbook.write(out);bytes=out.toByteArray();}var p=profiler.profile(bytes,"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");assertThat(p.format()).isEqualTo("XLSX");/* ouf.xlsx-cell-text.v1: worksheets are units; no flat top-level schema (task-62f). */assertThat(p.columns()).isEmpty();var sheet=((List<Map<String,Object>>)p.metadata().get("sheets")).getFirst();assertThat(sheet).containsEntry("status","READY").containsEntry("sheet","objects");assertThat((List<ManagedFileProfiler.ColumnProfile>)sheet.get("columns")).extracting(ManagedFileProfiler.ColumnProfile::name).containsExactly("id","value");assertThat(p.distinctCellValues().get("sheet:0").get("value")).containsExactly("42");}
  @Test @SuppressWarnings("unchecked") void xlsxFormulaIsRejected() throws Exception {byte[] bytes;try(var workbook=new XSSFWorkbook();var out=new ByteArrayOutputStream()){var sheet=workbook.createSheet("objects");sheet.createRow(0).createCell(0).setCellValue("value");sheet.createRow(1).createCell(0).setCellFormula("1+1");workbook.write(out);bytes=out.toByteArray();}/* v1: a formula without cached value rejects only its worksheet, with a stable code (task-62f). */var p=profiler.profile(bytes,"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");var sheet=((List<Map<String,Object>>)p.metadata().get("sheets")).getFirst();assertThat(sheet).containsEntry("status","REJECTED");assertThat((Map<String,Object>)sheet.get("rejection")).containsEntry("code","XLSX_FORMULA_WITHOUT_CACHED_VALUE");}
  @Test void hashMismatchFailsBeforePersistence(){byte[] registered="id,name\n1,A\n".getBytes();byte[] forged="id,name\n2,B\n".getBytes();var asset=files.register(null,"object://staging/a.csv",hashes.ofBytes(registered),"text/csv",forged.length,"human:test","retention://30d");assertThatThrownBy(()->files.profile((UUID)asset.get("asset_id"),forged,"object://sample")).hasMessageContaining("hash");assertThat(db.sql("select count(*) from ouf_onboarding.file_profile").query(Long.class).single()).isZero();}
  @Test void profileIsImmutable(){byte[] csv="id,name\n1,A\n".getBytes();var asset=files.register(null,"object://staging/a.csv",hashes.ofBytes(csv),"text/csv",csv.length,"human:test","retention://30d");var profile=files.profile((UUID)asset.get("asset_id"),csv,"object://sample");assertThatThrownBy(()->db.sql("delete from ouf_onboarding.file_profile where profile_id=:p").param("p",profile.get("profile_id")).update()).hasStackTraceContaining("file_profile is immutable");}
  @Test void profilingRequestIsAsynchronousAndIdempotent(){byte[] csv="id,name\n1,A\n".getBytes();UUID asset=(UUID)files.register(null,"object://staging/job.csv",hashes.ofBytes(csv),"text/csv",csv.length,"agent:test","retention://30d").get("asset_id");var first=files.requestProfile(asset,"mcp-call-1");var replay=files.requestProfile(asset,"mcp-call-1");assertThat(replay.get("job_id")).isEqualTo(first.get("job_id"));var claimed=files.claimProfile("onboarding-profiler",Duration.ofMinutes(2),Instant.now()).orElseThrow();assertThat(claimed.get("staging_ref")).isEqualTo("object://staging/job.csv");var completed=files.completeProfile((UUID)claimed.get("job_id"),"onboarding-profiler",((Number)claimed.get("generation")).longValue(),csv,"object://samples/job.json");assertThat(completed.get("state")).isEqualTo("SUCCEEDED");assertThat(completed.get("profile_id")).isNotNull();}
  @Test void managedDraftRequiresExecutablePolicyBeforeSubmission(){
    byte[] csv="id,name\n1,Alpha\n".getBytes();
    UUID asset=(UUID)files.registerOwned(null,"object://staging/managed.csv",hashes.ofBytes(csv),"text/csv",csv.length,"agent:test","retention://30d","test-tenant").get("asset_id");
    UUID profile=(UUID)files.profile(asset,csv,"object://samples/managed.json").get("profile_id");
    it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv(files,asset,profile,"test-tenant","agent:test");
    var draft=files.onboard(asset,profile,"managed-csv","Managed CSV","Comune","https://example.org/Object",List.of("core@1"),List.of("id"),human,"c");
    UUID version=(UUID)draft.get("onboarding_version_id");
    assertThat(draft.get("runtimeTrigger")).isEqualTo("ACTIVE_BUNDLE");
    var validation=onboarding.validate("managed-csv",version,human,"c");
    assertThat(validation.get("result")).isEqualTo("FAIL");
    assertThatThrownBy(()->onboarding.submit("managed-csv",version,0,human,"c"))
        .hasMessageContaining("blocking validation errors");
    assertThat(db.sql("select count(*) from ouf_onboarding.published_configuration").query(Long.class).single()).isZero();
  }
  @Test void malformedUtf8IsRejected(){assertThatThrownBy(()->profiler.profile(new byte[]{'i','d','\n',(byte)0xC3,(byte)0x28},"text/csv")).hasMessageContaining("valid UTF-8");}
  @Test @SuppressWarnings("unchecked") void csvWithBomSemicolonAndQuotedSemicolonKeepsCanonicalHeaders(){
    byte[] csv="\uFEFFnome_teatro;precisione_coordinate\r\nTeatro Miela;\"edificio; circa 10 m\"\r\n"
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var profile=profiler.profile(csv,"text/csv");
    assertThat(profile.columns()).extracting(ManagedFileProfiler.ColumnProfile::name)
        .containsExactly("nome_teatro","precisione_coordinate");
    assertThat(profile.metadata()).containsEntry("delimiter",";").containsEntry("rows",1);
    assertThat(profile.sample().getFirst()).containsEntry("precisione_coordinate","edificio; circa 10 m");
    UUID asset=(UUID)files.registerOwned(null,"object://staging/teatri.csv",hashes.ofBytes(csv),
        "text/csv",csv.length,"human:test","retention://30d","test-tenant").get("asset_id");
    UUID profileId=(UUID)files.profile(asset,csv,"object://samples/teatri.json").get("profile_id");
    it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv(files,asset,profileId,"test-tenant",human.subject());
    var fields=List.of(
        new ManagedFileService.FieldDecision("nome_teatro","INCLUDE","RESTRICTED",
            "https://example.org/name","IDENTITY",null,null,null),
        new ManagedFileService.FieldDecision("precisione_coordinate","INCLUDE","RESTRICTED",
            "https://example.org/precision","IDENTITY",null,null,null));
    var draft=files.onboard(asset,profileId,"teatri-test","Teatri di prova","Comune",
        "https://example.org/Venue",List.of("core@1"),List.of(),fields,human,"csv-dialect");
    var config=(Map<String,Object>)draft.get("configuration");
    var extraction=(Map<String,Object>)config.get("extractionProfile");
    assertThat((Map<String,Object>)extraction.get("runtime")).containsEntry("csvDelimiter",";");
  }
  @Test @SuppressWarnings("unchecked") void managedFileCanSelectAndClassifyEveryColumn(){byte[] csv="id,name\n1,A\n".getBytes();UUID asset=(UUID)files.registerOwned(null,"object://staging/classified.csv",hashes.ofBytes(csv),"text/csv",csv.length,"agent:test","retention://30d","test-tenant").get("asset_id");UUID profile=(UUID)files.profile(asset,csv,"object://samples/classified.json").get("profile_id");it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv(files,asset,profile,"test-tenant","agent:test");List<ManagedFileService.FieldDecision> decisions=List.of(new ManagedFileService.FieldDecision("id","INCLUDE","RESTRICTED","https://example.org/id","IDENTITY","ids","1","semantic://maps/ids@1"),new ManagedFileService.FieldDecision("name","EXCLUDE","RESTRICTED",null,null,null,null,null));var draft=files.onboard(asset,profile,"classified-csv","Classified CSV","Comune","https://example.org/Object",List.of("core@1"),List.of("id"),decisions,human,"corr");Map<String,Object> config=(Map<String,Object>)draft.get("configuration"),extraction=(Map<String,Object>)config.get("extractionProfile"),semantic=(Map<String,Object>)config.get("semanticMapping");assertThat(String.valueOf(extraction.get("projection"))).contains("id").doesNotContain("name");assertThat(String.valueOf(config.get("dataAccessPolicies"))).contains("RESTRICTED").doesNotContain("PERSONAL","OPEN","name");assertThat(String.valueOf(semantic.get("vocabularyMappings"))).contains("ids","semantic://maps/ids@1");}
  @Test void managedFileQuarantineIsHumanGovernedAndAppendOnly(){byte[] csv="id\n1\n".getBytes();UUID asset=(UUID)files.register(null,"object://staging/quarantine.csv",hashes.ofBytes(csv),"text/csv",csv.length,"agent:test","retention://30d").get("asset_id");UUID q=UUID.randomUUID();db.sql("insert into ouf_onboarding.managed_file_quarantine(quarantine_id,asset_id,reason_code,evidence_ref,safe_detail,correlation_id) values(:q,:a,'ONB_FILE_PROFILE_FAILED',:e,'password=[REDACTED]','corr-q')").param("q",q).param("a",asset).param("e","quarantine://managed-files/"+asset+"/"+q).update();db.sql("update ouf_onboarding.managed_file_asset set status='QUARANTINED' where asset_id=:a").param("a",asset).update();assertThatThrownBy(()->files.resolveQuarantine(q,"RELEASED",human,"authz:none","corr")).hasMessageContaining("Authorization did not grant");var reviewer=new OnboardingService.Actor("human:reviewer","HUMAN_USER",Set.of("ouf.onboarding.quarantine.release"));assertThat(files.resolveQuarantine(q,"RELEASED",reviewer,"authz:q1","corr-q")).containsEntry("state","RELEASED");assertThat(files.asset(asset)).containsEntry("status","STAGED");assertThatThrownBy(()->db.sql("delete from ouf_onboarding.managed_file_quarantine where quarantine_id=:q").param("q",q).update()).hasStackTraceContaining("append-only");assertThat(db.sql("select count(*) from ouf_onboarding.audit_event where event_type='MANAGED_FILE_QUARANTINE_RELEASED'").query(Long.class).single()).isOne();}
  private static String required(String n){String v=System.getenv(n);if(v==null)throw new IllegalStateException(n+" required");return v;}
}
