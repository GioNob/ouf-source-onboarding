package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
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
  @Autowired ManagedFileService files;
  @Autowired RowCsvPractice csv;
  @Autowired RowCsvExecution configured;

  @AfterEach void restoreExecution() {
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"execution",configured);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",false);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"localKey",false);
  }
  @Autowired SourceApiRecovery recovery;
  @MockitoBean ManagedFileStagingStore store;
  @MockitoBean RowControlGateway channel;
  @MockitoBean RowSemantic semantic;
  @MockitoBean RowModelArchive archive;
  @MockitoBean AuthorizationPolicyRegistry grants;
  private final UUID asset=UUID.randomUUID(),profile=UUID.randomUUID();
  private final String tenant=UUID.randomUUID().toString();
  private final PrincipalContext user=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp",
      "acr","issuer","audience",Set.of(PREPARE,READ,RowModelService.REVIEW,"ouf.managed-source.onboarding.create",
          "ouf.managed-source.preview"));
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

  @BeforeEach void profileAndOpen(TestInfo info) throws Exception {
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",info.getTags().contains("columnAccess"));
    vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var bytes=vector.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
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
    var meta=JSON.createObjectNode().put("rows",2);
    meta.set("delimiter",template.at("/projection/delimiter"));
    db.sql("""
        insert into ouf_onboarding.file_profile
          (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample)
        values(:p,:a,1,'CSV',cast(:m as jsonb),cast(:columns as jsonb),'[]','object://sample/fixture','[]')
        """).param("p",profile).param("a",asset).param("m",canonical(meta)).param("columns",canonical(columns)).update();
    var unit=files.unitView(asset,profile,tenant,"author","UNIT","table:0",null,null,null);
    open=vector.get("create").deepCopy();
    open.put("assetId",asset.toString()).put("commandKey",UUID.randomUUID().toString());
    ((ObjectNode)open.get("unitProfileRef")).put("profileId",profile.toString()).put("schemaHash",(String)unit.get("schemaHash"));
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
    pin=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1);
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
    assertThat(csv.source(mcp(),()->user,profile,1)).isEqualTo(source);
    assertThatThrownBy(()->csv.source(worker(RowCsvPractice.PIN),()->user,profile,1)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->csv.source(mcp(),()->user,profile,2)).isInstanceOf(DomainFailure.class);
    assertThat(csv.pin(mcp(),()->user,profile,1)).isEqualTo(pin);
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
      return vector.get("terms").deepCopy();
    });
  }

  private ObjectNode proposal(int round) {
    ObjectNode command=vector.at("/rounds/"+round+"/proposal").deepCopy();
    command.put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString());
    var basis=(ObjectNode)command.get("basis");
    basis.put("tenant",tenant).put("analysisId",scope.analysisId().toString()).set("source",source);
    if (round>0) ((ObjectNode)basis.at("/plan/change")).put("previousBasisHash",hash(proposal(0).get("basis")));
    return command;
  }

  private ObjectNode callback(int round) {
    ObjectNode body=vector.at("/rounds/"+round+"/callback").deepCopy();
    body.put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString());
    ObjectNode model=proposal(round).get("basis").deepCopy();
    var result=(ObjectNode)body.at("/model/result");
    result.set("binding",RowModel.binding(model));
    model.set("result",result);
    body.set("model",model);
    return body;
  }

  private final PrincipalContext human=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,
      null,"acr","issuer","audience",user.scopes());

  private Map<String,Object> controlledCard() {
    RowCsvAccessTest.restrict((ObjectNode)vector.at("/rounds/0/proposal/basis"));
    var terms=(com.fasterxml.jackson.databind.node.ArrayNode)vector.at("/terms/terms");
    terms.remove(3);
    if(csv.localKeyEnabled()) terms.remove(1);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      int version=request.required("expectedVersion").intValue();
      var body=callback(0).put("expectedVersion",version);
      ObjectNode model=request.get("basis").deepCopy();
      var result=(ObjectNode)body.at("/model/result");
      result.set("binding",RowModel.binding(model));
      model.set("result",result);
      body.set("model",model);
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,version,hash(source),0,2);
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
    csv.propose(()->user,scope,1,proposal);
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(pin.get("unitProfileRef")),binding);
    var review=csv.prepare(user,command,hash(JSON.valueToTree(command)));
    assertThat(review).doesNotContainKey("accessRevision");
    assertThat(csv.card(human,(UUID)review.get("challengeId"),scope.practiceRef()))
        .containsEntry("columnAccess",true).containsKey("personalWarnings");
    return review;
  }

  private RowCsvAccess.Command selection(Map<String,Object> card,List<Integer> open) {
    return new RowCsvAccess.Command((String)card.get("configurationHash"),(int)card.get("version"),
        UUID.randomUUID(),open,List.of());
  }

  @Test @Tag("columnAccess") void pinKeepsCreationPolicyWhenDisabled() {
    assertThat(pin.path("accessPolicyRef").textValue()).isEqualTo("urn:ouf:csv:access:v1");
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",false);
    assertThat(csv.pin(mcp(),()->user,profile,1)).isEqualTo(pin);
  }

  @Test void historicalPinStaysUnchangedWhenEnabled() {
    assertThat(pin.has("accessPolicyRef")).isFalse();
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",true);
    assertThat(csv.pin(mcp(),()->user,profile,1)).isEqualTo(pin);
  }

  @Test @Tag("columnAccess") void firstProposalCannotOmitEveryPolicy() {
    var p=proposal(0);
    for (var leaf:p.at("/basis/plan/leaves")) {
      ((ObjectNode)leaf).put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON).remove("policyRef");
    }
    assertThatThrownBy(()->csv.propose(()->user,scope,1,p)).hasMessage("ACCESS_POLICY_REQUIRED");
    verify(semantic,never()).assess(eq(tenant),any());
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
        SourceUnitProfiles.Reference.parse(pin.get("unitProfileRef")),binding);
    var second=csv.prepare(user,prepare,hash(JSON.valueToTree(prepare)));
    var challenge=(UUID)second.get("challengeId");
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
    csv.decide(human,next,practice,"confirm",new Decision((String)current.get("configurationHash"),7),"test");
    verify(semantic,times(2)).assess(eq(tenant),any());
  }

  @Test void accessIsOffByDefault() {
    var p=proposal(0);
    RowCsvAccessTest.restrict((ObjectNode)p.get("basis"));
    assertThatThrownBy(()->csv.propose(()->user,scope,1,p)).isInstanceOf(SecurityException.class);
    verify(semantic,never()).assessCsv(anyString(),any(),any());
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
      doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any());
    due();
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    if ("recovery".equals(end)) {
      assertThat(csv.access(human,old,practice,edit)).containsEntry("version",7);
      return;
    }
    verify(semantic,times(1)).assess(eq(tenant),any());
    if ("exhaustion".equals(end)) assertThat(db.sql("select paused and attempts=128"+WORK)
        .param("t",tenant).query(Boolean.class).single()).isTrue();
    else assertThatThrownBy(()->csv.access(human,old,practice,edit)).isInstanceOf(SecurityException.class);
  }

  @Test void duplicateTimeoutTwoRevisionsAndLateCallback() {
    var opening=csv.open(user,open,"retry");
    var receipts=new ArrayList<RowModelArchive.Event>();
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      int round=request.at("/basis/revision").intValue()-1;
      int version=2+round*4;
      var expected=proposal(round);
      expected.remove(List.of("commandKey","batchId"));
      expected.put("expectedVersion",version);
      assertThat(request).isEqualTo(expected);
      var evidence=worker(RowFileReview.EVIDENCE);
      assertThatThrownBy(()->csv.evidence(()->evidence,scope,version,hash(source),1,1)).isInstanceOf(DomainFailure.class);
      for (int i=0;i<2;i++) assertThat(csv.evidence(()->evidence,scope,version,hash(source),i,1).get("offset").asInt()).isEqualTo(i);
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
      var saved=csv.propose(()->user,scope,v,proposal);
      assertThat(csv.open(user,open,"lost-reply")).isEqualTo(opening);
      var query=proposal.deepCopy();
      query.remove(List.of("basis","practiceRef","expectedVersion"));
      query.put("operation","PROPOSE").put("requestHash",hash(JSON.createArrayNode().add("PROPOSE").add(proposal)));
      var receipt=csv.reconcile(user,query);
      assertThat(receipt.size()).isEqualTo(5);
      assertThat(receipt.path("requestHash")).isEqualTo(query.get("requestHash"));
      assertThat(receipt.path("status").asText()).isEqualTo("SUCCEEDED");
      assertThat(receipt.path("version").asInt()).isEqualTo(v+2);
      assertThatThrownBy(()->csv.reconcile(user,query.deepCopy().put("requestHash",hash(query)))).isInstanceOf(DomainFailure.class);
      var read=proposal.deepCopy();
      read.remove(List.of("basis","commandKey","expectedVersion"));
      read.put("contract",RowV2.CONTRACT).put("view","ROW_MODEL").set("unitProfileRef",pin.get("unitProfileRef"));
      var row=csv.row(user,scope,read);
      assertThat(row.size()).isEqualTo(9);
      assertThat(row.path("analysisId")).isEqualTo(proposal.get("batchId"));
      assertThat(row.path("model")).isEqualTo(callback(i).get("model"));
      assertThat(row.path("evidenceVerified").asBoolean()).isTrue();
      assertThat(csv.propose(()->user,scope,v,proposal)).isEqualTo(saved);
      assertThat(saved.get("state")).isEqualTo("PASS");
      var command=new Prepare(id,scope.practiceRef(),v+2,UUID.randomUUID().toString(),null,null,
          SourceUnitProfiles.Reference.parse(pin.get("unitProfileRef")),
          new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString()));
      var review=csv.prepare(user,command,hash(JSON.valueToTree(command)));
      var challenge=(UUID)review.get("challengeId");
      var card=csv.card(user,challenge,scope.practiceRef());
      if (i==0) {
        // Adapt only the dynamic fixture identifiers and the generated receipt.
        var changes=(ObjectNode)vector.get("changes");
        var reviewInput=JSON.createObjectNode();
        reviewInput.set("batchId",proposal.get("batchId"));
        reviewInput.set("configuration",new RowCsvTerms(callback(0).get("model"),pin).configuration((ObjectNode)vector.get("terms")));
        reviewInput.set("pin",pin);
        reviewInput.set("model",callback(0).get("model"));
        reviewInput.put("receiptRef",receipts.getFirst().id().toString());
        var fixture=reviewInput.deepCopy();
        fixture.set("pin",vector.get("pin"));
        fixture.set("model",vector.at("/rounds/0/callback/model"));
        fixture.set("receiptRef",vector.at("/rounds/0/receipt/receiptRef"));
        assertThat(changes.get("configurationHash").asText()).isEqualTo(hash(fixture));
        var decision=JSON.convertValue(changes.deepCopy().put("configurationHash",hash(reviewInput)),Decision.class);
        assertThat(decision.configurationHash()).isEqualTo(card.get("configuration_hash"));
        var other=new PrincipalContext("second",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",user.scopes());
        assertThatThrownBy(()->csv.card(other,challenge,scope.practiceRef())).isInstanceOf(SecurityException.class);
        for (String action:List.of("confirm","changes","reject"))
          assertThatThrownBy(()->csv.decide(other,challenge,scope.practiceRef(),action,decision,"test"))
              .isInstanceOf(SecurityException.class);
        assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","IN_REVIEW");
        csv.decide(user,challenge,scope.practiceRef(),"changes",decision,"test");
        assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","CHANGES_REQUESTED");
      } else {
        assertThat(card).containsKeys("previousPlan","previousFeedback","configuration");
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
    assertThatThrownBy(()->csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),0,1))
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
      assertThat(row).containsEntry("incident",null).containsEntry("phase","APPROVED").containsEntry("later",true)
          .containsEntry("fence",null).containsKey("waiting_since");
      assertThat(row.get("waiting_reason")).isNotNull();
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
    when(grants.csvRead(eq(tenant),eq(id),anyString(),anyString())).thenAnswer(call->
        new AuthorizationPolicyRegistry.CurrentRead(worker("ouf.onboarding.configuration.read"),
          new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.ReadProof("fixture",1,java.time.Instant.now().plusSeconds(7200))));
  }

  private void dueNow() {
    db.sql("update ouf_onboarding.csv_execution set next_at=clock_timestamp() where practice_id=:p")
        .param("p",scope.practiceRef()).update();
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
    for(int i=0;i<6;i++) {
      dueNow();
      execution(channel).resume();
      phase("PREFLIGHT");
    }
    // After the first waits the delay stays within 15 minutes.
    assertThat(db.sql("""
        select next_at between clock_timestamp()+interval '10 minutes' and clock_timestamp()+interval '15 minutes'
        from ouf_onboarding.csv_execution where practice_id=:p
        """).param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
    var waiting=csv.read(user,id,scope.practiceRef());
    Map<?,?> poll=(Map<?,?>)RowSchema.next(waiting.get("next"));
    assertThat(poll.get("action")).isEqualTo("POLL");
    assertThat((String)poll.get("userMessage")).contains("permesso","In attesa dal","prossimo tentativo");
    var first=executionDocument("facts");
    db.sql("update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '25 hours',attempts=128 where practice_id=:p")
        .param("p",scope.practiceRef()).update();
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
    assertThat(incident()).isEqualTo("INVALID");
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","BLOCKED");
    dueNow();
    execution(channel).resume();
    assertThat(incident()).isEqualTo("INVALID");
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
  @Test void unrelatedPermissionKeepsTheRunAndAWithdrawnOneSuspendsIt() throws Exception {
    publishCsv();
    var previous=db.sql("select bundle_id,version from ouf_authorization.active_policy_bundle where singleton_key").query().singleRow();
    String pkg="it.comune.trieste.ouf.onboarding.authorization.";
    var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var registry=new AuthorizationPolicyRegistry(db,mapper,new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(mapper));
    var registries=mock(org.springframework.beans.factory.ObjectProvider.class);
    when(registries.getObject()).thenReturn(registry);
    var clients=mock(org.springframework.beans.factory.ObjectProvider.class);
    when(clients.getIfAvailable()).thenReturn((it.comune.trieste.ouf.onboarding.authorization.CsvExecutionRule.Clients)
        (t,producer)->producer.equals("ONBOARDING")?"onboarding-w":"authorization-w");
    var ruleType=Class.forName(pkg+"CsvExecutionRule").getDeclaredConstructors()[0];
    ruleType.setAccessible(true);
    var rule=ruleType.newInstance(true,true,tenant,"onboarding-w","worker-i","worker-u",clients);
    var ownerType=Class.forName(pkg+"CsvRowAuthority").getDeclaredConstructors()[0];
    ownerType.setAccessible(true);
    org.springframework.test.util.ReflectionTestUtils.setField(registry,"executionRule",rule);
    org.springframework.test.util.ReflectionTestUtils.setField(registry,"csvOwner",
        ownerType.newInstance(db,registries,rule,"issuer","audience","revoker","revoke"));
    var now=java.time.Instant.now();
    List<it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant> members=org.springframework.test.util.ReflectionTestUtils
        .invokeMethod(rule,"compile",tenant,now.minusSeconds(60),now.plusSeconds(90000));
    var capabilities=java.util.stream.Stream.concat(members.stream().map(g->g.capabilityId()),java.util.stream.Stream.of("other")).distinct().map(c->
        new it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor(c,c.endsWith(".read")?"READ":"COMMAND",
            c.equals(RowCsvGrant.CONTENT)?"ouf.internal.object-storage.read":c,Set.of(PrincipalContext.ActorType.SERVICE))).toList();
    var unrelated=new it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant("unrelated","other",tenant,"someone",null,null,
        now.minusSeconds(60),now.plusSeconds(600));
    String bundle="csv-resume-"+tenant;
    java.util.function.BiConsumer<Integer,List<it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant>> activate=(version,list)->
        transactions.executeWithoutResult(status->registry.publishAndActivate(
            new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(bundle,version,now,capabilities,list),"test"));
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
      var decided=new AuthorizationPolicyRegistry.ReaderAudit(original.getFirst(),"worker-i","worker-i",reader.proof().grant(),1);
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
            new AuthorizationPolicyRegistry.ReaderAudit(original.getFirst(),client,client,reader.proof().grant(),1),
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
      assertThat(db.sql("select count(*) from ouf_onboarding.row_live_decision where source_id=:s and stream like '%worker-i%'")
          .param("s",id).query(Integer.class).single()).isZero();
    } finally {
      db.sql("update ouf_authorization.active_policy_bundle set bundle_id=:b,version=:v where singleton_key")
          .param("b",previous.get("bundle_id")).param("v",previous.get("version")).update();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"APPROVED","PREFLIGHT","CHECKING"})
  void publicationStartsWithMostOfTheDayAhead(String phase) {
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
      var reply=JSON.createObjectNode().put("consumer",to).put("compatible",true)
          .put("attestationRef",to.equals("UDP")?UUID.randomUUID().toString():"ingestion:"+hash(body).substring(7));
      reply.set("expiresAt",executionDocument("facts").get("attestationExpiresAt"));
      for(String k:List.of("configurationHash","configRevision","bundleHash")) reply.set(k,body.get("mapping").get(k));
      return reply;
    });
    for(int i=0;i<List.of("APPROVED","PREFLIGHT","CHECKING").indexOf(phase);i++) execution(channel).resume();
    phase(phase);
    db.sql("""
        update ouf_onboarding.csv_execution set started_at=clock_timestamp()-interval '23 hours 59 minutes 40 seconds' where practice_id=:p
        """).param("p",scope.practiceRef()).update();
    for(int i=0;i<3;i++) {
      dueNow();
      execution(channel).resume();
    }
    phase("PUBLISHED");
    assertThat(db.sql("select started_at>clock_timestamp()-interval '1 minute' from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",scope.practiceRef()).query(Boolean.class).single()).isTrue();
  }

  @Test void changedVocabularyIsToldToThePerson() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    execution(channel).resume();
    phase("PREFLIGHT");
    doReturn(new RowSemantic.Release(vector.at("/pin/catalog"),JSON.getNodeFactory().textNode("next"))).when(semantic).catalog(tenant);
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

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"BUDGET,SAME","INTERVENTION,SAME","VETO,SAME","BUDGET,OLDER","BUDGET,OWNER","BUDGET,CONTENT"})
  void replacedPracticeIsNotReopened(String code,String other) {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    var channel=mock(RowControlGateway.class);
    healthy(channel);
    var p=scope.practiceRef();
    var challenge=db.sql("select challenge_id from ouf_onboarding.csv_execution where practice_id=:p").param("p",p).query(UUID.class).single();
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
    copy("approval_challenge","challenge_id",challenge,Map.of("challenge_id",confirmed,"onboarding_version_id",next,"source_id",again,
        "confirmed_at",java.time.Instant.now().plusSeconds(other.equals("OLDER")?-86400:5).toString()));
    transactions.executeWithoutResult(status->{
      // The analysis of the second practice is not needed here: skip its foreign keys.
      db.sql("set local session_replication_role=replica").update();
      db.sql("insert into ouf_onboarding.csv_execution(practice_id,challenge_id,binding,next_at) values(:p,:c,:b,clock_timestamp()+interval '1 day')")
          .param("p",next).param("c",confirmed).param("b",hash(pin)).update();
    });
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
      assertThat(read).containsEntry("state","BLOCKED");
      assertThat((String)read.get("message")).contains("sostituita","più recente").doesNotContain("Ricarica");
    } else phase("PREFLIGHT");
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
        update ouf_onboarding.csv_execution set next_at=clock_timestamp()
        where practice_id=:p and next_at>clock_timestamp() and fence is null and attempts>0
        """).param("p",scope.practiceRef()).update()).isOne();
  }

  private void publishCsv() {
    duplicateTimeoutTwoRevisionsAndLateCallback();
    db.sql("""
        insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
        values('csv-test',1,clock_timestamp(),'fixture','csv-test','{}') on conflict do nothing
        """).update();
    db.sql("""
        insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version)
        values(true,'csv-test',1) on conflict do nothing
        """).update();
    when(grants.csvRead(eq(tenant),eq(id),anyString(),anyString())).thenAnswer(call->
        new AuthorizationPolicyRegistry.CurrentRead(worker("ouf.onboarding.configuration.read"),
          new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.ReadProof("fixture",1,java.time.Instant.now().plusSeconds(7200))));

    var routes=new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("test-onboarding",hash(source),
        RowCsvGrant.CONTENT,java.time.Instant.now().plusSeconds(3600)),hash(pin));
    when(channel.csvProfile(anyString(),eq(id))).thenReturn(routes);
    var worker=execution(channel);
    worker.resume();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","CANDIDATE_FROZEN").doesNotContainKey("publicationRef");
    var owner=new CsvExecutionAccess(db,grants,Optional.of(channel),"worker-i","worker-u");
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
    var calls=new ArrayList<String>();
    var checkFailures=new HashSet<String>();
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
          if(checkFailures.add(recipient)) {
            if("UDP".equals(recipient)) throw new org.springframework.transaction.CannotCreateTransactionException(
                "test",new java.sql.SQLTransientConnectionException());
            throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60));
          }
          var reply=JSON.createObjectNode().put("consumer",recipient).put("compatible",true)
              .put("attestationRef",recipient.equals("UDP")?UUID.randomUUID().toString():"ingestion:"+hash(body).substring(7))
              .put("expiresAt",routes.profile().policyUntil().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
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
    assertThat(calls).containsExactly("PREFLIGHT-INGESTION_RUNTIME","PREFLIGHT-INGESTION_RUNTIME",
        "CHECK-INGESTION_RUNTIME","CHECK-INGESTION_RUNTIME","CHECK-UDP","CHECK-INGESTION_RUNTIME","CHECK-UDP");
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

  @Test void confirmedCsvRestartsAtPreflightAndPublishesOnce() {
    publishCsv();
    var owner=new CsvExecutionAccess(db,grants,Optional.of(channel),"worker-i","worker-u");
    var ingestion=ingestion(CsvExecutionAccess.CANDIDATE);
    var query=executionDocument("facts").retain("scope","candidateHash","evidenceHash");
    assertThat(owner.candidate(ingestion,query).path("state").asText()).isEqualTo("APPROVED");
    db.sql("""
        insert into ouf_authorization.row_iam_revocation
          (event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id)
        values(gen_random_uuid(),'fixture',:t,:s,'worker-i',1,clock_timestamp(),'revoker')
        """).param("t",tenant).param("s",id).update();
    assertThatThrownBy(()->owner.candidate(ingestion,query)).isInstanceOf(SecurityException.class);
    var restarted=new CsvExecutionAccess(db,grants,Optional.of(channel),"worker-i","worker-u");
    assertThatThrownBy(()->restarted.candidate(ingestion,query)).isInstanceOf(SecurityException.class);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","BLOCKED");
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
    var jobs=new RowDelivery(db,"worker-u");
    // Make older fixtures invisible to SKIP LOCKED without consuming their deliveries.
    transactions.executeWithoutResult(status->{
      for(String queue:List.of("control","lot")) {
        String events=queue.equals("control")?"row_control_event":"row_lot_command";
        db.sql("select d.event_id from ouf_onboarding.row_"+queue+"_delivery d join ouf_onboarding."+events+
            " e using(event_id) where e.source_id<>:id and d.state in ('READY','PAUSED','SENDING') for update of d")
            .param("id",id).query(UUID.class).list();
      }
      CompletableFuture.runAsync(()->{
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
        assertThat(new RowDelivery(db,"worker-u").step("UDP",peer)).isTrue();
        assertThat(control.step("INGESTION_RUNTIME",peer)).isTrue();
        assertThat(sent.subList(5,7)).containsExactly("INSTALL-UDP","PUBLISH-INGESTION_RUNTIME");
      }).orTimeout(15,TimeUnit.SECONDS).join();
    });
    var delivery=db.sql("""
        select d.* from ouf_onboarding.row_control_delivery d join ouf_onboarding.csv_execution x
          on x.publication_id=d.event_id where x.practice_id=:p and d.recipient='INGESTION_RUNTIME'
        """).param("p",scope.practiceRef()).query().singleRow();
    assertThat(delivery).containsEntry("state",withdraw?"PAUSED":"ACK").containsEntry("fence",null);
    if(withdraw) {
      assertThat(delivery.get("receipt_ref")).isNull();
      assertThatThrownBy(()->csv.read(user,id,scope.practiceRef())).isInstanceOf(DomainFailure.class);
      assertThat(db.sql("select count(*) from ouf_onboarding.row_live_decision where bundle_ref=:r")
          .param("r",ref).query(Integer.class).single()).isZero();
    }
    assertThat(db.sql("""
        select receipt_ref from ouf_onboarding.csv_delivery_receipt
        where event_id=:e and recipient='INGESTION_RUNTIME' and body_hash=:h
        """).param("e",delivery.get("event_id")).param("h",delivery.get("body_hash")).query(String.class).single())
        .isEqualTo("receipt-INGESTION_RUNTIME");
  }

  private void readerDecisions(String ref) {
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
            jsonb_build_array('MAPPING_READ',cast(:ref as text),service_principal_id)::text,1,:v,11,'read',true,
            decided_at,decided_at+interval '2 hours','fixture',1
          from ouf_authorization.authorization_decision_audit where decision_id=:e
          """).param("t",tenant).param("s",id).param("ref",ref).param("v",scope.practiceRef()).param("e",event).update();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"COMPLETE","BLOCKED","EARLY","LATE"})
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
    var racing=new java.util.concurrent.atomic.AtomicBoolean();
    var barrier=new CyclicBarrier(2);
    when(channel.csvCall(eq(tenant),eq(id),anyString(),eq("UDP"),anyString(),any(),any())).thenAnswer(call->{
      if(unavailable.get()) throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60));
      if("INSTALLED".equals(call.getArgument(4))) return call.getArgument(5,ObjectNode.class).deepCopy().put("state","INSTALLED");
      if(racing.get() && "AUTHORIZATION".equals(call.getArgument(2))) barrier.await(10,TimeUnit.SECONDS);
      return head.deepCopy();
    });
    var worker=execution(channel);
    worker.resume();
    phase("INSTALLING");
    worker.resume();
    advanceRetry("INSTALLING");
    unavailable.set(false);
    execution(channel).resume();
    phase("INSTALLED");
    var client=ingestion("ouf.onboarding.lot-grant.request");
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
    var owner=new CsvExecutionAccess(db,grants,Optional.of(channel),"worker-i","worker-u");
    var udp=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"worker-u","acr","issuer","audience",
        Set.of(CsvExecutionAccess.RUN));
    java.util.function.Function<String,ObjectNode> resolve=op->transactions.execute(status->
        owner.run(udp,JSON.createObjectNode().put("sourceId",id).put("ingestionRunId",lot.get("ingestionRunId").asText())
            .put("operation",op)));
    assertThat(resolve.apply("RAW").get("grantHash").asText()).isEqualTo(hash(pair.get("grant")));
    // A reader without permission at this instant stops every step, although its decisions are still recorded.
    doThrow(new SecurityException()).when(grants).csvRead(eq(tenant),eq(id),anyString(),eq("worker-u"));
    assertThatThrownBy(()->resolve.apply("RAW")).isInstanceOf(SecurityException.class);
    healthy(channel);
    assertThat(owner.file(ingestion(RowCsvGrant.CONTENT),"object://staging/"+asset)).isEqualTo(pin.get("fileHash").asText());
    var digest=hash(lot.get("scope")).substring(7);
    var decision=ingestion("ouf.onboarding.ingestion-decision.read");
    // A21: unavailable UDP cannot become a negative vote, or force another grant.
    unavailable.set(true);
    assertThatThrownBy(()->worker.answer(decision,id,digest,"ONBOARDING")).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.status().value()).isEqualTo(503));
    unavailable.set(false);
    assertThat(execution(channel).answer(decision,id,digest,"ONBOARDING").orElseThrow().get("allowed").booleanValue()).isTrue();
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
    outcome.put("outcomeHash",hash(outcome));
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
    var exchange=new RowExchange(db,grants,new RuntimePublicationEnvelope(JSON,tenant,2097152),"worker-i","worker-u");
    org.springframework.test.util.ReflectionTestUtils.setField(exchange,"csv",worker);
    org.springframework.test.util.ReflectionTestUtils.setField(exchange,"access",owner);
    // COMPLETE reached UDP with its handoffs. For BLOCKED the valid prefix is still in transit.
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
          hash(pin),RowCsvGrant.headQuery(lot));
    });
    assertThat(receipt.duplicate()).isFalse();
    deliverPrefix.run();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state",blocked?"BLOCKED":"OUTCOME_READY");
    assertThatThrownBy(()->owner.file(ingestion(RowCsvGrant.CONTENT),"object://staging/"+asset)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->resolve.apply("RAW")).isInstanceOf(SecurityException.class);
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
      promote.run();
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
    if("LATE".equals(order)) return;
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
    var current=csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1);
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
    assertThat(csv.read(user,id,scope.practiceRef())).containsKey("rules").doesNotContainKey("challengeId");
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(pin.get("unitProfileRef")),
        new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString()));
    assertThatThrownBy(()->csv.prepare(user,command,hash(JSON.valueToTree(command)))).isInstanceOf(DomainFailure.class);
  }

  @Test void unacknowledgedResponseIsReconciledWithoutAnotherDispatch() {
    var proposal=proposal(0);
    when(semantic.assess(eq(tenant),any())).thenReturn(JSON.createObjectNode().put("version",3)
        .put("state","PASS").put("receiptRef",UUID.randomUUID().toString()));
    for (int i=0;i<2;i++)
      assertThatThrownBy(()->csv.propose(()->user,scope,1,proposal)).isInstanceOf(DomainFailure.class);
    verify(semantic,times(1)).assess(eq(tenant),any());
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFYING");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void limitReducedBeforePreparationOrConfirmation(boolean afterPreparation) {
    var proposal=proposal(0);
    when(semantic.assess(eq(tenant),any())).thenAnswer(call->{
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),0,2);
      var e=csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
      return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
    });
    csv.propose(()->user,scope,1,proposal);
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(pin.get("unitProfileRef")),binding);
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
        assertThat(csv.card(user,challenge,scope.practiceRef())).containsEntry("status","INVALIDATED")
            .containsEntry("onboardingState","STALE");
        assertThat(db.sql("select count(*) from ouf_onboarding.csv_execution where practice_id=:p")
            .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
        return;
      }
      var result=csv.prepare(user,command,hash(JSON.valueToTree(command)));
      assertThat(result).containsEntry("state","STALE").containsKey("message").doesNotContainKey("challengeId");
      assertThat(csv.read(user,id,scope.practiceRef())).isEqualTo(result);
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
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),0,2);
      var e=csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
      return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
    });
    csv.propose(()->user,scope,1,proposal);
    var binding=new RowModelBinding(RowV2.CONTRACT,proposal.get("batchId").asText(),scope.analysisId().toString());
    var command=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
        SourceUnitProfiles.Reference.parse(pin.get("unitProfileRef")),binding);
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
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),0,2);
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
    var expected=proposal(0);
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
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any());
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assess(eq(tenant),any());
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_reconcile where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isOne();
  }

  @Test void expiredWorkerCannotSendOrSettleAfterTakeover() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    due();
    var old=recovery.nextAssessment(tenant);
    due();
    var current=recovery.nextAssessment(tenant);
    assertThatThrownBy(()->recovery.beforeDispatch(old.lease())).isInstanceOf(SourceApiFetchPort.Failure.class);
    recovery.settle(old,null,true);
    recovery.beforeDispatch(current.lease());
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_reconcile where practice_id=:p")
        .param("p",scope.practiceRef()).query(Integer.class).single()).isZero();
    recovery.settle(current,null,true);
  }

  @Test void callbackWhilePausedClosesWorkBeforeAnotherDispatch() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),0,2);
    csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
    assertThat(db.sql("select count(*)"+WORK).param("t",tenant).query(Integer.class).single()).isZero();
    csv.resumeOne(tenant);
    verify(semantic,times(1)).assess(eq(tenant),any());
  }

  @Test void transientOutageAndBudgetAreDurableAcrossPolls() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    db.sql("update ouf_onboarding.api_fetch_recovery set started_at=started_at-interval '4 hours', deadline=deadline-interval '4 hours',"+
        "attempts=127 where tenant_id=:t and binding_ref='csv-assessment-v1'").param("t",tenant).update();
    due();
    csv.resumeOne(tenant);
    csv.resumeOne(tenant);
    verify(semantic,times(2)).assess(tenant,assessment());
    assertThat(db.sql("select paused and attempts=128"+WORK).param("t",tenant).query(Boolean.class).single()).isTrue();
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null")
        .param("t",tenant).query(Integer.class).single()).isOne();
    var incident=db.sql("select incident_id"+WORK).param("t",tenant).query(UUID.class).single();
    var operator=new PrincipalContext("operator",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of("ouf.onboarding.quarantine.release"));
    var decision=new SourceApiRecovery.Budget(1,UUID.randomUUID(),"Restored",2,600);
    assertThat(recovery.renew(operator,incident,decision)).containsEntry("generation",2L);
    assertThat(recovery.renew(operator,incident,decision)).containsEntry("generation",2L);
    doAnswer(call->{
      csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),0,2);
      var e=csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0));
      return JSON.createObjectNode().put("state",e.state()).put("version",e.version()).put("receiptRef",e.id().toString());
    }).when(semantic).assess(eq(tenant),any());
    due();
    csv.resumeOne(tenant);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","VERIFIED");
    assertThat(db.sql("select sum(attempts) from ouf_onboarding.api_fetch_session where incident_id=:i")
        .param("i",incident).query(Integer.class).single()).isEqualTo(129);
    assertThat(db.sql("select resolved_at is not null from ouf_onboarding.api_fetch_incident where incident_id=:i")
        .param("i",incident).query(Boolean.class).single()).isTrue();
  }

  @Test void revocationBetweenPagesAlsoDeniesCallback() {
    when(semantic.assess(eq(tenant),any())).thenThrow(transientFailure());
    csv.propose(()->user,scope,1,proposal(0));
    csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),0,1);
    doThrow(new SecurityException()).when(grants).requireCsv(any(),eq(id),anyString());
    assertThatThrownBy(()->csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,2,hash(source),1,1))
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
      assertThatThrownBy(()->a.get()).hasCauseInstanceOf(DomainFailure.class);
    }
    var evidence=worker(RowFileReview.EVIDENCE);
    assertThatThrownBy(()->csv.evidence(()->worker(RowCsvPractice.PIN),scope,2,hash(source),0,1)).isInstanceOf(SecurityException.class);
    var next=new RowSemantic.Release(release.catalog(),JSON.getNodeFactory().textNode("next"));
    when(semantic.catalog(tenant)).thenReturn(release,next);
    assertThatThrownBy(()->csv.evidence(()->evidence,scope,2,hash(source),0,1)).isInstanceOf(DomainFailure.class);
    doThrow(new SecurityException()).when(archive).tableMandate(anyString(),anyString(),anyString(),anyString(),any(),any());
    assertThatThrownBy(()->csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback(0))).isInstanceOf(SecurityException.class);
    csv.invalidate(worker(RowModelService.INVALIDATE),next);
    assertThat(csv.pin(worker(RowCsvPractice.PIN),()->null,profile,1).get("version").asInt()).isEqualTo(2);
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","STALE");
    verify(semantic,times(1)).assess(eq(tenant),any());
  }
}
