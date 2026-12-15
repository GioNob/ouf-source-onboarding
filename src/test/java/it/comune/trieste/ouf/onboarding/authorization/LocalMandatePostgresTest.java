package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import static it.comune.trieste.ouf.onboarding.authorization.LocalMandatePolicyTest.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.api.AnalysisMandateApi;
import java.security.cert.X509Certificate;
import org.springframework.beans.BeanUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.application.SourceApiService;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(properties = "ouf.authorization.ths.public-origin=https://ths.invalid")
class LocalMandatePostgresTest {
  @DynamicPropertySource
  static void database(DynamicPropertyRegistry props) {
    props.add("spring.datasource.url", () -> System.getenv("OUF_ONB_DB_URL"));
    props.add("spring.datasource.username", () -> System.getenv("OUF_ONB_DB_USER"));
    props.add("spring.datasource.password", () -> System.getenv("OUF_ONB_DB_PASSWORD"));
  }

  @Autowired JdbcClient db;
  @Autowired ObjectMapper json;
  @Autowired AuthorizationPolicyRegistry policies;
  @Autowired PlatformTransactionManager transactions;
  @Autowired SourceApiService api;
  @Autowired ManagedFileService files;
  @Autowired CanonicalHash hashes;
  @TempDir Path temp;
  KeycloakMandateIamTest.Fixture fixture;
  final AtomicBoolean synced = new AtomicBoolean(true);
  final String policy = random();
  final String epoch = HASH.of(List.of(policy,1)).substring(7);
  final String analysis = HASH.of(random()).substring(7);
  final UUID asset = UUID.randomUUID(), profile = UUID.randomUUID();
  String schema;

  @BeforeEach void setup() throws Exception {
    policies.publishAndActivate(bundle(policy,1,Instant.now()),"test");
    fixture = new KeycloakMandateIamTest.Fixture(temp,"ouf");
    retain(asset,profile,"city","alice");
    schema = files.previewColumns(asset,profile,"city","alice",null,0,1,null).get("schemaHash").toString().substring(7);
  }

  private void retain(UUID asset, UUID profile, String tenant, String subject) {
    db.sql("""
        insert into ouf_onboarding.managed_file_asset(asset_id,staging_ref,content_hash,media_type,
          size_bytes,uploaded_by,retention_ref,tenant_id,status)
        values(?,?,?,'text/csv',5,?,'retention://fixture',?,'PROFILED')
        """).param(asset).param("object://staging/"+asset).param(hashes.ofBytes("id\n1\n".getBytes()))
        .param(subject).param(tenant).update();
    db.sql("""
        insert into ouf_onboarding.file_profile(profile_id,asset_id,version,format,metadata,inferred_schema,
          candidate_keys,sample_ref,redacted_sample)
        values(?,?,1,'CSV','{"delimiter":",","encoding":"UTF-8","headerRow":1,"rows":1,"columns":1}',
          '[{"name":"id","dataType":"LONG","nullable":false,"distinctValues":1}]',
          '["id"]','object://samples/fixture','[{"id":"1"}]')
        """).param(profile).param(asset).update();
  }

  @AfterEach void close() { if (fixture!=null) fixture.close(); }

  private AnalysisMandateRegistry replica() {
    var clock = new MandateClock(System::currentTimeMillis,System::nanoTime,now -> synced.get(),2000,10000);
    var local = new LocalMandateRights(fixture.settings,fixture.iam,clock,policies,hashes);
    return new AnalysisMandateRegistry(db,transactions,fixture.settings,local,hashes,api,files,false);
  }

  private static String random() { return UUID.randomUUID().toString(); }

  private View issue() {
    return issue(asset.toString(),profile.toString(),schema);
  }

  private View issue(String assetId,String profileId,String hash) {
    long now = System.currentTimeMillis();
    String key = random();
    var proof = new Proof("HUMAN","BATCH_V1","FIRST_ROUND",now-10000,now,now+30000,"mfa",List.of("otp"));
    return replica().issue(new Issue(analysis,assetId,profileId,hash,fixture.settings.issuer(),
        "city","alice","plan","mcp",random(),key,key,epoch,SCOPES,1,0L,null,proof,null));
  }

