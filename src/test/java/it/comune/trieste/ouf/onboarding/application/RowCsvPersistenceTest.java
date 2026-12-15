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
    "ouf.onboarding.row-model.csv-resume-initial-ms=3600000",
    "ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true",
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
  @Autowired SourceApiRecovery recovery;
  @MockitoBean ManagedFileStagingStore store;
  @MockitoBean RowControlGateway channel;
  @MockitoBean RowSemantic semantic;
  @MockitoBean RowModelArchive archive;
  @MockitoBean AuthorizationPolicyRegistry grants;
  private final UUID asset=UUID.randomUUID(),profile=UUID.randomUUID();
  private final String tenant=UUID.randomUUID().toString();
  private final PrincipalContext user=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp",
      "acr","issuer","audience",Set.of(PREPARE,READ,RowModelService.REVIEW,"ouf.managed-source.onboarding.create"));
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
    source=RowCsv.source(id,pin.get("unitProfileRef"),"projection-1",meta.get("delimiter").asText(),bytes);
    assertThat(pin.path("profileHash").textValue()).isEqualTo(hash(source));
    assertThat(source.path("schemaHash")).isNotEqualTo(pin.at("/unitProfileRef/schemaHash"));
    assertThat(pin.has("plan")).isFalse();
    assertThat(csv.source(mcp(),()->user,profile,1)).isEqualTo(source);
    assertThatThrownBy(()->csv.source(worker(RowCsvPractice.PIN),()->user,profile,1)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->csv.source(mcp(),()->user,profile,2)).isInstanceOf(DomainFailure.class);
    var other=new PrincipalContext("different",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",Set.of(RowCsvPractice.PIN));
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
      var selection=new RowCsvTerms(callback(0).get("model"),pin);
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

  @Test void confirmedCsvRestartsAtPreflightAndPublishesOnce() {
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
    var worker=new RowCsvExecution(db,transactions,Optional.of(channel),publications,compiler,
        new RuntimePublicationEnvelope(JSON,tenant,2097152),grants,semantic,storage);
    Map.of("reader","worker-i","udp","worker-u","tenant",tenant,"policy","1","environment","test")
        .forEach((name,value)->org.springframework.test.util.ReflectionTestUtils.setField(worker,name,value));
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
    db.sql("update ouf_onboarding.csv_execution set next_at=clock_timestamp() where practice_id=:p").param("p",scope.practiceRef()).update();
    worker.resume();
    assertThat(csv.read(user,id,scope.practiceRef())).containsEntry("state","RESERVED");
    worker.resume();
    assertThat(calls).containsExactly("PREFLIGHT-INGESTION_RUNTIME","PREFLIGHT-INGESTION_RUNTIME","CHECK-INGESTION_RUNTIME","CHECK-UDP");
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
