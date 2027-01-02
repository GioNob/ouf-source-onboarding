package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(properties={
    "ouf.onboarding.preview.max-response-bytes=8192",
    "ouf.onboarding.row-model.csv-resume-initial-ms=3600000","ouf.onboarding.row-model.csv-environment=test",
    "ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true",
    "ouf.onboarding.row-control.csv-gateway-cert-sha256=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
    "ouf.onboarding.row-model.csv-schema-version=projection-1","ouf.onboarding.row-model.csv-policy-version=1",
    "ouf.onboarding.row-model.csv-eligible-from=2020-01-01T00:00:00Z",
    "ouf.onboarding.row-model.ingestion-readers=ouf.row-model.v2,ouf.mapping-bundle.v1,ouf.lot-outcome.v1",
    "ouf.onboarding.row-model.udp-readers=ouf.row-model.v2,ouf.mapping-bundle.v1,ouf.lot-outcome.v1",
    "ouf.authorization.analysis-mandate.mcp-workload=mcp","ouf.onboarding.row-model.semantic-client=verifier",
    "ouf.authorization.ths.public-origin=https://example.invalid"})
class RowCsvPersistenceTest {
  @Autowired JdbcClient db;
  @Autowired org.springframework.beans.factory.config.AutowireCapableBeanFactory beans;
  @Autowired OnboardingService onboarding;
  @Autowired ManagedFileService files;
  @Autowired RowCsvPractice csv;
  @Autowired RowCsvExecution configured;

  @AfterEach void restoreExecution() {
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",configured);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",recovery);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"meaningEnabled",false);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",false);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"localKey",false);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"linksChoice",false);
    rowNumbers(false);
    lotLimits(10_000,33_554_432,67_108_864);
  }
  @Autowired SourceApiRecovery recovery;
  @MockitoBean ManagedFileStagingStore store;
  @MockitoBean RowControlGateway channel;
  @MockitoBean RowSemantic semantic;
  @MockitoBean RowModelArchive archive;
  @MockitoBean AuthorizationPolicyRegistry grants;
  // Its background refresh would call the registry while a test is stubbing it.
  @MockitoBean it.comune.trieste.ouf.onboarding.authorization.AuthorizationRuntimeSynchronizer synchronizer;
  private final UUID asset=UUID.randomUUID();
  private UUID profile=UUID.randomUUID();
  private String tenant;
  private PrincipalContext user,human,colleague;
  private PrincipalContext mcp() {
    return new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"mcp","acr","issuer","audience",Set.of(RowCsvPractice.PIN));
  }
  private PrincipalContext worker(String scope) {
    return new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",Set.of(scope));
  }
  private ObjectNode vector,source,open,pin;
  private RowModelArchive.Scope scope;
  private String id;
  private RowSemantic.Release release;
  private static final Map<String,Object> SHARED_METADATA=Map.of(
      "rows",402,"textKeys",List.of("COMPLETE_UNIQUE","COMPLETE_UNIQUE"));

  @Test void anomaliesBeyondTenThousandKeepTheProfileAndNeverTurnAGapIntoZero() {
    db.sql("""
        insert into ouf_onboarding.file_isolation_page(asset_id,profile_id,page_start,total,items)
        select :a,:p,50*(n/50),10001,jsonb_agg(jsonb_build_object('row',n+1,'reason','COLUMN_COUNT') order by n)
        from generate_series(0,10000) n group by n/50
        """).param("a",asset).param("p",profile).update();
    int seen=0;
    for(int page=0;page<=200;page++) {
      var slice=files.isolations(asset,profile,seen,tenant,"author");
      assertThat(slice).containsEntry("profileId",profile).containsEntry("total",10001).containsEntry("hasMore",page<200);
      for(var row:(List<?>)slice.get("items")) assertThat(((Map<?,?>)row).get("row")).isEqualTo(++seen);
    }
    assertThat(seen).isEqualTo(10001);
    assertThatThrownBy(()->files.isolations(asset,profile,50,tenant,"other")).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->files.isolations(asset,UUID.randomUUID(),50,tenant,"author")).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->files.isolations(asset,profile,51,tenant,"author")).isInstanceOf(DomainFailure.class);
    db.sql("delete from ouf_onboarding.file_isolation_page where profile_id=:p and page_start=0").param("p",profile).update();
    assertThatThrownBy(()->files.isolations(asset,profile,0,tenant,"author")).isInstanceOf(DomainFailure.class);
  }

  @Test @Tag("sharedJob") void humanProfileReusedByChatHasTheSamePinAndPagedIsolations() {
    assertThat(source.at("/observed/rowCount").asInt()).isEqualTo(402);
    assertThat(csv.pin(mcp(),()->user,profile,1)).isEqualTo(CodelistChatProjection.csvPin(pin,source,null,SHARED_METADATA));
    int seen=0;
    for(int page=0;page<8;page++) {
      var slice=files.isolations(asset,profile,seen,tenant,"author");
      for(var item:(List<?>)slice.get("items")) {
        var row=(Map<?,?>)item;
        assertThat(((Number)row.get("row")).intValue()).isEqualTo(4+seen++);
        assertThat(row.get("reason")).isEqualTo("COLUMN_COUNT");
      }
      assertThat(slice.get("hasMore")).isEqualTo(page<7);
    }
    assertThat(seen).isEqualTo(400);
    assertThatThrownBy(()->files.isolations(asset,profile,0,"other",user.subjectId())).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->files.isolations(asset,profile,0,tenant,"other")).isInstanceOf(DomainFailure.class);
  }

  @BeforeEach void profileAndOpen(TestInfo info) throws Exception {
    tenant=info.getTags().contains("gatewayExport")?"t1":UUID.randomUUID().toString();
    user=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp",
        "acr","issuer","audience",Set.of(PREPARE,READ,RowModelService.REVIEW,"ouf.managed-source.onboarding.create",
            "ouf.managed-source.preview"));
    human=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,
        null,"acr","issuer","audience",user.scopes());
    colleague=new PrincipalContext("other",tenant,PrincipalContext.ActorType.HUMAN,null,"acr",
        "issuer","audience",Set.of(RowVisibility.OTHERS));
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"discoveryOffersEnabled",false);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",info.getTags().contains("columnAccess"));
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"meaningEnabled",info.getTags().contains("meanings"));
    vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    if(info.getTags().contains("publishedLexicon")) {
      var manifest=vector.withObject("/rounds/0/callback/manifest");
      String heading=vector.at("/rounds/0/proposal/basis/source/projection/header/1").asText();
      manifest.put("turtle",manifest.get("turtle").asText()+"\n"+CsvDiscoveryEligibilityTest.turtle(heading+"z"));
      for(var path:List.of("/pin/catalog","/rounds/0/proposal/basis/catalog","/terms/catalog"))
        vector.withObject(path).put("hash",hash(manifest));
    }
    boolean waiting=true;
    if (info.getTags().contains("sharedJob")) vector.put("csv","sigla;titolo\nM01;Uno\n;\n"+"M03\n".repeat(400)+"M02;Due\n");
    else if (info.getTags().contains("waitingRows")) vector.put("csv",vector.get("csv").asText()
        +";Vuota\nM03;Luce\nM04;Ombra\nM03;Ombra\nM05\nsigla;titolo\nTOTALE;3\nM06;Luce;in più\nM07;Tre\nM07;Tre\nM08;Luce\n");
    else if (info.getTags().contains("noRowEnters")) vector.put("csv","sigla;titolo\nM01\nM02;Luce;x\n");
    else if (info.getTags().contains("otherKey")) vector.put("csv","sigla;titolo\nM01;Uno\nM01;Due\nM01;Tre\nM02;Quattro\n");
    else if (info.getTags().contains("noCode")) vector.put("csv","sigla;titolo\nA;Uno\nA;Uno\nB;Due\nA;Uno\nC;Uno\nD\n");
    else if (info.getTags().contains("onlyCopies")) vector.put("csv","sigla;titolo\nM01;Luce\nM01;Luce\nM02;Ombra\nM02;Ombra\n");
    else waiting=false;
    if (info.getTags().contains("names")) vector.put("csv",vector.get("csv").asText().replace("Luce","Mario Rossi").replace("Ombra","Anna Verdi"));
    var bytes=vector.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (waiting || info.getTags().contains("names")) vector.withObject("/pin").put("fileHash",new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(JSON).ofBytes(bytes));
    var template=vector.at("/rounds/0/proposal/basis/source");
    String ref="object://staging/"+asset;
    when(store.get(ref)).thenReturn(bytes);
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any()))
        .thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    release=new RowSemantic.Release(vector.at("/pin/catalog"),vector.at("/pin/generation"));
    when(semantic.catalog(tenant)).thenReturn(release);
    db.sql("""
        insert into ouf_onboarding.managed_file_asset
          (asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,tenant_id,status)
        values (:a,:ref,:h,'text/csv',:n,'author','retention://fixture',:t,'PROFILED')
        """).param("a",asset).param("ref",ref).param("h",vector.at("/pin/fileHash").asText())
        .param("n",bytes.length).param("t",tenant).update();
    var columns=JSON.createArrayNode();
    template.at("/projection/header").forEach(f->columns.addObject().put("name",f.asText()).put("dataType","STRING").put("nullable",false));
    var meta=JSON.createObjectNode().put("rows",(int)new CsvFormatAdapter().profile(bytes).metadata().get("rows"));
    meta.set("delimiter",template.at("/projection/delimiter"));
    if(info.getTags().contains("sharedJob")) {
      var job=(UUID)files.requestProfile(asset,"human").get("job_id");
      db.sql("update ouf_onboarding.file_profile_job set next_attempt_at=now()-interval '1 day' where job_id=:j").param("j",job).update();
      new ManagedFileProfileWorker(files,(r,n)->bytes,"fixture",java.time.Duration.ofMinutes(2),java.time.Duration.ZERO).runOnce();
      var reused=files.requestMcpProfile(asset,"mcp",null);
      assertThat(reused).containsEntry("job_id",job).containsEntry("state","SUCCEEDED");
      profile=(UUID)reused.get("profile_id");
      ChatUnitFixture.confirmCsv(files,asset,profile,tenant,"author");
      assertThat(files.previewProfile(asset,profile,tenant,"author",reused)).containsKey("columns");
    } else db.sql("""
        insert into ouf_onboarding.file_profile
          (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample)
        values(:p,:a,1,'CSV',cast(:m as jsonb),cast(:columns as jsonb),'[]','object://sample/fixture','[]')
        """).param("p",profile).param("a",asset).param("m",canonical(meta)).param("columns",canonical(columns)).update();
    if(!info.getTags().contains("sharedJob")) ChatUnitFixture.confirmCsv(files,asset,profile,tenant,"author");
    var unit=ChatUnitFixture.reference(files,asset,profile,tenant,"author","table:0");
    open=vector.get("create").deepCopy();
    open.put("assetId",asset.toString()).put("commandKey",UUID.randomUUID().toString());
    ((ObjectNode)open.get("unitProfileRef")).put("profileId",profile.toString()).put("schemaHash",unit.schemaHash());
    when(semantic.catalog(tenant)).thenAnswer(call->{
      assertThat(db.sql("select count(*) from ouf_onboarding.csv_practice where asset_id=:a")
          .param("a",asset).query(Integer.class).single()).isOne();
      return release;
    });
    if (info.getTags().contains("beforePin")) return;
    var opened=csv.open(user,open,UUID.randomUUID().toString());
    id=(String)opened.get("sourceId");
    scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),UUID.randomUUID());
    assertThat(csv.open(user,open,"retry")).isEqualTo(opened);
    assertThatThrownBy(()->csv.open(user,open.deepCopy().put("assetId",UUID.randomUUID().toString()),"retry"))
        .isInstanceOf(DomainFailure.class);
    verify(semantic,times(1)).catalog(tenant);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","PINNED").containsEntry("version",1);
    var discovery=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1);
    pin=(ObjectNode)discovery.required("pin");
    var channel=mock(RowControlGateway.class);
    var route=new RowControlGateway.PreflightRoute(
        new RowPeriodicGrant.Profile("test-onboarding",hash(pin),RowCsvGrant.CONTENT,java.time.Instant.now().plusSeconds(3600)),hash(pin));
    when(channel.rehearsalProfile(tenant,id)).thenReturn(route);
    when(channel.csvProfile(tenant,id)).thenAnswer(call->{
      csv.requireApproved(tenant,id);
      return route;
    });
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",execution(channel));
    source=RowCsv.source(id,pin.get("unitProfileRef"),"projection-1",meta.get("delimiter").asText(),bytes);
    assertThat(pin.path("profileHash").textValue()).isEqualTo(hash(source));
    assertThat(source.path("schemaHash")).isNotEqualTo(pin.at("/unitProfileRef/schemaHash"));
    assertThat(pin.has("plan")).isFalse();
    assertThat(csv.source(mcp(),()->user,profile,1)).isEqualTo(CodelistChatProjection.source(source));
    assertThat(source.get("unitProfileRef")).isNotEqualTo(open.get("unitProfileRef"));
    assertThatThrownBy(()->csv.source(worker(RowCsvPractice.PIN),()->user,profile,1)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->csv.source(mcp(),()->user,profile,2)).isInstanceOf(DomainFailure.class);
    var expectedMetadata=info.getTags().contains("sharedJob")?SHARED_METADATA:Map.of();
    var compact=csv.pin(mcp(),()->user,profile,1);
    assertThat(compact).isEqualTo(CodelistChatProjection.csvPin(pin,source,null,expectedMetadata));
    assertThat(compact.has("pin") || compact.has("csvSource") || compact.has("fileHash")).isFalse();
    assertThat(discovery).hasSize(3);
    assertThat(discovery.get("csvPin")).isEqualTo(compact);
    assertThat(discovery.get("csvSource")).isEqualTo(csv.source(mcp(),()->user,profile,1));
    var other=new PrincipalContext("different",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",user.scopes());
    assertThatThrownBy(()->csv.source(mcp(),()->other,profile,1)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->csv.pin(mcp(),()->other,profile,1)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->csv.source(mcp(),()->null,profile,1)).isInstanceOf(SecurityException.class);
    // Simulate the transport boundary after local credential checks.
    when(semantic.assessCsv(eq(tenant),any(),any())).thenAnswer(call->{
      call.<Runnable>getArgument(2).run();
      return semantic.assess(tenant,call.getArgument(1));
    });
    when(semantic.terms(eq(tenant),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      var selection=new RowCsvTerms(callback(0).get("model"),pin,csv.localKeyEnabled());
      assertThat(request).isEqualTo(selection.request());
      return selectedTerms();
    });
  }

  @Test @Tag("beforePin") void openingWithoutProfileTakesTheNewestEnabled() {
    when(semantic.jointEnabled()).thenReturn(true);
    when(semantic.jointCatalog(tenant,false,false)).thenReturn(release);
    var opened=csv.open(user,open,"create");
    assertThat(csv.open(user,open,"retry").get("onboardingVersionId")).isEqualTo(opened.get("onboardingVersionId"));
    for (var pin:List.of(csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).required("pin"),csv.pin(mcp(),()->user,profile,1))) {
      CodelistProfiles.requireVersion(pin,CodelistProfiles.V2);
      assertThat(pin.has("sourceCurrent") || pin.has("observedDate") || pin.has("confirmedDateField")).isFalse();
    }
  }

  @Test @Tag("beforePin") void jointSelectionSurvivesInterruptedOpeningAndRefusesDowngrade() {
    open.putArray("extensions").add(CodelistProfiles.V2);
    open.put("sourceCurrent",true);
    assertThatThrownBy(()->csv.open(user,open,"create")).hasMessage("CODELIST_VERSION_UNSUPPORTED");
    when(semantic.jointEnabled()).thenReturn(true);
    when(semantic.jointCatalog(tenant,false,false)).thenThrow(new IllegalStateException("CATALOG_UNAVAILABLE")).thenReturn(release);
    assertThatThrownBy(()->csv.open(user,open,"create")).hasMessage("CATALOG_UNAVAILABLE");
    var opened=csv.open(user,open,"retry");
    var technical=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).required("pin");
    CodelistProfiles.requireVersion(technical,CodelistProfiles.V2);
    var compact=csv.pin(mcp(),()->user,profile,1);
    var stored=parse(db.sql("select document from ouf_onboarding.csv_pin where practice_id=:p and version=1")
        .param("p",opened.get("onboardingVersionId")).query(String.class).single().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var expected=stored.deepCopy();
    expected.remove(List.of("sourceCurrent","observedDate","confirmedDateField"));
    expected.put("accessPolicyRef",RowV2.CSV_POLICY);
    var small=CodelistChatProjection.csvPin(expected,ownerSource(),null,Map.of());
    assertThat(compact).isEqualTo(small);
    expected.put("practiceState","DRAFT").putArray("evidenceHashes");
    assertThat(technical).isEqualTo(expected);
    assertThat(stored.path("sourceCurrent").booleanValue()).isTrue();
    assertThat(stored.path("observedDate").asText()).isEqualTo(db.sql("""
        select (created_at at time zone 'UTC')::date from ouf_onboarding.managed_file_asset where asset_id=:id
        """).param("id",asset).query(java.time.LocalDate.class).single().toString());
    assertThat(csv.open(user,open,"retry").get("onboardingVersionId")).isEqualTo(opened.get("onboardingVersionId"));
    assertThatThrownBy(()->csv.open(user,open.deepCopy().put("sourceCurrent",false),"changed"))
        .isInstanceOf(DomainFailure.class);
    when(semantic.jointEnabled()).thenReturn(false);
    assertThatThrownBy(()->csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1))
        .hasMessage("CODELIST_VERSION_UNSUPPORTED");
  }

  private ObjectNode jointProposal() throws Exception { return jointProposal(false); }

  private ObjectNode jointProposal(boolean third) throws Exception {
    open.putArray("extensions").add(third?CodelistProfiles.V3:CodelistProfiles.V2);
    open.put("sourceCurrent",true);
    if (third) {
      when(semantic.thirdEnabled()).thenReturn(true);
      when(semantic.thirdCatalog(eq(tenant),eq(false),anyBoolean())).thenReturn(release);
    } else {
      when(semantic.jointEnabled()).thenReturn(true);
      when(semantic.jointCatalog(eq(tenant),eq(false),anyBoolean())).thenReturn(release);
    }
    var opened=csv.open(user,open,"create");
    id=(String)opened.get("sourceId");
    scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),UUID.randomUUID());
    source=ownerSource();
    var attempted=proposal(0);
    var leaf=attempted.withObject("/basis/plan/leaves/1");
    var p=CodelistCsvV2Test.proposal(CodelistCsvV2Test.vector("11-observed").at("/published/rule"));
    if (third) p.put("contract",CodelistCsvV2.PROPOSAL3);
    p.set("field",leaf.get("field"));
    p.withObject("/fields/0").set("field",leaf.get("field"));
    leaf.put("reader","VALUE_MAP_V2").withObject("/target").put("role","CONCEPT");
    for (String k:List.of("node","propertyIri")) p.withObject("/target").set(k,leaf.at("/target/"+k));
    p.withObject("/validity").put("observedDate",db.sql("""
        select (created_at at time zone 'UTC')::date from ouf_onboarding.managed_file_asset where asset_id=:id
        """).param("id",asset).query(java.time.LocalDate.class).single().toString());
    leaf.set("codelist",p);
    when(semantic.checkpoint(any(),any(),eq(false),any())).thenAnswer(call->
        new CodelistCheckpoint(db,call.getArgument(0),call.getArgument(1),false,call.getArgument(3)));
    return attempted;
  }

  // Both columns propose a vocabulary. Null means a service that is not ready yet.
  private ObjectNode twoVocabularies(boolean third,Map<String,String> reasons) throws Exception {
    var attempted=jointProposal(third);
    var from=(ObjectNode)attempted.at("/basis/plan/leaves/1");
    var to=(ObjectNode)attempted.at("/basis/plan/leaves/0");
    to.put("reader","VALUE_MAP_V2").withObject("/target").put("role","CONCEPT");
    var p=from.withObject("/codelist").deepCopy();
    p.set("field",to.get("field"));
    p.withObject("/fields/0").set("field",to.get("field"));
    for (String k:List.of("node","propertyIri")) p.withObject("/target").set(k,to.at("/target/"+k));
    to.set("codelist",p);
    when(semantic.codelistCsv(eq(tenant),any(),any())).thenAnswer(call->{
      String field=call.getArgument(1,ObjectNode.class).at("/proposal/field").asText();
      if (reasons.get(field)==null) throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(5));
      var response=JSON.createObjectNode();
      response.putArray("extensions").add(third?CodelistProfiles.V3:CodelistProfiles.V2);
      response.putObject("summary").put("contract","ouf.codelist.summary."+(third?"v3":"v2")).put("field",field)
          .put("status","ABSTAINED").put("reason",reasons.get(field));
      return response;
    });
    return attempted;
  }

  private List<String> refusedBy(ObjectNode attempted) {
    var error=catchThrowableOfType(CodelistPractice.Abstention.class,()->csv.propose(()->user,scope,1,attempted));
    assertThat(error).isNotNull();
    return List.of(error.summary.path("field").asText(),error.summary.path("reason").asText());
  }

  private JsonNode vocabularyRefusal() {
    return JSON.valueToTree(csv.read(user,id,scope.practiceRef())).path("vocabularyRefusal");
  }

  private long calls(Object mock,String method) {
    return mockingDetails(mock).getInvocations().stream().filter(i->i.getMethod().getName().equals(method)).count();
  }

  @Tag("beforePin") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void everyUnrecognizedColumnIsKnownAfterOnePass(boolean third) throws Exception {
    var attempted=twoVocabularies(third,Map.of("sigla","INCOMPATIBLE","titolo","INSUFFICIENT_SUPPORT"));
    assertThat(vocabularyRefusal().isMissingNode()).isTrue();
    long reads=calls(store,"get");
    assertThat(refusedBy(attempted)).containsExactly("sigla","INCOMPATIBLE");
    assertThat(calls(store,"get")-reads).isOne();
    assertThat(calls(semantic,"codelistCsv")).isEqualTo(2);
    var expected=JSON.createObjectNode().put("revision",1).put("basisHash",hash(attempted.get("basis")));
    expected.putArray("columns").add(0).add(1);
    assertThat(vocabularyRefusal()).isEqualTo(expected);
    // The answer was lost: the same command receives it again without another verification.
    assertThat(refusedBy(attempted)).containsExactly("sigla","INCOMPATIBLE");
    assertThat(calls(store,"get")-reads).isOne();
    assertThat(calls(semantic,"codelistCsv")).isEqualTo(2);
    // Another proposal is verified, and only its own columns are named.
    var second=attempted.deepCopy().put("commandKey",UUID.randomUUID().toString());
    ((com.fasterxml.jackson.databind.node.ArrayNode)second.at("/basis/plan/leaves")).set(0,proposal(0).at("/basis/plan/leaves/0"));
    assertThat(refusedBy(second)).containsExactly("titolo","INSUFFICIENT_SUPPORT");
    expected.put("basisHash",hash(second.get("basis"))).putArray("columns").add(1);
    assertThat(vocabularyRefusal()).isEqualTo(expected);
    when(semantic.assessCsv(eq(tenant),any(),any()))
        .thenThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60)));
    var plain=proposal(0).put("commandKey",UUID.randomUUID().toString());
    assertThat(csv.propose(()->user,scope,1,plain)).containsEntry("state","VERIFYING");
    assertThat(vocabularyRefusal().isMissingNode()).isTrue();
  }

  @Tag("beforePin") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"sigla","titolo"})
  void aServiceNotReadyIsAWaitEvenAfterARefusal(String waiting) throws Exception {
    var reasons=new HashMap<>(Map.of("sigla","INCOMPATIBLE","titolo","INCOMPATIBLE"));
    reasons.put(waiting,null);
    var attempted=twoVocabularies(true,reasons);
    assertThatThrownBy(()->csv.propose(()->user,scope,1,attempted)).isInstanceOf(SourceApiFetchPort.Failure.class);
    assertThat(vocabularyRefusal().isMissingNode()).isTrue();
    reasons.put(waiting,"INCOMPATIBLE");
    assertThat(refusedBy(attempted)).containsExactly("sigla","INCOMPATIBLE");
    assertThat(vocabularyRefusal().get("columns")).isEqualTo(JSON.createArrayNode().add(0).add(1));
  }

  @Test @Tag("beforePin") void anInconclusiveAnswerIsNeverAnUnrecognizedColumn() throws Exception {
    var attempted=twoVocabularies(true,Map.of("sigla","STALE","titolo","INCOMPATIBLE"));
    assertThat(refusedBy(attempted)).containsExactly("sigla","CODELIST_ABSTENTION");
    assertThat(vocabularyRefusal().get("columns")).isEqualTo(JSON.createArrayNode().add(1));
    // It proves nothing about the column, so the same command verifies again.
    assertThat(refusedBy(attempted)).containsExactly("sigla","CODELIST_ABSTENTION");
    assertThat(calls(semantic,"codelistCsv")).isEqualTo(4);
  }

  @Test @Tag("beforePin") void removingLastAbstainedColumnCommitsPlainPinAndResumesWithoutJointFlag() throws Exception {
    var attempted=jointProposal();
    var p=attempted.at("/basis/plan/leaves/1/codelist");
    when(semantic.codelistCsv(eq(tenant),any(),any())).thenAnswer(call->{
      var request=call.getArgument(1,ObjectNode.class);
      assertThat(request.get("proposal")).isEqualTo(p);
      var response=JSON.createObjectNode();
      response.putArray("extensions").add(CodelistProfiles.V2);
      response.putObject("summary").put("contract","ouf.codelist.summary.v2").put("field","titolo")
          .put("status","ABSTAINED").put("reason","AMBIGUOUS_SCHEME");
      return response;
    });
    assertThatThrownBy(()->csv.propose(()->user,scope,1,attempted)).isInstanceOf(CodelistPractice.Abstention.class);
    when(semantic.assessCsv(eq(tenant),any(),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      assertThat(request.has("extensions")).isFalse();
      call.<Runnable>getArgument(2).run();
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60));
    });
    var plain=proposal(0).put("commandKey",UUID.randomUUID().toString());
    assertThat(csv.propose(()->user,scope,1,plain)).containsEntry("state","VERIFYING");
    when(semantic.jointEnabled()).thenReturn(false);
    assertThat(csv.propose(()->user,scope,1,plain)).containsEntry("state","VERIFYING");
    assertThat(db.sql("""
        select k.version from ouf_onboarding.csv_pin k join ouf_onboarding.csv_revision r
          on r.practice_id=k.practice_id and r.pin_version=k.version
          join ouf_onboarding.csv_codelist_revocation x on x.practice_id=k.practice_id and x.pin_version=k.version
        where k.practice_id=:p and k.document::jsonb->'extensions' is null and r.codelist_proposals is null
        """).param("p",scope.practiceRef()).query(Integer.class).single()).isEqualTo(2);
    verify(semantic,times(1)).codelistCsv(eq(tenant),any(),any());
    verify(semantic,times(1)).assessCsv(eq(tenant),any(),any());
  }

  @Test @Tag("beforePin") @Tag("columnAccess")
  void jointAssessmentPersistsIntentAndCatalogDriftRetiresAccessChallenge() throws Exception {
    var card=jointReview(false);
    var challenge=(UUID)card.get("challengeId");
    assertThat(challenge).isNotNull();
    var changed=new RowSemantic.Release(release.catalog(),JSON.getNodeFactory().textNode("urn:fixture:next"));
    when(semantic.jointCatalog(tenant,false,false)).thenReturn(changed);
    assertThatThrownBy(()->csv.access(human,challenge,scope.practiceRef(),selection(card,List.of(1))))
        .isInstanceOf(DomainFailure.class);
    assertThat(db.sql("select status from ouf_onboarding.approval_challenge where challenge_id=:c")
        .param("c",challenge).query(String.class).single()).isEqualTo("INVALIDATED");
    assertThat(csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).required("pin").get("generation")).isEqualTo(changed.generation());
    verify(semantic,times(1)).codelistCsv(eq(tenant),any(),any());
  }

  @Test @Tag("beforePin") @Tag("columnAccess") @Tag("meanings")
  void meaningChangesVocabularyOnceOnPinnedThirdProfile() throws Exception {
    var review=jointReview(true);
    var challenge=(UUID)review.get("challengeId");
    var first=csv.card(human,challenge,scope.practiceRef());
    assertThat(compared(first)).containsExactly(2,null);
    var lists=new TreeSet<String>();
    for (var option:((JsonNode)first.get("meaningReview")).at("/columns/1/options")) lists.add(option.get("vocabulary").asText());
    assertThat(lists).hasSize(2);
    var stored=JSON.readTree(db.sql("select meaning_references from ouf_onboarding.csv_revision where practice_id=:p and revision=1")
        .param("p",scope.practiceRef()).query(String.class).single());
    var revisions=JSON.valueToTree(first.get("vocabularyRevisions"));
    for (var list:lists) assertThat("VOCABULARY:"+revisions.path(list).asText()).isEqualTo(stored.path(list).asText());
    var cmd=choice(review,true);
    assertThat(submit(challenge,cmd)).containsEntry("state","VERIFYING");
    var restarted=new SourceApiRecovery(db,transactions,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(restarted,"thirdEnabled",true);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",restarted);
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    var replacement=submit(challenge,cmd);
    assertThat(replacement).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
    var card=csv.card(human,(UUID)replacement.get("challengeId"),scope.practiceRef());
    assertThat(compared(card)).containsExactly(null,2);
    var model=(JsonNode)card.get("rowModel");
    assertThat(CodelistProfiles.profile(model)).isEqualTo(CodelistProfiles.V3);
    assertThat(model.at("/plan/leaves/1/codelist/rule/target/schemeIri"))
        .isEqualTo(offerSet.at("/columns/1/options/1/leaf/codelist/target/schemeIri"));
    var change=(JsonNode)csv.read(user,id,scope.practiceRef()).get("meaningChange");
    assertThat(change.at("/basis/plan/leaves/1/codelist")).isEqualTo(offerSet.at("/columns/1/options/1/leaf/codelist"));
    assertThat(db.sql("select count(*) from ouf_onboarding.codelist_practice where practice_id=:p and profile=:profile")
        .param("p",scope.practiceRef()).param("profile",CodelistProfiles.V3).query(Integer.class).single()).isEqualTo(2);
    verify(semantic,times(2)).codelistCsv(eq(tenant),any(),any());
    verify(semantic,times(2)).assessCsv(eq(tenant),any(),any());
  }

  // Recognized rows by proposal of the second column. Null means a list still to be compared.
  private static List<Integer> compared(Map<String,Object> card) {
    var rows=new ArrayList<Integer>();
    for (var option:((JsonNode)card.get("meaningReview")).at("/columns/1/options")) {
      assertThat(option.has("counts")).isTrue();
      rows.add(option.get("counts").isNull()?null:option.at("/counts/rows/positive").intValue());
    }
    return rows;
  }

  // The proposed list recognizes every value. The person then opens the column with another list, which does not.
  @Test @Tag("beforePin") @Tag("columnAccess") @Tag("meanings") @Tag("names")
  void theNameSignalFollowsTheOfficialListOfEachRevision() throws Exception {
    var review=jointReview(true);
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    assertThat(db.sql("select personal_warnings from ouf_onboarding.csv_revision where practice_id=:p and revision=1")
        .param("p",practice).query(String.class).single()).contains("Possibile nome e cognome. Valori diversi con questa forma: 2 su 2.");
    assertThat(csv.card(human,first,practice).get("personalWarnings")).isEqualTo(JSON.createObjectNode());
    // A draft that opens the column needs no declaration, and its replay answers the same.
    var draft=choice(review,false).put("complete",false);
    draft.withObject("/columns/1").put("open",true);
    var saved=submit(first,draft);
    assertThat(saved).containsEntry("state","SAVED").containsEntry("confirmed",2);
    assertThat(submit(first,draft)).isEqualTo(saved);
    recognized=1;
    reviewed=6;
    var restarted=new SourceApiRecovery(db,transactions,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(restarted,"thirdEnabled",true);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",restarted);
    var change=choice(review,true).put("expectedVersion",(int)saved.get("version"));
    change.withObject("/columns/1").put("open",true);
    assertThat(submit(first,change)).containsEntry("state","VERIFYING");
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    var result=submit(first,change);
    assertThat(result).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
    var second=(UUID)result.get("challengeId");
    var card=csv.card(human,second,practice);
    assertThat(card.get("personalWarnings")).isEqualTo(JSON.createObjectNode().put("titolo",
        "Possibile nome e cognome fra i valori che l’elenco ufficiale non riconosce: 1 valore diverso su 2."));
    // The column was opened before this signal existed: the person has to decide it again.
    var shown=(JsonNode)card.get("meaningReview");
    assertThat(shown.path("settled").booleanValue()).isFalse();
    assertThat(shown.at("/columns/0/choice/action").asText()).isEqualTo("KEEP");
    assertThat(shown.at("/columns/1/choice").isNull()).isTrue();
    assertThatThrownBy(()->csv.decide(human,second,practice,"confirm",
        new Decision((String)result.get("configurationHash"),(int)result.get("version")),"test"))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo(RowCsvMeanings.REQUIRED));
    var again=choice(result,true);
    again.withObject("/columns/1").put("open",true);
    assertThatThrownBy(()->submit(second,again))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo(RowCsvAccess.PERSONAL));
    again.withObject("/columns/1").put("checked",true);
    assertThat(submit(second,again)).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
    assertThat(((JsonNode)csv.card(human,second,practice).get("meaningReview")).path("settled").booleanValue()).isTrue();
  }

  private int recognized=2, reviewed=5;
  private Map<String,Object> jointReview(boolean third) throws Exception {
    String profile=third?CodelistProfiles.V3:CodelistProfiles.V2;
    var attempted=jointProposal(third);
    RowCsvAccessTest.restrict(attempted.withObject("/basis"));
    var p=attempted.withObject("/basis/plan/leaves/1/codelist");
    if (third) {
      offerSet=RowCsvMeaningsTest.offers(attempted.withObject("/basis"));
      var alternative=offerSet.withObject("/columns/1/options/0").deepCopy();
      alternative.withObject("/leaf/codelist/target").put("schemeIri","urn:fixture:other");
      offerSet.withArray("/columns/1/options").add(RowCsvMeaningsTest.sign(alternative));
      attempted.set("meaningOffers",offerSet);
    } else {
      var extra=p.withArray("fields").addObject();
      extra.set("field",attempted.at("/basis/plan/leaves/0/field"));
      extra.putArray("placeholders");
    }
    var v=third?parse(Files.readAllBytes(Path.of("contracts/ouf.codelist.v3/vectors/11-observed.json")))
        :CodelistCsvV2Test.vector("11-observed");
    var published=v.withObject("/published");
    var rule=published.withObject("/rule");
    for (String key:List.of("target","field","validity")) rule.set(key,p.get(key));
    rule.withObject("/routes/0").set("field",p.get("field"));
    rule.set("generation",release.generation());
    rule.set("publicationSetId",release.catalog().get("publicationSetId"));
    rule.put("valueMapRef","urn:ouf:codelist:map:test@"+rule.get("publicationSetId").asText());
    published.put("ruleHash",hash(rule));
    when(semantic.codelistCsv(eq(tenant),any(),any())).thenAnswer(call->{
      var request=call.getArgument(1,ObjectNode.class);
      var evidence=request.required("evidence");
      CodelistProfiles.requireVersion(request,profile);
      rule.set("target",request.at("/proposal/target"));
      published.put("ruleHash",hash(rule));
      var receipt=v.withObject("/receipt");
      receipt.setAll((ObjectNode)evidence.required("context"));
      receipt.set("field",p.get("field"));
      receipt.put("evidenceHash",hash(evidence)).put("ruleHash",hash(rule));
      for (String k:List.of("rows","distinct")) receipt.withObject("/"+k).put(third?"positive":"matched",recognized)
          .put(third?"negative":"unmatched",2-recognized).put("total",2);
      receipt.put("status",recognized==2?"VERIFIED":"VERIFIED_PARTIAL");
      published.withObject("/verification").put("receiptHash",hash(receipt));
      var response=JSON.createObjectNode();
      response.putArray("extensions").add(profile);
      response.set("summary",CodelistCsvV2.summary(receipt));
      response.set("receipt",receipt);
      response.set("published",published);
      return response;
    });
    when(semantic.terms(eq(tenant),any())).thenAnswer(call->{
      var request=call.getArgument(1,ObjectNode.class);
      if (request.get("terms").size()!=1) {
        var terms=vector.withObject("/terms").deepCopy();
        terms.withArray("terms").remove(3);
        if (third && request.get("terms").size()>3) {
          var reply=request.deepCopy();
          var result=reply.putArray("terms");
          var known=RowModel.index(terms.get("terms"),"semanticId");
          for (var iri:request.get("terms")) {
            if (known.containsKey(iri.asText())) result.add(known.get(iri.asText()));
            else {
              var term=result.addObject().put("artifactType","VOCABULARY").put("semanticVersion","1");
              term.set("semanticId",iri);
              for (String key:List.of("revisionId","publicationSetId")) term.set(key,rule.get(key));
            }
          }
          return reply;
        }
        return terms;
      }
      var reply=request.deepCopy();
      var term=reply.putArray("terms").addObject().put("artifactType","VOCABULARY").put("semanticVersion","1");
      term.set("semanticId",request.at("/terms/0"));
      for (String key:List.of("revisionId","publicationSetId")) term.set(key,rule.get(key));
      return reply;
    });
    when(semantic.assessCsv(eq(tenant),any(),any())).thenAnswer(call->{
      call.<Runnable>getArgument(2).run();
      var request=call.getArgument(1,ObjectNode.class);
      int version=request.get("expectedVersion").asInt();
      assertThat(version).isEqualTo(request.at("/basis/revision").asInt()==1?2:reviewed);
      var expected=JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString())
          .put("analysisId",scope.analysisId().toString()).put("expectedVersion",version);
      expected.putArray("extensions").add(profile);
      expected.set("basis",request.required("basis"));
      assertThat(request.equals(expected)).isTrue();
      var body=callback(0).put("expectedVersion",version);
      body.putArray("extensions").add(profile);
      ObjectNode model=request.required("basis").deepCopy();
      var result=body.withObject("/model/result");
      result.set("binding",RowModel.binding(model));
      model.set("result",result);
      body.set("model",model);
      var query=evidencePage(version,0,2);
      query.putArray("extensions").add(profile);
      var page=csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,version,query,0,2);
      assertThat(page.has("extensions")).isFalse();
      var event=csv.attest(()->worker(RowModelService.ATTEST),scope,version,body);
      return JSON.createObjectNode().put("state",event.state()).put("version",event.version()).put("receiptRef",event.id().toString());
    });
    var forged=attempted.deepCopy();
    forged.withObject("/basis/plan/leaves/1").put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    assertThatThrownBy(()->csv.propose(()->user,scope,1,forged)).isInstanceOf(SecurityException.class);
    verify(semantic,never()).codelistCsv(anyString(),any(),any());
    assertThat(csv.propose(()->user,scope,1,attempted)).containsEntry("state","PASS");
    var row=db.sql("select basis,codelist_proposals,proposal_hash from ouf_onboarding.csv_revision where practice_id=:p")
        .param("p",scope.practiceRef()).query().singleRow();
    var basis=parse(row.get("basis").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var saved=parse(row.get("codelist_proposals").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var restored=basis.deepCopy();
    CodelistPractice.reset(restored,saved);
    ObjectNode expected=attempted.required("basis").deepCopy();
    RowCsvReaderBinding.restore(expected,source,null);
    assertThat(restored).isEqualTo(expected);
    var reconstructed=attempted.deepCopy();
    reconstructed.set("basis",restored);
    assertThat(ChatUnitFixture.proposal(reconstructed)).isEqualTo(attempted);
    assertThat(row.get("proposal_hash")).isEqualTo(hash(attempted.get("basis")));
    var route=new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("worker",hash(p),RowCsvGrant.CONTENT,
        java.time.Instant.now().plusSeconds(3600)),hash(p));
    when(channel.rehearsalProfile(tenant,id)).thenReturn(route);
    var worker=execution(channel);
    org.springframework.test.util.ReflectionTestUtils.setField(worker,third?"thirdEnabled":"jointEnabled",true);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",worker);
    var binding=new RowModelBinding(RowV2.CONTRACT,attempted.get("batchId").asText(),scope.analysisId().toString());
    var cmd=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
    var review=csv.prepare(user,cmd,hash(JSON.valueToTree(cmd)));
    var card=csv.card(human,(UUID)review.get("challengeId"),scope.practiceRef());
    assertThat(RowDraft.basis((JsonNode)card.get("rowModel"))).isEqualTo(basis);
    return review;
  }

  @Test @Tag("beforePin") void rejectedCodelistDoesNotBindFirstAnalysis() throws Exception {
    when(semantic.codesEnabled()).thenReturn(true);
    var opened=csv.open(user,open,UUID.randomUUID().toString());
    id=(String)opened.get("sourceId");
    scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),UUID.randomUUID());
    source=ownerSource();
    var input=proposal(0);
    var exchange=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
    ObjectNode leaf=exchange.at("/PROPOSE/request/body/Arguments/basis/plan/leaves/1").deepCopy();
    leaf.withObject("/codelist").put("field","sigla");
    ((com.fasterxml.jackson.databind.node.ArrayNode)input.at("/basis/plan/leaves")).set(1,leaf);
    RowCsvAccessTest.restrict(input.withObject("/basis"));
    // Semantic reads the pin to search classes before anyone proposes a model.
    var searching=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).required("pin");
    assertThat(searching.get("evidenceHashes")).isEmpty();
    assertThat(searching.get("practiceState").asText()).isEqualTo("DRAFT");
    // Another attempt is waiting for Semantic; an expired one was abandoned by a crash.
    var waiting=UUID.randomUUID();
    for (var attempt:Map.of(waiting,10,UUID.randomUUID(),-1).entrySet()) db.sql("""
        insert into ouf_onboarding.csv_pending_verification(practice_id,draft_version,batch_id,analysis_id,token,expires_at)
        values(:p,1,:b,:a,:t,clock_timestamp()+make_interval(mins=>:m))
        """).param("p",scope.practiceRef()).param("b","c".repeat(64)).param("a",UUID.randomUUID())
        .param("t",attempt.getKey()).param("m",attempt.getValue()).update();
    assertThatThrownBy(()->csv.propose(()->user,scope,1,input)).hasMessage("CODELIST_PIN");
    assertThat(db.sql("select token from ouf_onboarding.csv_pending_verification where practice_id=:p")
        .param("p",scope.practiceRef()).query(UUID.class).list()).containsExactly(waiting);
    for (String table:List.of("row_csv_binding","csv_revision","codelist_preliminary"))
      assertThat(db.sql("select count(*) from ouf_onboarding."+table+" where practice_id=:p")
          .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();

    scope=new RowModelArchive.Scope(scope.practiceRef(),UUID.randomUUID());
    var corrected=proposal(0).put("batchId","b".repeat(64)).put("commandKey",UUID.randomUUID().toString());
    when(semantic.assessCsv(eq(tenant),any(),any()))
        .thenThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60)));
    csv.propose(()->user,scope,1,corrected);
    assertThat(db.sql("select analysis_id from ouf_onboarding.row_csv_binding where practice_id=:p")
        .param("p",scope.practiceRef()).query(UUID.class).single()).isEqualTo(scope.analysisId());
  }

  private ObjectNode selectedTerms() {
    ObjectNode reply=vector.get("terms").deepCopy();
    reply.withArray("terms").removeIf(t->"urn:ns:dcat:Dataset".equals(t.path("semanticId").asText()));
    return reply;
  }

  private ObjectNode ownerSource() {
    return db.sql("select source_document from ouf_onboarding.csv_practice where asset_id=:a")
        .param("a",asset).query((r,i)->parse(r.getString(1).getBytes(java.nio.charset.StandardCharsets.UTF_8))).single();
  }

  private ObjectNode proposal(int round) {
    var wire=ChatUnitFixture.proposal(ownerProposal(round));
    if (round>0) wire.withObject("/basis/plan/change").put("previousBasisHash",hash(proposal(0).get("basis")));
    return wire;
  }

  private ObjectNode ownerProposal(int round) {
    ObjectNode command=vector.at("/rounds/"+round+"/proposal").deepCopy();
    command.put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString());
    var basis=(ObjectNode)command.get("basis");
    basis.put("tenant",tenant).put("analysisId",scope.analysisId().toString()).set("source",source);
    if (!RowV2.columnPolicy(basis)) RowCsvAccessTest.restrict(basis);
    ((ObjectNode)basis.at("/evidence/0")).set("detail",source.at("/observed/fileHash"));
    if (round>0) ((ObjectNode)basis.at("/plan/change")).put("previousBasisHash",hash(ownerProposal(0).get("basis")));
    return command;
  }

  private ObjectNode evidencePage(int version,int offset,int limit) {
    return JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString())
        .put("expectedVersion",version).put("profileHash",hash(source)).put("offset",offset).put("limit",limit);
  }

  private ObjectNode callback(int round) {
    ObjectNode body=vector.at("/rounds/"+round+"/callback").deepCopy();
    body.put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString());
    ObjectNode model=ownerProposal(round).get("basis").deepCopy();
    var result=(ObjectNode)body.at("/model/result");
    result.set("binding",RowModel.binding(model));
    model.set("result",result);
    body.set("model",model);
    return body;
  }


  private Map<String,Object> controlledCard() {
    var command=checkedPractice();
    var review=csv.prepare(user,command,hash(JSON.valueToTree(command)));
    assertThat(review).doesNotContainKey("accessRevision");
    assertThat(csv.card(human,(UUID)review.get("challengeId"),scope.practiceRef()))
        .containsEntry("columnAccess",true).containsKey("personalWarnings");
    return review;
  }

  private ObjectNode firstProposal() {
    RowCsvAccessTest.restrict((ObjectNode)vector.at("/rounds/0/proposal/basis"));
    var terms=(com.fasterxml.jackson.databind.node.ArrayNode)vector.at("/terms/terms");
    if (vector.at("/rounds/0/proposal/basis/plan/nodes").isEmpty()) terms.remove(3);
    else ((ObjectNode)terms.get(3)).put("semanticId","urn:link").put("artifactType","RELATIONSHIP");
    if(csv.localKeyEnabled()) terms.remove(1);
    if (offerSet!=null) {
      var index=RowModel.index(terms,"semanticId");
      index.put("urn:link",JSON.createObjectNode().put("semanticId","urn:link").put("artifactType","RELATIONSHIP")
          .put("revisionId",UUID.randomUUID().toString()).put("semanticVersion","1"));
      termIndex=index;
      doAnswer(this::terms).when(semantic).terms(eq(tenant),any());
    }
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      int version=request.required("expectedVersion").intValue();
      var body=callback(0).put("expectedVersion",version);
      if (offerSet!=null) body.set("generation",release.generation());
      ObjectNode model=request.get("basis").deepCopy();
      var result=(ObjectNode)body.at("/model/result");
      result.set("binding",RowModel.binding(model));
      model.set("result",result);
      body.set("model",model);
      int whole=source.at("/observed/rowCount").intValue();
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,version,evidencePage(version,0,whole),0,whole);
      if (RowLocalKey.present(model)) {
        var missing=body.deepCopy();
        var rules=(com.fasterxml.jackson.databind.node.ArrayNode)missing.at("/model/result/rules");
        rules.removeIf(rule->"RECORD_CLASS".equals(rule.path("code").asText()));
        assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,version,missing))
            .hasMessage("SEMANTIC_REQUIRED");
        assertThat(db.sql("select count(*) from ouf_onboarding.csv_receipt where practice_id=:p and revision=:r")
            .param("p",scope.practiceRef()).param("r",model.required("revision").intValue())
            .query(Integer.class).single()).isZero();
      }
      var e=csv.attest(()->worker(RowModelService.ATTEST),scope,version,body);
      return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
    });
    var proposal=proposal(0);
    if (offerSet!=null) proposal.set("meaningOffers",offerSet);
    return proposal;
  }

  // The checks have passed. The card is still to be prepared.
  private Prepare checkedPractice() {
    var proposal=firstProposal();
    csv.propose(()->user,scope,1,proposal);
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    return new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
  }

  private Map<String,JsonNode> termIndex;
  private ObjectNode terms(org.mockito.invocation.InvocationOnMock call) {
    var request=call.getArgument(1,ObjectNode.class);
    var reply=request.deepCopy();
    var result=reply.putArray("terms");
    for (var iri:request.get("terms")) {
      var term=termIndex.get(iri.asText()).<ObjectNode>deepCopy();
      term.set("publicationSetId",request.at("/catalog/publicationSetId"));
      if (iri.asText().equals(changedTerm)) term.put("revisionId",changedRevision);
      result.add(term);
    }
    return reply;
  }

  private String changedTerm;
  private final String changedRevision=UUID.randomUUID().toString();
  private ObjectNode offerSet;
  private ObjectNode firstMeaning() {
    meaningOffers();
    return firstProposal();
  }

  private void meaningOffers() {
    var base=proposal(0).withObject("/basis");
    RowCsvAccessTest.restrict(base);
    offerSet=RowCsvMeaningsTest.offers(base);
    var part=RowCsvMeaningsTest.addPath(RowCsvMeaningsTest.option(base.at("/plan/leaves/1")),base);
    offerSet.withArray("/columns/1/options").add(part);
  }

  private Map<String,Object> meaningCard() {
    meaningOffers();
    var review=controlledCard();
    var card=csv.card(human,(UUID)review.get("challengeId"),scope.practiceRef());
    assertThat(((JsonNode)card.get("meaningReview")).path("confirmed").asInt()).isZero();
    assertThat(card).doesNotContainKey("meaningChange");
    assertThat(csv.read(user,id,scope.practiceRef())).doesNotContainKeys("meaningChange","meaningRefresh");
    return review;
  }

  private ObjectNode choice(Map<String,Object> review,boolean path) {
    var body=RowCsvMeaningsTest.command(offerSet).put("configurationHash",(String)review.get("configurationHash"))
        .put("expectedVersion",(int)review.get("version"));
    if (path) body.withObject("/columns/1").set("optionId",offerSet.at("/columns/1/options/1/optionId"));
    return body;
  }

  private Map<String,Object> submit(UUID challenge,ObjectNode body) {
    return csv.meanings(human,challenge,scope.practiceRef(),RowCsvMeaningsTest.parseChoice(body));
  }

  private PrincipalContext termActor() {
    var scopes=new HashSet<>(human.scopes());
    for(String name:List.of("search","propose","discovery","review.prepare","proposal.read","approval.request","review","approve","publish"))
      scopes.add("ouf.semantic."+name);
    return new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",scopes);
  }

  private RowCsvTermPlans termPlans() {
    return new RowCsvTermPlans(csv,db,transactions,"urn:test:","ente","autorita");
  }

  private ObjectNode quantity() {
    var input=RowCsvTermPlanTest.input(2);
    input.withArray("columns").remove(2);
    input.withArray("columns").remove(1);
    return input;
  }

  @org.junit.jupiter.params.ParameterizedTest @Tag("columnAccess") @Tag("meanings")
  @org.junit.jupiter.params.provider.ValueSource(strings={"FIT","INCOMPATIBLE","CATALOG_CHANGED"})
  void reuseEarlierPublicationAndResolveExactlyOnce(String outcome) throws Exception {
    var challenge=(UUID)meaningCard().get("challengeId");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    ObjectNode term=termIndex.get("urn:fixture:prisma:titolo").deepCopy();
    term.put("publicationSetId",UUID.randomUUID().toString()).put("status","ACTIVE");
    var page=JSON.createObjectNode();
    page.putArray("missing");
    page.putArray("terms").add(term);
    when(remote.published(List.of(term.get("revisionId").asText()))).thenReturn(page);
    var input=JSON.createObjectNode().put("contract",RowCsvTermPlan.CONTRACT).put("expectedVersion",0)
        .put("requestId",UUID.randomUUID().toString()).put("ordinal",1).put("refresh",true);
    input.set("revisionId",term.get("revisionId"));
    var saved=termPlans().handle(termActor(),challenge,"save",JSON.writeValueAsBytes(input),remote);
    var next=JSON.createObjectNode().put("contract",RowCsvTermPlan.CONTRACT).put("requestId",UUID.randomUUID().toString());
    next.set("expectedVersion",saved.required("version"));
    assertThat(termPlans().handle(termActor(),challenge,"advance",JSON.writeValueAsBytes(next),remote)
        .path("awaitingCsv").asBoolean()).isTrue();
    var work=csv.read(user,id,scope.practiceRef());
    var targets=(JsonNode)work.get("meaningTargets");
    assertThat(targets.required("publicationSetId")).isEqualTo(release.catalog().required("publicationSetId"));
    verify(remote,never()).command(any(),any(),any());
    if(outcome.equals("FIT")) {
      RowCsvAccessTest.restrict((ObjectNode)vector.at("/rounds/1/proposal/basis"));
      var proposed=proposal(1).put("commandKey",targets.get("requestId").asText());
      proposed.withObject("/basis/plan").remove("change");
      proposed.set("meaningOffers",RowCsvMeaningsTest.offers(proposed.required("basis").deepCopy()));
      csv.propose(()->user,scope,5,proposed);
      var binding=new RowModelBinding(RowV2.CONTRACT,proposed.get("batchId").asText(),scope.analysisId().toString());
      var prepare=new Prepare(id,scope.practiceRef(),7,UUID.randomUUID().toString(),null,null,
          SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
      var card=csv.prepare(user,prepare,hash(JSON.valueToTree(prepare)));
      var replacement=(UUID)card.get("challengeId");
      assertThat(replacement).isNotEqualTo(challenge);
      assertThat(csv.card(human,replacement,scope.practiceRef())).containsKey("meaningReview");
      var completed=termPlans().handle(termActor(),replacement,"get",null,remote);
      assertThat(completed.path("state").asText()).isEqualTo("DONE");
      assertThat(completed.path("replacementChallengeId").asText()).isEqualTo(replacement.toString());
      return;
    }
    var stop=JSON.createObjectNode().put("targetStop",outcome).put("analysisId",scope.analysisId().toString())
        .put("practiceRef",scope.practiceRef().toString()).put("batchId",proposal(0).get("batchId").asText())
        .put("commandKey",targets.get("requestId").asText()).put("expectedVersion",(int)work.get("lockVersion"));
    for(var key:List.of("originRevision","originBasisHash")) stop.set(key,targets.get(key));
    int version=stop.get("expectedVersion").intValue();
    assertThatThrownBy(()->csv.propose(()->user,scope,version,stop.deepCopy().put("originBasisHash","f".repeat(64))))
        .isInstanceOf(DomainFailure.class);
    var receipt=csv.propose(()->user,scope,version,stop);
    assertThat(csv.propose(()->user,scope,version,stop)).isEqualTo(receipt);
    assertThatThrownBy(()->csv.propose(()->user,scope,version,stop.deepCopy().put("targetStop","VERIFICATION_FAILED")))
        .isInstanceOf(DomainFailure.class);
    var replacement=UUID.fromString((String)receipt.get("replacementChallengeId"));
    assertThat(replacement).isNotEqualTo(challenge);
    assertThat(csv.card(human,replacement,scope.practiceRef())).containsKey("meaningReview");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","IN_REVIEW").doesNotContainKey("meaningTargets");
    var view=termPlans().handle(termActor(),replacement,"get",null,remote);
    assertThat(view.path("canEdit").asBoolean()).isTrue();
    assertThat(view.path("targetStop").asText()).isEqualTo(outcome);
    var original=CodelistChatProjection.workflow(csv.read(user,id,scope.practiceRef()));
    assertThat(original.has("reviewRenewal")).isFalse();
    var current=replacement;
    for(int count=1;count<=2;count++) {
      db.sql("update ouf_onboarding.approval_challenge set expires_at=clock_timestamp() where challenge_id=:c")
          .param("c",current).update();
      var renewed=CodelistChatProjection.workflow(csv.read(user,id,scope.practiceRef()));
      for(var same:List.of("practiceRef","sourceId","profileHash","revision","basisHash","receiptRef"))
        assertThat(renewed.required(same)).isEqualTo(original.required(same));
      assertThat(renewed.required("version").asInt()).isEqualTo(version+1+count);
      assertThat(renewed.required("lockVersion")).isEqualTo(renewed.required("version"));
      assertThat(renewed.required("reviewRenewal")).isEqualTo(JSON.valueToTree(Map.of(
          "requestId",targets.required("requestId").asText(),"replacementChallengeId",replacement,"replacementVersion",version+1)));
      var renewedId=UUID.fromString(renewed.required("challengeId").asText());
      assertThat(renewedId).isNotIn(current,replacement);
      assertThat(renewed.required("reviewUrl").asText()).endsWith("?challenge="+renewedId);
      assertThat(csv.propose(()->user,scope,version,stop)).isEqualTo(receipt);
      current=renewedId;
    }
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void lostPublicationSurvivesExpiryAndServiceRestart() throws Exception {
    var challenge=(UUID)meaningCard().get("challengeId");
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("APPROVED");
    var c=csv.termContext(termActor(),challenge,false);
    path.server.lose="decision-APPROVED";
    path.server.queue.addAll(List.of(RowCsvTermVectorTest.OPEN,path.server.lose));
    var checkpoint=new ObjectNode[1];
    assertThatThrownBy(()->RowCsvTermCommands.step(path.p,path.server.gateway,
        saved->checkpoint[0]=saved.deepCopy(),path.clock)).isInstanceOf(RowCsvTermCommands.Refusal.class);
    assertThat(path.server.queue).isEmpty();
    assertThat(checkpoint[0].has("sent")).isTrue();
    assertThat(checkpoint[0].has("decisionProof")).isFalse();
    var p=checkpoint[0].put("challenge",challenge.toString()).put("practiceVersion",c.version())
        .put("originRevision",c.revision()).put("binding",c.binding()).put("originBasisHash",c.basis());
    db.sql("""
        insert into ouf_onboarding.csv_term_plan(practice_id,plan_id,challenge_id,version,state,document)
        values(:p,:id,:c,1,'PUBLISHING',cast(:doc as jsonb))
        """).param("p",c.practice()).param("id",UUID.fromString(p.get("planId").asText()))
        .param("c",challenge).param("doc",canonical(p)).update();
    expireReview();
    csv.read(user,id,c.practice());
    var replacement=(UUID)challenge();
    assertThat(replacement).isNotEqualTo(challenge);
    var reopened=termPlans().handle(termActor(),replacement,"get",null,path.server.gateway);
    assertThat(reopened.path("version").asInt()).isEqualTo(2);
    var next=JSON.createObjectNode().put("contract",RowCsvTermPlan.CONTRACT).put("requestId",UUID.randomUUID().toString())
        .put("expectedVersion",reopened.path("version").asLong());
    path.server.queue.add("card-DECIDED-APPROVED");
    var outcome=termPlans().handle(termActor(),replacement,"advance",JSON.writeValueAsBytes(next),path.server.gateway);
    assertThat(outcome.path("published").asBoolean()).isTrue();
    assertThat(outcome.path("detached").asBoolean()).isFalse();
    assertThat(outcome.path("state").asText()).isEqualTo("REFRESHING");
    assertThat(outcome.path("originalChallenge").asText()).isEqualTo(replacement.toString());
    assertThat(outcome.get("planId")).isEqualTo(p.get("planId"));
    assertThat(path.server.queue).isEmpty();
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void verifiedTargetsResumeUnderMandateAfterExpiry() throws Exception {
    var challenge=(UUID)meaningCard().get("challengeId");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    ObjectNode term=termIndex.get("urn:fixture:prisma:titolo").deepCopy();
    term.put("publicationSetId",UUID.randomUUID().toString()).put("status","ACTIVE");
    var page=JSON.createObjectNode();
    page.putArray("missing");
    page.putArray("terms").add(term);
    when(remote.published(List.of(term.get("revisionId").asText()))).thenReturn(page);
    var input=JSON.createObjectNode().put("contract",RowCsvTermPlan.CONTRACT).put("expectedVersion",0)
        .put("requestId",UUID.randomUUID().toString()).put("ordinal",1).put("refresh",true);
    input.set("revisionId",term.get("revisionId"));
    var saved=termPlans().handle(termActor(),challenge,"save",JSON.writeValueAsBytes(input),remote);
    var next=JSON.createObjectNode().put("contract",RowCsvTermPlan.CONTRACT).put("requestId",UUID.randomUUID().toString());
    next.set("expectedVersion",saved.required("version"));
    doThrow(new RowDelivery.Transient(14400)).doAnswer(this::terms).when(semantic).terms(eq(tenant),any());
    var wait=termPlans().handle(termActor(),challenge,"advance",JSON.writeValueAsBytes(next),remote);
    assertThat(wait.path("reason").asText()).isEqualTo("WAITING");
    expireReview();
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,scope.practiceRef())).doesNotContainKey("meaningTargets");
    db.sql("""
        update ouf_onboarding.csv_term_plan set retry_at=now(),
          document=document || '{"retryAt":"1970-01-01T00:00:00Z"}'::jsonb where practice_id=:p
        """).param("p",scope.practiceRef()).update();
    csv.resumeOne(tenant);
    var targets=(JsonNode)csv.read(user,id,scope.practiceRef()).get("meaningTargets");
    assertThat(targets.at("/columns/0/revisionId")).isEqualTo(term.get("revisionId"));
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,scope.practiceRef()).get("meaningTargets")).isEqualTo(targets);
    verify(remote,times(1)).published(anyList());
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void termWindowsAndSameRequestReplay() throws Exception {
    var challenge=(UUID)meaningCard().get("challengeId");
    var left=quantity();
    var right=quantity();
    right.withObject("/columns/0").put("label","Disponibilità");
    var barrier=new CyclicBarrier(2);
    var remote=mock(RowCsvTermCommands.Gateway.class);
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var jobs=pool.invokeAll(List.of(left,right).stream().map(input->(Callable<String>)()->{
        barrier.await(10,TimeUnit.SECONDS);
        try {
          var saved=termPlans().handle(termActor(),challenge,"save",JSON.writeValueAsBytes(input),remote);
          assertThat(termPlans().handle(termActor(),challenge,"save",JSON.writeValueAsBytes(input),remote)).isEqualTo(saved);
          return saved.path("state").asText();
        } catch(IllegalArgumentException conflict) { return conflict.getMessage(); }
      }).toList());
      assertThat(List.of(jobs.getFirst().get(),jobs.getLast().get())).containsExactlyInAnyOrder("EDITING","CSV_TERM_PLAN_CHANGED");
    }
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_term_plan where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isOne();
    verifyNoInteractions(remote);
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void termResumeAfterOutageRequiresFreshMandate() throws Exception {
    var challenge=(UUID)meaningCard().get("challengeId");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    var input=quantity();
    var p=termPlans().handle(termActor(),challenge,"save",JSON.writeValueAsBytes(input),remote);
    ObjectNode next=input.deepCopy().without("columns");
    next.put("requestId",UUID.randomUUID().toString()).put("expectedVersion",p.get("version").asLong()).put("start",true);
    var started=termPlans().handle(termActor(),challenge,"advance",JSON.writeValueAsBytes(next),remote);
    next.remove("start");
    next.put("requestId",UUID.randomUUID().toString()).set("expectedVersion",started.get("version"));
    when(remote.command(anyString(),anyString(),any())).thenThrow(new RowCsvTermCommands.Refusal("WAITING",java.time.Duration.ofHours(3)));
    var waiting=termPlans().handle(termActor(),challenge,"advance",JSON.writeValueAsBytes(next),remote);
    assertThat(waiting.path("reason").asText()).isEqualTo("WAITING");
    assertThat(termPlans().handle(termActor(),challenge,"get",null,remote).get("retryAt")).isEqualTo(waiting.get("retryAt"));
    clearInvocations(remote);
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenThrow(new SecurityException());
    assertThatThrownBy(()->termPlans().handle(termActor(),challenge,"advance",JSON.writeValueAsBytes(next),remote))
        .isInstanceOf(SecurityException.class);
    verifyNoInteractions(remote);
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void persistedResponsesDriveMeaningPage(@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
    linksSwitch(true);
    var review=meaningCard();
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var replies=new LinkedHashMap<String,Object>();
    replies.put("initial",csv.card(human,first,practice));
    replies.put("initialRows",csv.rowSheet(human,first,practice,null));
    var draft=choice(review,false).put("complete",false);
    draft.withArray("columns").remove(1);
    var saved=submit(first,draft);
    replies.put("saved",saved);
    var confirm=choice(review,false).put("expectedVersion",(int)saved.get("version"));
    var confirmed=submit(first,confirm);
    replies.put("confirmed",confirmed);
    replies.put("same",csv.card(human,first,practice));
    var change=choice(confirmed,true);
    replies.put("verifying",submit(first,change));
    csv.resumeOne(tenant);
    var result=submit(first,change);
    var replacement=(UUID)result.get("challengeId");
    var stale=catchThrowableOfType(()->csv.card(human,first,practice),DomainFailure.class);
    replies.put("replacement",stale.properties());
    replies.put("updated",csv.card(human,replacement,practice));
    replies.put("updatedRows",csv.rowSheet(human,replacement,practice,null));
    var file=temp.resolve("responses.json");
    JSON.writeValue(file.toFile(),replies);
    var builder=new ProcessBuilder("node","--test","--test-name-pattern=PostgreSQL responses","tests/browser/csv-execution.test.cjs")
        .redirectErrorStream(true);
    builder.environment().put("CSV_PERSISTED_RESPONSES",file.toString());
    var node=builder.start();
    var report=new String(node.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
    assertThat(node.waitFor()).as(report).isZero();
    assertThat(report).contains("PostgreSQL responses");
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void meaningReaderChangeAndLostAssessmentReplyAreReconciled() {
    var base=proposal(0).withObject("/basis");
    RowCsvAccessTest.restrict(base);
    offerSet=RowCsvMeaningsTest.offers(base);
    var other=base.withObject("/plan/leaves/1").deepCopy().put("reader","TEXT_NFC_TRIM_V1");
    offerSet.withArray("/columns/1/options").add(RowCsvMeaningsTest.option(other));
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var cmd=choice(review,true);
    assertThat(submit(challenge,cmd)).containsEntry("state","VERIFYING");
    doAnswer(call->{
      call.<Runnable>getArgument(2).run();
      semantic.assess(tenant,call.getArgument(1));
      throw transientFailure();
    }).when(semantic).assessCsv(eq(tenant),any(),any());
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    var result=submit(challenge,cmd);
    assertThat(result).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
    var card=csv.card(human,(UUID)result.get("challengeId"),scope.practiceRef());
    assertThat(((JsonNode)card.get("rowModel")).at("/plan/leaves/1/reader").asText()).isEqualTo("TEXT_NFC_TRIM_V1");
    verify(semantic,times(2)).assessCsv(eq(tenant),any(),any());
    assertThat(db.sql("select count(*)"+WORK).param("t",tenant).query(Integer.class).single()).isZero();
  }

  private void lotLimits(long elements,long state,long delivery) {
    Map.of("lotMaxElements",elements,"lotMaxStateBytes",state,"lotMaxDeliveryBytes",delivery)
        .forEach((name,value)->org.springframework.test.util.ReflectionTestUtils.setField(csv,name,value));
  }

  private void tooLarge(UUID challenge,Map<String,Object> review) {
    var before=csv.read(user,id,scope.practiceRef());
    assertThatThrownBy(()->csv.decide(human,challenge,scope.practiceRef(),"confirm",approval(review),"test"))
        .isInstanceOfSatisfying(DomainFailure.class,e->{
          assertThat(e.status().value()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("CSV_LOT_CAPACITY");
          assertThat(e.getMessage()).isEqualTo(csv.read(user,id,scope.practiceRef()).get("message"));
        });
    // Nothing was decided and the card is still the same.
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("version",before.get("version"))
        .containsEntry("state","IN_REVIEW").containsEntry("humanReviewPending",true).containsEntry("reviewUrl",before.get("reviewUrl"));
    assertThat(db.sql("select count(*) from ouf_onboarding.approval_decision where challenge_id=:c")
        .param("c",challenge).query(Integer.class).single()).isZero();
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void aLoadingLargerThanTheLotWaitsForOtherChoices() {
    lotLimits(3,33_554_432,67_108_864);
    var review=meaningCard();
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    assertThat(csv.card(human,first,practice)).doesNotContainKey("capacity");
    assertThat(csv.read(user,id,practice)).doesNotContainKey("message");
    // The second column now describes a linked object: two rows, four elements.
    var change=choice(review,true);
    submit(first,change);
    csv.resumeOne(tenant);
    var linked=submit(first,change);
    var second=(UUID)linked.get("challengeId");
    var read=csv.read(user,id,practice);
    var message=(String)read.get("message");
    assertThat(message).startsWith("Il file ha 2 righe e il caricamento creerebbe 4 elementi fra righe e oggetti collegati. Il massimo per un caricamento è di 3, ")
        .contains("parti di circa 1 riga","escludi le colonne che creano oggetti collegati").doesNotContain("titolo","sigla");
    assertThat(read).containsEntry("state","IN_REVIEW").containsEntry("humanReviewPending",true).containsKey("reviewUrl")
        .doesNotContainKey("capacity");
    var next=JSON.valueToTree(read.get("next"));
    assertThat(next.path("action").asText()).isEqualTo("WAIT_FOR_HUMAN");
    assertThat(next.path("reasonCode").asText()).isEqualTo("CSV_LOT_CAPACITY");
    assertThat(next.path("userMessage").asText()).isEqualTo(message);
    assertThat(next.at("/human/reviewUrl").asText()).isEqualTo(read.get("reviewUrl"));
    var card=csv.card(human,second,practice);
    assertThat(card).containsEntry("capacity",Map.of("rows",2,"includedRows",2,
        "elements",4L,"maxElements",3L,"partRows",1,"linkedColumns",List.of(1),"linkedEnough",true));
    assertThat(((Map<?,?>)card.get("progress")).get("message")).isEqualTo(message);
    assertThat(((JsonNode)card.get("meaningReview")).get("settled").booleanValue()).isTrue();
    tooLarge(second,linked);
    // The choices go back below the maximum and the same person can approve.
    var back=choice(linked,false);
    submit(second,back);
    csv.resumeOne(tenant);
    var fitting=submit(second,back);
    var third=(UUID)fitting.get("challengeId");
    assertThat(csv.card(human,third,practice)).doesNotContainKey("capacity");
    assertThat(csv.read(user,id,practice)).doesNotContainKey("message");
    assertThat(csv.decide(human,third,practice,"confirm",approval(fitting),"test")).containsEntry("state","APPROVED");
  }

  @Test @Tag("columnAccess")
  void aLargerLotFreesTheOpenCard() {
    lotLimits(1,33_554_432,67_108_864);
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    assertThat(review.get("message")).asString().contains("creerebbe 2 elementi","di circa 1 riga.").doesNotContain("collegati");
    assertThat(csv.card(human,challenge,practice)).containsKey("capacity");
    tooLarge(challenge,review);
    lotLimits(2,33_554_432,67_108_864);
    assertThat(csv.card(human,challenge,practice)).doesNotContainKey("capacity");
    assertThat(csv.decide(human,challenge,practice,"confirm",approval(review),"test")).containsEntry("state","APPROVED");
  }

  @org.junit.jupiter.params.ParameterizedTest @Tag("columnAccess")
  @org.junit.jupiter.params.provider.ValueSource(strings={"changes","reject"})
  void aLoadingTooLargeCanStillBeReturnedOrRefused(String action) {
    lotLimits(10_000,1_000,67_108_864);
    var review=controlledCard();
    var decision=new Decision((String)review.get("configurationHash"),(int)review.get("version"),
        "changes".equals(action)?List.of(new Feedback("FIELD","titolo",null)):null);
    assertThat(csv.decide(human,(UUID)review.get("challengeId"),scope.practiceRef(),action,decision,"test"))
        .containsEntry("state","changes".equals(action)?"CHANGES_REQUESTED":"REJECTED").doesNotContainKey("message");
  }

  // The same open card follows the way the lots are delivered.
  @Test @Tag("columnAccess")
  void deliveriesInGroupsDoNotCountTheBytesOfTheOthers() {
    lotLimits(10_000,1_000,1_000);
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    tooLarge(challenge,review);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"lotBulk",true);
    try {
      assertThat(csv.card(human,challenge,scope.practiceRef())).doesNotContainKey("capacity");
      lotLimits(1,1_000,1_000);
      tooLarge(challenge,review);
      assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("Il massimo per un caricamento è di 1, ");
      lotLimits(2,1_000,1_000);
      assertThat(csv.decide(human,challenge,scope.practiceRef(),"confirm",approval(review),"test")).containsEntry("state","APPROVED");
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"lotBulk",false);
    }
  }

  // The receipt of an earlier version has no size: the approval measures the file before anything is decided.
  @Test @Tag("columnAccess")
  void anEarlierReceiptIsMeasuredByTheApproval() {
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      assertThat(db.sql("delete from ouf_onboarding.csv_lot_size where practice_id=:p").param("p",practice).update()).isOne();
    });
    lotLimits(1,33_554_432,67_108_864);
    assertThat(csv.card(human,challenge,practice)).doesNotContainKey("capacity");
    assertThatThrownBy(()->csv.decide(human,challenge,practice,"confirm",approval(review),"test"))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("CSV_LOT_CAPACITY"));
    assertThat(csv.card(human,challenge,practice)).containsKey("capacity");
    tooLarge(challenge,review);
  }

  @Test @Tag("columnAccess")
  void aTableThatFitsOnlyKeepsItsSize() {
    var review=controlledCard();
    assertThat(review).doesNotContainKeys("message","capacity");
    assertThat(JSON.valueToTree(review.get("next")).path("reasonCode").asText()).isEqualTo("SOURCE_REVIEW");
    assertThat(db.sql("select file_rows,included_rows,elements from ouf_onboarding.csv_lot_size where practice_id=:p")
        .param("p",scope.practiceRef()).query().singleRow().values()).extracting(Object::toString).containsExactly("2","2","2");
    assertThatThrownBy(()->db.sql("update ouf_onboarding.csv_lot_size set elements=1 where practice_id=:p")
        .param("p",scope.practiceRef()).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
  }

  @Test @Tag("columnAccess") void meaningOffAtOpenCannotBeEnabledRetroactively() {
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"meaningEnabled",true);
    var proposal=proposal(0);
    RowCsvAccessTest.restrict(proposal.withObject("/basis"));
    proposal.set("meaningOffers",RowCsvMeaningsTest.offers(proposal.withObject("/basis")));
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(422));
    verify(semantic,never()).assessCsv(anyString(),any(),any());
  }

  private Map<String,Object> stale(UUID challenge) {
    return catchThrowableOfType(()->csv.card(human,challenge,scope.practiceRef()),DomainFailure.class).properties();
  }

  // The link in the chat is the first one: after the decision it must still lead to the outcome.
  @Test @Tag("columnAccess") @Tag("meanings")
  void anOldLinkLeadsToTheDecisionTaken() {
    var review=meaningCard();
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var change=choice(review,true);
    submit(first,change);
    csv.resumeOne(tenant);
    var result=submit(first,change);
    var last=(UUID)result.get("challengeId");
    assertThat(csv.card(human,last,practice)).doesNotContainKeys("decision","publishedDataUrl");
    csv.decide(human,last,practice,"reject",new Decision((String)result.get("configurationHash"),(int)result.get("version")),"test");
    assertThat(stale(first)).isEqualTo(Map.of("replacementChallengeId",last));
    assertThat(csv.card(human,last,practice).get("decision")).isEqualTo(Map.of("outcome","REJECTED","actor",human.subjectId(),"at",
        db.sql("select decided_at from ouf_onboarding.approval_decision where challenge_id=:c").param("c",last)
            .query(java.time.OffsetDateTime.class).single().toInstant().toString()));
    var other=new PrincipalContext("other",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",user.scopes());
    assertThatThrownBy(()->csv.card(other,first,practice)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->csv.card(other,last,practice)).isInstanceOf(SecurityException.class);
    var chat=JSON.valueToTree(csv.read(user,id,practice));
    assertThat(chat.findValues("actor")).isEmpty();
    assertThat(chat.toString()).doesNotContain("\""+human.subjectId()+"\"");
  }

  @Test @Tag("columnAccess")
  void aReplacedCardSaysWhenAndThenLeadsToTheDecision() {
    var review=controlledCard();
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var edit=selection(review,List.of(1));
    csv.access(human,first,practice,edit);
    assertThat(stale(first)).isEqualTo(Map.of("state","VERIFYING"));
    csv.resumeOne(tenant);
    var result=csv.access(human,first,practice,edit);
    var last=(UUID)result.get("challengeId");
    assertThat(last).isNotNull().isNotEqualTo(first);
    assertThat(stale(first)).isEqualTo(Map.of("replacementChallengeId",last));
    csv.decide(human,last,practice,"reject",new Decision((String)result.get("configurationHash"),(int)result.get("version")),"test");
    assertThat(stale(first)).isEqualTo(Map.of("replacementChallengeId",last));
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void meaningDraftReplayAndIdenticalConfirmationAreLocal() {
    var review=meaningCard();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var cmd=choice(review,false);
    var decision=new Decision(cmd.get("configurationHash").asText(),4);
    assertThatThrownBy(()->csv.decide(human,challenge,practice,"confirm",decision,"test"))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo(RowCsvMeanings.REQUIRED));
    assertThatThrownBy(()->csv.access(human,challenge,practice,selection(review,List.of())))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo(RowCsvMeanings.REQUIRED));
    assertThatThrownBy(()->csv.meanings(user,challenge,practice,RowCsvMeaningsTest.parseChoice(cmd)))
        .isInstanceOf(SecurityException.class);
    clearInvocations(semantic);
    var draft=cmd.deepCopy().put("complete",false);
    draft.withArray("columns").remove(1);
    var saved=submit(challenge,draft);
    assertThat(saved).containsEntry("version",5).containsEntry("confirmed",1).containsEntry("state","SAVED");
    assertThat(submit(challenge,draft)).isEqualTo(saved);
    assertThatThrownBy(()->submit(challenge,cmd))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSE"));
    var complete=choice(review,false).put("expectedVersion",5);
    var confirmation=submit(challenge,complete);
    assertThat(confirmation).containsEntry("state","IN_REVIEW").containsEntry("version",6).containsEntry("revision",1);
    assertThat(submit(challenge,complete)).isEqualTo(confirmation);
    assertThat(submit(challenge,draft)).isEqualTo(saved);
    verify(semantic,never()).assessCsv(anyString(),any(),any());
    verify(semantic,never()).catalog(anyString());
    verify(semantic,never()).terms(anyString(),any());
    var card=csv.card(human,challenge,practice);
    assertThat(((JsonNode)card.get("meaningReview")).get("settled").booleanValue()).isTrue();
    csv.decide(human,challenge,practice,"confirm",new Decision((String)confirmation.get("configurationHash"),6),"test");
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",practice).query(Integer.class).single()).isOne();
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void meaningConcurrentWindowsFenceTheLosingDraft() throws Exception {
    var review=meaningCard();
    var challenge=(UUID)review.get("challengeId");
    var commands=List.of(choice(review,false).put("complete",false),choice(review,true).put("complete",false));
    var barrier=new CyclicBarrier(2);
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var jobs=pool.invokeAll(commands.stream().map(cmd->(Callable<String>)()->{
        barrier.await(10,TimeUnit.SECONDS);
        try { return submit(challenge,cmd).get("state").toString(); }
        catch (DomainFailure stale) { return stale.code(); }
      }).toList());
      assertThat(List.of(jobs.getFirst().get(),jobs.getLast().get())).containsExactlyInAnyOrder("SAVED","ROW_STALE_VERSION");
    }
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("version",5);
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"recover","catalog","revoke","outage","blocked"})
  void meaningRestartAndOutage(String end) {
    var review=meaningCard();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var cmd=choice(review,true);
    var verifying=submit(challenge,cmd);
    assertThat(verifying).containsEntry("state","VERIFYING").containsEntry("version",5);
    assertThat(submit(challenge,cmd)).isEqualTo(verifying);
    assertThatThrownBy(()->csv.card(human,challenge,practice)).isInstanceOfSatisfying(DomainFailure.class,error->{
      assertThat(error.status().value()).isEqualTo(412);
      assertThat(error.code()).isEqualTo("THS_REVIEW_STALE_CARD");
      assertThat(error.properties()).isEqualTo(Map.of("state","VERIFYING"));
    });
    assertThatThrownBy(()->csv.values(human,challenge,practice,0)).isInstanceOfSatisfying(DomainFailure.class,
        error->assertThat(error.properties()).isEqualTo(Map.of("state","VERIFYING")));
    var change=(JsonNode)csv.read(user,id,practice).get("meaningChange");
    assertThat(change.get("basisHash").asText()).isEqualTo(hash(change.get("basis")));
    assertThat(change.path("originBasisHash").asText()).isEqualTo(hash(proposal(0).get("basis")));
    assertThat(change.at("/basis/plan/nodes").size()).isOne();
    assertThat(change.at("/columns/1/checked").isMissingNode()).isTrue();
    // A replacement worker knows only the committed database and the deployment settings.
    var restarted=new SourceApiRecovery(db,transactions,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",restarted);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"meaningEnabled",false);
    doThrow(transientFailure()).when(semantic).catalog(tenant);
    csv.resumeOne(tenant);
    assertThat(db.sql("select retry_at>clock_timestamp()+interval '60 seconds'"+WORK)
        .param("t",tenant).query(Boolean.class).single()).isTrue();
    assertThat(submit(challenge,cmd)).isEqualTo(verifying);
    if ("outage".equals(end)) {
      var incident=db.sql("select incident_id"+WORK).param("t",tenant).query(UUID.class).single();
      db.sql("update ouf_onboarding.api_fetch_recovery set started_at=started_at-interval '26 hours',"+
          "deadline=deadline-interval '26 hours' where tenant_id=:t").param("t",tenant).update();
      for (int i=0;i<130;i++) {
        due();
        csv.resumeOne(tenant);
      }
      assertThat(db.sql("select retry_at between clock_timestamp()+interval '880 seconds' and clock_timestamp()+interval '900 seconds'"+
          WORK+" and not paused and attempts=131 and generation=1").param("t",tenant).query(Boolean.class).single()).isTrue();
      assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null")
          .param("t",tenant).query(Integer.class).single()).isOne();
      assertThat(db.sql("select incident_id"+WORK).param("t",tenant).query(UUID.class).single()).isEqualTo(incident);
      verify(semantic,atLeast(131)).catalog(tenant);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",recovery);
    }
    if ("catalog".equals(end)) publish(null);
    if ("blocked".equals(end)) {
      for (var fault:List.of(new IllegalStateException(),new SecurityException(),new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null),
          new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null))) {
        doThrow(fault).when(semantic).catalog(tenant);
        due();
        csv.resumeOne(tenant);
        assertThat(db.sql("select not paused and fence is null and retry_at>clock_timestamp()"+WORK).param("t",tenant)
            .query(Boolean.class).single()).isTrue();
      }
      // The previous version stopped here. The row it left must resume without a person.
      db.sql("update ouf_onboarding.api_fetch_recovery set paused=true,last_code='SOURCE_RESPONSE_INVALID' where tenant_id=:t")
          .param("t",tenant).update();
    }
    doReturn(release).when(semantic).catalog(tenant);
    if ("revoke".equals(end)) doThrow(new SecurityException()).when(archive)
        .tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    due();
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    if ("revoke".equals(end)) {
      due();
      csv.resumeOne(tenant);
      verify(semantic,times(1)).assessCsv(eq(tenant),any(),any());
      assertThatThrownBy(()->submit(challenge,cmd)).isInstanceOf(SecurityException.class);
      return;
    }
    var result=submit(challenge,cmd);
    assertThat(result).containsEntry("state","IN_REVIEW").containsEntry("revision","catalog".equals(end)?3:2);
    var card=csv.card(human,(UUID)result.get("challengeId"),practice);
    assertThat(((JsonNode)card.get("meaningReview")).path("settled").booleanValue()).isTrue();
    assertThat(((JsonNode)card.get("configuration")).path("semanticReferenceBindings").size()).isEqualTo(4);
    verify(semantic,times(2)).assessCsv(eq(tenant),any(),any());
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null")
        .param("t",tenant).query(Integer.class).single()).isZero();
  }

  private void wake() {
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t and fence is null").param("t",tenant).update();
  }

  private interface Answer { ObjectNode reply(ObjectNode request) throws Exception; }

  /** Semantic answers this way until the selection has been refused; then as usual. */
  private void refuse(int revision,Answer answer) {
    doAnswer(call->{
      ObjectNode request=call.getArgument(1);
      call.<Runnable>getArgument(2).run();
      return request.at("/basis/revision").intValue()==revision?answer.reply(request):semantic.assess(tenant,request);
    }).when(semantic).assessCsv(eq(tenant),any(),any());
  }

  private ObjectNode blocked(ObjectNode request) {
    int version=request.get("expectedVersion").intValue();
    var body=callback(0).put("expectedVersion",version);
    body.set("generation",release.generation());
    ObjectNode model=request.get("basis").deepCopy();
    var result=(ObjectNode)body.at("/model/result");
    result.put("status","BLOCKED").set("binding",RowModel.binding(model));
    var rule=(ObjectNode)result.at("/rules/0");
    rule.put("status","FAIL").put("severity","ERROR").put("counterexample","Conflitto nella classificazione").remove("proof");
    rule.putArray("fields").add("titolo");
    model.set("result",result);
    body.set("model",model);
    var e=csv.attest(()->worker(RowModelService.ATTEST),scope,version,body);
    assertThat(csv.attest(()->worker(RowModelService.ATTEST),scope,version,body)).isEqualTo(e);
    return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"abstain","conflict","invalid","terms","blocked"})
  void refusedSelectionReturnsToTheVerifiedCardAndNamesItsColumn(String answer) {
    var review=meaningCard();
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var kept=choice(review,false);
    var settled=submit(first,kept);
    var cmd=choice(settled,true);
    submit(first,cmd);
    // An outage first: the selection waits, across a restart, and nothing is lost.
    doThrow(transientFailure()).when(semantic).catalog(tenant);
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,practice)).containsEntry("state","VERIFYING").containsEntry("revision",2);
    doReturn(release).when(semantic).catalog(tenant);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",new SourceApiRecovery(db,transactions,grants));
    switch (answer) {
      case "abstain" -> refuse(2,request->{ throw new CodelistPractice.Abstention(JSON.createObjectNode().put("field","titolo")); });
      case "conflict" -> refuse(2,request->{ throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null); });
      case "invalid" -> refuse(2,request->{ throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null); });
      case "blocked" -> refuse(2,this::blocked);
      default -> doReturn(JSON.createObjectNode().put("code",RowSemantic.TERM_NOT_IN_RELEASE))
          .doAnswer(this::terms).when(semantic).terms(eq(tenant),any());
    }
    due();
    csv.resumeOne(tenant);
    var back=csv.read(user,id,practice);
    assertThat(back).containsEntry("state","VERIFYING").containsEntry("revision",3).doesNotContainKeys("rules","receiptRef");
    // The previous selection, complete, is what is being verified again: the caller can check it.
    var change=(JsonNode)back.get("meaningChange");
    assertThat(change.at("/columns/1/optionId")).isEqualTo(offerSet.at("/columns/1/options/0/optionId"));
    assertThat(change.at("/basis/plan/nodes")).isEmpty();
    assertThat(submit(first,cmd)).containsEntry("state","VERIFYING").containsEntry("revision",3);
    due();
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    var result=submit(first,cmd);
    assertThat(result).containsEntry("state","IN_REVIEW").containsEntry("revision",3);
    var next=(UUID)result.get("challengeId");
    assertThatThrownBy(()->csv.card(human,first,practice)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.properties()).containsEntry("replacementChallengeId",next));
    var card=csv.card(human,next,practice);
    var columns=((JsonNode)card.get("meaningReview")).get("columns");
    assertThat(((JsonNode)card.get("meaningReview")).path("settled").booleanValue()).isFalse();
    assertThat(columns.at("/0/choice/action").asText()).isEqualTo("KEEP");
    assertThat(columns.at("/0/refused").isMissingNode()).isTrue();
    assertThat(columns.at("/1/choice").isNull()).isTrue();
    assertThat(columns.at("/1/refused/reason").asText()).isEqualTo(switch (answer) {
      case "abstain" -> "ABSTAINED"; case "blocked" -> "BLOCKED"; default -> "REFUSED"; });
    assertThat(columns.at("/1/refused/choice/optionId")).isEqualTo(offerSet.at("/columns/1/options/1/optionId"));
    assertThat(JSON.<JsonNode>valueToTree(card.get("previousPlan"))).isEqualTo(((JsonNode)card.get("rowModel")).get("plan"));
    // A choice that failed cannot be approved by mistake, and another one is enough to go on.
    assertThatThrownBy(()->csv.decide(human,next,practice,"confirm",
        new Decision((String)result.get("configurationHash"),(int)result.get("version")),"test"))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo(RowCsvMeanings.REQUIRED));
    assertThat(submit(next,choice(result,false))).containsEntry("state","IN_REVIEW").containsEntry("revision",3);
    var ready=(JsonNode)csv.card(human,next,practice).get("meaningReview");
    assertThat(ready.path("settled").booleanValue()).isTrue();
    assertThat(ready.at("/columns/1/refused").isMissingNode()).isTrue();
    assertThat(db.sql("select count(*)"+WORK).param("t",tenant).query(Integer.class).single()).isZero();
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null")
        .param("t",tenant).query(Integer.class).single()).isZero();
    // The same choice may be tried again: the refusal belongs to that attempt.
    var again=submit(next,choice(submit(next,choice(result,false).put("expectedVersion",(int)result.get("version")+1)),true));
    assertThat(again).containsEntry("state","VERIFYING").containsEntry("revision",4);
    csv.resumeOne(tenant);
    assertThat(((JsonNode)csv.read(user,id,practice).get("meaningChange")).at("/columns/1/optionId"))
        .isEqualTo(offerSet.at("/columns/1/options/1/optionId"));
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"never confirmed","recheck","everything"})
  void refusalFallsBackToTheProposalAndNeverTurnsInCircles(String scenario) {
    var review=meaningCard();
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var cmd=choice(review,true);
    submit(first,cmd);
    int refused=2;
    if ("recheck".equals(scenario)) {
      csv.resumeOne(tenant);
      publish(null);
      csv.invalidate(worker(RowModelService.INVALIDATE),release);
      refused=3;
      due();
    }
    int from=refused;
    doAnswer(call->{
      ObjectNode request=call.getArgument(1);
      call.<Runnable>getArgument(2).run();
      int revision=request.at("/basis/revision").intValue();
      if (revision==from || "everything".equals(scenario) && revision>from)
        throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
      return semantic.assess(tenant,request);
    }).when(semantic).assessCsv(eq(tenant),any(),any());
    for (int i=0;i<6;i++) { wake(); csv.resumeOne(tenant); }
    var read=csv.read(user,id,practice);
    assertThat(read).containsEntry("revision",from+1).doesNotContainKey("meaningChange");
    var refresh=(JsonNode)read.get("meaningRefresh");
    assertThat(refresh.at("/basis/plan")).isEqualTo(proposal(0).at("/basis/plan"));
    assertThat(refresh.get("retired")).isEmpty();
    if ("everything".equals(scenario)) {
      // Nothing verified is left to return to, and no answer said why: the proposal waits for the service.
      assertThat(read).containsEntry("state","VERIFYING");
      assertThat(db.sql("select not paused and retry_at>clock_timestamp()"+WORK).param("t",tenant).query(Boolean.class).single()).isTrue();
      refuse(0,request->null);
      wake();
      csv.resumeOne(tenant);
      assertThat(csv.read(user,id,practice)).containsEntry("state","IN_REVIEW").containsEntry("revision",from+1);
      return;
    }
    assertThat(read).containsEntry("state","IN_REVIEW");
    var columns=((JsonNode)csv.card(human,(UUID)read.get("challengeId"),practice).get("meaningReview")).get("columns");
    assertThat(columns.at("/0/choice").isNull()).isFalse();
    assertThat(columns.at("/1/choice").isNull()).isTrue();
    assertThat(columns.at("/1/refused/reason").asText()).isEqualTo("REFUSED");
  }

  private static SourceApiFetchPort.Failure refusal(int status,String reason) {
    return new SourceApiFetchPort.Failure(status==409?"SOURCE_REQUEST_REJECTED":"SOURCE_REQUEST_INVALID",null,reason,null,null,status);
  }

  private void restart() {
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",new SourceApiRecovery(db,transactions,grants));
  }

  private int count(String table) {
    return db.sql("select count(*) from ouf_onboarding."+table+" where practice_id=:p").param("p",scope.practiceRef())
        .query(Integer.class).single();
  }

  private String next(String field) {
    return (String)((Map<?,?>)csv.read(user,id,scope.practiceRef()).get("next")).get(field);
  }

  /** The recorded command, read as the caller does after a lost answer. */
  private ObjectNode receipt(ObjectNode proposal) {
    var query=JSON.createObjectNode().put("batchId",proposal.get("batchId").asText()).put("analysisId",scope.analysisId().toString())
        .put("operation","PROPOSE").put("commandKey",proposal.get("commandKey").asText())
        .put("requestHash",RowIntent.original("PROPOSE",proposal).digest());
    return csv.reconcile(user,query);
  }

  @Tag("columnAccess") @Tag("meanings") @Test void slowAssessmentKeepsItsReservationAfterTheReply() throws Exception {
    var proposal=firstMeaning();
    var sent=new CountDownLatch(1);
    var releaseAnswer=new CountDownLatch(1);
    var ended=new CountDownLatch(1);
    doAnswer(call->{
      call.<Runnable>getArgument(2).run();
      sent.countDown();
      try {
        assertThat(releaseAnswer.await(12,TimeUnit.SECONDS)).isTrue();
        throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofDays(32));
      } finally { ended.countDown(); }
    }).when(semantic).assessCsv(eq(tenant),any(),any());
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var response=pool.submit(()->csv.propose(()->user,scope,1,proposal));
      try {
        assertThat(sent.await(10,TimeUnit.SECONDS)).isTrue();
        assertThat(response.get(6,TimeUnit.SECONDS)).containsEntry("state","VERIFYING").containsEntry("version",2)
            .containsEntry("revision",1).containsEntry("basisHash",hash(proposal.get("basis"))).doesNotContainKey("receiptRef");
        assertThat(receipt(proposal).path("state").asText()).isEqualTo("VERIFYING");
        csv.resumeOne(tenant);
        assertThat(ended.getCount()).isOne();
      } finally { releaseAnswer.countDown(); }
      assertThat(ended.await(5,TimeUnit.SECONDS)).isTrue();
    }
    org.awaitility.Awaitility.await().atMost(5,TimeUnit.SECONDS).until(()->db.sql(
        "select fence is null and retry_at between clock_timestamp()+interval '30 days 23 hours' and clock_timestamp()+interval '31 days'"+WORK)
        .param("t",tenant).query(Boolean.class).single());
    restart();
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assessCsv(eq(tenant),any(),any());
    assertThat(count("csv_revision")).isOne();
  }

  // D-155: a defect between the services answered 400 to the first proposal and the practice stayed closed for ever.
  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"400","400 unknown code","409","422","503","exchange"})
  void firstProposalRefusedWithoutAReasonWaitsAndGoesOnByItself(String answer) {
    var proposal=firstMeaning();
    refuse(1,request->{
      throw switch (answer) {
        case "503" -> new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
        case "exchange" -> SourceApiService.failure(HttpStatus.CONFLICT,"CODELIST_EXCHANGE_REJECTED",false);
        case "400 unknown code" -> refusal(400,"ROW_CONTRACT");
        default -> refusal(Integer.parseInt(answer),null);
      };
    });
    assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","VERIFYING").containsEntry("version",2);
    var practice=scope.practiceRef();
    long[] least={5,15,60,300,750,750,750};
    for (int n=0;n<least.length;n++) {
      if (n==3) restart();
      if (n>0) {
        due();
        csv.resumeOne(tenant);
      }
      // Nothing is sent before the time: a second pass finds no work.
      csv.resumeOne(tenant);
      verify(semantic,times(n+1)).assessCsv(eq(tenant),any(),any());
      assertThat(db.sql("select not paused and fence is null and retry_at between clock_timestamp()+make_interval(secs=>:a) "+
          "and clock_timestamp()+interval '900 seconds'"+WORK).param("a",least[n]-2).param("t",tenant).query(Boolean.class).single()).isTrue();
      var read=csv.read(user,id,practice);
      assertThat(read).containsEntry("state","VERIFYING").containsEntry("version",2).containsEntry("revision",1);
      assertThat((String)read.get("message")).contains("riprenderà automaticamente","prossimo tentativo");
      assertThat(next("action")).isEqualTo("POLL");
      assertThat(next("reasonCode")).isEqualTo("CSV_SERVICE_WAIT");
    }
    // The caller that lost the answer finds its command, once.
    assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","VERIFYING").containsEntry("version",2);
    var found=receipt(proposal);
    for (var expected:JSON.createObjectNode().put("requestHash",RowIntent.original("PROPOSE",proposal).digest())
        .put("status","SUCCEEDED").put("practiceRef",practice.toString()).put("version",2).put("state","VERIFYING")
        .put("terminal",false).properties())
      assertThat(found.get(expected.getKey())).as(expected.getKey()).isEqualTo(expected.getValue());
    assertThat(count("csv_reconcile")).isZero();
    refuse(0,request->null);
    due();
    csv.resumeOne(tenant);
    var read=csv.read(user,id,practice);
    assertThat(read).containsEntry("state","VERIFIED").containsEntry("revision",1).containsEntry("basisHash",hash(proposal.get("basis")));
    assertThat(count("csv_revision")).isOne();
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null")
        .param("t",tenant).query(Integer.class).single()).isZero();
  }

  @Tag("columnAccess") @Tag("meanings") @Test void aKnownReasonReturnsToTheProposalAndKeepsWhatWasChosen() {
    var proposal=firstMeaning();
    refuse(1,request->{ throw refusal(400,"KEY_INCOMPLETE"); });
    // The command was recorded. A conflict here would tell the caller that its proposal never arrived.
    var receipt=csv.propose(()->user,scope,1,proposal);
    assertThat(receipt).containsEntry("state","VERIFYING").containsEntry("version",2);
    assertThat(csv.propose(()->user,scope,1,proposal)).isEqualTo(receipt);
    assertThat(receipt(proposal).path("version").asInt()).isEqualTo(2);
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","STALE").containsEntry("version",3).containsEntry("revision",1)
        .containsEntry("basisHash",hash(proposal.get("basis")));
    assertThat((String)read.get("message")).contains("distinguono le righe","conservati");
    assertThat(next("reasonCode")).isEqualTo("KEY_INCOMPLETE");
    assertThat(((Map<?,?>)read.get("next")).get("actor")).isEqualTo("AGENT");
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assessCsv(eq(tenant),any(),any());
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","STALE").containsEntry("revision",1);
    // The corrected proposal goes on in the same practice, and the old command cannot come back.
    var again=again(proposal);
    assertThat(csv.propose(()->user,scope,3,again)).containsEntry("state","PASS");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED").containsEntry("revision",2);
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->receipt(proposal)).isInstanceOf(DomainFailure.class);
  }

  private static final String STALE_PROOF="SEM_ASSESS_BINDING_STALE";

  // Permissions, pin or rules changed after a column was checked. Waiting cannot renew that proof.
  @Tag("columnAccess") @Tag("meanings") @Test void aProofOutOfDateEndsTheWaitAndAsksForANewCheck() {
    var proposal=firstMeaning();
    refuse(1,request->{ throw refusal(400,null); });
    csv.propose(()->user,scope,1,proposal);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING");
    // The practice was already waiting on an answer without a reason. The next attempt gets the code.
    refuse(1,request->{ throw refusal(409,STALE_PROOF); });
    for (int i=0;i<3;i++) { wake(); csv.resumeOne(tenant); }
    verify(semantic,times(2)).assessCsv(eq(tenant),any(),any());
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","STALE").containsEntry("version",3).containsEntry("revision",1)
        .containsEntry("basisHash",hash(proposal.get("basis"))).containsEntry("message",RowRefusal.message(STALE_PROOF));
    assertThat(next("reasonCode")).isEqualTo(STALE_PROOF);
    assertThat(next("actor")).isEqualTo("AGENT");
    assertThat(next("userMessage")).isEqualTo(RowRefusal.instruction(STALE_PROOF));
    assertThat(db.sql("select count(*)"+WORK).param("t",tenant).query(Integer.class).single()).isZero();
    assertThat(receipt(proposal).path("status").asText()).isEqualTo("SUCCEEDED");
    // The same proposal, checked again, goes on in the same practice.
    assertThat(csv.propose(()->user,scope,3,again(proposal))).containsEntry("state","PASS");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED").containsEntry("revision",2);
  }

  @Tag("columnAccess") @Tag("meanings") @Test void aProofOutOfDateNeverRefusesTheChoicesOfThePerson() {
    var review=meaningCard();
    var first=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var cmd=choice(review,true);
    submit(first,cmd);
    refuse(2,request->{ throw refusal(409,STALE_PROOF); });
    for (int i=0;i<3;i++) { wake(); csv.resumeOne(tenant); }
    var read=csv.read(user,id,practice);
    assertThat(read).containsEntry("state","STALE").containsEntry("revision",2);
    assertThat(((JsonNode)read.get("meaningChange")).at("/columns/1/optionId")).isEqualTo(cmd.at("/columns/1/optionId"));
    assertThat(count("csv_meaning_refusal")).isZero();
    // The open page learns why, instead of waiting for a check that has ended.
    assertThatThrownBy(()->csv.card(human,first,practice)).isInstanceOfSatisfying(DomainFailure.class,e->
        assertThat(e.properties()).containsEntry("state","STALE").containsEntry("message",RowRefusal.message(STALE_PROOF)));
  }

  private ObjectNode again(ObjectNode proposal) {
    var next=proposal.deepCopy().put("expectedVersion",3).put("commandKey",UUID.randomUUID().toString());
    next.withObject("/basis").put("revision",2);
    return next;
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"unexplained","correctable","attestation"})
  void anAnswerThatArrivesAfterANewProposalChangesNothing(String late) throws Exception {
    var proposal=firstMeaning();
    var asked=new CountDownLatch(1);
    var proceed=new CountDownLatch(1);
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    refuse(1,request->{
      if (calls.incrementAndGet()>1) throw refusal(400,"KEY_INCOMPLETE");
      asked.countDown();
      assertThat(proceed.await(30,TimeUnit.SECONDS)).isTrue();
      if ("attestation".equals(late)) return semantic.assess(tenant,request);
      throw refusal(400,"correctable".equals(late)?"GROUP_OVERLAP":null);
    });
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var slow=pool.submit(()->csv.propose(()->user,scope,1,proposal));
      try {
        assertThat(asked.await(20,TimeUnit.SECONDS)).isTrue();
        // The lease expires, another process gets the refusal and the person proposes again.
        due();
        csv.resumeOne(tenant);
        assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","STALE").containsEntry("version",3);
        refuse(2,request->{ throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null); });
        assertThat(csv.propose(()->user,scope,3,again(proposal))).containsEntry("state","VERIFYING").containsEntry("version",4);
      } finally { proceed.countDown(); }
      try { slow.get(30,TimeUnit.SECONDS); } catch (ExecutionException old) { /* The old command may only be told that it is old. */ }
    }
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING").containsEntry("version",4).containsEntry("revision",2);
    assertThat(db.sql("select attempts=1 and not paused"+WORK).param("t",tenant).query(Boolean.class).single()).isTrue();
    assertThat(count("csv_receipt")).isZero();
    refuse(0,request->null);
    due();
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED").containsEntry("revision",2);
  }

  @Tag("columnAccess") @Tag("meanings") @Test void aNewCatalogDuringTheWaitIsFollowedByTheSameProposal() {
    var proposal=firstMeaning();
    refuse(1,request->{ throw refusal(400,null); });
    csv.propose(()->user,scope,1,proposal);
    publish(null);
    // The command is still recorded, before and after the check follows the catalog.
    assertThat(receipt(proposal).path("status").asText()).isEqualTo("SUCCEEDED");
    for (int i=0;i<4;i++) { wake(); csv.resumeOne(tenant); }
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
    assertThat(((JsonNode)read.get("meaningRefresh")).path("originRevision").asInt()).isOne();
    assertThat(receipt(proposal).path("version").asInt()).isEqualTo(2);
  }

  @Tag("columnAccess") @Tag("meanings") @Test void aWithdrawnPermissionClosesTheWaitForGood() {
    var proposal=firstMeaning();
    refuse(1,request->{ throw refusal(400,null); });
    csv.propose(()->user,scope,1,proposal);
    // Denied, and nobody has withdrawn it: the practice waits and nothing is sent.
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    due();
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assessCsv(eq(tenant),any(),any());
    assertThatThrownBy(()->receipt(proposal)).isInstanceOf(SecurityException.class);
    when(archive.withdrawn(eq(tenant),eq("author"),anyString())).thenReturn(true);
    due();
    csv.resumeOne(tenant);
    refuse(0,request->null);
    restart();
    for (int i=0;i<3;i++) { wake(); csv.resumeOne(tenant); }
    verify(semantic,times(1)).assessCsv(eq(tenant),any(),any());
    assertThat(db.sql("select phase from ouf_onboarding.csv_transition where practice_id=:p order by version desc limit 1")
        .param("p",scope.practiceRef()).query(String.class).single()).isEqualTo("STALE");
    assertThat(count("csv_revision")).isOne();
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOf(SecurityException.class);
  }

  /** What the previous version left behind: the revision closed, without a reason and without any work. */
  private void closedByThePreviousVersion(ObjectNode proposal,String correction) {
    refuse(1,request->{ throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null); });
    csv.propose(()->user,scope,1,proposal);
    var p=scope.practiceRef();
    db.sql("update ouf_onboarding.onboarding_version set lock_version=3 where onboarding_version_id=:p").param("p",p).update();
    db.sql("insert into ouf_onboarding.csv_transition(practice_id,version,phase,revision,pin_version,correction) values(:p,3,'STALE',1,1,:c)")
        .param("p",p).param("c",correction).update();
    db.sql("insert into ouf_onboarding.csv_reconcile(practice_id,revision) values(:p,1)").param("p",p).update();
    db.sql("delete from ouf_onboarding.api_fetch_recovery where tenant_id=:t").param("t",tenant).update();
    refuse(0,request->null);
    // Another process starts on this database.
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"sweeps",new ConcurrentHashMap<>());
  }

  private static final String UNUSABLE="Il servizio di verifica non accetta questa proposta. Il file non è stato modificato. "
      +"L’agente deve correggere la proposta e presentare una nuova revisione.";

  @Tag("columnAccess") @Tag("meanings") @Test void practicesClosedByThePreviousVersionStartAgainOnce() throws Exception {
    var proposal=firstMeaning();
    closedByThePreviousVersion(proposal,UNUSABLE);
    assertThat(receipt(proposal).path("status").asText()).isEqualTo("SUCCEEDED");
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var jobs=pool.invokeAll(Collections.nCopies(2,(Callable<Void>)()->{ csv.resumeOne(tenant); return null; }));
      for (var job:jobs) job.get(30,TimeUnit.SECONDS);
    }
    for (int i=0;i<3;i++) { wake(); csv.resumeOne(tenant); }
    var read=csv.read(user,id,scope.practiceRef());
    // Verified, it goes to the person as after any automatic check. Nothing is approved here.
    assertThat(read).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
    // The caller checks that it is still its own proposal.
    var refresh=(JsonNode)read.get("meaningRefresh");
    assertThat(refresh.path("originRevision").asInt()).isOne();
    assertThat(refresh.path("originBasisHash").asText()).isEqualTo(hash(proposal.get("basis")));
    assertThat(refresh.at("/basis/plan")).isEqualTo(proposal.at("/basis/plan"));
    assertThat(refresh.get("retired")).isEmpty();
    assertThat(count("csv_revision")).isEqualTo(2);
    var receipt=receipt(proposal);
    assertThat(receipt.path("status").asText()).isEqualTo("SUCCEEDED");
    assertThat(receipt.path("version").asInt()).isEqualTo(2);
    assertThat(receipt.path("state").asText()).isEqualTo("VERIFYING");
    assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","VERIFYING").containsEntry("version",2);
    var other=proposal.deepCopy().put("commandKey",UUID.randomUUID().toString());
    assertThatThrownBy(()->csv.propose(()->user,scope,1,other)).isInstanceOf(DomainFailure.class);
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"withdrawn","denied","replaced text","corrected"})
  void whatWasClosedForAnotherReasonStaysClosed(String reason) {
    var proposal=firstMeaning();
    closedByThePreviousVersion(proposal,"replaced text".equals(reason)?"La verifica si è fermata: l’autorizzazione all’analisi è stata revocata o annullata.":UNUSABLE);
    if ("withdrawn".equals(reason)) when(archive.withdrawn(eq(tenant),eq("author"),anyString())).thenReturn(true);
    if ("denied".equals(reason)) doThrow(new SecurityException()).when(archive)
        .tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    if ("corrected".equals(reason)) csv.propose(()->user,scope,3,again(proposal));
    for (int i=0;i<3;i++) { wake(); csv.resumeOne(tenant); }
    boolean corrected="corrected".equals(reason);
    verify(semantic,times(corrected?2:1)).assessCsv(eq(tenant),any(),any());
    assertThat(count("csv_revision")).isEqualTo(corrected?2:1);
  }

  @Test @Tag("beforePin") void coverageRefusalKeepsTheOriginalAndAdvancesTheRevision() throws Exception {
    var proposal=jointProposal();
    var rejected=SourceApiService.failure(HttpStatus.CONFLICT,"CODELIST_EXCHANGE_REJECTED",false);
    rejected.initCause(refusal(400,"CODELIST_COVERAGE"));
    doThrow(rejected).when(semantic).codelistCsv(eq(tenant),any(),any());
    when(semantic.assessCsv(eq(tenant),any(),any()))
        .thenThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60)));
    assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","VERIFYING");
    assertThat(db.sql("""
        select basis::jsonb#>>'{plan,leaves,1,reader}' from ouf_onboarding.csv_revision
        where practice_id=:p and revision=1
        """).param("p",scope.practiceRef()).query(String.class).single()).isEqualTo("IDENTITY");
    assertThat(count("csv_pending_verification")).isZero();
  }

  @Test @Tag("beforePin") void vocabularyRefusedWithoutAReasonRecordsNothingAndMayBeSentAgain() throws Exception {
    var proposal=jointProposal(true);
    var rejected=SourceApiService.failure(HttpStatus.CONFLICT,"CODELIST_EXCHANGE_REJECTED",false);
    doThrow(rejected).when(semantic).codelistCsv(eq(tenant),any(),any());
    for (int i=0;i<2;i++) assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOfSatisfying(DomainFailure.class,e->{
      assertThat(e.status().value()).isEqualTo(503);
      assertThat(e.code()).isEqualTo("CSV_SERVICE_WAIT");
      assertThat(e.properties()).containsEntry("retryable",true).containsKey("retryAfter");
    });
    assertThat(count("csv_revision")+count("row_csv_binding")+count("csv_pending_verification")).isZero();
    // The same exchange, with a reason that the agent can correct.
    var explained=SourceApiService.failure(HttpStatus.CONFLICT,"CODELIST_EXCHANGE_REJECTED",false);
    explained.initCause(refusal(400,"CODELIST_PERIOD"));
    doThrow(explained).when(semantic).codelistCsv(eq(tenant),any(),any());
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOf(RowCsvPractice.InvalidPlan.class).hasMessage("CODELIST_PERIOD");
    var outdated=SourceApiService.failure(HttpStatus.CONFLICT,"CODELIST_EXCHANGE_REJECTED",false);
    outdated.initCause(refusal(409,STALE_PROOF));
    doThrow(outdated).doThrow(explained).when(semantic).codelistCsv(eq(tenant),any(),any());
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOf(RowCsvPractice.InvalidPlan.class).hasMessage(STALE_PROOF);
    when(archive.withdrawn(eq(tenant),eq("author"),anyString())).thenReturn(true);
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isSameAs(explained);
    assertThat(count("csv_revision")).isZero();
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"denied","malformed","silent"})
  void unreadableAnswersKeepTheSelectionWaiting(String answer) {
    var review=meaningCard();
    var first=(UUID)review.get("challengeId");
    var cmd=choice(review,true);
    submit(first,cmd);
    refuse(2,request->{
      if ("denied".equals(answer)) throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null);
      if ("malformed".equals(answer)) throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null);
      return JSON.createObjectNode().put("state","PASS");
    });
    for (int i=0;i<3;i++) {
      due();
      csv.resumeOne(tenant);
      assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING").containsEntry("revision",2);
      assertThat(db.sql("select not paused and retry_at>clock_timestamp()"+WORK).param("t",tenant).query(Boolean.class).single()).isTrue();
    }
    refuse(0,request->null);
    due();
    csv.resumeOne(tenant);
    assertThat(submit(first,cmd)).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
  }

  @Test @Tag("columnAccess") @Tag("meanings") void twoWorkersReturnOnceFromARefusal() throws Exception {
    var review=meaningCard();
    submit((UUID)review.get("challengeId"),choice(review,true));
    var asked=new CountDownLatch(1);
    var proceed=new CountDownLatch(1);
    refuse(2,request->{
      asked.countDown();
      assertThat(proceed.await(20,TimeUnit.SECONDS)).isTrue();
      throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
    });
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var slow=pool.submit(()->csv.resumeOne(tenant));
      assertThat(asked.await(20,TimeUnit.SECONDS)).isTrue();
      // The lease expires while the first worker is still waiting for its answer.
      due();
      proceed.countDown();
      var quick=pool.submit(()->csv.resumeOne(tenant));
      slow.get(30,TimeUnit.SECONDS);
      quick.get(30,TimeUnit.SECONDS);
    }
    for (int i=0;i<4;i++) { wake(); csv.resumeOne(tenant); }
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","IN_REVIEW").containsEntry("revision",3);
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_revision where practice_id=:p").param("p",scope.practiceRef())
        .query(Integer.class).single()).isEqualTo(3);
  }

  private void publish(String changed) {
    changedTerm=changed;
    var publication=UUID.randomUUID().toString();
    var manifest=vector.withObject("/rounds/0/callback/manifest").put("publicationSetId",publication);
    var catalog=release.catalog().<ObjectNode>deepCopy().put("publicationSetId",publication).put("hash",hash(manifest));
    release=new RowSemantic.Release(catalog,JSON.getNodeFactory().textNode("new-generation"));
    doReturn(release).when(semantic).catalog(tenant);
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"draft","same","changed","unselected","expiry"})
  void openMeaningCardFollowsReplacement(String scenario) {
    var review=meaningCard();
    var old=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    boolean lost="changed".equals(scenario);
    var cmd=choice(review,lost);
    if ("draft".equals(scenario)) {
      cmd.put("complete",false);
      cmd.withArray("columns").remove(0);
    }
    submit(old,cmd);
    csv.resumeOne(tenant);
    var current=(UUID)csv.read(user,id,practice).get("challengeId");
    boolean expiry="expiry".equals(scenario);
    boolean removed=lost || "unselected".equals(scenario);
    if (expiry) {
      db.sql("update ouf_onboarding.approval_challenge set expires_at=clock_timestamp() where challenge_id=:c")
          .param("c",current).update();
    } else {
      publish(removed?"urn:link":null);
      csv.invalidate(worker(RowModelService.INVALIDATE),release);
    }
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    var next=csv.read(user,id,practice);
    assertThat(next).containsEntry("state","IN_REVIEW");
    var replacement=(UUID)next.get("challengeId");
    assertThat(replacement).isNotNull().isNotEqualTo(current);
    assertThatThrownBy(()->csv.card(human,current,practice)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.properties()).containsEntry("replacementChallengeId",replacement));
    var card=csv.card(human,replacement,practice);
    var choices=(JsonNode)card.get("meaningReview");
    assertThat(choices.path("settled").asBoolean()).isEqualTo(!lost && !"draft".equals(scenario));
    assertThat(choices.at("/columns/1/options").size()).isEqualTo(removed?1:2);
    assertThat(choices.at("/columns/1/catalogChanged").asBoolean()).isEqualTo(removed);
    assertThat(choices.at("/columns/0/choice").isNull()).isEqualTo("draft".equals(scenario));
    assertThat(choices.at("/columns/1/choice").isNull()).isEqualTo(lost);
    assertThat(((JsonNode)card.get("rowModel")).get("catalog")).isEqualTo(release.catalog());
    if (lost || "draft".equals(scenario)) {
      assertThat(next).doesNotContainKey("meaningChange");
      var refresh=(JsonNode)next.get("meaningRefresh");
      // The recheck starts again from the proposal that the caller knows, not from a lost selection.
      if (lost) assertThat(refresh.at("/basis/plan")).isEqualTo(proposal(0).at("/basis/plan"));
      assertThat(refresh.get("originRevision").asInt()).isOne();
      assertThat(refresh.get("revision")).isEqualTo(JSON.valueToTree(next.get("revision")));
      assertThat(refresh.get("originBasisHash").asText()).isEqualTo(hash(proposal(0).get("basis")));
      assertThat(refresh.get("basisHash").asText()).isEqualTo(hash(refresh.get("basis")));
      assertThat(refresh.at("/basis/catalog")).isEqualTo(proposal(0).at("/basis/catalog"));
      var retired=JSON.createArrayNode();
      if (removed) retired.addObject().put("ordinal",1).putArray("optionIds").add(offerSet.at("/columns/1/options/1/optionId"));
      assertThat(refresh.get("retired")).isEqualTo(retired);
    } else if (expiry) assertThat(next).doesNotContainKeys("meaningChange","meaningRefresh");
    else assertThat(next).containsKey("meaningChange").doesNotContainKey("meaningRefresh");
    if ("changed".equals(scenario)) {
      assertThatThrownBy(()->csv.decide(human,replacement,practice,"confirm",
          new Decision((String)next.get("configurationHash"),(int)next.get("version")),"test"))
          .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo(RowCsvMeanings.REQUIRED));
      // The recheck has already verified the original proposal, so choosing it needs no other verification.
      assertThat(submit(replacement,choice(next,false))).containsEntry("state","IN_REVIEW");
      csv.resumeOne(tenant);
      assertThat(JSON.valueToTree(csv.read(user,id,practice)).at("/meaningReview/settled").asBoolean()).isTrue();
    }
  }

  // Reviews of this tenant that no longer belong to an active source: none of them can be reopened.
  private List<UUID> unavailableReviews(int count) {
    var ids=new ArrayList<UUID>();
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      for (int i=0;i<count;i++) {
        var copy=UUID.randomUUID();
        ids.add(copy);
        var changed=JSON.createObjectNode().put("practice_id",copy.toString()).put("onboarding_version_id",copy.toString())
            .put("source_id",copy.toString()).put("asset_id",copy.toString()).put("profile_id",copy.toString()).put("command_key",copy.toString())
            .put("challenge_id",UUID.randomUUID().toString()).put("csrf_hash",copy.toString()).put("status","CREATED")
            .put("expires_at",java.time.Instant.now().minusSeconds(86400-i).toString());
        for (var table:List.of("onboarding_version","csv_practice","csv_transition","csv_revision","approval_challenge")) {
          var fields=changed.deepCopy();
          if (!"approval_challenge".equals(table)) fields.remove(List.of("status","expires_at"));
          var key=Set.of("onboarding_version","approval_challenge").contains(table)?"onboarding_version_id":"practice_id";
          db.sql("insert into ouf_onboarding."+table+" select n.* from ouf_onboarding."+table+" o, lateral "
              +"jsonb_populate_record(o,cast(:x as jsonb)) n where o."+key+"=:p").param("x",canonical(fields))
              .param("p",scope.practiceRef()).update();
        }
      }
    });
    return ids;
  }

  private void expireReview() {
    db.sql("update ouf_onboarding.approval_challenge set expires_at=clock_timestamp() where onboarding_version_id=:p and status='CREATED'")
        .param("p",scope.practiceRef()).update();
  }

  // A read could reopen the review by itself: look only at what the worker stored.
  private Object challenge() {
    return db.sql("select challenge_id from ouf_onboarding.approval_challenge where onboarding_version_id=:p order by config_revision desc limit 1")
        .param("p",scope.practiceRef()).query(UUID.class).single();
  }

  private Map<Integer,Long> reopenings() {
    var result=new TreeMap<Integer,Long>();
    db.sql("select attempts,count(*) n from ouf_onboarding.csv_review_reopen w join ouf_onboarding.csv_practice p using(practice_id) "
        +"where p.tenant_id=:t group by attempts").param("t",tenant).query((org.springframework.jdbc.core.RowCallbackHandler)
            r->result.put(r.getInt(1),r.getLong(2)));
    return result;
  }

  @Tag("columnAccess") @Tag("meanings") @Test void reviewsThatCannotReopenNeverHoldBackTheOthers() throws Exception {
    var old=meaningCard().get("challengeId");
    int count=20;
    unavailableReviews(count);
    expireReview();
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    var next=challenge();
    assertThat(next).isNotNull().isNotEqualTo(old);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","IN_REVIEW").containsEntry("humanReviewPending",true);
    // Each failure waits, even after a restart: the wait is stored.
    assertThat(reopenings()).isEqualTo(Map.of(1,(long)count));
    csv.resumeOne(tenant);
    assertThat(reopenings()).isEqualTo(Map.of(1,(long)count));
    // Every wait ends together, before this review expires again: the turn still arrives.
    for (int turn=2;turn<8;turn++) {
      db.sql("update ouf_onboarding.csv_review_reopen set retry_at=clock_timestamp()").update();
      expireReview();
      old=next;
      csv.resumeOne(tenant);
      csv.resumeOne(tenant);
      next=challenge();
      assertThat(next).isNotNull().isNotEqualTo(old);
      assertThat(reopenings()).isEqualTo(Map.of(Math.min(5,turn),(long)count));
    }
    assertThat(db.sql("select max(extract(epoch from retry_at-clock_timestamp()))::int from ouf_onboarding.csv_review_reopen")
        .query(Integer.class).single()).isBetween(880,900);
  }

  @Tag("columnAccess") @Tag("meanings") @Test void aReviewReopensByItselfWhenItsObstacleEnds() throws Exception {
    var old=meaningCard().get("challengeId");
    expireReview();
    java.util.function.Consumer<String> source=state->db.sql("update ouf_onboarding.source set status=:s where source_id=:i")
        .param("s",state).param("i",id).update();
    var active=db.sql("select status from ouf_onboarding.source where source_id=:i").param("i",id).query(String.class).single();
    source.accept("DISABLED");
    csv.resumeOne(tenant);
    assertThat(reopenings()).isEqualTo(Map.of(1,1L));
    source.accept(active);
    csv.resumeOne(tenant);
    assertThat(challenge()).isEqualTo(old);
    db.sql("update ouf_onboarding.csv_review_reopen set retry_at=clock_timestamp()").update();
    csv.resumeOne(tenant);
    assertThat(challenge()).isNotNull().isNotEqualTo(old);
    assertThat(reopenings()).isEmpty();
  }

  @Tag("columnAccess") @Tag("meanings") @Test void simultaneousWorkersReopenEachReviewOnce() throws Exception {
    var old=meaningCard().get("challengeId");
    unavailableReviews(20);
    expireReview();
    try (var pool=java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var start=new java.util.concurrent.CountDownLatch(1);
      var work=new ArrayList<java.util.concurrent.Future<?>>();
      for (int i=0;i<4;i++) work.add(pool.submit(()->{ start.await(); csv.resumeOne(tenant); csv.resumeOne(tenant); return null; }));
      start.countDown();
      for (var one:work) one.get(60,java.util.concurrent.TimeUnit.SECONDS);
    }
    assertThat(challenge()).isNotNull().isNotEqualTo(old);
    assertThat(db.sql("select count(*) from ouf_onboarding.approval_challenge where onboarding_version_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isEqualTo(2);
    assertThat(reopenings()).isEqualTo(Map.of(1,20L));
  }

  private RowCsvAccess.Command selection(Map<String,Object> card,List<Integer> open) {
    return new RowCsvAccess.Command((String)card.get("configurationHash"),(int)card.get("version"),
        UUID.randomUUID(),open,List.of());
  }

  @Test @Tag("columnAccess") void pinKeepsCreationPolicyWhenDisabled() {
    assertThat(pin.path("accessPolicyRef").textValue()).isEqualTo("urn:ouf:csv:access:v1");
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",false);
    assertThat(csv.pin(mcp(),()->user,profile,1)).isEqualTo(CodelistChatProjection.csvPin(pin,source,null,Map.of()));
  }

  @Test void newPinKeepsRestrictedDefaultsWhenColumnEditingIsEnabledLater() {
    assertThat(pin.path("accessPolicyRef").textValue()).isEqualTo(RowV2.CSV_POLICY);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",true);
    assertThat(csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).required("pin")).isEqualTo(pin);
    assertThat(csv.pin(mcp(),()->user,profile,1)).isEqualTo(CodelistChatProjection.csvPin(pin,source,null,Map.of()));
  }

  @Test @Tag("columnAccess") void firstProposalCannotOmitEveryPolicy() {
    var p=proposal(0);
    for (var leaf:p.at("/basis/plan/leaves")) {
      ((ObjectNode)leaf).put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON).remove("policyRef");
    }
    assertThatThrownBy(()->csv.propose(()->user,scope,1,p)).isInstanceOf(SecurityException.class);
    verify(semantic,never()).assess(eq(tenant),any());
  }

  @Test @Tag("columnAccess") void storedAccessKeepsVerifiedAndProposalOriginsSeparate() throws Exception {
    var review=controlledCard();
    var practice=scope.practiceRef();
    var cmd=selection(review,List.of(1));
    // Seed immutable history across a correction, independently of Semantic's receipt service.
    var prior=new RowCsvSemanticFixture().real.put("revision",2);
    RowCsvAccessTest.restrict(prior);
    var proposal=prior.deepCopy();
    CodelistPractice.reset(proposal);
    proposal.set("source",CodelistChatProjection.source(prior.get("source")));
    RowCsvReaderBinding.references(proposal);
    assertThat(hash(proposal)).isNotEqualTo(hash(prior));
    var corrected=prior.deepCopy().put("revision",3);
    corrected.withObject("/plan/change").put("previousRevision",2).put("previousBasisHash",hash(prior));
    var sent=proposal.deepCopy().put("revision",3);
    sent.withObject("/plan/change").put("previousRevision",2).put("previousBasisHash",hash(proposal));
    var opened=RowCsvAccess.revise(corrected,cmd,JSON.createObjectNode());
    var expected=RowCsvAccess.revise(sent,cmd,JSON.createObjectNode());
    for (var pair:List.of(List.of(prior,proposal),List.of(corrected,sent),List.of(opened,expected))) {
      int revision=pair.getFirst().required("revision").intValue();
      db.sql("""
          insert into ouf_onboarding.csv_revision(practice_id,revision,expected_version,pin_version,tenant_id,
              issuer,subject_id,command_key,request_hash,basis,evidence_hash,proposal_hash)
          select practice_id,:r,:v,pin_version,tenant_id,issuer,subject_id,:key,:hash,:basis,evidence_hash,:proposal
            from ouf_onboarding.csv_revision where practice_id=:p and revision=1
          """).param("p",practice).param("r",revision).param("v",revision*3)
          .param("key",UUID.randomUUID()).param("hash",hash(pair.getFirst())).param("basis",canonical(pair.getFirst()))
          .param("proposal",hash(pair.getLast())).update();
    }
    db.sql("""
        insert into ouf_onboarding.csv_access_command(tenant_id,issuer,subject_id,command_key,request_hash,
          practice_id,challenge_id,from_revision,revision,origin_revision,origin_basis_hash,open_ordinals,checked_ordinals)
        values(:t,:i,:s,:k,:hash,:p,:c,3,4,3,:origin,'[1]','[]')
        """).param("t",tenant).param("i",human.issuer()).param("s",human.subjectId()).param("k",cmd.key())
        .param("hash",hash(JSON.valueToTree(cmd))).param("p",practice).param("c",review.get("challengeId"))
        .param("origin",hash(corrected)).update();
    var internal=csv.accessRevision(practice,4,false).orElseThrow();
    RowCsvAccess.checkRevision(corrected,internal,opened);
    assertThat(csv.accessProposalHash(practice,internal,cmd,opened)).isEqualTo(hash(expected));
    var external=csv.accessRevision(practice,4,true).orElseThrow();
    assertThat(external.required("originBasisHash").asText()).isEqualTo(hash(sent));
    assertThat(csv.accessRevision(practice,4,true)).contains(external);
    assertThatThrownBy(()->csv.accessProposalHash(practice,external,cmd,opened)).hasMessage("CODELIST_PIN");
  }

  @Test @Tag("columnAccess") void accessAfterMcpCorrectionHasANewPredecessor() {
    var first=controlledCard();
    var practice=scope.practiceRef();
    var decision=JSON.convertValue(((ObjectNode)vector.get("changes")).deepCopy()
        .put("configurationHash",(String)first.get("configurationHash")),Decision.class);
    csv.decide(human,(UUID)first.get("challengeId"),practice,"changes",decision,"test");
    RowCsvAccessTest.restrict((ObjectNode)vector.at("/rounds/1/proposal/basis"));
    var corrected=proposal(1);
    csv.propose(()->user,scope,5,corrected);
    var binding=new RowModelBinding(RowV2.CONTRACT,corrected.get("batchId").asText(),scope.analysisId().toString());
    var prepare=new Prepare(id,practice,7,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
    var second=csv.prepare(user,prepare,hash(JSON.valueToTree(prepare)));
    var challenge=(UUID)second.get("challengeId");
    // This successor came from a new proposal, not an access command on the first card.
    var at=db.sql("select min(recorded_at) from ouf_onboarding.csv_transition where practice_id=:p and version>:v")
        .param("p",practice).param("v",(int)first.get("version")).query(java.time.OffsetDateTime.class).single().toInstant().toString();
    assertThat(stale((UUID)first.get("challengeId"))).isEqualTo(Map.of("closed",Map.of("reason","REPLACED","at",at)));
    var edit=selection(second,List.of(1));
    csv.access(human,challenge,practice,edit);
    csv.resumeOne(tenant);
    var third=csv.access(human,challenge,practice,edit);
    assertThat(third).containsEntry("revision",3);
    var card=csv.card(human,(UUID)third.get("challengeId"),practice);
    assertThat(((JsonNode)card.get("rowModel")).path("plan").has("change")).isFalse();
    var origin=(JsonNode)csv.read(user,id,practice).get("accessRevision");
    assertThat(origin.path("originRevision").asInt()).isEqualTo(2);
    assertThat(origin.path("originBasisHash").asText()).isEqualTo(hash(corrected.get("basis")));
  }

  @Test @Tag("columnAccess") void localKeyDoesNotConsumeDraftAndRecoversOnTheSameCommand() {
    var basis=(ObjectNode)vector.at("/rounds/0/proposal/basis");
    RowCsvAccessTest.restrict(basis);
    ((ObjectNode)basis.at("/evidence/0")).put("detail",pin.get("fileHash").asText());
    var proof=((com.fasterxml.jackson.databind.node.ArrayNode)vector.at("/rounds/0/callback/model/result/rules"));
    proof.addObject().put("code","RECORD_CLASS").put("owner","SEMANTIC").put("phase","ROW")
        .put("status","PASS").put("severity","INFO").putArray("proof").add("file");
    ((ObjectNode)proof.get(1)).putArray("fields");
    var key=(ObjectNode)basis.at("/plan/leaves/0/target");
    key.put("role","LOCAL_KEY").remove("propertyIri");
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal(0))).isInstanceOf(IllegalArgumentException.class);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"localKey",true);
    key.putNull("propertyIri");
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal(0))).hasMessage("CSV_LOCAL_KEY_INVALID");
    key.remove("propertyIri");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("version",1);
    verify(semantic,never()).assess(eq(tenant),any());
    var review=controlledCard();
    var old=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var first=csv.card(human,old,practice);
    assertThat(first).containsEntry("localKeyEnabled",true);
    assertThat(first.get("configuration").toString()).doesNotContain("urn:fixture:prisma:sigla");
    assertThatThrownBy(()->csv.access(human,old,practice,selection(review,List.of(0))))
        .hasMessage(RowV2.INVALID_SELECTION);
    var edit=selection(review,List.of(1));
    csv.access(human,old,practice,edit);
    doThrow(transientFailure()).when(semantic).catalog(tenant);
    csv.resumeOne(tenant);
    assertThat(csv.access(human,old,practice,edit)).containsEntry("state","VERIFYING");
    doReturn(release).when(semantic).catalog(tenant);
    due();
    csv.resumeOne(tenant);
    var current=csv.access(human,old,practice,edit);
    assertThat(current).containsEntry("revision",2).containsEntry("version",7);
    var next=(UUID)current.get("challengeId");
    var model=(JsonNode)csv.card(human,next,practice).get("rowModel");
    assertThat(model.at("/plan/leaves/0")).isEqualTo(basis.at("/plan/leaves/0"));
    assertThat(model.at("/plan/leaves/1/dataAccessLabel").asText()).isEqualTo("OPEN");
    assertThatThrownBy(()->csv.card(human,old,practice)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
    var limit=java.time.Instant.now().plusSeconds(7200).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    csv.decide(human,next,practice,"confirm",new Decision((String)current.get("configurationHash"),7,null,null,null,
        JSON.getNodeFactory().textNode(limit.toString())),"test");
    assertThat(db.sql("select consent_until from ouf_onboarding.approval_decision where challenge_id=:c")
        .param("c",next).query(java.sql.Timestamp.class).single().toInstant()).isEqualTo(limit);
    verify(semantic,times(2)).assess(eq(tenant),any());
  }

  @Test void accessIsOffByDefault() {
    var p=proposal(0);
    // RESTRICTED is mandatory even with editing disabled. Only THS may originate OPEN.
    for (var leaf:p.at("/basis/plan/leaves")) {
      assertThat(leaf.path("policyRef").asText()).isEqualTo(RowV2.CSV_POLICY);
      assertThat(leaf.path("dataAccessLabel").asText()).isEqualTo("RESTRICTED");
    }
    p.withObject("/basis/plan/leaves/1").put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    assertThatThrownBy(()->csv.propose(()->user,scope,1,p)).isInstanceOf(SecurityException.class);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","PINNED").containsEntry("version",1);
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_revision where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
    verify(semantic,never()).assessCsv(anyString(),any(),any());

    var command=checkedPractice();
    var review=csv.prepare(user,command,hash(JSON.valueToTree(command)));
    var challenge=(UUID)review.get("challengeId");
    var card=csv.card(human,challenge,scope.practiceRef());
    assertThat(card).containsEntry("columnAccess",false).containsEntry("rowModel",callback(0).required("model"));
    assertThatThrownBy(()->csv.access(human,challenge,scope.practiceRef(),selection(review,List.of(1))))
        .isInstanceOf(SecurityException.class);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","IN_REVIEW").containsEntry("revision",1);
  }

  // As the THS sends it: the columns that the page has shown together with the row.
  private Decision approval(Map<String,Object> review,Integer... shown) {
    var body=JSON.createObjectNode().put("configurationHash",(String)review.get("configurationHash"))
        .put("expectedVersion",(int)review.get("version")).putNull("consentExpiresAt");
    if (shown!=null) body.set("shownLinkOrdinals",JSON.valueToTree(shown));
    try {
      return new com.fasterxml.jackson.databind.ObjectMapper()
          .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false)
          .treeToValue(body,Decision.class);
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new IllegalStateException(invalid); }
  }

  /** A row with one linked column, verified with the given columns made public. */
  private Map<String,Object> linkedCard(List<Integer> open) {
    RowCsvAccessTest.link((ObjectNode)vector.at("/rounds/0/proposal/basis"));
    var review=controlledCard();
    var edit=selection(review,open);
    csv.access(human,(UUID)review.get("challengeId"),scope.practiceRef(),edit);
    csv.resumeOne(tenant);
    return csv.access(human,(UUID)review.get("challengeId"),scope.practiceRef(),edit);
  }

  private void linksSwitch(boolean on) {
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"linksChoice",on);
  }

  private void linksChanged(PrincipalContext person,Map<String,Object> review,Integer... shown) {
    assertThatThrownBy(()->csv.decide(person,(UUID)review.get("challengeId"),scope.practiceRef(),"confirm",approval(review,shown),"test"))
        .isInstanceOfSatisfying(DomainFailure.class,e->{
          assertThat(e.status().value()).isEqualTo(412);
          assertThat(e.code()).isEqualTo("THS_REVIEW_STALE_CARD");
          assertThat(e.properties()).containsEntry("linksChanged",true);
        });
    assertThat(db.sql("select count(*) from ouf_onboarding.approval_decision where onboarding_version_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
  }

  private ObjectNode compiled() {
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    execution(channel).resume();
    phase("PREFLIGHT");
    return executionDocument("candidate");
  }

  private static final String KM="!KEY_MISSING",KR="!KEY_REPEATED",CC="!COLUMN_COUNT",HR="!HEADER_REPEATED";

  private JsonNode outcome() {
    return JSON.valueToTree(db.sql("""
        select outcome_hash,row_count,entered_rows,held_rows from ouf_onboarding.csv_row_outcome where practice_id=:p
        order by revision desc limit 1
        """).param("p",scope.practiceRef()).query().singleRow());
  }

  /** What the chat reads about the rows, as it leaves this module. */
  private JsonNode told() { return JSON.valueToTree(csv.read(user,id,scope.practiceRef()).get("rowOutcome")); }

  /** The good rows of a file with defects reach the candidate, and the plan that was approved is the one proposed. */
  // New service and recovery, same persisted records. Drop all cached file readings.
  private RowCsvPractice restartedPractice() {
    var service=new RowCsvPractice(db,transactions,files,onboarding,semantic,archive,grants,
        new SourceApiRecovery(db,transactions,grants),storage);
    beans.autowireBean(service);
    org.springframework.test.util.ReflectionTestUtils.setField(service,"execution",
        org.springframework.test.util.ReflectionTestUtils.getField(csv,"execution"));
    org.springframework.test.util.ReflectionTestUtils.setField(service,"readings",RowCsvReadings.none());
    org.springframework.test.util.ReflectionTestUtils.setField(service,"columnAccess",
        org.springframework.test.util.ReflectionTestUtils.getField(csv,"columnAccess"));
    return service;
  }

  private ObjectNode resume(RowCsvPractice service,JsonNode reply) {
    var args=reply.requiredAt("/resume/arguments");
    var out=CodelistChatProjection.workflow(service.read(user,args.required("sourceId").asText(),
        UUID.fromString(args.required("onboardingVersionId").asText())));
    for (String field:List.of("sourceId","practiceRef","revision","profileHash","basisHash","receiptRef"))
      assertThat(out.required(field)).as(field).isEqualTo(reply.required(field));
    return out;
  }

  private void changedFile(Runnable decide) {
    String ref="object://staging/"+asset;
    var original=store.get(ref);
    var changed=original.clone();
    changed[changed.length-2]^=1;
    when(store.get(ref)).thenReturn(changed);
    try {
      assertThatThrownBy(decide::run).isInstanceOfSatisfying(DomainFailure.class,failure->{
        assertThat(failure.code()).isEqualTo("CSV_FILE_CHANGED");
        assertThat(failure.getMessage()).contains("file originale");
      });
    } finally { when(store.get(ref)).thenReturn(original); }
  }

  @Test @Tag("columnAccess") @Tag("waitingRows") void partialQuarantineContinuesAfterRestart() {
    controlledCard();
    var before=CodelistChatProjection.workflow(csv.read(user,id,scope.practiceRef()));
    assertThat(before.at("/rowOutcome/status").asText()).isEqualTo("PARTIAL");
    assertThat(before.path("challengeStatus").asText()).isEqualTo("CREATED");
    var practice=UUID.fromString(before.required("practiceRef").asText());
    var challenge=UUID.fromString(java.net.URI.create(before.requiredAt("/next/human/reviewUrl").asText()).getQuery().substring(10));
    var fresh=restartedPractice();
    var page=fresh.card(human,challenge,practice);
    assertThat(page.get("lockVersion")).isEqualTo(before.get("version").asInt());
    var command=approval(Map.of("configurationHash",page.get("configuration_hash"),"version",page.get("lockVersion")));
    Runnable approve=()->fresh.decide(human,challenge,practice,"confirm",command,"test");
    changedFile(approve);
    assertThat(resume(fresh,before).path("challengeStatus").asText()).isEqualTo("CREATED");
    approve.run();
    var after=resume(restartedPractice(),before);
    assertThat(after.path("challengeStatus").asText()).isEqualTo("CONFIRMED");
    assertThat(after.at("/next/action").asText()).isEqualTo("POLL");
    assertThatThrownBy(approve::run).isInstanceOf(DomainFailure.class);
    assertThat(count("csv_execution")).isOne();
  }

  private void visibleAnomaliesContinueAfterRestart() {
    var before=CodelistChatProjection.workflow(csv.read(user,id,scope.practiceRef()));
    assertThat(before.at("/loadOutcome/hasUnreadable").asBoolean()).isTrue();
    assertThat(before.path("terminal").asBoolean()).isFalse();
    assertThat(before.path("challengeStatus").asText()).isEqualTo("CONFIRMED");
    var practice=UUID.fromString(before.required("practiceRef").asText());
    var challenge=UUID.fromString(java.net.URI.create(before.required("reviewUrl").asText()).getQuery().substring(10));
    var fresh=restartedPractice();
    var page=JSON.<JsonNode>valueToTree(fresh.card(human,challenge,practice)).required("progress");
    int version=page.required("version").asInt(), revision=page.required("revision").asInt();
    var lot=UUID.fromString(page.required("outcomeReceiptRef").asText());
    assertThatThrownBy(()->fresh.continueVisible(user,challenge,practice,version,revision,lot)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->fresh.continueVisible(human,challenge,practice,version,revision+1,lot)).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->fresh.continueVisible(human,challenge,practice,version,revision,UUID.randomUUID())).isInstanceOf(DomainFailure.class);
    Runnable proceed=()->fresh.continueVisible(human,challenge,practice,version,revision,lot);
    changedFile(proceed);
    assertThat(count("csv_anomaly_review")).isZero();
    proceed.run();
    var next=restartedPractice();
    next.continueVisible(human,challenge,practice,version,revision,lot);
    assertThat(count("csv_anomaly_review")).isOne();
    var after=resume(next,before);
    for (String field:List.of("outcomeReceiptRef","publicationRef","loadOutcome","challengeStatus"))
      assertThat(after.required(field)).isEqualTo(before.required(field));
    assertThat(after.required("terminal").asBoolean()).isTrue();
    assertThat(after.at("/next/action").asText()).isEqualTo("DONE");
    assertThat(after.has("reviewUrl")).isFalse();
  }

  @Test @Tag("columnAccess") @Tag("waitingRows") void goodRowsReachTheCandidateAndTheOthersWait() {
    var review=controlledCard();
    assertThat(outcome().path("entered_rows").asInt()).isEqualTo(5);
    assertThat(outcome().path("held_rows").asInt()).isEqualTo(8);
    // Exact counts stay with the owner. The chat receives only the decision summary.
    var practice=scope.practiceRef();
    var challenge=(UUID)review.get("challengeId");
    assertThat(csv.read(user,id,practice)).doesNotContainKeys("heldRows","rowCount");
    assertThat(outcome().path("row_count").asInt()).isEqualTo(13);
    assertThat(told().path("held").asInt()).isEqualTo(8);
    var told=told();
    assertThat(told).isEqualTo(parse("""
        {"contract":"ouf.csv-row-outcome.v1","rows":13,"entered":5,"held":8,"identicalCopies":0,"notRecords":0,"excluded":0,
         "reasons":[{"code":"KEY_REPEATED","count":4},{"code":"COLUMN_COUNT","count":2},{"code":"HEADER_REPEATED","count":1},
           {"code":"KEY_MISSING","count":1}],"questionCount":0,"questions":[]}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertThat(csv.card(human,challenge,practice).get("rowCounts")).isEqualTo(parse("""
        {"rows":13,"entered":5,"held":8,"excluded":0,"codes":{"!COLUMN_COUNT":2,"!HEADER_REPEATED":1,"!KEY_MISSING":1,"!KEY_REPEATED":4}}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    for (var chatbot:List.of(user)) assertThatThrownBy(()->csv.rowSheet(chatbot,challenge,practice,null)).isInstanceOf(SecurityException.class);
    var before=csv.rowSheet(human,challenge,practice,null);
    var list=csv.rowList(human,challenge,practice);
    assertThat(before.get("editable").asBoolean()).isFalse(); // This card has no meanings to choose, and the choices follow them.
    assertThat(new String(list,java.nio.charset.StandardCharsets.UTF_8).lines().count()).isEqualTo(9);
    assertThat(csv.decide(human,(UUID)review.get("challengeId"),scope.practiceRef(),"confirm",approval(review),"test"))
        .containsEntry("state","APPROVED");
    var candidate=compiled();
    assertThat(candidate.at("/asset/rowGroups")).isEqualTo(JSON.valueToTree(
        List.of("all","all",KM,KR,"all",KR,CC,HR,"all",CC,KR,KR,"all")));
    assertThat(candidate.get("asset").size()).isEqualTo(4);
    assertThat(candidate.at("/evidence/model/plan")).isEqualTo(proposal(0).at("/basis/plan"));
    // The same list after the approval.
    restart();
    assertThat(csv.rowSheet(human,challenge,practice,null)).isEqualTo(before);
    assertThat(csv.rowList(human,challenge,practice)).isEqualTo(list);
    assertThat(csv.read(user,id,practice)).doesNotContainKeys("heldRows","rowCount");
    assertThat(outcome().path("row_count").asInt()).isEqualTo(13);
    assertThat(told().path("held").asInt()).isEqualTo(8);
    assertThat(told()).isEqualTo(told);
  }

  private void rowNumbers(boolean enabled) {
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"rowNumbers",enabled);
  }

  private ObjectNode withoutKey() {
    var basis=(ObjectNode)vector.at("/rounds/0/proposal/basis");
    ((ObjectNode)basis.at("/plan/groups/0")).putArray("key");
    ((ObjectNode)basis.at("/plan/leaves/0/target")).put("role","PROPERTY");
    return basis;
  }

  /** From the proposal to the candidate, with a restart at each step and the switch off for what is already approved. */
  @Test @Tag("columnAccess") @Tag("noCode") void aFileWithoutACodeIsExplainedApprovedAndCompiledOnce() {
    var basis=withoutKey();
    rowNumbers(true);
    // What the agent has to correct leaves the draft as it was.
    var target=(ObjectNode)basis.at("/plan/leaves/0/target");
    target.put("role","IDENTITY");
    assertThatThrownBy(()->csv.propose(()->user,scope,1,firstProposal())).isInstanceOf(RowCsvPractice.InvalidPlan.class)
        .hasMessage(RowCsvNumbers.USAGE);
    target.put("role","PROPERTY");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("version",1);

    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),
        new RowModelBinding(RowV2.CONTRACT,proposal(0).get("batchId").asText(),scope.analysisId().toString()));
    csv.propose(()->user,scope,1,proposal(0));
    var review=csv.prepare(user,command,hash(JSON.valueToTree(command)));
    var practice=scope.practiceRef();
    var challenge=(UUID)review.get("challengeId");
    assertThat(outcome().path("entered_rows").asInt()).isEqualTo(5);
    var told=told();
    assertThat(List.of(told.get("entered").asInt(),told.get("held").asInt(),told.get("identicalCopies").asInt(),
        told.get("questionCount").asInt())).containsExactly(5,1,0,0);
    assertThat(told.has("rowNumbers")).isFalse();
    var counts=(JsonNode)csv.card(human,challenge,practice).get("rowCounts");
    assertThat(counts.get("rowNumbers")).isEqualTo(parse("""
        {"equalRows":3,"equalGroups":1,"nearest":{"column":"sigla","distinct":3}}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

    restartRows();
    assertThat(csv.card(human,challenge,practice).get("rowCounts")).isEqualTo(counts);
    // Switching off stops new plans only. A card that is ready is approved and goes on.
    rowNumbers(false);
    assertThat(csv.decide(human,challenge,practice,"confirm",approval(review),"test")).containsEntry("state","APPROVED");
    restartRows();
    var candidate=compiled();
    assertThat(candidate.at("/asset/rowGroups")).isEqualTo(JSON.valueToTree(List.of("all","all","all","all","all",CC)));
    assertThat(candidate.at("/mapping/groups/0/key")).isEmpty();
    assertThat(candidate.at("/publication/extractionProfile/runtime/udp/resolution").size()).isEqualTo(4);
    assertThat(count("csv_execution")).isOne();
    assertThat(csv.card(human,challenge,practice).get("rowCounts")).isEqualTo(counts);
  }

  @Test @Tag("columnAccess") @Tag("meanings") @Tag("noCode") void aReadyCardStillTakesAnswersWithTheSwitchOff() {
    withoutKey();
    rowNumbers(true);
    var review=meaningCard();
    rowNumbers(false);
    var card=chosen(review,rows(review,List.of(2),false));
    assertThat(told().get("entered").asInt()).isEqualTo(4);
    assertThat(((JsonNode)csv.card(human,(UUID)card.get("challengeId"),scope.practiceRef()).get("rowCounts")).has("rowNumbers")).isTrue();
  }

  /** The person may leave out columns, but one must still describe the row: no key does it for them. */
  @Test @Tag("columnAccess") @Tag("meanings") @Tag("noCode") void theLastColumnOfARowWithoutACodeCannotBeLeftOut() {
    withoutKey();
    rowNumbers(true);
    var review=meaningCard();
    var challenge=(UUID)review.get("challengeId");
    var card=csv.card(human,challenge,scope.practiceRef());
    assertThat(((JsonNode)card.get("rowCounts")).at("/rowNumbers/equalRows").asInt()).isEqualTo(3);
    var body=choice(review,true);
    assertThat(offerSet.at("/columns/0/use").asText()).isEqualTo("VALUE");
    body.withObject("/columns/0").put("action","EXCLUDE").remove("optionId");
    assertThatThrownBy(()->submit(challenge,body)).isInstanceOfSatisfying(DomainFailure.class,refused->
        assertThat(refused.properties()).containsEntry("conflicts",List.of(List.of()))
            .containsEntry("conflictReasons",List.of("CSV_RECORD_PROPERTY_REQUIRED")));
  }

  @Test @Tag("columnAccess") @Tag("noCode") void withoutTheSwitchAFileWithoutACodeStaysRefused() {
    withoutKey();
    var proposal=firstProposal();
    doThrow(transientFailure()).when(semantic).assess(eq(tenant),any());
    csv.propose(()->user,scope,1,proposal);
    var body=callback(0).put("expectedVersion",2);
    csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,6),0,6);
    assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,2,body)).hasMessage("RECORD_KEY");
    assertThat(count("csv_receipt")).isZero();
  }

  /** Eight rows of thirteen wait, and the agent never hears of them as values that are missing. */
  @Test @Tag("beforePin") @Tag("waitingRows") void theRefusalOfAVocabularyCountsOnlyTheRowsThatEnter() throws Exception {
    var attempted=jointProposal(true);
    when(semantic.codelistCsv(eq(tenant),any(),any())).thenAnswer(call->{
      var response=JSON.createObjectNode();
      response.putArray("extensions").add(CodelistProfiles.V3);
      response.set("summary",parse("""
          {"contract":"ouf.codelist.summary.v3","field":"titolo","status":"ABSTAINED","reason":"INCOMPATIBLE",
           "rows":{"total":13,"positive":0,"negative":5,"doubt":0,"missing":8},
           "distinct":{"total":4,"positive":0,"negative":3,"doubt":0,"missing":1}}
          """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      return response;
    });
    // The same command receives the same sentences from what was saved.
    for (int i=0;i<2;i++) {
      var refusal=catchThrowableOfType(CodelistPractice.Abstention.class,()->csv.propose(()->user,scope,1,attempted));
      assertThat(refusal).isNotNull();
      assertThat(refusal.summary.path("meaning").asText()).isEqualTo("Righe esaminate: 5.");
      assertThat(refusal.summary.path("route").asText()).isEqualTo("Valori distinti esaminati: 3.");
      assertThat(refusal.summary.path("explanation").asText())
          .isEqualTo("Abbinamenti: 0. Senza corrispondenza: 5. Dubbi: 0. Mancanti: 0.");
      assertThat(refusal.summary.at("/rows/missing").asInt()).isZero();
    }
    assertThat(calls(semantic,"codelistCsv")).isOne();
  }

  private RowCsvChoices.Command rows(Map<String,Object> review,Collection<Integer> notRecords,boolean guaranteed) {
    var body=JSON.createObjectNode().put("configurationHash",(String)review.get("configurationHash"))
        .put("commandKey",UUID.randomUUID().toString()).put("expectedVersion",(int)review.get("version"));
    body.set("notRecords",JSON.valueToTree(notRecords));
    var keys=body.putArray("guaranteed");
    if (guaranteed) keys.addArray().add("sigla");
    return RowCsvChoices.parseCommand(canonical(body).getBytes(java.nio.charset.StandardCharsets.UTF_8),CsvLimits.DEFAULT);
  }

  private Map<String,Object> chosen(Map<String,Object> review,RowCsvChoices.Command cmd) {
    var challenge=(UUID)review.get("challengeId");
    var waiting=csv.rows(human,challenge,scope.practiceRef(),cmd);
    assertThat(waiting).containsEntry("state","VERIFYING");
    restart();
    csv.resumeOne(tenant);
    var card=csv.rows(human,challenge,scope.practiceRef(),cmd);
    assertThat(card).containsEntry("state","IN_REVIEW").containsEntry("revision",(int)review.get("revision")+1);
    return card;
  }

  @Test @Tag("columnAccess") @Tag("meanings") @Tag("waitingRows") void whatThePersonSaysAboutTheRowsIsWhatIsApproved() {
    var first=meaningCard();
    var practice=scope.practiceRef();
    var challenge=(UUID)first.get("challengeId");
    assertThatThrownBy(()->csv.rows(user,challenge,practice,rows(first,List.of(8),true))).isInstanceOf(SecurityException.class);
    for (var wrong:List.of(List.of(13),List.of(-1))) assertThatThrownBy(()->csv.rows(human,challenge,practice,rows(first,wrong,false)))
        .isInstanceOfAny(DomainFailure.class,IllegalArgumentException.class).hasMessage(RowCsvChoices.INVALID);
    // Nobody can take every row away: the answer brings back to the same card.
    assertThatThrownBy(()->csv.rows(human,challenge,practice,rows(first,List.of(0,1,4,8,12),false)))
        .isInstanceOfSatisfying(DomainFailure.class,refused->{
          assertThat(refused.code()).isEqualTo(RowCsvRows.ALL);
          assertThat((String)refused.properties().get("reviewUrl")).startsWith("https://example.invalid/").contains(challenge.toString());
        });
    assertThat(csv.read(user,id,practice)).containsEntry("state","IN_REVIEW").containsEntry("revision",1);
    var before=outcome();
    var question="""
        {"code":"IDENTICAL_ROWS","answeredIn":"PAGE","key":["sigla"],"alternative":null,"rows":2,"groups":1,"confirmed":%s,
         "yes":{"effect":"ONE_ROW_PER_GROUP","entered":%d},"no":{"effect":"ALL_HELD","entered":%d}}
        """;
    assertThat(told().get("questions")).isEqualTo(JSON.createArrayNode().add(parse(question.formatted(false,6,5).getBytes())));
    assertThat(((JsonNode)csv.card(human,challenge,practice).get("rowCounts")).has("questions")).isFalse();
    var sheet=csv.rowSheet(human,challenge,practice,null);
    assertThat(sheet.get("editable").asBoolean()).isTrue();
    assertThat(sheet.at("/questions/0/examples/0")).isEqualTo(JSON.valueToTree(List.of(12,13)));
    assertThat(csv.rowSheet(human,challenge,practice,10).at("/item/row").asInt()).isEqualTo(8);
    assertThat(csv.rowSheet(human,challenge,practice,99).get("item").isNull()).isTrue();
    // Nothing chosen: the same card.
    assertThat(csv.rows(human,challenge,practice,rows(first,List.of(),false))).containsEntry("state","IN_REVIEW").containsEntry("revision",1);

    var second=chosen(first,rows(first,List.of(8),true));
    assertThat(outcome().path("entered_rows").asInt()).isEqualTo(5);
    assertThat(outcome().get("outcome_hash")).isNotEqualTo(before.get("outcome_hash"));
    assertThat(told().get("questions")).isEqualTo(JSON.createArrayNode().add(parse(question.formatted(true,5,4).getBytes())));
    assertThat(List.of(told().get("identicalCopies").asInt(),told().get("notRecords").asInt(),told().get("held").asInt())).isEqualTo(List.of(1,1,6));
    var said1=csv.rowSheet(human,(UUID)second.get("challengeId"),practice,null);
    assertThat(said1.get("choices")).isEqualTo(parse("{\"notRecords\":[[8,8]],\"guaranteed\":[[\"sigla\"]]}".getBytes()));
    assertThat(said1.at("/questions/0/guaranteed").asBoolean()).isTrue();
    assertThatThrownBy(()->csv.rowSheet(human,challenge,practice,null)).isInstanceOfSatisfying(DomainFailure.class,
        stale->assertThat(stale.properties()).containsEntry("replacementChallengeId",second.get("challengeId")));
    // The old card is closed, and the choice made there cannot be repeated with other rows.
    assertThatThrownBy(()->csv.rows(human,challenge,practice,rows(first,List.of(1),true))).isInstanceOf(DomainFailure.class);
    // The meaning of the columns is chosen later: what was said about the rows stays.
    var meanings=choice(second,false);
    var next=(UUID)second.get("challengeId");
    var third=submit(next,meanings);
    if ("VERIFYING".equals(third.get("state"))) {
      csv.resumeOne(tenant);
      third=submit(next,meanings);
    }
    assertThat(third).containsEntry("state","IN_REVIEW");
    var last=(UUID)third.get("challengeId");
    var decision=approval(third);
    // Something changes what was said about the rows after the page was read.
    var said=db.sql("select choices from ouf_onboarding.csv_row_choice where practice_id=:p").param("p",practice).query(String.class).single();
    assertThatThrownBy(()->db.sql("update ouf_onboarding.csv_row_choice set choices='{}' where practice_id=:p").param("p",practice).update())
        .hasMessageContaining("ONB_API_UNIT_IMMUTABLE");
    tamper("csv_row_choice","choices",said.replace("8","1"));
    assertThatThrownBy(()->csv.decide(human,last,practice,"confirm",decision,"test")).isInstanceOf(DomainFailure.class);
    tamper("csv_row_choice","choices",said);
    var hash=outcome().get("outcome_hash").asText();
    tamper("csv_row_outcome","outcome_hash",before.get("outcome_hash").asText());
    assertThatThrownBy(()->csv.decide(human,last,practice,"confirm",decision,"test")).isInstanceOf(DomainFailure.class);
    tamper("csv_row_outcome","outcome_hash",hash);
    restart();
    assertThat(csv.decide(human,last,practice,"confirm",decision,"test")).containsEntry("state","APPROVED");
    // Approved: no way back to the rows, and nothing to ask.
    assertThat(told().get("questionCount").asInt()).isZero();
    assertThat(told().get("questions")).isEmpty();
    assertThat(told().get("entered").asInt()).isEqualTo(5);
    var late=rows(third,List.of(),false);
    assertThatThrownBy(()->csv.rows(human,last,practice,late)).isInstanceOf(DomainFailure.class);
    publishApproved();
    assertThat(executionDocument("candidate").at("/asset/rowGroups")).isEqualTo(JSON.valueToTree(
        List.of("all","all",KM,KR,"all",KR,CC,HR,"!NOT_A_RECORD",CC,"all","!IDENTICAL_COPY","all")));
    // The proofs end and are asked again: the file is read with the same choices, by another instance.
    proofsEnded();
    execution(channel).resume();
    phase("PUBLISHED");
    assertThat(db.sql("select reissue from ouf_onboarding.csv_execution where practice_id=:p").param("p",practice)
        .query(String.class).single()).isEqualTo("PREFLIGHT");
    tamper("csv_row_choice","choices",said.replace("8","1"));
    proofsEnded();
    execution(channel).resume();
    // The approval is of other rows: nothing goes on.
    assertThat(db.sql("select reissue is null and waiting_reason='ACCESS' from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",practice).query(Boolean.class).single()).isTrue();
  }

  private void proofsEnded() {
    db.sql("update ouf_onboarding.csv_execution set facts=:f,reissue=null,next_at=clock_timestamp() where practice_id=:p")
        .param("f",canonical(executionDocument("facts").put("expiresAt",java.time.Instant.now().minusSeconds(30)
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()))).param("p",scope.practiceRef()).update();
  }

  private void tamper(String table,String column,String value) {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      assertThat(db.sql("update ouf_onboarding."+table+" t set "+column+"=:v where practice_id=:p and revision=(select max(revision) from ouf_onboarding."
          +table+" where practice_id=:p)").param("v",value).param("p",scope.practiceRef()).update()).isOne();
    });
  }

  @Test @Tag("columnAccess") @Tag("otherKey") void aColumnThatWouldLetMoreRowsInIsSaidOnce() {
    var proposal=firstProposal();
    var answers=new ArrayList<String>();
    for (int i=0;i<2;i++) assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal))
        .isInstanceOfSatisfying(RowCsvPractice.InvalidPlan.class,plan->{
          answers.add(plan.getMessage()+"|"+plan.instruction());
          var told=plan.rowOutcome().orElseThrow();
          assertThat(List.of(told.get("rows").asInt(),told.get("entered").asInt(),told.get("held").asInt())).isEqualTo(List.of(4,1,3));
          assertThat(told.get("questions")).isEqualTo(JSON.createArrayNode().add(parse("""
              {"code":"KEY_UNIQUENESS_OR_MINIMALITY","answeredIn":"CHAT","key":["sigla"],"alternative":"titolo","rows":3,"groups":1,
               "confirmed":null,"yes":{"effect":"SAME_PROPOSAL","entered":1},"no":{"effect":"ALTERNATIVE_KEY","entered":4}}
              """.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        });
    assertThat(answers.getFirst()).startsWith("KEY_UNIQUENESS_OR_MINIMALITY|").contains("«titolo»");
    assertThat(answers.getLast()).isEqualTo(answers.getFirst());
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","PINNED").containsEntry("version",1);
    verify(semantic,never()).assessCsv(eq(tenant),any(),any());
    // The agent confirms its key: the rows wait and the practice goes on.
    proposal.put("commandKey",UUID.randomUUID().toString());
    assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","PASS");
    assertThat(outcome().path("entered_rows").asInt()).isOne();
    assertThat(outcome().path("held_rows").asInt()).isEqualTo(3);
    var reminder=new QuarantineReminders(db,csv).page(human);
    assertThat(reminder.items()).singleElement().satisfies(group->{
      assertThat(group.count()).isEqualTo(3);
      assertThat(group.source()).isEqualTo(id);
      assertThat(group.reason()).isEqualTo(RowCsvRows.Code.KEY_REPEATED.text);
    });
  }

  @Test @Tag("columnAccess") @Tag("noRowEnters") void aFileWithNoRowToLetInSaysWhereToLook() {
    var proposal=firstProposal();
    for (int i=0;i<2;i++) assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOfSatisfying(DomainFailure.class,refused->{
      assertThat(refused.status().value()).isEqualTo(422);
      assertThat(refused.code()).isEqualTo(RowCsvRows.ALL);
      assertThat(refused.properties()).isEqualTo(Map.of("reviewUrl",
          "https://example.invalid/trusted-human/onboarding/?practice="+scope.practiceRef(),"rowOutcome",parse("""
              {"contract":"ouf.csv-row-outcome.v1","rows":2,"entered":0,"held":2,"identicalCopies":0,"notRecords":0,"excluded":0,
               "reasons":[{"code":"COLUMN_COUNT","count":2}],"questionCount":0,"questions":[]}
              """.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    });
    assertThat(told().get("held").asInt()).isEqualTo(2);
    verify(semantic,never()).assessCsv(eq(tenant),any(),any());
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","PINNED").containsEntry("version",1);
    assertThat(count("csv_row_refusal")).isOne();
    // The link opens the rows with their reasons, for that person only.
    var notices=new QuarantineReminders(db,csv);
    notices.enqueue();
    var replica=new QuarantineReminders(db,csv);
    var concurrent=CompletableFuture.supplyAsync(()->replica.page(human));
    var first=notices.page(human);
    assertThat(concurrent.join()).isEqualTo(first);
    assertThat(replica.page(human)).isEqualTo(first);
    assertThat(first.delivery()).isEqualTo("PENDING");
    assertThat(db.sql("""
        select ouf_onboarding.uploaded_file_protection(asset_id,retention_ref)
        from ouf_onboarding.managed_file_asset where asset_id=?
        """).param(asset).query(String.class).single()).isNotNull();
    assertThat(first.items()).singleElement().satisfies(group->{
      assertThat(group.count()).isEqualTo(2);
      assertThat(group.links()).containsExactly("/trusted-human/onboarding/?practice="+scope.practiceRef());
    });
    assertThat(db.sql("select count(*) from ouf_onboarding.quarantine_reminder_event where notice_id=? and event='THS_AVAILABLE'")
        .param(first.id()).query(Integer.class).single()).isOne();
    assertThatThrownBy(()->notices.page(user)).isInstanceOf(SecurityException.class);
    var sheet=csv.rowSheet(human,null,scope.practiceRef(),null);
    assertThat(List.of(sheet.get("rows").asInt(),sheet.get("held").asInt(),sheet.get("entered").asInt())).isEqualTo(List.of(2,2,0));
    assertThat(sheet.at("/groups/0/shown/1/cells")).isEqualTo(JSON.valueToTree(List.of("M02","Luce","x")));
    assertThat(sheet.get("editable").asBoolean()).isFalse();
    assertThat(sheet.get("answerable").asBoolean()).isFalse(); // No answer would let a row in.
    assertThat(new String(csv.rowList(human,null,scope.practiceRef()),java.nio.charset.StandardCharsets.UTF_8)).contains("M02;Luce;x");
    assertThatThrownBy(()->csv.rowSheet(user,null,scope.practiceRef(),null)).isInstanceOf(SecurityException.class);
    // Another proposal, and the practice has nothing more to say here.
    db.sql("update ouf_onboarding.csv_row_refusal set draft_version=draft_version+1 where practice_id=:p").param("p",scope.practiceRef()).update();
    assertThat(notices.current(human)).isEmpty();
    assertThatThrownBy(()->csv.rowSheet(human,null,scope.practiceRef(),null)).isInstanceOfSatisfying(DomainFailure.class,
        stale->assertThat(stale.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
  }

  private void restartRows() {
    restart();
    readings.close(scope.practiceRef());
  }

  @Autowired private RowCsvReadings readings;

  private RowCsvChoices.Command answer(JsonNode sheet,boolean guaranteed) {
    return answer(sheet,"sigla",guaranteed);
  }

  private RowCsvChoices.Command answer(JsonNode sheet,String field,boolean yes) {
    var body=JSON.createObjectNode().put("configurationHash",sheet.get("basisHash").asText())
        .put("commandKey",UUID.randomUUID().toString()).put("expectedVersion",sheet.get("version").asInt());
    body.putArray("notRecords");
    var keys=body.putArray("guaranteed");
    if (yes) keys.addArray().add(field);
    var versions=body.putArray("versions");
    for (var q:sheet.get("questions")) if (field.equals(q.at("/key/0").asText()))
      versions.addObject().put("version",q.required("version").intValue()).set("key",q.get("key"));
    return RowCsvChoices.parseCommand(canonical(body).getBytes(java.nio.charset.StandardCharsets.UTF_8),CsvLimits.DEFAULT);
  }

  private DomainFailure allHeld(JsonNode proposal) {
    var refused=catchThrowableOfType(DomainFailure.class,()->csv.propose(()->user,scope,1,proposal));
    assertThat(refused.code()).isEqualTo(RowCsvRows.ALL);
    return refused;
  }

  /** No row enters, so there is no card: the question is on the page of the refusal, and the next proposal follows it. */
  @Test @Tag("columnAccess") @Tag("meanings") @Tag("onlyCopies") void aFileOfCopiesOnlyEntersOnceThePersonHasAnswered() {
    var proposal=firstMeaning();
    var practice=scope.practiceRef();
    var refusal=(JsonNode)allHeld(proposal).properties().get("rowOutcome");
    assertThat(refusal.at("/questions/0/yes/entered").asInt()).isEqualTo(2);
    assertThat(refusal.at("/questions/0/no/entered").asInt()).isZero();
    assertThat(told()).isEqualTo(refusal);
    var sheet=csv.rowSheet(human,null,practice,null);
    assertThat(sheet.get("answerable").asBoolean()).isTrue();
    assertThat(sheet.get("editable").asBoolean()).isFalse();
    assertThat(sheet.at("/questions/0/rows")).isEqualTo(refusal.at("/questions/0/rows"));

    // Only the owner of the file, on the page, about the proposal that the page shows.
    var stranger=new PrincipalContext("other",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",user.scopes());
    for (var no:List.of(user,stranger)) assertThatThrownBy(()->csv.answerRows(no,practice,answer(sheet,true))).isInstanceOf(SecurityException.class);
    for (var old:List.of(Map.<String,Object>of("configurationHash","sha256:"+"0".repeat(64),"version",1),
        Map.<String,Object>of("configurationHash",sheet.get("basisHash").asText(),"version",2)))
      assertThatThrownBy(()->csv.answerRows(human,practice,rows(old,List.of(),true))).isInstanceOfSatisfying(DomainFailure.class,
          stale->assertThat(stale.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
    assertThatThrownBy(()->csv.answerRows(human,practice,rows(Map.of("configurationHash",sheet.get("basisHash").asText(),"version",1),
        List.of(0),true))).isInstanceOfSatisfying(DomainFailure.class,wrong->assertThat(wrong.code()).isEqualTo(RowCsvChoices.INVALID));
    assertThat(told()).isEqualTo(refusal);

    // Yes, twice; then no; then yes again. Nothing starts, and a proposal follows the last answer.
    var yes=answer(sheet,true);
    assertThat(next("actor")).isEqualTo("HUMAN_THS");
    for (int i=0;i<2;i++) assertThat(csv.answerRows(human,practice,yes).toString()).contains("ANSWERED","entered=2");
    assertThat(next("reasonCode")).isEqualTo("CSV_PROPOSAL_REQUIRED");
    assertThat(List.of(told().get("entered").asInt(),told().get("identicalCopies").asInt(),told().get("held").asInt())).isEqualTo(List.of(2,2,0));
    assertThat(told().at("/questions/0/confirmed").asBoolean()).isTrue();
    assertThatThrownBy(()->csv.answerRows(human,practice,answer(sheet,false))).isInstanceOfSatisfying(DomainFailure.class,
        stale->assertThat(stale.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
    var fresh=csv.rowSheet(human,null,practice,null);
    assertThat(fresh.at("/questions/0/version").asInt()).isOne();
    assertThat(csv.answerRows(human,practice,answer(fresh,false)).toString()).contains("entered=0");
    restartRows();
    assertThat(count("csv_row_answer_command")).isEqualTo(2);
    assertThat(csv.answerRows(human,practice,yes)).containsEntry("entered",2);
    var changed=new RowCsvChoices.Command(yes.configurationHash(),yes.expectedVersion(),yes.key(),RowCsvChoices.NONE,yes.versions());
    assertThatThrownBy(()->csv.answerRows(human,practice,changed)).isInstanceOfSatisfying(DomainFailure.class,
        conflict->assertThat(conflict.code()).isEqualTo("IDEMPOTENCY_KEY_REUSE"));
    assertThat(count("csv_row_answer_command")).isEqualTo(2);
    assertThat(told().get("entered").asInt()).isZero();
    assertThat(csv.rowSheet(human,null,practice,null).at("/questions/0/version").asInt()).isEqualTo(2);
    assertThat(allHeld(proposal).properties().get("rowOutcome")).isEqualTo(refusal);
    csv.answerRows(human,practice,answer(csv.rowSheet(human,null,practice,null),true));
    assertThat(csv.rowSheet(human,null,practice,null).get("entered").asInt()).isEqualTo(2);
    assertThat(csv.read(user,id,practice)).containsEntry("state","PINNED").containsEntry("version",1);
    assertThat(count("csv_row_choice")).isZero();
    verify(semantic,never()).assess(eq(tenant),any());

    restart();
    proposal.put("commandKey",UUID.randomUUID().toString());
    assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","PASS");
    assertThat(outcome().path("entered_rows").asInt()).isEqualTo(2);
    assertThat(count("csv_row_choice")).isOne();
    assertThatThrownBy(()->csv.answerRows(human,practice,answer(sheet,false))).isInstanceOf(DomainFailure.class);
    // The card asks the same question again, with the answer already given.
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    var command=new Prepare(id,practice,3,UUID.randomUUID().toString(),null,null,SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
    var review=csv.prepare(user,command,hash(JSON.valueToTree(command)));
    var card=csv.rowSheet(human,(UUID)review.get("challengeId"),practice,null);
    assertThat(card.at("/questions/0/guaranteed").asBoolean()).isTrue();
    assertThat(card.get("editable").asBoolean()).isTrue();
    assertThat(told().at("/questions/0/confirmed").asBoolean()).isTrue();
    var challenge=(UUID)review.get("challengeId");
    var no=rows(review,List.of(),false);
    assertThat(csv.rows(human,challenge,practice,no)).containsEntry("state","REFUSED");
    restartRows();
    assertThat(csv.rows(human,challenge,practice,no)).containsEntry("state","REFUSED");
    assertThat(csv.read(user,id,practice)).containsEntry("state","PINNED").doesNotContainKey("challengeId");
    assertThat(db.sql("select status from ouf_onboarding.approval_challenge where challenge_id=:c")
        .param("c",challenge).query(String.class).single()).isEqualTo("INVALIDATED");
    assertThatThrownBy(()->csv.rowSheet(human,challenge,practice,null)).isInstanceOf(DomainFailure.class);
    var back=csv.rowSheet(human,null,practice,null);
    assertThat(back.get("entered").asInt()).isZero();
    assertThat(back.get("held").asInt()).isEqualTo(4);
    assertThat(back.at("/questions/0/guaranteed").isBoolean()).isTrue();
    assertThat(back.at("/questions/0/guaranteed").asBoolean()).isFalse();
    assertThat(told()).isEqualTo(refusal);
    assertThat(csv.answerRows(human,practice,answer(back,true))).containsEntry("entered",2);
  }

  @Test @Tag("columnAccess") @Tag("meanings") @Tag("onlyCopies") void independentWindowsMergeOnlyTheirOwnAnswers() {
    var practice=scope.practiceRef();
    allHeld(firstMeaning());
    // Split the refused fixture into two independent keys.
    var basis=parse(db.sql("select basis from ouf_onboarding.csv_row_refusal where practice_id=:p")
        .param("p",practice).query(String.class).single().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var groups=(com.fasterxml.jackson.databind.node.ArrayNode)basis.at("/plan/groups");
    ObjectNode second=groups.get(0).deepCopy();
    second.put("id","second").putArray("key").add("titolo");
    second.putArray("when").addObject().put("field","sigla").putArray("in").add("M02");
    groups.add(second);
    // A key is made of identities: no question is asked about a plan that could never be approved.
    ((ObjectNode)basis.at("/plan/leaves/1/target")).put("role","IDENTITY");
    db.sql("update ouf_onboarding.csv_row_refusal set basis=:b where practice_id=:p")
        .param("b",canonical(basis)).param("p",practice).update();
    var a=csv.rowSheet(human,null,practice,null);
    var b=csv.rowSheet(human,null,practice,null);
    assertThat(csv.answerRows(human,practice,answer(a,"sigla",true))).containsEntry("entered",1);
    assertThat(csv.answerRows(human,practice,answer(b,"titolo",true))).containsEntry("entered",2);
    restartRows();
    assertThat(csv.rowSheet(human,null,practice,null).at("/choices/guaranteed")).hasSize(2);
    assertThat(told().get("entered").asInt()).isEqualTo(2);
  }

  /** The person changes the answer while the agent presents the proposal: the old answer is not the one saved. */
  @Test @Tag("columnAccess") @Tag("meanings") @Tag("onlyCopies") void anAnswerThatChangesDuringTheProposalWins() {
    var proposal=firstMeaning();
    var practice=scope.practiceRef();
    allHeld(proposal);
    var sheet=csv.rowSheet(human,null,practice,null);
    csv.answerRows(human,practice,answer(sheet,true));
    var updated=csv.rowSheet(human,null,practice,null);
    var bytes=store.get("object://staging/"+asset);
    var late=new java.util.concurrent.atomic.AtomicBoolean();
    when(store.get("object://staging/"+asset)).thenAnswer(call->{
      if (late.compareAndSet(false,true)) csv.answerRows(human,practice,answer(updated,false));
      return bytes;
    });
    assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOf(RuntimeException.class);
    assertThat(late).isTrue();
    assertThat(count("csv_row_choice")).isZero();
    assertThat(csv.read(user,id,practice)).containsEntry("state","PINNED");
    allHeld(proposal);
  }

  @Test @Tag("columnAccess") void aLinkToARowWithoutAPublicColumnStaysReserved() {
    linksSwitch(true);
    var current=linkedCard(List.of(1));
    var challenge=(UUID)current.get("challengeId");
    var practice=scope.practiceRef();
    assertThat(csv.card(human,challenge,practice)).containsEntry("linksChoice",
        List.of(new RowCsvLinks.Choice(Set.of("titolo"),Set.of(),true)));
    linksChanged(human,current,1);
    assertThat(csv.decide(human,challenge,practice,"confirm",approval(current),"test")).containsEntry("state","APPROVED");
    assertThat(csv.card(human,challenge,practice)).containsKey("linksChoice");
    var candidate=compiled();
    assertThat(candidate.get("mapping").has("openLinksV1")).isFalse();
    assertThat(candidate.at("/evidence/thsApproval").has("openLinksV1")).isFalse();
  }

  /** The page of the published data says why a public column is not there, from what was approved. */
  @Test @Tag("columnAccess") void publishedDataNamesThePublicColumnsLeftOut() {
    linksSwitch(true);
    var current=linkedCard(List.of(1));
    csv.decide(human,(UUID)current.get("challengeId"),scope.practiceRef(),"confirm",approval(current),"test");
    compiled();
    var visible=mock(RowCsvExecution.class);
    doAnswer(call->{
      Map<String,Object> status=call.getArgument(1);
      status.putAll(Map.of("state","VISIBLE","canonicalType","type","publicationRef","pub"));
      return null;
    }).when(visible).progress(any(),any());
    var field=org.springframework.test.util.ReflectionTestUtils.getField(csv,"execution");
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",visible);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"publishedData",true);
    try {
      transactions.executeWithoutResult(tx->{
        // The delivery to the other modules has its own tests: here only its end counts, and it is undone.
        db.sql("set local session_replication_role=replica").update();
        db.sql("alter table ouf_onboarding.csv_execution drop constraint csv_execution_check2").update();
        db.sql("update ouf_onboarding.csv_execution set phase='VISIBLE' where practice_id=:p").param("p",scope.practiceRef()).update();
        assertThat(csv.published(human,scope.practiceRef()).outside()).containsExactly(new RowCsvPractice.Outside("detail",
            List.of("titolo"),RowCsvPractice.Reason.RESERVED,List.of(),true));
        linksSwitch(false);
        assertThat(csv.published(human,scope.practiceRef()).outside()).isEmpty();
        tx.setRollbackOnly();
      });
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",field);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"publishedData",false);
    }
  }

  @Test @Tag("columnAccess") void anEarlierApprovalWithoutLinksKeepsThemReserved() {
    var current=linkedCard(List.of(0,1));
    var challenge=(UUID)current.get("challengeId");
    var practice=scope.practiceRef();
    // The page of a moment ago had shown the link, and now it would not be published.
    linksChanged(human,current,1);
    csv.decide(human,challenge,practice,"confirm",new Decision((String)current.get("configurationHash"),7),"test");
    linksSwitch(true);
    assertThat(csv.card(human,challenge,practice)).containsEntry("onboardingState","APPROVED").doesNotContainKey("linksChoice");
    var candidate=compiled();
    assertThat(candidate.get("mapping").has("openLinksV1")).isFalse();
    assertThat(candidate.at("/evidence/thsApproval").has("openLinksV1")).isFalse();
  }

  @Test @Tag("columnAccess") @Tag("meanings") void proposalsSayWhereTheirColumnWouldBeRead() {
    var review=meaningCard();
    var challenge=(UUID)review.get("challengeId");
    var off=csv.card(human,challenge,scope.practiceRef());
    assertThat(off).doesNotContainKey("linksChoice");
    assertThat(((JsonNode)off.get("meaningReview")).has("nodes")).isFalse();
    linksSwitch(true);
    var card=csv.card(human,challenge,scope.practiceRef());
    assertThat(card).containsEntry("linksChoice",List.of());
    var shown=(JsonNode)card.get("meaningReview");
    var part=offerSet.at("/columns/1/options/1");
    assertThat(shown.get("nodes")).isEqualTo(JSON.createArrayNode().add(JSON.createObjectNode()
        .put("id",part.at("/nodes/0/id").asText()).put("parent","record")
        .set("path",JSON.createArrayNode().add(JSON.createObjectNode().put("propertyIri","urn:link").set("key",JSON.createArrayNode())))));
    assertThat(shown.at("/columns/1/options/0/node").asText()).isEqualTo("record");
    assertThat(shown.at("/columns/1/options/1/node")).isEqualTo(part.at("/leaf/target/node"));
    assertThat(shown.at("/columns/1/options/1/inputs")).isEqualTo(JSON.createArrayNode());
  }

  @Test @Tag("columnAccess") void linksShownSurviveConcurrentConfirmationRestartAndPause() throws Exception {
    var current=linkedCard(List.of(0,1));
    var next=(UUID)current.get("challengeId");
    var practice=scope.practiceRef();
    assertThat(csv.card(human,next,practice)).doesNotContainKey("linksChoice");
    linksSwitch(true);
    assertThat(csv.card(human,next,practice)).containsEntry("linksChoice",
        List.of(new RowCsvLinks.Choice(Set.of("titolo"),Set.of(),false)));
    linksChanged(human,current,(Integer[])null);
    linksChanged(human,current);
    linksChanged(human,current,0,1);
    var choice=approval(current,1);
    assertThatThrownBy(()->csv.decide(user,next,practice,"confirm",choice,"test")).isInstanceOf(SecurityException.class);
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<Boolean> confirm=()->{
        try { return "APPROVED".equals(csv.decide(human,next,practice,"confirm",choice,"test").get("state")); }
        catch (DomainFailure stale) { return false; }
      };
      var results=pool.invokeAll(List.of(confirm,confirm));
      assertThat(List.of(results.getFirst().get(),results.getLast().get())).containsExactlyInAnyOrder(true,false);
    }
    assertThatThrownBy(()->csv.decide(human,next,practice,"confirm",choice,"test")).isInstanceOf(DomainFailure.class);
    assertThat(csv.card(human,next,practice)).containsKey("linksChoice");
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.approval_decision
        where challenge_id=:c and onboarding_version_id=:p and config_revision=7
          and target_hash=:h and csv_open_links_v1 is true
        """).param("c",next).param("p",practice).param("h",choice.configurationHash()).query(Integer.class).single()).isOne();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    execution(channel).resume();
    phase("PREFLIGHT");
    var candidate=executionDocument("candidate");
    assertThat(candidate.at("/mapping/openLinksV1").booleanValue()).isTrue();
    assertThat(candidate.at("/evidence/thsApproval/openLinksV1").booleanValue()).isTrue();
    assertThat(candidate.at("/publication/dataAccessPolicies/2/label").asText()).isEqualTo("OPEN");
    when(channel.csvCall(eq(tenant),eq(id),eq("ONBOARDING"),anyString(),eq("PREFLIGHT"),any(),any()))
        .thenThrow(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null)).thenReturn(JSON.createObjectNode());
    execution(channel).resume();
    advanceRetry("PREFLIGHT");
    execution(channel).resume();
    phase("CHECKING");
    assertThat(executionDocument("candidate")).isEqualTo(candidate);
  }

  private record DiscoveryCard(Map<String,Object> review,ObjectNode allowed,ObjectNode read,String root,MeaningMetadata metadata) {}

  private DiscoveryCard discoveryCard(boolean empty) throws Exception {
    meaningOffers();
    if(empty) {
      offerSet.withObject("/columns/1").put("state","EMPTY").putArray("options");
      var leaf=vector.withObject("/rounds/0/proposal/basis/plan/leaves/1");
      leaf.put("action","EXCLUDE").put("verdict","ABSTAIN").put("reason","Nessuna alternativa.");
      leaf.remove(List.of("target","reader"));
    }
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var card=csv.card(human,challenge,scope.practiceRef());
    var model=(JsonNode)card.get("rowModel");
    if(empty) assertThat(RowV2.openable(model.at("/plan/leaves/1"))).isFalse();
    var bindings=RowModel.index(((JsonNode)card.get("configuration")).get("semanticReferenceBindings"),"semanticId");
    var root=model.at("/plan/roots/record").asText();
    var entry=UUID.randomUUID();
    var doc=CsvDiscoveryEligibilityTest.manifest(entry,"titolo",false);
    doc.withObject("/rules/0").put("kind","CLOSED").putArray("values").add(hash(JSON.valueToTree("Luce")))
        .add(hash(JSON.valueToTree("Ombra")));
    db.sql("""
        insert into ouf_onboarding.csv_discovery_lexicon
        (tenant_id,publication_set_id,class_revision,lexicon_version,manifest,expires_at)
        values(:t,:p,:r,'2026-12-01',cast(:d as jsonb),clock_timestamp()+interval '1 hour')
        """).param("t",tenant).param("p",UUID.fromString(model.at("/catalog/publicationSetId").asText()))
        .param("r",UUID.fromString(bindings.get(root).get("revisionId").asText())).param("d",canonical(doc)).update();
    var fixture=parse(getClass().getResourceAsStream("/discovery/external-v2.json").readAllBytes());
    var read=fixture.withObject("/read").put("practiceRef",scope.practiceRef().toString())
        .put("analysisId",scope.analysisId().toString()).put("revision",1).put("batchId",proposal(0).get("batchId").asText());
    read.set("unitProfileRef",open.get("unitProfileRef"));
    var metadata=new MeaningMetadata(db,csv);
    org.springframework.test.util.ReflectionTestUtils.setField(metadata,"discoveryEnabled",true);
    assertThat(metadata.read(user,read,false)).isEqualTo(fixture.get("human"));
    var cmd=fixture.withObject("/confirm").put("challengeId",challenge.toString()).put("lexiconEntryId",entry.toString())
        .put("expectedVersion",(Integer)review.get("version")).put("configurationHash",(String)review.get("configurationHash"));
    var body=JSON.writeValueAsBytes(cmd);
    assertThatThrownBy(()->metadata.confirm(user,challenge,body)).isInstanceOf(SecurityException.class);
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<ObjectNode> confirm=()->metadata.confirm(human,challenge,body);
      var results=pool.invokeAll(List.of(confirm,confirm));
      assertThat(results.getFirst().get()).isEqualTo(results.getLast().get());
    }
    assertThatThrownBy(()->metadata.confirm(human,challenge,JSON.writeValueAsBytes(cmd.deepCopy()
        .put("lexiconEntryId",UUID.randomUUID().toString())))).isInstanceOfSatisfying(DomainFailure.class,
          e->assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSE"));
    var allowed=metadata.read(user,read,false);
    assertThat(allowed.path("field").asText()).isEqualTo("HUMAN_CONFIRMED_LEXICON_TERM");
    var proof=allowed.deepCopy().retain("practiceRef","ordinal","revision","operationId","classificationGeneration","evidenceHash")
        .put("contract","MeaningEvidenceV2");
    var restarted=new MeaningMetadata(db,csv);
    org.springframework.test.util.ReflectionTestUtils.setField(restarted,"discoveryEnabled",true);
    assertThat(restarted.read(user,proof,true)).isEqualTo(allowed);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("version",review.get("version"));
    return new DiscoveryCard(review,allowed,read,root,metadata);
  }

  @org.junit.jupiter.params.ParameterizedTest @Tag("columnAccess") @Tag("meanings")
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void discoveryConfirmationFencedAcrossRestartRevocationAndReleaseChange(boolean empty) throws Exception {
    var data=discoveryCard(empty);
    var review=data.review();
    var challenge=(UUID)review.get("challengeId");
    var metadata=data.metadata();
    var read=data.read();
    var root=data.root();
    var proof=data.allowed().deepCopy().retain("practiceRef","ordinal","revision","operationId","classificationGeneration","evidenceHash")
        .put("contract","MeaningEvidenceV2");
    if(empty) {
      var exclude=choice(review,false).put("complete",false);
      exclude.withObject("/columns/1").put("action","EXCLUDE").remove("optionId");
      exclude.withArray("/columns").remove(0);
      var saved=submit(challenge,exclude);
      assertThat(metadata.read(user,read,false).path("reasonCode").asText()).isEqualTo("HUMAN_EXCLUDED");
      assertThatThrownBy(()->metadata.read(user,proof,true)).isInstanceOf(DomainFailure.class);
      var other=choice(review,false).put("complete",false).put("expectedVersion",(Integer)saved.get("version"));
      other.withArray("/columns").remove(1);
      submit(challenge,other);
      assertThat(metadata.read(user,read,false).path("reasonCode").asText()).isEqualTo("HUMAN_EXCLUDED");
      return;
    }
    changedTerm=root;
    assertThatThrownBy(()->metadata.read(user,proof,true)).isInstanceOf(DomainFailure.class);
    changedTerm=null;
    db.sql("update ouf_onboarding.csv_discovery_lexicon set revoked=true where tenant_id=:t").param("t",tenant).update();
    assertThatThrownBy(()->metadata.read(user,proof,true)).isInstanceOf(DomainFailure.class);
    db.sql("""
        insert into ouf_onboarding.csv_discovery_lexicon
        select tenant_id,publication_set_id,class_revision,'2026-12-02',manifest,clock_timestamp()-interval '1 second',false
        from ouf_onboarding.csv_discovery_lexicon where tenant_id=:t
        """).param("t",tenant).update();
    assertThat(metadata.read(user,read,false).path("reasonCode").asText()).isEqualTo("DISCOVERY_NOT_AUTHORIZED");
    assertThatThrownBy(()->metadata.read(user,proof,true)).isInstanceOf(DomainFailure.class);
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),eq(false));
    assertThatThrownBy(()->metadata.read(user,proof,true)).isInstanceOf(SecurityException.class);
  }

  private ObjectNode renewDiscovery(DiscoveryCard data) {
    var old=(UUID)data.review().get("challengeId");
    var prior=data.allowed().deepCopy().retain("practiceRef","ordinal","revision","operationId","classificationGeneration","evidenceHash")
        .put("contract","MeaningEvidenceV2");
    db.sql("update ouf_onboarding.approval_challenge set expires_at=now() where challenge_id=:c").param("c",old).update();
    csv.read(user,id,scope.practiceRef());
    var after=data.metadata().read(user,data.read(),false);
    assertThat(after.path("field").asText()).isEqualTo("HUMAN_CONFIRMED_LEXICON_TERM");
    assertThat(after.get("operationId")).isNotEqualTo(prior.get("operationId"));
    assertThat(after.get("classificationGeneration").asInt()).isGreaterThan(prior.get("classificationGeneration").asInt());
    assertThatThrownBy(()->data.metadata().read(user,prior,true)).isInstanceOf(DomainFailure.class);
    assertThat(count("csv_discovery_meaning_command")).isOne();
    return after;
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void discoveryRenewalRequiresFreshEvidenceAndUnchangedConfirmation() throws Exception {
    var data=discoveryCard(false);
    renewDiscovery(data);
    var current=db.sql("select challenge_id from ouf_onboarding.csv_review where practice_id=:p order by review_version desc limit 1")
        .param("p",scope.practiceRef()).query(UUID.class).single();
    var card=JSON.<ObjectNode>valueToTree(csv.card(human,current,scope.practiceRef()));
    card.put("termVerification","COMPLETE");
    card.putObject("verifiedTerms").set(data.root(),
        RowModel.index(card.at("/configuration/semanticReferenceBindings"),"semanticId").get(data.root()));
    data.metadata().discoveryChoices(human,current,card);
    assertThat(card.has("discoveryLexicon")).isFalse();
    db.sql("""
        insert into ouf_onboarding.csv_discovery_lexicon
        select tenant_id,publication_set_id,class_revision,'2026-12-02',manifest,expires_at,false
        from ouf_onboarding.csv_discovery_lexicon where tenant_id=:t
        """).param("t",tenant).update();
    assertThat(data.metadata().read(user,data.read(),false).path("state").asText()).isEqualTo("WAIT_HUMAN");
    data.metadata().discoveryChoices(human,current,card);
    assertThat(card.at("/discoveryLexicon/columns/0/ordinal").asInt()).isEqualTo(1);
  }

  // Run alone on a fresh synthetic PostgreSQL database. The Gateway reads these rows after Maven exits.
  @Nested @Tag("columnAccess") @Tag("meanings")
  @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="ouf.gateway.exportDir",matches=".*\\S.*")
  class GatewayExport {
    private Path directory() throws Exception {
      return Files.createDirectories(Path.of(System.getProperty("ouf.gateway.exportDir")));
    }
    // The Gateway proof fixes this tenant. The commands keep their own: both cases reuse the same request keys.
    @Test @Tag("gatewayExport") void exportGenerations() throws Exception { exportDiscoveryGenerations(directory()); }
    @Test void exportCommands() throws Exception { exportDiscoveryCommands(directory()); }
  }

  private void exportDiscoveryGenerations(Path directory) throws Exception {
    var data=discoveryCard(false);
    var previous=data.allowed();
    var current=renewDiscovery(data);

    var rows=db.sql("""
        select state,revision,generation,operation_id::text,evidence_hash,policy_version,lexicon_version
        from ouf_onboarding.csv_discovery_eligibility
        where practice_id=:p and ordinal=:o order by generation desc limit 2
        """).param("p",scope.practiceRef()).param("o",current.required("ordinal").intValue())
        .query((r,i)->tuple(r.getString(1),r.getInt(2),r.getInt(3),r.getString(4),r.getString(5),
            r.getString(6),r.getString(7))).list();
    assertThat(rows).as("Expected latest two ALLOWED csv_discovery_eligibility rows for %s",scope.practiceRef())
        .containsExactly(discoveryTuple(current),discoveryTuple(previous));
    Files.write(directory.resolve("documents.json"),JSON.writeValueAsBytes(List.of(previous,current)));
  }

  private void exportDiscoveryCommands(Path directory) throws Exception {
    var data=discoveryCard(false);
    var fixture=CsvDiscoveryOffersTest.fixture();
    var delivery=fixture.withObject("/delivery").put("commandKey",UUID.randomUUID().toString());
    var decision=fixture.withObject("/decision").put("commandKey",UUID.randomUUID().toString());
    exerciseDiscoveryDelivery(data,fixture,"dismiss");
    var command=storedDiscoveryKey(delivery,"discoveryUpdate",RowIntent.original("PROPOSE",delivery).digest());
    var key=storedDiscoveryKey(decision,"action",hash(decision));
    Files.writeString(directory.resolve("discovery.env"),
        "OUF_TEST_DISCOVERY_COMMAND="+command+"\nOUF_TEST_DISCOVERY_DECISION="+key+"\n");
  }

  private org.assertj.core.groups.Tuple discoveryTuple(ObjectNode doc) {
    assertThat(doc.required("tenant").asText()).isEqualTo("t1");
    assertThat(doc.required("practiceRef").asText()).isEqualTo(scope.practiceRef().toString());
    assertThat(doc.required("state").asText()).isEqualTo("ALLOWED");
    return tuple("ALLOWED",doc.required("revision").intValue(),doc.required("classificationGeneration").intValue(),
        doc.required("operationId").asText(),doc.required("evidenceHash").asText(),
        doc.required("policyVersion").asText(),doc.required("lexiconVersion").asText());
  }

  private UUID storedDiscoveryKey(ObjectNode request,String field,String digest) {
    var key=UUID.fromString(request.required("commandKey").asText());
    var keys=db.sql("""
        select command_key from ouf_onboarding.csv_discovery_offer
        where command_key=:key and practice_id=:p and tenant_id=:tenant and jsonb_exists(request,:field)
          and request=cast(:body as jsonb) and request_hash=:hash and receipt <> '{}'::jsonb
        """).param("key",key).param("p",scope.practiceRef()).param("tenant",tenant).param("field",field)
        .param("body",canonical(request)).param("hash",digest).query(UUID.class).list();
    assertThat(keys).as("Expected csv_discovery_offer row for %s command %s",field,key).containsExactly(key);
    return key;
  }

  private CsvDiscoveryOffers offersService() {
    return new CsvDiscoveryOffers(csv,db,transactions,semantic,termPlans());
  }

  @Tag("columnAccess") @Tag("meanings") @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"reject","confirm","renew","revoke","selection","request","dismiss","stop","release","expired","late","race"})
  void discoveryDeliveryCrashAndConcurrentDecisions(String scenario) throws Exception {
    exerciseDiscoveryDelivery(discoveryCard(false),CsvDiscoveryOffersTest.fixture(),scenario);
  }

  private void exerciseDiscoveryDelivery(DiscoveryCard data,ObjectNode fixture,String scenario) throws Exception {
    var review=data.review();
    var challenge=(UUID)review.get("challengeId");
    var body=fixture.withObject("/delivery");
    for(var key:List.of("analysisId","batchId","practiceRef")) body.set(key,data.read().get(key));
    var update=body.withObject("/discoveryUpdate");
    for(var key:List.of("revision","operationId","classificationGeneration","evidenceHash")) update.set(key,data.allowed().get(key));
    update.set("publicationSetId",release.catalog().get("publicationSetId"));
    var decision=fixture.withObject("/decision").put("expectedDiscoveryVersion",1);
    for(var node:List.of(update,decision)) node.put("challengeId",challenge.toString())
        .put("configurationHash",(String)review.get("configurationHash"));
    for(var node:List.of(body,decision)) node.put("expectedVersion",(int)review.get("version"));
    ObjectNode term=termIndex.get("urn:fixture:prisma:titolo").deepCopy();
    var result=fixture.withObject("/assessmentResponse");
    update.withObject("/offer").put("expiresAt",java.time.Instant.now().plusSeconds(600).toString());
    result.set("expiresAt",update.at("/offer/expiresAt"));
    fixture.withObject("/adoptionContext").put("rowClassRef",data.root());
    result.withObject("/terms/0").put("semanticId",data.root());
    result.withObject("/terms/0/published").put("semanticId",data.root())
        .set("publicationSetId",update.get("publicationSetId"));
    if("stop".equals(scenario)) {
      var published=term.deepCopy().retain("semanticId","revisionId","semanticVersion");
      published.set("publicationSetId",update.get("publicationSetId"));
      for(var node:List.of(update.withObject("/offer"),result.withObject("/terms/1"))) {
        node.set("semanticId",term.get("semanticId"));
        node.set("published",published);
      }
      result.set("published",published);
    }
    when(semantic.discoveryProof(eq(tenant),any())).thenAnswer(call->{
      assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      switch(scenario) {
        case "release" -> throw SourceApiConversation.conflict("DISCOVERY_RELEASE_CHANGED");
        case "expired" -> throw SourceApiConversation.conflict("ASSESS_RECEIPT_EXPIRED");
        case "revoke" -> db.sql("update ouf_onboarding.csv_discovery_lexicon set revoked=true where tenant_id=:t").param("t",tenant).update();
        case "renew" -> {
          db.sql("update ouf_onboarding.approval_challenge set expires_at=now() where challenge_id=:c").param("c",challenge).update();
          csv.read(user,id,scope.practiceRef());
        }
        case "reject" -> csv.decide(human,challenge,scope.practiceRef(),"reject",approval(review),"test");
        case "confirm" -> {
          var saved=submit(challenge,choice(review,false));
          csv.decide(human,challenge,scope.practiceRef(),"confirm",approval(saved),"test");
        }
        case "selection" -> submit(challenge,choice(review,false).put("complete",false));
      }
      return CsvDiscoveryOffersTest.proof(fixture,call.getArgument(1));
    });
    if(Set.of("release","expired").contains(scenario)) {
      boolean changed="release".equals(scenario);
      assertThatThrownBy(()->offersService().deliver(()->user,body))
          .hasMessage(changed?"DISCOVERY_RELEASE_CHANGED":"ASSESS_RECEIPT_EXPIRED");
      var fresh=data.metadata().read(user,data.read(),false);
      assertThat(fresh.path("state").asText()).isEqualTo("ALLOWED");
      assertThat(fresh.get("operationId").equals(data.allowed().get("operationId"))).isEqualTo(!changed);
      assertThat(count("csv_discovery_offer")).isZero();
      return;
    }
    if(!Set.of("request","dismiss","stop","late","race").contains(scenario)) {
      assertThatThrownBy(()->offersService().deliver(()->user,body)).isInstanceOf(RuntimeException.class);
      assertThat(count("csv_discovery_offer")).isZero();
      return;
    }
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"discoveryOffersEnabled",true);
    var lookup=body.deepCopy().retain("analysisId","practiceRef","batchId","commandKey").put("operation","PROPOSE")
        .put("requestHash",RowIntent.original("PROPOSE",body).digest());
    if(Set.of("late","race").contains(scenario)) {
      db.sql("update ouf_onboarding.approval_challenge set expires_at=now() where challenge_id=:c").param("c",challenge).update();
      csv.read(user,id,scope.practiceRef());
      var current=db.sql("select challenge_id from ouf_onboarding.csv_review where practice_id=:p order by review_version desc limit 1")
          .param("p",scope.practiceRef()).query(UUID.class).single();
      assertThat(current).isNotEqualTo(challenge);
      Runnable reconcile=()->{
        var reply=csv.reconcile(user,lookup);
        assertThat(reply.has("contract")).isFalse();
        assertThat(reply.path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(reply.get("requestHash")).isEqualTo(lookup.get("requestHash"));
      };
      Runnable late=()->assertThatThrownBy(()->offersService().deliver(()->user,body))
          .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("DISCOVERY_CARD_STALE"));
      if("late".equals(scenario)) {
        reconcile.run();
        late.run();
      } else try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
        var start=new CyclicBarrier(2);
        var futures=pool.invokeAll(List.<Callable<Void>>of(
            ()->{start.await(10,TimeUnit.SECONDS); reconcile.run(); return null;},
            ()->{start.await(10,TimeUnit.SECONDS); late.run(); return null;}));
        for(var future:futures) future.get();
      }
      reconcile.run();
      verify(semantic,never()).discoveryProof(anyString(),any());
      for(var table:List.of("csv_revision","csv_discovery_offer"))
        assertThat(db.sql("select count(*) from ouf_onboarding."+table+" where practice_id=:p and command_key=:k")
            .param("p",scope.practiceRef()).param("k",RowIntent.query(lookup).command()).query(Integer.class).single()).isZero();
      return;
    }
    assertThat(csv.reconcile(user,lookup)).isEqualTo(CsvDiscoveryOffers.unknown(RowIntent.query(lookup)));
    var receipt=offersService().deliver(()->user,body);
    assertThat(canonical(csv.reconcile(user,lookup))).isEqualTo(canonical(receipt));
    assertThat(receipt.path("practiceVersion").asInt()).isEqualTo(review.get("version"));
    assertThat(canonical(offersService().deliver(()->user,body))).isEqualTo(canonical(receipt));
    verify(semantic,times(1)).discoveryProof(anyString(),any());
    assertThat(count("csv_meaning_command")).isZero();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","IN_REVIEW").containsEntry("version",review.get("version"));
    var changed=body.deepCopy();
    changed.withObject("/discoveryUpdate").put("sequence",6);
    assertThatThrownBy(()->offersService().deliver(()->user,changed)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSE"));
    assertThat(offersService().read(human,challenge,0).at("/columns/0/offerId")).isEqualTo(receipt.get("offerId"));
    assertThat(offersService().read(human,challenge,1)).isNull();
    decision.set("offerId",receipt.get("offerId"));
    if("dismiss".equals(scenario)) decision.put("action","DISMISS");
    var raw=JSON.writeValueAsBytes(decision);
    var actor=termActor();
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<ObjectNode> request=()->offersService().decide(actor,challenge,raw);
      var replies=pool.invokeAll(List.of(request,request));
      var received=replies.getFirst().get();
      assertThat(replies.getLast().get()).isEqualTo(received);
      assertThat(request.call()).isEqualTo(received);
      assertThat(received.path("selectionChanged").asBoolean(true)).isFalse();
    }
    var duplicate=decision.deepCopy().put("commandKey",UUID.randomUUID().toString());
    assertThatThrownBy(()->offersService().decide(actor,challenge,JSON.writeValueAsBytes(duplicate))).isInstanceOf(RuntimeException.class);
    assertThat(count("csv_term_plan")).isEqualTo("dismiss".equals(scenario)?0:1);
    if("dismiss".equals(scenario)) {
      // Reopening without a browser cursor must yield the same tombstone as incremental polling.
      var page=offersService().read(human,challenge,0);
      assertThat(page).isEqualTo(offersService().read(human,challenge,1));
      assertThat(page.at("/columns/0/state").asText()).isEqualTo("DISMISSED");
      assertThat(page.at("/columns/0/actions").isEmpty()).isTrue();
      assertThat(page.at("/columns/0").has("offerId")).isFalse();
      assertThat(offersService().read(human,challenge,page.path("discoveryVersion").longValue())).isNull();
    }
    if("stop".equals(scenario)) {
      var page=JSON.createObjectNode();
      page.putArray("missing");
      page.putArray("terms").add(term.put("status","ACTIVE"));
      var remote=mock(RowCsvTermCommands.Gateway.class);
      when(remote.published(anyList())).thenReturn(page);
      var next=JSON.createObjectNode().put("contract",RowCsvTermPlan.CONTRACT).put("requestId",UUID.randomUUID().toString()).put("expectedVersion",1);
      termPlans().handle(actor,challenge,"advance",JSON.writeValueAsBytes(next),remote);
      var work=csv.read(user,id,scope.practiceRef());
      var targets=(JsonNode)work.get("meaningTargets");
      ObjectNode stop=body.deepCopy().without("discoveryUpdate");
      stop.put("expectedVersion",(int)work.get("lockVersion")).put("targetStop","INCOMPATIBLE");
      stop.set("commandKey",targets.get("requestId"));
      for(var key:List.of("originRevision","originBasisHash")) stop.set(key,targets.get(key));
      var stopped=csv.propose(()->user,scope,stop.get("expectedVersion").intValue(),stop);
      var replacement=UUID.fromString((String)stopped.get("replacementChallengeId"));
      assertThat(csv.card(human,replacement,scope.practiceRef())).containsKey("meaningReview");
      assertThat(offersService().read(human,replacement,0)).isNull();
    }
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void discoveryCancellationRollsBackAtomicallyThenStopsVerificationAcrossRestart() throws Exception {
    var data=discoveryCard(false);
    var review=data.review();
    var challenge=(UUID)review.get("challengeId");
    var fixture=CsvDiscoveryOffersTest.fixture();
    var body=fixture.withObject("/delivery");
    for(var key:List.of("analysisId","batchId","practiceRef")) body.set(key,data.read().get(key));
    var u=body.withObject("/discoveryUpdate");
    for(var key:List.of("revision","operationId","classificationGeneration","evidenceHash")) u.set(key,data.allowed().get(key));
    u.set("publicationSetId",release.catalog().get("publicationSetId"));
    u.put("state","RETRY_WAIT").put("reasonCode","RETRY_WAIT").remove("offer");
    var decision=fixture.withObject("/decision").put("action","CANCEL_SEARCH").put("expectedDiscoveryVersion",1);
    decision.remove("offerId");
    for(var node:List.of(u,decision)) node.put("challengeId",challenge.toString())
        .put("configurationHash",(String)review.get("configurationHash"));
    for(var node:List.of(body,decision)) node.put("expectedVersion",(int)review.get("version"));
    var sent=offersService().deliver(()->user,body);
    assertThat(sent.has("offerId")).isFalse();
    var cancel=JSON.writeValueAsBytes(decision);
    transactions.executeWithoutResult(status->{
      offersService().decide(human,challenge,cancel);
      status.setRollbackOnly();
    });
    assertThat(offersService().read(human,challenge,0).at("/columns/0/state").textValue()).isEqualTo("RETRY_WAIT");
    var recorded=offersService().decide(human,challenge,cancel);
    assertThat(recorded.get("state").textValue()).isEqualTo("CANCELLED");
    assertThat(offersService().decide(human,challenge,cancel)).isEqualTo(recorded);
    assertThat(data.metadata().read(user,data.read(),false).path("state").asText()).isEqualTo("LOCAL_ONLY");
    var proof=data.allowed().deepCopy().retain("practiceRef","ordinal","revision","operationId","classificationGeneration","evidenceHash")
        .put("contract","MeaningEvidenceV2");
    assertThatThrownBy(()->data.metadata().read(user,proof,true)).isInstanceOf(DomainFailure.class);
    u.put("sequence",5).put("state","SEARCHING").put("reasonCode","SEARCHING");
    body.put("commandKey",UUID.randomUUID().toString());
    assertThatThrownBy(()->offersService().deliver(()->user,body)).hasMessage("DISCOVERY_CARD_STALE");
    assertThat(count("csv_discovery_offer")).isEqualTo(2);
    assertThat(count("csv_meaning_command")).isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest @Tag("columnAccess") @Tag("meanings") @Tag("publishedLexicon")
  @org.junit.jupiter.params.provider.ValueSource(strings={"publication","revocation","mandate","source","challenge","recovered"})
  void publishedLexiconAndServiceAuthorityAfterPause(String change) throws Exception {
    meaningOffers();
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var card=JSON.<ObjectNode>valueToTree(csv.card(human,challenge,scope.practiceRef()));
    card.put("termVerification","COMPLETE").put("challenge_id",challenge.toString());
    var root=card.at("/rowModel/plan/roots/record").asText();
    card.putObject("verifiedTerms").set(root,RowModel.index(card.at("/configuration/semanticReferenceBindings"),"semanticId").get(root));
    var metadata=new MeaningMetadata(db,csv);
    org.springframework.test.util.ReflectionTestUtils.setField(metadata,"discoveryEnabled",true);
    var fixture=parse(getClass().getResourceAsStream("/discovery/external-v2.json").readAllBytes());
    var read=fixture.withObject("/read").put("practiceRef",scope.practiceRef().toString())
        .put("analysisId",scope.analysisId().toString()).put("revision",1).put("batchId",proposal(0).get("batchId").asText());
    read.set("unitProfileRef",open.get("unitProfileRef"));
    assertThat(metadata.read(user,read,false)).isEqualTo(fixture.get("human"));
    metadata.discoveryChoices(human,challenge,card);
    var choices=card.required("discoveryLexicon");
    var command=fixture.withObject("/confirm").put("challengeId",challenge.toString())
        .put("lexiconEntryId",choices.requiredAt("/columns/0/lexiconEntryIds/0").asText())
        .put("lexiconVersion",choices.get("lexiconVersion").asText())
        .put("expectedVersion",(Integer)review.get("version")).put("configurationHash",(String)review.get("configurationHash"));
    metadata.confirm(human,challenge,JSON.writeValueAsBytes(command));
    var allowed=metadata.read(user,read,false);
    var query=allowed.deepCopy().retain("operationId","classificationGeneration","evidenceHash")
        .put("contract","MeaningAuthorityV1").put("tenantId",tenant);
    var service=worker(MeaningMetadata.VERIFY);
    when(grants.active()).thenReturn(Optional.empty());
    assertThatThrownBy(()->metadata.current(service,query)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    when(grants.active()).thenReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle(
        UUID.randomUUID().toString(),1,java.time.Instant.now())));
    var restarted=new MeaningMetadata(db,csv);
    org.springframework.test.util.ReflectionTestUtils.setField(restarted,"discoveryEnabled",true);
    assertThatThrownBy(()->restarted.current(service,query.deepCopy().put("tenantId",UUID.randomUUID().toString())))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->restarted.current(user,query)).isInstanceOf(SecurityException.class);
    assertThat(restarted.current(service,query.deepCopy().put("classificationGeneration",99)).path("state").asText()).isEqualTo("STALE");
    assertThat(restarted.current(service,query.deepCopy().put("evidenceHash",hash(read))).path("state").asText()).isEqualTo("STALE");
    assertThat(restarted.current(service,query)).isEqualTo(query.deepCopy().put("state","CURRENT").<ObjectNode>without("tenantId"));
    doThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT","wait",Map.of("retryable",true,"retryAfter",75)))
        .when(semantic).catalog(tenant);
    assertThatThrownBy(()->restarted.current(service,query)).isInstanceOf(DomainFailure.class);
    db.sql("update ouf_onboarding.csv_discovery_wait set retry_at=clock_timestamp()-interval '2 hours' where tenant_id=:t")
        .param("t",tenant).update();
    doReturn(release).when(semantic).catalog(tenant);
    switch(change) {
      case "recovered" -> {
        assertThat(restarted.current(service,query).path("state").asText()).isEqualTo("CURRENT");
        return;
      }
      case "publication" -> publish(null);
      case "revocation" -> db.sql("update ouf_onboarding.csv_discovery_publication set revoked=true where tenant_id=:t")
          .param("t",tenant).update();
      case "mandate" -> doThrow(new SecurityException()).when(archive)
          .tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),eq(false));
      case "source" -> doThrow(new SecurityException()).when(grants).authorizeActive(any(),any(),eq(READ),anyString(),any());
      case "challenge" -> db.sql("update ouf_onboarding.approval_challenge set expires_at=clock_timestamp()-interval '1 second' where challenge_id=:c")
          .param("c",challenge).update();
    }
    String expected=Set.of("publication","challenge").contains(change)?"STALE":"REVOKED";
    assertThat(restarted.current(service,query).path("state").asText()).isEqualTo(expected);
    if(change.equals("mandate")) {
      doNothing().when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),eq(false));
      assertThat(metadata.current(service,query).path("state").asText()).isEqualTo("REVOKED");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest @Tag("columnAccess") @Tag("meanings")
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void discoveryWaitsUntilRegistryLabelsHaveBeenChecked(boolean match) throws Exception {
    meaningOffers();
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var card=JSON.<ObjectNode>valueToTree(csv.card(human,challenge,scope.practiceRef()));
    var metadata=new MeaningMetadata(db,csv);
    org.springframework.test.util.ReflectionTestUtils.setField(metadata,"discoveryEnabled",true);
    var fixture=parse(getClass().getResourceAsStream("/discovery/external-v2.json").readAllBytes());
    var read=fixture.withObject("/read").put("practiceRef",scope.practiceRef().toString())
        .put("analysisId",scope.analysisId().toString()).put("revision",1).put("batchId",proposal(0).get("batchId").asText());
    read.set("unitProfileRef",open.get("unitProfileRef"));
    assertThat(metadata.read(user,read,false).path("state").asText()).isEqualTo("WAIT_CLASSIFICATION");
    var heading=card.at("/rowModel/source/projection/header/1").asText();
    card.put("termVerification","COMPLETE");
    metadata.remember(human,challenge,card,match?Set.of(heading):Set.of());
    assertThat(metadata.read(user,read,false).path("state").asText()).isEqualTo(match?"WAIT_HUMAN":"LOCAL_ONLY");
  }

  @Test void discoveryProofWaitIsLocalUnlessTransportIsDown() {
    var evidence=new CsvDiscoveryEvidence(db);
    var a=UUID.randomUUID();
    var b=UUID.randomUUID();
    var pending=new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofHours(30),null,null,null,503);
    assertThatThrownBy(()->evidence.proof(tenant,a,()->{throw pending;}))
        .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.properties().get("retryAfter")).isEqualTo(108000L));
    assertThatThrownBy(()->new CsvDiscoveryEvidence(db).proof(tenant,a,()->fail("early probe"))).isInstanceOf(DomainFailure.class);
    assertThat(evidence.proof(tenant,b,()->"ready")).isEqualTo("ready");
    assertThatThrownBy(()->evidence.proof(tenant,b,()->{throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);}))
        .isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->evidence.proof(tenant,UUID.randomUUID(),()->fail("shared outage"))).isInstanceOf(DomainFailure.class);
    assertThat(db.sql("""
        update ouf_onboarding.csv_discovery_wait set opened_at=clock_timestamp()-interval '31 hours',
          retry_at=clock_timestamp()-interval '1 second' where tenant_id=:t and resolved_at is null
        """).param("t",tenant).update()).isEqualTo(2);
    assertThatThrownBy(()->evidence.proof(tenant,a,()->{throw SourceApiConversation.conflict("DISCOVERY_RELEASE_CHANGED");}))
        .hasMessage("DISCOVERY_RELEASE_CHANGED");
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_discovery_wait where tenant_id=:t and resolved_at is null")
        .param("t",tenant).query(Integer.class).single()).isZero();
  }

  @Test void discoveryOutageIsSharedDurableAndNeverExhausted() {
    var evidence=new CsvDiscoveryEvidence(db);
    var transientFailure=new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT","private",
        Map.of("retryAfter",75,"retryable",true));
    assertThatThrownBy(()->evidence.guard(tenant,"CATALOG",()->{throw transientFailure;}))
        .isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->new CsvDiscoveryEvidence(db).guard(tenant,"CATALOG",()->fail("premature probe")))
        .isInstanceOf(DomainFailure.class);
    assertThat(db.sql("""
        update ouf_onboarding.csv_discovery_wait set failures=130,opened_at=clock_timestamp()-interval '2 days',
          retry_at=clock_timestamp()-interval '1 second' where tenant_id=:t and resolved_at is null
        """).param("t",tenant).update()).isOne();
    assertThat(new CsvDiscoveryEvidence(db).guard(tenant,"CATALOG",()->"ready")).isEqualTo("ready");
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_discovery_wait where tenant_id=:t and resolved_at is null")
        .param("t",tenant).query(Integer.class).single()).isZero();
  }

  @Test @Tag("columnAccess") void verifiedMeaningFollowsTheActiveReviewAndMandate() {
    var review=controlledCard();
    var old=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var edit=selection(review,List.of(1));
    csv.access(human,old,practice,edit);
    csv.resumeOne(tenant);
    var next=csv.access(human,old,practice,edit);
    var challenge=(UUID)next.get("challengeId");
    var original=csv.card(human,challenge,practice);
    var card=JSON.createObjectNode().put("configuration_hash",(String)next.get("configurationHash"))
        .put("termVerification","COMPLETE");
    card.set("rowModel",(JsonNode)original.get("rowModel"));
    var labels=card.putObject("verifiedTerms");
    for(var binding:((JsonNode)original.get("configuration")).required("semanticReferenceBindings")) {
      var label="CLASS".equals(binding.get("artifactType").asText())?"oggetto":"colore";
      labels.set(binding.get("semanticId").asText(),binding.<ObjectNode>deepCopy().put("labelIt",label)
          .put("descriptionIt","Descrizione interna"));
    }
    var metadata=new MeaningMetadata(db,csv);
    assertThatThrownBy(()->metadata.remember(user,challenge,card)).isInstanceOf(SecurityException.class);
    metadata.remember(human,challenge,card);
    metadata.remember(human,challenge,card);
    var stored=db.sql("select labels::text from ouf_onboarding.csv_meaning_metadata where challenge_id=:c")
        .param("c",challenge).query(String.class).single();
    assertThat(stored).doesNotContain("Descrizione interna");
    var projected=pin.deepCopy();
    projected.set("unitProfileRef",open.get("unitProfileRef"));
    var document=MeaningMetadata.document(projected,card.get("rowModel"),(JsonNode)original.get("configuration"),
        parseFile(stored),1,false,()->store.get("object://staging/"+asset));
    assertThat(document.at("/meaningTerms/0").asText()).isEqualTo("colore");
    var proof=document.deepCopy().retain("practiceRef","revision","ordinal","evidenceHash");
    assertThat(new MeaningMetadata(db,csv).read(user,proof,true)).isEqualTo(document);
    assertThatThrownBy(()->metadata.read(user,proof.deepCopy().put("ordinal",0),true)).isInstanceOf(DomainFailure.class);
    var other=new PrincipalContext("other",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",user.scopes());
    assertThatThrownBy(()->metadata.read(other,proof,true)).isInstanceOf(SecurityException.class);
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),eq(false));
    assertThatThrownBy(()->metadata.read(user,proof,true)).isInstanceOf(SecurityException.class);
  }

  @Test @Tag("columnAccess") void concurrentSelectionRestartAndCloseWithOneDecision() throws Exception {
    var review=controlledCard();
    var old=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var noop=selection(review,List.of());
    assertThat(csv.access(human,old,practice,noop)).containsEntry("version",4).containsEntry("challengeId",old);
    var edit=selection(review,List.of(1));
    assertThatThrownBy(()->csv.access(user,old,practice,edit)).isInstanceOf(SecurityException.class);
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var jobs=pool.invokeAll(Collections.nCopies(2,(Callable<Map<String,Object>>)()->csv.access(human,old,practice,edit)));
      for (var job:jobs) assertThat(job.get()).containsExactlyInAnyOrderEntriesOf(Map.of("state","VERIFYING","revision",2,"version",5));
    }
    assertThatThrownBy(()->csv.access(human,old,practice,selection(review,List.of(0))))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("ROW_STALE_VERSION"));
    assertThatThrownBy(()->csv.access(human,old,practice,new RowCsvAccess.Command(edit.configurationHash(),4,edit.key(),List.of(),List.of())))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSE"));
    assertThatThrownBy(()->csv.decide(human,old,practice,"confirm",new Decision(edit.configurationHash(),4),"test"))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(412));
    csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
    assertThat(csv.read(user,id,practice)).containsEntry("state","VERIFYING").containsKey("accessRevision");
    csv.resumeOne(tenant);
    var second=csv.access(human,old,practice,edit);
    assertThat(second).containsEntry("version",7).containsEntry("revision",2);
    assertThat(second.get("configurationHash")).isNotEqualTo(edit.configurationHash());
    var close=selection(second,List.of());
    var next=(UUID)second.get("challengeId");
    assertThatThrownBy(()->csv.card(human,old,practice)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.properties().get("replacementChallengeId").toString()).isEqualTo(next.toString()));
    csv.access(human,next,practice,close);
    csv.resumeOne(tenant);
    var last=csv.access(human,next,practice,close);
    assertThat(last).containsEntry("version",10).containsEntry("revision",3);
    var origin=(JsonNode)csv.read(user,id,practice).get("accessRevision");
    assertThat(origin.path("originRevision").intValue()).isOne();
    assertThat(origin.path("originBasisHash").asText()).isEqualTo(hash(proposal(0).get("basis")));
    assertThat(origin.path("openOrdinals").size()).isZero();
    csv.decide(human,(UUID)last.get("challengeId"),practice,"confirm",new Decision((String)last.get("configurationHash"),10),"test");
    assertThat(db.sql("select count(*) from ouf_onboarding.approval_decision where onboarding_version_id=:p")
        .param("p",practice).query(Integer.class).single()).isOne();
    verify(semantic,times(3)).assess(eq(tenant),any());
  }

  @org.junit.jupiter.params.ParameterizedTest @Tag("columnAccess")
  @org.junit.jupiter.params.provider.ValueSource(strings={"revocation","exhaustion","recovery"})
  void accessOutage(String end) {
    var review=controlledCard();
    var old=(UUID)review.get("challengeId");
    var edit=selection(review,List.of(1));
    var practice=scope.practiceRef();
    csv.access(human,old,practice,edit);
    var original=release;
    doThrow(transientFailure()).when(semantic).catalog(tenant);
    csv.resumeOne(tenant);
    assertThat(csv.access(human,old,practice,edit)).containsEntry("version",5);
    db.sql("update ouf_onboarding.api_fetch_recovery set started_at=started_at-interval '4 hours', deadline=deadline-interval '4 hours',"+
        "attempts=127 where tenant_id=:t and binding_ref='csv-assessment-v1'").param("t",tenant).update();
    if (!"exhaustion".equals(end)) doReturn(original).when(semantic).catalog(tenant);
    if ("revocation".equals(end))
      doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    due();
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    if ("recovery".equals(end)) {
      assertThat(csv.access(human,old,practice,edit)).containsEntry("version",7);
      return;
    }
    verify(semantic,times(1)).assess(eq(tenant),any());
    if ("exhaustion".equals(end)) { // The budget is over, the verification is not: it waits for its next attempt.
      assertThat(db.sql("select retry_at>clock_timestamp()"+WORK).param("t",tenant).query(Boolean.class).single()).isTrue();
      assertThat(csv.access(human,old,practice,edit)).containsEntry("version",5);
    }
    else assertThatThrownBy(()->csv.access(human,old,practice,edit)).isInstanceOf(SecurityException.class);
  }

  @Test void duplicateTimeoutTwoRevisionsAndLateCallback() {
    var opening=csv.open(user,open,"retry");
    var receipts=new ArrayList<RowModelArchive.Event>();
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      int round=request.at("/basis/revision").intValue()-1;
      int version=2+round*4;
      var expected=ownerProposal(round);
      expected.remove(List.of("commandKey","batchId"));
      expected.put("expectedVersion",version);
      assertThat(request).isEqualTo(expected);
      var evidence=worker(RowFileReview.EVIDENCE);
      assertThatThrownBy(()->csv.evidence(()->evidence,scope,version,evidencePage(version,1,1),1,1)).isInstanceOf(DomainFailure.class);
      for (int i=0;i<2;i++) assertThat(csv.evidence(()->evidence,scope,version,evidencePage(version,i,1),i,1).get("offset").asInt()).isEqualTo(i);
      var verifier=worker(RowModelService.ATTEST);
      var event=csv.attest(()->verifier,scope,version,callback(round));
      receipts.add(event);
      assertThat(csv.attest(()->verifier,scope,version,callback(round)).id()).isEqualTo(event.id());
      if (round==0) throw SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",false);
      return JSON.createObjectNode().put("state",event.state()).put("version",event.version()).put("receiptRef",event.id().toString());
    });
    for (int i=0;i<2;i++) {
      var proposal=proposal(i);
      int v=1+4*i;
      var query=proposal.deepCopy();
      query.remove(List.of("basis","practiceRef","expectedVersion"));
      query.put("operation","PROPOSE").put("requestHash",hash(JSON.createArrayNode().add("PROPOSE").add(proposal)));
      // Lost before delivery: the owner has no trace, with or without an earlier binding.
      var unknown=csv.reconcile(user,query);
      assertThat(unknown.required("status").asText()).isEqualTo("UNKNOWN");
      assertThat(unknown.has("practiceRef")).isEqualTo(i>0);
      var selected=csv.reconcile(user,query.deepCopy().put("practiceRef",scope.practiceRef().toString()));
      assertThat(selected.required("status").asText()).isEqualTo("UNKNOWN");
      assertThat(selected.required("revision").asInt()).isEqualTo(i);
      assertThat(selected.at("/resume/arguments/onboardingVersionId").asText()).isEqualTo(scope.practiceRef().toString());
      var saved=csv.propose(()->user,scope,v,proposal);
      assertThat(csv.open(user,open,"lost-reply")).isEqualTo(opening);
      assertThatThrownBy(()->csv.reconcile(user,query.deepCopy().put("analysisId",UUID.randomUUID().toString())))
          .isInstanceOf(SecurityException.class);
      var receipt=csv.reconcile(user,query);
      assertThat(receipt.required("basisHash").asText()).isEqualTo(hash(proposal.get("basis")));
      assertThat(receipt.path("requestHash")).isEqualTo(query.get("requestHash"));
      assertThat(receipt.path("status").asText()).isEqualTo("SUCCEEDED");
      assertThat(receipt.path("version").asInt()).isEqualTo(v+2);
      assertThatThrownBy(()->csv.reconcile(user,query.deepCopy().put("requestHash",hash(query)))).isInstanceOf(DomainFailure.class);
      var read=proposal.deepCopy();
      read.remove(List.of("basis","commandKey","expectedVersion"));
      read.put("contract",RowV2.CONTRACT).put("view","ROW_MODEL").set("unitProfileRef",open.get("unitProfileRef"));
      var row=csv.row(user,scope,read);
      assertThat(row.required("receiptRef")).isEqualTo(receipt.required("receiptRef"));
      assertThat(row.path("analysisId")).isEqualTo(proposal.get("batchId"));
      assertThat(row.path("model")).isEqualTo(CodelistChatProjection.csvModel(callback(i).get("model"),hash(proposal.get("basis"))));
      assertThat(row.path("evidenceVerified").asBoolean()).isTrue();
      assertThat(csv.propose(()->user,scope,v,proposal)).isEqualTo(saved);
      assertThat(saved.get("state")).isEqualTo("PASS");
      var command=new Prepare(id,scope.practiceRef(),v+2,UUID.randomUUID().toString(),null,null,
          SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),
          new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString()));
      var review=csv.prepare(user,command,hash(JSON.valueToTree(command)));
      var challenge=(UUID)review.get("challengeId");
      var card=csv.card(user,challenge,scope.practiceRef());
      assertThat(card.get("rowModel")).isEqualTo(callback(i).required("model"));
      assertThat(card.get("configuration_hash")).isEqualTo(review.get("configurationHash"));
      if (i==0) {
        // Adapt only the dynamic fixture identifiers and the generated receipt.
        var changes=(ObjectNode)vector.get("changes");
        var reviewInput=JSON.createObjectNode();
        reviewInput.set("batchId",proposal.get("batchId"));
        reviewInput.set("configuration",new RowCsvTerms(callback(0).get("model"),pin).configuration(selectedTerms()));
        reviewInput.set("pin",pin.deepCopy().without("accessPolicyRef"));
        reviewInput.set("model",callback(0).get("model"));
        reviewInput.put("receiptRef",receipts.getFirst().id().toString());
        var fixture=reviewInput.deepCopy();
        fixture.set("configuration",new RowCsvTerms(vector.at("/rounds/0/callback/model"),vector.get("pin"))
            .configuration((ObjectNode)vector.get("terms")));
        fixture.set("pin",vector.get("pin"));
        fixture.set("model",vector.at("/rounds/0/callback/model"));
        fixture.set("receiptRef",vector.at("/rounds/0/receipt/receiptRef"));
        assertThat(changes.get("configurationHash").asText()).isEqualTo(hash(fixture));
        RowCsvRows.bind(reviewInput,RowCsvChoices.NONE,hash(JSON.createArrayNode().add("all").add("all")));
        var decision=JSON.convertValue(changes.deepCopy().put("configurationHash",hash(reviewInput)),Decision.class);
        assertThat(decision.configurationHash()).isEqualTo(card.get("configuration_hash"));
        var other=new PrincipalContext("second",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",user.scopes());
        assertThatThrownBy(()->csv.card(other,challenge,scope.practiceRef())).isInstanceOf(SecurityException.class);
        for (String action:List.of("confirm","changes","reject"))
          assertThatThrownBy(()->csv.decide(other,challenge,scope.practiceRef(),action,decision,"test"))
              .isInstanceOf(SecurityException.class);
        assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","IN_REVIEW");
        csv.decide(user,challenge,scope.practiceRef(),"changes",decision,"test");
        var plainPage=csv.read(user,id,scope.practiceRef());
        assertThat(plainPage).containsEntry("state","CHANGES_REQUESTED");
        when(semantic.codesEnabled()).thenReturn(true);
        JsonNode notes=JSON.valueToTree(csv.read(user,id,scope.practiceRef()).get("reviewFeedback"));
        assertThat(plainPage.get("reviewFeedback")).isEqualTo(notes);
        assertThat(notes.size()).isEqualTo(decision.reviewFeedback().size());
        var first=decision.reviewFeedback().getFirst();
        assertThat(notes.get(0).path("target").asText()).isEqualTo(first.target());
        assertThat(notes.get(0).path("section").asText()).isEqualTo(first.section());
        assertThat(notes.get(0).path("reason").asText()).isEqualTo("CHANGES_REQUESTED");
        assertThat(notes.get(0).has("note")).isFalse();
        assertThat(notes.get(0).size()).isEqualTo(3);
        when(semantic.codesEnabled()).thenReturn(false);
      } else {
        assertThat(card).containsKeys("previousPlan","previousFeedback","configuration");
        assertThat(card.get("previousFeedback")).isEqualTo(vector.at("/changes/reviewFeedback"));
        var decision=new Decision((String)card.get("configuration_hash"),v+3,null);
        assertThat(csv.decide(user,challenge,scope.practiceRef(),"confirm",decision,"test")).containsEntry("state","APPROVED");
        assertThatThrownBy(()->csv.decide(user,challenge,scope.practiceRef(),"confirm",decision,"test"))
            .isInstanceOf(DomainFailure.class);
      }
    }
    verify(semantic,times(2)).assess(eq(tenant),any());
    for (int i=0;i<2;i++) {
      var beforeReplay=csv.read(user,id,scope.practiceRef());
      assertThat(beforeReplay).containsEntry("version",9).containsEntry("state","APPROVED")
          .containsKey("next").doesNotContainKeys("represented","publicationRef");
      var repeated=csv.attest(()->worker(RowModelService.ATTEST),scope,2+i*4,callback(i));
      assertThat(repeated).isEqualTo(receipts.get(i));
      assertThat(csv.read(user,id,scope.practiceRef())).isEqualTo(beforeReplay);
    }
    assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0).put("generation","different")))
        .isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1)).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->csv.source(mcp(),()->user,profile,1)).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,1),0,1))
        .isInstanceOf(DomainFailure.class);
    var swapped=callback(0);
    ((ObjectNode)swapped.at("/model/source")).put("sourceId",UUID.randomUUID().toString());
    assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,2,swapped))
        .isInstanceOf(SecurityException.class);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","APPROVED").containsEntry("version",9);
  }

  @Autowired org.springframework.beans.factory.ObjectProvider<RowPublication> publications;
  @Autowired PublishedBundleCompiler compiler;
  @Autowired org.springframework.transaction.support.TransactionTemplate transactions;
  @Autowired org.springframework.beans.factory.ObjectProvider<ManagedFileStagingStore> storage;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"owner","asset","policy","route"})
  void driftAfterApprovalWaitsBeforeFirstEffectAndResumes(String drift) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    var worker=execution(channel);
    if(drift.equals("route")) when(channel.csvProfile(tenant,id)).thenReturn(new RowControlGateway.PreflightRoute(
        new RowPeriodicGrant.Profile("test-onboarding",hash(pin),RowCsvGrant.CONTENT,java.time.Instant.now().plusSeconds(3600)),hash(source)));
    if(drift.equals("owner"))
      db.sql("update ouf_onboarding.source set owner_ref='different' where source_id=:id").param("id",id).update();
    if(drift.equals("asset"))
      db.sql("update ouf_onboarding.source set metadata=metadata-'managedFileAssetId' where source_id=:id").param("id",id).update();
    if(drift.equals("policy")) org.springframework.test.util.ReflectionTestUtils.setField(csv,"policy","2");
    try {
      clearInvocations(store);
      worker.resume();
      verifyNoInteractions(store);
      if(drift.equals("route")) {
        verify(channel).requirePreparation(tenant,id);
        verify(channel).csvProfile(tenant,id);
        verifyNoMoreInteractions(channel);
      } else verifyNoInteractions(channel);
      var row=db.sql("""
          select *,next_at>clock_timestamp() as later from ouf_onboarding.csv_execution where practice_id=:p and candidate is null
          """).param("p",scope.practiceRef()).query().singleRow();
      // New routes need no wait: nothing has been sent, and the next pass compiles with them.
      boolean waits=!drift.equals("route");
      assertThat(row).containsEntry("incident",null).containsEntry("phase","APPROVED").containsEntry("later",waits)
          .containsEntry("fence",null);
      if(waits) assertThat(row.get("waiting_reason")).isNotNull();
      else assertThat(row).containsEntry("waiting_reason",null).containsEntry("routes_binding",null);
      // The cause passes. Another instance resumes the same approval.
      if(drift.equals("owner"))
        db.sql("update ouf_onboarding.source set owner_ref='author' where source_id=:id").param("id",id).update();
      if(drift.equals("asset")) db.sql("""
          update ouf_onboarding.source set metadata=jsonb_set(metadata,'{managedFileAssetId}',to_jsonb(cast(:a as text))) where source_id=:id
          """).param("a",asset.toString()).param("id",id).update();
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"policy","1");
      healthy(channel);
      dueNow();
      execution(channel).resume();
      phase("PREFLIGHT");
      assertThat(db.sql("select waiting_reason is null and waiting_since is null from ouf_onboarding.csv_execution where practice_id=:p")
          .param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
    } finally { org.springframework.test.util.ReflectionTestUtils.setField(csv,"policy","1"); }
  }

  private void healthy(RowControlGateway channel) {
    doReturn(new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("test-onboarding",hash(source),
        RowCsvGrant.CONTENT,java.time.Instant.now().plusSeconds(3600)),hash(pin))).when(channel).csvProfile(tenant,id);
    when(grants.csvRoleRead(eq(tenant),eq(id),anyString(),any(MappingReader.class),any(UUID.class))).thenAnswer(call->
        grants.csvRoleRead(tenant,id,call.getArgument(2),call.getArgument(3)));
    when(grants.csvRoleRead(eq(tenant),eq(id),anyString(),any(MappingReader.class))).thenAnswer(call->
        new AuthorizationPolicyRegistry.CurrentRead(worker("ouf.onboarding.configuration.read"),
          new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.ReadProof("fixture",1,java.time.Instant.now().plusSeconds(7200))));
  }

  // The wait has passed, so it also began that much earlier.
  private void dueNow() {
    db.sql("""
        update ouf_onboarding.csv_execution set next_at=clock_timestamp(),
          waiting_since=waiting_since-greatest(next_at-clock_timestamp(),interval '0') where practice_id=:p
        """).param("p",scope.practiceRef()).update();
  }

  private String incident() {
    return db.sql("select coalesce(incident,'') from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(String.class).single();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"BUDGET","INTERVENTION","VETO"})
  void incidentsOfThePreviousVersionResumeWithANewDay(String code) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    db.sql("""
        update ouf_onboarding.csv_execution set incident=:code,attempts=128,failures=9,routes_binding=null,
          started_at=clock_timestamp()-interval '25 hours',next_at=clock_timestamp()+interval '1 hour' where practice_id=:p
        """).param("code",code).param("p",scope.practiceRef()).update();
    execution(channel).resume();
    phase("PREFLIGHT");
    assertThat(db.sql("""
        select started_at>clock_timestamp()-interval '1 minute' and routes_binding is not null
        from ouf_onboarding.csv_execution where practice_id=:p
        """).param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
  }

  @Test void newRoutesBeforePublicationCompileTheSameApprovalAgainAtOnce() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    execution(channel).resume();
    phase("PREFLIGHT");
    var binding="select routes_binding from ouf_onboarding.csv_execution where practice_id=:p";
    var current=db.sql(binding).param("p",scope.practiceRef()).query(String.class).single();
    db.sql("update ouf_onboarding.csv_execution set routes_binding='before',next_at=clock_timestamp() where practice_id=:p")
        .param("p",scope.practiceRef()).update();
    execution(channel).resume();
    phase("APPROVED");
    execution(channel).resume();
    phase("PREFLIGHT");
    assertThat(db.sql(binding).param("p",scope.practiceRef()).query(String.class).single()).isEqualTo(current);
    assertThat(incident()).isEmpty();
  }

  @Test void outageLongerThanADayBeforePublicationReopensTheSameApprovalOnce() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    var sent=new ArrayList<String>();
    var down=new java.util.concurrent.atomic.AtomicBoolean(true);
    when(channel.csvCall(eq(tenant),eq(id),eq("ONBOARDING"),anyString(),eq("PREFLIGHT"),any(),any())).thenAnswer(call->{
      if(down.get()) throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null);
      sent.add(canonical(call.getArgument(5,ObjectNode.class)));
      return JSON.createObjectNode();
    });
    execution(channel).resume();
    phase("PREFLIGHT");
    for(int i=0;i<5;i++) {
      dueNow();
      execution(channel).resume();
      phase("PREFLIGHT");
    }
    // At the last step only the service can ask for more than fifteen minutes.
    dueNow();
    var before=db.sql("select clock_timestamp()").query(java.sql.Timestamp.class).single();
    execution(channel).resume();
    phase("PREFLIGHT");
    assertThat(db.sql("""
        select next_at between cast(:before as timestamptz)+interval '15 minutes' and clock_timestamp()+interval '15 minutes'
        from ouf_onboarding.csv_execution where practice_id=:p
        """).param("before",before).param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
    var waiting=csv.read(user,id,scope.practiceRef());
    Map<?,?> poll=(Map<?,?>)RowSchema.next(waiting.get("next"));
    assertThat(poll.get("action")).isEqualTo("POLL");
    assertThat((String)poll.get("userMessage")).contains("permesso","In attesa dal","prossimo tentativo");
    var first=executionDocument("facts");
    assertThat((String)poll.get("userMessage")).contains("amministratore");
    db.sql("update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '25 hours',attempts=128 where practice_id=:p")
        .param("p",scope.practiceRef()).update();
    execution(channel).resume();
    phase("APPROVED");
    assertThat(nextIn("14 minutes")).isEqualTo("LATER");
    dueNow();
    down.set(false);
    execution(channel).resume();
    phase("PREFLIGHT");
    assertThat(executionDocument("facts").get("scope")).isNotEqualTo(first.get("scope"));
    execution(channel).resume();
    phase("CHECKING");
    assertThat(sent).containsExactly(canonical(executionDocument("facts")));
    assertThat(db.sql("select count(*) from ouf_onboarding.published_configuration where source_id=:s")
        .param("s",id).query(Integer.class).single()).isZero();
  }

  @Test void changedContentAndRevocationDuringAWaitStayClosed() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    when(store.get(anyString())).thenReturn("altro;contenuto\n1;2\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    execution(channel).resume();
    assertThat(incident()).isEqualTo("CONTENT_CHANGED");
    var stopped=CodelistChatProjection.workflow(restartedPractice().read(user,id,scope.practiceRef()));
    assertThat(stopped.get("state").asText()).isEqualTo("HELD");
    assertThat(stopped.at("/next/userMessage").asText()).contains("file originale");
    dueNow();
    execution(channel).resume();
    assertThat(incident()).isEqualTo("CONTENT_CHANGED");
    // The same run, waiting, with a person's revocation in the meantime.
    db.sql("update ouf_onboarding.csv_execution set incident=null where practice_id=:p").param("p",scope.practiceRef()).update();
    db.sql("""
        insert into ouf_authorization.row_iam_revocation
          (event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id)
        values(gen_random_uuid(),'fixture',:t,:s,'worker-i',1,clock_timestamp(),'revoker')
        """).param("t",tenant).param("s",id).update();
    clearInvocations(store);
    dueNow();
    execution(channel).resume();
    assertThat(incident()).isEqualTo("REVOKED");
    dueNow();
    execution(channel).resume();
    assertThat(incident()).isEqualTo("REVOKED");
    verifyNoInteractions(store);
  }


  // The real registry, rule and authority. Only the network is replaced.
  @Test void rotationDuringInstallationKeepsBothDecisionsAndRejectsRemovedAndWrongClients() throws Exception {
    publishCsv();
    permissions=new Permissions();
    permissions.activate(1,permissions.members);
    var route=mock(RowControlGateway.class);
    healthy(route);
    dueNow();
    process(permissions.registry,"worker-i",route).resume();
    phase("INSTALLING");
    var next=new Permissions("second-i","second-u");
    var both=new ArrayList<>(permissions.members);
    for(var g:permissions.members) if(g.servicePrincipalId().startsWith("worker-"))
      both.add(new Grant(g.grantId()+":2",g.capabilityId(),tenant,null,g.servicePrincipalId().replace("worker-","second-"),
          null,g.validFrom(),g.validUntil(),g.constraints()));
    next.activate(2,both);
    String request="ouf.onboarding.lot-grant.request";
    java.util.function.Function<String,PrincipalContext> actor=client->new PrincipalContext(client,tenant,
        PrincipalContext.ActorType.SERVICE,client,"acr","issuer","audience",Set.of(request));
    for(String client:List.of("worker-i","second-i")) permissions.registry.requireExecution(actor.apply(client),id,request);
    String candidate=CsvExecutionAccess.CANDIDATE;
    for(String client:List.of("worker-i","second-i","worker-u","second-u")) {
      var caller=new PrincipalContext(client,tenant,PrincipalContext.ActorType.SERVICE,client,"acr","issuer","audience",Set.of(candidate));
      if(client.endsWith("-u")) permissions.registry.requireUdpCandidate(caller,id,candidate);
      else assertThatThrownBy(()->permissions.registry.requireUdpCandidate(caller,id,candidate)).isInstanceOf(SecurityException.class);
    }
    next.activate(3,both.stream().filter(g->!g.servicePrincipalId().startsWith("worker-")).toList());
    for(String client:List.of("worker-i","second-u","worker-u"))
      assertThatThrownBy(()->permissions.registry.requireExecution(actor.apply(client),id,request)).isInstanceOf(SecurityException.class);
    permissions.registry.requireExecution(actor.apply("second-i"),id,request);
    assertThat(liveReadings()).isEqualTo(2);
    assertThat(renewals()).isZero();
    assertThat(incident()).isEmpty();
    var event=permissions.event(permissions.grant("worker-i"),"worker-i",1);
    next.send(event);
    next.send(event);
    assertThat(db.sql("""
        select recipient from ouf_onboarding.row_control_event join ouf_onboarding.row_control_delivery using(event_id)
        where source_id=:s and not allowed and stream=ouf_onboarding.row_read_stream(bundle_ref,'INGESTION_RUNTIME')
        """).param("s",id).query(String.class).list()).containsExactlyInAnyOrder("UDP","INGESTION_RUNTIME");
  }

  @Test void unrelatedPermissionKeepsTheRunAndAWithdrawnOneSuspendsIt() throws Exception {
    publishCsv();
    var permissions=new Permissions();
    var registry=permissions.registry;
    var members=permissions.members;
    var unrelated=permissions.unrelated;
    String bundle=permissions.bundle;
    java.util.function.BiConsumer<Integer,List<Grant>> activate=permissions::activate;
    java.util.function.Supplier<Integer> live=()->db.sql("""
        select count(*) from ouf_onboarding.row_live_decision where source_id=:s and operation='MAPPING_READ'
        """).param("s",id).query(Integer.class).single();
    java.util.function.Supplier<List<UUID>> events=()->db.sql("""
        select event_id from ouf_onboarding.row_control_event where source_id=:s and operation='MAPPING_READ' order by event_id
        """).param("s",id).query(UUID.class).list();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    var worker=new RowCsvExecution(db,transactions,Optional.of(channel),publications,compiler,
        new RuntimePublicationEnvelope(JSON,tenant,2097152),registry,semantic,storage);
    Map.of("reader","worker-i","udp","worker-u","tenant",tenant,"practice",csv)
        .forEach((name,value)->org.springframework.test.util.ReflectionTestUtils.setField(worker,name,value));
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    try {
      activate.accept(1,members);
      dueNow();
      worker.resume();
      phase("INSTALLING");
      var original=events.get();
      assertThat(original).hasSize(2);
      assertThat(live.get()).isEqualTo(2);

      var more=new ArrayList<>(members);
      more.add(unrelated);
      activate.accept(2,more);
      assertThat(live.get()).isEqualTo(2);
      for(String client:List.of("worker-i","worker-u"))
        assertThat(transactions.execute(status->registry.csvMapping(
            registry.csvRead(tenant,id,ref,client).principal(),id,ref)).allowed()).isTrue();
      var reader=registry.csvRead(tenant,id,ref,"worker-i");
      var until=java.time.Instant.now().plusSeconds(600);
      // The decision was recorded under revision 1 of the policy.
      var decided=new AuthorizationPolicyRegistry.ReaderAudit(original.getFirst(),"worker-i",MappingReader.INGESTION_RUNTIME,reader.proof().grant(),1);
      assertThat(registry.refused(reader,decided,tenant,id,ref,until,
          registry.load(bundle,2))).isFalse();
      assertThat(events.get()).isEqualTo(original);

      // The permission of this run is withdrawn: no decision is valid, nothing is closed.
      activate.accept(3,List.of(unrelated));
      assertThat(live.get()).isZero();
      assertThat(registry.confirmCsvReads()).isZero();
      assertThatThrownBy(()->registry.csvRead(tenant,id,ref,"worker-i")).isInstanceOf(SecurityException.class);
      dueNow();
      worker.resume();
      assertThat(incident()).isEmpty();

      // Asking for the reading meanwhile changes nothing: refused, and no refusal is sent to the consumers.
      for(String client:List.of("worker-i","worker-u")) {
        var actor=new PrincipalContext(client,tenant,PrincipalContext.ActorType.SERVICE,client,"acr","issuer","audience",
            Set.of("ouf.onboarding.configuration.read"));
        assertThat(registry.csvMapping(actor,id,ref).allowed()).isFalse();
        boolean refused=transactions.execute(status->registry.refused(new AuthorizationPolicyRegistry.CurrentRead(actor,reader.proof()),
            new AuthorizationPolicyRegistry.ReaderAudit(original.getFirst(),client,MappingReader.INGESTION_RUNTIME,reader.proof().grant(),1),
            tenant,id,ref,until,registry.load(bundle,3)));
        assertThat(refused).isTrue();
      }
      assertThat(events.get()).isEqualTo(original);
      assertThat(live.get()).isZero();
      assertThat(csv.read(user,id,scope.practiceRef()).get("state")).isNotEqualTo("BLOCKED");
      dueNow();
      worker.resume();
      assertThat(incident()).isEmpty();

      activate.accept(4,members);
      assertThat(live.get()).isEqualTo(2);
      assertThat(events.get()).isEqualTo(original);

      // Policy activated by the previous version, which writes no confirmation: the worker recovers it.
      db.sql("""
          insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
          select bundle_id,5,published_at,published_by,content_hash||'-5',jsonb_set(bundle_payload,'{version}','5')
          from ouf_authorization.policy_bundle where bundle_id=:b and version=4
          """).param("b",bundle).update();
      db.sql("update ouf_authorization.active_policy_bundle set version=5 where singleton_key").update();
      assertThat(live.get()).isZero();
      worker.resume();
      assertThat(live.get()).isEqualTo(2);

      // A true revocation closes the run, and a later permission does not open it again.
      var sender=new PrincipalContext("revoker",tenant,PrincipalContext.ActorType.SERVICE,"revoker","acr","issuer","audience",Set.of("revoke"));
      var grant=registry.csvRead(tenant,id,ref,"worker-i").proof().grant();
      transactions.executeWithoutResult(status->registry.revokeMapping(sender,
          new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation(UUID.randomUUID(),grant,tenant,id,"worker-i",5,
              java.time.Instant.now()),true));
      activate.accept(6,more);
      dueNow();
      worker.resume();
      assertThat(incident()).isEqualTo("REVOKED");
      assertThat(db.sql("select count(*) from ouf_onboarding.row_live_decision where source_id=:s and stream=ouf_onboarding.row_read_stream(bundle_ref,'INGESTION_RUNTIME')")
          .param("s",id).query(Integer.class).single()).isZero();
    } finally { permissions.restore(); }
  }

  @Test void aRevocationHoldsWhateverPolicyIsActiveWhenItArrives() throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var permissions=new Permissions();
    try {
      permissions.activate(21,permissions.members);
      var sender=new PrincipalContext("revoker",tenant,PrincipalContext.ActorType.SERVICE,"revoker","acr","issuer","audience",Set.of("revoke"));
      var effective=permissions.now.minusSeconds(45);
      record Named(String reader,String grant) {}
      var readers=new ArrayList<Named>();
      for(String reader:List.of("worker-i","worker-u"))
        readers.add(new Named(reader,permissions.registry.csvRead(tenant,id,ref,reader).proof().grant()));
      java.util.function.BiFunction<Named,Integer,it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation> event=
          (named,revision)->new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation(UUID.randomUUID(),
              named.grant,tenant,id,named.reader,revision,effective);
      java.util.function.Consumer<it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation> send=
          value->permissions.registry.revokeMapping(sender,value,true);
      // The permission has been renewed since: the revocation still names the one it was written for.
      permissions.activate(22,permissions.compile(permissions.now.minusSeconds(30)));
      var first=event.apply(readers.getFirst(),21);
      send.accept(first);
      // Then it disappears from the policy. The other reader is revoked too, and the same event can be repeated.
      permissions.activate(23,List.of(permissions.unrelated));
      send.accept(first);
      send.accept(event.apply(readers.getLast(),21));
      assertThat(db.sql("select principal from ouf_authorization.row_iam_revocation where source_id=:s order by principal")
          .param("s",id).query(String.class).list()).containsExactly("worker-i","worker-u");
      // What was never granted is still refused: a revision, a grant or a moment that does not exist.
      assertThatThrownBy(()->send.accept(event.apply(readers.getFirst(),24))).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->send.accept(event.apply(readers.getFirst(),23))).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->send.accept(event.apply(new Named("worker-i",readers.getLast().grant),21))).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->send.accept(event.apply(readers.getFirst(),22))).isInstanceOf(SecurityException.class);
      // The permission comes back, the revoked reader does not.
      permissions.activate(24,permissions.members);
      dueNow();
      execution(channel).resume();
      assertThat(incident()).isEqualTo("REVOKED");
    } finally { permissions.restore(); }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
  void aRevocationHoldsWhenItsPolicyCannotBeRead(boolean active) throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var permissions=new Permissions();
    try {
      permissions.activate(31,permissions.members);
      String grant=permissions.registry.csvRead(tenant,id,ref,"worker-i").proof().grant();
      if(!active) permissions.activate(32,permissions.compile(permissions.now.minusSeconds(30)));
      String readable=permissions.damage(31);
      if(!active) assertThat(permissions.registry.csvRead(tenant,id,ref,"worker-i").proof()).isNotNull();
      var event=permissions.event(grant,"worker-i",31);
      if(active) {
        // Nobody can say who reads today, not even the configuration of this process: it is a wait.
        assertThatThrownBy(()->permissions.send(event)).isInstanceOfSatisfying(DomainFailure.class,f->{
          assertThat(f.status().value()).isEqualTo(503);
          assertThat(f.properties()).containsEntry("retryable",true).containsKey("retryAfter");
        });
        assertThat(permissions.revoked()).isEmpty();
        assertThat(refusals()).isZero();
        permissions.payload(31,readable);
      }
      permissions.send(event);
      permissions.send(event); // The same event can be repeated.
      assertThat(permissions.revoked()).containsExactly("worker-i");
      // Neither a readable policy nor a new permission lets the reader back in.
      permissions.activate(33,permissions.members);
      dueNow();
      execution(channel).resume();
      assertThat(incident()).isEqualTo("REVOKED");
    } finally { permissions.restore(); }
  }

  @Test void aRevocationThatCannotBeVerifiedIsAWaitAndGoesThroughLater() throws Exception {
    publishCsv();
    var permissions=new Permissions();
    try {
      // A reader that has since been replaced: only the policy knows it.
      var reader=permissions.members.stream().filter(g->g.capabilityId().equals("ouf.onboarding.configuration.read")
          && "worker-i".equals(g.servicePrincipalId())).findFirst().orElseThrow();
      permissions.activate(41,List.of(new Grant(reader.grantId(),reader.capabilityId(),tenant,null,"worker-before",null,
          reader.validFrom(),reader.validUntil(),reader.constraints())));
      permissions.activate(42,permissions.members);
      var event=permissions.event(reader.grantId(),"worker-before",41);
      var never=permissions.event(reader.grantId(),"worker-never",41);
      String readable=permissions.damage(41);
      for(var each:List.of(event,never)) assertThatThrownBy(()->permissions.send(each)).isInstanceOfSatisfying(DomainFailure.class,f->{
        assertThat(f.status().value()).isEqualTo(503);
        assertThat(f.properties()).containsEntry("retryable",true).containsKey("retryAfter");
      });
      assertThat(permissions.revoked()).isEmpty();
      permissions.payload(41,readable);
      assertThatThrownBy(()->permissions.send(never)).isInstanceOf(SecurityException.class);
      permissions.send(event);
      assertThat(permissions.revoked()).containsExactly("worker-before");
    } finally { permissions.restore(); }
  }

  /** Every way in which a client that no longer reads is revoked. Only that client is out. */
  @Test void theRevocationOfAReplacedReaderConcernsOnlyThatClient() throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var before=new Permissions("worker-before");
    var after=new Permissions();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    try {
      before.activate(51,before.members);
      // The replaced client has already read: its own decisions exist.
      assertThat(before.registry.csvMapping(before.registry.csvRead(tenant,id,ref,"worker-before").principal(),id,ref).allowed()).isTrue();
      after.activate(52,after.members);
      var event=before.event(before.grant("worker-before"),"worker-before",51,clock());
      after.send(event);
      after.send(event); // The same event can be repeated.
      assertThat(after.revoked()).containsExactly("worker-before");
      assertThat(refusals()).isZero();
      for(String reader:List.of("worker-i","worker-u"))
        assertThat(after.registry.csvRead(tenant,id,ref,reader).proof()).isNotNull();
      dueNow();
      process(after.registry,"worker-i",channel).resume();
      assertThat(incident()).isEmpty();
      phase("INSTALLING");
      assertThat(liveReadings()).isEqualTo(2);

      // Named again by a policy and by the configuration, the revoked client does not read. The run waits.
      before.activate(53,before.members);
      assertThatThrownBy(()->before.registry.csvRead(tenant,id,ref,"worker-before")).isInstanceOf(SecurityException.class);
      var returned=new PrincipalContext("worker-before",tenant,PrincipalContext.ActorType.SERVICE,"worker-before","acr","issuer",
          "audience",Set.of("ouf.onboarding.configuration.read"));
      assertThat(before.registry.csvMapping(returned,id,ref).allowed()).isFalse();
      dueNow();
      process(before.registry,"worker-before",channel).resume();
      assertThat(incident()).isEmpty();
      assertThat(refusals()).isZero();

      after.activate(54,after.members);
      dueNow();
      process(after.registry,"worker-i",channel).resume();
      assertThat(incident()).isEmpty();
      assertThat(liveReadings()).isEqualTo(2);
    } finally { before.restore(); }
  }

  @Test void theRevocationOfTheReaderInForceStaysAfterAChangeOfReader() throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var before=new Permissions("worker-before");
    var after=new Permissions();
    try {
      before.activate(55,before.members);
      assertThat(before.registry.csvMapping(before.registry.csvRead(tenant,id,ref,"worker-before").principal(),id,ref).allowed()).isTrue();
      before.send(before.event(before.grant("worker-before"),"worker-before",55));
      assertThat(refusals()).isEqualTo(1);
      after.activate(56,after.members);
      assertThatThrownBy(()->after.registry.csvRead(tenant,id,ref,"worker-i")).isInstanceOf(SecurityException.class);
      dueNow();
      execution(channel).resume();
      assertThat(incident()).isEqualTo("REVOKED");
    } finally { before.restore(); }
  }

  /** One process still has the client of before. It records the revocation while the other activates the new reader. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
  void aRevocationDuringTheChangeOfReaderComesBeforeOrAfterIt(boolean changeFirst) throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var before=new Permissions("worker-before");
    var after=new Permissions();
    int version=changeFirst?61:63;
    try {
      before.activate(version,before.permanent());
      Runnable change=()->after.activate(version+1,after.permanent());
      Runnable revoke=()->before.send(before.event(before.grant("worker-before"),"worker-before",version,clock()));
      var waiting=new CompletableFuture<Integer>();
      try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
        Future<?> second=transactions.<Future<?>>execute(status->{
          (changeFirst?change:revoke).run();
          Future<?> other=pool.submit(()->transactions.executeWithoutResult(inner->{
            waiting.complete(db.sql("select pg_backend_pid()").query(Integer.class).single());
            (changeFirst?revoke:change).run();
          }));
          int pid=waiting.orTimeout(20,TimeUnit.SECONDS).join();
          long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
          while(!db.sql("select pg_backend_pid()=any(pg_blocking_pids(:pid))").param("pid",pid).query(Boolean.class).single()) {
            assertThat(other.isDone()).as("the second did not wait for the first").isFalse();
            assertThat(System.nanoTime()).isLessThan(end);
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
          }
          return other;
        });
        second.get(30,TimeUnit.SECONDS);
      }
      assertThat(after.revoked()).containsExactly("worker-before");
      if(changeFirst) assertThat(after.registry.csvRead(tenant,id,ref,"worker-i").proof()).isNotNull();
      else assertThatThrownBy(()->after.registry.csvRead(tenant,id,ref,"worker-i")).isInstanceOf(SecurityException.class);
      var channel=mock(RowControlGateway.class);
      healthy(channel);
      dueNow();
      process(after.registry,"worker-i",channel).resume();
      if(changeFirst) phase("INSTALLING");
      else assertThat(incident()).isEqualTo("REVOKED");
    } finally { before.restore(); }
  }

  /** Compromised, replaced and only then revoked: what counts is whether it was still reading when the revocation begins. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"before","equal","after","unknown"})
  void aReplacedReaderRevokedFromWhenItWasReadingEndsTheSource(String when) throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var before=new Permissions("worker-before");
    var after=new Permissions();
    int version=75+3*List.of("before","equal","after","unknown").indexOf(when);
    try {
      before.activate(version,before.members);
      after.activate(version+1,after.members);
      var replaced=db.sql("select activated_at from ouf_authorization.policy_activation where bundle_id=:b and version=:v")
          .param("b",after.bundle).param("v",version+1).query(java.sql.Timestamp.class).single().toInstant();
      // Only the change of client counts, not the policies that follow it.
      after.activate(version+2,after.members);
      if("unknown".equals(when)) transactions.executeWithoutResult(status->{
        db.sql("set local session_replication_role=replica").update(); // As if the changes came before the record of them.
        db.sql("delete from ouf_authorization.policy_activation where activation<(select max(activation) from ouf_authorization.policy_activation)")
            .update();
      });
      after.send(before.event(before.grant("worker-before"),"worker-before",version,switch(when) {
        case "before" -> replaced.minusNanos(1000);
        case "equal" -> replaced;
        case "after" -> replaced.plusNanos(1000);
        default -> clock();
      }));
      assertThat(after.revoked()).containsExactly("worker-before");
      var channel=mock(RowControlGateway.class);
      healthy(channel);
      dueNow();
      process(after.registry,"worker-i",channel).resume();
      if("after".equals(when)) {
        assertThat(after.registry.csvRead(tenant,id,ref,"worker-i").proof()).isNotNull();
        phase("INSTALLING");
      } else {
        assertThatThrownBy(()->after.registry.csvRead(tenant,id,ref,"worker-i")).isInstanceOf(SecurityException.class);
        assertThat(incident()).isEqualTo("REVOKED");
      }
    } finally { before.restore(); }
  }

  private java.time.Instant clock() {
    return db.sql("select clock_timestamp()").query(java.sql.Timestamp.class).single().toInstant();
  }

  /** The process that records the revocation may still have the old client in its configuration. */
  @Test void aStaleProcessDoesNotEndTheSourceOfTheReaderInTheSecondSlot() throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var before=new Permissions("worker-before");
    var after=new Permissions();
    try {
      before.activate(81,before.members);
      var entering=before.members.stream().filter(g->"worker-before".equals(g.servicePrincipalId())).map(g->
          new Grant(g.grantId()+":2",g.capabilityId(),tenant,null,"worker-i",null,g.validFrom(),g.validUntil(),g.constraints())).toList();
      var both=new ArrayList<>(before.members);
      both.addAll(entering);
      before.activate(82,both);
      both.removeIf(g->"worker-before".equals(g.servicePrincipalId()));
      after.activate(83,both);
      before.send(before.event(before.grant("worker-before"),"worker-before",81,clock()));
      assertThat(refusals()).isZero();
      for(var each:List.of(before,after)) assertThat(each.registry.csvRead(tenant,id,ref,"worker-i").proof()).isNotNull();
      // With the whole rule withdrawn, the reader of the second slot is the last one.
      after.activate(84,List.of(after.unrelated));
      after.send(after.event(after.grant("worker-i")+":2","worker-i",83,clock()));
      after.activate(85,both);
      assertThatThrownBy(()->after.registry.csvRead(tenant,id,ref,"worker-u")).isInstanceOf(SecurityException.class);
      dueNow();
      execution(channel).resume();
      assertThat(incident()).isEqualTo("REVOKED");
    } finally { before.restore(); }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
  void withThePermissionWithdrawnOnlyTheLastReaderEndsTheSource(boolean stale) throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var before=new Permissions("worker-before");
    var after=new Permissions();
    try {
      before.activate(65,before.members);
      after.activate(66,after.members);
      after.activate(67,List.of(after.unrelated));
      var event=before.event(before.grant("worker-before"),"worker-before",65,clock());
      String readable=after.damage(66);
      assertThatThrownBy(()->(stale?before:after).send(event)).isInstanceOfSatisfying(DomainFailure.class,f->
          assertThat(f.status().value()).isEqualTo(503)); // Who was the last reader is not known.
      after.payload(66,readable);
      (stale?before:after).send(event);
      after.activate(68,after.members);
      assertThat(after.registry.csvRead(tenant,id,ref,"worker-i").proof()).isNotNull();
      after.activate(69,List.of(after.unrelated));
      after.send(after.event(after.grant("worker-i"),"worker-i",66));
      after.activate(70,after.members);
      assertThatThrownBy(()->after.registry.csvRead(tenant,id,ref,"worker-i")).isInstanceOf(SecurityException.class);
      dueNow();
      execution(channel).resume();
      assertThat(incident()).isEqualTo("REVOKED");
    } finally { before.restore(); }
  }

  @Test void whoReadsTodayMustBeReadableBeforeAReplacedClientIsRevoked() throws Exception {
    publishCsv();
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    var before=new Permissions("worker-before");
    var after=new Permissions();
    try {
      before.activate(71,before.members);
      after.activate(72,after.members);
      var event=before.event(before.grant("worker-before"),"worker-before",71,clock());
      String readable=after.damage(72);
      assertThatThrownBy(()->after.send(event)).isInstanceOfSatisfying(DomainFailure.class,f->{
        assertThat(f.status().value()).isEqualTo(503);
        assertThat(f.properties()).containsEntry("retryable",true).containsKey("retryAfter");
      });
      assertThat(after.revoked()).isEmpty();
      after.payload(72,readable);
      after.send(event);
      assertThat(after.revoked()).containsExactly("worker-before");
      assertThat(after.registry.csvRead(tenant,id,ref,"worker-i").proof()).isNotNull();
    } finally { before.restore(); }
  }

  @Test void visibleDataAreRenewedAfterTheRevocationOfAReplacedReader() throws Exception {
    promoted();
    var before=new Permissions("worker-before");
    before.activate(73,before.members);
    permissions.activate(74,permissions.members);
    permissions.send(before.event(before.grant("worker-before"),"worker-before",73,clock()));
    for(int n=0;n<2;n++) {
      travel(java.time.Duration.ofHours(13));
      pass();
      assertThat(udp.readable(ref)).isTrue();
    }
    assertThat(refusals()).isZero();
  }

  private RowCsvExecution process(AuthorizationPolicyRegistry registry,String reader,RowControlGateway channel) {
    var worker=new RowCsvExecution(db,transactions,Optional.of(channel),publications,compiler,
        new RuntimePublicationEnvelope(JSON,tenant,2097152),registry,semantic,storage);
    Map.of("reader",reader,"udp","worker-u","tenant",tenant,"practice",csv)
        .forEach((name,value)->org.springframework.test.util.ReflectionTestUtils.setField(worker,name,value));
    return worker;
  }

  private int refusals() {
    return db.sql("select count(*) from ouf_onboarding.row_control_event where source_id=:s and not allowed")
        .param("s",id).query(Integer.class).single();
  }

  private int liveReadings() {
    return db.sql("select count(*) from ouf_onboarding.row_live_decision where source_id=:s and operation='MAPPING_READ'")
        .param("s",id).query(Integer.class).single();
  }

  /** The real registry, rule and local authority. Only the identity of the clients is fixed here. */
  private final class Permissions {
    final Map<String,Object> previous=db.sql("""
        select bundle_id,version from ouf_authorization.active_policy_bundle where singleton_key
        """).query().singleRow();
    final java.time.Instant now=java.time.Instant.now();
    final String bundle="csv-resume-"+tenant;
    final AuthorizationPolicyRegistry registry;
    final List<Grant> members;
    private final Object compiler;
    final Grant unrelated=new Grant("unrelated","other",tenant,"someone",null,null,now.minusSeconds(60),now.plusSeconds(600));
    private final List<it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor> capabilities;

    Permissions() throws Exception { this("worker-i"); }

    Permissions(String ingestion) throws Exception { this(ingestion,"worker-u"); }

    Permissions(String ingestion,String udp) throws Exception {
      String pkg="it.comune.trieste.ouf.onboarding.authorization.";
      var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
      var plain=new AuthorizationPolicyRegistry(db,mapper,new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(mapper));
      // The same transactions as the Spring bean.
      var proxy=new org.springframework.aop.framework.ProxyFactory(plain);
      proxy.setProxyTargetClass(true);
      proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
          (org.springframework.transaction.TransactionManager)transactions.getTransactionManager(),
          new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
      registry=(AuthorizationPolicyRegistry)proxy.getProxy();
      var registries=mock(org.springframework.beans.factory.ObjectProvider.class);
      when(registries.getObject()).thenReturn(registry);
      var clients=mock(org.springframework.beans.factory.ObjectProvider.class);
      when(clients.getIfAvailable()).thenReturn((it.comune.trieste.ouf.onboarding.authorization.CsvExecutionRule.Clients)
          (t,producer)->producer.equals("ONBOARDING")?"onboarding-w":"authorization-w");
      var ruleType=Class.forName(pkg+"CsvExecutionRule").getDeclaredConstructors()[0];
      ruleType.setAccessible(true);
      var rule=ruleType.newInstance(true,true,tenant,"onboarding-w",ingestion,udp,clients);
      var ownerType=Class.forName(pkg+"CsvRowAuthority").getDeclaredConstructors()[0];
      ownerType.setAccessible(true);
      org.springframework.test.util.ReflectionTestUtils.setField(plain,"executionRule",rule);
      org.springframework.test.util.ReflectionTestUtils.setField(plain,"csvOwner",
          ownerType.newInstance(db,registries,rule,"issuer","audience","revoker","revoke"));
      compiler=rule;
      members=compile(now.minusSeconds(60));
      capabilities=java.util.stream.Stream.concat(members.stream().map(g->g.capabilityId()),java.util.stream.Stream.of("other"))
          .distinct().map(c->new it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor(c,
              c.endsWith(".read")?"READ":"COMMAND",c.equals(RowCsvGrant.CONTENT)?"ouf.internal.object-storage.read":c,
              Set.of(PrincipalContext.ActorType.SERVICE))).toList();
    }

    List<Grant> permanent() {
      return org.springframework.test.util.ReflectionTestUtils.invokeMethod(compiler,"compile",tenant,
          now.minus(java.time.Duration.ofDays(366)),it.comune.trieste.ouf.authorization.PermissionValidity.UNTIL_REVOKED);
    }

    List<Grant> compile(java.time.Instant from) {
      return org.springframework.test.util.ReflectionTestUtils.invokeMethod(compiler,"compile",tenant,from,now.plusSeconds(90000));
    }

    String grant(String reader) {
      return members.stream().filter(g->g.capabilityId().equals("ouf.onboarding.configuration.read")
          && reader.equals(g.servicePrincipalId())).findFirst().orElseThrow().grantId();
    }

    void activate(int version,List<Grant> list) {
      transactions.executeWithoutResult(status->registry.publishAndActivate(
          new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(bundle,version,now,capabilities,list),"test"));
    }

    void revoke(int version,String reader) {
      var sender=new PrincipalContext("revoker",tenant,PrincipalContext.ActorType.SERVICE,"revoker","acr","issuer","audience",Set.of("revoke"));
      String ref=executionDocument("facts").at("/scope/bundleRef").asText();
      registry.revokeMapping(sender,new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation(UUID.randomUUID(),
          registry.csvRead(tenant,id,ref,reader).proof().grant(),tenant,id,reader,version,java.time.Instant.now()),true);
    }

    it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation event(String grant,String reader,int version) {
      return event(grant,reader,version,now.minusSeconds(45));
    }

    it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation event(String grant,String reader,int version,
        java.time.Instant effective) {
      return new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation(UUID.randomUUID(),grant,tenant,id,reader,
          version,effective);
    }

    void send(it.comune.trieste.ouf.onboarding.authorization.RowAuthority.Revocation event) {
      registry.revokeMapping(new PrincipalContext("revoker",tenant,PrincipalContext.ActorType.SERVICE,"revoker","acr","issuer",
          "audience",Set.of("revoke")),event,true);
    }

    List<String> revoked() {
      return db.sql("select principal from ouf_authorization.row_iam_revocation where source_id=:s order by principal")
          .param("s",id).query(String.class).list();
    }

    String damage(int version) {
      String before=db.sql("select bundle_payload::text from ouf_authorization.policy_bundle where bundle_id=:b and version=:v")
          .param("b",bundle).param("v",version).query(String.class).single();
      payload(version,"{\"grants\":\"damaged\"}");
      return before;
    }

    void payload(int version,String document) {
      transactions.executeWithoutResult(status->{
        db.sql("set local session_replication_role=replica").update(); // A stored policy cannot be changed otherwise.
        db.sql("update ouf_authorization.policy_bundle set bundle_payload=cast(:d as jsonb) where bundle_id=:b and version=:v")
            .param("d",document).param("b",bundle).param("v",version).update();
      });
    }

    void restore() {
      db.sql("update ouf_authorization.active_policy_bundle set bundle_id=:b,version=:v where singleton_key")
          .param("b",previous.get("bundle_id")).param("v",previous.get("version")).update();
    }
  }

  /** The rules of LotControl and lot_control_ready at UDP: what it refuses for good, and when the rows are readable. */
  private static final class Udp implements RowDelivery.Channel {
    record Entry(ObjectNode body,java.time.Instant from,java.time.Instant until) {}
    final Map<String,List<Entry>> streams=new TreeMap<>();
    final List<ObjectNode> wire=new ArrayList<>();
    final Set<String> revoked=new HashSet<>();
    boolean down,lost,refused;
    int faults,early;

    private static void notCurrent() {
      try {
        RowControlGateway.refused(409,new java.io.ByteArrayInputStream("{\"code\":\"UDP_AUTHORITY_NOT_CURRENT\"}".getBytes()));
      } catch(InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IllegalStateException(stopped); }
    }

    public String fingerprint(ObjectNode event,String recipient) { return hash(JSON.getNodeFactory().textNode(recipient)); }

    public synchronized ObjectNode exchange(ObjectNode event,String recipient,boolean lookup) {
      if(down) throw new RowDelivery.Transient(0);
      if(refused) throw new SecurityException();
      String digest=hash(event);
      if("UDP".equals(recipient) && event.has("producer")) {
        String stream=event.get("scope").asText();
        var known=streams.computeIfAbsent(stream,k->new ArrayList<>());
        boolean seen=known.stream().anyMatch(e->e.body.get("eventId").equals(event.get("eventId")));
        if(lookup && !seen) return JSON.createObjectNode().put("status","ABSENT").put("eventId",event.get("eventId").asText())
            .put("bodyHash",digest);
        if(!lookup && !seen) {
          var now=java.time.Instant.now();
          var from=java.time.Instant.parse(event.get("effectiveAt").asText());
          var until=java.time.Instant.parse(event.get("freshUntil").asText());
          long sequence=event.get("sequence").asLong();
          if(!event.get("allowed").asBoolean()) revoked.add(stream);
          else if(early-->0 || from.isAfter(now) || !until.isAfter(now)) // Too early or too late: refused, with no lasting effect.
            notCurrent();
          else if(until.isAfter(from.plusSeconds(86400)) || known.stream().anyMatch(e->
              e.body.get("sequence").asLong()>=sequence || e.body.get("authorityVersion").asLong()>=event.get("authorityVersion").asLong())) {
            faults++;
            throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null);
          }
          known.add(new Entry(event.deepCopy(),from,until));
          wire.add(event.deepCopy());
          if(lost) throw new RowDelivery.Transient(0); // Committed, but the reply is lost.
        }
      }
      return JSON.createObjectNode().put("eventId",event.get("eventId").asText()).put("duplicate",lookup)
          .put("bodyHash",digest).put("receiptRef","receipt-"+recipient);
    }

    boolean readable(String ref) {
      var now=java.time.Instant.now();
      return faults==0 && revoked.isEmpty() && java.util.stream.Stream.of("PUBLISH:"+ref,
          "[\"MAPPING_READ\", \""+ref+"\", \"UDP\"]").allMatch(k->{
            var all=streams.getOrDefault(k,List.of());
            return !all.isEmpty() && all.getLast().body.get("sequence").asLong()==all.size() && all.getLast().until.isAfter(now);
          });
    }
  }

  private Udp udp;
  private Permissions permissions;
  private String ref;

  @AfterEach void restorePermissions() {
    if(permissions!=null) permissions.restore();
  }

  /** A promoted CSV, whose first decisions have reached both consumers. */
  private void promoted() throws Exception { promoted(0); }

  private void aside() {
    for(String queue:List.of("control","lot")) // Deliveries of other tests.
      db.sql("update ouf_onboarding.row_"+queue+"_delivery d set due_at=clock_timestamp()+interval '10 years' from ouf_onboarding."+
          (queue.equals("control")?"row_control_event":"row_lot_command")+" e where e.event_id=d.event_id and e.source_id<>:s "
          +"and d.state in ('READY','PAUSED','SENDING')").param("s",id).update();
  }

  private void promoted(int early) throws Exception {
    publishCsv();
    ref=executionDocument("facts").at("/scope/bundleRef").asText();
    permissions=new Permissions();
    permissions.activate(1,permissions.members);
    for(String reader:List.of("worker-i","worker-u"))
      assertThat(permissions.registry.csvMapping(permissions.registry.csvRead(tenant,id,ref,reader).principal(),id,ref).allowed()).isTrue();
    udp=new Udp();
    aside();
    udp.early=early;
    deliver();
    if(early>0) {
      assertThat(udp.wire).isEmpty();
      assertThat(db.sql("select count(*) from ouf_onboarding.row_control_delivery d join ouf_onboarding.row_control_event e using(event_id) "
          +"where e.source_id=:s and d.recipient='UDP' and d.state='BLOCKED'").param("s",id).query(Integer.class).single()).isZero();
      udp.early=0;
      for(int n=0;n<5;n++) {
        db.sql("update ouf_onboarding.row_control_delivery set due_at=clock_timestamp() where state='PAUSED' and event_id in "
            +"(select event_id from ouf_onboarding.row_control_event where source_id=:s)").param("s",id).update();
        deliver();
      }
    }
    assertThat(new RowDelivery(db,true).step("UDP",udp)).isTrue();
    deliver();
    phaseVisible();
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.wire).hasSize(3);
  }

  /** A visible publication always has the outcome of its load: the card of the withdrawal reads the rows there. */
  private void loadedRows() {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("""
          insert into ouf_onboarding.row_lot_outcome(lot_key,bundle_ref,lot_id,outcome_hash,receipt_id,artifact)
          select :key,:ref,gen_random_uuid(),:key,receipt_id,'{"represented":2}' from ouf_onboarding.csv_execution where practice_id=:p
          """).param("key",hash(JSON.getNodeFactory().textNode(ref))).param("ref",ref).param("p",scope.practiceRef()).update();
    });
  }

  @Test void firstListAlreadyVisibleWhenSecondListOffersItsKey() throws Exception {
    promoted();
    loadedRows();
    var actor=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        user.scopes(),new PrincipalContext.IdentityClaims(Set.of(),"acr",Set.of(),java.time.Instant.now()));
    var person=new CsvHuman.Reviewer(actor,"ths",java.time.Instant.now().plusSeconds(120));
    var review=new ReferenceReview(db,transactions,csv,channel,mock(CsvHumanDelegation.class),null);
    var practice=scope.practiceRef();
    var card=csv.referenceCard(actor,practice,false);
    var def=ReferenceDiscoveryTest.fixture("definition");
    def.set("domain",card.model().at("/plan/roots/record"));
    var keys=ReferenceDiscoveryTest.fixture("ReferenceKeysPageV1");
    var absent=keys.deepCopy();
    absent.putArray("items");
    when(channel.reference(eq(tenant),eq(id),eq(RowControlGateway.PREVIEW),any(),eq(false),any(),any()))
        .thenReturn(absent,keys);
    when(channel.reference(eq(tenant),eq(id),eq(RowControlGateway.DEFINITION),any(),eq(false),any(),any()))
        .thenAnswer(call->{
          ObjectNode request=call.getArgument(3);
          if(!request.has("contract"))
            return JSON.createObjectNode().put("definitionHash",hash(def)).set("definition",def);
          var page=ReferenceDiscoveryTest.fixture("ReferenceCandidatesPageV1");
          ((ObjectNode)page.at("/items/0")).put("definitionHash",hash(def)).putArray("from").add(request.at("/properties/0"));
          return page;
        });
    assertThat(review.list(person,practice).path("items").size()).isZero();
    assertThat(ReferenceScheduler.next(db,person,null)).isEmpty();
    // The later publication has finished indexing B. Only the inverse dependency pass remains.
    db.sql("insert into ouf_onboarding.csv_reference_wake(tenant_id,record_type) values(?,?)")
        .param(tenant).param(keys.at("/items/0/type").asText()).update();
    var scheduler=new ReferenceScheduler(null,db,transactions);
    scheduler.index();
    assertThat(ReferenceScheduler.next(db,person,null)).contains(practice);
    var request=new org.springframework.mock.web.MockHttpServletRequest();
    request.getSession();
    org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
        new org.springframework.web.context.request.ServletRequestAttributes(request));
    try { scheduler.watch(person,review); }
    finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    scheduler.revisit();
    assertThat(ReferenceScheduler.next(db,person,null)).isEmpty();
    assertThat(review.published(person).toString()).contains(practice.toString());
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"referencesEnabled",true);
    try {
      // The visible head is empty here: ReferencePostgresTest covers the same signal through both complete reads.
      Boolean pending=org.springframework.test.util.ReflectionTestUtils.invokeMethod(csv,"referencePending",
          (Object)org.springframework.test.util.ReflectionTestUtils.invokeMethod(csv,"readable",user,id,practice));
      assertThat(pending).isTrue();
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"referencesEnabled",false);
    }
  }

  private void phaseVisible() {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update(); // No outcome is needed here.
      db.sql("""
          update ouf_onboarding.csv_execution set phase='VISIBLE',receipt_id=gen_random_uuid(),visible_head='{}' where practice_id=:p
          """).param("p",scope.practiceRef()).update();
    });
  }

  private void deliver() { deliver(udp); }

  private void deliver(RowDelivery.Channel peers) {
    var control=new RowDelivery(db);
    for(String to:List.of("UDP","INGESTION_RUNTIME")) for(int n=0;n<20 && control.step(to,peers);n++);
  }

  /**
   * The rules of MappingControlApi and MappingWithdrawals at Ingestion: the same decision twice is one, a number is
   * used once, "absent" is an answer only without missing numbers, and a file waits until every stream is whole.
   * What is sent passes first through the check of the dispatch. UDP is the other fixture.
   */
  private final class Consumers implements RowDelivery.Channel {
    final Map<String,TreeMap<Long,ObjectNode>> streams=new TreeMap<>();
    final Map<String,List<Long>> arrivals=new TreeMap<>();
    boolean refused,lost;
    String route="";

    public String fingerprint(ObjectNode event,String to) { return hash(JSON.getNodeFactory().textNode(to+route)); }

    public synchronized ObjectNode exchange(ObjectNode event,String to,boolean lookup) {
      if("UDP".equals(to)) return udp.exchange(event,to,lookup);
      if(refused) throw new SecurityException(); // A 403.
      boolean allowed=event.path("allowed").asBoolean();
      if(!lookup && allowed) transactions.executeWithoutResult(status->RowControlGateway.lockDispatch(db,csv,
          new RowControlGateway.Key(tenant,id,event.get("producer").asText(),to,event.get("operation").asText()),hash(pin),event,null));
      String name=event.path("scope").asText("WITHDRAW"),digest=hash(event);
      var stream=streams.computeIfAbsent(name,k->new TreeMap<>());
      boolean seen=stream.values().stream().anyMatch(e->e.get("eventId").equals(event.get("eventId")));
      if(lookup && !seen) {
        if(!whole()) throw new SecurityException();
        return JSON.createObjectNode().put("status","ABSENT").put("eventId",event.get("eventId").asText()).put("bodyHash",digest);
      }
      if(!seen) {
        long number=event.get("sequence").asLong();
        if(stream.containsKey(number)) throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null);
        stream.put(number,event.deepCopy());
        arrivals.computeIfAbsent(name,k->new ArrayList<>()).add(number);
        if(lost) throw new RowDelivery.Transient(0); // Committed, but the reply is lost.
      }
      return JSON.createObjectNode().put("eventId",event.get("eventId").asText()).put("duplicate",seen)
          .put("bodyHash",digest).put("receiptRef","ingestion:"+event.get("eventId").asText());
    }

    boolean whole() { return streams.values().stream().allMatch(s->s.isEmpty() || s.lastKey()==s.size()); }

    long permits() {
      return streams.values().stream().flatMap(s->s.values().stream()).filter(e->e.path("allowed").asBoolean()).count();
    }
  }

  /** A CSV run installed at UDP and not finished, whose first decisions have reached both consumers. */
  private Consumers running() throws Exception {
    publishCsv();
    ref=executionDocument("facts").at("/scope/bundleRef").asText();
    permissions=new Permissions();
    permissions.activate(1,permissions.members);
    for(String reader:List.of("worker-i","worker-u"))
      assertThat(permissions.registry.csvMapping(permissions.registry.csvRead(tenant,id,ref,reader).principal(),id,ref).allowed()).isTrue();
    udp=new Udp();
    aside();
    var peers=new Consumers();
    deliver(peers);
    assertThat(new RowDelivery(db,true).step("UDP",udp)).isTrue();
    deliver(peers);
    db.sql("update ouf_onboarding.csv_execution set phase='INSTALLED' where practice_id=:p").param("p",scope.practiceRef()).update();
    assertThat(peers.arrivals).hasSize(3).allSatisfy((name,numbers)->assertThat(numbers).containsExactly(1L));
    return peers;
  }

  /** The waits are over: the deliveries, then the worker, which asks for new proofs when the old ones have ended. */
  private void turn(Consumers peers) {
    db.sql("update ouf_onboarding.row_control_delivery set due_at=clock_timestamp() where state in ('PAUSED','SENDING') and event_id in "
        +"(select event_id from ouf_onboarding.row_control_event where source_id=:s)").param("s",id).update();
    deliver(peers);
    db.sql("update ouf_onboarding.csv_execution set next_at=clock_timestamp() where practice_id=:p").param("p",scope.practiceRef()).update();
    process(permissions.registry,"worker-i",channel).resume();
  }

  // Sent and lost, then the rule is missing for a while: UDP says that the decision is absent, and the rule comes back.
  @Test void aDecisionThatUdpMissedLeavesAgainWhenTheNextPolicyConfirmsIt() throws Exception {
    publishCsv();
    ref=executionDocument("facts").at("/scope/bundleRef").asText();
    permissions=new Permissions();
    permissions.activate(1,permissions.members);
    var readers=List.of("worker-i","worker-u");
    for(String reader:readers)
      assertThat(permissions.registry.csvMapping(permissions.registry.csvRead(tenant,id,ref,reader).principal(),id,ref).allowed()).isTrue();
    udp=new Udp();
    aside();
    udp.down=true;
    deliver();
    permissions.activate(2,List.of(permissions.unrelated));
    udp.down=false;
    pausedNow();
    deliver();
    String absent="select count(*) from ouf_onboarding.row_control_delivery d join ouf_onboarding.row_control_event e using(event_id) "
        +"where e.source_id=:s and d.recipient='UDP' and d.absent_at is not null";
    assertThat(db.sql(absent).param("s",id).query(Integer.class).single()).isEqualTo(2);
    assertThat(udp.readable(ref)).isFalse();
    permissions.activate(3,permissions.members);
    deliver(); // Opened again, it keeps the minute of its last attempt.
    pausedNow();
    deliver();
    assertThat(udp.wire).hasSize(3);
    assertThat(udp.readable(ref)).isTrue();
    assertThat(db.sql(absent).param("s",id).query(Integer.class).single()).isZero();
  }

  private void pausedNow() {
    db.sql("update ouf_onboarding.row_control_delivery set due_at=clock_timestamp() where state='PAUSED' and event_id in "
        +"(select event_id from ouf_onboarding.row_control_event where source_id=:s)").param("s",id).update();
  }

  private void nextDay(Consumers peers) { later(peers,25); }

  private void later(Consumers peers,int hours) {
    travel(java.time.Duration.ofHours(hours));
    db.sql("update ouf_onboarding.csv_execution set facts=:f where practice_id=:p").param("p",scope.practiceRef())
        .param("f",canonical(executionDocument("facts").put("expiresAt",java.time.Instant.now().minusSeconds(60)
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()))).update();
    for(int n=0;n<6;n++) turn(peers);
  }

  private List<Long> written() {
    return db.sql("""
        select max(sequence) from ouf_onboarding.row_control_event where source_id=:s and allowed group by producer,stream
        """).param("s",id).query(Long.class).list();
  }

  /** Each consumer can go on: nothing missing, in order, once, and the last decision is the one in force. */
  private void complete(Consumers peers,long last) {
    assertThat(written()).containsExactly(last,last,last);
    assertThat(peers.arrivals).hasSize(3).allSatisfy((name,numbers)->
        assertThat(numbers).containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(1,last).boxed().toList()));
    assertThat(liveReadings()).isEqualTo(2);
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.faults).isZero();
    assertThat(db.sql("select count(*) from ouf_onboarding.row_control_backlog where source_id=:s").param("s",id)
        .query(Integer.class).single()).isZero();
    assertThat(incident()).isEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"1,25","2,25","3,11"}) // The second one goes beyond the 48 hours of row_admit.
  void ingestionReceivesTheDecisionsThatEndedWhileItRefusedThem(int lost,int hours) throws Exception {
    var peers=running();
    peers.refused=true;
    for(int n=0;n<=lost;n++) later(peers,hours); // The last one is still valid when Ingestion answers again.
    assertThat(db.sql("select count(*) from ouf_onboarding.row_control_event where source_id=:s and sequence>1 and "
        +"fresh_until<=clock_timestamp()").param("s",id).query(Integer.class).single()).isEqualTo(3*lost);
    peers.refused=false;
    for(int n=0;n<8;n++) turn(peers);
    complete(peers,Collections.max(written()));
    assertThat(Collections.max(written())).isEqualTo(lost+2);
  }

  // The previous version had already given up the decisions in the middle. Then it waited, or it sent the last one.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void decisionsGivenUpByThePreviousVersionLeaveByThemselves(boolean lastReceived) throws Exception {
    var peers=running();
    peers.refused=true;
    for(int n=0;n<2;n++) nextDay(peers);
    peers.refused=false;
    String newer="exists(select from ouf_onboarding.row_control_event n where n.source_id=e.source_id and n.stream=e.stream and n.sequence>e.sequence)";
    assertThat(db.sql("update ouf_onboarding.row_control_delivery d set state='BLOCKED',reason='SUPERSEDED_ABSENT',fence=null,"
        +"absent_at=clock_timestamp() from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.source_id=:s "
        +"and d.recipient='INGESTION_RUNTIME' and d.state<>'ACK' and "+newer).param("s",id).update()).isEqualTo(3);
    if(lastReceived) for(var last:db.sql("select e.* from ouf_onboarding.row_control_event e where e.source_id=:s and not "+newer)
        .param("s",id).query((r,n)->RowDelivery.control(r)).list()) {
      peers.streams.get(last.get("scope").asText()).put(3L,last);
      db.sql("update ouf_onboarding.row_control_delivery set state='ACK',reason=null,fence=null,ack_at=clock_timestamp(),duplicate=false,"
          +"receipt_ref='before',body_hash=:h where recipient='INGESTION_RUNTIME' and event_id=:e").param("h",hash(last)).param("e",UUID.fromString(last.get("eventId").asText())).update();
    }
    for(int n=0;n<3;n++) turn(peers);
    assertThat(peers.whole()).isTrue();
    assertThat(peers.streams.values()).hasSize(3).allSatisfy(s->assertThat(s.keySet()).containsExactly(1L,2L,3L));
    if(!lastReceived) complete(peers,3);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"REVOKED","DISABLED","CLOSED"})
  void aLateDecisionNeverReopensWhatWasClosedInTheMeantime(String cause) throws Exception {
    var peers=running();
    peers.refused=true;
    for(int n=0;n<2;n++) nextDay(peers);
    switch(cause) {
      case "REVOKED" -> permissions.revoke(1,"worker-i");
      case "DISABLED" -> db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",id).update();
      default -> db.sql("update ouf_onboarding.csv_execution set incident='REVOKED',fence=null,lease_until=null where practice_id=:p")
          .param("p",scope.practiceRef()).update();
    }
    peers.refused=false;
    for(int n=0;n<8;n++) turn(peers);
    assertThat(peers.permits()).isEqualTo(3);
    if("REVOKED".equals(cause)) assertThat(peers.streams.values()).anySatisfy(s->
        assertThat(s.lastEntry().getValue().path("allowed").asBoolean(true)).isFalse());
  }

  // The process stops after every exchange, and every reply is lost once.
  @Test void aStopBetweenTwoDeliveriesNeitherSkipsNorRepeatsANumber() throws Exception {
    var peers=running();
    peers.refused=true;
    for(int n=0;n<2;n++) nextDay(peers);
    peers.refused=false;
    peers.lost=true;
    var sent=new ArrayList<List<Long>>();
    for(int n=0;n<40;n++) {
      db.sql("update ouf_onboarding.row_control_delivery set due_at=clock_timestamp() where state in ('PAUSED','SENDING') and event_id in "
          +"(select event_id from ouf_onboarding.row_control_event where source_id=:s)").param("s",id).update();
      if(!new RowDelivery(db).step("INGESTION_RUNTIME",peers)) break;
      sent.add(peers.arrivals.values().stream().map(numbers->numbers.getLast()).toList());
      assertThat(peers.whole()).isTrue();
    }
    assertThat(sent).hasSizeBetween(6,30);
    complete(peers,3);
  }

  // UDP refuses an expired decision and keeps its number free. The two consumers then count differently.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"1,false","2,false","3,false","2,true"})
  void udpNeverMissesANumberEither(int days,boolean routes) throws Exception {
    var peers=running();
    udp.refused=true;
    peers.refused=routes;
    for(int n=0;n<days;n++) nextDay(peers);
    if(routes) peers.route="renewed";
    udp.refused=peers.refused=false;
    for(int n=0;n<8;n++) turn(peers);
    long last=Collections.max(written());
    // One day alone is not enough: the second decision is still valid when UDP answers again.
    assertThat(udp.streams.values()).hasSize(3).allSatisfy(s->assertThat(s).hasSize((int)last-(days>1?1:0)));
    if(days>1) nextDay(peers);
    for(int n=0;n<3;n++) turn(peers);
    complete(peers,days>1?last+1:last);
    // After the promotion only UDP is told, with its own numbers.
    phaseVisible();
    travel(java.time.Duration.ofHours(13));
    for(int n=0;n<3;n++) pass();
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.faults).isZero();
  }

  private RowCsvRenewal renewal() {
    var job=new RowCsvRenewal(db,transactions,Optional.of(channel),permissions.registry);
    org.springframework.test.util.ReflectionTestUtils.setField(job,"tenant",tenant);
    return job;
  }

  private OpenDataDelivery internet() {
    return new OpenDataDelivery(db,transactions,OpenDataRuleTest.SETTINGS,new RowVisibility(db,transactions,grants,60),
        channel,semantic,tenant,java.time.Instant.EPOCH.toString());
  }

  private ObjectNode internetState() {
    return JSON.createObjectNode().put("bundleRef",ref).put("number",0).put("stateHash",VisibilityWire.EMPTY)
        .put("status","OFF").put("withdrawn",false).putNull("rule").putNull("draft").putNull("published").putNull("waiting");
  }

  private void dueInternet() {
    db.sql("update ouf_onboarding.csv_open_data set due_at=clock_timestamp() where source_id=:s").param("s",id).update();
  }

  @Test void openDataEveryServerErrorLooksUpTheSameEventAfterRestart() throws Exception {
    promoted();
    var worker=internet();
    worker.ensure(id);
    var initial=internetState();
    var stopped=initial.deepCopy().put("number",1).put("status","STOPPED").put("stateHash",hash(initial));
    for(int code=500;code<600;code++) {
      var journal=JSON.createObjectNode();
      journal.set("state",initial);
      OpenDataDelivery.stop(journal,tenant,id,UUID.randomUUID(),java.time.Instant.now());
      var event=journal.required("flight");
      var calls=new ArrayList<String>();
      int status=code;
      doAnswer(call->{
        ObjectNode body=call.getArgument(0);
        boolean lookup=call.getArgument(1);
        assertThat(body.get("eventId")).isEqualTo(event.get("eventId"));
        calls.add(lookup?"read":"send");
        if(calls.size()==1) {
          RowControlGateway.checkAvailability(status,List.of("invalid"));
          fail("Mancata classificazione del guasto");
        }
        var reply=JSON.createObjectNode().put("bodyHash",hash(event));
        reply.set("eventId",event.get("eventId"));
        if(lookup) reply.put("status","ABSENT").set("state",initial);
        else reply.put("duplicate",false).put("applied",true).put("receiptRef",UUID.randomUUID().toString()).set("state",stopped);
        return reply;
      }).when(channel).openData(any(),anyBoolean(),any());
      worker.launch(id,journal);
      assertThat(worker.step(true)).isTrue();
      assertThat(hash(worker.read(id,false).get("flight"))).isEqualTo(hash(event));
      dueInternet();
      assertThat(internet().step(true)).isTrue();
      assertThat(calls).containsExactly("send","read","send");
      assertThat(worker.read(id,false).path("result").asText()).isEqualTo("STOP");
    }
  }

  @Test void openDataFamilyWaitSurvivesHoursAndARefusalResumesWithThePermission() throws Exception {
    promoted();
    var f=new OpenDataRuleTest();
    internet().ensure(id);
    var current=internetState().put("number",1).put("status","ACTIVE");
    current.putObject("rule").putArray("columns");
    db.sql("update ouf_onboarding.csv_open_data set journal=jsonb_build_object('state',cast(:j as jsonb)) where source_id=:s")
        .param("s",id).param("j",canonical(current)).update();
    doThrow(RowSemantic.readerUnavailable()).doReturn(f.release).when(semantic).readerCatalog(tenant,true);
    doThrow(RowSemantic.serviceFailure(500,List.of("bad"))).doAnswer(c->f.familyReply(c.getArgument(1)))
        .when(semantic).families(eq(tenant),any(),eq(true));
    for(int attempt=1;attempt<=2;attempt++) {
      assertThatThrownBy(()->internet().beforeVersion(id,f.model)).isInstanceOf(DomainFailure.class);
      assertThat(db.sql("""
          update ouf_onboarding.csv_open_data_family_wait set first_at=first_at-interval '4 hours',due_at=clock_timestamp()
          where source_id=:s and due_at>clock_timestamp() and attempts=:n
          """).param("s",id).param("n",attempt).update()).isOne();
    }
    assertThat(internet().beforeVersion(id,f.model)).isNotNull();
    var denied=new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",java.time.Duration.ofSeconds(1),"REVOKED",null,null,403);
    doThrow(denied).when(semantic).readerCatalog(tenant,true);
    assertThatThrownBy(()->internet().beforeVersion(id,f.model)).isInstanceOf(DomainFailure.class);
    doReturn(f.release).when(semantic).readerCatalog(tenant,true);
    assertThatThrownBy(()->internet().beforeVersion(id,f.model)).isInstanceOf(DomainFailure.class);
    assertThat(db.sql("""
        update ouf_onboarding.csv_open_data_family_wait set first_at=first_at-interval '72 hours',attempts=200,due_at=clock_timestamp()
        where source_id=:s and reason='ACCESS' and due_at>=clock_timestamp()+interval '12 minutes'
        """).param("s",id).update()).isOne();
    assertThat(internet().beforeVersion(id,f.model)).isNotNull();
  }

  // Turning the function on before its permission is approved left every ordinary file waiting to be hidden.
  @Test void anOrdinaryFileSurvivesARefusedReadingAndAFailedDraft() throws Exception {
    promoted();
    var worker=internet();
    worker.ensure(id);
    doThrow(new SecurityException()).when(channel).openData(any(),anyBoolean(),any());
    dueInternet();
    assertThat(worker.step(false)).isTrue();
    assertThat(db.sql("""
        select waiting='ACCESS' and due_at between clock_timestamp()+interval '12 minutes' and clock_timestamp()+interval '16 minutes'
        from ouf_onboarding.csv_open_data where source_id=:s
        """).param("s",id).query(Boolean.class).single()).isTrue();
    assertThat(worker.gate(id,ref,true)).isEqualTo(VisibilityDelivery.Gate.ALIGNED);

    db.sql("""
        update ouf_onboarding.csv_open_data set journal=jsonb_build_object('flight',jsonb_build_object(
          'action','PREPARE','eventId',cast(:event as text),'bundleRef',:ref)),
          attempts=128,first_at=clock_timestamp()-interval '48 hours',due_at=clock_timestamp()-interval '1 second' where source_id=:s
        """).param("s",id).param("event",UUID.randomUUID()).param("ref",ref).update();
    assertThat(worker.gate(id,ref,true)).isEqualTo(VisibilityDelivery.Gate.ALIGNED);
    doThrow(new RowDelivery.Transient(0,503)).when(channel).openData(any(),anyBoolean(),any());
    assertThat(worker.step(false)).isTrue();
    assertThat(worker.read(id,false).has("flight")).isTrue();
    assertThat(db.sql("select alert from ouf_onboarding.csv_open_data_attention where source_id=:s")
        .param("s",id).query(Boolean.class).single()).isTrue();
    dueInternet();
    doThrow(new SecurityException()).when(channel).openData(any(),anyBoolean(),any());
    worker.step(false);
    var left=worker.read(id,false);
    assertThat(left.has("flight")).isFalse();
    assertThat(left.path("result").asText()).isEqualTo("REFUSED");
    assertThat(db.sql("select phase='READ' and due_at is not null from ouf_onboarding.csv_open_data where source_id=:s")
        .param("s",id).query(Boolean.class).single()).isTrue();
  }

  // Semantic without families, or UDP without the permission: a file that nobody published must not notice.
  @Test void neverPublishedDataNeedNoAnswerFromSemantic() throws Exception {
    promoted();
    var f=new OpenDataRuleTest();
    doThrow(new SecurityException()).when(semantic).readerCatalog(tenant,true);
    var check=internet().beforeVersion(id,f.model);
    assertThat(check).isNotNull();
    transactions.executeWithoutResult(status->internet().checkVersion(id,check));
  }

  @Test void neverPublishedDataAreRenewedWithoutTheReadingOfUdp() throws Exception {
    promoted();
    doThrow(new SecurityException()).when(channel).openData(any(),anyBoolean(),any());
    var worker=internet();
    var visibility=mock(VisibilityDelivery.class);
    when(visibility.gate(any(),any())).thenReturn(VisibilityDelivery.Gate.ALIGNED);
    when(visibility.gate(any(),any(),anyBoolean())).thenReturn(VisibilityDelivery.Gate.ALIGNED);
    org.springframework.test.util.ReflectionTestUtils.setField(visibility,"epoch",java.time.Instant.EPOCH);
    var job=renewal();
    org.springframework.test.util.ReflectionTestUtils.setField(job,"visibility",visibility);
    org.springframework.test.util.ReflectionTestUtils.setField(job,"internet",worker);
    travel(java.time.Duration.ofHours(13));
    for(int n=0;n<4;n++) {
      job.renew();
      worker.step(false);
      deliver();
      travel(java.time.Duration.ofSeconds(3));
    }
    travel(java.time.Duration.ofHours(12));
    assertThat(udp.readable(ref)).isTrue();
  }

  @Test void anUnconfirmedApprovalStaysClosedUntilUdpAnswersAndIsThenRemoved() throws Exception {
    promoted();
    var worker=internet();
    worker.ensure(id);
    var journal=JSON.createObjectNode();
    var state=internetState();
    journal.set("state",state);
    journal.set("flight",OpenDataWire.event(UUID.randomUUID(),tenant,id,state,1,"APPROVE",null,hash(state),UUID.randomUUID(),java.time.Instant.now()));
    doThrow(new SecurityException()).when(channel).openData(any(),anyBoolean(),any());
    db.sql("update ouf_onboarding.csv_open_data set journal=cast(:j as jsonb),due_at=clock_timestamp() where source_id=:s")
        .param("s",id).param("j",canonical(journal)).update();
    assertThat(worker.step(false)).isTrue();
    assertThat(worker.read(id,false).path("result").asText()).isEqualTo("REFUSED");
    assertThat(worker.step(false)).isTrue();
    assertThat(worker.read(id,false).has("paused")).isTrue();
    assertThat(worker.gate(id,ref,true)).isEqualTo(VisibilityDelivery.Gate.WAIT);
    assertThat(worker.beforeVersion(id,JSON.createObjectNode())).isNull();
    var backup=new OpenDataRecovery(db,tenant);
    assertThat(backup.snapshot(id).path("unsettled").asBoolean()).isTrue();
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.csv_practice set column_access_enabled=true where practice_id=:p")
          .param("p",scope.practiceRef()).update();
    });
    when(grants.permitted(any(),any(),anyString(),anyString())).thenReturn(true);
    var page=new OpenData(worker,csv).page(user,scope.practiceRef());
    assertThat(page.path("publishing").asBoolean()).isTrue();
    assertThat(page.path("reason").asText()).isEqualTo("ACCESS");

    var applied=state.deepCopy().put("number",1).put("status","ACTIVE").put("stateHash",hash(journal));
    applied.putObject("rule").putArray("columns");
    doAnswer(c->{
      ObjectNode q=c.getArgument(0);
      var reply=q.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      reply.set("state",applied);
      return reply;
    }).when(channel).openData(any(),eq(true),any());
    dueInternet();
    assertThat(worker.step(false)).isTrue();
    var closing=worker.read(id,false);
    assertThat(closing.at("/flight/action").asText()).isEqualTo("STOP");
    assertThat(closing.at("/flight/number").asLong()).isEqualTo(2);
    assertThat(closing.has("unsettled")).isFalse();
    assertThat(worker.gate(id,ref,true)).isEqualTo(VisibilityDelivery.Gate.HIDE);
  }

  // The renewal holds the source, then the execution, then this row.
  @Test void aFailedDraftNeverDeadlocksWithTheRenewal() throws Exception {
    promoted();
    var worker=internet();
    worker.ensure(id);
    db.sql("""
        update ouf_onboarding.csv_open_data set journal=jsonb_build_object('flight',jsonb_build_object(
          'action','PREPARE','eventId',cast(:event as text),'bundleRef',:ref)),
          attempts=128,first_at=clock_timestamp()-interval '48 hours',due_at=clock_timestamp()-interval '1 second' where source_id=:s
        """).param("s",id).param("event",UUID.randomUUID()).param("ref",ref).update();
    doThrow(new SecurityException()).when(channel).openData(any(),anyBoolean(),any());
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var other=new java.util.concurrent.atomic.AtomicReference<Future<Boolean>>();
      transactions.executeWithoutResult(status->{
        db.sql("select source_id from ouf_onboarding.source where source_id=:s for update").param("s",id).query(String.class).single();
        db.sql("select practice_id from ouf_onboarding.csv_execution where practice_id=:p for update")
            .param("p",scope.practiceRef()).query(UUID.class).single();
        other.set(pool.submit(()->worker.step(false)));
        try { Thread.sleep(500); } catch(InterruptedException e) { throw new IllegalStateException(e); }
        assertThat(worker.gate(id,ref,true)).isEqualTo(VisibilityDelivery.Gate.WAIT);
      });
      other.get().get(20,TimeUnit.SECONDS);
    }
    worker.step(false);
    assertThat(worker.read(id,false).path("result").asText()).isEqualTo("REFUSED");
  }

  @Test void openDataSecondWindowCannotReplaceACompletedPreparation() throws Exception {
    openDataPreview(false);
  }

  @Test void publicAddressRequiresViewedCurrentDistribution() throws Exception {
    openDataPreview(true);
  }

  private void openDataPreview(boolean addresses) throws Exception {
    promoted();
    var f=new OpenDataRuleTest();
    var config=OpenDataRuleTest.SETTINGS;
    if(addresses) {
      f.model.withArray("/plan/groups").addObject().put("action","INCLUDE").putArray("key").add("reserved");
      config=new OpenDataSettings(config.personRoots(),config.organizationRoots(),config.addressRoots(),
          "https://p.invalid/opendata",config.offices(),config.themes(),config.frequencies(),config.hvdCategories(),
          config.reviewOffice(),config.license(),Map.of(),true);
    }
    var worker=new OpenDataDelivery(db,transactions,config,new RowVisibility(db,transactions,grants,60),
        channel,semantic,tenant,java.time.Instant.EPOCH.toString());
    var practice=scope.practiceRef();
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.csv_practice set column_access_enabled=true where practice_id=:p").param("p",practice).update();
      db.sql("update ouf_onboarding.csv_receipt set model=:m where practice_id=:p")
          .param("p",practice).param("m",canonical(f.model)).update();
    });
    when(grants.permitted(any(),any(),anyString(),anyString())).thenReturn(true);
    doReturn(f.release).when(semantic).catalog(tenant);
    doReturn(f.release).when(semantic).readerCatalog(tenant,true);
    doAnswer(c->f.familyReply(c.getArgument(1))).when(semantic).families(eq(tenant),any(),anyBoolean());
    var visible=new VisibilityStore(db);
    visible.ensure(tenant,id);
    var m=visible.read(tenant,id,false).orElseThrow();
    m.log.set("state",f.visible.put("bundleRef",ref).put("stateHash",hash(f.model)).put("withdrawn",false));
    visible.save(m);
    var state=internetState();
    when(channel.openData(any(),eq(true),any())).thenAnswer(c->{
      ObjectNode q=c.getArgument(0);
      var reply=q.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      reply.set("state",state.deepCopy());
      return reply;
    });
    when(channel.openData(any(),eq(false),any())).thenAnswer(c->{
      ObjectNode event=c.getArgument(0);
      var reply=JSON.createObjectNode().put("bodyHash",hash(event)).put("applied",true).put("duplicate",false)
          .put("receiptRef",UUID.randomUUID().toString());
      reply.set("eventId",event.get("eventId"));
      state.putObject("draft").put("number",1).put("status","READY").put("draftHash",hash(event)).putArray("signals");
      if(addresses) state.withObject("/draft").put("rows",1);
      reply.set("state",state);
      return reply;
    });
    worker.ensure(id);
    assertThat(worker.step(false)).isTrue();
    var api=new OpenData(worker,csv);
    var page=api.page(user,practice);
    var body=JSON.createObjectNode().put("practice",practice.toString()).put("commandId",UUID.randomUUID().toString())
        .put("baseNumber",0).put("baseHash",VisibilityWire.EMPTY);
    body.set("visibilityHash",page.required("visibilityHash"));
    body.set("draftVersion",page.required("draftVersion"));
    body.set("input",f.input);
    api.post(user,"prepare",VisibilityTest.bytes(body));
    assertThat(worker.step(false)).isTrue();
    if(addresses) {
      var ready=api.page(user,practice);
      var reader=mock(RowCsvPractice.class);
      when(reader.published(user,practice)).thenReturn(new RowCsvPractice.Published(id,"type",ref,"",Map.of(),f.empty,List.of()));
      var preview=new OpenData(worker,reader);
      var request=JSON.createObjectNode().put("practice",practice.toString()).put("part","FILE").putNull("cursor");
      request.set("cardHash",ready.required("cardHash"));
      request.set("draftHash",ready.requiredAt("/state/draft/draftHash"));
      var approve=JSON.createObjectNode().put("practice",practice.toString()).put("commandId",UUID.randomUUID().toString())
          .put("decision","APPROVE");
      approve.set("cardHash",ready.get("cardHash"));
      var distribution=parse(getClass().getResourceAsStream("/d245/c-preview.json").readAllBytes());
      distribution.withArray("header").set(2,JSON.getNodeFactory().textNode("a"));
      distribution.set("draftHash",request.get("draftHash"));
      distribution.withArray("/items/0/values").set(0,JSON.getNodeFactory().textNode(
          "https://p.invalid/opendata/test/oggetti/"+distribution.at("/items/0/id").asText()));
      java.util.function.Function<ObjectNode,ObjectNode> udp=query->{
        assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(query.size()).isEqualTo(8);
        return distribution.deepCopy();
      };
      assertThatThrownBy(()->preview.post(user,"decide",VisibilityTest.bytes(approve),ignored->null,udp))
          .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(412));
      preview.preview(user,VisibilityTest.bytes(request),udp);
      var restarted=new OpenData(worker,reader);
      assertThatThrownBy(()->restarted.post(user,"decide",VisibilityTest.bytes(approve),ignored->null,
          q->udp.apply(q).put("draftHash",hash(f.model))))
          .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(412));
      assertThat(worker.read(id,false).has("flight")).isFalse();
      restarted.post(user,"decide",VisibilityTest.bytes(approve),ignored->null,udp);
      assertThat(worker.read(id,false).at("/flight/draftHash")).isEqualTo(request.get("draftHash"));
      return;
    }
    state.putObject("waiting").put("code","EXCLUDED_ROWS_UNKNOWN").put("rows",7);
    db.sql("""
        update ouf_onboarding.csv_open_data set journal=jsonb_set(journal,'{state,waiting}',
          cast(:waiting as jsonb)) where source_id=:s
        """).param("s",id).param("waiting",canonical(state.get("waiting"))).update();
    org.springframework.test.util.ReflectionTestUtils.setField(worker.visibility,"openData",true);
    assertThat(worker.visibility.publications(user).at("/0/toDecide").asInt()).isEqualTo(7);
    for(String code:List.of("EDITION_FAILED","COLUMNS_CHANGED","EMPTY")) {
      db.sql("""
          update ouf_onboarding.csv_open_data set journal=jsonb_set(jsonb_set(journal,'{state,waiting,code}',to_jsonb(:code::text)),
            '{state,status}','"HELD"') where source_id=:s
          """).param("s",id).param("code",code).update();
      var item=worker.visibility.publications(user).get(0);
      assertThat(item.has("toDecide")).isFalse();
      assertThat(item.path("internetStopped").asBoolean()).isTrue();
    }
    db.sql("""
        update ouf_onboarding.csv_open_data set journal=jsonb_set(jsonb_set(journal,'{state,waiting}',cast(:waiting as jsonb)),
          '{state,status}','"OFF"') where source_id=:s
        """).param("s",id).param("waiting",canonical(state.get("waiting"))).update();
    var ready=api.page(user,practice);
    var reader=mock(RowCsvPractice.class);
    when(reader.published(user,practice)).thenReturn(new RowCsvPractice.Published(id,"type",ref,"",Map.of(),f.empty,List.of()));
    var preview=new OpenData(worker,reader);
    var request=JSON.createObjectNode().put("practice",practice.toString()).put("part","FILE").putNull("cursor");
    request.set("cardHash",ready.required("cardHash"));
    request.set("draftHash",ready.requiredAt("/state/draft/draftHash"));
    var row=JSON.createObjectNode().put("id",new UUID(0,0).toString()).put("valueHash",hash(f.model));
    java.util.function.Function<ObjectNode,ObjectNode> udp=query->{
      assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      int number=query.get("cursor").asInt(0);
      var reply=JSON.createObjectNode().put("contract",OpenDataWire.CONTRACT).put("partial",false);
      if(number<20) reply.put("nextCursor",Integer.toString(number+1));
      else reply.putNull("nextCursor");
      reply.set("draftHash",query.get("draftHash"));
      reply.putArray("header").add("id").add("a");
      var items=reply.putArray("items");
      for(int i=0;i<50;i++) {
        var item=items.addObject().put("id",new UUID(0,50*number+i).toString());
        item.set("valueHash",row.get("valueHash"));
        item.putArray("signals");
        item.putArray("values").add("Prova");
      }
      return reply;
    };
    do {
      var pageRead=preview.preview(user,VisibilityTest.bytes(request),udp);
      request.set("cursor",pageRead.get("nextCursor"));
    } while(!request.get("cursor").isNull());
    assertThat(worker.read(id,false).path("FILE").has(row.path("id").asText())).isFalse();
    var approve=JSON.createObjectNode().put("practice",practice.toString()).put("commandId",UUID.randomUUID().toString())
        .put("decision","APPROVE");
    approve.set("cardHash",ready.get("cardHash"));
    assertThatThrownBy(()->api.post(user,"decide",VisibilityTest.bytes(approve))).isInstanceOfSatisfying(
        DomainFailure.class,e->assertThat(e.code()).isEqualTo("OPEN_DATA_DRAFT_CHANGED"));
    body.put("commandId",UUID.randomUUID().toString());
    f.input.put("title","Altra proposta");
    assertThatThrownBy(()->api.post(user,"prepare",VisibilityTest.bytes(body))).isInstanceOfSatisfying(
        DomainFailure.class,e->assertThat(e.code()).isEqualTo("OPEN_DATA_DRAFT_CHANGED"));
    body.set("draftVersion",ready.required("draftVersion"));
    f.input.putArray("rows").add(row.put("publish",false));
    var restarted=new OpenData(internet(),reader);
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    var saved=restarted.post(user,"prepare",VisibilityTest.bytes(body),ignored->null,query->{
      assertThat(query.get("draftHash")).isEqualTo(request.get("draftHash"));
      var reply=udp.apply(query);
      var items=reply.withArray("items");
      switch(calls.incrementAndGet()) {
        case 1 -> {
          assertThat(query.get("cursor").isNull()).isTrue();
          while(items.size()>12) items.remove(12);
          reply.put("partial",true).put("nextCursor","resume");
        }
        case 2 -> {
          assertThat(query.get("cursor").asText()).isEqualTo("resume");
          for(int i=0;i<12;i++) items.remove(0);
        }
        default -> throw new AssertionError();
      }
      return reply;
    });
    assertThat(calls.get()).isEqualTo(2);
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_open_data_preview where tenant_id=:t and source_id=:s")
        .param("t",tenant).param("s",id).query(Integer.class).single()).isZero();
    assertThat(restarted.post(user,"prepare",VisibilityTest.bytes(body))).isEqualTo(saved);
    assertThat(worker.read(id,false).at("/flight/rule/rows/0")).isEqualTo(row);
    assertThat(worker.step(false)).isTrue();
    assertThatThrownBy(()->preview.preview(user,VisibilityTest.bytes(request),q->{throw new AssertionError();}))
        .isInstanceOf(DomainFailure.class);
    state.put("status","STOPPED").put("number",1);
    assertThat(api.page(user,practice,true).path("verifying").asBoolean()).isTrue();
    assertThat(worker.step(false)).isTrue();
    var updated=api.page(user,practice);
    assertThat(updated.path("verifying").asBoolean()).isFalse();
    assertThat(updated.at("/state/status").asText()).isEqualTo("STOPPED");
    assertThat(updated.at("/input/rows/0")).isEqualTo(row);
  }

  @Test void openDataLostStopSurvivesThreeDaysRestartAndRestoreOfAnOlderCopy() throws Exception {
    promoted();
    var practice=scope.practiceRef();
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.csv_practice set column_access_enabled=true where practice_id=:p")
          .param("p",practice).update();
    });
    when(grants.permitted(any(),any(),anyString(),anyString())).thenReturn(true);
    var worker=internet();
    worker.ensure(id);
    var initial=internetState();
    var stopped=initial.deepCopy().put("number",1).put("status","STOPPED").put("stateHash",hash(initial));
    var sent=new ArrayList<ObjectNode>();
    var offline=new java.util.concurrent.atomic.AtomicBoolean(true);
    when(channel.openData(any(),eq(true),any())).thenAnswer(call->{
      ObjectNode q=call.getArgument(0);
      var reply=q.deepCopy().retain("eventId","bodyHash");
      if(sent.isEmpty()) {
        reply.put("status","ABSENT").set("state",initial);
      } else {
        if(offline.getAndSet(false)) throw RowRetry.unavailable(507,List.of("bad"));
        assertThat(q.path("eventId")).isEqualTo(sent.getFirst().get("eventId"));
        assertThat(q.path("bodyHash").asText()).isEqualTo(hash(sent.getFirst()));
        reply.put("applied",true).put("duplicate",true).put("receiptRef",UUID.randomUUID().toString()).set("state",stopped);
      }
      return reply;
    });
    when(channel.openData(any(),eq(false),any())).thenAnswer(call->{
      sent.add(call.getArgument(0));
      throw new RowDelivery.Transient(30,503);
    });
    assertThat(worker.step(false)).isTrue();
    var commands=new OpenData(worker,csv);
    var command=JSON.createObjectNode().put("practice",practice.toString()).put("commandId",UUID.randomUUID().toString());
    var colleague=new PrincipalContext("other",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(RowVisibility.OTHERS));
    assertThatThrownBy(()->commands.post(colleague,"stop",VisibilityTest.bytes(command))).isInstanceOf(SecurityException.class);
    String excluded=UUID.randomUUID().toString();
    db.sql("""
        update ouf_onboarding.csv_open_data set journal=jsonb_set(journal,'{exclusions}',
          cast(:proof as jsonb)) where source_id=:s
        """).param("s",id).param("proof",canonical(JSON.createObjectNode().put(excluded,hash(initial)))).update();
    commands.post(user,"stop",VisibilityTest.bytes(command));
    assertThat(worker.step(true)).isTrue();
    assertThat(worker.step(true)).isFalse();
    assertThat(worker.read(id,false).at("/flight/action").asText()).isEqualTo("STOP");
    assertThat(worker.gate(id,ref,true)).isEqualTo(VisibilityDelivery.Gate.HIDE);
    travel(java.time.Duration.ofHours(72));
    assertThat(udp.readable(ref)).isFalse();
    db.sql("""
        update ouf_onboarding.csv_open_data set first_at=first_at-interval '72 hours',attempts=150
        where source_id=:s
        """).param("s",id).update();
    var backup=new OpenDataRecovery(db,tenant);
    var epoch=java.time.Instant.now().minusSeconds(1);
    var recovery=new VisibilityRecovery(db,tenant,epoch);
    org.springframework.test.util.ReflectionTestUtils.setField(recovery,"internet",backup);
    var exported=parseFile(canonical(transactions.execute(status->recovery.snapshot())));
    var item=exported.requiredAt("/publications/0");
    var snapshot=item.required("openData");
    db.sql("""
        update ouf_onboarding.csv_open_data set journal='{}',attempts=0,first_at=null,waiting=null,due_at=null
        where source_id=:s
        """).param("s",id).update();
    transactions.executeWithoutResult(status->recovery.restore(exported));
    assertThat(hash(backup.snapshot(id))).isEqualTo(hash(snapshot));
    assertThat(internet().read(id,false).path("exclusions").path(excluded).asText()).isEqualTo(hash(initial));
    commands.post(user,"stop",VisibilityTest.bytes(command.put("commandId",UUID.randomUUID().toString())));
    assertThat(internet().step(true)).isFalse();
    assertThat(db.sql("select attempts from ouf_onboarding.csv_open_data where source_id=:s")
        .param("s",id).query(Integer.class).single()).isEqualTo(150);
    assertThat(db.sql("select alert from ouf_onboarding.csv_open_data_attention where source_id=:s")
        .param("s",id).query(Boolean.class).single()).isTrue();
    dueInternet();
    assertThat(internet().step(true)).isTrue();
    var later=backup.snapshot(id);
    assertThat(later.at("/progress/attempts").asLong()).isEqualTo(151);
    assertThat(later.at("/progress/firstAt")).isEqualTo(snapshot.at("/progress/firstAt"));
    transactions.executeWithoutResult(status->backup.restore(id,item,java.time.Instant.now()));
    assertThat(backup.snapshot(id)).isEqualTo(later);
    dueInternet();
    assertThat(internet().step(true)).isTrue();
    assertThat(worker.read(id,false).at("/state/status").asText()).isEqualTo("STOPPED");
    assertThat(sent).hasSize(1);
    commands.post(user,"stop",VisibilityTest.bytes(command));
    assertThat(worker.step(true)).isFalse();
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_open_data_history where source_id=:s and kind='STOP_DELAYED'")
        .param("s",id).query(Integer.class).single()).isOne();
    assertThat(worker.read(id,false).has("blocked")).isFalse();
  }

  @Test void visibilityCommandsRaceAndRecoverWithoutTheOriginalFile() throws Exception {
    promoted();
    loadedRows();
    var practice=scope.practiceRef();
    var model=new RowCsvAccessTest().basis;
    RowCsvAccessTest.link(model);
    // Keep the publication and the actual approval. Supply the column-policy fixture for its immutable receipt.
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.csv_practice set column_access_enabled=true where practice_id=:p")
          .param("p",practice).update();
      db.sql("update ouf_onboarding.csv_receipt set model=:m where practice_id=:p")
          .param("p",practice).param("m",canonical(model)).update();
    });
    clearInvocations(store);
    when(grants.permitted(any(),any(),anyString(),anyString())).thenReturn(true);
    var service=new RowVisibility(db,transactions,grants,60);
    var worker=new VisibilityDelivery(db,transactions,Optional.of(channel),tenant,true,java.time.Instant.EPOCH.toString(),60);
    var journal=new VisibilityStore(db);
    journal.ensure(tenant,id);
    var initial=JSON.createObjectNode().put("bundleRef",ref).put("number",0).put("stateHash",hash(model)).put("withdrawn",false);
    var columns=new VisibilityPlan(model,null).fields.keySet();
    initial.set("open",VisibilityWire.open(columns,List.of()));
    when(channel.visibility(any(),eq(true),any())).thenAnswer(call->{
      ObjectNode q=call.getArgument(0);
      var reply=q.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      reply.set("state",initial);
      return reply;
    });
    assertThat(worker.step()).isTrue();
    var colleague=new PrincipalContext("other",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(RowVisibility.OTHERS));
    var command=JSON.createObjectNode().put("practice",practice.toString()).put("commandId",UUID.randomUUID().toString())
        .put("baseNumber",0).put("baseHash",hash(model));
    command.set("openColumns",initial.at("/open/columns"));
    var card=service.post(user,null,"visibility",VisibilityTest.bytes(command));
    assertThat(card.path("result").textValue()).isEqualTo("CARD");
    assertThat(service.page(user,practice).at("/card/opened/links/0").asText()).isEqualTo("urn:link");
    var decide=command.deepCopy().put("commandId",UUID.randomUUID().toString()).put("decision","APPROVE");
    decide.remove("openColumns");
    decide.set("cardId",card.get("cardId"));
    decide.set("cardHash",card.get("cardHash"));
    assertThatThrownBy(()->service.post(colleague,null,"decide",VisibilityTest.bytes(decide))).isInstanceOf(SecurityException.class);
    var close=command.deepCopy().put("commandId",UUID.randomUUID().toString()).put("baseHash",VisibilityWire.EMPTY);
    close.putArray("openColumns");
    var barrier=new CyclicBarrier(2);
    try(var pool=Executors.newFixedThreadPool(2)) {
      Callable<ObjectNode> action=()->{
        barrier.await(10,TimeUnit.SECONDS);
        return service.post(colleague,null,"visibility",VisibilityTest.bytes(close));
      };
      var one=pool.submit(action);
      var two=pool.submit(action);
      assertThat(one.get(15,TimeUnit.SECONDS)).isEqualTo(two.get(15,TimeUnit.SECONDS));
      assertThat(one.get().path("result").textValue()).isEqualTo("CLOSING");
    }
    assertThatThrownBy(()->service.post(user,null,"decide",VisibilityTest.bytes(decide))).isInstanceOfSatisfying(
        DomainFailure.class,e->assertThat(e.code()).isEqualTo("VISIBILITY_CARD_STALE"));
    assertThatThrownBy(()->service.post(colleague,null,"visibility",VisibilityTest.bytes(close.deepCopy().put("baseNumber",3))))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("VISIBILITY_COMMAND_REUSED"));
    var view=service.page(user,practice);
    assertThat(view.at("/notice/actor").asText()).isEqualTo("other");
    assertThat(view.at("/history/0/kind").asText()).isEqualTo("CLOSE");
    assertThat(view.path("history").size()).isEqualTo(2);
    var recovery=new VisibilityRecovery(db,tenant,java.time.Instant.now().minusSeconds(1));
    var backup=recovery.snapshot();
    assertThat(backup.at("/publications/0/pending").has(close.path("commandId").asText())).isTrue();
    transactions.executeWithoutResult(status->recovery.restore(backup));
    var checkpoint=journal.read(tenant,id,false).orElseThrow().log;
    transactions.executeWithoutResult(status->recovery.restore(backup));
    assertThat(journal.read(tenant,id,false).orElseThrow().log).isEqualTo(checkpoint);
    assertThat(worker.step()).isTrue(); // Compare the restored state before applying the pending close.
    var pending=journal.read(tenant,id,false).orElseThrow().flight();
    assertThat(pending.get("decisionRef")).isEqualTo(close.get("commandId"));
    var restricted=initial.deepCopy().put("number",1).put("stateHash",hash(pending));
    restricted.set("open",VisibilityWire.open(List.of(),List.of()));
    var receipt=JSON.createObjectNode().put("bodyHash",hash(pending)).put("eventId",pending.get("eventId").asText())
        .put("receiptRef",UUID.randomUUID().toString()).put("duplicate",true).put("applied",true);
    receipt.set("state",restricted);
    doThrow(new RowDelivery.Transient(400,429)).when(channel).visibility(any(),eq(false),any());
    assertThat(worker.step()).isTrue();
    assertThat(worker.step()).isFalse();
    assertThat(journal.read(tenant,id,false).orElseThrow().flight()).isEqualTo(pending);
    db.sql("update ouf_onboarding.csv_visibility set due_at=clock_timestamp() where tenant_id=:t")
        .param("t",tenant).update();
    doReturn(receipt).when(channel).visibility(any(),eq(true),any());
    var restart=new VisibilityDelivery(db,transactions,Optional.of(channel),tenant,true,java.time.Instant.EPOCH.toString(),60);
    assertThat(restart.step()).isTrue();
    assertThat(journal.read(tenant,id,false).orElseThrow().busy()).isFalse();
    assertThat(journal.published(tenant,id,practice).orElseThrow().current().at("/open/columns").size()).isZero();
    assertThat(journal.published(tenant,id,UUID.randomUUID())).isEmpty();
    transactions.executeWithoutResult(status->{
      var wrong=journal.read(tenant,id,true).orElseThrow();
      wrong.current().put("bundleRef",ref+"-other");
      journal.save(wrong);
      assertThat(journal.published(tenant,id,practice)).isEmpty();
      status.setRollbackOnly();
    });
    verify(channel,times(1)).visibility(any(),eq(false),any());
    var without=new VisibilityRecovery(db,tenant,java.time.Instant.now().minusMillis(100));
    transactions.executeWithoutResult(status->without.restore(null));
    assertThat(service.page(user,practice).hasNonNull("card")).isFalse();
    doAnswer(call->{
      ObjectNode q=call.getArgument(0);
      var reply=q.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      reply.set("state",restricted);
      return reply;
    }).when(channel).visibility(any(),eq(true),any());
    assertThat(restart.step()).isTrue();
    assertThat(service.page(colleague,practice).hasNonNull("card")).isFalse();
    var proof=service.page(user,practice).required("card");
    var confirm=JSON.createObjectNode().put("practice",practice.toString()).put("commandId",UUID.randomUUID().toString())
        .put("baseNumber",1).put("baseHash",hash(pending));
    confirm.set("cardId",proof.get("cardId"));
    confirm.set("cardHash",proof.get("cardHash"));
    assertThatThrownBy(()->service.post(colleague,null,"confirm",VisibilityTest.bytes(confirm))).isInstanceOf(SecurityException.class);
    for(int i=0;i<2;i++) {
      confirm.put("commandId",UUID.randomUUID().toString());
      assertThat(service.post(user,null,"confirm",VisibilityTest.bytes(confirm)).path("result").textValue()).isEqualTo("CONFIRMED");
    }
    verifyNoInteractions(store);
  }

  @Test void visibilityMismatchStopsRenewalBeforeRealignment() throws Exception {
    promoted();
    var worker=new VisibilityDelivery(db,transactions,Optional.of(channel),tenant,true,java.time.Instant.EPOCH.toString(),60);
    var journal=new VisibilityStore(db);
    journal.ensure(tenant,id);
    var base=JSON.createObjectNode().put("bundleRef",ref).put("number",3).put("stateHash",hash(pin)).put("withdrawn",false);
    base.set("open",VisibilityWire.open(List.of(),List.of()));
    var m=journal.read(tenant,id,false).orElseThrow();
    m.log.set("state",base);
    journal.save(m);
    var remote=base.deepCopy().put("stateHash",hash(source));
    remote.set("open",VisibilityWire.open(List.of("urn:example:property"),List.of()));
    when(channel.visibility(any(),eq(true),any())).thenAnswer(call->{
      ObjectNode q=call.getArgument(0);
      var reply=q.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      reply.set("state",remote);
      return reply;
    });
    assertThat(worker.step()).isTrue();
    assertThat(worker.step()).isFalse();
    var job=renewal();
    org.springframework.test.util.ReflectionTestUtils.setField(job,"visibility",worker);
    job.renew();
    assertThat(db.sql("select count(*) from ouf_onboarding.row_control_event where source_id=:s and closing")
        .param("s",id).query(Integer.class).single()).isEqualTo(1);
    var pending=journal.read(tenant,id,false).orElseThrow();
    assertThat(pending.log.has("awaitClosing")).isFalse();
    assertThat(pending.flight().path("action").asText()).isEqualTo("CLOSE");
    assertThat(pending.flight().at("/open/columns").size()).isZero();
    assertThat(pending.flight().get("baseHash")).isEqualTo(remote.get("stateHash"));
  }

  @Test void visibilityRecoveryPreservesWithdrawalAndRequeuesBothRecipients() throws Exception {
    promoted();
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",id).update();
    var epoch=java.time.Instant.now().minusSeconds(1);
    var command=new VisibilityRecovery(db,tenant,epoch);
    var backup=command.snapshot();
    var body=(ObjectNode)backup.at("/withdrawals/0/message");
    assertThat(body.size()).isEqualTo(7);
    transactions.executeWithoutResult(status->command.restore(backup));
    var job=new VisibilityWithdrawals(db,transactions,channel,tenant,epoch);
    when(channel.visibility(any(),eq(true),any())).thenAnswer(call->{
      ObjectNode q=call.getArgument(0);
      return q.deepCopy().retain("eventId","bodyHash").put("status","ABSENT").putNull("state");
    });
    when(channel.dispatch(eq(body),anyString(),any())).thenAnswer(call->JSON.createObjectNode()
        .put("eventId",body.path("eventId").asText()).put("bodyHash",hash(body))
        .put("receiptRef",UUID.randomUUID().toString()).put("duplicate",true));
    assertThat(job.step()).isTrue();
    transactions.executeWithoutResult(status->command.restore(backup));
    assertThat(job.step()).isFalse();
    for(String to:List.of("UDP","INGESTION_RUNTIME")) verify(channel).dispatch(eq(body),eq(to),any());
    assertThat(command.snapshot().at("/withdrawals/0/message")).isEqualTo(body);
    doAnswer(call->{
      ObjectNode q=call.getArgument(0);
      var absent=q.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      absent.putObject("state").put("bundleRef",ref).put("withdrawn",true).put("stateHash",hash(body))
          .put("number",1).set("open",VisibilityWire.open(List.of(),List.of()));
      return absent;
    }).when(channel).visibility(any(),eq(true),any());
    doThrow(new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null))
        .when(channel).dispatch(eq(body),eq("INGESTION_RUNTIME"),any());
    var again=new VisibilityWithdrawals(db,transactions,channel,tenant,epoch.plusSeconds(1));
    assertThat(again.step()).isTrue();
    assertThat(again.step()).isFalse();
    verify(channel,times(1)).dispatch(eq(body),eq("UDP"),any());
    verify(channel,times(2)).dispatch(eq(body),eq("INGESTION_RUNTIME"),any());
    assertThat(db.sql("select count(*) from ouf_onboarding.row_control_delivery where event_id=:id and state='ACK'")
        .param("id",VisibilityWire.uuid(body.get("eventId"))).query(Integer.class).single()).isEqualTo(2);
  }

  private VisibilityPeer peer;
  private RowVisibility pageOf;
  private String first,second;

  /** The columns of the publication, all public, and a UDP that keeps its own state. */
  private VisibilityDelivery visible(java.time.Instant epoch) throws Exception {
    promoted();
    loadedRows();
    var model=new RowCsvAccessTest().basis;
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.csv_practice set column_access_enabled=true where practice_id=:p")
          .param("p",scope.practiceRef()).update();
      db.sql("update ouf_onboarding.csv_receipt set model=:m where practice_id=:p")
          .param("p",scope.practiceRef()).param("m",canonical(model)).update();
    });
    when(grants.permitted(any(),any(),anyString(),anyString())).thenReturn(true);
    var columns=new ArrayList<>(new VisibilityPlan(model,null).fields.keySet());
    assertThat(columns).hasSize(2);
    first=columns.get(0);
    second=columns.get(1);
    peer=new VisibilityPeer(ref,columns);
    when(channel.visibility(any(),anyBoolean(),any())).thenAnswer(call->{
      java.util.function.BooleanSupplier turn=call.getArgument(2);
      if(!turn.getAsBoolean()) throw new SecurityException();
      return peer.visibility(call.getArgument(0),call.getArgument(1));
    });
    when(channel.dispatch(any(),anyString(),any())).thenAnswer(call->{
      ObjectNode body=call.getArgument(0);
      return "UDP".equals(call.getArgument(1))?peer.withdraw(body):JSON.createObjectNode()
          .put("eventId",body.get("eventId").asText()).put("bodyHash",hash(body))
          .put("receiptRef",UUID.randomUUID().toString()).put("duplicate",false);
    });
    pageOf=new RowVisibility(db,transactions,grants,60);
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"cutoff",epoch.toString());
    new VisibilityStore(db).ensure(tenant,id);
    return worker(epoch);
  }

  private VisibilityDelivery worker(java.time.Instant epoch) {
    return new VisibilityDelivery(db,transactions,Optional.of(channel),tenant,true,epoch.toString(),60);
  }

  private int visibilityDue() {
    return db.sql("update ouf_onboarding.csv_visibility set due_at=clock_timestamp() where tenant_id=:t and due_at is not null")
        .param("t",tenant).update();
  }

  private long visibilityWait() {
    return db.sql("select extract(epoch from due_at-clock_timestamp())::bigint from ouf_onboarding.csv_visibility where tenant_id=:t")
        .param("t",tenant).query(Long.class).single();
  }

  private boolean visibilityAlert() {
    return db.sql("select exists(select from ouf_onboarding.csv_visibility_pauses where tenant_id=:t and alert)")
        .param("t",tenant).query(Boolean.class).single();
  }

  private VisibilityMachine journal() { return new VisibilityStore(db).read(tenant,id,false).orElseThrow(); }

  /** Time passes, without any new failure and without any person. */
  private void settleVisibility(VisibilityDelivery worker) {
    for(int i=0;i<10;i++) {
      visibilityDue();
      worker.closing(id); // The shorter permit has been queued.
      if(!worker.step() && !journal().busy()) return;
    }
  }

  private VisibilityDelivery.Gate gateNow(VisibilityDelivery worker) {
    return transactions.execute(status->worker.gate(id,ref));
  }

  private VisibilityDelivery.Gate gate(VisibilityDelivery worker) {
    for(int i=0;i<3;i++) {
      var gate=gateNow(worker);
      if(gate!=VisibilityDelivery.Gate.WAIT) return gate;
      settleVisibility(worker);
    }
    return VisibilityDelivery.Gate.WAIT;
  }

  private ObjectNode ask(PrincipalContext actor,String action,java.util.function.Consumer<ObjectNode> fill) {
    var state=journal().current();
    var body=JSON.createObjectNode().put("practice",scope.practiceRef().toString()).put("commandId",UUID.randomUUID().toString())
        .put("baseNumber",state.get("number").asLong()).put("baseHash",state.get("stateHash").asText());
    fill.accept(body);
    return pageOf.post(actor,"Nome "+actor.subjectId(),action,VisibilityTest.bytes(body));
  }

  private String choose(PrincipalContext actor,String... columns) {
    return ask(actor,"visibility",body->body.set("openColumns",JSON.valueToTree(new TreeSet<>(List.of(columns)))))
        .get("result").textValue();
  }

  private void openWithCard(String... columns) {
    assertThat(choose(user,columns)).isEqualTo("CARD");
    var card=pageOf.page(user,scope.practiceRef()).required("card");
    assertThat(ask(user,"decide",body->{
      body.put("decision","APPROVE").set("cardId",card.get("cardId"));
      body.set("cardHash",card.get("cardHash"));
    }).get("result").textValue()).isEqualTo("APPROVED");
  }

  // UDP or IAM stopped for more than a day, the service itself stopped, many attempts: only a signal.
  @Test void visibilityDeliveryNeverStops() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    assertThat(choose(user,second)).isEqualTo("CLOSING");
    peer.down=new RowDelivery.Transient(0,503);
    assertThat(worker.step()).isTrue();
    assertThat(visibilityWait()).isBetween(3L,6L);
    assertThat(visibilityAlert()).isFalse();
    db.sql("update ouf_onboarding.csv_visibility set attempts=400,first_at=clock_timestamp()-interval '30 hours' where tenant_id=:t")
        .param("t",tenant).update();
    visibilityDue();
    assertThat(worker(java.time.Instant.EPOCH).step()).isTrue();
    assertThat(visibilityWait()).isBetween(700L,900L);
    assertThat(visibilityAlert()).isTrue();
    assertThat(pageOf.page(user,scope.practiceRef()).path("closing").asBoolean()).isTrue();
    peer.down=null;
    visibilityDue();
    assertThat(worker(java.time.Instant.EPOCH).step()).isTrue();
    assertThat(peer.columns()).containsExactly(second);
    assertThat(journal().busy()).isFalse();
    assertThat(visibilityAlert()).isFalse();
    // Stopped during a simple comparison. At the restart it is not already over.
    db.sql("""
        update ouf_onboarding.csv_visibility set first_at=clock_timestamp()-interval '3 days',attempts=1,fence=gen_random_uuid(),
          due_at=clock_timestamp()-interval '3 days' where tenant_id=:t
        """).param("t",tenant).update();
    assertThat(gate(worker(java.time.Instant.EPOCH))).isEqualTo(VisibilityDelivery.Gate.ALIGNED);
  }

  // A 403 while a policy changes, a turn that ends while waiting for the source: the same event goes on.
  @Test void visibilityRefusalIsReportedAndTriedAgain() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    choose(user,second);
    peer.refusals.add(new SecurityException());
    assertThat(worker.step()).isTrue();
    var event=journal().flight();
    assertThat(visibilityWait()).isBetween(700L,900L);
    assertThat(visibilityAlert()).isTrue();
    visibilityDue();
    assertThat(worker.step()).isTrue();
    assertThat(peer.wire).containsExactly(event);
    assertThat(visibilityAlert()).isFalse();

    openWithCard(first,second);
    var opening=journal().flight();
    doAnswer(call->{ // The turn of 60 seconds has passed in the meantime.
      db.sql("update ouf_onboarding.csv_visibility set due_at=clock_timestamp() where tenant_id=:t").param("t",tenant).update();
      java.util.function.BooleanSupplier turn=call.getArgument(2);
      if(!turn.getAsBoolean()) throw new SecurityException();
      return peer.visibility(call.getArgument(0),call.getArgument(1));
    }).doAnswer(call->peer.visibility(call.getArgument(0),call.getArgument(1))).when(channel).visibility(any(),anyBoolean(),any());
    assertThat(worker.step()).isTrue();
    assertThat(visibilityWait()).isLessThan(10);
    assertThat(visibilityAlert()).isFalse();
    visibilityDue();
    assertThat(worker.step()).isTrue();
    assertThat(peer.wire).containsExactly(event,opening);
    assertThat(peer.columns()).containsExactly(first,second);
  }

  @Test void malformedVisibilityEventIsReplacedAndAnOpeningIsAskedAgain() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    choose(user,second);
    var invalid=new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
    peer.refusals.add(invalid);
    assertThat(worker.step()).isTrue();
    var refused=journal().flight();
    visibilityDue();
    assertThat(worker.step()).isTrue();
    var next=journal().flight();
    assertThat(next.get("eventId")).isNotEqualTo(refused.get("eventId"));
    assertThat(next.get("open")).isEqualTo(refused.get("open"));
    settleVisibility(worker);
    assertThat(peer.columns()).containsExactly(second);
    assertThat(peer.wire).hasSize(1);

    openWithCard(first,second);
    peer.refusals.add(invalid);
    assertThat(worker.step()).isTrue();
    visibilityDue();
    assertThat(worker.step()).isTrue();
    settleVisibility(worker);
    assertThat(peer.columns()).containsExactly(second); // The approval was for that event only.
    assertThat(journal().busy()).isFalse();
    var page=pageOf.page(user,scope.practiceRef());
    assertThat(page.path("hidden").asBoolean()).isFalse();
    assertThat(page.get("review")).isEqualTo(JSON.valueToTree(List.of(first,second)));
    openWithCard(first,second);
    settleVisibility(worker);
    assertThat(peer.columns()).containsExactly(first,second);
  }

  // Refused with the new state. The column stays public until the closure leaves again: at once, with nobody's help.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"VERSION","REVISION","UNKNOWN"})
  void closureOvertakenByANewVersionLeavesAgainAtOnce(String entered) throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    assertThat(choose(user,second)).isEqualTo("CLOSING");
    var beforeVersion=pageOf.page(user,scope.practiceRef()).required("withdrawal");
    // The attempts of an earlier interruption do not slow it down.
    db.sql("update ouf_onboarding.csv_visibility set attempts=50,first_at=clock_timestamp() where tenant_id=:t").param("t",tenant).update();
    String next=entered.equals("REVISION")?ref:UUID.randomUUID().toString();
    if(entered.equals("VERSION")) transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("""
          insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,bundle_hash,
            receipt_ref,artifact,approved_model,manifest)
          select :next,gen_random_uuid(),tenant_id,source_id,analysis_id,:h,receipt_ref,artifact,approved_model,manifest
          from ouf_onboarding.row_mapping_bundle where bundle_ref=:ref
          """).param("next",next).param("ref",ref).param("h",hash(JSON.getNodeFactory().textNode(next))).update();
    });
    peer.enter(next,List.of(first,second));
    assertThat(worker.step()).isTrue();
    if(entered.equals("UNKNOWN")) { // Not a publication of this source: report it, adopt nothing.
      assertThat(journal().current().get("bundleRef").asText()).isEqualTo(ref);
      assertThat(visibilityAlert()).isTrue();
      return;
    }
    assertThat(peer.wire).isEmpty();
    assertThat(peer.columns()).containsExactly(first,second);
    assertThat(visibilityWait()).isLessThanOrEqualTo(0);
    assertThat(worker.step()).isTrue();
    assertThat(peer.wire).hasSize(1);
    assertThat(peer.columns()).containsExactly(second);
    assertThat(peer.current().get("bundleRef").asText()).isEqualTo(next);
    if(entered.equals("VERSION")) {
      refusedRetirement(user,retirement(beforeVersion,"motivo"),409,"WITHDRAW_VERSION_CHANGED");
      assertThat(withdrawalEvents()).isZero();
    }
    assertThat(journal().busy()).isFalse();
  }

  /** Publications of other sources whose renewal is already due, as after a long interruption of UDP. */
  private void othersDue(int count) {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("create temp table others on commit drop as select 'other-'||n source,gen_random_uuid() practice,gen_random_uuid() publication,"
          +"gen_random_uuid() fresh,n from generate_series(1,:n) n").param("n",count).update();
      var changes=new LinkedHashMap<String,String>();
      changes.put("source","'source_id',o.source");
      changes.put("onboarding_version","'source_id',o.source,'onboarding_version_id',o.practice");
      changes.put("published_configuration","'source_id',o.source,'onboarding_version_id',o.practice,'publication_id',o.publication");
      changes.put("row_mapping_bundle","'source_id',o.source,'publication_id',o.publication,'bundle_ref',o.fresh,"
          +"'bundle_hash','sha256:'||lpad(o.n::text,64,'0')");
      changes.put("csv_practice","'source_id',o.source,'practice_id',o.practice,'asset_id',o.fresh,'profile_id',o.fresh,'command_key',o.fresh");
      changes.put("csv_execution","'practice_id',o.practice,'publication_id',o.publication,'challenge_id',o.fresh,'scope_hash',null,"
          +"'renew_at',clock_timestamp()-interval '1 minute'");
      changes.forEach((table,change)->{
        String key=table.equals("csv_execution")?"practice_id=:p":"source_id=:s";
        String columns=db.sql("select string_agg(quote_ident(column_name),',' order by ordinal_position) from information_schema.columns "
            +"where table_schema='ouf_onboarding' and table_name=:t and is_generated='NEVER'").param("t",table).query(String.class).single();
        var insert=db.sql("insert into ouf_onboarding."+table+"("+columns+") select "+columns+" from (select "
            +"(jsonb_populate_record(t,jsonb_build_object("+change+"))).* from ouf_onboarding."+table+" t cross join others o where t."+key+") copies");
        (table.equals("csv_execution")?insert.param("p",scope.practiceRef()):insert.param("s",id)).update();
      });
    });
  }

  // Behind hundreds of others the comparison would expire before its turn, every time, and the data would stay hidden.
  @Test void aFreshComparisonIsUsedBeforeTheOthersWaiting() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    othersDue(60);
    assertThat(worker.step()).isTrue();
    String fresh="select checked_at is not null from ouf_onboarding.csv_visibility where source_id=:s";
    assertThat(db.sql(fresh).param("s",id).query(Boolean.class).single()).isTrue();
    var job=renewal();
    org.springframework.test.util.ReflectionTestUtils.setField(job,"visibility",worker);
    job.renew();
    assertThat(db.sql(fresh).param("s",id).query(Boolean.class).single()).isFalse();
  }

  // The client already replaced is no longer able to read: its revocation closes nothing.
  @Test void revocationOfAReplacedClientKeepsThePublicationVisible() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    String insert="""
        insert into ouf_authorization.row_iam_revocation
          (event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id,closes)
        values(gen_random_uuid(),'fixture',:t,:s,'worker-old',:n,clock_timestamp(),'revoker',:closes)
        """;
    db.sql(insert).param("t",tenant).param("s",id).param("n",1).param("closes",false).update();
    assertThat(pageOf.publications(user)).hasSize(1);
    assertThat(choose(user,second)).isEqualTo("CLOSING");
    settleVisibility(worker);
    assertThat(peer.columns()).containsExactly(second);
    db.sql(insert).param("t",tenant).param("s",id).param("n",2).param("closes",true).update();
    assertThat(pageOf.publications(user)).isEmpty();
  }

  @Test void closingDuringADeliveryDoesNotLoseTheOpeningInSilence() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    assertThat(choose(user,second)).isEqualTo("CLOSING");
    assertThat(pageOf.page(user,scope.practiceRef()).get("selected")).isEqualTo(JSON.valueToTree(List.of(second)));
    settleVisibility(worker);
    assertThat(choose(colleague)).isEqualTo("CLOSING");
    // The second is being closed by a colleague. The person, on an older page, closes it too and asks for the first.
    assertThat(choose(user,first)).isEqualTo("CLOSING_REVIEW");
    settleVisibility(worker);
    assertThat(peer.columns()).isEmpty();
    var page=pageOf.page(user,scope.practiceRef());
    assertThat(page.get("review")).isEqualTo(JSON.valueToTree(List.of(first)));
    openWithCard(first);
    // An opening already approved is not a new one.
    assertThat(choose(user)).isEqualTo("CLOSING");
    settleVisibility(worker);
    assertThat(peer.columns()).isEmpty();
  }

  @Test void noticeOfAColleagueIsReadOnceAndCarriesTheName() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    assertThat(choose(colleague,second)).isEqualTo("CLOSING");
    var page=pageOf.page(user,scope.practiceRef());
    var notice=page.required("notice");
    assertThat(notice.get("actor").asText()).isEqualTo("other");
    assertThat(notice.get("name").asText()).isEqualTo("Nome other");
    assertThat(page.at("/history/0/name").asText()).isEqualTo("Nome other");
    java.util.function.Function<String,ObjectNode> seen=at->ask(user,"seen",body->body.put("closedAt",at).put("baseNumber",99));
    var flight=journal().flight();
    assertThat(seen.apply("2026-01-01T00:00:00Z").get("result").asText()).isEqualTo("SEEN"); // Replaced by a newer one.
    assertThat(pageOf.page(user,scope.practiceRef()).get("notice")).isEqualTo(notice);
    assertThatThrownBy(()->ask(colleague,"seen",body->body.set("closedAt",notice.get("at")))).isInstanceOf(SecurityException.class);
    for(int i=0;i<2;i++) assertThat(seen.apply(notice.get("at").asText()).get("result").asText()).isEqualTo("SEEN");
    assertThat(pageOf.page(user,scope.practiceRef()).has("notice")).isFalse();
    assertThat(journal().flight()).isEqualTo(flight);
    for(String wrong:List.of("","ieri","2026-01-01T00:00:00.000Z"))
      assertThatThrownBy(()->seen.apply(wrong)).isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(400));
    settleVisibility(worker);
    assertThat(peer.columns()).containsExactly(second);
  }

  /** What a restore brings back in the database of Onboarding, with the attempts of that moment. */
  private Map<String,Object> visibilityCopy() {
    db.sql("update ouf_onboarding.csv_visibility set attempts=130,first_at=clock_timestamp()-interval '3 days' where tenant_id=:t")
        .param("t",tenant).update();
    return db.sql("select journal::text journal,attempts,first_at,s.status from ouf_onboarding.csv_visibility "
        +"join ouf_onboarding.source s using(source_id) where tenant_id=:t")
        .param("t",tenant).query().singleRow();
  }

  private void restoreVisibility(Map<String,Object> copy) {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      for(String table:List.of("receipt","history","command","import"))
        db.sql("delete from ouf_onboarding.csv_visibility_"+table+" where tenant_id=:t").param("t",tenant).update();
      db.sql("""
          update ouf_onboarding.csv_visibility set journal=cast(:j as jsonb),attempts=:n,first_at=:at,fence=null,
            checked_at=null,epoch=null,due_at=clock_timestamp() where tenant_id=:t
          """).param("j",copy.get("journal")).param("n",copy.get("attempts")).param("at",copy.get("first_at"))
          .param("t",tenant).update();
      for(String table:List.of("csv_withdrawal_check","row_control_delivery","row_control_event","row_delivery_identity"))
        db.sql("delete from ouf_onboarding."+table+" where event_id in (select event_id from "
            +"ouf_onboarding.row_mapping_withdrawal_outbox where tenant_id=:t)").param("t",tenant).update();
      db.sql("delete from ouf_onboarding.row_mapping_withdrawal_outbox where tenant_id=:t").param("t",tenant).update();
      db.sql("update ouf_onboarding.source set status=:was where source_id=:s").param("s",id)
          .param("was",copy.get("status")).update();
    });
  }

  private void importVisibility(java.time.Instant epoch,ObjectNode list) {
    transactions.executeWithoutResult(status->new VisibilityRecovery(db,tenant,epoch).restore(list));
  }

  /**
   * The copy has the first column closed and the second public. After it the second was closed too, and the first
   * was opened again with an approval. No old copy may show again the column closed last.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"UDP","ONBOARDING","BOTH","ONBOARDING_NO_LIST","BOTH_NO_LIST"})
  void restoredVisibilityRealignsAlone(String restored) throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    choose(user,second);
    settleVisibility(worker);
    var there=peer.copy();
    var here=visibilityCopy();
    db.sql("update ouf_onboarding.csv_visibility set attempts=0,first_at=null where tenant_id=:t").param("t",tenant).update();
    choose(user);
    settleVisibility(worker);
    openWithCard(first);
    settleVisibility(worker);
    assertThat(peer.columns()).containsExactly(first);
    var list=new VisibilityRecovery(db,tenant,java.time.Instant.EPOCH).snapshot();
    boolean onboarding=!restored.equals("UDP"),listed=!restored.endsWith("NO_LIST");
    if(!restored.startsWith("ONBOARDING")) peer.restore(there);
    if(onboarding) restoreVisibility(here);
    var epoch=java.time.Instant.now().minusMillis(1);
    var after=worker(epoch);
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"cutoff",epoch.toString());
    assertThat(gateNow(after)).isEqualTo(VisibilityDelivery.Gate.HIDE);
    importVisibility(epoch,listed?list:null);
    assertThat(gateNow(after)).isEqualTo(VisibilityDelivery.Gate.HIDE);
    peer.down=new RowDelivery.Transient(0,503); // UDP comes back later.
    assertThat(after.step()).isTrue();
    peer.down=null;
    settleVisibility(after);
    assertThat(journal().busy()).isFalse();
    assertThat(canonical(journal().current())).isEqualTo(canonical(peer.current()));
    if(!listed) {
      // Without the list nobody knows the latest closures: nothing is readable until the owner confirms.
      assertThat(gate(after)).isEqualTo(VisibilityDelivery.Gate.HIDE);
      if(restored.startsWith("ONBOARDING")) assertThat(peer.columns()).isEmpty();
      var card=pageOf.page(user,scope.practiceRef()).required("card");
      assertThat(ask(user,"confirm",body->{
        body.set("cardId",card.get("cardId"));
        body.set("cardHash",card.get("cardHash"));
      }).get("result").textValue()).isEqualTo("CONFIRMED");
    } else assertThat(peer.columns()).doesNotContain(second);
    if(restored.equals("UDP")) assertThat(peer.columns()).containsExactly(first); // The approval was never lost.
    settleVisibility(after);
    assertThat(gate(after)).isEqualTo(VisibilityDelivery.Gate.ALIGNED);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"UDP","ONBOARDING","BOTH"})
  void restoredWithdrawalIsDeliveredAgain(String restored) throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    var there=peer.copy();
    var here=visibilityCopy();
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",id).update();
    var before=new VisibilityWithdrawals(db,transactions,channel,tenant,java.time.Instant.EPOCH);
    assertThat(before.step()).isTrue();
    assertThat(peer.withdrawn()).isTrue();
    var list=new VisibilityRecovery(db,tenant,java.time.Instant.EPOCH).snapshot();
    if(!restored.equals("ONBOARDING")) peer.restore(there);
    if(!restored.equals("UDP")) restoreVisibility(here);
    else db.sql("update ouf_onboarding.csv_withdrawal_check set attempts=130,first_at=clock_timestamp()-interval '3 days'").update();
    var epoch=java.time.Instant.now().minusMillis(1);
    importVisibility(epoch,list);
    var after=new VisibilityWithdrawals(db,transactions,channel,tenant,epoch);
    for(RuntimeException failure:List.of(new RowDelivery.Transient(0,503),new SecurityException())) {
      peer.down=failure;
      assertThat(after.step()).isTrue();
      assertThat(visibilityAlert()).isEqualTo(failure instanceof SecurityException);
      db.sql("update ouf_onboarding.csv_withdrawal_check set due_at=clock_timestamp() where due_at is not null").update();
    }
    db.sql("update ouf_onboarding.csv_withdrawal_check set attempts=400,first_at=clock_timestamp()-interval '30 hours' where due_at is not null").update();
    peer.down=null;
    assertThat(after.step()).isTrue();
    assertThat(after.step()).isFalse();
    assertThat(peer.withdrawn()).isTrue();
    assertThat(visibilityAlert()).isFalse();
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.row_control_delivery d join ouf_onboarding.row_control_event e using(event_id)
        where e.source_id=:s and e.operation='WITHDRAW' and d.state='ACK'
        """).param("s",id).query(Integer.class).single()).isEqualTo(2);
    assertThat(db.sql("select count(*) from ouf_onboarding.row_delivery_incident i join ouf_onboarding.row_control_event e using(event_id) "
        +"where e.source_id=:s and i.resolved_at is null").param("s",id).query(Integer.class).single()).isZero();
    assertThat(pageOf.publications(user).at("/0/withdrawn").asBoolean()).isTrue();
  }

  /** What the page sends: the card as it was shown, and the reason. */
  private ObjectNode retirement(JsonNode card,String reason) {
    var body=JSON.createObjectNode().put("practice",scope.practiceRef().toString())
        .put("commandId",UUID.randomUUID().toString()).put("reason",reason);
    for(String proof:List.of("baseNumber","baseHash","cardId","cardHash")) body.set(proof,card.required(proof));
    return body;
  }

  private ObjectNode retire(PrincipalContext actor,ObjectNode body) {
    return pageOf.post(actor,"Nome "+actor.subjectId(),"withdraw",VisibilityTest.bytes(body));
  }

  private void refusedRetirement(PrincipalContext actor,ObjectNode body,int status,String code) {
    assertThatThrownBy(()->retire(actor,body)).isInstanceOfSatisfying(DomainFailure.class,e->{
      assertThat(e.status().value()).isEqualTo(status);
      assertThat(e.code()).isEqualTo(code);
    });
  }

  private VisibilityWithdrawals withdrawals(java.time.Instant epoch) {
    return new VisibilityWithdrawals(db,transactions,channel,tenant,epoch);
  }

  private int withdrawalEvents() {
    return db.sql("select count(*) from ouf_onboarding.row_mapping_withdrawal_outbox where source_id=:s").param("s",id)
        .query(Integer.class).single();
  }

  @Test void equivalentVisibilityAdvancePreservesBothDecisions() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    var unknown=pageOf.page(user,scope.practiceRef()).required("withdrawal");
    settleVisibility(worker);
    refusedRetirement(user,retirement(unknown,"motivo"),409,"WITHDRAW_COLUMNS_CHANGED");
    assertThat(choose(user,second)).isEqualTo("CLOSING");
    settleVisibility(worker);
    assertThat(choose(user,first,second)).isEqualTo("CARD");
    var page=pageOf.page(user,scope.practiceRef());
    var card=page.required("card");
    var old=page.required("withdrawal");
    peer.enter(ref,peer.columns());
    settleVisibility(worker);
    var current=pageOf.page(user,scope.practiceRef());
    assertThat(current.at("/withdrawal/baseNumber").asLong()).isGreaterThan(old.get("baseNumber").asLong());
    for(String proof:List.of("cardId","cardHash")) {
      assertThat(current.required("withdrawal").required(proof)).isEqualTo(old.get(proof));
      assertThat(current.required("card").required(proof)).isEqualTo(card.get(proof));
    }
    assertThat(ask(user,"decide",body->{
      body.put("decision","APPROVE");
      for(String key:List.of("baseNumber","baseHash")) body.set(key,old.get(key));
      for(String key:List.of("cardId","cardHash")) body.set(key,card.get(key));
    }).path("result").asText()).isEqualTo("APPROVED");
    assertThat(journal().flight().path("baseNumber").asLong()).isEqualTo(peer.current().path("number").asLong());
    assertThat(journal().flight().get("baseHash")).isEqualTo(peer.current().get("stateHash"));
    assertThat(retire(user,retirement(old,"motivo")).path("result").asText()).isEqualTo("WITHDRAWING");
    assertThat(withdrawalEvents()).isOne();
  }

  @Test void renewalAndInternetReceiptPreserveTheReviewedEffect() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    travel(java.time.Duration.ofHours(13));
    internet().ensure(id);
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"openData",true);
    var pending=JSON.createObjectNode();
    pending.set("state",internetState());
    pending.set("flight",OpenDataWire.event(UUID.randomUUID(),tenant,id,internetState(),4,"APPROVE",null,
        hash(internetState()),UUID.randomUUID(),java.time.Instant.now()));
    internetJournal(pending);
    var card=pageOf.page(user,scope.practiceRef()).required("withdrawal");
    assertThat(card.path("internet").asText()).isEqualTo("PUBLIC");
    renewal().renew();
    assertThat(renewals()).isEqualTo(2);
    deliver();
    settleVisibility(worker);
    var active=internetState().put("number",4).put("status","ACTIVE");
    active.putObject("rule").put("name","prova");
    pending.remove("flight");
    pending.set("state",active);
    internetJournal(pending);
    assertThat(pageOf.page(user,scope.practiceRef()).at("/withdrawal/cardHash")).isEqualTo(card.get("cardHash"));
    assertThat(retire(user,retirement(card,"motivo")).path("result").asText()).isEqualTo("WITHDRAWING");
  }

  @Test void withdrawalChecksAuthorityAndRestoreAgain() throws Exception {
    settleVisibility(visible(java.time.Instant.EPOCH));
    var body=retirement(pageOf.page(user,scope.practiceRef()).required("withdrawal"),"motivo");
    for(String change:List.of("subject","issuer","tenant")) {
      var other=new PrincipalContext(change.equals("subject")?"other":"author",change.equals("tenant")?"other":tenant,
          PrincipalContext.ActorType.HUMAN,"mcp","acr",change.equals("issuer")?"other":"issuer","audience",user.scopes());
      refusedRetirement(other,body,404,"VISIBILITY_NOT_FOUND");
    }
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"cutoff",java.time.Instant.now().toString());
    refusedRetirement(user,body,409,"WITHDRAW_RESTORE_PENDING");
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"cutoff",java.time.Instant.EPOCH.toString());
    db.sql("""
        insert into ouf_authorization.row_iam_revocation
          (event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id,closes)
        values(gen_random_uuid(),'fixture',:t,:s,'worker-old',1,clock_timestamp(),'revoker',true)
        """).param("t",tenant).param("s",id).update();
    refusedRetirement(user,body,404,"VISIBILITY_NOT_FOUND");
    assertThat(withdrawalEvents()).isZero();
  }

  @Test void thePersonWithdrawsOnceWhateverHappensToTheAnswer() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    var practice=scope.practiceRef();
    var card=pageOf.page(user,practice).required("withdrawal");
    assertThat(card.get("rows").asLong()).isPositive();
    assertThat(card.at("/open/columns")).hasSize(2);
    assertThat(card.get("approver").asText()).isEqualTo("author");
    assertThat(java.time.Instant.parse(card.get("approvedAt").asText())).isBeforeOrEqualTo(java.time.Instant.now());
    assertThat(pageOf.page(user,practice).get("withdrawal")).as("reading changes nothing").isEqualTo(card);
    // A colleague who may close the columns cannot withdraw.
    assertThat(pageOf.page(colleague,practice).has("withdrawal")).isFalse();
    assertThatThrownBy(()->retire(colleague,retirement(card,"motivo"))).isInstanceOf(SecurityException.class);
    for(String wrong:List.of(""," \n","x".repeat(501),"\u0000\u0002"))
      refusedRetirement(user,retirement(card,wrong),400,"VISIBILITY_INVALID");
    refusedRetirement(user,retirement(card,"motivo").put("extra",true),400,"VISIBILITY_INVALID");
    refusedRetirement(user,(ObjectNode)retirement(card,"motivo").without("reason"),400,"VISIBILITY_INVALID");
    // The card is older than what is public now.
    assertThat(choose(user,second)).isEqualTo("CLOSING");
    settleVisibility(worker);
    refusedRetirement(user,retirement(card,"motivo"),409,"WITHDRAW_COLUMNS_CHANGED");
    assertThat(withdrawalEvents()).isZero();
    var fresh=pageOf.page(user,practice).required("withdrawal");
    assertThat(fresh.at("/open/columns")).hasSize(1);
    // Two windows, then the same command again as after a lost answer.
    // The first one was pasted from a document: the control characters go away, the withdrawal does not.
    var one=retirement(fresh,"Il\u0002significato\u0000era\fsbagliato");
    var two=retirement(fresh,"Il significato era sbagliato");
    var barrier=new CyclicBarrier(4);
    try(var pool=Executors.newFixedThreadPool(4)) {
      var answers=new ArrayList<Future<ObjectNode>>();
      for(var body:List.of(one,two,one,two)) answers.add(pool.submit(()->{
        barrier.await(10,TimeUnit.SECONDS);
        return retire(user,body);
      }));
      for(var answer:answers) assertThat(answer.get(20,TimeUnit.SECONDS).get("result").asText()).isEqualTo("WITHDRAWING");
    }
    var again=retire(user,one);
    assertThat(again).isEqualTo(JSON.createObjectNode().put("commandId",one.get("commandId").asText())
        .put("result","WITHDRAWING").putNull("cardId").putNull("cardHash"));
    refusedRetirement(user,one.deepCopy().put("reason","altro"),409,"VISIBILITY_COMMAND_REUSED");
    refusedRetirement(user,retirement(fresh,"altro"),409,"WITHDRAW_ALREADY_REQUESTED");
    assertThat(withdrawalEvents()).isEqualTo(1);
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_visibility_history where source_id=:s and kind='WITHDRAW'")
        .param("s",id).query(Integer.class).single()).isEqualTo(1);
    assertThat(db.sql("select actor,actor_name,reason,card_hash from ouf_onboarding.csv_withdrawal_check").query().listOfRows())
        .contains(Map.of("actor","author","actor_name","Nome author","reason","Il significato era sbagliato",
            "card_hash",fresh.get("cardHash").asText()));
    // The data are gone at once, before UDP answers.
    var human=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",user.scopes());
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"publishedData",true);
    try { assertThatThrownBy(()->csv.published(human,practice)).isInstanceOfAny(DomainFailure.class,SecurityException.class); }
    finally { org.springframework.test.util.ReflectionTestUtils.setField(csv,"publishedData",false); }
    var page=pageOf.page(user,practice);
    assertThat(page.has("withdrawal")).isFalse();
    assertThat(page.get("withdrawn").asBoolean()).isTrue();
    assertThat(page.get("done").asBoolean()).isFalse();
    assertThat(page.get("reason").asText()).isEqualTo("Il significato era sbagliato");
    assertThat(page.get("actorName").asText()).isEqualTo("Nome author");
    assertThat(pageOf.publications(user).at("/0/done").asBoolean()).isFalse();
    assertThatThrownBy(()->pageOf.page(colleague,practice)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.status().value()).isEqualTo(404));
    assertThat(withdrawals(java.time.Instant.EPOCH).step()).isTrue();
    assertThat(pageOf.page(user,practice).get("done").asBoolean()).isTrue();
    assertThat(pageOf.publications(user).at("/0/done").asBoolean()).isTrue();
    assertThat(pageOf.page(user,practice).get("history")).hasSizeGreaterThan(1);
    var saved=new VisibilityRecovery(db,tenant,java.time.Instant.EPOCH).snapshot().at("/withdrawals/0");
    assertThat(saved.get("reason").asText()).isEqualTo("Il significato era sbagliato");
    assertThat(saved.get("cardHash")).isEqualTo(fresh.get("cardHash"));
  }

  // Whatever is going on, and whoever does not answer, the end is always the same and nobody has to do anything.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"UNKNOWN","CARD","CLOSING","OPENING","UDP_DOWN","RECEIPT_LOST","REFUSED"})
  void aWithdrawalAlwaysReachesItsEnd(String moment) throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    if(!moment.equals("UNKNOWN")) settleVisibility(worker);
    if(Set.of("CARD","OPENING").contains(moment)) {
      assertThat(choose(user,second)).isEqualTo("CLOSING");
      settleVisibility(worker);
      if(moment.equals("CARD")) assertThat(choose(user,first,second)).isEqualTo("CARD");
      else openWithCard(first,second);
    }
    if(moment.equals("CLOSING")) assertThat(choose(user,second)).isEqualTo("CLOSING");
    var card=pageOf.page(user,scope.practiceRef()).required("withdrawal");
    assertThat(retire(user,retirement(card,"motivo")).get("result").asText()).isEqualTo("WITHDRAWING");
    var log=journal().log;
    for(String request:List.of("card","review","pending","sending","confirm","closingSince")) assertThat(log.has(request)).as(request).isFalse();
    visibilityDue();
    assertThat(worker.step()).as("nothing else is sent").isFalse();
    var job=withdrawals(java.time.Instant.EPOCH);
    switch(moment) {
      case "UDP_DOWN" -> peer.down=new RowDelivery.Transient(0,503);
      case "REFUSED" -> peer.refusals.add(new SecurityException());
      case "RECEIPT_LOST" -> doAnswer(call->{
        peer.withdraw(call.getArgument(0));
        throw new RowDelivery.Transient(0);
      }).doAnswer(call->{
        ObjectNode body=call.getArgument(0);
        return "UDP".equals(call.getArgument(1))?peer.withdraw(body):JSON.createObjectNode().put("eventId",body.get("eventId").asText())
            .put("bodyHash",hash(body)).put("receiptRef",UUID.randomUUID().toString()).put("duplicate",false);
      }).when(channel).dispatch(any(),anyString(),any());
      default -> { }
    }
    assertThat(job.step()).isTrue();
    if(Set.of("UDP_DOWN","RECEIPT_LOST","REFUSED").contains(moment)) {
      assertThat(pageOf.page(user,scope.practiceRef()).get("done").asBoolean()).isFalse();
      peer.down=null;
      db.sql("""
          update ouf_onboarding.csv_withdrawal_check set attempts=400,first_at=clock_timestamp()-interval '30 hours',
            due_at=clock_timestamp() where due_at is not null
          """).update();
      job=withdrawals(java.time.Instant.EPOCH); // After a restart.
      assertThat(job.step()).isTrue();
    }
    assertThat(job.step()).isFalse();
    assertThat(peer.withdrawn()).isTrue();
    var page=pageOf.page(user,scope.practiceRef());
    assertThat(page.get("done").asBoolean()).isTrue();
    assertThat(page.get("reason").asText()).isEqualTo("motivo");
  }

  /** Whatever the file on the internet was waiting for, the withdrawal wins, and nothing more is sent. */
  @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"NEVER","PUBLIC","BLOCKED","PREPARE","APPROVE","STOP_BASE","STOP"})
  void aWithdrawalAlsoClosesTheInternet(String moment) throws Exception {
    settleVisibility(visible(java.time.Instant.EPOCH));
    var internet=internet();
    internet.ensure(id);
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"openData",true);
    var beforeInternet=pageOf.page(user,scope.practiceRef()).required("withdrawal");
    boolean ever=!moment.equals("NEVER");
    var state=internetState();
    if(ever) {
      state.put("number",3).put("status","ACTIVE").put("stateHash",hash(state)).putObject("rule").put("name","prova");
      var journal=JSON.createObjectNode();
      journal.set("state",state);
      if(moment.equals("STOP")) OpenDataDelivery.stop(journal,tenant,id,UUID.randomUUID(),java.time.Instant.now());
      if(moment.equals("STOP_BASE")) journal.put("stop",UUID.randomUUID().toString());
      if(Set.of("PREPARE","APPROVE").contains(moment)) journal.set("flight",OpenDataWire.event(UUID.randomUUID(),tenant,id,state,4,moment,
          moment.equals("PREPARE")?JSON.createObjectNode():null,moment.equals("PREPARE")?null:hash(state),UUID.randomUUID(),java.time.Instant.now()));
      // A long pause, or a check that had given up.
      db.sql("""
          update ouf_onboarding.csv_open_data set journal=cast(:j as jsonb),attempts=130,first_at=clock_timestamp()-interval '30 hours',
            blocked=:b,due_at=case when not :b then clock_timestamp()+interval '20 days' end where source_id=:s
          """).param("j",canonical(journal)).param("b",moment.equals("BLOCKED")).param("s",id).update();
    }
    var card=pageOf.page(user,scope.practiceRef()).required("withdrawal");
    assertThat(card.path("internet").asText()).isEqualTo(ever?"PUBLIC":"");
    if(ever) {
      refusedRetirement(user,retirement(beforeInternet,"motivo"),409,"WITHDRAW_INTERNET_CHANGED");
      assertThat(withdrawalEvents()).isZero();
    }
    retire(user,retirement(card,"motivo"));
    // Not before the receipt of the withdrawal: until then the page says that it is waiting.
    internet.step(true);
    verify(channel,never()).openData(any(),anyBoolean(),any());
    assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText("")).isEqualTo(ever?"LEAVING":"");
    assertThat(withdrawals(java.time.Instant.EPOCH).step()).isTrue();
    var asked=new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call->{
      ObjectNode query=call.getArgument(0);
      assertThat((boolean)call.getArgument(1)).as("only reads").isTrue();
      int n=asked.incrementAndGet();
      if(n==1) throw new RowDelivery.Transient(0,503);
      if(n>2) state.put("status","STOPPED").put("withdrawn",true);
      var reply=query.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      reply.set("state",state.deepCopy());
      return reply;
    }).when(channel).openData(any(),anyBoolean(),any());
    for(int i=1;i<=3;i++) {
      assertThat(internet().step(i%2==0)).as("after a restart").isTrue();
      if(i<3) {
        assertThat(internet().step(false)).as("a pause between two attempts").isFalse();
        assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText("")).isEqualTo(ever?"LEAVING":"");
        dueInternet();
      }
    }
    assertThat(internet().step(false)).isFalse();
    assertThat(asked).hasValue(3);
    assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText("")).isEqualTo(ever?"OUT":"");
    assertThat(db.sql("select phase||' '||(due_at is null and first_at is null and waiting is null and not blocked) from ouf_onboarding.csv_open_data where source_id=:s")
        .param("s",id).query(String.class).single()).isEqualTo("READ true");
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_open_data_attention where source_id=:s").param("s",id)
        .query(Integer.class).single()).isZero();
    // A recovery asks again.
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"cutoff",java.time.Instant.now().plusSeconds(60).toString());
    assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText("")).isEqualTo(ever?"LEAVING":"");
  }

  @Test void theChatFollowsTheWithdrawalUpToItsReceipt() throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    var card=pageOf.page(user,scope.practiceRef()).required("withdrawal");
    retire(user,retirement(card,"motivo riservato"));
    var read=readings("HELD","APPROVED","READINESS_BACKOFF","READ_AGAIN");
    assertThat(((Map<?,?>)read.get("next")).get("action")).isEqualTo("POLL");
    assertThat((String)read.get("message")).startsWith("Ritiro in corso.");
    assertThat(read).doesNotContainKeys("publicColumns","publishedDataUrl","visibilityUrl");
    assertThat(withdrawals(java.time.Instant.EPOCH).step()).isTrue();
    // The file can expire later: the answer stays the same.
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.managed_file_asset set status='EXPIRED' where asset_id=:a").param("a",asset).update();
    });
    read=readings("HELD","WITHDRAWN","PUBLICATION_WITHDRAWN","NONE");
    assertThat((Map<?,?>)read.get("next")).extracting("action","reasonCode").containsExactly("BLOCKED","CSV_WITHDRAWN");
    assertThat(read.toString()).doesNotContain("motivo riservato");
    assertThat(read).doesNotContainKeys("publicColumns","publishedDataUrl","visibilityUrl");
    // A recovery asks for the receipt again: until it comes, the withdrawal is in progress.
    var execution=org.springframework.test.util.ReflectionTestUtils.getField(csv,"execution");
    org.springframework.test.util.ReflectionTestUtils.setField(execution,"permitsNotBefore","2026-01-01T00:00:00Z");
    try { readings("HELD","APPROVED","READINESS_BACKOFF","READ_AGAIN"); }
    finally { org.springframework.test.util.ReflectionTestUtils.setField(execution,"permitsNotBefore","1970-01-01T00:00:00Z"); }
  }

  /** Other publications of the same person that were withdrawn, with both receipts, as the tables hold them. */
  private void othersWithdrawn(int n) {
    var copies=new LinkedHashMap<String,String>();
    copies.put("source where t.source_id=:s","'source_id',SOURCE,'name',SOURCE,'status','DISABLED'");
    copies.put("onboarding_version where t.source_id=:s","'onboarding_version_id',#v,'source_id',SOURCE");
    copies.put("csv_practice where t.source_id=:s","'practice_id',#v,'source_id',SOURCE,'asset_id',#a,'profile_id',#f,'command_key',#k");
    copies.put("approval_decision where t.challenge_id=(select e.challenge_id from ouf_onboarding.csv_execution e where e.practice_id=:p)","'decision_id',#d,'challenge_id',#c,'onboarding_version_id',#v");
    copies.put("published_configuration where t.source_id=:s","'publication_id',#u,'source_id',SOURCE,'onboarding_version_id',#v");
    copies.put("row_mapping_bundle where t.source_id=:s","'bundle_ref',#b,'publication_id',#u,'source_id',SOURCE,'bundle_hash','sha256:'||#b||#b");
    copies.put("row_lot_outcome where t.bundle_ref=:ref","'lot_key','sha256:'||#b||#b,'bundle_ref',#b,'receipt_id',#r");
    copies.put("csv_execution where t.practice_id=:p","'practice_id',#v,'challenge_id',#c,'publication_id',#u,'receipt_id',#r,'scope_hash',#b||#b");
    var rows=List.of(
        "row_mapping_withdrawal_outbox(event_id,tenant_id,source_id,scope,sequence,version) select #w::uuid,:t,SOURCE,#b,1,#v::uuid",
        "row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,sequence,version_id,allowed,effective_at) "
            +"select #w::uuid,:t,SOURCE,#b,'ONBOARDING','WITHDRAW','WITHDRAW',1,#v::uuid,false,clock_timestamp()",
        "row_control_delivery(event_id,recipient,state,body_hash,receipt_ref,duplicate,ack_at) select #w::uuid,'UDP','ACK','h','r',false,clock_timestamp()",
        "row_control_delivery(event_id,recipient,state,body_hash,receipt_ref,duplicate,ack_at) select #w::uuid,'INGESTION_RUNTIME','ACK','h','r',false,clock_timestamp()",
        "csv_withdrawal_check(event_id,epoch,due_at) select #w::uuid,to_timestamp(0),null",
        "csv_open_data(tenant_id,source_id) select :t,SOURCE");
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      java.util.function.Consumer<String> run=text->{
        var statement=db.sql("insert into ouf_onboarding."+text.replace("SOURCE",":s||'-'||i").replaceAll("#(\\w)","md5(:s||'$1'||i)")).param("s",id);
        for(var one:Map.of("p",scope.practiceRef(),"ref",ref,"t",tenant).entrySet())
          if(java.util.regex.Pattern.compile("(?<!:):"+one.getKey()+"\\b").matcher(text).find()) statement=statement.param(one.getKey(),one.getValue());
        assertThat(statement.update()).isEqualTo(n);
      };
      copies.forEach((from,changes)->{
        String table=from.split(" ")[0];
        String columns=db.sql("""
            select string_agg(column_name,',') from information_schema.columns
            where table_schema='ouf_onboarding' and table_name=:t and is_generated='NEVER'
            """).param("t",table).query(String.class).single();
        run.accept(table+"("+columns+") select "+columns.replaceAll("(\\w+)","(c).$1")+" from (select jsonb_populate_record(t,jsonb_build_object("
            +changes+")) c from ouf_onboarding."+table+" t cross join generate_series(1,"+n+") i "+from.substring(table.length())+") x");
      });
      rows.forEach(row->run.accept(row+" from generate_series(1,"+n+") i"));
    });
  }

  private void internetJournal(ObjectNode journal) {
    db.sql("update ouf_onboarding.csv_open_data set journal=cast(:j as jsonb),due_at=clock_timestamp() where source_id=:s")
        .param("s",id).param("j",canonical(journal)).update();
  }

  private void internetAnswers(java.util.function.Supplier<ObjectNode> state) {
    doAnswer(call->{
      ObjectNode query=call.getArgument(0);
      assertThat((boolean)call.getArgument(1)).as("only reads").isTrue();
      var reply=query.deepCopy().retain("eventId","bodyHash").put("status","ABSENT");
      reply.set("state",state.get());
      return reply;
    }).when(channel).openData(any(),anyBoolean(),any());
  }

  // Reading a withdrawal again only confirms it. Taking a file off the internet cannot wait behind thousands of them.
  @Test void theRemovalFromTheInternetDoesNotQueueBehindTheWithdrawnPublications() throws Exception {
    settleVisibility(visible(java.time.Instant.EPOCH));
    othersWithdrawn(20);
    internet().ensure(id);
    var state=internetState().put("number",3).put("status","ACTIVE");
    state.putObject("rule").put("name","prova");
    var journal=JSON.createObjectNode();
    journal.set("state",state);
    OpenDataDelivery.stop(journal,tenant,id,UUID.randomUUID(),java.time.Instant.now());
    internetJournal(journal);
    var asked=new ArrayList<String>();
    doAnswer(call->{
      ObjectNode body=call.getArgument(0);
      asked.add(body.get("sourceId").asText());
      throw new RowDelivery.Transient(0,503);
    }).when(channel).openData(any(),anyBoolean(),any());
    assertThat(internet().step(true)).isTrue();
    assertThat(asked).containsExactly(id);
    // The others follow, each one before any of them has a second turn.
    for(int i=0;i<20;i++) {
      assertThat(internet().step(i%2==0)).isTrue();
      db.sql("update ouf_onboarding.csv_open_data set due_at=clock_timestamp()-interval '1 second' where source_id like :s||'-%' and due_at is not null and journal ?? 'leaving'")
          .param("s",id).update();
    }
    assertThat(asked.stream().filter(source->!source.equals(id)).toList()).hasSize(20).doesNotHaveDuplicates();
  }

  // UDP was brought back to a copy older than the publication. It accepts the withdrawal, and has no data set to describe.
  @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"NEVER","PUBLIC","UNSETTLED"})
  void aWithdrawalEndsAlsoWhenUdpNoLongerHasTheData(String moment) throws Exception {
    settleVisibility(visible(java.time.Instant.EPOCH));
    internet().ensure(id);
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"openData",true);
    boolean ever=!moment.equals("NEVER");
    var journal=JSON.createObjectNode();
    journal.set("state",internetState());
    if(moment.equals("PUBLIC")) ((ObjectNode)journal.get("state")).put("number",3).put("status","ACTIVE").putObject("rule").put("name","prova");
    if(moment.equals("UNSETTLED")) journal.put("unsettled",true);
    internetJournal(journal);
    retire(user,retirement(pageOf.page(user,scope.practiceRef()).required("withdrawal"),"motivo"));
    assertThat(withdrawals(java.time.Instant.EPOCH).step()).isTrue();
    var answer=new java.util.concurrent.atomic.AtomicReference<ObjectNode>();
    internetAnswers(answer::get);
    assertThat(internet().step(false)).isTrue();
    db.sql("update ouf_onboarding.csv_open_data set due_at=clock_timestamp() where source_id=:s and due_at is not null").param("s",id).update();
    assertThat(internet().step(false)).as("nothing left to ask").isFalse();
    assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText("")).isEqualTo(ever?"OUT":"");
    // A new recovery asks again, and then the ordinary answer counts.
    var epoch=java.time.Instant.now().plusMillis(1).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    db.sql("insert into ouf_onboarding.csv_visibility_import(tenant_id,epoch,digest) values(:t,:e,'x')").param("t",tenant)
        .param("e",java.sql.Timestamp.from(epoch)).update();
    db.sql("update ouf_onboarding.csv_withdrawal_check set epoch=:e").param("e",java.sql.Timestamp.from(epoch)).update();
    db.sql("update ouf_onboarding.csv_open_data set last_read=:e::timestamptz-interval '1 second' where source_id=:s").param("s",id)
        .param("e",java.sql.Timestamp.from(epoch)).update();
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"cutoff",epoch.toString());
    assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText("")).isEqualTo(ever?"LEAVING":"");
    answer.set(internetState().put("status","STOPPED").put("withdrawn",true));
    var after=new OpenDataDelivery(db,transactions,OpenDataRuleTest.SETTINGS,pageOf,channel,semantic,tenant,epoch.toString());
    Thread.sleep(50);
    assertThat(after.step(false)).isTrue();
    assertThat(after.step(false)).isFalse();
    assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText("")).isEqualTo(ever?"OUT":"");
  }

  /** The renewal of the permission and the withdrawal at the same instant, whoever comes first. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"QUEUED","ON_THE_WIRE","TOGETHER"})
  void aRenewalNeverOutlivesTheWithdrawal(String moment) throws Exception {
    settleVisibility(visible(java.time.Instant.EPOCH));
    travel(java.time.Duration.ofHours(13));
    var body=retirement(pageOf.page(user,scope.practiceRef()).required("withdrawal"),"motivo");
    int before=udp.wire.size();
    if(moment.equals("TOGETHER")) {
      var barrier=new CyclicBarrier(3);
      try(var pool=Executors.newFixedThreadPool(3)) {
        var work=new ArrayList<Future<?>>();
        for(Runnable one:List.<Runnable>of(()->renewal().renew(),()->retire(user,body),()->{ for(int i=0;i<20;i++) deliver(); }))
          work.add(pool.submit(()->{
            barrier.await(10,TimeUnit.SECONDS);
            one.run();
            return null;
          }));
        for(var one:work) one.get(30,TimeUnit.SECONDS);
      }
    } else {
      renewal().renew();
      assertThat(renewals()).isEqualTo(2);
      if(moment.equals("QUEUED")) {
        retire(user,body);
        deliver();
        assertThat(udp.wire).as("nothing written before the withdrawal leaves after it").hasSize(before);
      } else {
        deliver(new RowDelivery.Channel() {
          boolean done;
          public String fingerprint(ObjectNode event,String to) { return udp.fingerprint(event,to); }
          public ObjectNode exchange(ObjectNode event,String to,boolean lookup) {
            if(!done && !lookup) {
              done=true;
              retire(user,body);
            }
            return udp.exchange(event,to,lookup);
          }
        });
        assertThat(udp.wire).as("only the one already on its way").hasSize(before+1);
      }
    }
    int written=renewals(),sent=udp.wire.size();
    assertThat(withdrawals(java.time.Instant.EPOCH).step()).isTrue();
    assertThat(pageOf.page(user,scope.practiceRef()).get("done").asBoolean()).isTrue();
    for(int hours:new int[]{1,13,24}) {
      travel(java.time.Duration.ofHours(hours));
      pass();
    }
    assertThat(renewals()).isEqualTo(written);
    assertThat(udp.wire).hasSize(sent);
    assertThat(udp.readable(ref)).isFalse();
    assertThat(peer.withdrawn()).isTrue();
  }

  /** The person withdraws while UDP is applying an opening, of a column or towards the internet. Its answer opens nothing. */
  @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"COLUMN","INTERNET"})
  void anOpeningOnTheWireLosesAgainstTheWithdrawal(String what) throws Exception {
    var worker=visible(java.time.Instant.EPOCH);
    settleVisibility(worker);
    internet().ensure(id);
    org.springframework.test.util.ReflectionTestUtils.setField(pageOf,"openData",true);
    assertThat(choose(user,second)).isEqualTo("CLOSING");
    settleVisibility(worker);
    var state=internetState().put("number",4).put("status","ACTIVE");
    state.putObject("rule").put("name","prova");
    if(what.equals("COLUMN")) openWithCard(first,second);
    else {
      var journal=JSON.createObjectNode();
      journal.set("state",internetState());
      journal.set("flight",OpenDataWire.event(UUID.randomUUID(),tenant,id,internetState(),4,"APPROVE",null,hash(state),UUID.randomUUID(),java.time.Instant.now()));
      internetJournal(journal);
    }
    var body=retirement(pageOf.page(user,scope.practiceRef()).required("withdrawal"),"motivo");
    if(what.equals("COLUMN")) {
      doAnswer(call->{
        boolean lookup=call.getArgument(1);
        var answer=peer.visibility(call.getArgument(0),lookup);
        if(!lookup) retire(user,body);
        return answer;
      }).when(channel).visibility(any(),anyBoolean(),any());
      assertThat(worker.step()).isTrue();
      assertThat(peer.columns()).hasSize(2);
      assertThat(journal().log.has("hidden")).isTrue();
    } else {
      doAnswer(call->{
        ObjectNode query=call.getArgument(0);
        retire(user,body);
        var reply=query.deepCopy().retain("eventId","bodyHash").put("duplicate",true).put("applied",true).put("receiptRef",UUID.randomUUID().toString());
        reply.set("state",state);
        return reply;
      }).when(channel).openData(any(),anyBoolean(),any());
      assertThat(internet().step(false)).isTrue();
      assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText()).isEqualTo("LEAVING");
      // UDP stopped for more than a day: the approval is dropped, what it may have opened is not forgotten.
      db.sql("update ouf_onboarding.csv_open_data set attempts=130,first_at=clock_timestamp()-interval '30 hours',due_at=clock_timestamp() where source_id=:s")
          .param("s",id).update();
      assertThat(internet().step(false)).isFalse();
      assertThat(pageOf.page(user,scope.practiceRef()).path("internet").asText()).isEqualTo("LEAVING");
    }
    assertThat(withdrawals(java.time.Instant.EPOCH).step()).isTrue();
    assertThat(peer.withdrawn()).isTrue();
    visibilityDue();
    assertThat(worker.step()).isFalse();
    internetAnswers(()->state.deepCopy().put("status","STOPPED").put("withdrawn",true));
    assertThat(internet().step(true)).isTrue();
    assertThat(internet().step(false)).isFalse();
    var page=pageOf.page(user,scope.practiceRef());
    assertThat(page.get("done").asBoolean()).isTrue();
    assertThat(page.path("internet").asText()).isEqualTo("OUT");
  }

  /** One pass of the job and of the deliveries, as they run every few seconds. */
  private void pass() {
    renewal().renew();
    deliver();
  }

  /** Time goes by for every stored instant, here and at UDP. The policy stays the same. */
  private void travel(java.time.Duration time) {
    String back="-make_interval(secs=>"+time.toSeconds()+")";
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.row_control_event set effective_at=effective_at"+back+",fresh_until=fresh_until"+back+
          ",recorded_at=recorded_at"+back+" where source_id=:s").param("s",id).update();
      db.sql("update ouf_onboarding.row_control_delivery set due_at=due_at"+back+",first_at=first_at"+back+
          ",body_hash=case when state='ACK' then body_hash end where event_id in "+
          "(select event_id from ouf_onboarding.row_control_event where source_id=:s)").param("s",id).update();
      db.sql("update ouf_onboarding.csv_execution set renew_at=renew_at"+back+",started_at=started_at"+back+" where practice_id=:p")
          .param("p",scope.practiceRef()).update();
    });
    for(var stream:udp.streams.values())
      stream.replaceAll(e->new Udp.Entry(e.body,e.from.minus(time),e.until.minus(time)));
  }

  private int renewals() {
    return db.sql("select count(*) from ouf_onboarding.row_control_event where source_id=:s and sequence>1")
        .param("s",id).query(Integer.class).single();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
  void rotationAcrossReplicasPreservesDecisionsAndRenewals(boolean back) throws Exception {
    promoted();
    var replica=new Permissions("second-i","second-u");
    var original=permissions.members;
    var both=new ArrayList<>(original);
    for(var grant:original) {
      String client=grant.servicePrincipalId();
      if(client.equals("worker-u") || client.equals("worker-i"))
        both.add(new Grant(grant.grantId()+":2",grant.capabilityId(),tenant,null,client.replace("worker","second"),
            null,grant.validFrom(),grant.validUntil(),grant.constraints()));
    }
    permissions.activate(2,both);
    try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var calls=new ArrayList<java.util.concurrent.Future<?>>();
      for(var registry:List.of(permissions.registry,replica.registry))
        for(String client:List.of("worker-i","second-i","worker-u","second-u"))
          calls.add(pool.submit(()->{
            var actor=registry.csvRead(tenant,id,ref,client).principal();
            assertThat(registry.csvMapping(actor,id,ref).allowed()).isTrue();
          }));
      for(var call:calls) call.get(30,TimeUnit.SECONDS);
    }
    assertThat(liveReadings()).isEqualTo(2);
    assertThat(renewals()).isZero();
    var onlySecond=both.stream().filter(g->!g.servicePrincipalId().startsWith("worker-")).toList();
    var old=permissions.registry.csvRead(tenant,id,ref,"worker-i").principal();
    replica.activate(3,onlySecond);
    assertThat(permissions.registry.csvMapping(old,id,ref).allowed()).isFalse();
    assertThat(liveReadings()).isEqualTo(2);
    assertThat(refusals()).isZero();
    travel(java.time.Duration.ofHours(13));
    renewal().renew();
    assertThat(renewals()).isEqualTo(2);
    var next=original.stream().map(g->new Grant(g.grantId(),g.capabilityId(),tenant,null,
        g.servicePrincipalId().replace("worker-",back?"worker-":"third-"),null,
        g.validFrom(),g.validUntil(),g.constraints())).toList();
    var overlap=new ArrayList<>(next);
    overlap.addAll(both.stream().filter(g->g.grantId().endsWith(":2")).toList());
    replica.activate(4,overlap);
    permissions.activate(5,next);
    deliver();
    assertThat(renewals()).isEqualTo(2);
    assertThat(udp.readable(ref)).isTrue();
    for(int h=0;h<48;h++) {
      travel(java.time.Duration.ofHours(1));
      pass();
      assertThat(udp.readable(ref)).isTrue();
    }
    assertThat(udp.streams).hasSize(3);
    assertThat(udp.faults).isZero();
    assertThat(renewals()).isGreaterThan(4);
    var client=back?"worker-u":"third-u";
    permissions.revoke(5,client);
    assertThat(db.sql("""
        select recipient from ouf_onboarding.row_control_event join ouf_onboarding.row_control_delivery using(event_id)
        where source_id=:s and not allowed and stream=ouf_onboarding.row_read_stream(bundle_ref,'UDP')
        """).param("s",id).query(String.class).list()).containsExactlyInAnyOrder("UDP","INGESTION_RUNTIME");
  }

  @Test void unreadablePolicyDefersRenewalWithoutClosingAndRecovers() throws Exception {
    promoted();
    String readable=permissions.damage(1);
    // The first decisions of this fixture last one hour. While they do, the data stay readable; then they are only
    // hidden, and nothing is closed.
    for(int minutes:new int[]{30,780}) {
      travel(java.time.Duration.ofMinutes(minutes));
      pass();
      assertThat(renewals()).isZero();
      assertThat(refusals()).isZero();
      assertThat(incident()).isEmpty();
      assertThat(udp.readable(ref)).isEqualTo(minutes==30);
    }
    permissions.payload(1,readable);
    travel(java.time.Duration.ofHours(2));
    pass();
    assertThat(renewals()).isEqualTo(2);
    assertThat(udp.readable(ref)).isTrue();
  }

  @Test void newApprovedVersionCannotSupplyConsentForThePublishedOne() throws Exception {
    promoted();
    var practice=UUID.randomUUID();
    var params=Map.<String,Object>of("p",practice,"old",scope.practiceRef(),"c",UUID.randomUUID());
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("""
          insert into ouf_onboarding.csv_practice(practice_id,tenant_id,issuer,subject_id,source_id,asset_id,
            profile_id,staging_ref,source_document,policy_hash,command_key,request_hash,list_version)
          select :p,tenant_id,issuer,subject_id,source_id,gen_random_uuid(),gen_random_uuid(),staging_ref,
            source_document,policy_hash,gen_random_uuid(),request_hash,list_version+1
          from ouf_onboarding.csv_practice where practice_id=:old
          """).params(params).update();
      db.sql("""
          insert into ouf_onboarding.approval_challenge(challenge_id,onboarding_version_id,source_id,
            configuration_hash,status,expires_at,confirmed_at)
          select :c,:p,source_id,configuration_hash,'CONFIRMED',expires_at,confirmed_at
          from ouf_onboarding.approval_challenge where onboarding_version_id=:old and status='CONFIRMED'
          """).params(params).update();
      db.sql("""
          insert into ouf_onboarding.approval_decision(decision_id,challenge_id,onboarding_version_id,
            actor_subject,decision,target_hash,authentication_context_ref,consent_until)
          select gen_random_uuid(),:c,:p,actor_subject,decision,target_hash,authentication_context_ref,now()+interval '1 minute'
          from ouf_onboarding.approval_decision where onboarding_version_id=:old and decision='APPROVE'
          """).params(params).update();
      db.sql("""
          insert into ouf_onboarding.csv_execution(practice_id,challenge_id,binding)
          select :p,:c,binding from ouf_onboarding.csv_execution where practice_id=:old
          """).params(params).update();
      status.setRollbackOnly();
      var registry=permissions.registry;
      assertThat(registry.csvRead(tenant,id,ref,"worker-u").proof().expiresAt()).isAfter(java.time.Instant.now().plusSeconds(60));
      assertThat(registry.csvRoleRead(tenant,id,"candidate",MappingReader.UDP,practice).proof().expiresAt())
          .isBefore(java.time.Instant.now().plusSeconds(61));
      assertThatThrownBy(()->registry.csvRead(tenant,id,"unknown","worker-u")).isInstanceOf(SecurityException.class);
      permissions.activate(2,permissions.members);
      assertThat(registry.active().orElseThrow().version()).isEqualTo(2);
      assertThat(registry.csvRead(tenant,id,ref,"worker-u").proof().expiresAt()).isAfter(java.time.Instant.now().plusSeconds(60));
    });
  }

  @Test void failedConfirmationCannotRollBackTheNewPolicy() throws Exception {
    promoted();
    transactions.executeWithoutResult(status->{
      status.setRollbackOnly();
      db.sql("alter table ouf_onboarding.csv_read_confirmation add constraint test_confirmation_failure "
          +"check (bundle_version<>2) not valid").update();
      permissions.activate(2,permissions.members);
      assertThat(permissions.registry.active().orElseThrow().version()).isEqualTo(2);
      assertThat(db.sql("select count(*) from ouf_onboarding.row_live_decision where bundle_ref=:r and operation='MAPPING_READ'")
          .param("r",ref).query(Integer.class).single()).isZero();
    });
  }

  @Test void aShorterPolicyReplacesTheDeliveredProofOnTheFirstPass() throws Exception {
    promoted();
    pass();
    var end=java.time.Instant.now().plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    List<Grant> shorter=org.springframework.test.util.ReflectionTestUtils.invokeMethod(permissions.compiler,
        "compile",tenant,permissions.now.minusSeconds(60),end);
    permissions.activate(2,shorter);
    pass();
    assertThat(java.time.Instant.parse(udp.wire.getLast().required("freshUntil").asText())).isEqualTo(end);
    travel(java.time.Duration.ofSeconds(575));
    permissions.activate(3,List.of(permissions.unrelated));
    pass();
    assertThat(db.sql("select fresh_until from ouf_onboarding.row_control_event where bundle_ref=:r and closing")
        .param("r",ref).query((r,i)->r.getTimestamp(1).toInstant()).single()).isBeforeOrEqualTo(end.minusSeconds(575));
  }

  @Test void monthlyReminderFindsAnOwnerWithOnlyRemoteRows() throws Exception {
    promoted();
    var head=JSON.createObjectNode().put("partitionKey","part-0");
    head.set("scope",JSON.valueToTree(java.util.Map.of("tenant",tenant,"sourceId",id,"typeCode","t","bundleRef",ref,"bundleVersion","1")));
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.csv_execution set visible_head=? where practice_id=?")
          .param(canonical(head)).param(scope.practiceRef()).update();
    });
    var gateway=mock(RowControlGateway.class);
    var empty=new QuarantineReminders.Summary(List.of(),false,0);
    var held=new QuarantineReminders.Group(id,"Righe ferme in UDP",2,"2026-01-01T00:00:00Z",List.of());
    when(gateway.quarantines(anyString(),anyString(),anyBoolean(),any())).thenReturn(empty);
    when(gateway.quarantines(tenant,id,true,head)).thenReturn(new QuarantineReminders.Summary(List.of(held),false,0));
    var notices=new QuarantineReminders(db,csv,Optional.of(gateway));
    notices.enqueue();
    notices.enqueue();
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.quarantine_reminder where tenant_id=? and issuer=? and subject_id=?
          and period=%s
        """.formatted(QuarantineReminders.PERIOD)).param(tenant).param(human.issuer()).param(human.subjectId())
        .query(Integer.class).single()).isOne();
    assertThat(notices.current(human)).containsExactly(held);
    assertThat(notices.page(human).partial()).isFalse();
    assertThatThrownBy(()->notices.page(user)).isInstanceOf(SecurityException.class);
  }

  @Test void promotedDataStayReadableForDaysWithFewDecisions() throws Exception {
    promoted();
    for(int hours=0;hours<8*24;hours++) {
      travel(java.time.Duration.ofHours(1));
      pass();
      assertThat(udp.readable(ref)).as("hour %s",hours+1).isTrue();
      if(hours==24) assertThat(renewals()).isBetween(4,6);
    }
    // Two streams, every 9 to 13 hours. Ingestion has finished and receives nothing.
    assertThat(renewals()).isBetween(28,46);
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.row_control_event join ouf_onboarding.row_control_delivery using(event_id)
        where source_id=:s and renewal and recipient<>'UDP'
        """).param("s",id).query(Integer.class).single()).isZero();
  }

  @Test void dataReturnAfterThreeDaysOfStoppedService() throws Exception {
    promoted();
    travel(java.time.Duration.ofDays(3));
    assertThat(udp.readable(ref)).isFalse();
    // An old delivery to Ingestion never settled: it must not stop the renewal.
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("""
          update ouf_onboarding.row_control_delivery d set state='EXHAUSTED',ack_at=null,receipt_ref=null,duplicate=null
          from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.source_id=:s and d.recipient='INGESTION_RUNTIME'
          """).param("s",id).update();
    });
    pass();
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.faults).isZero();
  }

  @Test void expiredDecisionIsNeverSentAndItsNumberIsUsedAgain() throws Exception {
    promoted();
    udp.down=true;
    for(int hours=0;hours<80;hours++) {
      travel(java.time.Duration.ofHours(1));
      pass();
    }
    assertThat(udp.readable(ref)).isFalse();
    assertThat(renewals()).isEqualTo(2); // One on its way for each stream, whatever the length of the outage.
    udp.down=false;
    for(int n=0;n<4;n++) {
      travel(java.time.Duration.ofMinutes(16));
      pass();
    }
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.faults).isZero();
    assertThat(renewals()).isEqualTo(4);
    assertThat(udp.wire.stream().filter(e->e.get("sequence").asInt()==2)).hasSize(2);
    travel(java.time.Duration.ofHours(13));
    pass();
    travel(java.time.Duration.ofHours(13));
    assertThat(udp.readable(ref)).isTrue();
  }

  @Test void lostReplyDoesNotRepeatTheDecision() throws Exception {
    promoted();
    travel(java.time.Duration.ofHours(13));
    udp.lost=true;
    pass();
    udp.lost=false;
    travel(java.time.Duration.ofMinutes(1));
    pass();
    assertThat(renewals()).isEqualTo(2);
    assertThat(udp.wire).hasSize(5);
    assertThat(udp.readable(ref)).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void removedPermissionHidesAtOnceAndReturnsWithIt(boolean denied) throws Exception {
    promoted();
    for(int hours=0;hours<14;hours++) { travel(java.time.Duration.ofHours(1)); pass(); }
    int before=renewals();
    var members=permissions.members;
    var read=members.stream().filter(g->g.capabilityId().equals("ouf.onboarding.configuration.read")
        && "worker-u".equals(g.servicePrincipalId())).findFirst().orElseThrow();
    var constraints=read.constraints();
    var deny=new Grant("stop-reading",read.capabilityId(),tenant,null,"worker-u",null,read.validFrom(),read.validUntil(),
        new it.comune.trieste.ouf.authorization.AuthorizationPolicy.GrantConstraints("DENY",null,constraints.resourceType(),null,
            constraints.resourceAttributes(),null,null,null,null,null));
    var without=denied?new ArrayList<>(members):new ArrayList<Grant>();
    without.add(denied?deny:permissions.unrelated);
    var removed=java.time.Instant.now();
    permissions.activate(2,without);
    // No local reading passes while UDP still has to hide the data.
    assertThatThrownBy(()->permissions.registry.csvRead(tenant,id,ref,"worker-u").proof().expiresAt())
        .satisfies(e->{ if(!denied) assertThat(e).isInstanceOf(SecurityException.class); });
    assertThat(db.sql("select count(*) from ouf_onboarding.row_live_decision where source_id=:s and stream=ouf_onboarding.row_read_stream(bundle_ref,'UDP')")
        .param("s",id).query(Integer.class).single()).isZero();
    pass();
    var last=udp.wire.getLast();
    var hidden=java.time.Instant.parse(last.get("freshUntil").asText());
    System.out.println("MISURA nascosti dopo ms="+java.time.Duration.between(removed,hidden).toMillis());
    assertThat(last.get("allowed").asBoolean()).isTrue();
    assertThat(hidden).isBefore(removed.plusSeconds(45));
    assertThat(udp.readable(ref)).isTrue();
    travel(java.time.Duration.ofSeconds(31));
    assertThat(udp.readable(ref)).isFalse();
    for(int hours=0;hours<48;hours++) { travel(java.time.Duration.ofHours(1)); pass(); }
    assertThat(renewals()).isEqualTo(before+1); // Hidden: nothing else to write.

    permissions.activate(3,members);
    pass();
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.faults).isZero();
    assertThat(incident()).isEmpty();
  }

  // The approved rule covers the reading and also the delivery of the decisions. Without the whole rule nobody
  // may tell UDP anything, so the data are hidden by the expiry of the last decision. They still return alone.
  @Test void wholeRuleRemovedHidesAtTheExpiryAndReturnsWithTheRule() throws Exception {
    promoted();
    travel(java.time.Duration.ofHours(13));
    pass();
    permissions.activate(2,List.of(permissions.unrelated));
    var sender=new PrincipalContext("s",tenant,PrincipalContext.ActorType.SERVICE,"authorization-w","acr","issuer","audience",
        Set.of("ouf.udp.authorization.decisions.write"));
    assertThatThrownBy(()->permissions.registry.requireExecution(sender,id,"ouf.udp.authorization.decisions.write"))
        .isInstanceOf(SecurityException.class);
    udp.refused=true;
    for(int hours=0;hours<30;hours++) {
      pass();
      travel(java.time.Duration.ofHours(1));
      assertThat(udp.readable(ref)).isEqualTo(hours<23);
    }
    udp.refused=false;
    permissions.activate(3,permissions.members);
    for(int n=0;n<2;n++) pass();
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.faults).isZero();
  }

  @Test void closingDecisionThatArrivesLateIsWrittenAgainNotSentExpired() throws Exception {
    promoted();
    pass();
    udp.down=true;
    permissions.activate(2,List.of(permissions.unrelated));
    pass();
    travel(java.time.Duration.ofSeconds(25));
    pass();
    assertThat(udp.readable(ref)).isTrue();
    udp.down=false;
    for(int n=0;n<3;n++) { travel(java.time.Duration.ofMinutes(2)); pass(); }
    travel(java.time.Duration.ofSeconds(31));
    assertThat(udp.readable(ref)).isFalse();
    assertThat(udp.faults).isZero();
    permissions.activate(3,permissions.members);
    pass();
    assertThat(udp.readable(ref)).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"REVOKED","WITHDRAWN","DISABLED","REPLACED"})
  void nothingIsRenewedAfterADefinitiveEnd(String end) throws Exception {
    promoted();
    travel(java.time.Duration.ofHours(6));
    pass();
    int before=renewals();
    var status=db.sql("select status from ouf_onboarding.source where source_id=:s").param("s",id).query(String.class).single();
    switch(end) {
      case "REVOKED" -> permissions.revoke(1,"worker-u");
      case "WITHDRAWN" -> db.sql("""
          insert into ouf_onboarding.row_mapping_withdrawal_outbox(tenant_id,source_id,scope,sequence,version) values(:t,:s,:r,1,:v)
          """).param("t",tenant).param("s",id).param("r",ref).param("v",scope.practiceRef()).update();
      case "DISABLED" -> db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",id).update();
      default -> db.sql("update ouf_onboarding.published_configuration set active=false where source_id=:s").param("s",id).update();
    }
    permissions.activate(2,permissions.members);
    for(int hours=0;hours<30;hours++) { travel(java.time.Duration.ofHours(1)); pass(); }
    assertThat(db.sql("select count(*) from ouf_onboarding.row_control_event where source_id=:s and renewal").param("s",id)
        .query(Integer.class).single()).isEqualTo(before);
    assertThat(udp.readable(ref)).isFalse();
    if(end.equals("DISABLED")) { // Disabling a source withdraws its mappings: this is not a missing permission.
      db.sql("update ouf_onboarding.source set status=:v where source_id=:s").param("v",status).param("s",id).update();
      pass();
      assertThat(udp.readable(ref)).isFalse();
    }
  }

  // Ingestion asks for the evidence once for each version, then only for the active publication before every block.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"REVOKED","WITHDRAWN","DISABLED","REPLACED"})
  void activePublicationIsRefusedWheneverItsEvidenceIs(String end) throws Exception {
    promoted();
    var archive=parse(db.sql("""
        select a.archive from ouf_onboarding.row_mapping_check a join ouf_onboarding.row_mapping_bundle b using(publication_id)
        where b.bundle_ref=:r
        """).param("r",ref).query(String.class).single().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var gateway=mock(RowGateway.class);
    when(gateway.attest(eq(tenant),any())).thenReturn((com.fasterxml.jackson.databind.node.ArrayNode)archive.get("attestations"));
    var envelopes=new RuntimePublicationEnvelope(JSON,tenant,2097152);
    var exchange=new RowExchange(db,permissions.registry,envelopes,"worker-i","worker-u");
    var access=new CsvExecutionAccess(db,permissions.registry,Optional.of(channel));
    org.springframework.test.util.ReflectionTestUtils.setField(exchange,"csv",execution(channel));
    org.springframework.test.util.ReflectionTestUtils.setField(exchange,"access",access);
    org.springframework.test.util.ReflectionTestUtils.setField(exchange,"gateway",gateway);
    org.assertj.core.api.ThrowableAssert.ThrowingCallable evidence=()->exchange.evidence(ingestion(RowExchange.EVIDENCE),ref);
    // The route of the active publication ends in this call, for the reference that is active now.
    org.assertj.core.api.ThrowableAssert.ThrowingCallable active=()->exchange.resolve(ingestion(RowExchange.READ),ref);
    assertThatCode(evidence).doesNotThrowAnyException();
    assertThatCode(active).doesNotThrowAnyException();
    switch(end) {
      case "REVOKED" -> permissions.revoke(1,"worker-i");
      case "WITHDRAWN" -> db.sql("""
          insert into ouf_onboarding.row_mapping_withdrawal_outbox(tenant_id,source_id,scope,sequence,version) values(:t,:s,:r,1,:v)
          """).param("t",tenant).param("s",id).param("r",ref).param("v",scope.practiceRef()).update();
      case "DISABLED" -> disable();
      default -> db.sql("update ouf_onboarding.published_configuration set active=false where source_id=:s").param("s",id).update();
    }
    assertThatThrownBy(evidence).isInstanceOf(SecurityException.class);
    assertThatThrownBy(active).isInstanceOf(SecurityException.class);
  }

  // UDP examines the request when its validity is over, for example after waiting for a connection.
  @Test void closingDecisionExaminedTooLateHasNoLastingEffect() throws Exception {
    promoted();
    pass();
    permissions.activate(2,List.of(permissions.unrelated));
    var held=new ArrayList<ObjectNode>();
    var slow=new RowDelivery.Channel() {
      public String fingerprint(ObjectNode e,String to) { return udp.fingerprint(e,to); }
      public ObjectNode exchange(ObjectNode e,String to,boolean lookup) {
        if(lookup) return udp.exchange(e,to,true);
        held.add(e.deepCopy());
        throw new RowDelivery.Transient(0);
      }
    };
    renewal().renew();
    var control=new RowDelivery(db);
    for(int n=0;n<5 && control.step("UDP",slow);n++);
    assertThat(held).hasSize(1);
    Thread.sleep(RowCsvRenewal.CLOSING.plusSeconds(1).toMillis());
    assertThatThrownBy(()->udp.exchange(held.getFirst(),"UDP",false)).isInstanceOf(RowDelivery.Transient.class);
    travel(java.time.Duration.ofMinutes(1));
    pass();
    travel(java.time.Duration.ofMinutes(1));
    pass();
    travel(RowCsvRenewal.CLOSING.plusSeconds(1));
    assertThat(udp.readable(ref)).isFalse(); // Written again, and this time received.
    permissions.activate(3,permissions.members);
    for(int hours=0;hours<72;hours++) {
      pass();
      travel(java.time.Duration.ofHours(1));
      assertThat(udp.readable(ref)).isTrue();
    }
    assertThat(udp.faults).isZero();
  }

  // After 24 hours without an answer the previous version stops a renewal for good. Back to this one, it is
  // examined again although expired: until it is settled nothing else can be written.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"EXHAUSTED,BUDGET,false","BLOCKED,INVALID,false","EXHAUSTED,BUDGET,true"})
  void renewalStoppedByThePreviousVersionIsSettled(String state,String reason,boolean reused) throws Exception {
    promoted();
    travel(java.time.Duration.ofHours(13));
    if(reused) { // The number of a decision that UDP never received. The previous version does not know it.
      udp.down=true;
      pass();
      travel(java.time.Duration.ofHours(25));
      udp.down=false;
      pass();
      renewal().renew();
      assertThat(renewals()).isEqualTo(4);
    } else renewal().renew();
    assertThat(db.sql("""
        update ouf_onboarding.row_control_delivery d set state=:state,reason=:reason,attempts=40,first_at=clock_timestamp(),
          body_hash=case when :reused then :other end
        from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.source_id=:s and e.renewal and d.absent_at is null
        """).param("state",state).param("reason",reason).param("reused",reused).param("other",hash(pin)).param("s",id).update()).isEqualTo(2);
    if(reused) {
      assertThat(udp.readable(ref)).isFalse();
      pass();
      assertThat(udp.readable(ref)).isTrue();
    }
    travel(java.time.Duration.ofHours(25));
    for(int n=0;n<3;n++) {
      pass();
      travel(java.time.Duration.ofMinutes(1));
    }
    assertThat(udp.readable(ref)).isTrue();
    assertThat(udp.faults).isZero();
  }

  @Test void twoInstancesWriteOneRenewal() throws Exception {
    promoted();
    travel(java.time.Duration.ofHours(13));
    var start=new CyclicBarrier(4);
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var runs=new ArrayList<Future<?>>();
      for(int n=0;n<4;n++) {
        var job=renewal();
        runs.add(pool.submit(()->{ start.await(10,TimeUnit.SECONDS); for(int k=0;k<5;k++) job.renew(); return null; }));
      }
      for(var run:runs) run.get(30,TimeUnit.SECONDS);
    }
    assertThat(renewals()).isEqualTo(2);
  }

  @Test void nothingIsRenewedWhileTheLoadIsRunning() throws Exception {
    promoted();
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.csv_execution set phase='PROMOTING' where practice_id=:p").param("p",scope.practiceRef()).update();
    });
    travel(java.time.Duration.ofHours(13));
    permissions.activate(2,List.of(permissions.unrelated));
    pass();
    assertThat(renewals()).isZero();
    var prior=db.sql("select event_id from ouf_onboarding.row_control_event where source_id=:s and stream=ouf_onboarding.row_read_stream(bundle_ref,'UDP')")
        .param("s",id).query(UUID.class).single();
    // The proof of the load has expired: UDP shows nothing, so there is no decision to write.
    assertThat(transactions.<Boolean>execute(status->permissions.registry.renewCsvRead(prior,id,ref,
        RowCsvRenewal.CLOSING,java.time.Duration.ZERO))).isFalse();
    assertThat(renewals()).isZero();
  }

  @Test void renewalIsSentAfterTheDayOfTheLoad() throws Exception {
    promoted();
    travel(java.time.Duration.ofHours(30));
    renewal().renew();
    var key=new RowControlGateway.Key(tenant,id,"ONBOARDING","UDP","PUBLISH");
    java.util.function.Function<String,ObjectNode> event=k->db.sql("select event_id from ouf_onboarding.row_control_event where source_id=:s and "+k)
        .param("s",id).query((r,i)->JSON.createObjectNode().put("eventId",r.getString(1)).put("bundleRef",ref)).single();
    assertThat(transactions.<Boolean>execute(status->RowControlGateway.lockRenewal(db,key,event.apply("operation='PUBLISH' and renewal")))).isTrue();
    assertThat(transactions.<Boolean>execute(status->RowControlGateway.lockRenewal(db,key,event.apply("operation='PUBLISH' and not renewal")))).isFalse();
    var other=new RowControlGateway.Key(tenant,"other","ONBOARDING","UDP","PUBLISH");
    assertThatThrownBy(()->transactions.execute(status->RowControlGateway.lockRenewal(db,other,event.apply("operation='PUBLISH' and renewal"))))
        .isInstanceOf(SecurityException.class);
    db.sql("update ouf_onboarding.published_configuration set active=false where source_id=:s").param("s",id).update();
    assertThatThrownBy(()->transactions.execute(status->RowControlGateway.lockRenewal(db,key,event.apply("operation='PUBLISH' and renewal"))))
        .isInstanceOf(SecurityException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"APPROVED","PREFLIGHT","CHECKING"})
  void publicationStartsWithMostOfTheDayAhead(String phase) {
    publicationStartsWithMostOfTheDayAhead(phase,()->{});
    phase("PUBLISHED");
    assertThat(db.sql("select started_at>clock_timestamp()-interval '1 minute' from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
  }

  private RowControlGateway approvedForPublication(Runnable lastCheck) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    db.sql("""
        insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
        values('csv-test',1,clock_timestamp(),'fixture','csv-test','{}') on conflict do nothing
        """).update();
    db.sql("""
        insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version)
        values(true,'csv-test',1) on conflict do nothing
        """).update();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    when(channel.csvCall(eq(tenant),eq(id),anyString(),anyString(),anyString(),any(),any())).thenAnswer(call->{
      if("PREFLIGHT".equals(call.getArgument(4))) return JSON.createObjectNode();
      ObjectNode body=call.getArgument(5);
      String to=call.getArgument(3);
      if(to.equals("UDP")) lastCheck.run();
      var reply=JSON.createObjectNode().put("consumer",to).put("compatible",true)
          .put("attestationRef",to.equals("UDP")?UUID.randomUUID().toString():"ingestion:"+hash(body).substring(7));
      reply.set("expiresAt",executionDocument("facts").get("attestationExpiresAt"));
      for(String k:List.of("configurationHash","configRevision","bundleHash")) reply.set(k,body.get("mapping").get(k));
      return reply;
    });
    return channel;
  }

  private void publicationStartsWithMostOfTheDayAhead(String phase,Runnable lastCheck) {
    var channel=approvedForPublication(lastCheck);
    for(int i=0;i<List.of("APPROVED","PREFLIGHT","CHECKING").indexOf(phase);i++) execution(channel).resume();
    phase(phase);
    db.sql("""
        update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '23 hours 59 minutes 40 seconds' where practice_id=:p
        """).param("p",scope.practiceRef()).update();
    for(int i=0;i<3;i++) {
      dueNow();
      execution(channel).resume();
    }
  }

  private static SourceApiFetchPort.Failure tooLarge() {
    return new SourceApiFetchPort.Failure("SOURCE_RESPONSE_TOO_LARGE",null,null,null,null,413);
  }

  private void closedForItsSize() {
    assertThat(incident()).isEqualTo("TOO_LARGE");
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","HELD");
    long rows=db.sql("select (source_document::jsonb#>>'{observed,rowCount}')::bigint from ouf_onboarding.csv_practice where practice_id=:p")
        .param("p",scope.practiceRef()).query(Long.class).single();
    assertThat((String)read.get("message")).contains("il file è troppo grande","Ha "+rows+(rows==1?" riga":" righe"),
        "Dividilo in file più piccoli").doesNotContain("temporaneamente","riprenderà");
  }

  @Test void aFileTooLargeForACheckClosesTheRunAndIsNotAskedAgain() {
    var channel=approvedForPublication(()->{ throw tooLarge(); });
    for(int i=0;i<6;i++) {
      dueNow();
      execution(channel).resume();
    }
    closedForItsSize();
    verify(channel,times(1)).csvCall(eq(tenant),eq(id),eq("ONBOARDING"),eq("UDP"),eq("CHECK"),any(),any());
  }

  @Test void aFileTooLargeForTheInstallationClosesTheRunAndIsNotSentAgain() {
    publishCsv();
    phaseOf(scope.practiceRef(),"INSTALLING");
    var sent=new java.util.concurrent.atomic.AtomicInteger();
    var peer=new RowDelivery.Channel() {
      public String fingerprint(ObjectNode event,String recipient) { return hash(pin); }
      public ObjectNode exchange(ObjectNode event,String recipient,boolean lookup) {
        if(event.has("operation")) return JSON.createObjectNode().put("eventId",event.get("eventId").asText())
            .put("duplicate",lookup).put("bodyHash",hash(event)).put("receiptRef","receipt-"+recipient);
        sent.incrementAndGet();
        throw tooLarge();
      }
    };
    var ref=executionDocument("facts").at("/scope/bundleRef").asText();
    readerDecisions(ref);
    when(grants.csvMapping(any(),eq(id),eq(ref))).thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    alone(()->{
      var control=new RowDelivery(db);
      for(int n=0;n<20 && control.step("UDP",peer);n++);
      var jobs=new RowDelivery(db,true);
      assertThat(jobs.step("UDP",peer)).isTrue();
      db.sql("""
          update ouf_onboarding.row_lot_delivery set due_at=clock_timestamp() where event_id in
            (select event_id from ouf_onboarding.row_lot_command where bundle_ref=:r)
          """).param("r",ref).update();
      assertThat(jobs.step("UDP",peer)).isFalse();
    });
    assertThat(sent).hasValue(1);
    closedForItsSize();
  }

  private String nextIn(String interval) {
    return db.sql("select case when next_at<=clock_timestamp()+cast(:i as interval) then 'SOON' else 'LATER' end "
        +"from ouf_onboarding.csv_execution where practice_id=:p").param("i",interval).param("p",scope.practiceRef())
        .query(String.class).single();
  }

  private void waitLong(String phase) {
    phaseOf(scope.practiceRef(),phase);
    db.sql("""
        update ouf_onboarding.csv_execution set failures=3,waiting_reason='PENDING',waiting_since=clock_timestamp()-interval '1 hour',
          next_at=clock_timestamp()+interval '15 minutes' where practice_id=:p
        """).param("p",scope.practiceRef()).update();
    assertThat(nextIn("2 seconds")).isEqualTo("LATER");
  }

  // Five steps that need nobody else: a pause after each one would only add up.
  @Test void aStepThatSucceedsIsFollowedByTheNextOneAtOnce() throws Exception {
    var channel=approvedForPublication(()->{});
    when(grants.csvMapping(any(),eq(id),anyString())).thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    dueNow();
    execution(channel).poll();
    java.util.function.Supplier<String> phase=()->db.sql("select phase from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(String.class).single();
    for(int n=0;n<300 && !"INSTALLING".equals(phase.get());n++) Thread.sleep(100);
    phase("INSTALLING");
    // The installation is still being delivered: work in progress, looked at again in a second or two, and not a failure.
    java.util.function.Supplier<String> reason=()->db.sql("""
        select coalesce(waiting_reason,'')||failures from ouf_onboarding.csv_execution where practice_id=:p
        """).param("p",scope.practiceRef()).query(String.class).single();
    for(int n=0;n<100 && !reason.get().startsWith("PENDING");n++) Thread.sleep(50);
    assertThat(reason.get()).isEqualTo("PENDING0");
    assertThat(nextIn("2 seconds")).isEqualTo("SOON");
  }

  @Test void theReceiptOfTheInstallationWakesThePracticeThatWaitsForIt() {
    publishCsv();
    waitLong("INSTALLING");
    assertThat(db.sql("""
        update ouf_onboarding.row_lot_delivery d set state='PAUSED',reason='CONFIGURATION'
        from ouf_onboarding.row_lot_command j where j.event_id=d.event_id and j.operation='INSTALL' and j.bundle_ref=:r
        """).param("r",executionDocument("facts").at("/scope/bundleRef").asText()).update()).isOne();
    dueNow();
    execution(channel).resume();
    phase("INSTALLING");
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("collegamento");
    deliver(false);
    assertThat(nextIn("0 seconds")).isEqualTo("SOON");
  }

  @Test void theLastCheckBeforeAnEffectBringsTheReadingOfItsResultForward() {
    deliverInstall(false);
    waitLong("INSTALLING");
    doReturn(executionDocument("proofs").at("/items/0")).when(channel)
        .csvCall(eq(tenant),eq(id),eq("ONBOARDING"),eq("INGESTION_RUNTIME"),eq("CHECK"),any(),any());
    recheck(channel,"INSTALL");
    assertThat(nextIn("2 seconds")).isEqualTo("SOON");
    // From here the wait grows again from the beginning.
    assertThat(db.sql("select failures=0 and waiting_since is null from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
  }

  // Ingestion asks for its permission as soon as it knows the publication, often while UDP is still installing it.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"1,503","60,503","1,429","0,0"})
  void theRequestForThePermissionBringsTheReadingOfTheInstallationForward(int asked,int status) {
    deliverInstall(false);
    when(grants.active()).thenReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("csv-test",1,java.time.Instant.now())));
    var facts=executionDocument("facts");
    var lot=JSON.createObjectNode().put("revision",2).put("partitionKey","part-0").put("lotId",UUID.randomUUID().toString())
        .put("ingestionRunId",UUID.randomUUID().toString()).put("sequenceNo",1).putNull("baseVisibleHash");
    for(String k:List.of("scope","bundleHash")) lot.set(k,facts.get(k));
    var request=JSON.createObjectNode().put("commandHash",hash(RowPeriodicGrant.command(lot)))
        .put("publicationId",db.sql("select publication_id from ouf_onboarding.csv_execution where practice_id=:p")
            .param("p",scope.practiceRef()).query(UUID.class).single().toString());
    request.set("lot",lot);
    var head=RowCsvGrant.headQuery(lot).put("sequenceNo",0);
    for(String k:List.of("lotId","ingestionRunId","outcomeHash","visibleHash")) head.putNull(k);
    request.set("base",head.deepCopy());
    var installed=new java.util.concurrent.atomic.AtomicBoolean();
    var reads=new java.util.concurrent.atomic.AtomicInteger();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    doAnswer(call->{
      if("HEAD".equals(call.getArgument(4))) return head.deepCopy();
      reads.incrementAndGet();
      if(!installed.get()) throw new SourceApiFetchPort.Failure(status==429?"SOURCE_RATE_LIMITED":"SOURCE_UNAVAILABLE",
          java.time.Duration.ofSeconds(asked),null,null,null,status);
      return call.getArgument(5,ObjectNode.class).deepCopy().put("state","INSTALLED");
    }).when(channel).csvCall(eq(tenant),eq(id),anyString(),eq("UDP"),anyString(),any(),any());
    var worker=execution(channel);
    dueNow();
    worker.resume();
    phase("INSTALLING");
    for(int n=0;n<4;n++) {
      worker.resume();
      if(n<3) advanceRetry("INSTALLING");
    }
    var client=ingestion("ouf.onboarding.lot-grant.request");
    java.util.function.Supplier<Map<String,Object>> kept=()->db.sql("""
        select failures,next_at,waiting_since,waiting_reason from ouf_onboarding.csv_execution where practice_id=:p
        """).param("p",scope.practiceRef()).query().singleRow();
    var before=kept.get();
    assertThat(before).containsEntry("failures",4);
    assertThat(nextIn("3 seconds")).isEqualTo("LATER");
    assertThat(reads).hasValue(4);
    // Who has not made that wait does not know whether a service asked for it: it stays.
    assertPending(()->execution(channel).issue(client,id,request));
    assertThat(kept.get()).isEqualTo(before);
    if(asked!=1 || status!=503) {
      // Too many requests, or no answer: the whole wait stays. Otherwise what the service asked for, and no less.
      long start=System.nanoTime();
      assertPending(()->worker.issue(client,id,request));
      assertThat(java.time.Duration.ofNanos(System.nanoTime()-start)).isLessThan(java.time.Duration.ofMillis(1500));
      if(asked==60) assertThat(nextIn("50 seconds")).isEqualTo("LATER");
      else assertThat(kept.get()).isEqualTo(before);
      assertThat(kept.get()).containsEntry("failures",4);
      assertThat(reads).hasValue(4);
      return;
    }
    // Still not ready. The failures go on being counted, and asking again and again gives one reading a second at most.
    long start=System.nanoTime();
    for(int n=0;n<3;n++) assertPending(()->worker.issue(client,id,request));
    long seconds=java.time.Duration.ofNanos(System.nanoTime()-start).toSeconds();
    assertThat(reads.get()).isBetween(5,5+(int)seconds);
    assertThat(kept.get()).containsEntry("failures",reads.get()).containsEntry("waiting_since",before.get("waiting_since"));
    phase("INSTALLING");
    installed.set(true);
    start=System.nanoTime();
    var pair=worker.issue(client,id,request);
    assertThat(java.time.Duration.ofNanos(System.nanoTime()-start)).isLessThan(java.time.Duration.ofSeconds(4));
    assertThat(pair.at("/grant/lot")).isEqualTo(lot);
    phase("EXECUTING");
  }

  private static void assertPending(org.assertj.core.api.ThrowableAssert.ThrowingCallable request) {
    assertThatThrownBy(request).isInstanceOfSatisfying(DomainFailure.class,failure->{
      assertThat(failure.code()).isEqualTo("CSV_PENDING");
      assertThat(failure.status().value()).isEqualTo(503);
    });
  }

  /** Semantic publishes another set. It names again the terms of the approved table, the first one with a new revision or not. */
  private void published(boolean changed) {
    var catalog=release.catalog().<ObjectNode>deepCopy().put("publicationSetId",UUID.randomUUID().toString());
    var next=new RowSemantic.Release(catalog,JSON.getNodeFactory().textNode("urn:fixture:next"));
    var reply=selectedTerms();
    reply.setAll(Map.of("catalog",catalog,"generation",next.generation()));
    reply.path("terms").forEach(term->((ObjectNode)term).put("publicationSetId",catalog.path("publicationSetId").asText()));
    if(changed) ((ObjectNode)reply.at("/terms/0")).put("revisionId",UUID.randomUUID().toString());
    doReturn(next).when(semantic).catalog(tenant);
    doReturn(reply).when(semantic).terms(eq(tenant),any());
  }

  @Test void anUnrelatedPublicationDoesNotCloseAnApprovedTable() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    published(false);
    execution(channel).resume();
    phase("PREFLIGHT");
    // The same after a restart, when the day of the first compilation has passed and Semantic does not answer at once.
    db.sql("update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '25 hours' where practice_id=:p")
        .param("p",scope.practiceRef()).update();
    doThrow(transientFailure()).when(semantic).terms(eq(tenant),any());
    execution(channel).resume();
    phase("APPROVED");
    published(false);
    dueNow();
    execution(channel).resume();
    phase("PREFLIGHT");
    var candidate=parse(db.sql("select candidate from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(String.class).single().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(candidate.at("/evidence/model/catalog")).as("What the person approved").isEqualTo(release.catalog());
  }

  /** The conflict of the real client, which reads the 409 of Semantic on this path. */
  private RuntimeException conflict() throws Exception {
    var real=new RowSemantic(recovery,"https://semantic.invalid/catalog","https://semantic.invalid/assess","",tenant);
    org.springframework.test.util.ReflectionTestUtils.setField(real,"termsUrl","https://semantic.invalid/terms");
    var client=mock(java.net.http.HttpClient.class);
    var answer=mock(java.net.http.HttpResponse.class);
    when(answer.statusCode()).thenReturn(409);
    when(answer.body()).thenReturn(java.io.InputStream.nullInputStream());
    when(answer.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of(),(k,v)->true));
    when(client.send(any(),any())).thenReturn(answer);
    org.springframework.test.util.ReflectionTestUtils.setField(real,"http",client);
    var credential=Files.createTempFile("terms",".txt");
    try {
      Files.writeString(credential,"fixture");
      return (RuntimeException)catchThrowable(()->real.post(tenant,RowSemantic.READ,"https://semantic.invalid/terms",
          JSON.createObjectNode(),credential.toString(),"semantic",false));
    } finally {
      verify(client).send(any(),any());
      Files.delete(credential);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"client","terms","catalog"})
  void aPublicationBetweenTheTwoReadingsIsAWait(String where) throws Exception {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    published(false);
    // The client turns the conflict of some paths into an outage and lets that of the others through.
    var conflict="client".equals(where)?conflict():new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null);
    if("catalog".equals(where)) doThrow(conflict).when(semantic).catalog(tenant);
    else doThrow(conflict).when(semantic).terms(eq(tenant),any());
    for(int i=0;i<3;i++) {
      execution(channel).resume();
      phase("APPROVED");
      assertThat(incident()).as(where).isEmpty();
      dueNow();
    }
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).doesNotContain("contenuto non corrisponde");
    published(false);
    execution(channel).resume();
    phase("PREFLIGHT");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  @Tag("beforePin") @Tag("columnAccess") @Tag("meanings")
  void anApprovedListCountsAsUnchangedOnlyWithItsRevision(boolean third) throws Exception {
    jointReview(third);
    var row=db.sql("""
        select c.model,k.document,v.term_configuration from ouf_onboarding.csv_review v
        join ouf_onboarding.csv_receipt c using(practice_id,revision) join ouf_onboarding.csv_revision r using(practice_id,revision)
        join ouf_onboarding.csv_pin k on k.practice_id=r.practice_id and k.version=r.pin_version where r.practice_id=:p
        """).param("p",scope.practiceRef()).query((r,i)->List.of(read(r.getString(1)),read(r.getString(2)),read(r.getString(3)))).single();
    var rule=row.get(0).at("/plan/leaves/1/codelist/rule");
    var catalog=release.catalog().<ObjectNode>deepCopy().put("publicationSetId",UUID.randomUUID().toString());
    var next=new RowSemantic.Release(catalog,JSON.getNodeFactory().textNode("urn:fixture:next"));
    for (String list:List.of("same","changed","removed")) {
      var asked=new ArrayList<JsonNode>();
      boolean unchanged=RowCsvTerms.unchanged(row.get(0),row.get(1),row.get(2),next,false,request->{
        asked.add(request.get("terms"));
        assertThat(request.get("generation")).isEqualTo(next.generation());
        ObjectNode reply;
        if (asked.size()==1) reply=(ObjectNode)semantic.terms(tenant,new RowCsvTerms(row.get(0),row.get(1)).request()).deepCopy();
        else {
          assertThat(request.get("terms")).isEqualTo(JSON.createArrayNode().add(rule.at("/target/schemeIri")));
          if ("removed".equals(list)) return JSON.createObjectNode().put("code",RowSemantic.TERM_NOT_IN_RELEASE);
          reply=JSON.createObjectNode();
          var term=reply.putArray("terms").addObject().put("artifactType","VOCABULARY").put("semanticVersion","2");
          term.set("semanticId",rule.at("/target/schemeIri"));
          term.put("revisionId","same".equals(list)?rule.get("revisionId").asText():UUID.randomUUID().toString());
        }
        reply.setAll(Map.of("catalog",catalog,"generation",next.generation()));
        reply.path("terms").forEach(term->((ObjectNode)term).set("publicationSetId",catalog.get("publicationSetId")));
        return reply;
      });
      assertThat(asked).hasSize(2);
      assertThat(unchanged).as(list).isEqualTo("same".equals(list));
    }
  }

  private static ObjectNode read(String document) {
    return parse(document.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  @Test void changedVocabularyIsToldToThePerson() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    execution(channel).resume();
    phase("PREFLIGHT");
    published(true);
    db.sql("update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '25 hours' where practice_id=:p")
        .param("p",scope.practiceRef()).update();
    execution(channel).resume();
    assertThat(incident()).isEqualTo("VOCABULARY");
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","BLOCKED");
    assertThat((String)read.get("message")).contains("vocabolario","Ricarica il file").doesNotContain("contenuto non corrisponde");
  }

  private void copy(String table,String key,UUID from,Map<String,Object> changes) {
    db.sql("insert into ouf_onboarding."+table+" select (jsonb_populate_record(t,cast(:c as jsonb))).* from ouf_onboarding."+table+
        " t where "+key+"=:k").param("c",JSON.valueToTree(changes).toString()).param("k",from).update();
  }

  private UUID other() {
    return db.sql("""
        select x.practice_id from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        where p.tenant_id=:t and x.practice_id<>:p
        """).param("t",tenant).param("p",scope.practiceRef()).query(UUID.class).single();
  }

  private void withdraw(UUID practice) {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.onboarding_version set state='REVOKED',frozen_at=clock_timestamp(),configuration_hash=coalesce(configuration_hash,'sha256:'||repeat('a',64)) where onboarding_version_id=:p")
          .param("p",practice).update();
    });
  }

  /** The same person confirms another practice. */
  private void approveAgain(String other) {
    var p=scope.practiceRef();
    var next=UUID.randomUUID();
    var file=UUID.randomUUID();
    var table=UUID.randomUUID();
    var confirmed=UUID.randomUUID();
    String again=UUID.randomUUID().toString();
    copy("managed_file_asset","asset_id",asset,other.equals("CONTENT")
        ?Map.of("asset_id",file,"staging_ref","object://staging/"+file,"content_hash",hash(JSON.valueToTree(again)))
        :Map.of("asset_id",file,"staging_ref","object://staging/"+file));
    copy("file_profile","profile_id",profile,Map.of("profile_id",table,"asset_id",file));
    db.sql("""
        insert into ouf_onboarding.source select (jsonb_populate_record(t,jsonb_build_object('source_id',cast(:n as text),'name',cast(:n as text)))).*
        from ouf_onboarding.source t where source_id=:s
        """).param("n",again).param("s",id).update();
    copy("onboarding_version","onboarding_version_id",p,Map.of("onboarding_version_id",next,"source_id",again));
    copy("csv_practice","practice_id",p,Map.of("practice_id",next,"source_id",again,"asset_id",file,"profile_id",table,
        "command_key",UUID.randomUUID(),"subject_id",other.equals("OWNER")?"another":"author"));
    transactions.executeWithoutResult(status->{
      // The analysis of the second practice is not needed here: skip its foreign keys.
      db.sql("set local session_replication_role=replica").update();
      db.sql("""
          insert into ouf_onboarding.approval_challenge(challenge_id,onboarding_version_id,source_id,configuration_hash,
            status,expires_at,config_revision,confirmed_at)
          values(:c,:p,:s,:h,'CONFIRMED',clock_timestamp()+interval '1 day',8,clock_timestamp()+make_interval(secs=>:at))
          """).param("c",confirmed).param("p",next).param("s",again).param("h",hash(pin))
          .param("at",other.equals("OLDER")?-86400:5).update();
      db.sql("insert into ouf_onboarding.csv_execution(practice_id,challenge_id,binding,next_at) values(:p,:c,:b,clock_timestamp()+interval '1 day')")
          .param("p",next).param("c",confirmed).param("b",hash(pin)).update();
    });
  }

  @Test void practiceReplacedDuringTheLastCheckIsNotPublished() {
    var again=new java.util.concurrent.atomic.AtomicBoolean();
    publicationStartsWithMostOfTheDayAhead("CHECKING",()->{ if(again.compareAndSet(false,true)) { approveAgain("SAME"); phaseOf(other(),"PUBLISHED"); } });
    assertThat(incident()).isEqualTo("SUPERSEDED");
    assertThat(db.sql("select count(*) from ouf_onboarding.published_configuration where source_id=:s").param("s",id)
        .query(Integer.class).single()).isZero();
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("Da qui non sarà pubblicato nulla");
    // After the publication the same stop must not promise that nothing was published.
    db.sql("update ouf_onboarding.csv_execution set phase='PUBLISHED' where practice_id=:p").param("p",scope.practiceRef()).update();
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("sostituita").doesNotContain("pubblicato nulla");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"BUDGET,SAME","INTERVENTION,SAME","VETO,SAME","BUDGET,OLDER","BUDGET,OWNER","BUDGET,CONTENT"})
  void replacedPracticeIsNotReopened(String code,String other) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    var p=scope.practiceRef();
    approveAgain(other);
    phaseOf(other(),"PUBLISHED");
    db.sql("""
        update ouf_onboarding.csv_execution set incident=:code,attempts=128,started_at=clock_timestamp()-interval '30 days' where practice_id=:p
        """).param("code",code).param("p",p).update();
    clearInvocations(store);
    execution(channel).resume();
    if(other.equals("SAME")) {
      dueNow();
      execution(channel).resume();
      verifyNoInteractions(store);
      assertThat(incident()).isEqualTo("SUPERSEDED");
      var read=csv.read(user,id,scope.practiceRef());
      assertThat(read).containsEntry("state","HELD");
      assertThat((String)read.get("message")).contains("sostituita","più recente").doesNotContain("Ricarica");
    } else phase("PREFLIGHT");
  }

  private void phaseOf(UUID practice,String phase) {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update(); // No outcome is needed here.
      db.sql("""
          update ouf_onboarding.csv_execution set phase=:phase,
            receipt_id=case when :phase in ('PROMOTING','VISIBLE') then gen_random_uuid() end,
            visible_head=case when :phase='VISIBLE' then '{}' end where practice_id=:p
          """).param("phase",phase).param("p",practice).update();
    });
  }

  private String incident(UUID practice) {
    return db.sql("select coalesce(incident,'') from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",practice).query(String.class).single();
  }

  // The practice of the test is the later one. What counts is whether the earlier one has its receipt.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"PUBLISHED","EXECUTING","PROMOTING","VISIBLE","REVOKED"})
  void sameFileApprovedTwiceIsPublishedOnce(String earlier) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    approveAgain("OLDER");
    var other=other();
    phaseOf(other,earlier.equals("REVOKED")?"VISIBLE":earlier);
    if(earlier.equals("REVOKED")) withdraw(other);
    execution(channel).resume();
    if(Set.of("PUBLISHED","EXECUTING","REVOKED").contains(earlier)) {
      phase("PREFLIGHT");
      assertThat(incident(other)).isEmpty(); // Nothing is replaced before the checks are passed.
      return;
    }
    assertThat(incident(other)).isEmpty();
    if(earlier.equals("PROMOTING")) {
      phase("APPROVED");
      phaseOf(other,"VISIBLE");
      dueNow();
      execution(channel).resume();
    }
    assertThat(incident()).isEqualTo("DUPLICATE");
    assertThat(incident(other)).isEmpty();
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","BLOCKED");
    assertThat((String)read.get("message")).contains("già pubblicati","precedente","correggere il modello","va prima ritirata")
        .doesNotContain("amministratore");
    var linked=execution(channel);
    for(String on:List.of("publishedData","visibilityEnabled"))
      org.springframework.test.util.ReflectionTestUtils.setField(linked,on,true);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",linked);
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("già pubblicati","cambiare che cosa è pubblico","ritirarla")
        .doesNotContain("amministratore");
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",configured);
    // Withdrawn on its page, that is with its source disabled.
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=(select source_id from ouf_onboarding.csv_practice where practice_id=:p)")
        .param("p",other).update();
    read=csv.read(user,id,scope.practiceRef());
    assertThat((String)read.get("message")).contains("è stata ritirata","ora puoi ricaricare il file").doesNotContain("amministratore");
    assertThat(read).containsEntry("state","BLOCKED");
    assertThat(((Map<?,?>)read.get("next")).get("reasonCode")).isEqualTo("CSV_DUPLICATE_WITHDRAWN");
  }

  private static final String PUBLISHED_BEFORE="I dati di questo file sono già pubblicati da una tua pratica precedente";

  private void assertDuplicate(Map<String,Object> read,String state) {
    assertThat(read).containsEntry("state",state);
    assertThat((String)read.get("message")).startsWith(PUBLISHED_BEFORE);
    assertThat((Map<?,?>)RowSchema.next(read.get("next"))).satisfies(next->{
      assertThat(next.get("action")).isEqualTo("BLOCKED");
      assertThat(next.get("reasonCode")).isEqualTo("CSV_DUPLICATE");
      assertThat(next.get("userMessage")).isEqualTo(read.get("message"));
    });
  }

  // The content is known when the practice opens: nobody has worked on it yet.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"SAME,VISIBLE,true","OLDER,VISIBLE,true","SAME,EXECUTING,false","SAME,PROMOTING,false",
      "SAME,BLOCKED,false","SAME,REVOKED,false","CONTENT,VISIBLE,false","OWNER,VISIBLE,false"})
  void publishedContentIsToldWhenThePracticeOpens(String other,String phase,boolean duplicate) {
    var opened=csv.open(user,open,"before");
    approveAgain(other);
    phaseOf(other(),phase.equals("REVOKED")?"VISIBLE":phase);
    if(phase.equals("REVOKED")) withdraw(other());
    var again=csv.open(user,open,"after");
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(again).isEqualTo(opened); // The exchange admits no other answer.
    if(!duplicate) {
      assertThat(read).containsEntry("state","PINNED").doesNotContainKey("message");
      assertThat(((Map<?,?>)read.get("next")).get("reasonCode")).isEqualTo("CSV_PROPOSAL_REQUIRED");
      return;
    }
    assertDuplicate(read,"PINNED"); // The phase stays the one of the revision. The next step says to stop.
    withdraw(other());
    assertThat(csv.open(user,open,"after")).isEqualTo(opened);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","PINNED").doesNotContainKey("message");
  }

  @Test @Tag("columnAccess") void publishedContentNeverReachesACard() {
    approveAgain("SAME");
    phaseOf(other(),"VISIBLE");
    var command=checkedPractice();
    assertDuplicate(csv.read(user,id,scope.practiceRef()),"HELD");
    var digest=hash(JSON.valueToTree(command));
    assertDuplicate(csv.prepare(user,command,digest),"HELD");
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_review where practice_id=:p").param("p",scope.practiceRef())
        .query(Integer.class).single()).isZero();
    // Nothing has been spent: once the earlier publication is withdrawn the same command prepares the card.
    withdraw(other());
    assertThat(csv.prepare(user,command,digest)).containsEntry("state","IN_REVIEW");
  }

  @Test @Tag("columnAccess") void cardOfPublishedContentSaysSoAndCannotBeApproved() {
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    approveAgain("SAME");
    phaseOf(other(),"VISIBLE");
    var read=csv.read(user,id,practice);
    assertDuplicate(read,"HELD");
    assertThat(read).doesNotContainKeys("reviewUrl","challengeId","challengeRenewable").containsKey("receiptRef");
    var card=csv.card(human,challenge,practice);
    assertThat(card).containsEntry("onboardingState","HELD").containsEntry("status","CREATED");
    assertThat(((Map<?,?>)card.get("progress")).get("message")).isEqualTo(read.get("message"));
    var decision=new Decision((String)card.get("configuration_hash"),(int)review.get("version"));
    assertDuplicate(csv.decide(human,challenge,practice,"confirm",decision,"test"),"HELD");
    assertThat(db.sql("select count(*) from ouf_onboarding.approval_decision where onboarding_version_id=:p")
        .param("p",practice).query(Integer.class).single()).isZero();
    withdraw(other());
    assertThat(csv.read(user,id,practice)).containsEntry("state","IN_REVIEW").containsEntry("humanReviewPending",true);
    assertThat(csv.decide(human,challenge,practice,"confirm",decision,"test")).containsEntry("state","APPROVED");
  }

  // The person can still close a practice that will not publish anything.
  @Test @Tag("columnAccess") void cardOfPublishedContentCanBeRefused() {
    var review=controlledCard();
    approveAgain("SAME");
    phaseOf(other(),"VISIBLE");
    var decision=new Decision((String)review.get("configurationHash"),(int)review.get("version"));
    assertThat(csv.decide(human,(UUID)review.get("challengeId"),scope.practiceRef(),"reject",decision,"test"))
        .containsEntry("state","REJECTED").doesNotContainKey("message");
  }

  // The earlier one is replaced together with the publication of the later one.
  @Test void laterPracticeTakesThePlaceWhenItPublishes() {
    var again=new java.util.concurrent.atomic.AtomicBoolean();
    publicationStartsWithMostOfTheDayAhead("CHECKING",()->{ if(again.compareAndSet(false,true)) { approveAgain("OLDER"); phaseOf(other(),"EXECUTING"); } });
    phase("PUBLISHED");
    assertThat(incident(other())).isEqualTo("SUPERSEDED");
  }

  // A later one that is still being checked, or that has stopped, does not close an earlier one that is still good.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"APPROVED,","CHECKING,","CHECKING,INVALID","PUBLISHED,INVALID","INSTALLING,EXPIRED","PUBLISHED,REVOKED"})
  void practiceIsNotReplacedByOneThatDoesNotPublish(String phase,String closed) {
    var again=new java.util.concurrent.atomic.AtomicBoolean();
    publicationStartsWithMostOfTheDayAhead("CHECKING",()->{
      if(!again.compareAndSet(false,true)) return;
      approveAgain("SAME");
      phaseOf(other(),phase);
      if("REVOKED".equals(closed)) withdraw(other());
      else db.sql("update ouf_onboarding.csv_execution set incident=:i where practice_id=:p").param("i",closed,java.sql.Types.VARCHAR)
          .param("p",other()).update();
    });
    phase("PUBLISHED");
    assertThat(incident()).isEmpty();
  }

  @Test void replacedPracticeSaysWhenTheLaterOneHasStopped() {
    runningPracticeIsReplacedByTheLaterOne("INSTALLED","SAME");
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("Segui la pratica più recente");
    db.sql("update ouf_onboarding.csv_execution set incident='INVALID' where practice_id=:p").param("p",other()).update();
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("si è fermata","Ricarica il file").doesNotContain("Segui");
  }

  // Told while nothing has failed yet, not only after a stop.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"APPROVED,SAME","INSTALLED,SAME","PROMOTING,SAME","VISIBLE,SAME","APPROVED,OWNER","APPROVED,CONTENT"})
  void runningPracticeIsReplacedByTheLaterOne(String phase,String other) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    phaseOf(scope.practiceRef(),phase);
    approveAgain(other);
    phaseOf(other(),"PUBLISHED");
    db.sql("update ouf_onboarding.csv_execution set next_at=clock_timestamp()+interval '1 hour' where practice_id=:p")
        .param("p",scope.practiceRef()).update();
    execution(mock(RowControlGateway.class)).resume();
    assertThat(incident()).isEqualTo(other.equals("SAME") && Set.of("APPROVED","INSTALLED").contains(phase)?"SUPERSEDED":"");
  }

  @Test void firstDecisionRefusedForTheClockIsSentAgain() throws Exception {
    promoted(20); // Reaches VISIBLE: every refused decision is received once, with its own number.
    assertThat(udp.wire).isNotEmpty().allMatch(e->e.get("allowed").asBoolean());
    assertThat(udp.faults).isZero();
  }

  // A renewal written before the revocation and never received: the stream of the publication has no refusal of its own.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void nothingPositiveLeavesAfterARevocation(boolean stopped) throws Exception {
    promoted();
    travel(java.time.Duration.ofHours(13));
    renewal().renew();
    assertThat(renewals()).isEqualTo(2);
    if(stopped) db.sql("""
        update ouf_onboarding.row_control_delivery d set state='BLOCKED',reason='INVALID',attempts=1,first_at=clock_timestamp()
        from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.source_id=:s and e.renewal
        """).param("s",id).update();
    int before=udp.wire.size();
    permissions.revoke(1,"worker-u");
    for(int n=0;n<4;n++) { pass(); travel(java.time.Duration.ofMinutes(20)); }
    assertThat(renewals()).isEqualTo(3); // The refusal. No positive decision is written after it.
    assertThat(udp.wire.subList(before,udp.wire.size())).hasSize(1).allMatch(e->!e.get("allowed").asBoolean());
    assertThat(udp.readable(ref)).isFalse();
  }

  private RowCsvExecution execution(RowControlGateway channel) {
    var worker=new RowCsvExecution(db,transactions,Optional.of(channel),publications,compiler,
        new RuntimePublicationEnvelope(JSON,tenant,2097152),grants,semantic,storage);
    Map.of("reader","worker-i","udp","worker-u","tenant",tenant,"practice",csv)
        .forEach((name,value)->org.springframework.test.util.ReflectionTestUtils.setField(worker,name,value));
    return worker;
  }

  private void advanceRetry(String expected) {
    phase(expected);
    var waiting=csv.read(user,id,scope.practiceRef());
    Map<?,?> poll=(Map<?,?>)RowSchema.next(waiting.get("next"));
    assertThat(poll.get("action")).isEqualTo("POLL");
    assertThat(poll.get("userMessage")).isEqualTo(waiting.get("message"));
    assertThat(db.sql("""
        update ouf_onboarding.csv_execution set next_at=clock_timestamp(),waiting_since=waiting_since-(next_at-clock_timestamp())
        where practice_id=:p and next_at>clock_timestamp() and fence is null and attempts>0
        """).param("p",scope.practiceRef()).update()).isOne();
  }

  private static ObjectNode twoEntered() {
    var counts=JSON.createObjectNode().put("contract","ouf.csv-row-outcome.v1").put("rows",2)
        .put("entered",2).put("held",0).put("identicalCopies",0).put("notRecords",0).put("excluded",0)
        .put("questionCount",0);
    counts.putArray("reasons");
    counts.putArray("questions");
    return counts;
  }

  private static ObjectNode publicOutcome() {
    var summary=JSON.createObjectNode().put("status","NONE").put("hasExcluded",false)
        .put("hasIdenticalCopies",false).put("hasMoreQuestions",false);
    summary.putArray("reasons");
    summary.putArray("questions");
    return summary;
  }

  private static void checkHeldProgress(Map<String,Object> read,Object progress) {
    assertThat(read).containsEntry("rowOutcome",twoEntered()).doesNotContainKeys("rowCount","heldRows");
    var expected=new LinkedHashMap<>(read);
    expected.put("rowCount",2);
    expected.put("heldRows",0);
    assertThat(progress).isEqualTo(expected);
    var wire=CodelistChatProjection.workflow(read);
    assertThat(wire.required("rowOutcome")).isEqualTo(publicOutcome());
    assertThat(wire.has("rowCount") || wire.has("heldRows") || wire.has("configurationHash")).isFalse();
  }

  private void checkPublishedData(boolean blocked) {
    UUID practice=scope.practiceRef();
    var args=proposal(1);
    var proposed=args.required("basis");
    args.remove(List.of("basis","commandKey","expectedVersion"));
    args.put("contract",RowV2.CONTRACT).put("view","ROW_MODEL").set("unitProfileRef",open.get("unitProfileRef"));
    var before=csv.row(user,scope,args);
    assertThat(before.has("publishedDataUrl")).isFalse();
    byte[] original=RowModelService.csvBytes(before);
    var model=callback(1).required("model");
    var receipt=(UUID)csv.read(user,id,practice).get("receiptRef");
    var expected=RowCsvPractice.rowStatus(args.get("batchId").asText(),
        CsvContinuation.of(practice,source,9,2,hash(proposed),receipt,"CONFIRMED"));
    expected.put("state",model.at("/result/status").asText()).put("evidenceVerified",true)
        .put("verifiedReceiptRef",receipt.toString());
    var publicModel=expected.putObject("model");
    for (String key:List.of("contract","analysisId","revision")) publicModel.set(key,proposed.required(key));
    publicModel.putObject("result").put("status","PASS").putObject("binding")
        .put("basisHash",hash(proposed)).put("profileHash",hash(proposed.required("source")));
    var catalog=expected.putObject("verifiedCatalog");
    for (String key:List.of("hash","version","publicationSetId")) catalog.set(key,pin.required("catalog").required(key));
    expected.set("rowOutcome",publicOutcome());
    assertThat(original).isEqualTo(RowModelService.csvBytes(expected));

    var signed=db.sql("""
        select d.decision_id,d.target_hash,c.configuration_hash,r.basis,r.proposal_hash
          from ouf_onboarding.csv_execution x
          join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id
          join ouf_onboarding.approval_decision d on d.challenge_id=c.challenge_id and d.decision='APPROVE'
          join ouf_onboarding.csv_revision r on r.practice_id=x.practice_id and r.revision=2
         where x.practice_id=:p
        """).param("p",practice).query().singleRow();
    var stored=parse(signed.get("basis").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(signed.get("target_hash")).isEqualTo(signed.get("configuration_hash"));
    assertThat(stored).isEqualTo(RowDraft.basis(model));
    assertThat(signed.get("proposal_hash")).isEqualTo(hash(proposed)).isNotEqualTo(hash(stored));
    ObjectNode approved=model.deepCopy();
    approved.withObject("/result/approval").put("channel","THS").put("receiptRef","ths:row-model:"+signed.get("decision_id"))
        .put("basisHash",hash(stored)).put("rulesHash",hash(model.at("/result/rules")));
    var candidate=executionDocument("candidate");
    assertThat(candidate.requiredAt("/evidence/model")).isEqualTo(approved);
    for (String path:List.of("/mapping/configurationHash","/evidence/thsApproval/configurationHash"))
      assertThat(candidate.requiredAt(path).asText()).isEqualTo(signed.get("configuration_hash"));
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"publishedData",true);
    try {
      var enabled=csv.row(user,scope,args);
      var other=new PrincipalContext("second",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",human.scopes());
      assertThatThrownBy(()->csv.published(other,practice)).isInstanceOf(SecurityException.class);
      var noRead=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
      assertThatThrownBy(()->csv.published(noRead,practice)).isInstanceOf(SecurityException.class);
      transactions.executeWithoutResult(tx->{
        UUID nonCsv=UUID.randomUUID();
        String sourceId="other-"+UUID.randomUUID();
        db.sql("""
            insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
            values(:s,'Fixture','INTERNAL_MANAGED','MANAGED','author')
            """).param("s",sourceId).update();
        db.sql("""
            insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,lock_version)
            values(:p,:s,1,'DRAFT',1)
            """).param("p",nonCsv).param("s",sourceId).update();
        assertThatThrownBy(()->csv.published(human,nonCsv)).isInstanceOf(DomainFailure.class);
        tx.setRollbackOnly();
      });
      if (blocked) {
        assertThatThrownBy(()->csv.published(human,practice)).isInstanceOf(SecurityException.class);
      } else {
        assertThat(enabled.remove("publishedDataUrl").asText())
            .isEqualTo("https://example.invalid/trusted-human/published-data/?practice="+practice);
        var decided=csv.card(human,db.sql("select challenge_id from ouf_onboarding.csv_execution where practice_id=:p")
            .param("p",practice).query(UUID.class).single(),practice);
        assertThat(decided).containsEntry("publishedDataUrl","https://example.invalid/trusted-human/published-data/?practice="+practice);
        assertThat(((Map<?,?>)decided.get("decision")).get("outcome")).isEqualTo("APPROVED");
        for (var read:List.of(csv.read(user,id,practice),reviews.readLatest(user,id))) assertThat(read)
            .containsEntry("publishedDataUrl","https://example.invalid/trusted-human/published-data/?practice="+practice);
        var saved=csv.published(human,practice);
        assertThat(saved.sourceId()).isEqualTo(id);
        // The page title: the name of the file, when the person's upload has one.
        assertThat(saved.name()).isEqualTo("File CSV");
        db.sql("update ouf_onboarding.managed_file_asset set display_name='Mercati 2026.csv' where asset_id=:a").param("a",asset).update();
        assertThat(csv.published(human,practice).name()).isEqualTo("Mercati 2026.csv");
        assertThat(saved.publicationRef()).isEqualTo(executionDocument("facts").at("/scope/bundleRef").asText());
        assertThat(saved.canonicalType()).isEqualTo(executionDocument("facts").at("/scope/typeCode").asText());
        assertThat(saved.fields()).isNotEmpty();
      }
      assertThat(RowModelService.csvBytes(enabled)).isEqualTo(original);
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"publishedData",false);
    }
    assertThat(RowModelService.csvBytes(csv.row(user,scope,args))).isEqualTo(original);
  }

  private void publishCsv() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    publishApproved();
  }

  @Test void renewedGatewayAfterReservationPublishesTheSameCsv() throws Exception {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var first=it.comune.trieste.ouf.onboarding.api.RowAuthorityApiTest.certificate("primo");
    var renewed=it.comune.trieste.ouf.onboarding.api.RowAuthorityApiTest.certificate("rinnovato");
    publishApproved("sha256:"+TlsIdentity.of(first),"sha256:"+TlsIdentity.of(renewed));
  }

  private void publishApproved() { publishApproved(hash(source),null); }

  private void publishApproved(String gateway,String renewed) {
    db.sql("""
        insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
        values('csv-test',1,clock_timestamp(),'fixture','csv-test','{}') on conflict do nothing
        """).update();
    db.sql("""
        insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version)
        values(true,'csv-test',1) on conflict do nothing
        """).update();
    when(grants.csvRoleRead(eq(tenant),eq(id),anyString(),any(MappingReader.class),any(UUID.class))).thenAnswer(call->
        grants.csvRoleRead(tenant,id,call.getArgument(2),call.getArgument(3)));
    when(grants.csvRoleRead(eq(tenant),eq(id),anyString(),any(MappingReader.class))).thenAnswer(call->
        new AuthorizationPolicyRegistry.CurrentRead(worker("ouf.onboarding.configuration.read"),
          new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.ReadProof("fixture",1,java.time.Instant.now().plusSeconds(7200))));

    var routes=new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("test-onboarding",gateway,
        RowCsvGrant.CONTENT,java.time.Instant.now().plusSeconds(3600)),hash(pin));
    when(channel.csvProfile(anyString(),eq(id))).thenReturn(routes);
    var worker=execution(channel);
    worker.resume();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","CANDIDATE_FROZEN").doesNotContainKey("publicationRef");
    var owner=new CsvExecutionAccess(db,grants,Optional.of(channel));
    var ingestion=new PrincipalContext("i",tenant,PrincipalContext.ActorType.SERVICE,"worker-i","acr","issuer","audience",
        Set.of(CsvExecutionAccess.CANDIDATE));
    var facts=db.sql("select facts from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(String.class).single();
    var query=parse(facts.getBytes(java.nio.charset.StandardCharsets.UTF_8)).retain("scope","candidateHash","evidenceHash");
    var confirmation=transactions.execute(status->owner.candidate(ingestion,query));
    assertThat(confirmation.size()).isEqualTo(7);
    assertThat(confirmation.path("validUntil").longValue()).isBetween(System.currentTimeMillis(),System.currentTimeMillis()+30000);
    assertThatThrownBy(()->owner.candidate(ingestion,query.deepCopy().put("candidateHash",hash(query))))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->owner.candidate(ingestion,query.deepCopy().put("extra",1)))
        .isInstanceOf(IllegalArgumentException.class);
    var calls=Collections.synchronizedList(new ArrayList<String>());
    // The two checks are asked together: at the first turn both fail, at the second only UDP.
    var checks=new java.util.concurrent.ConcurrentHashMap<String,Integer>();
    var udpRef=UUID.randomUUID().toString();
    when(channel.csvCall(eq(tenant),eq(id),eq("ONBOARDING"),anyString(),anyString(),any(),any()))
        .thenAnswer(call->{
          var op=call.getArgument(4,String.class);
          var recipient=call.getArgument(3,String.class);
          var body=call.getArgument(5,ObjectNode.class);
          calls.add(op+"-"+recipient);
          if(op.equals("PREFLIGHT")) {
            assertThat(body.size()).isEqualTo(14);
            if(calls.size()==1) throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60));
            return JSON.createObjectNode().put("preflightHash",hash(body));
          }
          assertThat(body.has("asset")).isTrue();
          if(checks.merge(recipient,1,Integer::sum)<=("UDP".equals(recipient)?2:1)) {
            if("UDP".equals(recipient)) throw new org.springframework.transaction.CannotCreateTransactionException(
                "test",new java.sql.SQLTransientConnectionException());
            throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60));
          }
          var reply=JSON.createObjectNode().put("consumer",recipient).put("compatible",true)
              .put("attestationRef",recipient.equals("UDP")?udpRef:"ingestion:"+hash(body).substring(7))
              .put("expiresAt",executionDocument("facts").required("attestationExpiresAt").asText());
          for(String k:List.of("configurationHash","configRevision","bundleHash"))reply.set(k,body.get("mapping").get(k));
          return reply;
        });
    worker.resume();
    worker.resume();
    assertThat(calls).hasSize(1);
    var waiting=csv.read(user,id,scope.practiceRef());
    assertThat(waiting).containsEntry("state","CANDIDATE_FROZEN");
    assertThat(((Map<?,?>)waiting.get("next")).get("action")).isEqualTo("POLL");
    advanceRetry("PREFLIGHT");
    worker.resume();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","RESERVED");
    if(renewed!=null) {
      assertThat(executionDocument("facts").required("gatewayCertificateSha256").asText()).isEqualTo(renewed);
      var next=new RowPeriodicGrant.Profile("test-onboarding",renewed,RowCsvGrant.CONTENT,routes.profile().policyUntil());
      doReturn(new RowControlGateway.PreflightRoute(next,routes.binding())).when(channel).csvProfile(tenant,id);
      worker=execution(channel);
    }
    worker.resume();
    // The phase has advanced: its first failure waits what the owner asked, not the total of past passes.
    assertThat(db.sql("select next_at<=clock_timestamp()+interval '65 seconds' from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
    advanceRetry("CHECKING");
    execution(channel).resume();
    // Another instance continues the same count, so the second failure waits longer.
    assertThat(db.sql("""
        select failures=2 and next_at>clock_timestamp()+interval '10 seconds'
        from ouf_onboarding.csv_execution where practice_id=:p
        """).param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
    advanceRetry("CHECKING");
    execution(channel).resume();
    assertThat(db.sql("select failures from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
    assertThat(calls).startsWith("PREFLIGHT-INGESTION_RUNTIME","PREFLIGHT-INGESTION_RUNTIME");
    assertThat(calls.subList(2,calls.size())).containsExactlyInAnyOrder("CHECK-INGESTION_RUNTIME","CHECK-UDP",
        "CHECK-INGESTION_RUNTIME","CHECK-UDP","CHECK-INGESTION_RUNTIME","CHECK-UDP");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","PUBLISHED")
        .containsKeys("publicationRef","canonicalType").doesNotContainKey("represented");
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.row_mapping_outbox b join ouf_onboarding.csv_execution x using(publication_id)
        join ouf_onboarding.row_control_event e on e.event_id=b.publication_id and e.operation='PUBLISH'
        join ouf_onboarding.row_lot_command j on j.bundle_ref=b.bundle_ref and j.operation='INSTALL'
        where x.practice_id=:p
        """).param("p",scope.practiceRef()).query(Integer.class).single()).isOne();
    assertThat(owner.candidate(ingestion,query).path("state").asText()).isEqualTo("APPROVED");
    assertThatThrownBy(()->owner.file(ingestion,"object://staging/"+asset)).isInstanceOf(SecurityException.class);
  }

  // The administrator renews a certificate or the deadline of the routes. 0: the routes of the fixture.
  private void renewRoutes(RowControlGateway channel,int number) {
    if(number>0) doReturn(new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("test-onboarding",hash(source),
        RowCsvGrant.CONTENT,java.time.Instant.now().plusSeconds(7200)),routesHash(number))).when(channel).csvProfile(tenant,id);
  }

  // Another instance, as after the restart that loads them.
  private void followRoutes(RowControlGateway channel,int number) {
    renewRoutes(channel,number);
    execution(channel).resume();
    assertThat(db.sql("select routes_binding from ouf_onboarding.csv_execution where practice_id=:p and incident is null")
        .param("p",scope.practiceRef()).query(String.class).single()).isEqualTo(channel.csvProfile(tenant,id).binding());
  }

  private static String routesHash(int number) { return hash(JSON.createObjectNode().put("routes",number)); }

  @Test void anotherGatewayCertificateIsAWaitForAPublishedTable() {
    publishCsv();
    var fixture=channel.csvProfile(tenant,id);
    java.util.function.Supplier<String> followed=()->db.sql(
        "select routes_binding from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(String.class).single();
    // The proofs end. The gateway certificate has changed and Ingestion still holds the previous one.
    db.sql("update ouf_onboarding.csv_execution set facts=:f,next_at=clock_timestamp() where practice_id=:p")
        .param("f",canonical(executionDocument("facts").put("expiresAt",java.time.Instant.now().minusSeconds(30)
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()))).param("p",scope.practiceRef()).update();
    doReturn(new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("test-onboarding",hash(pin),
        RowCsvGrant.CONTENT,null),routesHash(2))).when(channel).csvProfile(tenant,id);
    execution(channel).resume();
    phase("PUBLISHED");
    assertThat(followed.get()).isEqualTo(routesHash(2));
    assertThat(db.sql("select reissue is null and waiting_reason is not null from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
    // The identity is the expected one again: the proofs are asked once more, by another instance.
    doReturn(new RowControlGateway.PreflightRoute(fixture.profile(),routesHash(3))).when(channel).csvProfile(tenant,id);
    execution(channel).resume();
    phase("PUBLISHED");
    assertThat(db.sql("select reissue from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(String.class).single()).isEqualTo("PREFLIGHT");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"CONTENT_CHANGED","CONSENT_EXPIRED","REVOKED","VETO_CONFIRMED"})
  void noTechnicalRenewalAfterDefinitiveStop(String reason) {
    publishCsv();
    if("CONTENT_CHANGED".equals(reason)) when(store.get(anyString())).thenReturn(new byte[]{1,2});
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      if("CONSENT_EXPIRED".equals(reason))
        db.sql("update ouf_onboarding.approval_decision set consent_until=clock_timestamp()-interval '1 hour' where onboarding_version_id=:p")
            .param("p",scope.practiceRef()).update();
      if("REVOKED".equals(reason))
        db.sql("update ouf_onboarding.onboarding_version set state='REVOKED' where onboarding_version_id=:p")
            .param("p",scope.practiceRef()).update();
      db.sql("""
          update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '25 hours',facts=:f,
            incident=case when :veto then 'VETO_CONFIRMED' end where practice_id=:p
          """).param("p",scope.practiceRef()).param("veto","VETO_CONFIRMED".equals(reason))
          .param("f",canonical(executionDocument("facts").put("expiresAt",java.time.Instant.now().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()))).update();
    });
    clearInvocations(channel);
    for(int i=0;i<2;i++) execution(channel).resume();
    assertThat(incident()).isEqualTo(reason);
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","HELD");
    assertThat(read.get("message").toString()).contains("amministratore").doesNotContain("THS");
    verify(channel,never()).csvCall(anyString(),anyString(),anyString(),anyString(),anyString(),any(),any());
  }

  @Test void confirmedCsvRestartsAtPreflightAndPublishesOnce() {
    publishCsv();
    var owner=new CsvExecutionAccess(db,grants,Optional.of(channel));
    var ingestion=ingestion(CsvExecutionAccess.CANDIDATE);
    var query=executionDocument("facts").retain("scope","candidateHash","evidenceHash");
    assertThat(owner.candidate(ingestion,query).path("state").asText()).isEqualTo("APPROVED");
    db.sql("""
        insert into ouf_authorization.row_iam_revocation
          (event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id)
        values(gen_random_uuid(),'fixture',:t,:s,'worker-i',1,clock_timestamp(),'revoker')
        """).param("t",tenant).param("s",id).update();
    assertThatThrownBy(()->owner.candidate(ingestion,query)).isInstanceOf(SecurityException.class);
    var restarted=new CsvExecutionAccess(db,grants,Optional.of(channel));
    assertThatThrownBy(()->restarted.candidate(ingestion,query)).isInstanceOf(SecurityException.class);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","HELD");
  }

  private ObjectNode executionDocument(String column) {
    var row=db.sql("select * from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query().singleRow();
    return parse(row.get(column).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private void phase(String expected) {
    var row=db.sql("select phase,incident from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query().singleRow();
    assertThat(row).containsEntry("incident",null).containsEntry("phase",expected);
  }

  private PrincipalContext ingestion(String scope) {
    return new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"worker-i","acr","issuer","audience",Set.of(scope));
  }

  @Test void onlyIngestionPublishWaitsForDurableInstallReceipt() { deliverInstall(false); }

  @Test void withdrawalDuringDispatchPreservesTheReceiptWithoutRestoringAuthority() { deliverInstall(true); }

  private void deliverInstall(boolean withdraw) {
    publishCsv();
    deliver(withdraw);
  }

  /** Older fixtures are invisible to SKIP LOCKED, without consuming their deliveries. */
  private void alone(Runnable work) {
    transactions.executeWithoutResult(status->{
      for(String queue:List.of("control","lot")) {
        String events=queue.equals("control")?"row_control_event":"row_lot_command";
        db.sql("select d.event_id from ouf_onboarding.row_"+queue+"_delivery d join ouf_onboarding."+events+
            " e using(event_id) where e.source_id<>:id and d.state in ('READY','PAUSED','SENDING') for update of d")
            .param("id",id).query(UUID.class).list();
      }
      CompletableFuture.runAsync(work).orTimeout(15,TimeUnit.SECONDS).join();
    });
  }

  private void deliver(boolean withdraw) {
    String ref=executionDocument("facts").at("/scope/bundleRef").asText();
    readerDecisions(ref);
    when(grants.csvMapping(any(),eq(id),eq(ref))).thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    var sent=new ArrayList<String>();
    var accepted=new HashSet<String>();
    var peer=new RowDelivery.Channel() {
      public String fingerprint(ObjectNode event,String recipient) { return hash(pin); }
      public ObjectNode exchange(ObjectNode event,String recipient,boolean lookup) {
        assertThat(event.get("sourceId").asText()).isEqualTo(id);
        String operation=event.path("operation").asText("INSTALL");
        String eventId=event.get("eventId").asText();
        if(lookup) assertThat(accepted).contains(eventId);
        else sent.add(operation+"-"+recipient);
        if(operation.equals("INSTALL") && !lookup) {
          assertThat(accepted.add(eventId)).isTrue();
          throw new RowDelivery.Transient(60); // UDP committed, but the reply was lost.
        }
        if(withdraw && "PUBLISH-INGESTION_RUNTIME".equals(sent.getLast()))
          db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:id").param("id",id).update();
        return JSON.createObjectNode().put("eventId",eventId).put("duplicate",lookup)
            .put("bodyHash",hash(event)).put("receiptRef","receipt-"+recipient);
      }
    };
    var control=new RowDelivery(db);
    var jobs=new RowDelivery(db,true);
    alone(()->{
        for(int i=0;i<2;i++) assertThat(control.step("INGESTION_RUNTIME",peer)).isTrue();
        assertThat(control.step("INGESTION_RUNTIME",peer)).isFalse();
        assertThat(sent).containsExactly("MAPPING_READ-INGESTION_RUNTIME","MAPPING_READ-INGESTION_RUNTIME");
        for(int i=0;i<3;i++) assertThat(control.step("UDP",peer)).isTrue();
        assertThat(sent).contains("PUBLISH-UDP","MAPPING_READ-UDP");
        assertThat(control.step("INGESTION_RUNTIME",peer)).isFalse();
        assertThat(jobs.step("UDP",peer)).isTrue();
        assertThat(control.step("INGESTION_RUNTIME",peer)).isFalse();
        assertThat(db.sql("""
            update ouf_onboarding.row_lot_delivery set due_at=clock_timestamp()
            where event_id=:e and state='PAUSED' and attempts=1 and due_at>clock_timestamp()
            """).param("e",UUID.fromString(accepted.iterator().next())).update()).isOne();
        assertThat(new RowDelivery(db,true).step("UDP",peer)).isTrue();
        assertThat(control.step("INGESTION_RUNTIME",peer)).isTrue();
        assertThat(sent.subList(5,7)).containsExactly("INSTALL-UDP","PUBLISH-INGESTION_RUNTIME");
    });
    var delivery=db.sql("""
        select d.* from ouf_onboarding.row_control_delivery d join ouf_onboarding.csv_execution x
          on x.publication_id=d.event_id where x.practice_id=:p and d.recipient='INGESTION_RUNTIME'
        """).param("p",scope.practiceRef()).query().singleRow();
    assertThat(delivery).containsEntry("state",withdraw?"PAUSED":"ACK").containsEntry("fence",null);
    if(withdraw) {
      assertThat(delivery.get("receipt_ref")).isNull();
      readings("HELD","REVOKED","PUBLICATION_REVOKED","NONE");
      assertThatThrownBy(()->csv.published(human,scope.practiceRef())).isInstanceOfAny(DomainFailure.class,SecurityException.class);
      assertThat(db.sql("select count(*) from ouf_onboarding.row_live_decision where bundle_ref=:r")
          .param("r",ref).query(Integer.class).single()).isZero();
    }
    assertThat(db.sql("""
        select receipt_ref from ouf_onboarding.csv_delivery_receipt
        where event_id=:e and recipient='INGESTION_RUNTIME' and body_hash=:h
        """).param("e",delivery.get("event_id")).param("h",delivery.get("body_hash")).query(String.class).single())
        .isEqualTo("receipt-INGESTION_RUNTIME");
  }

  private ObjectNode recheck(RowControlGateway transport,String effect) {
    var owner=new CsvExecutionAccess(db,grants,Optional.of(transport));
    owner.transactions=transactions;
    var actor=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"worker-u","acr","issuer","audience",
        Set.of(CsvExecutionAccess.CANDIDATE));
    var candidate=executionDocument("candidate");
    var request=JSON.createObjectNode().put("contract","ouf.lot-recheck.v1").put("effect",effect)
        .put("attestationRef",executionDocument("proofs").at("/items/1/attestationRef").asText())
        .put("candidateHash",hash(candidate)).put("publicationHash",hash(candidate.required("publication")));
    for(String key:List.of("scope","onboardingVersionId","configurationHash","configRevision","bundleHash"))
      request.set(key,candidate.required("mapping").required(key));
    var answer=owner.recheck(actor,request);
    assertThat(answer.required("request")).isEqualTo(request);
    return answer;
  }

  // As in travel(), simulate the passage of time on an append-only fixture.
  private void consentFixture(java.time.Instant limit) {
    transactions.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("update ouf_onboarding.approval_decision set consent_until=:limit where onboarding_version_id=:p")
          .param("p",scope.practiceRef()).param("limit",java.sql.Timestamp.from(limit)).update();
    });
  }

  @Test void consentExpiresDuringFreshCheck() {
    deliverInstall(false);
    var positive=executionDocument("proofs").at("/items/0");
    doAnswer(call->{
      assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      consentFixture(java.time.Instant.now().minusSeconds(1));
      return positive;
    }).when(channel).csvCall(eq(tenant),eq(id),eq("ONBOARDING"),eq("INGESTION_RUNTIME"),eq("CHECK"),any(),any());
    var denied=recheck(channel,"INSTALL");
    assertThat(denied.required("state").asText()).isEqualTo("CONSENT_EXPIRED");
    assertThat(denied.has("proofRef")).isFalse();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","HELD");
  }

  @Test void installLostProofRechecksConsentAndVeto() {
    deliverInstall(false);
    var limit=java.time.Instant.now().plusSeconds(20).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    consentFixture(limit);
    var lost=recheck(channel,"INSTALL");
    var retry=recheck(channel,"INSTALL");
    assertThat(retry.size()).isEqualTo(5);
    assertThat(retry.required("state").asText()).isEqualTo("APPROVED");
    assertThat(retry.required("consentExpiresAt").asText()).isEqualTo(limit.toString());
    assertThat(retry.required("validUntil").longValue()).isBetween(System.currentTimeMillis(),limit.toEpochMilli());
    assertThat(UUID.fromString(retry.required("proofRef").asText())).isNotEqualTo(UUID.fromString(lost.required("proofRef").asText()));
    var veto=executionDocument("proofs").at("/items/0").<ObjectNode>deepCopy().put("compatible",false);
    doReturn(veto).when(channel).csvCall(eq(tenant),eq(id),eq("ONBOARDING"),eq("INGESTION_RUNTIME"),eq("CHECK"),any(),any());
    assertThat(recheck(channel,"INSTALL").required("state").asText()).isEqualTo("VETO");
    assertThat(incident()).isEqualTo("VETO_CONFIRMED");
    assertThat(recheck(channel,"INSTALL").has("proofRef")).isFalse();
  }

  private void readerDecisions(String ref) { readerDecisions(ref,1); }

  private void readerDecisions(String ref,int sequence) {
    for(String reader:List.of("worker-i","worker-u")) {
      var event=UUID.randomUUID();
      db.sql("""
          insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,bundle_version,
              tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,decision_code,authentication_context_ref)
          select :e,'read',bundle_id,version,:t,'service',:reader,'ouf.onboarding.configuration.read','READ',true,'ALLOW','test'
          from ouf_authorization.active_policy_bundle where singleton_key
          """).param("e",event).param("t",tenant).param("reader",reader).update();
      db.sql("""
          insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
            stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision)
          select decision_id,:t,:s,:ref,'AUTHORIZATION','MAPPING_READ',
            ouf_onboarding.row_read_stream(:ref,:role),:sequence,:v,10+:sequence,'read',true,
            decided_at,decided_at+interval '2 hours','fixture',1
          from ouf_authorization.authorization_decision_audit where decision_id=:e
          """).param("role",reader.equals("worker-i")?"INGESTION_RUNTIME":"UDP").param("sequence",sequence).param("t",tenant).param("s",id).param("ref",ref)
          .param("v",scope.practiceRef()).param("e",event).update();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"COMPLETE","BLOCKED","EARLY","LATE","REPLACED","OUTAGE","REJECT","STOPPED","ROUTES","ANOMALIES"})
  void grantReceiptAndPromotionSurviveRestart(String order) throws Exception {
    deliverInstall(false);
    var x=db.sql("select * from ouf_onboarding.csv_execution where practice_id=:p").param("p",scope.practiceRef()).query().singleRow();
    var facts=parse(x.get("facts").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    when(grants.active()).thenReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("csv-test",1,java.time.Instant.now())));
    var channel=mock(RowControlGateway.class);
    when(channel.csvProfile(tenant,id)).thenReturn(new RowControlGateway.PreflightRoute(
        new RowPeriodicGrant.Profile("test-onboarding",hash(pin),RowCsvGrant.CONTENT,java.time.Instant.now().plusSeconds(3600)),hash(pin)));
    var lot=JSON.createObjectNode().put("revision",2).put("partitionKey","part-0").put("lotId",UUID.randomUUID().toString())
        .put("ingestionRunId",UUID.randomUUID().toString()).put("sequenceNo",1).putNull("baseVisibleHash");
    for(String k:List.of("scope","bundleHash")) lot.set(k,facts.get(k));
    var request=JSON.createObjectNode().put("publicationId",x.get("publication_id").toString())
        .put("commandHash",hash(RowPeriodicGrant.command(lot)));
    request.set("lot",lot);
    var head=RowCsvGrant.headQuery(lot).put("sequenceNo",0);
    for(String k:List.of("lotId","ingestionRunId","outcomeHash","visibleHash")) head.putNull(k);
    request.set("base",head.deepCopy());
    var unavailable=new java.util.concurrent.atomic.AtomicBoolean(true);
    var refused=new java.util.concurrent.atomic.AtomicBoolean();
    var racing=new java.util.concurrent.atomic.AtomicBoolean();
    var removed=new java.util.concurrent.atomic.AtomicBoolean();
    var barrier=new CyclicBarrier(2);
    when(channel.csvCall(eq(tenant),eq(id),anyString(),eq("UDP"),anyString(),any(),any())).thenAnswer(call->{
      if(unavailable.get()) throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60));
      if("INSTALLED".equals(call.getArgument(4))) return call.getArgument(5,ObjectNode.class).deepCopy().put("state","INSTALLED");
      if(removed.getAndSet(false))
        doThrow(new SecurityException()).when(grants).requireExecution(any(),eq(id),eq("ouf.onboarding.lot-grant.request"));
      if(racing.get() && "AUTHORIZATION".equals(call.getArgument(2))) barrier.await(10,TimeUnit.SECONDS);
      if(refused.get()) throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null); // What a 403 becomes.
      return head.deepCopy();
    });
    var worker=execution(channel);
    worker.resume();
    phase("INSTALLING");
    worker.resume();
    advanceRetry("INSTALLING");
    unavailable.set(false);
    var rotated="ROUTES".equals(order);
    if(rotated) renewRoutes(channel,1);
    execution(channel).resume();
    phase("INSTALLED");
    if(rotated) followRoutes(channel,2);
    var client=ingestion("ouf.onboarding.lot-grant.request");
    if("COMPLETE".equals(order)) {
      // The client leaves while HEAD is being answered. Nothing can be committed on its behalf.
      removed.set(true);
      assertThatThrownBy(()->worker.issue(client,id,request.deepCopy())).isInstanceOf(SecurityException.class);
      assertThat(removed.get()).isFalse();
      phase("INSTALLED");
      assertThat(db.sql("select count(*) from ouf_onboarding.csv_assent where practice_id=:p")
          .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
      doReturn(Optional.empty()).when(grants).requireExecution(any(),eq(id),eq("ouf.onboarding.lot-grant.request"));
    }
    // A16-A18: both workers have read the unissued grant. Lose the response after commit.
    racing.set(true);
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var lost=pool.submit(()->{
        worker.issue(client,id,request.deepCopy());
        throw new java.io.EOFException("response lost");
      });
      var concurrent=pool.submit(()->execution(channel).issue(client,id,request.deepCopy()));
      assertThatThrownBy(()->lost.get(15,TimeUnit.SECONDS)).hasCauseInstanceOf(java.io.EOFException.class);
      var committed=executionDocument("pair");
      assertThat(RowIngestionDecision.wire(concurrent.get(15,TimeUnit.SECONDS))).isEqualTo(RowIngestionDecision.wire(committed));
    } finally { racing.set(false); }
    var pair=execution(channel).issue(client,id,request);
    assertThat(RowIngestionDecision.wire(pair)).isEqualTo(RowIngestionDecision.wire(executionDocument("pair")));
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_assent where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isEqualTo(2);
    var owner=new CsvExecutionAccess(db,grants,Optional.of(channel));
    var udp=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"worker-u","acr","issuer","audience",
        Set.of(CsvExecutionAccess.RUN));
    java.util.function.Function<String,ObjectNode> resolve=op->transactions.execute(status->
        owner.run(udp,JSON.createObjectNode().put("sourceId",id).put("ingestionRunId",lot.get("ingestionRunId").asText())
            .put("operation",op)));
    if(rotated) {
      renewRoutes(channel,3);
      assertThatThrownBy(()->resolve.apply("RAW")).isInstanceOf(SecurityException.class);
      followRoutes(channel,3);
    }
    assertThat(resolve.apply("RAW").get("grantHash").asText()).isEqualTo(hash(pair.get("grant")));
    // A reader without permission at this instant stops every step, although its decisions are still recorded.
    doThrow(new SecurityException()).when(grants).csvRoleRead(eq(tenant),eq(id),anyString(),eq(MappingReader.UDP));
    assertThatThrownBy(()->resolve.apply("RAW")).isInstanceOf(SecurityException.class);
    healthy(channel);
    if(rotated) followRoutes(channel,0);
    assertThat(owner.file(ingestion(RowCsvGrant.CONTENT),"object://staging/"+asset)).isEqualTo(pin.get("fileHash").asText());
    var digest=hash(lot.get("scope")).substring(7);
    var decision=ingestion("ouf.onboarding.ingestion-decision.read");
    // A21: unavailable UDP cannot become a negative vote, or force another grant.
    unavailable.set(true);
    assertThatThrownBy(()->worker.answer(decision,id,digest,"ONBOARDING")).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.status().value()).isEqualTo(503));
    unavailable.set(false);
    assertThat(execution(channel).answer(decision,id,digest,"ONBOARDING").orElseThrow().get("allowed").booleanValue()).isTrue();
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("Attendo la ricevuta");
    owner.transactions=transactions;
    var blocked="BLOCKED".equals(order);
    var prepared=JSON.createArrayNode();
    for(int i=0;i<(blocked?1:2);i++) {
      var item=prepared.addObject().put("handoffId","handoff-"+i).put("lineageId",UUID.randomUUID().toString())
          .put("payloadHash",hash(JSON.createArrayNode().add(lot).add(i))).put("sourceObjectId","row-"+i)
          .put("typeCode",lot.at("/scope/typeCode").asText());
      RowSchema.OUTCOME.part("manifestItem",item);
    }
    var outcome=JSON.createObjectNode().put("contract",RowV2.LOT).put("status",blocked?"BLOCKED":"COMPLETE")
        .put("rows",2).put("represented",2).put("duplicateRows",0)
        .put("handoffCount",prepared.size()).put("handoffsHash",hash(prepared));
    outcome.set("lot",lot);
    for(String k:List.of("excluded","blocks","anomalies","reviews","results","measures")) outcome.putArray(k);
    if(blocked) outcome.withArray("blocks").addObject().put("code","QUALITY_FAILED").put("evidenceRef","fixture");
    else for(var field:source.at("/projection/header")) {
      var measure=outcome.withArray("measures").addObject().put("field",field.asText())
          .put("observations",2).put("missing",0).put("distinct",1);
      measure.putArray("distribution").addObject().put("bucketHash",hash(field)).put("count",2);
      measure.putObject("coverage").put("matched",1).put("matchedRows",2).put("ambiguous",0)
          .put("unmatched",0).put("unmatchedRows",0).put("ambiguousRows",0);
    }
    if ("ANOMALIES".equals(order)) outcome.withArray("anomalies").addObject()
        .put("field",source.at("/projection/header/1").asText()).put("code","FORMAT").put("count",1).put("evidenceRef","private");
    outcome.put("outcomeHash",hash(outcome));
    var exchange=new RowExchange(db,grants,new RuntimePublicationEnvelope(JSON,tenant,2097152),"worker-i","worker-u");
    org.springframework.test.util.ReflectionTestUtils.setField(exchange,"csv",worker);
    org.springframework.test.util.ReflectionTestUtils.setField(exchange,"access",owner);
    if("STOPPED".equals(order)) {
      refused.set(true);
      aStoppedLotReachesThePerson(worker,owner,digest,exchange,outcome);
      return;
    }
    owner.notice(decision,digest,"{\"lotId\":\"l\",\"nextAttemptAt\":\"2030-01-01T00:15:00Z\",\"reason\":\"TOKEN\",\"since\":\"2026-01-01T00:00:00Z\",\"state\":\"WAITING\"}");
    for(String unusable:new String[]{null,"","[]","{\"state\":\"OTHER\"}","{\"state\":\"WAITING\"}","x".repeat(2000)})
      owner.notice(decision,digest,unusable);
    var lotWaiting=csv.read(user,id,scope.practiceRef());
    assertThat(lotWaiting).containsEntry("state","AUTHORIZED");
    assertThat((String)lotWaiting.get("message")).contains("permesso","In attesa dal 01/01 alle 01:00","01/01 alle 01:15");
    assertThat(RowSchema.next((Map<?,?>)lotWaiting.get("next")).get("userMessage")).isEqualTo(lotWaiting.get("message"));
    owner.notice(decision,digest,"{\"nextAttemptAt\":\"2030-01-01T00:15:00Z\",\"reason\":\"CSV_APPROVAL_MISMATCH\",\"since\":\"2026-01-01T00:00:00Z\",\"state\":\"WAITING\"}");
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("Il collegamento tra i servizi non funziona correttamente.","01/01 alle 01:15");
    owner.notice(decision,digest,"{\"state\":\"CLOSED\",\"reason\":\"INVALID\",\"since\":\"2026-01-01T00:00:00Z\"}");
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("si è fermato");
    phase("EXECUTING"); // Only told: nothing is closed or authorized by it.
    owner.notice(decision,digest,"{\"state\":\"RUNNING\"}");
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("Attendo la ricevuta");
    if("REPLACED".equals(order)) {
      assertThat(transactions.<String>execute(status->owner.decision(decision,"ONBOARDING",digest))).isEqualTo(id);
      approveAgain("SAME");
      phaseOf(other(),"PUBLISHED");
      for(int n=0;n<2;n++) {
        for(String role:List.of("ONBOARDING","AUTHORIZATION")) {
          var asks=ingestion("ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read");
          assertThat(transactions.<String>execute(status->owner.decision(asks,role,digest))).isEqualTo(id);
          assertThat(worker.answer(asks,id,digest,role).orElseThrow().get("allowed").booleanValue()).isFalse();
        }
        worker.resume();
      }
      assertThat(incident()).isEqualTo("SUPERSEDED");
      for(String op:List.of("RAW","HANDOFF","OUTCOME","PROMOTE"))
        assertThatThrownBy(()->resolve.apply(op)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->worker.issue(client,id,request)).isInstanceOf(SecurityException.class);
      assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("sostituita","più recente");
      // Who may ask is decided by the policy: here the real one, not the stub used above.
      permissions=new Permissions();
      var next=new Permissions("second-i","second-u");
      for(var each:List.of(permissions,next)) {
        String served=each==next?"second-i":"worker-i";
        each.activate(each==next?2:1,each.members);
        var real=new CsvExecutionAccess(db,each.registry,Optional.of(channel));
        for(String role:List.of("ONBOARDING","AUTHORIZATION")) for(String who:List.of("worker-i","worker-u","second-i","second-u")) {
          var asks=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,who,"acr","issuer","audience",
              Set.of("ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read"));
          java.util.function.Supplier<String> answer=()->transactions.execute(status->real.decision(asks,role,digest));
          if(who.equals(served)) assertThat(answer.get()).isEqualTo(id);
          else assertThatThrownBy(answer::get).as(who).isInstanceOf(SecurityException.class);
        }
      }
      return;
    }
    var receivedByUdp=new LinkedHashMap<String,JsonNode>();
    Runnable deliverPrefix=()->{
      for(var item:prepared) {
        var proof=resolve.apply("HANDOFF");
        assertThat(proof.get("lotId")).isEqualTo(lot.get("lotId"));
        assertThat(proof.get("ingestionRunId")).isEqualTo(lot.get("ingestionRunId"));
        receivedByUdp.putIfAbsent(item.get("handoffId").asText(),item.deepCopy());
      }
      assertThat(receivedByUdp).hasSize(outcome.get("handoffCount").asInt());
      assertThat(hash(JSON.valueToTree(receivedByUdp.values()))).isEqualTo(outcome.get("handoffsHash").asText());
    };
    assertThat(resolve.apply("OUTCOME").get("lotId")).isEqualTo(lot.get("lotId"));
    if(!blocked) deliverPrefix.run();
    Runnable promote=()->{
      for(String k:List.of("sequenceNo","lotId","ingestionRunId")) head.set(k,lot.get(k));
      head.set("outcomeHash",outcome.get("outcomeHash"));
      head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
    };
    if("EARLY".equals(order)) {
      promote.run();
      assertThat(worker.answer(decision,id,digest,"ONBOARDING").orElseThrow().get("allowed").booleanValue()).isTrue();
    }
    // COMPLETE reached UDP with its handoffs. For BLOCKED the valid prefix is still in transit.
    if("REJECT".equals(order)) {
      var invalid=outcome.deepCopy();
      ((ObjectNode)invalid.at("/measures/0")).put("distinct",2);
      invalid.remove("outcomeHash");
      invalid.put("outcomeHash",hash(invalid));
      var proxy=new org.springframework.aop.framework.ProxyFactory(exchange);
      proxy.setProxyTargetClass(true);
      proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
          (org.springframework.transaction.TransactionManager)transactions.getTransactionManager(),
          new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
      var endpoint=(RowExchange)proxy.getProxy();
      assertThatThrownBy(()->endpoint.receive(ingestion(RowExchange.WRITE),invalid))
          .isInstanceOf(RowExchange.RejectedOutcome.class).hasMessage("OUTCOME_COVERAGE");
      assertThat(db.sql("select incident,receipt_id from ouf_onboarding.csv_execution where practice_id=:p")
          .param("p",scope.practiceRef()).query().singleRow())
          .containsEntry("incident","OUTCOME_COVERAGE").containsEntry("receipt_id",null);
      var card=csv.read(user,id,scope.practiceRef());
      assertThat(card).containsEntry("state","HELD");
      var next=JSON.valueToTree(card.get("next"));
      assertThat(next.path("action").asText()).isEqualTo("BLOCKED");
      assertThat(next.path("reasonCode").asText()).isEqualTo("CSV_OUTCOME_COVERAGE");
      assertThat(next.path("userMessage").asText()).contains("copertura").isEqualTo(card.get("message"));
      var ths=csv.card(user,(UUID)x.get("challenge_id"),scope.practiceRef());
      checkHeldProgress(card,ths.get("progress"));
      return;
    }
    transactions.executeWithoutResult(status->{
      assertThat(exchange.receive(ingestion(RowExchange.WRITE),outcome).duplicate()).isFalse();
      status.setRollbackOnly();
    });
    phase("EXECUTING");
    for(String op:List.of("HANDOFF","OUTCOME"))
      assertThat(resolve.apply(op).get("grantHash").asText()).isEqualTo(hash(pair.get("grant")));
    assertThatThrownBy(()->resolve.apply("PROMOTE")).isInstanceOfSatisfying(DomainFailure.class,e->{
      assertThat(e.status().value()).isEqualTo(503);
      assertThat(e.properties()).containsKey("retryAfter");
    });
    assertThat(execution(channel).answer(decision,id,digest,"ONBOARDING").orElseThrow().get("allowed").booleanValue()).isTrue();
    var receipt=receiveWhileResolving(exchange,outcome,()->{
      if(blocked) resolve.apply("OUTCOME");
      else RowControlGateway.lockDispatch(db,csv,new RowControlGateway.Key(tenant,id,"ONBOARDING","UDP","HEAD"),
          hash(pin),RowCsvGrant.headQuery(lot),null);
    });
    assertThat(receipt.duplicate()).isFalse();
    phase(blocked?"BLOCKED":"PROMOTING");
    if("COMPLETE".equals(order)) {
      var now=java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
      owner.notice(decision,digest,canonical(JSON.createObjectNode().put("state","WAITING").put("reason","ACCESS")
          .put("since",now.minusSeconds(720).toString()).put("nextAttemptAt",now.plusSeconds(120).toString())));
      var progress=csv.read(user,id,scope.practiceRef());
      assertThat(progress).containsEntry("state","OUTCOME_READY").containsEntry("outcomeReceiptRef",receipt.receiptRef());
      assertThat((String)progress.get("message")).contains("permesso","amministratore");
      owner.notice(decision,digest,"{\"state\":\"RUNNING\"}");
      assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("Elaborazione conclusa");
    }
    deliverPrefix.run();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state",blocked?"BLOCKED":"OUTCOME_READY");
    assertThatThrownBy(()->owner.file(ingestion(RowCsvGrant.CONTENT),"object://staging/"+asset)).isInstanceOf(SecurityException.class);
    // UDP may still have to write its original again. After the promotion, or a refusal, no more.
    if(blocked) assertThatThrownBy(()->resolve.apply("RAW")).isInstanceOf(SecurityException.class);
    else assertThat(resolve.apply("RAW").get("lotId")).isEqualTo(lot.get("lotId"));
    for(String op:List.of("HANDOFF","OUTCOME"))
      assertThat(resolve.apply(op).get("grantHash").asText()).isEqualTo(hash(pair.get("grant")));
    if(blocked) assertThatThrownBy(()->resolve.apply("PROMOTE")).isInstanceOf(SecurityException.class);
    else assertThat(resolve.apply("PROMOTE").get("lotId")).isEqualTo(lot.get("lotId"));
    assertThat(RowIngestionDecision.wire(execution(channel).issue(client,id,request)))
        .isEqualTo(RowIngestionDecision.wire(pair));
    var other=request.deepCopy();
    ((ObjectNode)other.get("lot")).put("lotId",UUID.randomUUID().toString());
    other.put("commandHash",hash(RowPeriodicGrant.command(other.get("lot"))));
    assertThatThrownBy(()->worker.issue(client,id,other)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.status().value()).isEqualTo(409));
    var replay=transactions.execute(status->exchange.receive(ingestion(RowExchange.WRITE),outcome));
    assertThat(replay.duplicate()).isTrue();
    assertThat(replay.receiptRef()).isEqualTo(receipt.receiptRef());
    if(!blocked) {
      unavailable.set(true);
      execution(channel).resume();
      advanceRetry("PROMOTING");
      // Only the owner's confirmation of the promotion brings the next check forward.
      java.util.function.Supplier<Boolean> soon=()->db.sql("""
          select failures=0 and next_at<=clock_timestamp()+interval '6 seconds'
          from ouf_onboarding.csv_execution where practice_id=:p
          """).param("p",scope.practiceRef()).query(Boolean.class).single();
      db.sql("update ouf_onboarding.csv_execution set failures=4,next_at=clock_timestamp()+interval '900 seconds' where practice_id=:p")
          .param("p",scope.practiceRef()).update();
      resolve.apply("HANDOFF");
      assertThat(soon.get()).isFalse();
      // The person waits for rows, not for a broken service, and learns the result within a minute.
      var waiting=csv.read(user,id,scope.practiceRef());
      Map<?,?> poll=(Map<?,?>)RowSchema.next(waiting.get("next"));
      assertThat((String)waiting.get("message")).startsWith("Elaborazione conclusa.");
      assertThat(poll.get("userMessage")).isEqualTo(waiting.get("message"));
      assertThat(((Number)poll.get("pollAfterSeconds")).longValue()).isEqualTo(60);
      resolve.apply("PROMOTE");
      assertThat(soon.get()).isTrue();
      advanceRetry("PROMOTING");
      unavailable.set(false);
      if("OUTAGE".equals(order)) {
        this.udp=new Udp();
        travel(java.time.Duration.ofHours(25));
        var expired=java.time.Instant.now().minusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        var oldPair=pair.deepCopy();
        ((ObjectNode)oldPair.get("grant")).put("expiresAt",expired);
        for(String role:List.of("ONBOARDING","AUTHORIZATION")) {
          var original=(ObjectNode)oldPair.at("/grant/events/"+role+"/0");
          original.put("effectiveAt",java.time.Instant.parse(original.get("effectiveAt").asText()).minusSeconds(90000).toString());
        }
        transactions.executeWithoutResult(status->{
          // Shift the immutable fixture by the same interval as travel().
          db.sql("set local session_replication_role=replica").update();
          db.sql("""
              update ouf_onboarding.csv_execution set facts=:facts,pair=:pair where practice_id=:p
              """).param("facts",canonical(facts.deepCopy().put("expiresAt",expired))).param("pair",canonical(oldPair))
              .param("p",scope.practiceRef()).update();
        });
        assertThatThrownBy(()->worker.issue(client,id,request)).isInstanceOfSatisfying(DomainFailure.class,
            e->assertThat(e.code()).isEqualTo("CSV_PENDING"));
        var route=this.channel.csvProfile(tenant,id);
        when(channel.csvProfile(tenant,id)).thenReturn(route);
        doAnswer(call->this.channel.csvCall(tenant,id,"ONBOARDING",call.getArgument(3),call.getArgument(4),
            call.getArgument(5),call.getArgument(6))).when(channel).csvCall(eq(tenant),eq(id),eq("ONBOARDING"),
                anyString(),org.mockito.ArgumentMatchers.matches("PREFLIGHT|CHECK"),any(),any());
        for(int i=0;i<3;i++) execution(channel).resume();
        var bundleRef=lot.at("/scope/bundleRef").asText();
        readerDecisions(bundleRef,2);
        execution(channel).resume();
        var peer=new RowDelivery.Channel() {
          public String fingerprint(ObjectNode body,String recipient) { return hash(pin); }
          public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
            assertThat(body.path("sequence").asInt()).isEqualTo(2);
            return JSON.createObjectNode().put("eventId",body.path("eventId").asText()).put("bodyHash",hash(body))
                .put("receiptRef","receipt-"+recipient).put("duplicate",lookup);
          }
        };
        transactions.executeWithoutResult(status->{
          db.sql("""
              select d.event_id from ouf_onboarding.row_control_delivery d
              join ouf_onboarding.row_control_event e using(event_id)
              where e.source_id<>:id and d.state in ('READY','PAUSED','SENDING') for update of d
              """).param("id",id).query(UUID.class).list();
          CompletableFuture.runAsync(()->{
            var sender=new RowDelivery(db);
            for(String to:List.of("UDP","INGESTION_RUNTIME"))
              for(int i=0;i<3;i++) assertThat(sender.step(to,peer)).isTrue();
          }).orTimeout(15,TimeUnit.SECONDS).join();
        });
        execution(channel).resume();
        var renewed=executionDocument("pair");
        assertThat(renewed.required("command")).isEqualTo(pair.required("command"));
        assertThat(renewed).isEqualTo(oldPair);
        for(String role:List.of("ONBOARDING","AUTHORIZATION")) {
          var asks=ingestion("ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read");
          var fresh=execution(channel).answer(asks,id,digest,role).orElseThrow();
          assertThat(fresh.size()).isEqualTo(10);
          assertThat(fresh.required("consentExpiresAt").isNull()).isTrue();
          assertThat(fresh.required("grantHash").asText()).isEqualTo(hash(oldPair.required("grant")));
          assertThat(fresh.required("sequence")).isEqualTo(oldPair.at("/grant/events/"+role+"/0/sequence"));
          assertThat(fresh.required("version")).isEqualTo(oldPair.at("/grant/events/"+role+"/0/version"));
        }
        var effect="PROMOTE:"+outcome.required("outcomeHash").asText();
        var proof=recheck(channel,effect);
        assertThat(proof.required("state").asText()).isEqualTo("APPROVED");
        assertThat(proof.required("consentExpiresAt").isNull()).isTrue();
        assertThat(recheck(channel,effect).required("proofRef")).isNotEqualTo(proof.required("proofRef"));
        assertThat(canonical(execution(channel).issue(client,id,request))).isEqualTo(canonical(renewed));
        assertThat(resolve.apply("PROMOTE").get("grantHash").asText()).isEqualTo(hash(renewed.required("grant")));
        assertThat(resolve.apply("RAW").get("grantHash").asText()).isEqualTo(hash(renewed.required("grant")));
        assertThat(db.sql("select count(*) from ouf_onboarding.csv_proof_history where practice_id=:p")
            .param("p",scope.practiceRef()).query(Integer.class).single()).isOne();
        assertThat(db.sql("select count(*) from ouf_onboarding.row_lot_command where bundle_ref=:r and operation='INSTALL'")
            .param("r",bundleRef).query(Integer.class).single()).isOne();
      }
      promote.run();
      if(rotated) renewRoutes(channel,4);
      // UDP has promoted. A day later the result must still be read, without any new permission to write.
      if("LATE".equals(order)) {
        var expired=executionDocument("facts").put("expiresAt",
            java.time.Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
        db.sql("""
            update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '25 hours',attempts=128,facts=:f
            where practice_id=:p
            """).param("f",canonical(expired)).param("p",scope.practiceRef()).update();
      }
      execution(channel).resume();
    }
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state",blocked?"BLOCKED":"VISIBLE");
    if ("ANOMALIES".equals(order)) visibleAnomaliesContinueAfterRestart();
    if (blocked) readings("BLOCKED","APPROVED","READINESS_BLOCKED","NONE");
    else readings("VISIBLE","ACTIVE","PUBLICATION_ACTIVE","NONE");
    if ("COMPLETE".equals(order) || blocked) checkPublishedData(blocked);
    if ("COMPLETE".equals(order)) assertThatThrownBy(()->resolve.apply("RAW")).isInstanceOf(SecurityException.class);
    if(Set.of("LATE","OUTAGE").contains(order)) return;
    if(!blocked) renewByHand(lot.at("/scope/bundleRef").asText());
    for(String role:List.of("ONBOARDING","AUTHORIZATION")) {
      var actor=ingestion("ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read");
      var answer=execution(channel).answer(actor,id,digest,role).orElseThrow();
      assertThat(answer.get("allowed").booleanValue()).isTrue();
      assertThat(answer.get("grantHash").asText()).isEqualTo(hash(pair.get("grant")));
    }
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:id").param("id",id).update();
    clearInvocations(channel);
    assertThatThrownBy(()->worker.issue(client,id,request)).isInstanceOf(SecurityException.class);
    assertThat(worker.answer(decision,id,digest,"ONBOARDING").orElseThrow().get("allowed").booleanValue()).isFalse();
    verify(channel,never()).csvCall(anyString(),anyString(),anyString(),anyString(),anyString(),any(),any());
  }

  /** Ingestion closed the lot and UDP holds it, so its head answers 403 and no decision can be given any more. */
  private void aStoppedLotReachesThePerson(RowCsvExecution worker,CsvExecutionAccess owner,String digest,
                                         RowExchange exchange,ObjectNode outcome) throws Exception {
    var decisions=new RowIngestionDecision(db,"worker-i",Optional.empty(),Optional.empty(),false,false);
    org.springframework.test.util.ReflectionTestUtils.setField(decisions,"csv",worker);
    var proxy=new org.springframework.aop.framework.ProxyFactory(owner);
    proxy.setProxyTargetClass(true);
    proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
        (org.springframework.transaction.TransactionManager)transactions.getTransactionManager(),
        new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
    doThrow(new SecurityException()).when(grants).requireExecution(
        argThat(a->a!=null && "worker-u".equals(a.servicePrincipalId())),eq(id),eq("ouf.onboarding.ingestion-decision.read"));
    var http=new it.comune.trieste.ouf.onboarding.api.LotStateCall((CsvExecutionAccess)proxy.getProxy(),decisions,tenant);
    java.util.function.Function<String,String> closed=reason->"{\"lotId\":\""+UUID.randomUUID()+"\",\"reason\":\""+reason
        +"\",\"since\":\"2026-01-01T00:00:00Z\",\"state\":\"CLOSED\"}";
    java.util.function.Supplier<String> saved=()->db.sql("""
        select coalesce(lot_notice,'') from ouf_onboarding.csv_execution where practice_id=:p
        """).param("p",scope.practiceRef()).query(String.class).single();
    java.util.function.IntConsumer age=hours->db.sql("""
        update ouf_onboarding.csv_execution set started_at=clock_timestamp()-make_interval(hours=>:h) where practice_id=:p
        """).param("h",hours).param("p",scope.practiceRef()).update();

    // Nobody else can tell anything about this lot: another client, another tenant, an unknown lot, a source without permission.
    assertThat(http.ask(tenant,"worker-u",digest,closed.apply("INVALID")).getStatus()).isEqualTo(403);
    assertThat(http.ask("elsewhere","worker-i",digest,closed.apply("INVALID")).getStatus()).isEqualTo(403);
    assertThat(http.ask(tenant,"worker-i","a".repeat(64),closed.apply("INVALID")).getStatus()).isEqualTo(403);
    doThrow(new SecurityException()).when(grants).requireExecution(any(),eq(id),eq("ouf.onboarding.ingestion-decision.read"));
    assertThat(http.ask(tenant,"worker-i",digest,closed.apply("INVALID")).getStatus()).isEqualTo(403);
    doReturn(Optional.empty()).when(grants).requireExecution(any(),eq(id),eq("ouf.onboarding.ingestion-decision.read"));
    assertThat(saved.get()).isEmpty();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","AUTHORIZED");

    // The decision waits as before, and the notice is kept: also after a day, when the decision stops earlier.
    for(int hours:List.of(0,25)) {
      age.accept(hours);
      assertThat(http.ask(tenant,"worker-i",digest,"{\"state\":\"RUNNING\"}").getStatus()).isEqualTo(503);
      assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","AUTHORIZED");
      var reply=http.ask(tenant,"worker-i",digest,closed.apply("INVALID"));
      assertThat(reply.getStatus()).isEqualTo(503);
      assertThat(reply.getHeader("Retry-After")).isNotBlank();
      assertThat(saved.get()).contains("CLOSED","INVALID");
      phase("EXECUTING"); // Only told: nothing is closed or authorized by it.
      var card=readings("HELD","APPROVED","READINESS_BLOCKED","NONE");
      var next=JSON.valueToTree(card.get("next"));
      assertThat(next.path("action").asText()).isEqualTo("BLOCKED");
      assertThat(next.path("reasonCode").asText()).isEqualTo("CSV_LOT_STOPPED");
      assertThat(next.path("userMessage").asText()).isEqualTo(card.get("message"))
          .contains("si è fermato","amministratore").doesNotContain("Attendo","Ricarica il file");
      RowSchema.next(card.get("next"));
      checkHeldProgress(card,csv.card(user,db.sql("select challenge_id from ouf_onboarding.csv_execution where practice_id=:p")
          .param("p",scope.practiceRef()).query(UUID.class).single(),scope.practiceRef()).get("progress"));
    }
    age.accept(0);
    for(String reason:List.of("REVOKED","EXPIRED","DISCARDED")) {
      http.ask(tenant,"worker-i",digest,closed.apply(reason));
      assertThat((String)readings("HELD","APPROVED","READINESS_BLOCKED","NONE").get("message"))
          .contains("si è fermato","nuova approvazione");
    }
    var warning=closed.apply("A_LATER_REASON");
    assertThat(http.ask(tenant,"worker-i",digest,warning).getStatus()).isEqualTo(503);
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("si è fermato","amministratore");
    // The lot can stop before the grant is issued.
    phaseOf(scope.practiceRef(),"INSTALLED");
    readings("HELD","APPROVED","READINESS_BLOCKED","NONE");
    // A receipt recorded later counts more than the notice.
    phaseOf(scope.practiceRef(),"EXECUTING");
    var receipt=transactions.execute(status->exchange.receive(ingestion(RowExchange.WRITE),outcome));
    assertThat(receipt.duplicate()).isFalse();
    phase("PROMOTING");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","OUTCOME_READY")
        .containsEntry("outcomeReceiptRef",receipt.receiptRef());
    // The same warning reported again after that receipt now concerns delivery.
    assertThat(http.ask(tenant,"worker-i",digest,warning).getStatus()).isEqualTo(503);
    var stopped=readings("HELD","APPROVED","READINESS_BLOCKED","NONE");
    assertThat(stopped).containsEntry("outcomeReceiptRef",receipt.receiptRef());
    assertThat((String)stopped.get("message")).contains("La ricevuta è arrivata","consegna si è fermata");
    assertThat(JSON.valueToTree(stopped).at("/next/reasonCode").asText()).isEqualTo("CSV_LOT_STOPPED");
  }

  // A renewal of promoted data leaves the receipts and the answers on the finished run as they were.
  private void renewByHand(String ref) {
    var audit=UUID.randomUUID();
    db.sql("""
        insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,bundle_version,
            tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,decision_code,authentication_context_ref)
        select :e,'read',bundle_id,version,:t,'service','worker-u','ouf.onboarding.configuration.read','READ',true,'ALLOW','test'
        from ouf_authorization.active_policy_bundle where singleton_key
        """).param("e",audit).param("t",tenant).update();
    assertThat(db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,sequence,
          version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision,renewal)
        select case when operation='PUBLISH' then gen_random_uuid() else :e end,tenant_id,source_id,bundle_ref,producer,operation,
          stream,2,version_id,authority_version+1,decision_ref,true,clock_timestamp(),clock_timestamp()+interval '24 hours',
          grant_ref,grant_revision,true
        from ouf_onboarding.row_control_event where bundle_ref=:r and (operation='PUBLISH' or stream=ouf_onboarding.row_read_stream(bundle_ref,'UDP'))
        """).param("e",audit).param("r",ref).update()).isEqualTo(2);
  }

  // T1 owns v. Wait for actual PostgreSQL contention from T2, then require x NOWAIT.
  // An x-before-v inversion fails immediately even if the server picks a deadlock victim later.
  private RowExchange.Receipt receiveWhileResolving(RowExchange exchange,ObjectNode outcome,Runnable read) throws Exception {
    var started=new CompletableFuture<Integer>();
    var done=new CompletableFuture<Void>();
    var receipt=transactions.execute(status->{
      db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
          .query(String.class).single();
      db.sql("select source_id from ouf_onboarding.source where source_id=:id for share")
          .param("id",id).query(String.class).single();
      csv.approved(tenant,scope.practiceRef(),id,true);
      CompletableFuture.runAsync(()->transactions.executeWithoutResult(other->{
        started.complete(db.sql("select pg_backend_pid()").query(Integer.class).single());
        read.run();
      })).whenComplete((unused,error)->{
        if(error==null) done.complete(null); else done.completeExceptionally(error);
      });
      int pid=started.orTimeout(10,TimeUnit.SECONDS).join();
      long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
      while(!db.sql("select pg_backend_pid()=any(pg_blocking_pids(:pid))").param("pid",pid).query(Boolean.class).single()) {
        assertThat(done.isDone()).as("reader must wait for the practice").isFalse();
        assertThat(System.nanoTime()).isLessThan(until);
        java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
      }
      db.sql("select practice_id from ouf_onboarding.csv_execution where practice_id=:p for update nowait")
          .param("p",scope.practiceRef()).query(UUID.class).single();
      return exchange.receive(ingestion(RowExchange.WRITE),outcome);
    });
    done.get(10,TimeUnit.SECONDS);
    return receipt;
  }

  @Tag("beforePin")
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void profileModeSurvivesReplay(boolean v2) {
    var first=v2?files.requestMcpProfile(asset,"first",null):files.requestProfile(asset,"first");
    var replay=v2?files.requestProfile(asset,"again"):files.requestMcpProfile(asset,"again",null);
    assertThat(replay).containsEntry("jobId",first.get("jobId")).doesNotContainKey("csv_v2");
    assertThat(db.sql("select csv_v2 from ouf_onboarding.file_profile_job where asset_id=:id")
        .param("id",asset).query(Boolean.class).single()).isEqualTo(v2);
    // Nobody works this file: left in the shared queue it would be handed to the next class that takes one.
    assertThat(db.sql("delete from ouf_onboarding.file_profile_job where asset_id=:id").param("id",asset).update()).isOne();
  }

  @Tag("beforePin")
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"false,ouf.csv-reader-proofs.v1","true,ouf.csv-reader-proofs.v1",
      "false,ouf.csv-reader-proofs.v2","true,ouf.csv-reader-proofs.v2",
      "false,ouf.csv-reader-proofs.v3","true,ouf.csv-reader-proofs.v3"})
  void typedReviewChecksSnapshotAndProbesWithoutPublishing(boolean codes,String contract) throws Exception {
    when(semantic.codesEnabled()).thenReturn(codes);
    var analysis=UUID.randomUUID();
    var batch=vector.at("/rounds/0/proposal/batchId").asText();
    open.put("readerProofsContract",contract).put("batchId",batch)
        .put("analysisId",analysis.toString()).put("expectedRevision",17);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",true);
    var old=org.springframework.test.util.ReflectionTestUtils.getField(csv,"workloadTenant");
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"workloadTenant",tenant);
    try {
      when(semantic.readerCatalog(eq(tenant),anyBoolean())).thenReturn(release);
      when(semantic.readerReady(anyString(),eq(false),eq("CATALOG_UNAVAILABLE"))).thenReturn(3L);
      var opened=csv.open(user,open,"typed");
      scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),analysis);
      var envelope=csv.source(mcp(),()->user,profile,1);
      source=db.sql("select source_document from ouf_onboarding.csv_practice where practice_id=:p")
          .param("p",scope.practiceRef()).query((r,i)->parse(r.getString(1).getBytes(java.nio.charset.StandardCharsets.UTF_8))).single();
      assertThat(envelope.get("source")).isEqualTo(CodelistChatProjection.source(source));
      var context=JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString()).put("batchId",batch)
          .put("analysisId",analysis.toString()).put("expectedRevision",17);
      if (codes) {
        var vectors=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
        ObjectNode pending=vectors.at("/VERIFY_FINAL/request/body/context").deepCopy();
        pending.put("practiceRef",scope.practiceRef().toString()).put("tenant",tenant).put("analysisId",analysis.toString());
        new CodelistCheckpoint(db,pending,vectors.at("/VERIFY_FINAL/request/body/proposal"),false,"2026-03-01")
            .advance(pending,hash(pending),0,"VERIFYING");
      }
      pin=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,context);
      var discovery=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1);
      assertThat(discovery.required("pin")).isEqualTo(pin);
      assertThat(discovery.required("csvSource")).isEqualTo(envelope);
      assertThatThrownBy(()->csv.pin(mcp(),()->user,profile,1)).hasMessage(RowCsvReaderProofs.BINDING);
      assertThat(envelope.get("readerProofs")).isEqualTo(publicReaders(pin,envelope.get("source")));
      assertThat(pin.path("evidenceHashes").size()).isEqualTo(codes?1:0);
      var compact=csv.pin(mcp(),()->user,profile,1,context);
      assertThat(compact).isEqualTo(discovery.required("csvPin"));
      assertThat(compact.has("pin") || compact.has("csvSource") || compact.has("readerProofs") || compact.has("evidenceHashes")).isFalse();
      assertThat(compact.has("fileHash")).isFalse();
      var evidence=(com.fasterxml.jackson.databind.node.ArrayNode)vector.at("/rounds/0/proposal/basis/evidence");
      ((ObjectNode)evidence.get(0)).set("detail",pin.get("fileHash"));
      evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",contract)
          .set("detail",pin.at("/typedColumns/proofHash"));
      when(semantic.assessCsv(eq(tenant),any(),any())).thenAnswer(call->{
        ObjectNode request=call.getArgument(1);
        call.<Runnable>getArgument(2).run();
        assertThat(request.path("expectedRevision").intValue()).isEqualTo(17);
        assertThat(request.path("batchId").asText()).isEqualTo(batch);
        assertThatThrownBy(()->csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,context.deepCopy().put("expectedRevision",1)))
            .hasMessage(RowCsvReaderProofs.BINDING);
        var key=RowCsvReaderBinding.scope(tenant,scope.practiceRef(),2);
        for (String cap:List.of(RowCsvPractice.PIN,RowCsvPractice.EVIDENCE,RowModelService.ATTEST))
          assertThat(csv.readerEpoch(()->worker(cap),key,cap)).isPositive();
        var before=csv.readerEpoch(()->worker(RowCsvPractice.PIN),key,RowCsvPractice.PIN);
        assertThat(db.sql("select count(*) from ouf_onboarding.csv_page where practice_id=:p")
            .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
        var page=request.deepCopy();
        page.remove("basis");
        page.put("profileHash",hash(source)).put("limit",2).put("offset",0);
        assertThatThrownBy(()->csv.evidence(()->worker(RowCsvPractice.EVIDENCE),scope,2,page.deepCopy().put("expectedRevision",1),0,2))
            .hasMessage(RowCsvReaderProofs.BINDING);
        csv.evidence(()->worker(RowCsvPractice.EVIDENCE),scope,2,page,0,2);
        assertThat(csv.readerEpoch(()->worker(RowCsvPractice.PIN),key,RowCsvPractice.PIN)).isNotEqualTo(before);
        var body=callback(0).put("batchId",batch).put("expectedRevision",1);
        assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,2,body))
            .hasMessage(RowCsvReaderProofs.BINDING);
        body.put("expectedRevision",17);
        var event=csv.attest(()->worker(RowModelService.ATTEST),scope,2,body);
        assertThat(csv.attest(()->worker(RowModelService.ATTEST),scope,2,body).id()).isEqualTo(event.id());
        return JSON.createObjectNode().put("state",event.state()).put("version",3).put("receiptRef",event.id().toString());
      });
      var command=proposal(0).put("expectedRevision",17);
      ((ObjectNode)command.get("basis")).set("source",envelope.get("source"));
      assertThat(csv.propose(()->user,scope,1,command)).containsEntry("state","PASS");
      var saved=db.sql("select reader_revision,reader_scope,proposal_hash from ouf_onboarding.csv_revision where practice_id=:p")
          .param("p",scope.practiceRef()).query().singleRow();
      assertThat(saved).containsEntry("reader_revision",17)
          .containsEntry("reader_scope",RowCsvReaderBinding.scope(tenant,scope.practiceRef(),2));
      assertThat(saved.get("proposal_hash")).isEqualTo(hash(command.get("basis")));
      doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),eq(batch),any(),any(),anyBoolean());
      assertThatThrownBy(()->csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,context)).isInstanceOf(SecurityException.class);
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",false);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"workloadTenant",old);
    }
  }

  @Test @Tag("beforePin") void aPracticeOpenedBeforeTheSecondContractGoesOnAfterIt() throws Exception {
    // The table as the previous release left it.
    db.sql("""
        alter table ouf_onboarding.csv_reader_proofs
          drop constraint csv_reader_proofs_contract_check, drop constraint csv_reader_proofs_full_document_check,
          add constraint csv_reader_proofs_contract_check check (contract='ouf.csv-reader-proofs.v1') not valid,
          add constraint csv_reader_proofs_full_document_check check (octet_length(full_document)<=524288) not valid
        """).update();
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",true);
    // Other tests may have saved proofs of the third contract in this database: only the check of V97 on old rows is skipped.
    var migration=Files.readString(Path.of("src/main/resources/db/migration/V97__csv_reader_proofs_v2.sql"))
        .replace("'ouf.csv-reader-proofs.v2')),","'ouf.csv-reader-proofs.v2')) not valid,")
        +Files.readString(Path.of("src/main/resources/db/migration/V98__csv_reader_proofs_v3.sql"));
    try {
      open.put("readerProofsContract","ouf.csv-reader-proofs.v1").put("batchId","a".repeat(64))
          .put("analysisId",UUID.randomUUID().toString()).put("expectedRevision",17);
      when(semantic.readerCatalog(tenant,false)).thenReturn(release);
      var opened=csv.open(user,open,"before");
      var practice=(UUID)opened.get("onboardingVersionId");
      String saved="select to_jsonb(rp)::text||p.policy_hash from ouf_onboarding.csv_reader_proofs rp "+
          "join ouf_onboarding.csv_practice p using(practice_id) where practice_id=:p";
      var before=db.sql(saved).param("p",practice).query(String.class).single();
      var context=open.deepCopy().put("practiceRef",practice.toString());
      var pin=csv.pin(mcp(),()->user,profile,1,context);
      var envelope=csv.source(mcp(),()->user,profile,1);
      // The digest saved by the previous releases, written here by hand.
      String base=org.springframework.test.util.ReflectionTestUtils.invokeMethod(csv,"policyDigest");
      assertThat(before).endsWith(hash(JSON.createArrayNode().add(base).add("ouf.csv-reader-proofs.v1")));

      db.sql(migration).update();
      assertThat(csv.open(user,open,"after")).isEqualTo(opened);
      assertThat(csv.pin(mcp(),()->user,profile,1,context)).isEqualTo(pin);
      assertThat(csv.source(mcp(),()->user,profile,1)).isEqualTo(envelope);
      assertThat(envelope.at("/readerProofs/contract").asText()).isEqualTo("ouf.csv-reader-proofs.v1");
      assertThat(csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,context).at("/readerProofs/columns/0")).hasSize(7);
      assertThat(envelope.at("/readerProofs/columns/0")).isEqualTo(JSON.createObjectNode().put("ordinal",0).put("reader","IDENTITY"));
      assertThat(db.sql(saved).param("p",practice).query(String.class).single()).isEqualTo(before);
    } finally { org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",false); }
  }

  @Tag("beforePin")
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"ouf.csv-reader-proofs.v2","ouf.csv-reader-proofs.v3"})
  void aPracticeIsPublishedWithTheContractAndTheRuleOfItsOpening(String contract) throws Exception {
    boolean second=contract.endsWith("v2");
    // The table as the previous release left it.
    if (second) db.sql("""
        alter table ouf_onboarding.csv_reader_proofs
          drop constraint csv_reader_proofs_contract_check,
          add constraint csv_reader_proofs_contract_check
            check (contract in ('ouf.csv-reader-proofs.v1','ouf.csv-reader-proofs.v2')) not valid
        """).update();
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",true);
    try {
      var analysis=UUID.randomUUID();
      var batch=vector.at("/rounds/0/proposal/batchId").asText();
      open.put("readerProofsContract",contract).put("batchId",batch)
          .put("analysisId",analysis.toString()).put("expectedRevision",17);
      when(semantic.readerCatalog(eq(tenant),anyBoolean())).thenReturn(release);
      var opened=csv.open(user,open,"typed");
      id=(String)opened.get("sourceId");
      scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),analysis);
      source=ownerSource();
      assertThat(csv.source(mcp(),()->user,profile,1).get("source")).isEqualTo(CodelistChatProjection.source(source));
      var context=JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString()).put("batchId",batch)
          .put("analysisId",analysis.toString()).put("expectedRevision",17);
      pin=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,context);
      var compact=csv.pin(mcp(),()->user,profile,1,context);

      // The next release arrives, and with it another threshold.
      if (second) db.sql(Files.readString(Path.of("src/main/resources/db/migration/V98__csv_reader_proofs_v3.sql"))).update();
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"partialPerMille",950);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"partialValues",10);
      assertThat(csv.open(user,open,"after")).isEqualTo(opened);
      assertThat(csv.pin(mcp(),()->user,profile,1,context)).isEqualTo(compact);
      assertThat(csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,context)).isEqualTo(pin);

      var evidence=(com.fasterxml.jackson.databind.node.ArrayNode)vector.at("/rounds/0/proposal/basis/evidence");
      ((ObjectNode)evidence.get(0)).set("detail",pin.get("fileHash"));
      evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",contract)
          .set("detail",pin.at("/typedColumns/proofHash"));
      when(semantic.assessCsv(eq(tenant),any(),any())).thenAnswer(call->{
        ObjectNode request=call.getArgument(1);
        call.<Runnable>getArgument(2).run();
        var page=request.deepCopy();
        page.remove("basis");
        page.put("profileHash",hash(source)).put("limit",2).put("offset",0);
        csv.evidence(()->worker(RowCsvPractice.EVIDENCE),scope,2,page,0,2);
        var event=csv.attest(()->worker(RowModelService.ATTEST),scope,2,
            callback(0).put("batchId",batch).put("expectedRevision",17));
        return JSON.createObjectNode().put("state",event.state()).put("version",3).put("receiptRef",event.id().toString());
      });
      when(semantic.terms(eq(tenant),any())).thenAnswer(call->selectedTerms());
      var command=proposal(0).put("expectedRevision",17);
      assertThat(csv.propose(()->user,scope,1,command)).containsEntry("state","PASS");

      var channel=mock(RowControlGateway.class);
      healthy(channel);
      when(channel.rehearsalProfile(tenant,id)).thenAnswer(call->channel.csvProfile(tenant,id));
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",execution(channel));
      var prepare=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
          SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),new RowModelBinding(RowV2.CONTRACT,batch,analysis.toString()));
      var challenge=(UUID)csv.prepare(user,prepare,hash(JSON.valueToTree(prepare))).get("challengeId");
      var card=csv.card(user,challenge,scope.practiceRef());
      var proofs=(JsonNode)card.get("readerProofs");
      assertThat(proofs.at("/partialRule/minReadablePerMille").asInt()).isEqualTo(second?0:950);
      assertThat(proofs.at("/partialRule/minValues").asInt()).isEqualTo(second?0:20);
      assertThat(csv.decide(user,challenge,scope.practiceRef(),"confirm",
          new Decision((String)card.get("configuration_hash"),4,null),"test")).containsEntry("state","APPROVED");
      var evidenceOf=RowModel.index(compiled().at("/evidence/model/evidence"),"id");
      assertThat(evidenceOf.get("csv-typed-v1").get("ref").asText()).isEqualTo(contract);
      assertThat(evidenceOf.get("csv-typed-v1").get("detail")).isEqualTo(pin.at("/typedColumns/proofHash"));
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",false);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"partialPerMille",950);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"partialValues",20);
    }
  }

  @Test @Tag("beforePin") void aThresholdOutOfRangeOpensNothing() {
    open.put("readerProofsContract","ouf.csv-reader-proofs.v3").put("batchId","a".repeat(64))
        .put("analysisId",UUID.randomUUID().toString()).put("expectedRevision",17);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",true);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"partialPerMille",899);
    try {
      assertThatThrownBy(()->csv.open(user,open,"wrong")).isInstanceOfSatisfying(DomainFailure.class,e->{
        assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(e.code()).isEqualTo("ROW_COMPATIBILITY");
      });
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",false);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"partialPerMille",950);
    }
  }

  @Test void eachContractHasItsOwnLimit() {
    java.util.function.BiConsumer<String,Integer> insert=(contract,size)->db.sql("""
        insert into ouf_onboarding.csv_reader_proofs(practice_id,contract,full_document,full_hash,transport,proof_hash,initial_revision)
        values(:p,:c,repeat('x',:n),:h,'{}',:h,17)
        """).param("p",scope.practiceRef()).param("c",contract).param("n",size).param("h",hash(JSON.createObjectNode())).update();
    var refused=new LinkedHashMap<String,Integer>();
    refused.put("ouf.csv-reader-proofs.v1",524289);
    refused.put("ouf.csv-reader-proofs.v2",1048577);
    refused.put("ouf.csv-reader-proofs.v3",1048577);
    refused.put("ouf.csv-reader-proofs.unknown",2);
    refused.forEach((contract,size)->assertThatThrownBy(()->insert.accept(contract,size)).as(contract)
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class));
    insert.accept("ouf.csv-reader-proofs.v3",1048576);
  }

  @Tag("beforePin")
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"ouf.csv-reader-proofs.v1","ouf.csv-reader-proofs.v2","ouf.csv-reader-proofs.v3"})
  void typedOpeningSurvivesCatalogFailureWithoutRescanning(String contract) {
    open.put("readerProofsContract",contract).put("batchId","a".repeat(64))
        .put("analysisId",UUID.randomUUID().toString()).put("expectedRevision",17);
    assertThatThrownBy(()->csv.open(user,open,"off")).hasMessage("CSV_TYPED_NOT_NEGOTIATED");
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",true);
    try {
      assertThatThrownBy(()->csv.open(user,open.deepCopy().put("readerProofsContract","ouf.csv-reader-proofs.unknown"),"unknown"))
          .hasMessage("CSV_TYPED_NOT_NEGOTIATED");
      doThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null)).doReturn(release).when(semantic).readerCatalog(tenant,false);
      assertThatThrownBy(()->csv.open(user,open,"first")).isInstanceOf(SourceApiFetchPort.Failure.class);
      var stored=db.sql("""
          select transport from ouf_onboarding.csv_reader_proofs join ouf_onboarding.csv_practice using(practice_id)
          where asset_id=:a
          """).param("a",asset).query(String.class).single();
      var opened=csv.open(user,open,"restart");
      verify(store,times(1)).get("object://staging/"+asset);
      var context=open.deepCopy().put("practiceRef",opened.get("onboardingVersionId").toString());
      var compact=csv.pin(mcp(),()->user,profile,1,context);
      var savedPin=db.sql("select document,reader_pin_hash from ouf_onboarding.csv_pin where practice_id=:p and version=1")
          .param("p",opened.get("onboardingVersionId")).query().singleRow();
      assertThat(savedPin.get("reader_pin_hash")).isEqualTo(hash(parse(savedPin.get("document").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))));
      var technical=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,context);
      var envelope=csv.source(mcp(),()->user,profile,1);
      assertThat(compact.has("readerProofs")).isFalse();
      assertThat(envelope.size()).isEqualTo(3);
      for (var version:List.of(envelope.get("contract"),envelope.at("/readerProofs/contract"),compact.at("/typedColumns/contract")))
        assertThat(version.asText()).isEqualTo(contract);
      assertThat(technical.at("/readerProofs/columns/0").has("DATE_DMY_V1")).isEqualTo(!contract.endsWith("v1"));
      assertThat(envelope.get("readerProofs")).isEqualTo(publicReaders(technical,envelope.get("source")));
      assertThat(canonical(technical.get("readerProofs"))).isEqualTo(stored);
      assertThat(stored).doesNotContain("\"min\"","\"max\"");
      assertThat(hash(envelope.get("readerProofs"))).isEqualTo(compact.at("/typedColumns/proofHash").asText());
      assertThat(hash(envelope.get("source"))).isEqualTo(opened.get("profileHash"));
      assertThatThrownBy(()->db.sql("update ouf_onboarding.csv_reader_proofs set transport='{}' where practice_id=:p")
          .param("p",opened.get("onboardingVersionId")).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
    } finally { org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",false); }
    assertThatThrownBy(()->csv.source(mcp(),()->user,profile,1)).hasMessage("CSV_TYPED_NOT_NEGOTIATED");
  }

  // Only the immutable presence of the proof matters to the two queues.
  private void markReaderPractice() {
    db.sql("""
        insert into ouf_onboarding.csv_reader_proofs(practice_id,contract,full_document,full_hash,transport,proof_hash,initial_revision)
        values(:p,:c,'{}',:h,'{}',:h,17)
        """).param("p",scope.practiceRef()).param("c",RowCsvReaderProofs.V1).param("h",hash(JSON.createObjectNode())).update();
  }

  @Test void predecessorCannotDuplicateTheReaderBudget() {
    markReaderPractice();
    var p=scope.practiceRef();
    var work=recovery.enqueue(tenant,p,1);
    String legacy="""
        insert into ouf_onboarding.api_fetch_recovery(tenant_id,binding_ref,resource_key,deadline,retry_at)
        values(:t,'csv-assessment-v1',:r,clock_timestamp()+interval '24 hours',clock_timestamp())
        on conflict do nothing
        """;
    assertThat(db.sql(legacy).param("t",tenant).param("r",p+":1").update()).isZero();
    assertThat(db.sql("select * from ouf_onboarding.api_fetch_recovery where tenant_id=:t and resource_key=:r")
        .param("t",tenant).param("r",p+":1").query().singleRow())
        .containsEntry("incident_id",work.lease().id()).containsEntry("attempts",1).containsEntry("fence",work.lease().fence());
    recovery.received(tenant,p,1);
    // A predecessor may already have selected the revision before the receipt committed.
    assertThat(db.sql(legacy).param("t",tenant).param("r",p+":1").update()).isZero();
  }

  @Test void predecessorSkipsReaderAndClaimsLegacyOnNextPoll() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    approveAgain("SAME");
    markReaderPractice();
    var legacy=other();
    db.sql("""
        update ouf_onboarding.csv_execution set next_at=clock_timestamp()-
          case when practice_id=:p then interval '2 hours' else interval '1 hour' end
        where practice_id in (:p,:l)
        """).param("p",scope.practiceRef()).param("l",legacy).update();
    String poll="""
        with pending as (
          select x.practice_id from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
          where p.tenant_id=:t and incident is null and phase='APPROVED' and next_at<=clock_timestamp()
            and (lease_until is null or lease_until<=clock_timestamp())
          order by next_at,x.practice_id limit 1 for update of x skip locked
        )
        update ouf_onboarding.csv_execution x set fence=gen_random_uuid(),attempts=least(128,attempts+1),
          lease_until=clock_timestamp()+interval '90 seconds'
        from pending k where k.practice_id=x.practice_id returning x.practice_id
        """;
    assertThat(db.sql(poll).param("t",tenant).query(UUID.class).optional()).isEmpty();
    assertThat(db.sql(poll).param("t",tenant).query(UUID.class).single()).isEqualTo(legacy);
    assertThat(db.sql("""
        select next_at>clock_timestamp() and attempts=0 and fence is null and lease_until is null
        from ouf_onboarding.csv_execution where practice_id=:p
        """).param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
    dueNow();
    assertThat(db.sql("""
        update ouf_onboarding.csv_execution set reader_claim=gen_random_uuid(),fence=gen_random_uuid(),
          lease_until=clock_timestamp()+interval '90 seconds' where practice_id=:p
        """).param("p",scope.practiceRef()).update()).isOne();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void aLimitWithAnHourIsKeptAcrossRestartsAndNeedsNoPerson(boolean catalog) {
    markReaderPractice();
    var work=recovery.enqueue(tenant,scope.practiceRef(),1);
    var id=work.lease().id();
    if (!catalog) recovery.beforeDispatch(work.lease());
    recovery.settle(work,java.time.Duration.ofHours(48),"SOURCE_RATE_LIMITED",false);
    var restarted=new SourceApiRecovery(db,transactions,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(restarted,"typedEnabled",true);
    var actor=new PrincipalContext("operator",tenant,PrincipalContext.ActorType.HUMAN,null,
        "acr","issuer","audience",Set.of("ouf.onboarding.quarantine.release"));
    var decision=new SourceApiRecovery.Budget(1,UUID.randomUUID(),"Capacity checked",2,600);
    assertThatThrownBy(()->restarted.renew(actor,id,decision)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.code()).isEqualTo("ONB_API_AUTHORIZATION_DENIED"));
    assertThat(db.sql("select last_code='SOURCE_RATE_LIMITED' and retry_at>clock_timestamp()+interval '47 hours' "+
        "from ouf_onboarding.api_fetch_recovery where incident_id=:i").param("i",id).query(Boolean.class).single()).isTrue();
    assertThat(restarted.nextAssessment(tenant)).isNull();
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where incident_id=:i").param("i",id).update();
    var next=restarted.nextAssessment(tenant);
    // A long wait is still the same work: no new budget is opened, by anyone.
    assertThat(next.lease().generation()).isEqualTo(1);
    assertThat(next.lease().id()).isEqualTo(id);
    restarted.received(tenant,scope.practiceRef(),1);
  }

  @Tag("beforePin")
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void aTypedVerificationOutlastsPassingFaultsAndRestarts(boolean catalog) throws Exception {
    var opened=typedPractice();
    var before=org.springframework.test.util.ReflectionTestUtils.getField(csv,"recovery");
    var restarted=new SourceApiRecovery(db,transactions,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(restarted,"typedEnabled",true);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",restarted);
    var faults=new ArrayDeque<RuntimeException>(List.of(new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",null),
        new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null),new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null),
        new SecurityException(),SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",false)));
    try {
      String row=" from ouf_onboarding.api_fetch_recovery where tenant_id=:t and binding_ref='csv-reader-assessment-v1'";
      String due="update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t";
      if (catalog) doThrow(faults.peek()).when(semantic).readerCatalog(tenant,true);
      else doThrow(faults.peek()).when(semantic).assessCsv(eq(tenant),any(),any());
      assertThat(csv.propose(()->user,scope,1,proposal(0).put("expectedRevision",17))).containsEntry("state","VERIFYING");
      for (faults.remove();!faults.isEmpty();faults.remove()) {
        if (catalog) doThrow(faults.peek()).when(semantic).readerCatalog(tenant,true);
        else doThrow(faults.peek()).when(semantic).assessCsv(eq(tenant),any(),any());
        db.sql(due).param("t",tenant).update();
        csv.resumeOne(tenant);
        assertThat(db.sql("select not paused and fence is null and retry_at>clock_timestamp()"+row).param("t",tenant)
            .query(Boolean.class).single()).as(faults.peek().toString()).isTrue();
        assertThat(csv.read(user,opened,scope.practiceRef())).containsEntry("state","VERIFYING");
      }
      // The previous version stopped here. The row it left must resume without a person.
      db.sql("update ouf_onboarding.api_fetch_recovery set paused=true,last_code='SOURCE_RESPONSE_INVALID' where tenant_id=:t")
          .param("t",tenant).update();
      doReturn(release).when(semantic).readerCatalog(tenant,true);
      doReturn(null).when(semantic).assessCsv(eq(tenant),any(),any());
      int sent=(int)calls(semantic,"assessCsv");
      csv.resumeOne(tenant);
      assertThat(calls(semantic,"assessCsv")).as("Retry before its time").isEqualTo(sent);
      db.sql(due).param("t",tenant).update();
      csv.resumeOne(tenant);
      assertThat(calls(semantic,"assessCsv")).isEqualTo(sent+1);
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"recovery",before);
      org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",false);
    }
  }

  /** A practice opened with typed columns. Returns its source. */
  private ObjectNode publicReaders(ObjectNode technical,JsonNode schema) {
    return CodelistChatProjection.readers(technical.required("readerProofs")).put("profileHash",hash(schema))
        .put("columnCount",schema.at("/projection/header").size());
  }

  private String typedPractice() throws Exception {
    var analysis=UUID.randomUUID();
    open.put("readerProofsContract",RowCsvReaderProofs.V3).put("analysisId",analysis.toString()).put("expectedRevision",17)
        .put("batchId",vector.at("/rounds/0/proposal/batchId").asText());
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"readerProofs",true);
    doReturn(release).when(semantic).readerCatalog(eq(tenant),anyBoolean());
    var opened=csv.open(user,open,"typed");
    scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),analysis);
    source=ownerSource();
    assertThat(csv.source(mcp(),()->user,profile,1).get("source")).isEqualTo(CodelistChatProjection.source(source));
    pin=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1,JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString())
        .put("batchId",open.get("batchId").asText()).put("analysisId",analysis.toString()).put("expectedRevision",17));
    var evidence=(com.fasterxml.jackson.databind.node.ArrayNode)vector.at("/rounds/0/proposal/basis/evidence");
    ((ObjectNode)evidence.get(0)).set("detail",pin.get("fileHash"));
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",RowCsvReaderProofs.V3)
        .set("detail",pin.at("/typedColumns/proofHash"));
    return (String)opened.get("sourceId");
  }

  @Test void interruptedReaderResumesAfterAnExpiredLease() {
    markReaderPractice();
    var first=recovery.enqueue(tenant,scope.practiceRef(),1);
    var id=first.lease().id();
    String match=" where incident_id=:i";
    db.sql("""
        update ouf_onboarding.api_fetch_recovery set started_at=started_at-interval '48 hours',
          deadline=deadline-interval '48 hours',retry_at=retry_at-interval '48 hours'
        """+match).param("i",id).update();
    var restarted=new SourceApiRecovery(db,transactions,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(restarted,"typedEnabled",true);
    var next=restarted.nextAssessment(tenant);
    assertThat(next.lease().id()).isEqualTo(id);
    assertThat(next.lease().generation()).isOne();
    assertThat(db.sql("select attempts from ouf_onboarding.api_fetch_recovery"+match)
        .param("i",id).query(Integer.class).single()).isEqualTo(2);
    restarted.settle(first,false);
    restarted.beforeDispatch(next.lease());
    restarted.received(tenant,scope.practiceRef(),1);
  }

  @Test @Tag("beforePin") void notificationDuringFirstPin() throws Exception {
    var read=new CountDownLatch(1);
    var proceed=new CountDownLatch(1);
    var next=new RowSemantic.Release(release.catalog(),JSON.getNodeFactory().textNode("next"));
    doAnswer(call->{
      read.countDown();
      assertThat(proceed.await(15,TimeUnit.SECONDS)).isTrue();
      return release;
    }).doReturn(next).when(semantic).catalog(tenant);
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var opening=pool.submit(()->csv.open(user,open,"first"));
      try {
        assertThat(read.await(15,TimeUnit.SECONDS)).isTrue();
        csv.invalidate(worker(RowModelService.INVALIDATE),next);
      } finally { proceed.countDown(); }
      assertThatThrownBy(opening::get).hasCauseInstanceOf(DomainFailure.class);
    }
    var opened=csv.open(user,open,"same");
    var current=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).required("pin");
    assertThat(current.path("generation")).isEqualTo(next.generation());
    assertThat(current.path("version").asInt()).isOne();
    assertThat(csv.open(user,open,"again")).isEqualTo(opened);
  }

  @Test void changedOwnerInvalidatesThePinAndTheDraftCannotBeFrozen() {
    assertThatThrownBy(()->db.sql("""
        update ouf_onboarding.onboarding_version set state='IN_REVIEW',frozen_at=clock_timestamp(),configuration_hash=:hash
        where onboarding_version_id=:id
        """).param("hash",hash(source)).param("id",scope.practiceRef()).update())
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    db.sql("update ouf_onboarding.source set owner_ref='other' where source_id=:id").param("id",id).update();
    assertThatThrownBy(()->csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1)).isInstanceOf(DomainFailure.class);
  }

  @Test void unrelatedPublicationKeepsTheExactReviewAndAChangedTermMakesItStale() {
    var review=openReviewForTermChecks();
    var challenge=(UUID)review.get("challengeId");
    var original=csv.card(user,challenge,scope.practiceRef());
    var newer=release.catalog().<ObjectNode>deepCopy().put("publicationSetId",UUID.randomUUID().toString());
    var published=new RowSemantic.Release(newer,JSON.getNodeFactory().textNode("new-generation"));
    var changed=new java.util.concurrent.atomic.AtomicBoolean();
    when(semantic.terms(eq(tenant),argThat(request->newer.equals(request.get("catalog"))))).thenAnswer(call->{
      var config=(JsonNode)original.get("configuration");
      var response=JSON.createObjectNode();
      response.setAll(Map.of("catalog",newer,"generation",published.generation()));
      var terms=response.putArray("terms");
      for (var term:config.path("semanticReferenceBindings"))
        terms.add(term.<ObjectNode>deepCopy().put("publicationSetId",newer.path("publicationSetId").asText()));
      if (changed.get()) ((ObjectNode)terms.get(0)).put("revisionId",UUID.randomUUID().toString());
      return response;
    });
    when(semantic.catalog(tenant)).thenReturn(published);
    var notifier=worker(RowModelService.INVALIDATE);
    csv.invalidate(notifier,published);
    assertThat(csv.card(user,challenge,scope.practiceRef())).isEqualTo(original);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("challengeId",challenge);
    changed.set(true);
    csv.invalidate(notifier,published);
    assertThatThrownBy(()->csv.card(user,challenge,scope.practiceRef())).isInstanceOfSatisfying(DomainFailure.class,
        failure->assertThat(failure.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
  }

  // A draft whose rules no longer exist, before the others in the order of the notice.
  private void unreadablePractice() {
    var practice=new UUID(new Random().nextInt(Integer.MAX_VALUE),UUID.randomUUID().getLeastSignificantBits());
    var file=UUID.randomUUID();
    var table=UUID.randomUUID();
    String old=UUID.randomUUID().toString();
    copy("managed_file_asset","asset_id",asset,Map.of("asset_id",file,"staging_ref","object://staging/"+file));
    copy("file_profile","profile_id",profile,Map.of("profile_id",table,"asset_id",file));
    db.sql("""
        insert into ouf_onboarding.source select (jsonb_populate_record(t,jsonb_build_object('source_id',cast(:n as text),'name',cast(:n as text)))).*
        from ouf_onboarding.source t where source_id=:s
        """).param("n",old).param("s",id).update();
    copy("onboarding_version","onboarding_version_id",scope.practiceRef(),Map.of("onboarding_version_id",practice,"source_id",old));
    copy("csv_practice","practice_id",scope.practiceRef(),Map.of("practice_id",practice,"source_id",old,"asset_id",file,
        "profile_id",table,"command_key",UUID.randomUUID(),"policy_hash",hash(JSON.createObjectNode().put("rules","before"))));
  }

  @Test void anUnreadablePracticeDoesNotStopTheNoticeToTheOthers() {
    var review=openReviewForTermChecks();
    var challenge=(UUID)review.get("challengeId");
    unreadablePractice();
    var newer=release.catalog().<ObjectNode>deepCopy().put("publicationSetId",UUID.randomUUID().toString());
    var published=new RowSemantic.Release(newer,JSON.getNodeFactory().textNode("new-generation"));
    var terms=selectedTerms();
    terms.setAll(Map.of("catalog",newer,"generation",published.generation()));
    terms.path("terms").forEach(term->((ObjectNode)term).put("publicationSetId",newer.path("publicationSetId").asText()));
    ((ObjectNode)terms.at("/terms/0")).put("revisionId",UUID.randomUUID().toString());
    doReturn(terms).when(semantic).terms(eq(tenant),any());
    doReturn(published).when(semantic).catalog(tenant);
    csv.invalidate(worker(RowModelService.INVALIDATE),published);
    assertThat(db.sql("select status from ouf_onboarding.approval_challenge where challenge_id=:c").param("c",challenge)
        .query(String.class).single()).isEqualTo("INVALIDATED");
  }

  @Test void aTermChangedDuringRehearsalPreventsConfirmationBeforeAnyNotification() {
    var review=openReviewForTermChecks();
    var challenge=(UUID)review.get("challengeId");
    var rehearsal=spy((RowCsvExecution)org.springframework.test.util.ReflectionTestUtils.getField(csv,"execution"));
    doAnswer(call->{
      var result=call.callRealMethod();
      var catalog=release.catalog().<ObjectNode>deepCopy().put("publicationSetId",UUID.randomUUID().toString());
      var published=new RowSemantic.Release(catalog,JSON.getNodeFactory().textNode("new-generation"));
      var changed=selectedTerms();
      changed.setAll(Map.of("catalog",catalog,"generation",published.generation()));
      changed.path("terms").forEach(term->((ObjectNode)term).put("publicationSetId",catalog.path("publicationSetId").asText()));
      ((ObjectNode)changed.at("/terms/0")).put("revisionId",UUID.randomUUID().toString());
      doReturn(changed).when(semantic).terms(eq(tenant),any());
      doReturn(published).when(semantic).catalog(tenant);
      return result;
    }).when(rehearsal).compile(any(),any());
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",rehearsal);
    var decision=new Decision((String)review.get("configurationHash"),(int)review.get("version"));
    assertThatThrownBy(()->csv.decide(user,challenge,scope.practiceRef(),"confirm",decision,"test"))
        .isInstanceOfSatisfying(DomainFailure.class,failure->assertThat(failure.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
    verify(rehearsal).compile(any(),any());
    assertThat(db.sql("select count(*) from ouf_onboarding.approval_decision where challenge_id=:c")
        .param("c",challenge).query(Integer.class).single()).isZero();
  }

  @Test @Tag("columnAccess") void accessChangesUseTheEquivalentCurrentCatalog() {
    var review=controlledCard();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var set=UUID.randomUUID().toString();
    var manifest=((ObjectNode)vector.at("/rounds/0/callback/manifest")).put("publicationSetId",set);
    var newer=release.catalog().<ObjectNode>deepCopy().put("publicationSetId",set).put("hash",hash(manifest));
    var published=new RowSemantic.Release(newer,JSON.getNodeFactory().textNode("new-generation"));
    ((ObjectNode)vector.at("/rounds/0/callback")).set("generation",published.generation());
    var terms=selectedTerms();
    terms.setAll(Map.of("catalog",newer,"generation",published.generation()));
    terms.path("terms").forEach(term->((ObjectNode)term).put("publicationSetId",newer.path("publicationSetId").asText()));
    when(semantic.terms(eq(tenant),argThat(request->request!=null && newer.equals(request.get("catalog"))))).thenReturn(terms);
    when(semantic.catalog(tenant)).thenReturn(published);
    csv.invalidate(worker(RowModelService.INVALIDATE),published);
    assertThat(csv.card(human,challenge,practice)).containsEntry("challenge_id",challenge);
    var edit=selection(review,List.of(1));
    assertThat(csv.access(human,challenge,practice,edit)).containsEntry("state","VERIFYING");
    csv.resumeOne(tenant);
    var replacement=csv.access(human,challenge,practice,edit);
    assertThat(replacement).containsEntry("state","IN_REVIEW").containsEntry("revision",2);
    var card=csv.card(human,(UUID)replacement.get("challengeId"),practice);
    assertThat(((JsonNode)card.get("rowModel")).get("catalog")).isEqualTo(newer);
    for (var term:((JsonNode)card.get("configuration")).path("semanticReferenceBindings"))
      assertThat(term.get("publicationSetId")).isEqualTo(newer.get("publicationSetId"));
  }

  @Test void currentHumanTermBlockStopsTheChatFromReusingTheReview() {
    var review=openReviewForTermChecks();
    var challenge=(UUID)review.get("challengeId");
    var issues=Map.of("urn:fixture:class","ITALIAN_LABEL_MISSING");
    csv.blockReviewTerms(user,challenge,scope.practiceRef(),4L,issues);
    var progress=csv.read(user,id,scope.practiceRef());
    assertThat(progress).containsEntry("state","STALE")
        .containsEntry("humanReviewPending",false)
        .doesNotContainKey("reviewUrl");
    var correction=db.sql("select correction from ouf_onboarding.csv_transition where practice_id=:p and version=5")
        .param("p",scope.practiceRef()).query(String.class).single();
    assertThat(parse(correction.getBytes(java.nio.charset.StandardCharsets.UTF_8)).required("termVerificationIssues"))
        .isEqualTo(JSON.valueToTree(issues));
    assertThat(progress).doesNotContainKey("termVerificationIssues");
    assertThat(progress.toString()).doesNotContain("ITALIAN_LABEL_MISSING","urn:fixture:class");
    var nextStep=JSON.<JsonNode>valueToTree(progress.get("next"));
    assertThat(nextStep.path("reasonCode").asText()).isEqualTo("CSV_REVIEW_TERMS_BLOCKED");
    assertThat(nextStep.at("/alternatives/0/tool").asText()).isEqualTo("semantic.discovery.request");
    assertThatThrownBy(()->csv.card(user,challenge,scope.practiceRef())).isInstanceOfSatisfying(DomainFailure.class,
        failure->assertThat(failure.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
    var next=proposal(1).put("expectedVersion",5);
    ((ObjectNode)next.at("/basis/plan")).remove("change");
    doThrow(transientFailure()).when(semantic).assess(eq(tenant),any());
    assertThat(csv.propose(()->user,scope,5,next)).containsEntry("state","VERIFYING");
  }

  @Test void registryOutageHoldsTheDecisionUntilTheSameCardIsRechecked() {
    var review=openReviewForTermChecks();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    var issues=Map.of("urn:fixture:class","REGISTRY_UNAVAILABLE");
    csv.setReviewTermWait(user,challenge,practice,4L,issues);
    var waiting=csv.read(user,id,practice);
    assertThat(waiting).containsEntry("state","IN_REVIEW").containsEntry("humanReviewPending",false)
        .containsEntry("termVerificationWaiting",true).doesNotContainKey("reviewUrl");
    assertThat(JSON.<JsonNode>valueToTree(waiting.get("next")).at("/human/decisionKind").asText()).isEqualTo("RECHECK");
    assertThatThrownBy(()->csv.setReviewTermWait(user,challenge,practice,3L,null))
        .isInstanceOf(DomainFailure.class);
    assertThat(csv.read(user,id,practice)).isEqualTo(waiting);
    csv.setReviewTermWait(user,challenge,practice,4L,null);
    assertThat(csv.read(user,id,practice)).containsEntry("challengeId",challenge).containsEntry("humanReviewPending",true);
  }

  @Test void semanticCatalogOutageAlsoStopsTheChatFromOfferingConfirmation() {
    var review=openReviewForTermChecks();
    var challenge=(UUID)review.get("challengeId");
    var practice=scope.practiceRef();
    doThrow(transientFailure()).when(semantic).catalog(tenant);
    assertThatThrownBy(()->csv.card(user,challenge,practice)).isInstanceOfSatisfying(DomainFailure.class,failure->{
      assertThat(failure.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
      assertThat(failure.code()).isEqualTo("ONB_API_SOURCE_UNAVAILABLE");
      assertThat(failure.properties()).containsEntry("retryable",true).containsEntry("retryAfter",75);
    });
    var waiting=csv.read(user,id,practice);
    assertThat(waiting).containsEntry("state","IN_REVIEW").containsEntry("termVerificationWaiting",true)
        .containsEntry("humanReviewPending",false).doesNotContainKey("reviewUrl");
  }

  private Map<String,Object> openReviewForTermChecks() {
    var proposal=proposal(0);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,2),0,2);
      var event=csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
      return JSON.createObjectNode().put("state",event.state()).put("version",event.version()).put("receiptRef",event.id().toString());
    });
    csv.propose(()->user,scope,1,proposal);
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
    return csv.prepare(user,command,hash(JSON.valueToTree(command)));
  }

  @Test void blockedReceiptKeepsTheReasonsAndCannotEnterReview() {
    var proposal=proposal(0);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      var body=callback(0);
      ((ObjectNode)body.at("/model/result")).put("status","BLOCKED");
      ((ObjectNode)body.at("/model/result/rules/0")).put("status","FAIL").put("severity","ERROR")
          .put("counterexample","Conflitto nella classificazione").remove("proof");
      var event=csv.attest(()->worker(RowModelService.ATTEST),scope,2,body);
      return JSON.createObjectNode().put("state",event.state()).put("version",event.version()).put("receiptRef",event.id().toString());
    });
    assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","BLOCKED");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","BLOCKED").doesNotContainKeys("rules","challengeId");
    var read=proposal.deepCopy().retain("analysisId","batchId","practiceRef").put("contract",RowV2.CONTRACT).put("view","ROW_MODEL");
    read.set("unitProfileRef",open.required("unitProfileRef"));
    var blocked=csv.row(user,scope,read);
    var failures=JSON.createArrayNode();
    failures.addObject().put("code","CSV_MAPPING").putArray("ordinals").add(0).add(1);
    assertThat(blocked.required("failedRules")).isEqualTo(failures);
    assertThat(blocked.toString()).doesNotContain("Conflitto nella classificazione");
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),
        new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString()));
    assertThatThrownBy(()->csv.prepare(user,command,hash(JSON.valueToTree(command)))).isInstanceOf(DomainFailure.class);
  }

  @Test void unacknowledgedResponseIsReconciledWithoutAnotherDispatch() {
    var proposal=proposal(0);
    when(semantic.assess(eq(tenant),any())).thenReturn(JSON.createObjectNode().put("version",3)
        .put("state","PASS").put("receiptRef",UUID.randomUUID().toString()));
    // Semantic finds the same command again, so repeating it is safe. But never before the wait is over.
    for (int i=0;i<2;i++)
      assertThat(csv.propose(()->user,scope,1,proposal)).containsEntry("state","VERIFYING");
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assess(eq(tenant),any());
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void limitReducedBeforePreparationOrConfirmation(boolean afterPreparation) {
    var proposal=proposal(0);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,2),0,2);
      var e=csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
      return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
    });
    csv.propose(()->user,scope,1,proposal);
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
    var prepared=afterPreparation?csv.prepare(user,command,hash(JSON.valueToTree(command))):null;
    var rehearsal=org.springframework.test.util.ReflectionTestUtils.getField(csv,"execution");
    var original=org.springframework.test.util.ReflectionTestUtils.getField(rehearsal,"envelopes");
    try {
      org.springframework.test.util.ReflectionTestUtils.setField(rehearsal,"envelopes",new RuntimePublicationEnvelope(JSON,tenant,1));
      if(afterPreparation) {
        UUID challenge=(UUID)prepared.get("challengeId");
        var card=csv.card(user,challenge,scope.practiceRef());
        var decision=new Decision((String)card.get("configuration_hash"),4,null);
        var rejected=csv.decide(user,challenge,scope.practiceRef(),"confirm",decision,"test");
        assertThat(rejected).containsEntry("state","STALE").containsKey("message");
        assertThatThrownBy(()->csv.card(user,challenge,scope.practiceRef())).isInstanceOfSatisfying(DomainFailure.class,
            failure->assertThat(failure.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
        assertThat(db.sql("select count(*) from ouf_onboarding.csv_execution where practice_id=:p")
            .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
        return;
      }
      var result=csv.prepare(user,command,hash(JSON.valueToTree(command)));
      assertThat(result).containsEntry("state","STALE").containsKey("message").doesNotContainKey("challengeId");
      assertThat((String)result.get("message")).contains("limite di lettura","revisione più piccola");
      var expected=new LinkedHashMap<>(result);
      expected.put("rowOutcome",twoEntered());
      var read=csv.read(user,id,scope.practiceRef());
      assertThat(read).isEqualTo(expected);
      assertThat(CodelistChatProjection.workflow(read).required("rowOutcome")).isEqualTo(publicOutcome());
      assertThat(db.sql("select count(*) from ouf_onboarding.approval_challenge where onboarding_version_id=:p")
          .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
      var next=proposal(1).put("expectedVersion",4);
      ((ObjectNode)next.at("/basis/plan")).remove("change");
      doThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60))).when(semantic).assess(eq(tenant),any());
      assertThat(csv.propose(()->user,scope,4,next)).containsEntry("state","VERIFYING");
    } finally { org.springframework.test.util.ReflectionTestUtils.setField(rehearsal,"envelopes",original); }
  }

  @Test void expiredChallengeIsReplacedOnceAndCannotDecide() {
    var proposal=proposal(0);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,2),0,2);
      var e=csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
      return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
    });
    csv.propose(()->user,scope,1,proposal);
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),binding);
    var first=csv.prepare(user,command,hash(JSON.valueToTree(command)));
    var old=(UUID)first.get("challengeId");
    db.sql("update ouf_onboarding.approval_challenge set expires_at=clock_timestamp() where challenge_id=:c")
        .param("c",old).update();
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).doesNotContainKey("reviewUrl").containsEntry("humanReviewPending",false);
    JsonNode next=JSON.valueToTree(read.get("next"));
    assertThat(next.path("action").asText()).isEqualTo("CALL_TOOL");
    assertThat(next.path("tool").asText()).isEqualTo("source.onboarding.review.prepare");
    assertThat(next.at("/arguments/analysisId").asText()).isEqualTo(binding.batchId());
    assertThat(next.at("/arguments/rowModelBinding").isMissingNode()).isTrue();
    var repeat=new Prepare(id,scope.practiceRef(),next.at("/arguments/expectedVersion").asLong(),
        next.at("/arguments/commandKey").asText(),null,null,command.unitProfileRef(),binding);
    var fingerprint=hash(JSON.valueToTree(repeat));
    var renewed=csv.prepare(user,repeat,fingerprint);
    assertThat(renewed.get("challengeId")).isNotEqualTo(old);
    assertThat(csv.prepare(user,repeat,fingerprint)).isEqualTo(renewed);
    assertThatThrownBy(()->csv.prepare(user,command,hash(JSON.valueToTree(command)))).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->csv.decide(user,old,scope.practiceRef(),"confirm",
        new Decision((String)first.get("configurationHash"),4,null),"test")).isInstanceOf(DomainFailure.class);
    verify(semantic,times(1)).assess(eq(tenant),any());
  }

  private static final String WORK=" from ouf_onboarding.api_fetch_recovery where tenant_id=:t and binding_ref='csv-assessment-v1'";

  private void due() {
    assertThat(db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t and binding_ref='csv-assessment-v1'")
        .param("t",tenant).update()).isOne();
  }

  private DomainFailure transientFailure() {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","wait",
        Map.of("retryable",true,"retryAfter",75));
  }

  @Test void committedBeforeSendSurvivesProcessLossAndRecoversOnce() throws Exception {
    // The third caller check runs after the transaction, before the first dispatch.
    var checks=new java.util.concurrent.atomic.AtomicInteger();
    assertThatThrownBy(()->csv.propose(()->{
      if (checks.incrementAndGet()==3) throw new AssertionError("power loss");
      return user;
    },scope,1,proposal(0))).isInstanceOf(AssertionError.class);
    verify(semantic,never()).assess(anyString(),any());
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING");
    due();
    var entered=new CountDownLatch(1);
    var releaseWorker=new CountDownLatch(1);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      assertThat((ObjectNode)call.getArgument(1)).isEqualTo(assessment());
      entered.countDown();
      assertThat(releaseWorker.await(15,TimeUnit.SECONDS)).isTrue();
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,2),0,2);
      var event=csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
      return JSON.createObjectNode().put("state",event.state()).put("version",event.version()).put("receiptRef",event.id().toString());
    });
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var pending=pool.submit(()->csv.resumeOne(tenant));
      try {
        assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
        csv.resumeOne(tenant);
        assertThat(csv.propose(()->user,scope,1,proposal(0))).containsEntry("state","VERIFYING");
      } finally { releaseWorker.countDown(); }
      pending.get();
    }
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assess(eq(tenant),any());
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED");
    assertThat(db.sql("select count(*)"+WORK).param("t",tenant).query(Integer.class).single()).isZero();
  }

  private ObjectNode assessment() {
    var expected=ownerProposal(0);
    expected.remove(List.of("commandKey","batchId"));
    return expected.put("expectedVersion",2);
  }

  @Test void unavailableBeforeReceiptRespectsDelayAndRevocation() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    assertThat(csv.propose(()->user,scope,1,proposal(0))).containsEntry("state","VERIFYING");
    assertThat(db.sql("select retry_at > clock_timestamp()+interval '60 seconds'"+WORK)
        .param("t",tenant).query(Boolean.class).single()).isTrue();
    csv.resumeOne(tenant);
    due();
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    csv.resumeOne(tenant);
    // Denied now, and no one has revoked it: a wait.
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING");
    when(archive.withdrawn(eq(tenant),eq("author"),anyString())).thenReturn(true);
    due();
    assertThatThrownBy(()->{ csv.resumeOne(tenant); throw new IllegalStateException("handled"); }).hasMessage("handled");
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assess(eq(tenant),any());
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_reconcile where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isOne();
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","STALE");
    assertThat((String)read.get("message")).contains("revocata","Ricarica il file");
    assertThat(CodelistChatProjection.workflow(read).requiredAt("/next/userMessage").asText()).isEqualTo(read.get("message"));
    assertThat(db.sql("select count(*)"+WORK).param("t",tenant).query(Integer.class).single()).isZero();
  }

  @Test @Tag("columnAccess") @Tag("meanings")
  void previousMeaningWorkerCannotBlockOrConsumeTheNextAttempt() {
    var review=meaningCard();
    submit((UUID)review.get("challengeId"),choice(review,true));
    var old=recovery.nextAssessment(tenant);
    due();
    var next=recovery.nextAssessment(tenant);
    assertThat(next.lease().id()).isEqualTo(old.lease().id());
    assertThat(next.lease().fence()).isNotEqualTo(old.lease().fence());
    assertThatThrownBy(()->recovery.requireCurrent(old.lease())).isInstanceOf(DomainFailure.class);
    recovery.settle(old,true);
    recovery.beforeDispatch(next.lease());
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_reconcile where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
    due();
    csv.resumeOne(tenant);
    assertThat(JSON.valueToTree(csv.read(user,id,scope.practiceRef())).at("/meaningReview/settled").asBoolean()).isTrue();
  }

  @Test void expiredWorkerCannotSendOrSettleAfterTakeover() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    due();
    var old=recovery.nextAssessment(tenant);
    due();
    var current=recovery.nextAssessment(tenant);
    assertThatThrownBy(()->recovery.beforeDispatch(old.lease())).isInstanceOf(SourceApiFetchPort.Failure.class);
    recovery.settle(old,true);
    recovery.beforeDispatch(current.lease());
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_reconcile where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
    recovery.settle(current,true);
  }

  @Test void callbackWhilePausedClosesWorkBeforeAnotherDispatch() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,2),0,2);
    csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
    assertThat(db.sql("select count(*)"+WORK).param("t",tenant).query(Integer.class).single()).isZero();
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assess(eq(tenant),any());
  }

  private void verified() {
    doAnswer(call->{
      int version=call.getArgument(1,ObjectNode.class).get("expectedVersion").asInt();
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,version,evidencePage(version,0,2),0,2);
      var e=csv.attest(()->worker(RowModelService.ATTEST),scope,version,callback(0));
      return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
    }).when(semantic).assess(eq(tenant),any());
  }

  // Time goes by for the verification. Every attempt is a new poll, as after a restart.
  @Test void outageOfDaysAndManyAttemptsDoNotEndTheVerification() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    int attempts=300;
    for(int n=0;n<attempts;n++) {
      db.sql("update ouf_onboarding.api_fetch_recovery set started_at=started_at-interval '15 minutes',deadline=deadline-interval '15 minutes',"
          +"retry_at=clock_timestamp() where tenant_id=:t and binding_ref='csv-assessment-v1'").param("t",tenant).update();
      csv.resumeOne(tenant);
    }
    verify(semantic,times(attempts+1)).assess(tenant,assessment());
    assertThat(db.sql("select not paused and retry_at<=clock_timestamp()+interval '20 minutes'"+WORK).param("t",tenant)
        .query(Boolean.class).single()).isTrue();
    var waiting=csv.read(user,id,scope.practiceRef());
    Map<?,?> next=(Map<?,?>)RowSchema.next(waiting.get("next"));
    assertThat(next.get("action")).isEqualTo("POLL");
    assertThat((String)waiting.get("message")).contains("servizio","In attesa dal","prossimo tentativo");
    verified();
    due();
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED");
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null")
        .param("t",tenant).query(Integer.class).single()).isZero();
  }

  @Test void permissionRemovedAndGivenBackDuringTheVerification() {
    when(semantic.assess(eq(tenant),any()))
        .thenThrow(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",java.time.Duration.ofSeconds(600)));
    assertThat(csv.propose(()->user,scope,1,proposal(0))).containsEntry("state","VERIFYING");
    assertThat(db.sql("select retry_at>clock_timestamp()+interval '590 seconds'"+WORK).param("t",tenant).query(Boolean.class).single()).isTrue();
    assertThat((String)csv.read(user,id,scope.practiceRef()).get("message")).contains("permesso","prossimo tentativo");
    reset(semantic);
    when(semantic.catalog(tenant)).thenReturn(release);
    when(semantic.assessCsv(eq(tenant),any(),any())).thenAnswer(call->{
      call.<Runnable>getArgument(2).run();
      return semantic.assess(tenant,call.getArgument(1));
    });
    // Without a date, or refused here before calling: increasing waits.
    for(RuntimeException refused:List.of(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null),new SecurityException())) {
      doThrow(refused).when(semantic).assess(eq(tenant),any());
      due();
      csv.resumeOne(tenant);
      assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING");
    }
    assertThat(db.sql("select attempts=3 and retry_at>clock_timestamp()+interval '50 seconds'"+WORK).param("t",tenant)
        .query(Boolean.class).single()).isTrue();
    verified();
    due();
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"HERE","SEMANTIC","SAME","INVALID","CODE"})
  void changedCatalogOrContentAsksForANewRevision(String found) {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    var next=new RowSemantic.Release(release.catalog(),JSON.getNodeFactory().textNode("next"));
    doThrow(refusal(Set.of("INVALID","CODE").contains(found)?400:409,found.equals("CODE")?"GROUP_OVERLAP":null))
        .when(semantic).assess(eq(tenant),any());
    if(found.equals("HERE")) doReturn(next).when(semantic).catalog(tenant);
    if(found.equals("SEMANTIC")) doReturn(release,next).when(semantic).catalog(tenant);
    due();
    csv.resumeOne(tenant);
    verify(semantic,times(found.equals("HERE")?1:2)).assess(eq(tenant),any());
    if (Set.of("SAME","INVALID").contains(found)) {
      // Same catalog and no reason: the verification is not over.
      assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING").containsEntry("version",2);
      verified();
      due();
      csv.resumeOne(tenant);
      assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED").containsEntry("version",3);
      return;
    }
    var read=csv.read(user,id,scope.practiceRef());
    assertThat(read).containsEntry("state","STALE").containsEntry("version",3);
    assertThat(((Map<?,?>)read.get("next")).get("actor")).isEqualTo("AGENT");
    boolean changed=Set.of("HERE","SEMANTIC").contains(found);
    assertThat((String)read.get("message")).contains(changed?"vocabolario":"si raggruppano");
    assertThat(CodelistChatProjection.workflow(read).requiredAt("/next/userMessage").asText()).isEqualTo(read.get("message"));
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_pin where practice_id=:p").param("p",scope.practiceRef())
        .query(Integer.class).single()).isEqualTo(changed?2:1);
    if(changed) return;
    // The way out: the same table, proposed again.
    verified();
    var again=proposal(1).put("expectedVersion",3);
    ((ObjectNode)again.at("/basis/plan")).remove("change");
    doThrow(transientFailure()).when(semantic).assess(eq(tenant),any());
    assertThat(csv.propose(()->user,scope,3,again)).containsEntry("state","VERIFYING");
  }

  // The previous version forgot a verification at its first unexpected answer.
  @Test void verificationStoppedByThePreviousVersionIsResumed() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    db.sql("delete from ouf_onboarding.api_fetch_recovery where tenant_id=:t").param("t",tenant).update();
    db.sql("insert into ouf_onboarding.csv_reconcile(practice_id,revision) values(:p,1)").param("p",scope.practiceRef()).update();
    verified();
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED");
  }

  /** The real mandate table, the real policies. */
  @Test void mandateDependsOnlyOnThePolicyOfItsPerson() throws Exception {
    var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var registry=new AuthorizationPolicyRegistry(db,mapper,new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(mapper));
    var real=new RowModelArchive(db);
    var mandates=mock(org.springframework.beans.factory.ObjectProvider.class);
    when(mandates.getIfAvailable()).thenReturn(mock(it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRegistry.class));
    Map.of("mandates",mandates,"policies",registry,"installation","lab","workload","mcp","issuer","issuer")
        .forEach((k,v)->org.springframework.test.util.ReflectionTestUtils.setField(real,k,v));
    var previous=db.sql("select bundle_id,version from ouf_authorization.active_policy_bundle where singleton_key").query().listOfRows();
    var now=java.time.Instant.now();
    var search="ouf.semantic.search";
    var discovery="ouf.semantic.discovery";
    var capabilities=new ArrayList<it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor>();
    var person=new ArrayList<Grant>();
    for(var c:List.of(search+".batch",discovery,discovery+".status",discovery+".candidates",discovery+".row-classes",discovery+".assess")) {
      capabilities.add(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor(c,
          c.equals(discovery) || c.endsWith(".assess")?"COMMAND":"READ",c.startsWith(search)?search:discovery,Set.of(PrincipalContext.ActorType.HUMAN)));
      person.add(new Grant("author:"+c,c,tenant,"author",null,null,now.minusSeconds(60),now.plusSeconds(90000)));
    }
    var other=new Grant("other",discovery,tenant,"someone",null,null,now.minusSeconds(60),now.plusSeconds(600));
    String bundle="mandate-"+tenant,batch="d".repeat(32)+tenant.replace("-","");
    java.util.function.BiFunction<Integer,List<Grant>,String> activate=(version,grants)->transactions.execute(status->{
      registry.publishAndActivate(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(bundle,version,now,capabilities,grants),"test");
      return db.sql("select content_hash from ouf_authorization.policy_bundle where bundle_id=:b and version=:v").param("b",bundle)
          .param("v",version).query(String.class).single();
    });
    var pinned=SourceUnitProfiles.Reference.parse(open.get("unitProfileRef"));
    java.util.function.Function<Boolean,Boolean> valid=continuing->{
      try {
        transactions.executeWithoutResult(status->real.tableMandate(tenant,"author","issuer",batch,asset,pinned,continuing));
        return true;
      } catch(SecurityException denied) { return false; }
    };
    try {
      String policy=activate.apply(1,person).substring(7);
      db.sql("""
          insert into ouf_authorization.analysis_mandate_file_unit(mandate_ref,installation,analysis_id,asset_id,unit_ref,
            profile_version,table_discovery_version,profile_id,schema_hash,issuer,tenant,subject_id,client_id,mcp_workload,operations,
            policy_epoch,policy_bundle_hash,rights_hash,scopes,start_ref,command_key,issue_key,issue_hash,generation,
            state,version,authenticated_at_ms,issued_at_ms,expires_at_ms)
          select gen_random_uuid(),'lab',:batch,:asset,'table:0',:v,1,:profile,:hash,'issuer',:t,'author','client','mcp',
            array['semantic.search.batch','semantic.discovery.request','semantic.discovery.status','semantic.discovery.candidates',
              'semantic.discovery.row-classes','semantic.discovery.assess'],repeat('a',64),:policy,repeat('b',64),
            array['ouf.semantic.search','ouf.semantic.discovery'],gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),repeat('c',64),1,
            'ACTIVE',1,ms,ms,ms+86400000 from (select floor(extract(epoch from clock_timestamp())*1000)::bigint ms) stamp
          """).param("batch",batch).param("asset",asset).param("v",pinned.profileVersion()).param("profile",profile)
          .param("hash",pinned.schemaHash().substring(7)).param("t",tenant).param("policy",policy).update();
      assertThat(valid.apply(false)).isTrue();
      var more=new ArrayList<>(person);
      more.add(other);
      activate.apply(2,more);
      assertThat(valid.apply(false)).isTrue(); // Someone else's permission.
      activate.apply(3,more.subList(1,more.size()));
      assertThat(valid.apply(true)).isFalse(); // Removed from this person.
      assertThat(real.withdrawn(tenant,"author",batch)).isFalse();
      activate.apply(4,person.stream().map(g->new Grant("new:"+g.grantId(),g.capabilityId(),tenant,"author",null,null,
          now.minusSeconds(5),now.plusSeconds(80000))).toList());
      assertThat(valid.apply(false)).isTrue(); // Given back.
      var deny=new ArrayList<>(person);
      deny.add(new Grant("stop",discovery,tenant,"author",null,null,now.minusSeconds(60),now.plusSeconds(600),
          new it.comune.trieste.ouf.authorization.AuthorizationPolicy.GrantConstraints("DENY",null,null,null,null,null,null,null,null,null)));
      activate.apply(5,deny);
      assertThat(valid.apply(true)).isFalse();
      activate.apply(6,person);
      // Three days later the delegation is over: nothing new can start, what was commanded continues.
      db.sql("""
          update ouf_authorization.analysis_mandate_file_unit set issued_at_ms=issued_at_ms-259200000,expires_at_ms=expires_at_ms-259200000
          where analysis_id=:b
          """).param("b",batch).update();
      db.sql("update ouf_authorization.analysis_mandate_file_unit set policy_bundle_hash=:h where analysis_id=:b").param("b",batch)
          .param("h",db.sql("select substr(content_hash,8) from ouf_authorization.policy_bundle where bundle_id=:b and version=6")
              .param("b",bundle).query(String.class).single()).update();
      for(String reason:List.of("","ABSOLUTE_DEADLINE")) {
        if(!reason.isEmpty()) db.sql("update ouf_authorization.analysis_mandate_file_unit set state='EXPIRED',version=2,terminal_reason=:r where analysis_id=:b")
            .param("r",reason).param("b",batch).update();
        assertThat(valid.apply(false)).isFalse();
        assertThat(valid.apply(true)).isTrue();
        assertThat(real.withdrawn(tenant,"author",batch)).isFalse();
      }
      db.sql("update ouf_authorization.analysis_mandate_file_unit set state='REVOKED',terminal_reason='HUMAN_REVOCATION' where analysis_id=:b")
          .param("b",batch).update();
      assertThat(valid.apply(true)).isFalse();
      assertThat(real.withdrawn(tenant,"author",batch)).isTrue();
    } finally {
      for(var row:previous) db.sql("update ouf_authorization.active_policy_bundle set bundle_id=:b,version=:v where singleton_key")
          .param("b",row.get("bundle_id")).param("v",row.get("version")).update();
      if(previous.isEmpty()) db.sql("delete from ouf_authorization.active_policy_bundle").update();
    }
  }

  // The real HTTP reading of the answers of Semantic.
  @Test void answersOfSemanticAreReadByTheirMeaning() throws Exception {
    var real=new RowSemantic(recovery,"","","",tenant);
    var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
    var status=new int[1];
    var retry=new String[1];
    server.createContext("/",exchange->{
      if(retry[0]!=null) exchange.getResponseHeaders().add("Retry-After",retry[0]);
      if(status[0]==403 || status[0]==422) {
        byte[] body=(status[0]==422?"{\"code\":\"KEY_INCOMPLETE\"}":"{\"reason\":\"CATALOG_READ_DENIED\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status[0],body.length);
        exchange.getResponseBody().write(body);
      } else exchange.sendResponseHeaders(status[0],-1);
      exchange.close();
    });
    server.start();
    try {
      var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"))
          .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build();
      for(var c:List.of(List.of("401","42","SOURCE_ADMISSION_DENIED","42"),
          List.of("403","120","SOURCE_ADMISSION_DENIED","120"),List.of("403","","SOURCE_ADMISSION_DENIED",""),
          List.of("409","","SOURCE_REQUEST_REJECTED",""),List.of("503","30","SOURCE_UNAVAILABLE","30"),List.of("400","","SOURCE_REQUEST_INVALID",""),
          List.of("422","","SOURCE_REQUEST_INVALID",""),List.of("413","","SOURCE_REQUEST_INVALID",""),
          List.of("500","","SOURCE_UNAVAILABLE","0"))) { // A wait, without a hint.
        status[0]=Integer.parseInt(c.get(0));
        retry[0]=c.get(1).isEmpty()?null:c.get(1);
        assertThatThrownBy(()->org.springframework.test.util.ReflectionTestUtils.invokeMethod(real,"send",request,false,false))
            .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,f->{
              assertThat(f.code()).isEqualTo(c.get(2));
              if(Set.of(400,409,413,422).contains(status[0]))
                assertThat(f.reason()).isEqualTo(status[0]==422?"KEY_INCOMPLETE":status[0]==413?"ROW_SIZE":null);
              if("SOURCE_ADMISSION_DENIED".equals(f.code())) {
                assertThat(RowSemantic.translated(f,RowSemantic.READ)).isInstanceOfSatisfying(
                      it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,denied->{
                        assertThat(denied.status().value()).isEqualTo(status[0]);
                        assertThat(denied.code()).isEqualTo("SOURCE_ADMISSION_DENIED");
                        assertThat(denied.properties()).containsEntry("capability",RowSemantic.READ)
                            .containsEntry("reason",status[0]==403?"CATALOG_READ_DENIED":"AUTHENTICATION_REQUIRED");
                        if(retry[0]!=null) assertThat(denied.properties()).containsEntry("retryAfter",Long.valueOf(retry[0]));
                      });
              }
              assertThat(f.retryAfter()).isEqualTo(c.get(3).isEmpty()?null:java.time.Duration.ofSeconds(Long.parseLong(c.get(3))));
            });
      }
    } finally { server.stop(0); }
  }

  @Test void revocationBetweenPagesAlsoDeniesCallback() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,0,1),0,1);
    doThrow(new SecurityException()).when(grants).requireCsv(any(),eq(id),anyString());
    assertThatThrownBy(()->csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,evidencePage(2,1,1),1,1))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0)))
        .isInstanceOf(SecurityException.class);
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_page where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isOne();
  }

  @Test void concurrentWorkersPauseRevocationAndCatalogDrift() throws Exception {
    var first=new CountDownLatch(1);
    var resume=new CountDownLatch(1);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      first.countDown();
      assertThat(resume.await(10,TimeUnit.SECONDS)).isTrue();
      throw SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",false);
    });
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var a=pool.submit(()->csv.propose(()->user,scope,1,proposal(0)));
      assertThat(first.await(10,TimeUnit.SECONDS)).isTrue();
      var changed=proposal(0).put("commandKey",UUID.randomUUID().toString());
      assertThatThrownBy(()->csv.propose(()->user,scope,1,changed)).isInstanceOf(DomainFailure.class);
      resume.countDown();
      assertThat(a.get()).containsEntry("state","VERIFYING");
    }
    var evidence=worker(RowFileReview.EVIDENCE);
    assertThatThrownBy(()->csv.evidence(()->worker(RowCsvPractice.PIN),scope,2,evidencePage(2,0,1),0,1)).isInstanceOf(SecurityException.class);
    var next=new RowSemantic.Release(release.catalog(),JSON.getNodeFactory().textNode("next"));
    when(semantic.catalog(tenant)).thenReturn(release,next);
    assertThatThrownBy(()->csv.evidence(()->evidence,scope,2,evidencePage(2,0,1),0,1)).isInstanceOf(DomainFailure.class);
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0))).isInstanceOf(SecurityException.class);
    csv.invalidate(worker(RowModelService.INVALIDATE),next);
    assertThat(csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).required("pin").get("version").asInt()).isEqualTo(2);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","STALE");
    verify(semantic,times(1)).assess(eq(tenant),any());
  }

  @Autowired ManagedOnboardingReviewService reviews;
  @Autowired SourceRevisionService revisions;

  /** Every reading of the practice, as MCP asks for them. They must tell the same state. */
  private Map<String,Object> readings(String state,String workflow,String reason,String... actions) {
    UUID practice=scope.practiceRef();
    var exact=reviews.read(user,id,practice);
    assertThat(exact).containsEntry("state",state).containsEntry("sourceId",id).containsEntry("onboardingVersionId",practice)
        .doesNotContainKeys("executionProposalRequired","missingSections");
    assertThat(exact.get("lockVersion")).isEqualTo(exact.get("version"));
    assertThat(exact.get("profileHash").toString()).matches("sha256:[a-f0-9]{64}");
    assertThat(exact.get("revision")).isInstanceOf(Integer.class);
    observed(exact,workflow,reason,actions);
    var latest=reviews.readLatest(user,id);
    observed(latest,workflow,reason,actions);
    assertThat(stable(latest)).isEqualTo(stable(exact));
    // A validator of any earlier view never hides the state.
    assertThat(stable(reviews.readLatest(user,id,hash(source)))).isEqualTo(stable(exact));
    assertThat(stable(reviews.read(user,id,practice,hash(source)))).isEqualTo(stable(exact));
    // The property revision has its own permission: it tells the state and sends to the reading above.
    var reviser=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        Set.of(SourceRevisionService.READ));
    var revision=revisions.read(reviser,id,practice);
    observed(revision,workflow,"CURRENT_REVIEW_REQUIRED","READ_AGAIN");
    assertThat(revision).containsEntry("state",workflow).containsOnlyKeys("sourceId","onboardingVersionId","state","lockVersion",
        "workflowState","reasonCode","allowedActions");
    return exact;
  }

  private static void observed(Map<String,Object> body,String workflow,String reason,String... actions) {
    assertThat(Objects.toString(body.get("workflowState"))).isEqualTo(workflow);
    assertThat(Objects.toString(body.get("reasonCode"))).isEqualTo(reason);
    assertThat(((List<?>)body.get("allowedActions")).stream().map(Object::toString).toList()).containsExactly(actions);
  }

  // The time of the next check moves between two readings.
  private static JsonNode stable(Map<String,Object> body) {
    var out=JSON.valueToTree(body).<ObjectNode>deepCopy();
    if (out.path("next") instanceof ObjectNode next) next.remove(List.of("pollAfterSeconds","deadline"));
    return out;
  }

  private void decided(String action) {
    var review=openReviewForTermChecks();
    var card=csv.card(user,(UUID)review.get("challengeId"),scope.practiceRef());
    var notes="changes".equals(action)?JSON.convertValue(vector.get("changes"),Decision.class).reviewFeedback():null;
    csv.decide(user,(UUID)review.get("challengeId"),scope.practiceRef(),action,
        new Decision((String)card.get("configuration_hash"),(int)review.get("version"),notes),"test");
  }

  private void disable() {
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",id).update();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "PINNED,PINNED,DRAFT,CSV_REQUIREMENTS_COMPILED,READ_AGAIN",
      "VERIFYING,VERIFYING,DRAFT,CSV_REQUIREMENTS_COMPILED,READ_AGAIN",
      "PASS,VERIFIED,DRAFT,CSV_REQUIREMENTS_COMPILED,READ_AGAIN",
      "RULES,BLOCKED,DRAFT,CSV_REQUIREMENTS_REMAIN,READ_AGAIN",
      "STALE,STALE,DRAFT,CSV_REQUIREMENTS_REMAIN,READ_AGAIN",
      "changes,CHANGES_REQUESTED,CHANGES_REQUESTED,CSV_REQUIREMENTS_REMAIN,READ_AGAIN",
      "IN_REVIEW,IN_REVIEW,IN_REVIEW,HUMAN_DECISION_PENDING,WAIT_HUMAN_REVIEW READ_AGAIN",
      "EXPIRED,IN_REVIEW,IN_REVIEW,CHALLENGE_EXPIRED,RENEW_REVIEW",
      "PUBLISHED_BEFORE,HELD,SUPERSEDED,PUBLICATION_SUPERSEDED,NONE",
      "reject,REJECTED,REJECTED,REVIEW_REJECTED,NONE",
      "REVOKED,HELD,REVOKED,PUBLICATION_REVOKED,NONE",
      "DISABLED,HELD,REVOKED,PUBLICATION_REVOKED,NONE"})
  void everyReadingTellsTheStateBeforeTheApproval(String moment,String state,String workflow,String reason,String actions) {
    switch (moment) {
      case "PINNED" -> { }
      case "VERIFYING" -> {
        when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
        csv.propose(()->user,scope,1,proposal(0));
      }
      case "PASS" -> {
        verified();
        csv.propose(()->user,scope,1,proposal(0));
      }
      case "RULES" -> blockedReceiptKeepsTheReasonsAndCannotEnterReview();
      case "STALE" -> {
        var newer=new RowSemantic.Release(release.catalog(),JSON.getNodeFactory().textNode("next"));
        when(semantic.catalog(tenant)).thenReturn(newer);
        csv.invalidate(worker(RowModelService.INVALIDATE),newer);
      }
      case "changes","reject" -> decided(moment);
      case "PUBLISHED_BEFORE" -> {
        openReviewForTermChecks();
        approveAgain("SAME");
        phaseOf(other(),"VISIBLE");
      }
      default -> {
        openReviewForTermChecks();
        if (moment.equals("EXPIRED")) expireReview();
        if (moment.equals("REVOKED")) withdraw(scope.practiceRef());
        if (moment.equals("DISABLED")) disable();
      }
    }
    var read=readings(state,workflow,reason,actions.split(" "));
    if (moment.equals("IN_REVIEW")) assertThat((String)read.get("reviewUrl")).endsWith("?challenge="+read.get("challengeId"));
    else assertThat(read).doesNotContainKey("reviewUrl");
    if (Set.of("REVOKED","DISABLED").contains(moment)) assertThat((String)read.get("message")).contains("revocata","nuova approvazione");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "APPROVED,,APPROVED,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "PREFLIGHT,,CANDIDATE_FROZEN,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "CHECKING,,RESERVED,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "PUBLISHED,,PUBLISHED,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "INSTALLING,,PUBLISHED,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "INSTALLED,,INSTALLED,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "EXECUTING,,AUTHORIZED,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "PROMOTING,,OUTCOME_READY,APPROVED,READINESS_IN_PROGRESS,READ_AGAIN",
      "BLOCKED,,BLOCKED,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,CONSENT_EXPIRED,HELD,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,CONTENT_CHANGED,HELD,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,VETO_CONFIRMED,HELD,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,CSV_INCOMPATIBLE,HELD,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,ING_CODELIST_MEMORY_LIMIT,BLOCKED,APPROVED,READINESS_BLOCKED,NONE",
      "PREFLIGHT,ING_FILE_TOO_LARGE,BLOCKED,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,INVALID,HELD,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,TOO_LARGE,HELD,APPROVED,READINESS_BLOCKED,NONE",
      "EXECUTING,OUTCOME_HASH,HELD,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,VOCABULARY,BLOCKED,APPROVED,READINESS_BLOCKED,NONE",
      "CHECKING,SUPERSEDED,HELD,SUPERSEDED,PUBLICATION_SUPERSEDED,NONE",
      "CHECKING,DUPLICATE,BLOCKED,SUPERSEDED,PUBLICATION_SUPERSEDED,NONE",
      "CHECKING,REVOKED,HELD,REVOKED,PUBLICATION_REVOKED,NONE",
      "EXECUTING,DISABLED,HELD,REVOKED,PUBLICATION_REVOKED,NONE"})
  void everyReadingTellsTheStateAfterTheApproval(String phase,String stop,String state,String workflow,String reason,String actions) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    healthy(channel);
    dueNow();
    phaseOf(scope.practiceRef(),phase);
    if ("REVOKED".equals(stop)) withdraw(scope.practiceRef());
    else if ("DISABLED".equals(stop)) disable();
    else if (stop!=null) db.sql("update ouf_onboarding.csv_execution set incident=:i where practice_id=:p")
        .param("i",stop).param("p",scope.practiceRef()).update();
    var read=readings(state,workflow,reason,actions);
    if(stop!=null && RowCsvExecution.LIMITS.containsKey(stop)) {
      assertThat(read.get("message")).isEqualTo(RowCsvExecution.LIMITS.get(stop));
      assertThat(((Map<?,?>)read.get("next")).get("userMessage")).isEqualTo(read.get("message"));
    }
    assertThat(read).doesNotContainKeys("reviewUrl","publishedDataUrl");
    assertThat((String)read.get("message")).isNotBlank();
    if (reason.equals("READINESS_IN_PROGRESS")) {
      // A service that does not answer is a wait. It never looks like a missing approval.
      db.sql("update ouf_onboarding.csv_execution set next_at=clock_timestamp()+interval '10 minutes',waiting_reason='DATABASE',"
          +"waiting_since=clock_timestamp() where practice_id=:p").param("p",scope.practiceRef()).update();
      readings(state,"APPROVED",Set.of("AUTHORIZED","OUTCOME_READY").contains(state)?reason:"READINESS_BACKOFF","READ_AGAIN");
    }
  }

  @Test @Tag("beforePin") void openingThatWaitsForTheCatalogIsADraft() {
    doThrow(transientFailure()).when(semantic).catalog(tenant);
    try { csv.open(user,open,"waiting"); }
    catch (RuntimeException waiting) { /* The practice is saved: only its first catalog is missing. */ }
    var row=db.sql("select practice_id,source_id from ouf_onboarding.csv_practice where asset_id=:a").param("a",asset).query().singleRow();
    id=(String)row.get("source_id");
    scope=new RowModelArchive.Scope((UUID)row.get("practice_id"),UUID.randomUUID());
    source=open;
    readings("HELD","DRAFT","CSV_REQUIREMENTS_COMPILED","READ_AGAIN");
  }

  // The analysis starts the external search only with the digest of the open card, and the card checks it on delivery.
  @Test @Tag("columnAccess") @Tag("meanings") void anOpenCardTellsTheAnalysisTheDigestOfItsConfiguration() {
    meaningCard();
    var read=CodelistChatProjection.workflow(reviews.read(user,id,scope.practiceRef()));
    assertThat(read.path("state").asText()).isEqualTo("IN_REVIEW");
    assertThat(read.path("configurationHash").asText()).matches("sha256:[0-9a-f]{64}").isEqualTo(
        csv.card(human,UUID.fromString(read.path("challengeId").asText()),scope.practiceRef()).get("configuration_hash"));
  }

  // The latest reading never asked for the analysis: without its mandate it tells the state and nothing else.
  @Test @Tag("columnAccess") @Tag("meanings") void withoutTheMandateTheLatestReadingTellsOnlyTheState() {
    meaningCard();
    UUID practice=scope.practiceRef();
    assertThat(reviews.readLatest(user,id)).containsKeys("meaningReview","reviewUrl");
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    assertThatThrownBy(()->reviews.read(user,id,practice)).isInstanceOf(SecurityException.class);
    var read=reviews.readLatest(user,id);
    observed(read,"IN_REVIEW","REVIEW_UNAVAILABLE","NONE");
    assertThat(read).containsOnlyKeys("sourceId","onboardingVersionId","state","version","lockVersion","revision","profileHash",
        "workflowState","reasonCode","allowedActions");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"RULES","changes","reject"})
  void theWithdrawnPracticeTellsNothingOfTheAnalysis(String moment) {
    if (moment.equals("RULES")) blockedReceiptKeepsTheReasonsAndCannotEnterReview();
    else decided(moment);
    var before=reviews.read(user,id,scope.practiceRef());
    disable();
    var read=moment.equals("reject")?readings("REJECTED","REJECTED","REVIEW_REJECTED","NONE")
        :readings("HELD","REVOKED","PUBLICATION_REVOKED","NONE");
    assertThat(read).doesNotContainKeys("rules","reviewFeedback","changesRequested","codelists","codelistSummaries",
        "vocabularyRefusal","configurationHash","reviewUrl");
    for (String known:List.of("receiptRef","basisHash","revision","version"))
      assertThat(read.get(known)).isEqualTo(before.get(known)).isNotNull();
  }

  @Test void nobodyElseLearnsTheStateOfThePractice() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    UUID practice=scope.practiceRef();
    for (var person:List.of(
        new PrincipalContext("second",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",user.scopes()),
        new PrincipalContext("author","elsewhere",PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",user.scopes()),
        new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",Set.of(PREPARE)),
        new PrincipalContext("author",tenant,PrincipalContext.ActorType.SERVICE,"mcp","acr","issuer","audience",user.scopes()))) {
      assertThatThrownBy(()->reviews.readLatest(person,id)).isInstanceOfAny(DomainFailure.class,SecurityException.class);
      assertThatThrownBy(()->reviews.read(person,id,practice)).isInstanceOfAny(DomainFailure.class,SecurityException.class);
      assertThatThrownBy(()->revisions.read(person,id,practice)).isInstanceOfAny(DomainFailure.class,SecurityException.class);
    }
  }
}
