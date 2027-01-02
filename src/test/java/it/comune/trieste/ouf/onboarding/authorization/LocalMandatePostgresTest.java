package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import static it.comune.trieste.ouf.onboarding.authorization.LocalMandatePolicyTest.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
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
    confirmCsv(files,asset,profile,tenant,subject);
  }

  @Test void explicitConfirmationCannotBeReplacedByRecognisingTheColumnName() {
    assertThat(db.sql("update ouf_onboarding.managed_file_asset set confirmed_header_hash=? where asset_id=?")
        .param(hashes.of(java.util.List.of("other"))).param(asset).update()).isOne();
    var page=files.previewColumns(asset,profile,"city","alice",null,0,1,null);
    assertThat(page).containsEntry("headerConfirmationRequired",true).doesNotContainKey("schemaHash");
    assertThat(page.get("columns").toString()).doesNotContain("name=");
  }

  @AfterEach void close() { if (fixture!=null) fixture.close(); }

  private AnalysisMandateRegistry replica() {
    var clock = new MandateClock(System::currentTimeMillis,System::nanoTime,now -> synced.get(),2000,10000);
    var local = new LocalMandateRights(fixture.settings,fixture.iam,clock,policies,hashes);
    return new AnalysisMandateRegistry(db,transactions,fixture.settings,local,policies,hashes,api,files,false);
  }

  private static String random() { return UUID.randomUUID().toString(); }

  @Test void newConversationFindsAndRevokesWithNoPlanOrPreviousSession() throws Exception {
    var started=issue();
    var certificate=mock(X509Certificate.class);
    byte[] der={4,5,6};
    when(certificate.getEncoded()).thenReturn(der);
    var s=fixture.settings;
    var settings=new AnalysisMandateSettings(s.installation(),s.issuer(),s.mcpWorkload(),s.thsClient(),
        hashes.ofBytes(der).substring(7),null,null,s.clockSkewMs(),s.mode(),s.local());
    var registry=replica();
    var controller=BeanUtils.instantiateClass(AnalysisMandateApi.class.getDeclaredConstructor(
        AnalysisMandateSettings.class,AnalysisMandateRegistry.class,ObjectMapper.class),settings,registry,json);
    org.springframework.test.util.ReflectionTestUtils.setField(controller,"recovery",
        new MandateRecovery(settings,fixture.iam,db,registry));
    var mvc=MockMvcBuilders.standaloneSetup(controller).build();
    String path="/api/internal/v1/authorization/analysis-mandates/";
    java.util.function.Function<String,org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder> call=
        action->post(path+action).secure(true).requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{certificate})
            .header("Authorization","Bearer holder").contentType("application/json");
    mvc.perform(post(path+"mine").contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
    mvc.perform(call.apply("mine").content("{\"subject\":\"alice\"}")).andExpect(status().isBadRequest());
    var body=mvc.perform(call.apply("mine").content("{}")).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsByteArray();
    var selected=json.readTree(body).required("items").findParents("id").stream()
        .filter(row->profile.toString().equals(row.path("profileId").asText())).findFirst().orElseThrow();
    var command=new Revoke(selected.get("id").asText(),selected.get("generation").longValue(),
        selected.get("version").longValue(),random());
    mvc.perform(call.apply("revoke").content(json.writeValueAsBytes(command)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("REVOKED"));
    assertThat(outcome(started)).isEqualTo("MANDATE_REVOKED");
    assertThat(mvc.perform(call.apply("mine").content("{}")).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString()).doesNotContain(command.mandateRef());
  }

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
        AnalysisMandateSettings.class,AnalysisMandateRegistry.class,ObjectMapper.class),
        settings,replica(),json);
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
    assertThatThrownBy(() -> replica().admit(request)).hasMessage("CURRENT_RIGHTS_DENIED");
  }

  // A mandate and the versions of the policy (task 434).

  private void publish(int version, java.util.function.UnaryOperator<List<Grant>> change) {
    var base = bundle(policy,version,Instant.now());
    policies.publishAndActivate(new PolicyBundle(policy,version,base.publishedAt(),base.capabilities(),
        change.apply(new java.util.ArrayList<>(base.grants()))),"test");
  }

  private static final String STATUS = "ouf.semantic.discovery.status";

  private static Grant grant(String id, String subject, GrantConstraints constraints) {
    return new Grant(id,STATUS,"city",subject,null,null,Instant.now().minusSeconds(60),Instant.now().plusSeconds(900),constraints);
  }

  private static GrantConstraints role(String effect, String role) {
    return new GrantConstraints(effect,role,null,null,null,null,null,null,null,null);
  }

  private static List<Grant> with(List<Grant> grants, Grant... more) {
    grants.addAll(List.of(more));
    return grants;
  }

  private static List<Grant> without(List<Grant> grants) {
    grants.removeIf(g -> g.capabilityId().equals(STATUS));
    return grants;
  }

  private String outcome(View v) {
    try { replica().admit(admit(v)); return "ADMITTED"; }
    catch (Failure denied) { return denied.error.name(); }
  }

  private String epoch(int version) { return HASH.of(List.of(policy,version)).substring(7); }

  @Test void grantsOfOthersNewNamesAndNewDatesKeepTheMandate() {
    publish(2,grants -> with(grants,grant("clerks",null,role("ALLOW","clerk")),grant("no-guests",null,role("DENY","guest"))));
    // The mandate is issued under version 2, with the grants of two roles that Alice does not hold.
    String opening = epoch(2);
    long now = System.currentTimeMillis();
    String key = random();
    var v = replica().issue(new Issue(analysis,asset.toString(),profile.toString(),schema,fixture.settings.issuer(),
        "city","alice","plan","mcp",random(),key,key,opening,SCOPES,1,0L,null,
        new Proof("HUMAN","BATCH_V1","FIRST_ROUND",now-10000,now,now+30000,"mfa",List.of("otp")),null));
    var request = new Admit(v.mandateRef(),1,1,analysis,"mcp",opening,"semantic.discovery.status","d".repeat(64),
        random(),random(),random());
    var before = replica().admit(request).receiptContext();
    // Same rights for Alice under other names. The grants of the other roles go away and Bob gets one.
    publish(3,grants -> {
      var renamed = new java.util.ArrayList<Grant>();
      for (var g : grants) renamed.add(new Grant("new-"+g.grantId(),g.capabilityId(),g.tenantId(),g.subjectId(),null,null,
          g.validFrom().plusSeconds(1),g.validUntil().plusSeconds(100),null));
      return with(renamed,grant("bob","bob",null),grant("no-visitors",null,role("DENY","visitor")));
    });
    var admission = replica().admit(new Admit(v.mandateRef(),1,1,analysis,"mcp",opening,"semantic.discovery.status",
        "d".repeat(64),random(),random(),random()));
    assertThat(admission.view()).isEqualTo(v);
    // The receipt carries the fingerprint of the rights read now, the audit the version that decided.
    assertThat(admission.receiptContext().decisionRef()).startsWith("mandate:").isNotEqualTo(before.decisionRef());
    assertThat(admission.receiptContext().scope()).isEqualTo(before.scope());
    assertThat(admission.receiptContext().roles()).isEqualTo(before.roles());
    assertThat(db.sql("""
        select policy_epoch from ouf_authorization.analysis_mandate_audit where analysis_id=? and outcome='ADMITTED' order by event_id
        """).param(analysis).query(String.class).list()).containsExactly(opening,epoch(3));
    assertThat(db.sql("select policy_epoch from ouf_authorization.analysis_mandate where analysis_id=?")
        .param(analysis).query(String.class).single()).isEqualTo(opening);
  }

  @Test void aReducedOrForbiddenRightStopsAndOnlyItsReturnResumes() {
    var v = issue();
    int version = 1;
    var mfa = new GrantConstraints("ALLOW",null,null,null,null,null,null,"mfa",null,null);
    var elsewhere = new GrantConstraints("DENY",null,null,"another-analysis",null,null,null,null,null,null);
    var cases = new java.util.LinkedHashMap<String,java.util.Map.Entry<String,java.util.function.UnaryOperator<List<Grant>>>>();
    cases.put("removed",java.util.Map.entry("CURRENT_RIGHTS_DENIED",g -> without(g)));
    cases.put("of another person",java.util.Map.entry("CURRENT_RIGHTS_DENIED",g -> with(without(g),grant("bob","bob",null))));
    cases.put("of a role not held",java.util.Map.entry("CURRENT_RIGHTS_DENIED",g -> with(without(g),grant("clerk",null,role("ALLOW","clerk")))));
    cases.put("forbidden",java.util.Map.entry("CURRENT_RIGHTS_DENIED",g -> with(g,grant("stop",null,role("DENY","staff")))));
    cases.put("with a new condition",java.util.Map.entry("RIGHTS_CHANGED",g -> with(without(g),grant("mfa","alice",mfa))));
    cases.put("forbidden elsewhere",java.util.Map.entry("RIGHTS_CHANGED",g -> with(g,grant("stop","alice",elsewhere))));
    for (var c : cases.entrySet()) {
      publish(++version,c.getValue().getValue());
      assertThat(outcome(v)).as(c.getKey()).isEqualTo(c.getValue().getKey());
      publish(++version,g -> g);
      assertThat(outcome(v)).as("after "+c.getKey()).isEqualTo("ADMITTED");
    }
    // The calls made in between stay denied: each one was decided when it was made.
    assertThat(db.sql("select outcome||'/'||reason from ouf_authorization.analysis_mandate_audit where analysis_id=? and operation is not null order by event_id")
        .param(analysis).query(String.class).list())
        .containsExactlyElementsOf(cases.values().stream().flatMap(c -> java.util.stream.Stream.of("DENIED/"+c.getKey(),
            "ADMITTED/CURRENT_RIGHTS_VERIFIED")).toList());
    // Denials too name the version that decided.
    assertThat(db.sql("select policy_epoch from ouf_authorization.analysis_mandate_audit where analysis_id=? and operation is not null order by event_id")
        .param(analysis).query(String.class).list())
        .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(2,version).mapToObj(this::epoch).toList());
  }

  @Test void aRightAddedLaterNeverAdmitsWhatTheOldOneWouldRefuse() throws Exception {
    // The proof is ten seconds old and the grant wants one of at most thirteen.
    var recent = new GrantConstraints("ALLOW",null,null,null,null,null,null,null,null,13L);
    publish(1000,g -> with(without(g),grant("recent","alice",recent)));
    long now = System.currentTimeMillis();
    String key = random(), opening = epoch(1000);
    var v = replica().issue(new Issue(analysis,asset.toString(),profile.toString(),schema,fixture.settings.issuer(),
        "city","alice","plan","mcp",random(),key,key,opening,SCOPES,1,0L,null,
        new Proof("HUMAN","BATCH_V1","FIRST_ROUND",now-10000,now,now+30000,"mfa",List.of("otp")),null));
    publish(1001,g -> with(without(g),grant("recent-2","alice",recent),grant("always","alice",null)));
    java.util.function.Supplier<String> call = () -> {
      try {
        replica().admit(new Admit(v.mandateRef(),1,1,analysis,"mcp",opening,"semantic.discovery.status","d".repeat(64),
            random(),random(),random()));
        return "ADMITTED";
      } catch (Failure denied) { return denied.error.name(); }
    };
    if (System.currentTimeMillis() < now+2500) assertThat(call.get()).isEqualTo("ADMITTED");
    Thread.sleep(Math.max(0,now+3200-System.currentTimeMillis()));
    assertThat(call.get()).isEqualTo("RIGHTS_CHANGED");
  }

  @Test void aProhibitionOfTheRecordedVersionStillCountsWhenItIsWithdrawn() throws Exception {
    long from = System.currentTimeMillis()+6000;
    publish(1000,g -> with(g,new Grant("soon",STATUS,"city","alice",null,null,Instant.ofEpochMilli(from),
        Instant.ofEpochMilli(from+600000),new GrantConstraints("DENY",null,null,null,null,null,null,null,null,null))));
    long now = System.currentTimeMillis();
    String key = random(), opening = epoch(1000);
    var v = replica().issue(new Issue(analysis,asset.toString(),profile.toString(),schema,fixture.settings.issuer(),
        "city","alice","plan","mcp",random(),key,key,opening,SCOPES,1,0L,null,
        new Proof("HUMAN","BATCH_V1","FIRST_ROUND",now-10000,now,now+30000,"mfa",List.of("otp")),null));
    publish(1001,g -> g);
    Thread.sleep(Math.max(0,from+500-System.currentTimeMillis()));
    assertThatThrownBy(() -> replica().admit(new Admit(v.mandateRef(),1,1,analysis,"mcp",opening,
        "semantic.discovery.status","d".repeat(64),random(),random(),random()))).hasMessage("RIGHTS_CHANGED");
  }

  @Test void identityConsentStateAndUnknownVersionsStillStopAfterAChange() {
    var v = issue();
    publish(2,g -> g);
    assertThat(outcome(v)).isEqualTo("ADMITTED");
    fixture.roles="[{\"name\":\"staff\"}]";
    assertThat(outcome(v)).isEqualTo("RIGHTS_CHANGED");
    fixture.roles="[{\"name\":\"staff\"},{\"name\":\"reader\"},{\"name\":\"clerk\"}]";
    assertThat(outcome(v)).isEqualTo("RIGHTS_CHANGED");
    fixture.roles="[{\"name\":\"staff\"},{\"name\":\"reader\"}]";
    fixture.enabled=false;
    assertThat(outcome(v)).isEqualTo("PRINCIPAL_INACTIVE");
    fixture.enabled=true;
    for (var wrong : List.of(new Admit(v.mandateRef(),1,1,analysis,"other",epoch,"semantic.discovery.status","d".repeat(64),random(),random(),random()),
        new Admit(v.mandateRef(),1,1,analysis,"mcp",epoch(2),"semantic.discovery.status","d".repeat(64),random(),random(),random())))
      assertThatThrownBy(() -> replica().admit(wrong)).hasMessage(wrong.workload().equals("other") ? "MANDATE_BINDING_MISMATCH" : "POLICY_EPOCH_CHANGED");
    String recorded = db.sql("select policy_bundle_hash from ouf_authorization.analysis_mandate where analysis_id=?")
        .param(analysis).query(String.class).single();
    var set = "update ouf_authorization.analysis_mandate set policy_bundle_hash=? where analysis_id=?";
    db.sql(set).param("e".repeat(64)).param(analysis).update();
    assertThat(outcome(v)).isEqualTo("POLICY_CHANGED");
    // An archived version whose content no longer matches its fingerprint proves nothing.
    String broken = random(), forged = HASH.of(random());
    db.sql("""
        insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
        select ?,version,published_at,published_by,?,jsonb_set(bundle_payload,'{bundleId}',to_jsonb(cast(? as text)))
        from ouf_authorization.policy_bundle where bundle_id=? and version=1
        """).param(broken).param(forged).param(broken).param(policy).update();
    db.sql(set).param(forged.substring(7)).param(analysis).update();
    assertThat(outcome(v)).isEqualTo("POLICY_CHANGED");
    db.sql(set).param(recorded).param(analysis).update();
    assertThat(outcome(v)).isEqualTo("ADMITTED");
    replica().revoke(new Revoke(v.mandateRef(),1,1,random()),"Bearer holder");
    publish(3,g -> g);
    assertThat(outcome(v)).isEqualTo("MANDATE_REVOKED");
  }

  @Test void onlyARenewalMayNameAnEarlierVersion() {
    publish(2,g -> g);
    // Nobody consented to anything under version 1: there are no rights to compare with.
    assertThatThrownBy(this::issue).hasMessage("POLICY_EPOCH_CHANGED");
    policies.activate(policy,1);
    String start = random(), key = random();
    java.util.function.BiFunction<Integer,View,Issue> plan = (generation,previous) -> {
      long now = System.currentTimeMillis();
      return new Issue(analysis,asset.toString(),profile.toString(),schema,fixture.settings.issuer(),"city","alice","plan","mcp",
          start,key,generation==1 ? key : random(),epoch,SCOPES,generation,previous==null ? 0L : previous.version(),
          previous==null ? null : previous.mandateRef(),
          new Proof("HUMAN","BATCH_V1","FIRST_ROUND",previous==null ? now-10000 : now,now,now+30000,"mfa",List.of("otp")),null);
    };
    var first = replica().issue(plan.apply(1,null));
    publish(3,g -> g);
    var closed = replica().revoke(new Revoke(first.mandateRef(),1,1,random()),"Bearer holder");
    publish(4,g -> without(g));
    assertThatThrownBy(() -> replica().issue(plan.apply(2,closed))).hasMessage("CURRENT_RIGHTS_DENIED");
    publish(5,g -> with(without(g),grant("mfa","alice",new GrantConstraints("ALLOW",null,null,null,null,null,null,"mfa",null,null))));
    assertThatThrownBy(() -> replica().issue(plan.apply(2,closed))).hasMessage("RIGHTS_CHANGED");
    publish(6,g -> g);
    var second = replica().issue(plan.apply(2,closed));
    var again = new Admit(second.mandateRef(),2,1,analysis,"mcp",epoch,"semantic.discovery.status","d".repeat(64),random(),random(),random());
    assertThat(replica().admit(again).view().generation()).isEqualTo(2);
    publish(7,g -> g);
    assertThat(replica().admit(again).view().generation()).isEqualTo(2);
    publish(8,g -> without(g));
    assertThatThrownBy(() -> replica().admit(again)).hasMessage("CURRENT_RIGHTS_DENIED");
  }

  @Test void anActivationInProgressDecidesTheCallThatWaitsForIt() throws Exception {
    var v = issue();
    publish(2,g -> g);
    assertThat(outcome(v)).isEqualTo("ADMITTED");
    var activated = new CountDownLatch(1);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var activation = pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).execute(s -> {
        publish(3,g -> without(g));
        activated.countDown();
        try { Thread.sleep(700); } catch (InterruptedException e) { throw new AssertionError(e); }
        return true;
      }));
      assertThat(activated.await(5,TimeUnit.SECONDS)).isTrue();
      assertThat(outcome(v)).isEqualTo("CURRENT_RIGHTS_DENIED");
      assertThat(activation.get(5,TimeUnit.SECONDS)).isTrue();
    }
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
    var third = new AnalysisMandateRegistry(db,transactions,fixture.settings,local,policies,hashes,api,files,false);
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
