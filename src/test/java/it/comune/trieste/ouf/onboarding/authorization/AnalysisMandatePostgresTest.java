package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.confirmCsv;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.CURRENT_RIGHTS_UNAVAILABLE;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.RIGHTS_EVIDENCE_INVALID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRights.Evidence;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "ouf.authorization.analysis-mandate.enabled=true",
    "ouf.authorization.ths.public-origin=https://ths.invalid",
    "ouf.onboarding.row-model.enabled=true",
    "ouf.onboarding.row-model.v2-enabled=true",
    "ouf.onboarding.row-control.csv-gateway-cert-sha256=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
    "ouf.onboarding.row-model.workload-tenant=tenant-test",
    "ouf.onboarding.row-model.ingestion-client=ingestion-test",
    "ouf.onboarding.row-model.udp-client=udp-test",
    "ouf.onboarding.row-model.workload-client=onboarding-test",
    "ouf.onboarding.row-model.semantic-client=semantic-test",
    "ouf.onboarding.row-model.csv-resume-initial-ms=3600000",
    "ouf.authorization.analysis-mandate.installation=installation-test",
    "ouf.authorization.analysis-mandate.issuer=issuer:test",
    "ouf.authorization.analysis-mandate.mcp-workload=mcp-test",
    "ouf.authorization.analysis-mandate.ths-client=ths-test"
})
@AutoConfigureMockMvc
class AnalysisMandatePostgresTest {
  private static final String PREFIX = "/api/internal/v1/authorization/analysis-mandates/";
  private static final String TABLE = "ouf_authorization.analysis_mandate";
  private static final String API_TABLE = "ouf_authorization.analysis_mandate_api";
  private static final String FILE_UNIT_TABLE = "ouf_authorization.analysis_mandate_file_unit";
  private static final String CERTIFICATE = "jakarta.servlet.request.X509Certificate";
  private static final byte[] GATEWAY_CERT = {1, 2, 3};
  private static final String EPOCH = "a".repeat(64);
  private static final String ANALYSIS = "b".repeat(64);
  private static final List<String> SCOPE = List.of("ouf.semantic.discovery", "ouf.semantic.search");

  @DynamicPropertySource
  static void configuration(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", () -> System.getenv("OUF_ONB_DB_URL"));
    properties.add("spring.datasource.username", () -> System.getenv("OUF_ONB_DB_USER"));
    properties.add("spring.datasource.password", () -> System.getenv("OUF_ONB_DB_PASSWORD"));
    properties.add("ouf.authorization.analysis-mandate.gateway-cert-sha256",
        () -> new CanonicalHash(new ObjectMapper()).ofBytes(GATEWAY_CERT).substring(7));
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcClient db;
  @Autowired AuthorizationPolicyRegistry policies;
  @Autowired ManagedFileService files;
  @MockitoBean AnalysisMandateRights rights;
  @MockitoBean CsvExecutionRule.Clients routes;
  private X509Certificate gateway;
  private String bundleId;
  private String bundleHash;

  @BeforeEach
  void setup() throws Exception {
    gateway = certificate(GATEWAY_CERT);
    db.sql("truncate " + TABLE + ", " + API_TABLE + ", " + FILE_UNIT_TABLE
        + ", ouf_authorization.analysis_mandate_audit").update();
    bundleId = "analysis-mandate-test-" + random();
    bundleHash = publish(1);
    when(rights.fetch(any(), anyLong(), anyLong(), eq("issue"), isNull(), isNull()))
        .thenAnswer(call -> current(true, EPOCH, bundleHash, "f"));
    when(rights.fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull()))
        .thenAnswer(call -> current(true, EPOCH, bundleHash, "f"));
    when(rights.fetch(any(), anyLong(), anyLong(), eq("revoke"), isNull(), anyString()))
        .thenAnswer(call -> revoker("owner-test", "plan-client", false));
    when(rights.fetchClock()).thenAnswer(call -> evidence(json.createObjectNode()));
  }

  @Test
  void activeCsvRuleIsRequiredAndRevocationIsImmediate(@Autowired PermissionProposalService proposals,
      @Autowired CapabilityRevisionRegistry descriptors,@Autowired ReleaseCapabilityRegistration release,
      @Autowired AuthorizationRuntimeSynchronizer synchronizer,
      @Autowired it.comune.trieste.ouf.authorization.LocalAuthorization runtime) {
    // The periodic refresh may already have pinned the runtime to another test's lineage: continue that one.
    synchronizer.scheduledRefresh();
    var installed=runtime.health();
    bundleId=installed.bundleId();
    var now=Instant.now();
    String tenant="tenant-test",cap=it.comune.trieste.ouf.onboarding.application.RowCsvPractice.EVIDENCE;
    var actor=new PrincipalContext("worker",tenant,PrincipalContext.ActorType.SERVICE,
        "semantic-test","1","issuer","gateway",Set.of(cap));
    var admin=AuthorizationCapabilities.POLICY_ADMIN;
    var prepare=new CapabilityDescriptor(PermissionProposalService.PROPOSE,"COMMAND",
        PermissionProposalService.PROPOSE,Set.of(PrincipalContext.ActorType.HUMAN));
    var human=new PrincipalContext("operator",tenant,PrincipalContext.ActorType.HUMAN,null,
        "1","issuer","gateway",Set.of(admin.requiredScope(),prepare.requiredScope()));
    String first=random(),second=random();
    release.run(null);
    descriptors.register("authorization",admin,"test");
    descriptors.register("authorization",prepare,"test");
    var deny=new Grant("deny",cap,tenant,null,"semantic-test",null,now.minusSeconds(1),now.plusSeconds(600),
        new GrantConstraints("DENY",null,"source",second,null,null,null,null,null,null));
    policies.publishAndActivate(new PolicyBundle(bundleId,installed.version()+1,now,List.of(admin,prepare,descriptors.require(cap,1)),
        List.of(deny,new Grant("propose",prepare.capabilityId(),tenant,human.subjectId(),null,null,now.minusSeconds(1),now.plusSeconds(600)),
            new Grant("admin",admin.capabilityId(),tenant,human.subjectId(),null,null,now.minusSeconds(1),now.plusSeconds(600)))),"test");
    var seed=new Grant(CsvDraftRule.ID,CsvDraftRule.ASSESS,tenant,null,"onboarding-test",null,
        now.minusSeconds(1),now.plusSeconds(600),new GrantConstraints("ALLOW",null,"semantic.row-model",null,
        java.util.Map.of("sourceMode","CSV","sourceState","DRAFT"),null,null,null,null,null));
    for (boolean revoke:List.of(false,true)) {
      var change=new PermissionProposalService.Change(revoke?"REVOKE":"UPSERT",CsvDraftRule.ID,
          revoke?null:seed,"Verifica delle pratiche CSV in bozza");
      var proposal=proposals.propose(human,change,random());
      var card=proposals.card(human,proposal.proposalId());
      assertThat(card.csvDraft().before()).hasSize(revoke?5:0);
      assertThat(card.csvDraft().after()).hasSize(revoke?0:5);
      if (revoke) policies.requireCsv(actor,first,cap);
      else assertThatThrownBy(()->policies.requireCsv(actor,first,cap)).isInstanceOf(SecurityException.class);
      var confirmation=new PermissionProposalService.Confirmation(card.proposedHash());
      assertThat(proposals.decide(human,proposal.proposalId(),proposal.revision(),confirmation,true).state()).isEqualTo("PUBLISHED");
      if (revoke) assertThatThrownBy(()->policies.requireCsv(actor,first,cap)).isInstanceOf(SecurityException.class);
      else policies.requireCsv(actor,first,cap);
      assertThatThrownBy(()->policies.requireCsv(actor,second,cap)).isInstanceOf(SecurityException.class);
    }
  }

