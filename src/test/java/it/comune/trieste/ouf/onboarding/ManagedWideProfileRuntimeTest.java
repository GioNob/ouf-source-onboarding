package it.comune.trieste.ouf.onboarding;

import static it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.api.PermissionDelegationVerifier;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties={"ouf.authorization.ths.public-origin=https://ouf.example","ouf.onboarding.preview.max-response-bytes=786432","ouf.onboarding.row-model.codelist-v1-enabled=true"})
@AutoConfigureMockMvc(addFilters=false)
class ManagedWideProfileRuntimeTest {
  private static final String PREVIEW="/api/internal/v1/onboarding/managed-file-mcp/preview";
  private static final String PREVIEW_CAP="ouf.managed-source.preview";
  private static final int PREVIEW_BUDGET=786432;
  @Autowired MockMvc http;
  @Autowired ObjectMapper json;
  @MockitoBean PermissionDelegationVerifier previewReceipts;

  @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url",()->required("OUF_ONB_DB_URL"));r.add("spring.datasource.username",()->required("OUF_ONB_DB_USER"));r.add("spring.datasource.password",()->required("OUF_ONB_DB_PASSWORD"));
  }
  @Nested
  @org.springframework.test.context.TestPropertySource(properties="ouf.onboarding.row-model.codelist-v1-enabled=false")
  class CodelistDisabled {
    @Autowired ManagedFileService service;

    @Test void previewStillHidesEligibleValuesAndSamples() throws Exception {
      byte[] csv="name,unused\nKiosk,1\n".getBytes(StandardCharsets.UTF_8);
      String tenant="tenant-a",subject="human:profile-owner";
      UUID asset=(UUID)service.registerOwned(null,"object://staging/types.csv",hashes.ofBytes(csv),"text/csv",
          csv.length,subject,"retention://30d",tenant).get("asset_id");
      UUID profile=(UUID)service.profile(asset,csv,"profile://samples/types").get("profile_id");
      confirmCsv(service,asset,profile,tenant,subject);
      var principal=new PrincipalContext(subject,tenant,PrincipalContext.ActorType.HUMAN,"mcp","1","issuer","aud",Set.of(PREVIEW_CAP));
      var receipts=mock(PermissionDelegationVerifier.class);
      byte[] raw=json.writeValueAsBytes(Map.of("Arguments",Map.of("assetId",asset,"profileId",profile)));
      when(receipts.verifyManagedFile(null,PREVIEW,PREVIEW_CAP,raw))
          .thenReturn(new PermissionDelegationVerifier.Delegated(principal,"preview"));
      var api=new it.comune.trieste.ouf.onboarding.api.ManagedFileMcpApi(receipts,service,json,null);
      var result=json.valueToTree(api.preview(raw,new org.springframework.mock.web.MockHttpServletRequest("POST",PREVIEW)));
      assertThat(result.at("/columns/0/name").asText()).isEqualTo("name");
      assertThat(result.at("/columns/1/name").asText()).isEqualTo("unused");
      assertThat(result.toString()).doesNotContain("distinctCount","distinctValues","redactedSample","Kiosk");
      var retained=json.valueToTree(service.preview(asset,profile));
      assertThat(retained.at("/columns/0/distinctValues").asInt()).isOne();
      assertThat(retained.at("/redactedSample/0/name").asText()).isEqualTo("[REDACTED]");
      assertThat(db.sql("select distinct_cell_values from ouf_onboarding.file_profile where profile_id=:id")
          .param("id",profile).query(String.class).single()).satisfies(values->
              assertThat(json.readTree(values).at("//unused")).isEqualTo(json.valueToTree(List.of("1"))));
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource(delimiter='|',value={"id,nome|true","a,b|true","campo_0,campo_1|true","Mario,Rossi|false"})
  void delegatedCsvWaitsForItsOwnerAndResumesOnTheSameJob(String first,boolean personConfirms) throws Exception {
    String tenant="tenant-a",subject="human:owner",media="text/csv";
    var bytes=(first+"\nAnna,Bianchi\n").getBytes(StandardCharsets.UTF_8);
    var storage=mock(ManagedFileStagingStore.class);
    when(storage.put(any(),eq((long)bytes.length),eq(media))).thenReturn("object://managed-files/"+UUID.randomUUID());
    var principal=new PrincipalContext(subject,tenant,PrincipalContext.ActorType.HUMAN,"mcp","1","issuer","aud",
        Set.of(PREVIEW_CAP,"ouf.managed-source.file.upload","ouf.managed-source.file.profile"));
    var request=new org.springframework.mock.web.MockHttpServletRequest("POST",PREVIEW.replace("/preview","/upload"));
    request.setContentType(media);
    request.setContent(bytes);
    when(previewReceipts.verifyManagedUpload(null,request.getRequestURI(),media)).thenReturn(
        new PermissionDelegationVerifier.DelegatedUpload(principal,"once","file_123",hashes.ofBytes(bytes),bytes.length,media));
    var upload=new it.comune.trieste.ouf.onboarding.api.ManagedFileDelegatedUploadApi(previewReceipts,files,storage,
        new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()));
    var receipt=upload.upload(request).getBody();
    assertThat(receipt).containsOnlyKeys("assetId","status","workflowState","reasonCode","allowedActions");
    var asset=(UUID)receipt.get("assetId");
    String profilePath=PREVIEW.replace("/preview","/profile");
    when(previewReceipts.verifyManagedFile(eq("fixture"),eq(profilePath),eq("ouf.managed-source.file.profile"),any()))
        .thenReturn(new PermissionDelegationVerifier.Delegated(principal,"profile"));
    var accepted=http.perform(post(profilePath).contentType(MediaType.APPLICATION_JSON)
        .header("X-OUF-Managed-File-Receipt","fixture").content(json.writeValueAsBytes(Map.of("Arguments",Map.of("assetId",asset)))))
        .andExpect(status().isAccepted()).andReturn().getResponse();
    UUID job=UUID.fromString(json.readTree(accepted.getContentAsByteArray()).get("jobId").asText());
    var claim=files.claimProfile("worker",java.time.Duration.ofSeconds(90),java.time.Instant.now()).orElseThrow();
    UUID profile=(UUID)files.completeProfile(job,"worker",((Number)claim.get("generation")).longValue(),bytes,
        "profile://samples/attachment").get("resultRef");
    var selector=Map.of("assetId",asset,"jobId",job);
    for (var args:List.<Map<String,?>>of(selector,Map.of("assetId",asset,"profileId",profile),
        Map.of("assetId",asset,"profileId",profile,"view","COLUMNS"),Map.of("profileId",profile,"view","UNITS"),
        Map.of("profileId",profile,"view","UNIT","unitRef","table:0"))) {
      var pending=bounded(preview(tenant,subject,args));
      assertThat(pending.findValues("name")).isEmpty();
      assertThat(pending.toString()).doesNotContain("Mario","Rossi","Anna","Bianchi","schemaHash","fingerprint");
      assertThat(pending.at("/next/action").asText()).isEqualTo("WAIT_FOR_HUMAN");
      assertThat(pending.at("/next/human/reviewUrl").asText()).isEqualTo(
          "https://ouf.example/trusted-human/managed-files/?assetId="+asset+"&profileId="+profile);
    }
    var shown=files.csvHeader(asset,profile,tenant,subject);
    assertThat(shown.columns()).containsExactly(first.split(","));
    assertThat(shown.confirmed()).isFalse();
    assertThatThrownBy(()->files.confirmCsvHeader(asset,profile,tenant,"other",shown.fingerprint())).hasMessageContaining("scope");
    assertThatThrownBy(()->files.confirmCsvHeader(asset,profile,"other",subject,shown.fingerprint())).hasMessageContaining("scope");
    assertThatThrownBy(()->files.confirmCsvHeader(asset,profile,tenant,subject,"sha256:"+"0".repeat(64)))
        .hasMessageContaining("Header confirmation failed");
    assertThat(files.csvHeader(asset,profile,tenant,subject).confirmed()).isFalse();
    var reversed=hashes.of(List.of(asset,profile,tenant,subject,hashes.ofBytes(bytes),shown.columns().reversed()));
    assertThatThrownBy(()->files.confirmCsvHeader(asset,profile,tenant,subject,reversed))
        .hasMessageContaining("Header confirmation failed");
    if (!personConfirms) return; // A person who sees data leaves this file pending.
    confirmCsv(files,asset,profile,tenant,subject);
    files.confirmCsvHeader(asset,profile,tenant,subject,shown.fingerprint());
    var resumed=bounded(preview(tenant,subject,selector));
    assertThat(resumed.path("profileId").asText()).isEqualTo(profile.toString());
    assertThat(resumed.findValuesAsText("name")).containsExactly(first.split(","));
    assertThat(resumed.path("schemaHash").asText()).startsWith("sha256:");
    assertThat(resumed.toString()).doesNotContain("Anna","Bianchi","headerConfirmationRequired","WAIT_FOR_HUMAN");
    verify(storage,times(1)).put(any(),eq((long)bytes.length),eq(media));
  }

  @Test void d158_profileValuesRemainPrivateAfterPersistence()throws Exception{
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    String tenant="tenant-a",subject="human:profile-owner";
    byte[] bytes="code;nome;empty\n B;first-private; \nA ;second-private;\nB;last-private;\n"
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    UUID asset=(UUID)files.registerOwned(null,"object://staging/d084.csv",hashes.ofBytes(bytes),"text/csv",
        bytes.length,subject,"retention://30d",tenant).get("asset_id");
    UUID job=(UUID)files.requestProfile(asset,"d084-profile").get("jobId");
    var claim=files.claimProfile("d084-worker",java.time.Duration.ofSeconds(90),java.time.Instant.now()).orElseThrow();
    var completed=files.completeProfile(job,"d084-worker",((Number)claim.get("generation")).longValue(),bytes,"profile://samples/d084");
    UUID profile=(UUID)completed.get("resultRef");
    confirmCsv(files,asset,profile,tenant,subject);
    assertThat(completed).containsEntry("status","SUCCEEDED");

    var principal=new it.comune.trieste.ouf.authorization.PrincipalContext(subject,tenant,
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"mcp","1","issuer","aud",
        Set.of("ouf.managed-source.preview"),
        new it.comune.trieste.ouf.authorization.PrincipalContext.IdentityClaims(Set.of(),"1",Set.of(),null));
    var receipts=org.mockito.Mockito.mock(it.comune.trieste.ouf.onboarding.api.PermissionDelegationVerifier.class);
    String path="/api/internal/v1/onboarding/managed-file-mcp/preview";
    var request=new org.springframework.mock.web.MockHttpServletRequest("POST",path);
    byte[] selector=json.writeValueAsBytes(Map.of("Arguments",Map.of("assetId",asset,"profileId",profile)));
    org.mockito.Mockito.when(receipts.verifyManagedFile(null,path,"ouf.managed-source.preview",selector))
        .thenReturn(new it.comune.trieste.ouf.onboarding.api.PermissionDelegationVerifier.Delegated(principal,"preview"));
    var api=new it.comune.trieste.ouf.onboarding.api.ManagedFileMcpApi(receipts,files,json,null);
    var result=json.valueToTree(api.preview(selector,request));
    assertThat(result.path("columns").get(0).has("distinctValues")).isFalse();
    byte[] jobSelector=json.writeValueAsBytes(Map.of("Arguments",Map.of("assetId",asset,"jobId",job)));
    org.mockito.Mockito.when(receipts.verifyManagedFile(null,path,"ouf.managed-source.preview",jobSelector))
        .thenReturn(new it.comune.trieste.ouf.onboarding.api.PermissionDelegationVerifier.Delegated(principal,"profile-result"));
    assertThat(json.valueToTree(api.preview(jobSelector,request)).path("columns")).isEqualTo(result.path("columns"));
    assertThat(result.toString()).doesNotContain("distinctCount","redactedSample","candidateKeys");
    assertThat(json.valueToTree(files.preview(asset,profile)).at("/columns/1/distinctValues").asInt()).isEqualTo(3);
    assertThat(result.path("columns").get(1).has("distinctValues")).isFalse();
    assertThat(result.path("columns").get(2).has("distinctValues")).isFalse();
    assertThat(result.toString()).doesNotContain("first-private","second-private","last-private","distinct_cell_values");
    assertThat(json.valueToTree(files.previewColumns(asset,profile,tenant,subject,null,0,1,null)).path("columns").get(0).path("distinctValues"))
        .isEqualTo(com.fasterxml.jackson.databind.node.MissingNode.getInstance());
    assertThatThrownBy(()->files.previewProfile(asset,profile,"tenant-b",subject)).hasMessageContaining("scope");
    assertThatThrownBy(()->files.requireTenantOwner(asset,"tenant-b",subject)).hasMessageContaining("scope");
    assertThatThrownBy(()->files.requireOwner(asset,"human:other")).hasMessageContaining("owned");

    // A writer using the predecessor's column set can still append a profile after V44.
    UUID legacyProfile=UUID.randomUUID();
    assertThat(db.sql("""
        insert into ouf_onboarding.file_profile
          (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample)
        select :legacy,asset_id,version+1,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample
        from ouf_onboarding.file_profile where profile_id=:current
        """).param("legacy",legacyProfile).param("current",profile).update()).isEqualTo(1);
    byte[] legacySelector=json.writeValueAsBytes(Map.of("Arguments",Map.of("assetId",asset,"profileId",legacyProfile)));
    org.mockito.Mockito.when(receipts.verifyManagedFile(null,path,"ouf.managed-source.preview",legacySelector))
        .thenReturn(new it.comune.trieste.ouf.onboarding.api.PermissionDelegationVerifier.Delegated(principal,"preview"));
    var retained=json.valueToTree(api.preview(legacySelector,request)).path("columns").get(0);
    assertThat(retained.has("distinctValues")).isFalse();
    assertThat(retained.has("distinctCount")).isFalse();
    assertThat(json.valueToTree(files.preview(asset,legacyProfile)).at("/columns/0/distinctValues").asInt()).isEqualTo(2);
  }
  @Test void d084_35_wideProfilesReturnCompleteByteBoundColumnPages()throws Exception{
    var csv=new StringBuilder("a;b;c;d;e\n");
    for(int i=1000;i<3000;i++){
      String value="p".repeat(124)+i;
      csv.append(String.join(";",Collections.nCopies(5,value))).append('\n');
    }
    byte[] bytes=csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    String subject="human:wide",tenant="tenant-wide";
    UUID asset=(UUID)files.registerOwned(null,"object://staging/d084-wide.csv",hashes.ofBytes(bytes),"text/csv",
        bytes.length,subject,"retention://30d",tenant).get("asset_id");
    UUID profile=(UUID)files.profile(asset,bytes,"profile://samples/d084-wide").get("profile_id");
    confirmCsv(files,asset,profile,tenant,subject);
    var full=bounded(preview(tenant,subject,Map.of("assetId",asset,"profileId",profile)));
    assertThat(full.path("columns").size()).isEqualTo(5);
    assertThat(full.path("allowedActions").toString()).doesNotContain("READ_DISTINCT_VALUES");
    var retained=json.valueToTree(files.preview(asset,profile));
    var columns=new ArrayList<String>();
    Integer offset=0;
    do {
      var page=bounded(preview(tenant,subject,Map.of("view","COLUMNS","assetId",asset,"profileId",profile,"offset",offset,"limit",2)));
      assertThat(page.path("offset").asInt()).isEqualTo(offset);
      assertThat(page.path("columns").size()).isBetween(1,2);
      assertThat(page.path("schemaHash")).isEqualTo(full.path("schemaHash"));
      for(var column:page.path("columns")){
        columns.add(column.path("name").asText());
        assertThat(column.has("distinctValuesComplete")).isFalse();
        assertThat(column.has("distinctCount")).isFalse();
        assertThat(retained.path("columns").get(columns.size()-1).path("distinctValues").asInt()).isEqualTo(2_000);
        assertThat(column.has("distinctValues")).isFalse();
      }
      if (page.path("hasMore").asBoolean()) {
        int next=page.path("nextOffset").asInt();
        assertThat(next).isEqualTo(offset+page.path("columns").size()).isLessThan(5);
        offset=next;
      } else {
        assertThat(page.path("nextOffset").isNull()).isTrue();
        offset=null;
      }
    }while(offset!=null);
    assertThat(columns).containsExactly("a","b","c","d","e");
  }
  @Test void d158_httpPreviewSuppressesEscapedValuesAndRejectsLegacyCursors()throws Exception{
    var expected=IntStream.range(1000,3000).mapToObj(i->"X"+"\u0001".repeat(120)+"\\\"\uD83D\uDE00"+i).toList();
    assertThat(json.writeValueAsBytes(expected).length).isGreaterThan(PREVIEW_BUDGET);
    byte[] csv=("code,other\n"+String.join("\n",expected.stream().map(v->"\""+v.replace("\"","\"\"")+"\",z").toList())+"\n")
        .getBytes(StandardCharsets.UTF_8);
    String tenant="tenant-a",subject="human:large-column";
    UUID asset=(UUID)files.registerOwned(null,"object://fixture/escaped.csv",hashes.ofBytes(csv),"text/csv",
        csv.length,subject,"retention://30d",tenant).get("asset_id");
    UUID job=(UUID)files.requestProfile(asset,"escaped-job").get("jobId");
    var claim=files.claimProfile("escaped-worker",java.time.Duration.ofSeconds(90),java.time.Instant.now()).orElseThrow();
    UUID profile=(UUID)files.completeProfile(job,"escaped-worker",((Number)claim.get("generation")).longValue(),csv,
        "profile://samples/escaped").get("resultRef");
    confirmCsv(files,asset,profile,tenant,subject);
    var profileBody=bounded(preview(tenant,subject,Map.of("assetId",asset,"profileId",profile)));
    var jobBody=bounded(preview(tenant,subject,Map.of("assetId",asset,"jobId",job)));
    var pageBody=bounded(preview(tenant,subject,Map.of("view","COLUMNS","assetId",asset,"profileId",profile,"limit",1)));
    assertThat(profileBody.path("assetId").asText()).isEqualTo(asset.toString());
    assertThat(profileBody.path("profileId").asText()).isEqualTo(profile.toString());
    assertThat(profileBody.path("profileVersion").asInt()).isEqualTo(1);
    assertThat(profileBody.path("format").asText()).isEqualTo("CSV");
    var retained=json.valueToTree(files.preview(asset,profile));
    assertThat(retained.path("metadata").path("rows").asInt()).isEqualTo(expected.size());
    assertThat(retained.path("candidateKeys").toString()).isEqualTo("[\"code\"]");
    assertThat(retained.path("identityProposal").path("strategy").asText()).isEqualTo("NATIVE_KEY");
    assertThat(retained.path("recordModel").asText()).isEqualTo("ONE_ROW_ONE_SOURCE_OBJECT");
    assertThat(retained.path("proposalStatus").asText()).isEqualTo("PENDING_HUMAN_REVIEW");
    assertThat(profileBody.path("recordModel").asText()).isEqualTo("ONE_ROW_ONE_SOURCE_OBJECT");
    assertThat(profileBody.toString()).doesNotContain("candidateKeys","identityProposal","proposalStatus","\"rows\"");
    assertThat(profileBody.has("redactedSample")).isFalse();
    assertThat(jobBody.path("jobId").asText()).isEqualTo(job.toString());
    assertThat(jobBody.path("resultRef").asText()).isEqualTo(profile.toString());
    assertThat(jobBody.has("errorCode")).isFalse();
    assertThat(pageBody.path("nextOffset").asInt()).isEqualTo(1);
    assertThat(pageBody.path("hasMore").asBoolean()).isTrue();

    for (var initial : List.of(profileBody,jobBody,pageBody)) {
      assertThat(initial.path("allowedActions").toString()).doesNotContain("READ_DISTINCT_VALUES");
      var slice=initial.path("columns").get(0);
      assertThat(slice.has("distinctValuesComplete")).isFalse();
      assertThat(slice.has("distinctValues")).isFalse();
      assertThat(slice.path("name").asText()).isEqualTo("code");
      assertThat(slice.has("distinctCount")).isFalse();
      assertThat(retained.at("/columns/0/distinctValues").asInt()).isEqualTo(expected.size());
      assertThat(slice.path("dataType").asText()).isEqualTo("STRING");
      assertThat(slice.has("distinctValuesCursor")).isFalse();
    }

    String cursor="retired";
    UUID otherProfile=(UUID)files.profile(asset,csv,"profile://samples/other").get("profile_id");
    for(var args:List.of(
        Map.of("view","COLUMNS","assetId",asset,"profileId",profile,"distinctValuesCursor",(cursor.startsWith("A")?"B":"A")+cursor.substring(1)),
        Map.of("view","COLUMNS","assetId",asset,"profileId",otherProfile,"distinctValuesCursor",cursor),
        Map.of("view","COLUMNS","assetId",asset,"profileId",profile,"distinctValuesCursor",cursor,"offset",0),
        Map.of("view","COLUMNS","assetId",asset,"profileId",profile,"distinctValuesCursor",123))) {
      preview(tenant,subject,args).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("ONB_DISTINCT_VALUES_CURSOR_INVALID"));
    }
    preview(tenant,subject,Map.of("assetId",asset,"profileId",profile,"distinctValuesCursor",cursor))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ONB_DISTINCT_VALUES_CURSOR_INVALID"));
    preview("tenant-b",subject,Map.of("view","COLUMNS","assetId",asset,"profileId",profile))
        .andExpect(status().isForbidden());
  }

  private ResultActions preview(String tenant,String subject,Map<String,?> args)throws Exception{
    var principal=new PrincipalContext(subject,tenant,PrincipalContext.ActorType.HUMAN,"mcp","1","issuer","aud",Set.of(PREVIEW_CAP));
    when(previewReceipts.verifyManagedFile(eq("fixture"),eq(PREVIEW),eq(PREVIEW_CAP),any(byte[].class)))
        .thenReturn(new PermissionDelegationVerifier.Delegated(principal,"preview"));
    return http.perform(post(PREVIEW).contentType(MediaType.APPLICATION_JSON)
        .header("X-OUF-Managed-File-Receipt","fixture").content(json.writeValueAsBytes(Map.of("Arguments",args))));
  }

  private JsonNode bounded(ResultActions result)throws Exception{
    byte[] body=result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
    assertThat(body.length).isLessThanOrEqualTo(PREVIEW_BUDGET);
    return json.readTree(body);
  }
  @Autowired ManagedFileService files; @Autowired OnboardingService onboarding; @Autowired CanonicalHash hashes; @Autowired JdbcClient db;
  @BeforeEach void clean() {
    db.sql("truncate table ouf_onboarding.audit_event,ouf_onboarding.consumer_compatibility_attestation,ouf_onboarding.approval_decision,ouf_onboarding.approval_challenge,ouf_onboarding.published_configuration,ouf_onboarding.file_profile_job,ouf_onboarding.onboarding_version,ouf_onboarding.file_profile,ouf_onboarding.managed_file_asset,ouf_onboarding.source restart identity cascade").update();
  }
  @Test @SuppressWarnings("unchecked") void immutablePagesAndOneDraftContainAll1024Properties() {
    byte[] csv=ManagedWideProfileTest.csv(1024,3,"value");
    UUID asset=(UUID)files.registerOwned(null,"object://staging/wide.csv",hashes.ofBytes(csv),"text/csv",csv.length,"human:wide","retention://30d","tenant-wide").get("asset_id");
    UUID profile=(UUID)files.profile(asset,csv,"profile://samples/wide").get("profile_id");
    confirmCsv(files,asset,profile,"tenant-wide","human:wide");
    var names=new LinkedHashSet<String>();String schemaHash=null;
    for(int offset=0;offset<1024;offset+=128) {
      var page=files.previewColumns(asset,profile,"tenant-wide","human:wide",null,offset,128,null);
      assertThat(page).containsEntry("columnCount",1024).containsEntry("offset",offset).containsEntry("hasMore",offset+128<1024);
      assertThat(page).doesNotContainKeys("redactedSample","staging_ref","sample_ref");
      if(schemaHash==null)schemaHash=(String)page.get("schemaHash");else assertThat(page.get("schemaHash")).isEqualTo(schemaHash);
      for(var column:(List<Map<String,Object>>)page.get("columns"))assertThat(names.add((String)column.get("name"))).isTrue();
    }
    assertThat(names).hasSize(1024).contains("campo_0","campo_1023");
    assertThatThrownBy(()->files.previewColumns(asset,profile,"tenant-wide","human:wide",null,1024,128,null)).hasMessageContaining("Invalid");
    assertThatThrownBy(()->files.previewColumns(asset,profile,"tenant-wide","human:wide",null,0,129,null)).hasMessageContaining("Invalid");
    var fields=names.stream().map(n->new ManagedFileService.FieldDecision(n,"INCLUDE","RESTRICTED","https://example.org/"+n,"IDENTITY",null,null,null)).toList();
    var human=new OnboardingService.Actor("human:wide","HUMAN_USER");
    var draft=files.onboardIdempotent(asset,profile,"wide-test","Synthetic 1024-column object","Synthetic",
        "https://example.org/Entity",List.of("synthetic@1"),List.of(),fields,null,human,"wide-1","wide-create-1");
    var replay=files.onboardIdempotent(asset,profile,"wide-test","Synthetic 1024-column object","Synthetic",
        "https://example.org/Entity",List.of("synthetic@1"),List.of(),fields,null,human,"wide-2","wide-create-1");
    assertThat(replay).isEqualTo(draft);
    var stored=onboarding.version("wide-test",(UUID)draft.get("onboardingVersionId"));
    var configuration=(Map<String,Object>)stored.get("configuration");
    var mapping=(Map<String,Object>)configuration.get("semanticMapping");
    assertThat((List<?>)mapping.get("propertyMappings")).hasSize(1024);
    assertThat(db.sql("select count(*) from ouf_onboarding.onboarding_version where source_id='wide-test'").query(Long.class).single()).isEqualTo(1L);
  }
  private static String required(String name) {String value=System.getenv(name);if(value==null)throw new IllegalStateException(name);return value;}
}