  private Admit admit(View v) {
    return new Admit(v.mandateRef(),1,1,analysis,"mcp",epoch,"semantic.discovery.status","d".repeat(64),
        random(),random(),random());
  }

  @Test void retainedFileMustMatchAtIssueAndAtEachAdmission() {
    assertThatThrownBy(() -> issue(asset.toString(),random(),schema)).hasMessage("CURRENT_RIGHTS_DENIED");
    var second = UUID.randomUUID();
    retain(second,UUID.randomUUID(),"city","alice");
    assertThatThrownBy(() -> issue(second.toString(),profile.toString(),schema)).hasMessage("CURRENT_RIGHTS_DENIED");
    assertThatThrownBy(() -> issue(asset.toString(),profile.toString(),"c".repeat(64))).hasMessage("CURRENT_RIGHTS_DENIED");
    for (var identity : List.of(List.of("other","alice"),List.of("city","bob"))) {
      var otherAsset = UUID.randomUUID();
      var otherProfile = UUID.randomUUID();
      retain(otherAsset,otherProfile,identity.getFirst(),identity.getLast());
      assertThatThrownBy(() -> issue(otherAsset.toString(),otherProfile.toString(),schema)).hasMessage("CURRENT_RIGHTS_DENIED");
    }
    var request = admit(issue());
    replica().admit(request);
    db.sql("update ouf_onboarding.managed_file_asset set status='QUARANTINED' where asset_id=?").param(asset).update();
    assertThatThrownBy(() -> replica().admit(request)).hasMessage("CURRENT_RIGHTS_DENIED");
  }