  @Test
  void approvedCsvExecutionNeedsSeparateHumanConfirmation(@Autowired PermissionProposalService proposals,
      @Autowired CapabilityRevisionRegistry descriptors,@Autowired ReleaseCapabilityRegistration release,
      @Autowired AuthorizationRuntimeSynchronizer synchronizer,
      @Autowired it.comune.trieste.ouf.authorization.LocalAuthorization runtime) {
    synchronizer.scheduledRefresh();
    var installed=runtime.health();
    bundleId=installed.bundleId();
    when(routes.client("tenant-test","ONBOARDING")).thenReturn("onboarding-test");
    when(routes.client("tenant-test","AUTHORIZATION")).thenReturn("authorization-test");
    var now=Instant.now();
    String tenant="tenant-test",cap=CsvExecutionRule.READ;
    var actor=new PrincipalContext("worker",tenant,PrincipalContext.ActorType.SERVICE,
        "ingestion-test","1","issuer","gateway",Set.of(cap));
    var admin=AuthorizationCapabilities.POLICY_ADMIN;
    var prepare=new CapabilityDescriptor(PermissionProposalService.PROPOSE,"COMMAND",
        PermissionProposalService.PROPOSE,Set.of(PrincipalContext.ActorType.HUMAN));
    var human=new PrincipalContext("operator",tenant,PrincipalContext.ActorType.HUMAN,null,
        "1","issuer","gateway",Set.of(admin.requiredScope(),prepare.requiredScope()));
    String first=random(),second=random();
    release.run(null);
    descriptors.register("authorization",admin,"test");
    descriptors.register("authorization",prepare,"test");
    var deny=new Grant("deny",cap,tenant,null,"ingestion-test",null,now.minusSeconds(1),now.plusSeconds(600),
        new GrantConstraints("DENY",null,"published-configuration",second,null,null,null,null,null,null));
    policies.publishAndActivate(new PolicyBundle(bundleId,installed.version()+1,now,List.of(admin,prepare,descriptors.require(cap,1)),
        List.of(deny,new Grant("propose",prepare.capabilityId(),tenant,human.subjectId(),null,null,now.minusSeconds(1),now.plusSeconds(600)),
            new Grant("admin",admin.capabilityId(),tenant,human.subjectId(),null,null,now.minusSeconds(1),now.plusSeconds(600)))),"test");
    var seed=new Grant(CsvExecutionRule.ID,"ouf.ingestion.lot-preflight.write",tenant,null,"onboarding-test",null,
        now.minusSeconds(1),now.plusSeconds(600),new GrantConstraints("ALLOW",null,"source",null,
        java.util.Map.of("sourceMode","CSV","sourceState","APPROVED"),null,null,null,null,null));
    for (boolean revoke:List.of(false,true)) {
      var change=new PermissionProposalService.Change(revoke?"REVOKE":"UPSERT",CsvExecutionRule.ID,
          revoke?null:seed,"Elaborazione dei CSV approvati");
      var proposal=proposals.propose(human,change,random());
      var card=proposals.card(human,proposal.proposalId());
      assertThat(card.csvExecution().before()).hasSize(revoke?26:0);
      assertThat(card.csvExecution().after()).hasSize(revoke?0:26);
      if (revoke) policies.requireExecution(actor,first,cap);
      else assertThatThrownBy(()->policies.requireExecution(actor,first,cap)).isInstanceOf(SecurityException.class);
      var confirmation=new PermissionProposalService.Confirmation(card.proposedHash());
      assertThat(proposals.decide(human,proposal.proposalId(),proposal.revision(),confirmation,true).state()).isEqualTo("PUBLISHED");
      if (revoke) assertThatThrownBy(()->policies.requireExecution(actor,first,cap)).isInstanceOf(SecurityException.class);
      else policies.requireExecution(actor,first,cap);
      assertThatThrownBy(()->policies.requireExecution(actor,second,cap)).isInstanceOf(SecurityException.class);
    }
  }

  /** An ordinary grant is enough, and only the exact one: no load has to be approved. */
  @Test void theQuestionToUdpNeedsItsOwnOrdinaryGrant() {
    var now=Instant.now();
    String tenant="tenant-test",cap="ouf.udp.original-custody.read",source=random();
    var descriptor=new CapabilityDescriptor(cap,"READ",cap,Set.of(PrincipalContext.ActorType.SERVICE));
    java.util.function.BiFunction<String,Set<String>,PrincipalContext> actor=(client,scopes)->new PrincipalContext(client,tenant,
        PrincipalContext.ActorType.SERVICE,client,"1","issuer","gateway",scopes);
    assertThatThrownBy(()->policies.requireUdpRead(actor.apply("onboarding-test",Set.of(cap)),source,cap))
        .isInstanceOf(SecurityException.class);
    policies.publishAndActivate(new PolicyBundle(bundleId,2,now,List.of(descriptor),
        List.of(new Grant("custody",cap,tenant,null,"onboarding-test",null,now.minusSeconds(1),now.plusSeconds(600),
            new GrantConstraints("ALLOW",null,"source",null,java.util.Map.of("module","UDP"),null,null,null,null,null)))),"test");
    policies.requireUdpRead(actor.apply("onboarding-test",Set.of(cap)),source,cap);
    for(var refused:List.of(actor.apply("other",Set.of(cap)),actor.apply("onboarding-test",Set.of(cap,"other")),
        actor.apply("onboarding-test",Set.of())))
      assertThatThrownBy(()->policies.requireUdpRead(refused,source,cap)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->policies.requireUdpRead(actor.apply("onboarding-test",Set.of(cap)),"",cap))
        .isInstanceOf(SecurityException.class);
  }

  @Test void tableMandateRoundTripAndLegacyIsolation() throws Exception {
    var command=fileUnitCommand("CSV","table:0").put("tableDiscoveryVersion",1);
    var operations=List.of("semantic.discovery.row-classes","semantic.discovery.assess");
    when(rights.fetch(any(),anyLong(),anyLong(),anyString(),any(),isNull())).thenAnswer(call -> {
      Binding b=call.getArgument(0);
      assertThat(b.tableDiscoveryVersion()).isEqualTo(1);
      var proof=current(true,EPOCH,bundleHash,"f");
      operations.forEach(op -> ((ObjectNode)proof.value().get("grants")).put(op,"f".repeat(64)));
      return proof;
    });
    var mandate=view(call("issue",command,gateway,null));
    assertThat(json.valueToTree(mandate).path("tableDiscoveryVersion").asInt()).isOne();
    assertThat(read(mandate)).isEqualTo(mandate);
    var restart=new AnalysisMandateRegistry(db,transactions,settings,rights,policies,hashes,apiSources,files,true);
    org.springframework.test.util.ReflectionTestUtils.setField(restart,"v2",true);
    assertThat(restart.read(new Read(mandate.mandateRef(),1))).isEqualTo(mandate);
    var disabled=new AnalysisMandateRegistry(db,transactions,settings,rights,policies,hashes,apiSources,files,true);
    org.assertj.core.api.Assertions.assertThatThrownBy(()->disabled.admit(admit(mandate)))
        .isInstanceOf(Failure.class).hasMessage("OPERATION_DENIED");
    assertThat(db.sql("select cardinality(operations) from "+FILE_UNIT_TABLE+
        " where table_discovery_version=1").query(Integer.class).single()).isEqualTo(6);
    for (String op:operations) {
      var request=json.<ObjectNode>valueToTree(admit(mandate)).put("operation",op);
      var admitted=call("admit",request,gateway,null);
      assertThat(admitted.status()).isEqualTo(200);
      assertThat(admitted.value().path("tableDiscoveryVersion").asInt()).isOne();
      request.put("requestId",random());
      assertThat(call("admit",request,gateway,null).status()).isEqualTo(400);
    }
    command.remove("tableDiscoveryVersion");
    assertThat(call("issue",command,gateway,null).code()).isEqualTo("ISSUE_KEY_CONFLICT");
    var close=json.<ObjectNode>valueToTree(new Expire(mandate.mandateRef(),1,1,ANALYSIS,"CLOSED",random()));
    assertThat(call("expire",close,gateway,null).code()).isEqualTo("MANDATE_BINDING_MISMATCH");
    var expired=view(call("expire",close.put("tableDiscoveryVersion",1),gateway,null));
    assertThat(expired.state()).isEqualTo("EXPIRED");
    assertThat(json.valueToTree(expired).path("tableDiscoveryVersion").asInt()).isOne();
  }

  @Test void oldFilePinDoesNotAcquireTableRights() throws Exception {
    var mandate=view(call("issue",fileUnitCommand("CSV","table:0"),gateway,null));
    assertThat(json.valueToTree(mandate).has("tableDiscoveryVersion")).isFalse();
    var close=json.<ObjectNode>valueToTree(new Expire(mandate.mandateRef(),1,1,ANALYSIS,"CLOSED",random()));
    assertThat(call("expire",close.put("tableDiscoveryVersion",1),gateway,null).code()).isEqualTo("MANDATE_BINDING_MISMATCH");
    var request=json.<ObjectNode>valueToTree(admit(mandate));
    for (String op:List.of("semantic.discovery.row-classes","semantic.discovery.assess","semantic.discovery.adopt"))
      assertThat(call("admit",request.put("operation",op),gateway,null).code()).isEqualTo("OPERATION_DENIED");
  }

  @Test
  void fileAdmissionReturnsTheVerifiedReceiptContext() throws Exception {
    assertAdmissionReceipt(issue());
    assertThat(audit("ADMITTED")).isEqualTo(1);
  }

  @ParameterizedTest
  @CsvSource({"CSV, table:0", "XLSX, sheet:1"})
  void fileUnitSurvivesPersistenceReplayAndAdmission(String format, String unit) throws Exception {
    var command = fileUnitCommand(format, unit);
    var mandate = view(call("issue", command, gateway, null));
    assertThat(db.sql("select unit_ref from " + FILE_UNIT_TABLE).query(String.class).single()).isEqualTo(unit);
    assertThat(db.sql("select count(*) from " + TABLE).query(Long.class).single()).isZero();
    assertThat(read(mandate)).isEqualTo(mandate);
    command.remove("proof");
    assertThat(view(call("issue", command, gateway, null))).isEqualTo(mandate);
    assertAdmissionReceipt(mandate);
    var binding = ArgumentCaptor.forClass(Binding.class);
    verify(rights).fetch(binding.capture(), eq(1L), eq(1L), eq("dispatch"), any(), isNull());
    assertThat(binding.getValue().assetId()).isEqualTo(command.path("assetId").textValue());
    assertThat(json.<JsonNode>valueToTree(binding.getValue().unitProfileRef())).isEqualTo(command.get("unitProfileRef"));

    ((ObjectNode) command.get("unitProfileRef")).put("profileVersion", 2);
    assertThat(call("issue", command, gateway, null).code()).isEqualTo("ISSUE_KEY_CONFLICT");
    assertThat(revoke(mandate).status()).isEqualTo(200);
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("MANDATE_REVOKED");
    assertThat(audit("ISSUED")).isEqualTo(1);
  }

  @Test
  void fileUnitRequiresOwnerAssetAndRetainedSchemaDespitePositiveRemoteDecision() throws Exception {
    var command = fileUnitCommand("CSV", "table:0");
    assertThat(call("issue", command.deepCopy().put("subject", "other-identity"), gateway, null).code())
        .isEqualTo("CURRENT_RIGHTS_DENIED");
    assertThat(call("issue", command.deepCopy().put("assetId", random()), gateway, null).code())
        .isEqualTo("CURRENT_RIGHTS_DENIED");
    command.put("schemaHash", "e".repeat(64));
    ((ObjectNode) command.get("unitProfileRef")).put("schemaHash", "sha256:" + "e".repeat(64));
    assertThat(call("issue", command, gateway, null).code()).isEqualTo("CURRENT_RIGHTS_DENIED");
    assertThat(db.sql("select count(*) from " + FILE_UNIT_TABLE).query(Long.class).single()).isZero();
  }

  @Autowired AnalysisMandateSettings settings;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
  @Autowired CanonicalHash hashes;
  @Autowired it.comune.trieste.ouf.onboarding.application.SourceApiService apiSources;