  @Test void missingActiveAndDigestMismatchCommitExactlyOneDenialPerCall() throws Exception {
    var v = issue();
    var certificate = mock(X509Certificate.class);
    byte[] der = {1,2,3};
    when(certificate.getEncoded()).thenReturn(der);
    var s = fixture.settings;
    var settings = new AnalysisMandateSettings(s.installation(),s.issuer(),s.mcpWorkload(),s.thsClient(),
        hashes.ofBytes(der).substring(7),null,null,s.clockSkewMs(),s.mode(),s.local());
    var controller = BeanUtils.instantiateClass(AnalysisMandateApi.class.getDeclaredConstructor(
        AnalysisMandateSettings.class,AnalysisMandateRegistry.class,ObjectMapper.class,CanonicalHash.class),
        settings,replica(),json,hashes);
    var mvc = MockMvcBuilders.standaloneSetup(controller).build();
    try {
      db.sql("delete from ouf_authorization.active_policy_bundle where singleton_key").update();
      for (var error : List.of(AnalysisMandate.Error.CURRENT_RIGHTS_UNAVAILABLE,AnalysisMandate.Error.POLICY_CHANGED)) {
        if (error == AnalysisMandate.Error.POLICY_CHANGED) {
          // A separate corrupt fixture preserves the immutability trigger on the original bundle.
          String broken = random();
          db.sql("""
              insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
              select ?,version,published_at,published_by,?,jsonb_set(bundle_payload,'{bundleId}',to_jsonb(cast(? as text)))
              from ouf_authorization.policy_bundle where bundle_id=? and version=1
              """).param(broken).param(hashes.of(random())).param(broken).param(policy).update();
          policies.activate(broken,1);
        }
        var request = admit(v);
        mvc.perform(post("/api/internal/v1/authorization/analysis-mandates/admit").secure(true)
                .requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{certificate})
                .contentType("application/json").content(json.writeValueAsBytes(request)))
            .andExpect(status().is(error == AnalysisMandate.Error.POLICY_CHANGED ? 403 : 503))
            .andExpect(jsonPath("$.code").value(error.name()));
        assertThat(db.sql("""
            select outcome || '/' || reason from ouf_authorization.analysis_mandate_audit
            where analysis_id=? and correlation_id=?
            """).param(analysis).param(UUID.fromString(request.correlationId())).query(String.class).list())
            .containsExactly("DENIED/"+error.name());
      }
    } finally { policies.activate(policy,1); }
  }

  @Test void restartConsentRoleChangeDisabledAndPolicyReplacement() {
    View v = issue();
    fixture.active=false; // original JWT no longer active
    var request = admit(v);
    var receipt = replica().admit(request).receiptContext();
    assertThat(receipt.acr()).isEqualTo("mfa");
    assertThat(receipt.roles()).containsExactly("reader","staff");
    fixture.roles="[{\"name\":\"staff\"}]";
    assertThatThrownBy(() -> replica().admit(request)).hasMessage("RIGHTS_CHANGED");
    fixture.enabled=false;
    assertThatThrownBy(() -> replica().admit(request)).hasMessage("PRINCIPAL_INACTIVE");
    fixture.enabled=true;
    fixture.roles="[{\"name\":\"staff\"},{\"name\":\"reader\"}]";
    policies.publishAndActivate(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
        policy,2,Instant.now(),List.of(),List.of()),"test");
    assertThatThrownBy(() -> replica().admit(request)).hasMessage("POLICY_EPOCH_CHANGED");
  }

  @Test void oldConsentAndUncertainExpiry() {
    View v = issue();
    db.sql("update ouf_authorization.analysis_mandate set acr=null,amr=null where analysis_id=?").param(analysis).update();
    assertThatThrownBy(() -> replica().admit(admit(v))).hasMessage("REAUTHENTICATION_REQUIRED");
    db.sql("update ouf_authorization.analysis_mandate set issued_at_ms=1,expires_at_ms=86400001 where analysis_id=?")
        .param(analysis).update();
    synced.set(false);
    var read = new Read(v.mandateRef(),1);
    assertThatThrownBy(() -> replica().read(read)).hasMessage("CLOCK_UNVERIFIED");
    assertThat(db.sql("select state from ouf_authorization.analysis_mandate where analysis_id=?")
        .param(analysis).query(String.class).single()).isEqualTo("ACTIVE");
    synced.set(true);
    assertThat(replica().read(read).state()).isEqualTo("EXPIRED");
  }

  @Test void ownerAndOperatorRaceWithAdmissionBeforeLocks() throws Exception {
    View v = issue();
    var first = replica();
    var second = replica();
    var fetched = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    MandateIam blocking = new MandateIam() {
      public Person current(String subject,String tenant,List<String> scope) {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        var result = fixture.iam.current(subject,tenant,scope);
        fetched.countDown();
        try { assertThat(resume.await(10,TimeUnit.SECONDS)).isTrue(); }
        catch (InterruptedException e) { throw new AssertionError(e); }
        return result;
      }
      public Authentication authenticate(String bearer) { throw new AssertionError(); }
    };
    var local = new LocalMandateRights(fixture.settings,blocking,
        new MandateClock(System::currentTimeMillis,System::nanoTime,now -> true,2000,10000),policies,hashes);
    var third = new AnalysisMandateRegistry(db,transactions,fixture.settings,local,hashes,api,files,false);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var pending = pool.submit(() -> third.admit(admit(v)));
      assertThat(fetched.await(5,TimeUnit.SECONDS)).isTrue();
      var barrier = new CyclicBarrier(2);
      var commands = List.of("holder","operator").stream().map(actor -> pool.submit(() -> {
        barrier.await(5,TimeUnit.SECONDS);
        try {
          return (actor.equals("holder") ? first : second)
              .revoke(new Revoke(v.mandateRef(),1,1,random()),"Bearer "+actor).state();
        } catch (Failure denied) { return denied.error.name(); }
      })).toList();
      try {
        assertThat(List.of(commands.getFirst().get(6,TimeUnit.SECONDS),commands.getLast().get(6,TimeUnit.SECONDS)))
            .containsExactlyInAnyOrder("REVOKED","MANDATE_VERSION_CHANGED");
      } finally { resume.countDown(); }
      assertThatThrownBy(pending::get).hasRootCauseMessage("MANDATE_REVOKED");
      assertThatThrownBy(() -> first.admit(admit(v))).hasMessage("MANDATE_REVOKED");
      assertThat(db.sql("select count(*) from ouf_authorization.analysis_mandate_audit where analysis_id=? and outcome='REVOKED'")
          .param(analysis).query(Long.class).single()).isEqualTo(1);
    }
  }
}