  @Test
  void schemaDiscoverySurvivesFreshRegistryAndOnlyMatchingExpiryClosesIt() throws Exception {
    var command = apiCommand().put("discoveryKind","API_SCHEMA").put("discoveryVersion",1);
    var partial = command.deepCopy();
    partial.remove("discoveryKind");
    for (var bad : List.of(partial, command.deepCopy().put("discoveryVersion","1"),
        command.deepCopy().put("discoveryVersion",2), command.deepCopy().put("tableDiscoveryVersion",1),
        command.deepCopy().put("assetId",random()), command.deepCopy().putNull("discoveryVersion"))) {
      assertThat(call("issue",bad,gateway,null).status()).isEqualTo(400);
    }
    verifyNoInteractions(rights);
    var disabled = new AnalysisMandateRegistry(db,transactions,settings,rights,policies,hashes,apiSources,files,false);
    var disabledIssue = json.treeToValue(command, Issue.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> disabled.issue(disabledIssue))
        .isInstanceOf(Failure.class).hasMessage("OPERATION_DENIED");
    verifyNoInteractions(rights);
    var issued = view(call("issue",command,gateway,null));
    var pin = ArgumentCaptor.forClass(Binding.class);
    verify(rights).fetch(pin.capture(),eq(0L),eq(1L),eq("issue"),isNull(),isNull());
    assertThat(pin.getValue().discoveryKind()).isEqualTo("API_SCHEMA");
    assertThat(pin.getValue().discoveryVersion()).isOne();
    assertThat(call("admit",admit(issued),gateway,null).code()).isEqualTo("OPERATION_DENIED");
    command.remove(List.of("discoveryKind","discoveryVersion"));
    assertThat(call("issue",command,gateway,null).code()).isEqualTo("ISSUE_KEY_CONFLICT");
    var restart = new AnalysisMandateRegistry(db,transactions,settings,rights,policies,hashes,apiSources,files,true);
    var legacy = new Expire(issued.mandateRef(),1,1,ANALYSIS,"CLOSED",random());
    assertThat(call("expire",legacy,gateway,null).code()).isEqualTo("MANDATE_BINDING_MISMATCH");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> restart.expire(legacy))
        .isInstanceOf(Failure.class).hasMessage("MANDATE_BINDING_MISMATCH");
    assertThat(restart.read(new Read(issued.mandateRef(),1))).isEqualTo(issued);
    var expiry = new Expire(issued.mandateRef(),1,1,ANALYSIS,"CLOSED",random(),"API_SCHEMA",1);
    assertThat(restart.expire(expiry).state()).isEqualTo("EXPIRED");
    assertThat(call("expire",legacy,gateway,null).code()).isEqualTo("MANDATE_BINDING_MISMATCH");
  }

  @Test
  void schemaRevokeAndClosureRaceNeverReopensOnHistoricalRetry() throws Exception {
    var body=apiCommand().put("discoveryKind","API_SCHEMA").put("discoveryVersion",1);
    var issued=view(call("issue",body,gateway,null));
    var close=new Expire(issued.mandateRef(),1,1,ANALYSIS,"CLOSED",random(),"API_SCHEMA",1);
    try (var pool=Executors.newFixedThreadPool(2)) {
      var gate=new CountDownLatch(1);
      var revoke=pool.submit(()->{await(gate);return revoke(issued);});
      var expire=pool.submit(()->{await(gate);return call("expire",close,gateway,null);});
      gate.countDown();
      assertThat(expire.get(10,TimeUnit.SECONDS).status()).isEqualTo(200);
      assertThat(revoke.get(10,TimeUnit.SECONDS).status()).isIn(200,403,409);
    }
    var terminal=read(issued);
    assertThat(terminal.state()).isIn("EXPIRED","REVOKED");
    assertThat(terminal.version()).isEqualTo(2);
    body.remove("proof");
    assertThat(view(call("issue",body,gateway,null))).isEqualTo(terminal);
    assertThat(view(call("expire",close,gateway,null))).isEqualTo(terminal);
    assertThat(read(issued)).isEqualTo(terminal);
  }

  @Test
  void apiMandateUsesRetainedProfileThroughoutIssueReplayAdmissionAndRevocation() throws Exception {
    var command = apiCommand();
    var mandate = view(call("issue", command, gateway, null));
    assertAdmissionReceipt(mandate);
    assertThat(db.sql("select count(*) from " + TABLE).query(Long.class).single()).isZero();
    assertThat(db.sql("select unit_ref from " + API_TABLE).query(String.class).single()).isEqualTo("collection:0");
    var binding = ArgumentCaptor.forClass(Binding.class);
    verify(rights).fetch(binding.capture(), eq(1L), eq(1L), eq("dispatch"), any(), isNull());
    assertThat(json.<JsonNode>valueToTree(binding.getValue().unitProfileRef())).isEqualTo(command.get("unitProfileRef"));

    assertThat(revoke(mandate).status()).isEqualTo(200);
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("MANDATE_REVOKED");
    command.remove("proof");
    command.remove("assetId");
    assertThat(view(call("issue", command, gateway, null))).isEqualTo(read(mandate));
    ((ObjectNode) command.get("unitProfileRef")).put("profileVersion", 2);
    assertThat(call("issue", command, gateway, null).code()).isEqualTo("ISSUE_KEY_CONFLICT");
    assertThat(audit("ISSUED")).isEqualTo(1);
    assertThat(audit("REVOKED")).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"tenant", "subject", "digest", "version", "unretainedProfile"})
  void apiMandateRejectsWrongOwnerOrPinDespitePositiveRemoteDecision(String mismatch) throws Exception {
    var command = apiCommand();
    var ref = (ObjectNode) command.get("unitProfileRef");
    switch (mismatch) {
      case "tenant", "subject" -> command.put(mismatch, "other-identity");
      case "digest" -> {
        command.put("schemaHash", "e".repeat(64));
        ref.put("schemaHash", "sha256:" + "e".repeat(64));
      }
      case "version" -> ref.put("profileVersion", 2);
      case "unretainedProfile" -> {
        String other = random();
        command.put("profileId", other);
        ref.put("profileId", other);
      }
      default -> throw new AssertionError(mismatch);
    }
    assertThat(call("issue", command, gateway, null).code()).isEqualTo("CURRENT_RIGHTS_DENIED");
    assertThat(db.sql("select count(*) from " + API_TABLE).query(Long.class).single()).isZero();
  }

  @Test
  void apiMandateRequiresACompleteExclusivePin() throws Exception {
    var command = apiCommand();
    var mixed = command.deepCopy().put("assetId", random());
    assertThat(call("issue", mixed, gateway, null).code()).isEqualTo("INVALID_REQUEST");
    var unpinned = command.deepCopy();
    unpinned.remove("unitProfileRef");
    assertThat(call("issue", unpinned, gateway, null).code()).isEqualTo("INVALID_REQUEST");
    var incomplete = command.deepCopy();
    ((ObjectNode) incomplete.get("unitProfileRef")).remove("profileVersion");
    assertThat(call("issue", incomplete, gateway, null).code()).isEqualTo("INVALID_REQUEST");
    var mutable = command.deepCopy();
    ((ObjectNode) mutable.get("unitProfileRef")).put("immutable", false);
    assertThat(call("issue", mutable, gateway, null).code()).isEqualTo("INVALID_REQUEST");
    assertThat(call("issue", command.put("schemaHash", "e".repeat(64)), gateway, null).code())
        .isEqualTo("INVALID_REQUEST");
    verifyNoInteractions(rights);
  }

  @Test
  void apiMandateExpiresAndFileIssueCannotReuseItsIdentity() throws Exception {
    var command = apiCommand();
    var mandate = view(call("issue", command, gateway, null));
    var file = command.deepCopy().put("assetId", random()).put("analysisId", "e".repeat(64));
    file.remove("unitProfileRef");
    assertThat(call("issue", file, gateway, null).code()).isEqualTo("ISSUE_KEY_CONFLICT");
    String otherKey = random();
    file.put("analysisId", ANALYSIS).put("issueKey", otherKey).put("commandKey", otherKey);
    assertThat(call("issue", file, gateway, null).code()).isEqualTo("MANDATE_GENERATION_CHANGED");

    db.sql("update " + API_TABLE + " set issued_at_ms=0, expires_at_ms=86400000").update();
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("MANDATE_EXPIRED");
    assertThat(read(mandate).state()).isEqualTo("EXPIRED");
    assertThat(audit("EXPIRED")).isEqualTo(1);
  }

  @Test
  void concurrentFileAndApiOutcomesShareTheIssueKey() throws Exception {
    var api = apiCommand();
    var file = api.deepCopy().put("assetId", random()).put("analysisId", "e".repeat(64));
    file.remove("unitProfileRef");
    var ready = new CountDownLatch(2);
    when(rights.fetch(any(), anyLong(), anyLong(), eq("issue"), isNull(), isNull())).thenAnswer(call -> {
      ready.countDown();
      await(ready);
      return current(true, EPOCH, bundleHash, "f");
    });
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = workers.submit(() -> call("issue", api, gateway, null));
      var second = workers.submit(() -> call("issue", file, gateway, null));
      var responses = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertThat(responses.stream().map(Reply::status)).containsExactlyInAnyOrder(200, 409);
      assertThat(responses.stream().filter(reply -> reply.status() == 409).map(Reply::code))
          .containsExactly("ISSUE_KEY_CONFLICT");
    }
    assertThat(audit("ISSUED")).isEqualTo(1);
  }

  @Test
  void concurrentRevokesCommitOnceAndStaleVersionFails() throws Exception {
    View mandate = issue();
    var ready = new CountDownLatch(2);
    when(rights.fetch(any(), anyLong(), anyLong(), eq("revoke"), isNull(), anyString())).thenAnswer(call -> {
      ready.countDown();
      await(ready);
      return revoker("owner-test", "plan-client", false);
    });
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = workers.submit(() -> revoke(mandate));
      var second = workers.submit(() -> revoke(mandate));
      var responses = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertThat(responses.stream().map(Reply::status)).containsExactlyInAnyOrder(200, 409);
      assertThat(responses.stream().filter(reply -> reply.status() == 409).map(Reply::code))
          .containsExactly("MANDATE_VERSION_CHANGED");
    }
    assertThat(read(mandate).state()).isEqualTo("REVOKED");
    assertThat(read(mandate).version()).isEqualTo(2);
    assertThat(audit("REVOKED")).isEqualTo(1);
    assertThat(audit("DENIED")).isEqualTo(1);
  }

  @Test
  void admitWithPreviouslyFetchedRightsAndEveryLaterAdmitFailAfterRevocationCommit() throws Exception {
    View mandate = issue();
    assertThat(call("admit", admit(mandate), gateway, null).status()).isEqualTo(200);
    var observed = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    when(rights.fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull())).thenAnswer(call -> {
      Evidence evidence = current(true, EPOCH, bundleHash, "f");
      observed.countDown();
      await(resume);
      return evidence;
    });
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatch = workers.submit(() -> call("admit", admit(mandate), gateway, null));
      try {
        await(observed);
        assertThat(revoke(mandate).status()).isEqualTo(200);
      } finally {
        resume.countDown();
      }
      assertThat(dispatch.get(10, TimeUnit.SECONDS).code()).isEqualTo("MANDATE_REVOKED");
      var later = workers.invokeAll(java.util.stream.IntStream.range(0, 8)
          .<java.util.concurrent.Callable<Reply>>mapToObj(i -> () -> call("admit", admit(mandate), gateway, null))
          .toList(), 10, TimeUnit.SECONDS);
      for (var attempt : later) assertThat(attempt.get().code()).isEqualTo("MANDATE_REVOKED");
    }
    assertThat(audit("ADMITTED")).isEqualTo(1);
    assertThat(audit("DENIED")).isEqualTo(9);
  }

  @Test
  void lostIssueResponseReconcilesWithoutProofEvenAfterRevocation() throws Exception {
    var command = command(proof());
    var committed = view(call("issue", command, gateway, null));
    var replay = json.valueToTree(command);
    var replayBody = (com.fasterxml.jackson.databind.node.ObjectNode) replay;
    replayBody.remove("proof");
    assertThat(view(call("issue", replay, gateway, null))).isEqualTo(committed);
    assertThat(revoke(committed).status()).isEqualTo(200);
    assertThat(view(call("issue", replay, gateway, null))).isEqualTo(read(committed));
    replayBody.put("policyEpoch", "7".repeat(64));
    assertThat(call("issue", replay, gateway, null).code()).isEqualTo("ISSUE_KEY_CONFLICT");
    verify(rights, times(1)).fetch(any(), anyLong(), anyLong(), eq("issue"), isNull(), isNull());
    assertThat(audit("ISSUED")).isEqualTo(1);
  }

  @Test
  void mcpWorkloadCertificateIsRejectedOnIssueAndAdmit() throws Exception {
    var mcp = certificate(new byte[] {4, 5, 6});
    var command = command(proof());
    assertThat(call("issue", command, mcp, null).code()).isEqualTo("GATEWAY_WORKLOAD_DENIED");
    assertThat(call("issue", command, null, null).code()).isEqualTo("GATEWAY_AUTHENTICATION_REQUIRED");
    verifyNoInteractions(rights);
    var mandate = view(call("issue", command, gateway, null));
    assertThat(call("admit", admit(mandate), mcp, null).code()).isEqualTo("GATEWAY_WORKLOAD_DENIED");
    verify(rights, never()).fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull());
    assertThat(audit("ADMITTED")).isZero();
  }

  @Test
  void deniesInactivePrincipalAndGrantOrEpochDrift() throws Exception {
    var mandate = issue();
    when(rights.fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull()))
        .thenAnswer(call -> current(false, EPOCH, bundleHash, "f"))
        .thenAnswer(call -> current(true, "7".repeat(64), bundleHash, "f"))
        .thenAnswer(call -> current(true, EPOCH, bundleHash, "e"));
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("PRINCIPAL_INACTIVE");
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("POLICY_EPOCH_CHANGED");
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("RIGHTS_CHANGED");
    assertThat(audit("ADMITTED")).isZero();
    assertThat(audit("DENIED")).isEqualTo(3);
  }

  @Test
  void changedActivePolicyDeniesWhetherRightsReportsOldOrNewBundle() throws Exception {
    var mandate = issue();
    String newBundleHash = publish(2);
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("POLICY_CHANGED");
    bundleHash = newBundleHash;
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("POLICY_CHANGED");
    assertThat(audit("ADMITTED")).isZero();
  }

  // The external authority reports the new version, and the fingerprint of every right of the person.
  @Test
  void externalRightsKeptAcrossAVersionAdmitAndReducedOnesDoNot() throws Exception {
    java.util.function.BiFunction<Long,Boolean,String> version = (number, kept) -> {
      var base = LocalMandatePolicyTest.bundle(bundleId + "-real", number, Instant.now());
      var grants = base.grants().stream().filter(g -> kept || !g.capabilityId().equals("ouf.semantic.search.batch"))
          .map(g -> new Grant(g.grantId(), g.capabilityId(), "tenant-test", "owner-test", null, null,
              g.validFrom(), g.validUntil())).toList();
      var published = policies.publishAndActivate(new PolicyBundle(base.bundleId(), number, base.publishedAt(),
          base.capabilities(), grants), "policy-test");
      return db.sql("select content_hash from ouf_authorization.policy_bundle where bundle_id=? and version=?")
          .param(published.bundleId()).param(number).query(String.class).single().substring(7);
    };
    bundleHash = version.apply(1L, true);
    var mandate = issue();
    var now = new java.util.concurrent.atomic.AtomicReference<>(List.of("7", "f"));
    when(rights.fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull()))
        .thenAnswer(call -> current(true, now.get().getFirst().repeat(64), bundleHash, now.get().getLast()));
    String old = bundleHash;
    bundleHash = version.apply(2L, true);
    assertThat(call("admit", admit(mandate), gateway, null).status()).isEqualTo(200);
    assertThat(db.sql("select policy_epoch from ouf_authorization.analysis_mandate_audit where outcome='ADMITTED'")
        .query(String.class).single()).isEqualTo("7".repeat(64));
    now.set(List.of("7", "e"));
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("RIGHTS_CHANGED");
    // The new version with the old epoch, and an authority still on the old version, are not coherent answers.
    now.set(List.of("a", "f"));
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("POLICY_CHANGED");
    now.set(List.of("7", "f"));
    String active = bundleHash;
    bundleHash = old;
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("POLICY_EPOCH_CHANGED");
    bundleHash = active;
    // The archived policies are compared too, whatever the authority answers.
    bundleHash = version.apply(3L, false);
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("RIGHTS_CHANGED");
    assertThat(audit("ADMITTED")).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rightsOutageFailsClosedAndRevocationSurvivesRecovery(boolean api) throws Exception {
    var mandate = api ? view(call("issue", apiCommand(), gateway, null)) : issue();
    var dispatch = admit(mandate);
    when(rights.fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull()))
        .thenThrow(new Failure(CURRENT_RIGHTS_UNAVAILABLE, "15"))
        .thenAnswer(call -> current(true, EPOCH, bundleHash, "f"));
    var unavailable = call("admit", dispatch, gateway, null);
    assertThat(unavailable.code()).isEqualTo("CURRENT_RIGHTS_UNAVAILABLE");
    assertThat(unavailable.retryAfter()).isEqualTo("15");
    assertThat(revoke(mandate).status()).isEqualTo(200);
    assertThat(call("admit", dispatch, gateway, null).code()).isEqualTo("MANDATE_REVOKED");
    verify(rights, times(1)).fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull());
    assertThat(audit("ADMITTED")).isZero();
    assertThat(audit("DENIED")).isEqualTo(2);
  }

  @Test
  void deadlineMaterializesExpiryAndDenialTogether() throws Exception {
    var mandate = issue();
    db.sql("""
        update ouf_authorization.analysis_mandate
        set issued_at_ms=issued_at_ms-86410000, expires_at_ms=expires_at_ms-86410000
        where mandate_ref=:ref
        """)
        .param("ref", id(mandate.mandateRef())).update();
    assertThat(call("admit", admit(mandate), gateway, null).code()).isEqualTo("MANDATE_EXPIRED");
    assertThat(read(mandate).state()).isEqualTo("EXPIRED");
    assertThat(read(mandate).version()).isEqualTo(2);
    assertThat(audit("EXPIRED")).isEqualTo(1);
    assertThat(audit("DENIED")).isEqualTo(1);
    assertThat(audit("ADMITTED")).isZero();
  }

  @Test
  void unverifiedForwardClockDoesNotExpireTheMandate() throws Exception {
    var mandate = issue();
    long deadline = db.sql("""
        update ouf_authorization.analysis_mandate
        set issued_at_ms=issued_at_ms-86410000, expires_at_ms=expires_at_ms-86410000
        where mandate_ref=:ref returning expires_at_ms
        """).param("ref", id(mandate.mandateRef())).query(Long.class).single();
    when(rights.fetch(any(), anyLong(), anyLong(), eq("dispatch"), any(), isNull())).thenAnswer(call -> {
      var current = current(true, EPOCH, bundleHash, "f");
      // The authority still sees a valid mandate while PostgreSQL sees a passed deadline.
      return new Evidence(current.value(), deadline - 60_000, deadline - 30_000,
          current.started(), current.received());
    });

    var denied = call("admit", admit(mandate), gateway, null);
    assertThat(denied.status()).isEqualTo(503);
    assertThat(denied.code()).isEqualTo("CLOCK_UNVERIFIED");
    assertThat(db.sql("""
        select state='ACTIVE' and version=1 and terminal_reason is null
        from ouf_authorization.analysis_mandate where mandate_ref=:ref
        """).param("ref", id(mandate.mandateRef())).query(Boolean.class).single()).isTrue();
    assertThat(audit("EXPIRED")).isZero();
    assertThat(audit("ADMITTED")).isZero();
  }

  @Test
  void activeMandateDoesNotRequireClockEvidence() throws Exception {
    when(rights.fetchClock()).thenThrow(new Failure(RIGHTS_EVIDENCE_INVALID));
    var command = command(proof());
    var mandate = view(call("issue", command, gateway, null));
    ObjectNode replay = json.valueToTree(command);
    replay.remove("proof");
    var expiry = new Expire(mandate.mandateRef(), mandate.generation(), mandate.version(), ANALYSIS,
        "ABSOLUTE_DEADLINE", random());

    assertThat(read(mandate)).isEqualTo(mandate);
    assertThat(view(call("issue", replay, gateway, null))).isEqualTo(mandate);
    var premature = call("expire", expiry, gateway, null);
    assertThat(premature.status()).isEqualTo(409);
    assertThat(premature.code()).isEqualTo("DEADLINE_NOT_REACHED");
    verify(rights, never()).fetchClock();
  }

  @ParameterizedTest
  @ValueSource(strings = {"read", "issue", "expire"})
  void deadlineRequiresVerifiedClock(String action) throws Exception {
    var command = command(proof());
    var mandate = view(call("issue", command, gateway, null));
    ObjectNode replay = json.valueToTree(command);
    replay.remove("proof");
    Object body = switch (action) {
      case "read" -> new Read(mandate.mandateRef(), mandate.generation());
      case "issue" -> replay;
      case "expire" -> new Expire(mandate.mandateRef(), mandate.generation(), mandate.version(), ANALYSIS,
          "ABSOLUTE_DEADLINE", random());
      default -> throw new IllegalArgumentException(action);
    };
    long deadline = db.sql("""
        update ouf_authorization.analysis_mandate
        set issued_at_ms=issued_at_ms-86410000, expires_at_ms=expires_at_ms-86410000
        where mandate_ref=:ref returning expires_at_ms
        """).param("ref", id(mandate.mandateRef())).query(Long.class).single();
    when(rights.fetchClock()).thenAnswer(call -> {
      long tick = System.nanoTime();
      return new Evidence(json.createObjectNode(), deadline - 60_000, deadline - 30_000, tick, tick);
    }).thenAnswer(call -> evidence(json.createObjectNode()));

    var denied = call(action, body, gateway, null);
    assertThat(denied.status()).isEqualTo(503);
    assertThat(denied.code()).isEqualTo("CLOCK_UNVERIFIED");
    assertThat(db.sql("""
        select state='ACTIVE' and version=1 and terminal_reason is null
        from ouf_authorization.analysis_mandate where mandate_ref=:ref
        """).param("ref", id(mandate.mandateRef())).query(Boolean.class).single()).isTrue();
    assertThat(audit("EXPIRED")).isZero();

    var expired = view(call(action, body, gateway, null));
    assertThat(expired.state()).isEqualTo("EXPIRED");
    assertThat(expired.version()).isEqualTo(2);
    assertThat(view(call(action, body, gateway, null))).isEqualTo(expired);
    assertThat(audit("EXPIRED")).isEqualTo(1);
    verify(rights, times(2)).fetchClock();
  }

  @ParameterizedTest
  @CsvSource({"FIRST_ROUND_COMPLETE, false", "CLOSED, false", "CANCELLED, false", "CLOSED, true"})
  void closingRevokedMandatePreventsRenewalWithFreshHumanProof(String reason, boolean renewedBeforeClosure)
      throws Exception {
    var command = command(proof());
    var first = view(call("issue", command, gateway, null));
    var revoked = view(revoke(first));
    assertThat(revoked.state()).isEqualTo("REVOKED");
    var latest = revoked;
    if (renewedBeforeClosure) {
      var second = view(call("issue", renewal(command, revoked), gateway, null));
      latest = view(revoke(second));
    }
    var expiry = new Expire(first.mandateRef(), first.generation(), first.version(), ANALYSIS, reason, random());
    assertThat(view(call("expire", expiry, gateway, null))).isEqualTo(revoked);
    assertThat(view(call("expire", expiry, gateway, null))).isEqualTo(revoked);

    var denied = call("issue", renewal(command, latest), gateway, null);
    assertThat(denied.status()).isEqualTo(409);
    assertThat(denied.code()).isEqualTo("MANDATE_NOT_RENEWABLE");
    assertThat(audit("ISSUED")).isEqualTo(latest.generation());
    assertThat(db.sql("select reason from ouf_authorization.analysis_mandate_audit where outcome='EXPIRED'")
        .query(String.class).single()).isEqualTo(reason);
  }

  @Test
  void renewalRequiresFreshAuthenticationAndCompletionIsTerminal() throws Exception {
    var command = command(proof());
    var first = view(call("issue", command, gateway, null));
    assertThat(revoke(first).status()).isEqualTo(200);
    var renewal = json.valueToTree(command);
    var body = (com.fasterxml.jackson.databind.node.ObjectNode) renewal;
    body.put("previousMandateRef", first.mandateRef()).put("expectedVersion", 2)
        .put("generation", 2).put("issueKey", random());
    assertThat(call("issue", body, gateway, null).code()).isEqualTo("REAUTHENTICATION_REQUIRED");
    long afterIssue = first.expiresAtMs() - TTL_MS + 1;
    long observed = Math.max(System.currentTimeMillis(), afterIssue);
    body.set("proof", json.valueToTree(new Proof("HUMAN", "BATCH_V1", "FIRST_ROUND",
        afterIssue, observed, observed + 10_000)));
    var second = view(call("issue", body, gateway, null));
    assertThat(second.generation()).isEqualTo(2);
    assertThat(second.mandateRef()).isNotEqualTo(first.mandateRef());
    var expiry = new Expire(second.mandateRef(), 2, 1, ANALYSIS, "FIRST_ROUND_COMPLETE", random());
    assertThat(view(call("expire", expiry, gateway, null)).state()).isEqualTo("EXPIRED");
    assertThat(view(call("expire", expiry, gateway, null)).version()).isEqualTo(2);
    body.put("previousMandateRef", second.mandateRef()).put("generation", 3).put("issueKey", random());
    assertThat(call("issue", body, gateway, null).code()).isEqualTo("MANDATE_NOT_RENEWABLE");
    assertThat(audit("ISSUED")).isEqualTo(2);
  }

  @Test
  void operatorMustHaveTheConfiguredThsClientAndAuthority() throws Exception {
    var mandate = issue();
    when(rights.fetch(any(), anyLong(), anyLong(), eq("revoke"), isNull(), anyString()))
        .thenAnswer(call -> revoker("other-human", "plan-client", true))
        .thenAnswer(call -> revoker("other-human", "ths-test", false))
        .thenAnswer(call -> revoker("authorized-operator", "ths-test", true));
    assertThat(revoke(mandate).code()).isEqualTo("REVOCATION_DENIED");
    assertThat(revoke(mandate).code()).isEqualTo("REVOCATION_DENIED");
    assertThat(revoke(mandate).status()).isEqualTo(200);
    assertThat(db.sql("select actor_id from ouf_authorization.analysis_mandate_audit where outcome='REVOKED'")
        .query(String.class).single()).isEqualTo("authorized-operator");
  }

  @Test
  void staleExternalProofNeverIdentifiesTheRevoker() throws Exception {
    var mandate = issue();
    when(rights.fetch(any(), anyLong(), anyLong(), eq("revoke"), isNull(), anyString()))
        .thenAnswer(call -> stale(revoker("other-human", "ths-test", false)))
        .thenAnswer(call -> stale(revoker("owner-test", "plan-client", false)));
    for (int attempt = 0; attempt < 2; attempt++) {
      var reply = revoke(mandate);
      assertThat(reply.status()).isEqualTo(503);
      assertThat(reply.code()).isEqualTo("RIGHTS_EVIDENCE_INVALID");
    }
    assertThat(db.sql("""
        select count(*) from ouf_authorization.analysis_mandate_audit where actor_id in ('other-human','owner-test')
          and outcome not in ('ISSUED','ADMITTED')
        """).query(Long.class).single()).isZero();
  }

  private static Evidence stale(Evidence fresh) {
    long past = System.nanoTime() - 1_000_000_000L;
    return new Evidence(fresh.value(), fresh.observedAtMs(), fresh.observedAtMs() + 500, past, past);
  }

  private String publish(long version) {
    var bundle = new PolicyBundle(bundleId, version, Instant.now(), List.of(), List.of());
    var published = policies.publish(bundle, "policy-test");
    policies.activate(published.bundleId(), published.version());
    return published.contentHash().substring(7);
  }

  private Evidence current(boolean active, String epoch, String policyBundle, String grant) {
    var value = json.createObjectNode().put("active", active).put("allowed", true)
        .put("policyEpoch", epoch).put("policyBundleHash", policyBundle).put("decisionRef", "decision-test")
        .put("acr", "mfa").put("scope", String.join(" ", SCOPE));
    value.putArray("roles").add("human");
    var grants = value.putObject("grants");
    OPERATIONS.forEach(operation -> grants.put(operation, grant.repeat(64)));
    return evidence(value);
  }

  private Evidence revoker(String subject, String client, boolean operatorAuthorized) {
    return evidence(json.createObjectNode().put("active", true).put("allowed", true).put("actorType", "HUMAN")
        .put("issuer", "issuer:test").put("tenant", "tenant-test").put("subject", subject).put("client", client)
        .put("operatorAuthorized", operatorAuthorized));
  }

  private static Evidence evidence(JsonNode value) {
    long now = System.currentTimeMillis();
    long tick = System.nanoTime();
    return new Evidence(value, now, now + 30_000, tick, tick);
  }

  private View issue() throws Exception { return view(call("issue", command(proof()), gateway, null)); }

  private void assertAdmissionReceipt(View mandate) throws Exception {
    long before = System.currentTimeMillis();
    var admitted = call("admit", admit(mandate), gateway, null);
    var receipt = ((ObjectNode) admitted.value()).remove("receiptContext");
    assertThat(view(admitted)).isEqualTo(mandate);
    assertThat(receipt).isNotNull();
    assertThat(receipt.path("validUntilMs").isIntegralNumber()).isTrue();
    long deadline = receipt.path("validUntilMs").longValue();
    assertThat(deadline).isGreaterThan(before).isLessThanOrEqualTo(System.currentTimeMillis() + 30_000)
        .isLessThanOrEqualTo(mandate.expiresAtMs());
    assertThat(receipt).isEqualTo(json.readTree("""
        {"issuer":"issuer:test","tenant":"tenant-test","subject":"owner-test","client":"plan-client",
         "workload":"mcp-test","actorType":"HUMAN","decisionRef":"decision-test","acr":"mfa",
         "scope":["ouf.semantic.discovery","ouf.semantic.search"],"roles":["human"],"validUntilMs":%d}
        """.formatted(deadline)));
  }

  private static Proof proof() {
    long now = System.currentTimeMillis();
    return new Proof("HUMAN", "BATCH_V1", "FIRST_ROUND", now - 10_000, now, now + 30_000);
  }

  private ObjectNode renewal(Issue command, View previous) {
    ObjectNode body = json.valueToTree(command);
    body.put("previousMandateRef", previous.mandateRef()).put("expectedVersion", previous.version())
        .put("generation", previous.generation() + 1).put("issueKey", random());
    long afterIssue = previous.expiresAtMs() - TTL_MS + 1;
    long observed = Math.max(System.currentTimeMillis(), afterIssue);
    body.set("proof", json.valueToTree(new Proof("HUMAN", "BATCH_V1", "FIRST_ROUND",
        afterIssue, observed, observed + 10_000)));
    return body;
  }

  private static Issue command(Proof proof) {
    String key = random();
    return new Issue(ANALYSIS, random(), random(), "c".repeat(64), "issuer:test", "tenant-test", "owner-test",
        "plan-client", "mcp-test", random(), key, key, EPOCH, SCOPE, 1, 0L, null, proof, null);
  }

  private ObjectNode fileUnitCommand(String format, String unit) {
    var file = command(proof());
    boolean csv = "CSV".equals(format);
    String media = csv ? "text/csv" : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    String columns = "[{\"name\":\"id\",\"dataType\":\"LONG\",\"nullable\":false,\"distinctValues\":1}]";
    String metadata = csv ? "{\"delimiter\":\",\",\"rows\":1}" : """
        {"reader":"ouf.xlsx-cell-text.v1","sheets":[
          {"sheet":"First","sheetIndex":0,"headerRow":1,"rows":1,"columns":%s},
          {"sheet":"Second","sheetIndex":1,"headerRow":1,"rows":1,"columns":%s}]}
        """.formatted(columns, columns);
    db.sql("""
        insert into ouf_onboarding.managed_file_asset
          (asset_id, staging_ref, content_hash, media_type, size_bytes, uploaded_by, retention_ref, tenant_id, status)
        values (:asset, :staging, :hash, :media, 1, :subject, 'retention://fixture', :tenant, 'PROFILED')
        """).param("asset", id(file.assetId())).param("staging", "object://staging/" + file.assetId())
        .param("hash", "sha256:" + file.schemaHash()).param("media", media).param("subject", file.subject())
        .param("tenant", file.tenant()).update();
    db.sql("""
        insert into ouf_onboarding.file_profile
          (profile_id, asset_id, version, format, metadata, inferred_schema, candidate_keys, sample_ref, redacted_sample)
        values (:profile, :asset, 1, :format, cast(:metadata as jsonb), cast(:columns as jsonb),
          '[]', 'object://sample/fixture', '[]')
        """).param("profile", id(file.profileId())).param("asset", id(file.assetId())).param("format", format)
        .param("metadata", metadata).param("columns", columns).update();
    if (csv) confirmCsv(files,id(file.assetId()),id(file.profileId()),file.tenant(),file.subject());
    var reference=csv
        ? it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.reference(files,id(file.assetId()),id(file.profileId()),file.tenant(),file.subject(),unit)
        : it.comune.trieste.ouf.onboarding.application.ChatUnitFixture.sheet(files,id(file.assetId()),id(file.profileId()),unit);
    String digest=reference.schemaHash();
    ObjectNode command = json.valueToTree(file);
    command.put("schemaHash", digest.substring(7)).putObject("unitProfileRef").put("profileId", file.profileId())
        .put("profileVersion", 1).put("unitRef", unit).put("schemaHash", digest);
    return command;
  }

  private ObjectNode apiCommand() {
    var file = command(proof());
    String sourceId = "mandate-" + file.profileId();
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot (
          profile_id, tenant_id, binding_ref, collection, source_id, profile_version, prepared_by,
          schema_version, fields_sha256, source_schema, unit_profile, schema_hash, extraction, readiness, status)
        values (:id, :tenant, :binding, 'collection', :source, 1, :subject,
          'v1', :hash, '{}', '{}', :digest, '{}', '{}', 'READY')
        """).param("id", id(file.profileId())).param("tenant", file.tenant()).param("subject", file.subject())
        .param("binding", "gateway://sources/" + sourceId).param("source", sourceId).param("hash", file.schemaHash())
        .param("digest", "sha256:" + file.schemaHash())
        .update();
    ObjectNode command = json.valueToTree(file);
    command.put("assetId", "").putObject("unitProfileRef").put("profileId", file.profileId())
        .put("profileVersion", 1).put("unitRef", "collection:0").put("schemaHash", "sha256:" + file.schemaHash());
    return command;
  }

  private static Admit admit(View mandate) {
    return new Admit(mandate.mandateRef(), mandate.generation(), 1, ANALYSIS, "mcp-test", EPOCH,
        "semantic.search.batch", "d".repeat(64), random(), random(), null);
  }

  private Reply revoke(View mandate) throws Exception {
    return call("revoke", new Revoke(mandate.mandateRef(), mandate.generation(), 1, random()), gateway,
        "Bearer test");
  }

  private View read(View mandate) throws Exception {
    return view(call("read", new Read(mandate.mandateRef(), mandate.generation()), gateway, null));
  }

  private View view(Reply reply) throws Exception {
    assertThat(reply.status()).withFailMessage("Unexpected response: %s", reply.value()).isEqualTo(200);
    return json.treeToValue(reply.value(), View.class);
  }

  private Reply call(String action, Object body, X509Certificate peer, String bearer) throws Exception {
    var request = post(PREFIX + action).secure(true).contentType("application/json")
        .content(json.writeValueAsBytes(body));
    if (peer != null) request.requestAttr(CERTIFICATE, new X509Certificate[] {peer});
    if (bearer != null) request.header("Authorization", bearer);
    var response = mvc.perform(request).andReturn().getResponse();
    return new Reply(response.getStatus(), json.readTree(response.getContentAsByteArray()),
        response.getHeader("Retry-After"));
  }

  private long audit(String outcome) {
    return db.sql("select count(*) from ouf_authorization.analysis_mandate_audit where outcome=:outcome")
        .param("outcome", outcome).query(Long.class).single();
  }

  private static X509Certificate certificate(byte[] encoded) throws Exception {
    var certificate = mock(X509Certificate.class);
    when(certificate.getEncoded()).thenReturn(encoded);
    return certificate;
  }

  private static String random() { return UUID.randomUUID().toString(); }

  private static void await(CountDownLatch latch) throws InterruptedException {
    assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
  }

  private record Reply(int status, JsonNode value, String retryAfter) {
    String code() { return value.path("code").asText(); }
  }
}
