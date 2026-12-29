package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowModelContractTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(properties={"ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.semantic-client=verifier",
    "ouf.authorization.analysis-mandate.installation=row-test",
    "ouf.authorization.analysis-mandate.issuer=issuer","ouf.authorization.analysis-mandate.mcp-workload=mcp",
    "ouf.onboarding.source-api.conversation-enabled=true"})
class RowModelPostgresTest {
  @Autowired JdbcClient db;
  @Autowired javax.sql.DataSource dataSource;
  @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
  @Autowired it.comune.trieste.ouf.onboarding.domain.CanonicalHash canonicalHash;
  @Autowired SourceApiConversation conversation;
  @org.springframework.test.context.DynamicPropertySource
  static void publicOrigin(org.springframework.test.context.DynamicPropertyRegistry properties) {
    String origin="https://"+UUID.randomUUID()+".invalid";
    properties.add("ouf.authorization.ths.public-origin",() -> origin);
  }
  @Autowired RowModelArchive archive;
  @Autowired RowModelService configuredService;
  @MockitoBean AuthorizationPolicyRegistry grants;
  // Its background refresh would call the registry while a test is stubbing it.
  @MockitoBean it.comune.trieste.ouf.onboarding.authorization.AuthorizationRuntimeSynchronizer synchronizer;
  @MockitoBean it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRegistry mandates;
  @MockitoBean SourceApiService sources;
  @MockitoBean RowSemantic semantic;
  @MockitoBean RowDraft drafts;
  @Autowired SourceApiRecovery recovery;

  private void policyForTests() {
    var policies=new AuthorizationPolicyRegistry(db,mapper,canonicalHash);
    var bundle=policies.publish(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
        "test-"+UUID.randomUUID(),1,java.time.Instant.now(),List.of(),List.of()),"test");
    policies.activate(bundle.bundleId(),bundle.version());
  }

  @Autowired org.springframework.transaction.support.TransactionTemplate transactions;

  @Test void concurrentCatalogScansAndRestartShareTheCommittedBarrier() throws Exception {
    String tenant=UUID.randomUUID().toString();
    var actor=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",
        Set.of(RowModelService.INVALIDATE));
    var catalog=JSON.createObjectNode().put("version","v2").put("publicationSetId",UUID.randomUUID().toString())
        .put("hash","sha256:"+"a".repeat(64));
    var release=new RowSemantic.Release(catalog,JSON.valueToTree(2));
    var digest=hash(catalog);
    assertThat(archive.notified(tenant,"event",digest)).isFalse();
    Runnable resume=()->new RowCsvPractice(db,transactions,null,null,semantic,archive,grants,recovery,null)
        .invalidate(actor,release,"event",digest);
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var first=pool.submit(resume);
      var second=pool.submit(resume);
      first.get();
      second.get();
    }
    resume.run();
    archive.notifiedSuccessfully(tenant,"event",digest);
    assertThat(archive.notified(tenant,"event",digest)).isTrue();
    assertThat(db.sql("select epoch from ouf_onboarding.csv_catalog_epoch where tenant_id=:t")
        .param("t",tenant).query(Long.class).single()).isEqualTo(1L);
  }

  @Test void legacyProfilesAndNestedPathsKeepIndependentHistories() {
    var tenant=UUID.randomUUID().toString();
    var source="api-"+UUID.randomUUID();
    var ids=List.of(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
    for(int i=0;i<ids.size();i++) {
      var unit=JSON.createObjectNode();
      var fields=unit.putArray("columns");
      fields.addObject().put("name","id");
      if(i!=1) fields.addObject().put("name","/rows/*/v");
      db.sql("""
          insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,
            profile_version,prepared_by,schema_version,fields_sha256,source_schema,unit_profile,schema_hash,
            extraction,readiness,status) values (:id,:t,'gateway://sources/test','unit',:s,:v,'author','v',:f,
            '{}',cast(:unit as jsonb),:h,'{}','{}','READY')
          """).param("id",ids.get(i)).param("t",tenant).param("s",source).param("v",i+1)
          .param("f","f".repeat(64)).param("h","sha256:"+"a".repeat(64)).param("unit",unit.toString()).update();
    }
    var ledger=new SourceColumnIdentity(db,transactions);
    ledger.api(tenant,source,ids.getLast());
    for(int i=0;i<ids.size();i++) {
      var api=JSON.createObjectNode().put("operation","list").put("version","2").put("typeName","Envelope");
      var doc=api.putObject("document").put("type","object");
      doc.putArray("required").add("id");
      doc.putArray("x-primary-key").add("id");
      var props=doc.putObject("properties");
      props.putObject("id").put("type","integer");
      if(i!=1) props.putObject("rows").put("type","array").putObject("items").put("type","object")
          .putObject("properties").putObject("v").put("type","string");
      var projection=SourceApiSchemaV2.project("2",api);
      ledger.projection(tenant,source,ids.get(i),projection);
      ledger.projection(tenant,source,ids.get(i),projection);
    }
    var rows=db.sql("""
        select c.kind,c.source_column_ref,c.possible_ref from ouf_onboarding.source_column_version c
        join ouf_onboarding.api_unit_snapshot p on p.profile_id=c.version_ref
        where c.tenant_id=:t and c.field='/rows/*/v' order by c.kind,p.profile_version
        """).param("t",tenant).query().listOfRows();
    assertThat(rows).hasSize(4);
    assertThat(rows).extracting(r->r.get("source_column_ref")).doesNotHaveDuplicates();
    for(int i:List.of(0,2)) assertThat(rows.get(i+1).get("possible_ref")).isEqualTo(rows.get(i).get("source_column_ref"));
    assertThat(db.sql("""
        select count(distinct source_column_ref) from ouf_onboarding.source_column_version
        where tenant_id=:t and ordinal=0
        """).param("t",tenant).query(Integer.class).single()).isEqualTo(2);
  }

  @Test void csvJointReceiptAndApprovedRuleRemainBoundToRevision() throws Exception {
    var v=CodelistCsvV2Test.vector("11-observed");
    var id=UUID.randomUUID();
    var r=v.withObject("/receipt").put("practiceRef",id.toString());
    var candidate=v.withObject("/published");
    candidate.withObject("/verification").put("receiptHash",hash(r));
    candidate.set("evidenceRef",r.get("evidenceRef"));
    var model=JSON.createObjectNode();
    for (String key:List.of("tenant","analysisId","revision")) model.set(key,r.get(key));
    var leaf=model.putObject("plan").putArray("leaves").addObject();
    leaf.set("field",r.get("field"));
    leaf.set("codelist",candidate);
    var pin=JSON.createObjectNode();
    pin.putArray("extensions").add(CodelistProfiles.V2);
    for (String key:List.of("tenant","sourceId","practiceRef","profileHash","generation","sourceCurrent","observedDate"))
      pin.set(key,r.required(key));
    pin.set("version",r.required("pinVersion"));
    pin.putObject("catalog").set("hash",r.required("catalogHash"));
    transactions.executeWithoutResult(status->{
      status.setRollbackOnly();
      var stale=pin.deepCopy().put("version",pin.get("version").asInt()+1);
      assertThatThrownBy(()->CodelistReview.saveCsv(db,model,JSON.createArrayNode().add(r),2,stale))
          .isInstanceOf(IllegalArgumentException.class);
      CodelistReview.saveCsv(db,model,JSON.createArrayNode().add(r),2,pin);
      assertThat(CodelistReview.summaries(db,id,model).size()).isEqualTo(1);
      CodelistReview.approve(db,id,model,UUID.randomUUID(),2);
      assertThat(db.sql("""
          select count(*) from ouf_onboarding.codelist_practice
          where practice_id=:p and profile='ouf.codelist.v2' and approved_rule=candidate
            and checkpoint='APPROVED' and receipt_hash=:h
          """).param("p",id).param("h",hash(r)).query(Integer.class).single()).isEqualTo(1);
      assertThatThrownBy(()->CodelistReview.approve(db,id,model,UUID.randomUUID(),2))
          .isInstanceOf(IllegalArgumentException.class);
    });
  }

  @Test void v2CannotEnterAV1Practice() throws Exception {
    var legacy=CodelistPracticeTest.vector("01-notation-new-code");
    var next=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(
        "contracts","ouf.codelist.v2","vectors","01-lexical.json")));
    var id=UUID.randomUUID();
    var model=JSON.createObjectNode();
    var leaf=model.putObject("plan").putArray("leaves").addObject();
    var receipt=legacy.withObject("/receipt").put("practiceRef",id.toString());
    var candidate=legacy.withObject("/published");
    candidate.withObject("/verification").put("receiptHash",hash(receipt));
    leaf.set("field",receipt.get("field"));
    leaf.set("codelist",candidate);
    transactions.executeWithoutResult(status->{
      status.setRollbackOnly();
      CodelistReview.save(db,model,JSON.createArrayNode().add(receipt),1);
      var changed=next.withObject("/receipt").put("practiceRef",id.toString());
      var replacement=next.withObject("/published");
      replacement.withObject("/verification").put("receiptHash",hash(changed));
      leaf.set("field",changed.get("field"));
      leaf.set("codelist",replacement);
      assertThatThrownBy(()->CodelistReview.save(db,model,JSON.createArrayNode().add(changed),2))
          .isInstanceOf(IllegalArgumentException.class).hasMessage("CODELIST_VERSION_UNSUPPORTED");
      assertThat(db.sql("""
          select receipt_hash from ouf_onboarding.codelist_practice where practice_id=:id
          """).param("id",id).query(String.class).list()).containsExactly(hash(receipt));
      assertThat(db.sql("""
          select profile from ouf_onboarding.codelist_practice where practice_id=:id
          """).param("id",id).query(String.class).single()).isEqualTo("ouf.codelist.v1");
    });
  }

  @Test void csvPinChecksCurrentTableMandateEvenBeforeRevisionCommit() throws Exception {
    var vectors=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts","ouf.codelist-exchange.v1","vectors.json")));
    ObjectNode pin=vectors.at("/PIN_CSV/response/body").deepCopy();
    ObjectNode source=vectors.at("/CHECK_I/request/body/evidence/model/source").deepCopy();
    String tenant=UUID.randomUUID().toString(), id="csv-"+tenant, batch=hash(JSON.valueToTree(tenant)).substring(7);
    UUID practice=UUID.randomUUID(),asset=UUID.randomUUID(),profile=UUID.randomUUID(),analysis=UUID.randomUUID();
    String staging="object://staging/"+asset;
    var files=mock(ManagedFileService.class);
    when(files.boundSource(asset,"table:0")).thenReturn(id);
    var csv=new RowCsvPractice(db,transactions,files,null,semantic,archive,grants,recovery,null);
    Map.of("schema","schema","policy","policy","environment","test","since","2026-01-01T00:00:00Z",
        "ingestion",RowV2.CONTRACTS,"udp",RowV2.CONTRACTS,"verifier","verifier","mcp","mcp")
        .forEach((k,v)->org.springframework.test.util.ReflectionTestUtils.setField(csv,k,v));
    Map.of("pageRows",512,"pageBytes",2097152)
        .forEach((k,v)->org.springframework.test.util.ReflectionTestUtils.setField(csv,k,v));
    String digest=org.springframework.test.util.ReflectionTestUtils.invokeMethod(csv,"policyDigest");
    source.put("sourceId",id).withObject("/unitProfileRef").put("profileId",profile.toString());
    pin.remove(List.of("evidenceHashes","practiceState"));
    pin.put("tenant",tenant).put("practiceRef",practice.toString()).put("sourceId",id)
        .put("assetId",asset.toString()).put("profileHash",hash(source)).set("unitProfileRef",source.get("unitProfileRef"));
    var metadata=JSON.createObjectNode().put("managedTenantId",tenant).put("managedFileAssetId",asset.toString())
        .put("fileProfileId",profile.toString()).put("contentHash",pin.get("fileHash").asText());
    db.sql("""
        insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref,metadata)
        values(:s,'CSV','INTERNAL_MANAGED','MANAGED','owner',cast(:m as jsonb))
        """).param("s",id).param("m",canonical(metadata)).update();
    db.sql("""
        insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,lock_version)
        values(:p,:s,1,'DRAFT',1)
        """).param("p",practice).param("s",id).update();
    db.sql("""
        insert into ouf_onboarding.managed_file_asset(asset_id,staging_ref,content_hash,media_type,size_bytes,
          uploaded_by,retention_ref,tenant_id,status) values(:a,:r,:h,'text/csv',10,'owner','retention://test',:t,'PROFILED')
        """).param("a",asset).param("r",staging).param("t",tenant).param("h",pin.get("fileHash").asText()).update();
    db.sql("""
        insert into ouf_onboarding.file_profile(profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref)
        values(:id,:a,1,'CSV','{}','[]','[]','sample')
        """).param("id",profile).param("a",asset).update();
    db.sql("""
        insert into ouf_onboarding.csv_practice(practice_id,tenant_id,issuer,subject_id,source_id,asset_id,
          profile_id,staging_ref,source_document,policy_hash,command_key,request_hash)
        values(:p,:t,'issuer','owner',:s,:a,:id,:r,:doc,:hash,gen_random_uuid(),:hash)
        """).param("p",practice).param("t",tenant).param("s",id).param("a",asset).param("id",profile)
        .param("r",staging).param("doc",canonical(source)).param("hash",digest).update();
    db.sql("insert into ouf_onboarding.csv_pin values(:p,1,:pin)").param("p",practice).param("pin",canonical(pin)).update();
    db.sql("insert into ouf_onboarding.csv_transition(practice_id,version,revision,phase) values(:p,1,0,'DRAFT')")
        .param("p",practice).update();
    db.sql("""
        insert into ouf_onboarding.row_csv_binding(practice_id,tenant_id,issuer,subject_id,batch_id,analysis_id,
          unit_pin,draft_version,binding_hash) values(:p,:t,'issuer','owner',:b,:a,:pin,1,:h)
        """).param("p",practice).param("t",tenant).param("b",batch).param("a",analysis)
        .param("pin",canonical(JSON.valueToTree(SourceUnitProfiles.chatTable(source).asMap()))).param("h",digest).update();
    policyForTests();
    when(grants.keepsMandate(anyString(),any(),eq(tenant),eq("owner"),anyList())).thenReturn(true);
    when(semantic.codesEnabled()).thenReturn(true);
    when(semantic.catalog(tenant)).thenReturn(new RowSemantic.Release(pin.get("catalog"),pin.get("generation")));
    db.sql("""
        insert into ouf_authorization.analysis_mandate_file_unit(mandate_ref,installation,analysis_id,asset_id,
          profile_id,schema_hash,issuer,tenant,subject_id,client_id,mcp_workload,operations,policy_epoch,policy_bundle_hash,
          rights_hash,scopes,start_ref,command_key,issue_key,issue_hash,generation,state,version,authenticated_at_ms,
          issued_at_ms,expires_at_ms,unit_ref,profile_version,table_discovery_version)
        select gen_random_uuid(),'row-test',:b,:a,:id,:schema,'issuer',:t,'owner','client','mcp',
          array['semantic.search.batch','semantic.discovery.request','semantic.discovery.status','semantic.discovery.candidates',
          'semantic.discovery.row-classes','semantic.discovery.assess'],repeat('a',64),repeat('b',64),repeat('c',64),
          array['ouf.semantic.search'],gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),repeat('d',64),
          1,'ACTIVE',1,ms,ms,ms+86400000,'table:0',1,1
        from (select floor(extract(epoch from clock_timestamp())*1000)::bigint ms) stamp
        """).param("b",batch).param("a",asset).param("id",profile).param("t",tenant)
        .param("schema",SourceUnitProfiles.chatTable(source).schemaHash().substring(7)).update();
    var verifier=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",
        Set.of(RowCsvPractice.PIN));
    ObjectNode evidence=vectors.at("/VERIFY_FINAL/request/body/context").deepCopy();
    evidence.put("practiceRef",practice.toString()).put("tenant",tenant).put("analysisId",analysis.toString()).put("revision",1);
    var proposal=vectors.at("/VERIFY_FINAL/request/body/proposal");
    var pending=new CodelistCheckpoint(db,evidence,proposal,false,"2026-03-01");
    pending.advance(evidence,hash(evidence),0,"VERIFYING");
    var historical=csv.pin(verifier,()->null,profile,1);
    assertThat(historical.has("accessPolicyRef")).isFalse();
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"columnAccess",true);
    assertThat(csv.pin(verifier,()->null,profile,1)).isEqualTo(historical);
    assertThat(historical.at("/evidenceHashes/0").asText())
        .isEqualTo(CodelistCheckpoint.attestation(proposal,hash(evidence)));
    db.sql("""
        update ouf_authorization.analysis_mandate_file_unit set state='REVOKED',version=2,terminal_reason='CANCELLED'
        where installation='row-test' and analysis_id=:b
        """).param("b",batch).update();
    assertThatThrownBy(()->csv.pin(verifier,()->null,profile,1)).isInstanceOf(SecurityException.class);
    pending.advance(evidence,hash(evidence),0,"VERIFIED");
    assertThatThrownBy(()->csv.pin(verifier,()->null,profile,1)).isInstanceOf(SecurityException.class);
  }

  private SourceApiRecovery thirdWorker() {
    var worker=new SourceApiRecovery(db,transactions,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"thirdEnabled",true);
    return worker;
  }

  @Test void registeredThirdResumesAfterThresholdAndIgnoresLateSettlement() {
    String tenant=UUID.randomUUID().toString();
    var worker=thirdWorker();
    var first=worker.enqueueThird(tenant,UUID.randomUUID(),1);
    var id=first.lease().id();
    db.sql("update ouf_onboarding.api_fetch_recovery set attempts=128 where incident_id=:id")
        .param("id",id).update();
    worker.settle(first,java.time.Duration.ofDays(2),"SOURCE_RATE_LIMITED",false);
    assertThat(thirdWorker().nextAssessment(tenant)).isNull();
    assertThat(db.sql("""
        select paused and retry_at>clock_timestamp()+interval '47 hours'
        from ouf_onboarding.api_fetch_recovery where incident_id=:id
        """).param("id",id).query(Boolean.class).single()).isTrue();
    var stale=first;
    for (long generation=2;generation<=3;generation++) {
      db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where incident_id=:id")
          .param("id",id).update();
      assertThat(new SourceApiRecovery(db,transactions,grants).nextAssessment(tenant)).isNull();
      var work=thirdWorker().nextAssessment(tenant);
      assertThat(work.lease().id()).isEqualTo(id);
      assertThat(work.lease().generation()).isEqualTo(generation);
      worker.settle(stale,false);
      assertThat(thirdWorker().nextAssessment(tenant)).isNull();
      assertThat(db.sql("""
          select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null
          """).param("t",tenant).query(Integer.class).single()).isOne();
      if (generation==2) {
        db.sql("update ouf_onboarding.api_fetch_recovery set deadline=clock_timestamp() where incident_id=:id")
            .param("id",id).update();
        worker.settle(work,java.time.Duration.ZERO,"SOURCE_RATE_LIMITED",false);
        assertThat(db.sql("""
            select retry_at between clock_timestamp()+interval '14 minutes' and clock_timestamp()+interval '15 minutes'
            from ouf_onboarding.api_fetch_recovery where incident_id=:id
            """).param("id",id).query(Boolean.class).single()).isTrue();
        stale=work;
      } else worker.settle(work,false);
    }
    assertThat(db.sql("""
        select outcome from ouf_onboarding.api_fetch_session where incident_id=:id order by generation
        """).param("id",id).query(String.class).list()).containsExactly("EXHAUSTED","EXHAUSTED","RECOVERED");
    assertThat(db.sql("select resolved_at is not null from ouf_onboarding.api_fetch_incident where incident_id=:id")
        .param("id",id).query(Boolean.class).single()).isTrue();
  }

  @Test void registeredThirdRetriesOrdinary429AndReopensABlockedRead() {
    String tenant=UUID.randomUUID().toString();
    var worker=thirdWorker();
    var work=worker.enqueueThird(tenant,UUID.randomUUID(),1);
    var id=work.lease().id();
    for (int base:new int[]{5,15,60,300,900}) {
      worker.settle(work,java.time.Duration.ZERO,"SOURCE_RATE_LIMITED",false);
      assertThat(db.sql("""
          update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()
          where incident_id=:id and not paused and generation=1 and
            extract(epoch from retry_at-clock_timestamp()) between :low and :high
          """).param("id",id).param("low",base-3).param("high",Math.min(900,base+base/5)).update()).isOne();
      work=thirdWorker().nextAssessment(tenant);
    }
    // Closed by the previous version, which took an unusable answer as final.
    db.sql("""
        insert into ouf_onboarding.api_fetch_incident(incident_id,tenant_id,binding_ref,resource_key)
        select incident_id,tenant_id,binding_ref,resource_key from ouf_onboarding.api_fetch_recovery where incident_id=:id
        on conflict(incident_id) do nothing
        """).param("id",id).update();
    db.sql("""
        update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp(),deadline=clock_timestamp(),
          last_code='SOURCE_RESPONSE_INVALID',fence=null,paused=true where incident_id=:id
        """)
        .param("id",id).update();
    var resumed=thirdWorker().nextAssessment(tenant);
    assertThat(resumed.lease().id()).isEqualTo(id);
    assertThat(resumed.lease().generation()).isEqualTo(2);
    worker.settle(work,false);
    worker.settle(resumed,false);
    assertThat(db.sql("""
        select resolved_at is not null and not exists(select from ouf_onboarding.api_fetch_recovery r where r.incident_id=:id)
        from ouf_onboarding.api_fetch_incident where incident_id=:id
        """).param("id",id).query(Boolean.class).single()).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"codelist-v3:shared",SourceApiRecovery.CATALOG})
  void sharedReadOutlastsPassingFaultsAndABlockedRowReopens(String binding) {
    String t=UUID.randomUUID().toString();
    String due="update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t";
    var empty=java.net.http.HttpHeaders.of(Map.of(),(k,v)->true);
    var unreadable=java.net.http.HttpHeaders.of(Map.of("Retry-After",List.of("soon")),(k,v)->true);
    var faults=new ArrayList<Runnable>();
    for (int status:List.of(401,403,404,500,599)) faults.add(()->RowSemantic.thirdStatus(status,empty));
    faults.add(()->RowSemantic.thirdStatus(503,unreadable));
    // The older transport of the reader catalog names an unexpected status or an unreadable hint in this way.
    faults.add(()->{ throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null); });
    faults.add(()->{ throw new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",null); });
    faults.add(()->{ throw new SecurityException(); });
    faults.add(()->{ throw new IllegalArgumentException("ROW_RELEASE"); });
    faults.add(()->{ throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",false); });
    long[] waits={5,15,60,300,900};
    int turn=0;
    for (var fault:faults) {
      long base=waits[Math.min(turn++,4)];
      assertThatThrownBy(()->recovery.fetch(t,binding,"read",()->{ fault.run(); return "unexpected"; }))
          .isInstanceOfSatisfying(DomainFailure.class,f->{
            assertThat(f.properties()).containsEntry("retryable",true);
            assertThat((Long)f.properties().get("retryAfter")).isBetween(base,Math.min(900,base+base/5));
          });
      assertThat(db.sql("select not paused and fence is null from ouf_onboarding.api_fetch_recovery where tenant_id=:t")
          .param("t",t).query(Boolean.class).single()).isTrue();
      db.sql(due).param("t",t).update();
    }
    for (int status:List.of(400,409,410,422))
      assertThatThrownBy(()->recovery.fetch(t,binding,"other:"+status,()->{
        RowSemantic.thirdStatus(status,unreadable); return "unexpected";
      })).isInstanceOf(SourceApiFetchPort.Failure.class);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_recovery where tenant_id=:t").param("t",t)
        .query(Integer.class).single()).isOne();
    // The threshold makes the outage visible. It does not end the waiting.
    db.sql("update ouf_onboarding.api_fetch_recovery set attempts=127,retry_at=clock_timestamp() where tenant_id=:t").param("t",t).update();
    assertThatThrownBy(()->recovery.fetch(t,binding,"read",()->{ RowSemantic.thirdStatus(404,empty); return "unexpected"; }))
        .isInstanceOf(DomainFailure.class);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null").param("t",t)
        .query(Integer.class).single()).isOne();
    // A row stopped by the previous version needs no person either.
    db.sql("update ouf_onboarding.api_fetch_recovery set paused=true,fence=null,last_code='SOURCE_RESPONSE_INVALID',retry_at=clock_timestamp()+interval '40 seconds' where tenant_id=:t")
        .param("t",t).update();
    assertThatThrownBy(()->recovery.fetch(t,binding,"read",()->"early")).isInstanceOfSatisfying(DomainFailure.class,f->
        assertThat((Long)f.properties().get("retryAfter")).isBetween(30L,41L));
    db.sql(due).param("t",t).update();
    assertThat(new SourceApiRecovery(db,transactions,grants).fetch(t,binding,"read",()->"ok")).isEqualTo("ok");
    assertThat(db.sql("select bool_and(resolved_at is not null) from ouf_onboarding.api_fetch_incident where tenant_id=:t").param("t",t)
        .query(Boolean.class).single()).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"codelist-v3:","codelist-v2:","csv-reader-catalog-v1","row-model:semantic","source:"})
  void simultaneousReadsWaitTheirTurnAcrossTwoInstances(String shared) throws Exception {
    String t=UUID.randomUUID().toString(), binding=shared.endsWith(":")?shared+t:shared;
    var instances=List.of(recovery,new SourceApiRecovery(db,transactions,grants));
    var running=new java.util.concurrent.atomic.AtomicInteger();
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    var start=new CountDownLatch(1);
    try (var pool=Executors.newFixedThreadPool(16)) {
      var replies=new ArrayList<Future<Integer>>();
      for (int i=0;i<16;i++) {
        int own=i;
        replies.add(pool.submit(()->{
          start.await();
          return instances.get(own%2).fetch(t,binding,"read",()->{
            assertThat(running.incrementAndGet()).isOne();
            calls.incrementAndGet();
            try { Thread.sleep(100); } catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
            running.decrementAndGet();
            return own;
          });
        }));
      }
      start.countDown();
      // Different questions are never answered with one another's result.
      for (int i=0;i<16;i++) assertThat(replies.get(i).get(30,TimeUnit.SECONDS)).isEqualTo(i);
    }
    assertThat(calls).hasValue(16);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_recovery where tenant_id=:t").param("t",t)
        .query(Integer.class).single()).isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints={1,2})
  void simultaneousCatalogReadsShareAnAnswerNotOlderThanTheirQuestion(int count) throws Exception {
    String t=UUID.randomUUID().toString(), binding="codelist-v3:"+t;
    var instances=List.of(recovery,new SourceApiRecovery(db,transactions,grants)).subList(0,count);
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    var question=new SourceApiRecovery.Question<Integer>("catalog",value->value);
    var start=new CountDownLatch(1);
    try (var pool=Executors.newFixedThreadPool(16)) {
      var replies=new ArrayList<Future<Boolean>>();
      for (int i=0;i<16;i++) {
        int own=i;
        replies.add(pool.submit(()->{
          start.await();
          int before=calls.get();
          return instances.get(own%count).fetch(t,binding,"read",question,()->{
            int turn=calls.incrementAndGet();
            try { Thread.sleep(200); } catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
            return turn;
          })>before;
        }));
      }
      start.countDown();
      for (var reply:replies) assertThat(reply.get(30,TimeUnit.SECONDS)).isTrue();
    }
    // At most the read in progress and the one that answers everybody who was waiting, for each instance.
    assertThat(calls.get()).isBetween(1,2*count);
    // Nothing outlives the callers: a later question reads again.
    int before=calls.get();
    assertThat(recovery.fetch(t,binding,"read",question,calls::incrementAndGet)).isEqualTo(before+1);
  }

  @Test void afterARealOutageWaitingCallersKeepTheGrowingDelayWithoutNewCalls() throws Exception {
    String t=UUID.randomUUID().toString(), binding="codelist-v3:"+t;
    var other=new SourceApiRecovery(db,transactions,grants);
    long[] waits={5,15,60};
    for (int round=0;round<3;round++) {
      long base=waits[round];
      var calls=new java.util.concurrent.atomic.AtomicInteger();
      var start=new CountDownLatch(1);
      try (var pool=Executors.newFixedThreadPool(8)) {
        var replies=new ArrayList<Future<Long>>();
        for (int i=0;i<8;i++) {
          var instance=i%2==0?recovery:other;
          replies.add(pool.submit(()->{
            start.await();
            try {
              instance.fetch(t,binding,"read",()->{
                calls.incrementAndGet();
                try { Thread.sleep(200); } catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
                throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
              });
              return -1L;
            } catch (DomainFailure outage) { return (Long)outage.properties().get("retryAfter"); }
          }));
        }
        start.countDown();
        for (var reply:replies) assertThat(reply.get(30,TimeUnit.SECONDS)).isBetween(base-1,base+base/5+1);
      }
      assertThat(calls).hasValue(1);
      db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t").param("t",t).update();
    }
    assertThat(recovery.fetch(t,binding,"read",()->"ok")).isEqualTo("ok");
  }

  @Test void aReadHeldElsewhereCostsAShortWaitWithoutAConnection() throws Exception {
    String t=UUID.randomUUID().toString(), binding="codelist-v3:"+t;
    // Another instance took the turn and disappeared.
    assertThatThrownBy(()->new SourceApiRecovery(db,transactions,grants).fetch(t,binding,"read",()->{ throw new AssertionError("power loss"); }))
        .isInstanceOf(AssertionError.class);
    var pool=dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class).getHikariPoolMXBean();
    int idle=0;
    try (var caller=Executors.newSingleThreadExecutor()) {
      var reply=caller.submit(()->recovery.fetch(t,binding,"read",()->"unexpected"));
      for (int i=0;i<40;i++) {
        Thread.sleep(50);
        if (pool.getActiveConnections()==0) idle++;
      }
      assertThatThrownBy(()->reply.get(10,TimeUnit.SECONDS)).cause().isInstanceOfSatisfying(DomainFailure.class,f->
          assertThat(f.properties()).containsEntry("retryable",true).extracting("retryAfter").isIn(1L,2L));
    }
    assertThat(idle).isGreaterThan(20);
    // Inside a transaction there is no wait at all.
    long before=System.nanoTime();
    assertThatThrownBy(()->transactions.execute(status->recovery.fetch(t,binding,"read",()->"unexpected"))).isInstanceOf(DomainFailure.class);
    assertThat(java.time.Duration.ofNanos(System.nanoTime()-before)).isLessThan(java.time.Duration.ofSeconds(2));
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t").param("t",t).update();
    assertThat(recovery.fetch(t,binding,"read",()->"ok")).isEqualTo("ok");
  }

  @Test void jointRateLimitWithoutHintRetriesInSameSession() {
    String t=UUID.randomUUID().toString(), binding="codelist-v2:"+t;
    for (long base:new long[]{5,15}) {
      assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->{
        RowSemantic.jointStatus(429,java.net.http.HttpHeaders.of(java.util.Map.of(),(k,v)->true));
        return "unexpected";
      })).isInstanceOfSatisfying(DomainFailure.class,f->{
        assertThat(f.code()).isEqualTo("SOURCE_RATE_LIMITED");
        assertThat((Long)f.properties().get("retryAfter")).isBetween(base,base+base/5);
      });
      assertThat(db.sql("""
          update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()
          where tenant_id=:t and generation=1 and not paused and fence is null
            and retry_at>clock_timestamp() and not exists
              (select 1 from ouf_onboarding.api_fetch_incident where tenant_id=:t)
          """).param("t",t).update()).isOne();
    }
    assertThat(recovery.fetch(t,binding,"verify",()->"ok")).isEqualTo("ok");
  }

  @Test void jointOutageKeepsOneIncidentAndHonoursPressureAcrossAttempts() {
    String t=UUID.randomUUID().toString(), binding="codelist-v2:"+t;
    assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->{
      throw new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",java.time.Duration.ofDays(2));
    })).isInstanceOf(DomainFailure.class);
    recovery.probe(t,binding,(key,cause)->fail("early probe"));
    for (long epoch=1;epoch<=2;epoch++) {
      db.sql("""
          update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp(),next_probe_at=null where tenant_id=:t
          """).param("t",t).update();
      long ready=epoch;
      recovery.probe(t,binding,(key,cause)->ready);
      assertThat(db.sql("""
          select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is null
          """).param("t",t).query(Integer.class).single()).isOne();
      if (epoch==1) {
        assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->{
          throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
        })).isInstanceOf(DomainFailure.class);
        assertThat(db.sql("""
            select paused and retry_at>clock_timestamp()+interval '14 minutes'
            from ouf_onboarding.api_fetch_recovery where tenant_id=:t
            """).param("t",t).query(Boolean.class).single()).isTrue();
      }
    }
    assertThat(recovery.fetch(t,binding,"verify",()->true)).isTrue();
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.api_fetch_incident where tenant_id=:t and resolved_at is not null
        """).param("t",t).query(Integer.class).single()).isOne();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"codelist-v1:","codelist-v2:"})
  void aRefusedOrUnusableCodelistAnswerNeverClosesTheSource(String profile) {
    String t=UUID.randomUUID().toString(), binding=profile+t;
    // The owner refuses one proposal. The next one, already corrected, is read at once.
    assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->{
      throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null);
    })).isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,f->assertThat(f.code()).isEqualTo("SOURCE_REQUEST_REJECTED"));
    assertThat(recovery.fetch(t,binding,"verify",()->"corrected")).isEqualTo("corrected");
    for (RuntimeException fault:List.of(new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null),
        new SecurityException("no token"),new IllegalStateException("unreadable"))) {
      assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->{ throw fault; }))
          .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.properties()).containsEntry("retryable",true));
      // Another instance, as after a restart: it waits for the hour written here, then reads again.
      var restarted=new SourceApiRecovery(db,transactions,grants);
      assertThatThrownBy(()->restarted.fetch(t,binding,"verify",()->"early")).isInstanceOf(DomainFailure.class);
      assertThat(db.sql("""
          update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()
          where tenant_id=:t and not paused and last_code='SOURCE_UNAVAILABLE' and retry_at>clock_timestamp()
          """).param("t",t).update()).isOne();
      assertThat(restarted.fetch(t,binding,"verify",()->"ok")).isEqualTo("ok");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"READY","DOWN"})
  void aLateProbeCannotReplaceANewerWindow(String answer) {
    String t=UUID.randomUUID().toString(), binding="codelist-v1:"+t;
    var restarted=new SourceApiRecovery(db,transactions,grants);
    assertThatThrownBy(()->recovery.fetch(t,binding,"read",()->{
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofHours(26));
    })).isInstanceOf(DomainFailure.class);
    Runnable twoDays=()->assertThat(db.sql("""
        update ouf_onboarding.api_fetch_recovery set retry_at=retry_at-interval '48 hours',
          next_probe_at=next_probe_at-interval '48 hours' where tenant_id=:t and paused
        """).param("t",t).update()).isOne();
    twoDays.run();
    recovery.probe(t,binding,(key,cause)->{
      // This probe is slow. Meanwhile another instance has asked again and opened the window.
      twoDays.run();
      restarted.probe(t,binding,(other,reason)->7);
      if ("DOWN".equals(answer)) throw new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",java.time.Duration.ofHours(1));
      return 8;
    });
    assertThat(db.sql("""
        select generation=2 and ready_epoch=7 and maximum_attempts=1 and not paused and last_code='SOURCE_UNAVAILABLE'
          and retry_at<=clock_timestamp() from ouf_onboarding.api_fetch_recovery where tenant_id=:t
        """).param("t",t).query(Boolean.class).single()).isTrue();
    assertThat(restarted.fetch(t,binding,"read",()->"ok")).isEqualTo("ok");
  }

  /** The pages of one evidence at Semantic, which keeps them for a limited time and answers 409 to what follows a missing one. */
  private static final class Pages {
    final RowSemantic service=mock(RowSemantic.class);
    final List<Integer> offsets=new ArrayList<>();
    int stored,down=-1;
    String reason;
    boolean refused;

    Pages() {
      when(service.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
        ObjectNode request=call.getArgument(1);
        int count=request.get("observationCount").asInt(), offset=request.path("offset").asInt(count);
        offsets.add(offset);
        if (down==offset) throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",true);
        if (refused || offset>stored) {
          var conflict=SourceApiService.failure(org.springframework.http.HttpStatus.CONFLICT,"CODELIST_EXCHANGE_REJECTED",false);
          conflict.initCause(new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null,reason,null,null,409));
          throw conflict;
        }
        if (!request.has("offset")) return JSON.createObjectNode().put("verified",true);
        stored=Math.max(stored,offset+request.get("observations").size());
        var ack=JSON.createObjectNode().put("nextOffset",offset+request.get("observations").size());
        ack.set("extensions",request.get("extensions"));
        ack.set("pageHash",request.get("pageHash"));
        return ack;
      });
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void pagesThatHaveExpiredAreSentAgain(boolean complete) {
    var context=JSON.createObjectNode().put("tenant",UUID.randomUUID().toString()).put("practiceRef",UUID.randomUUID().toString())
        .put("analysisId",UUID.randomUUID().toString()).put("revision",1).put("pinVersion",1).put("field","CODE")
        .put("evidenceRef","urn:ouf:csv:fixture");
    var proposal=JSON.createObjectNode().put("node","record").put("field","CODE");
    proposal.putArray("dependsOn");
    proposal.putObject("validity");
    var evidence=context.deepCopy();
    var items=evidence.putArray("observations");
    for (int i=0;i<1500;i++) items.addObject().put("original",i+"x".repeat(1500)).put("frequency",1);
    String tenant=context.get("tenant").asText(), digest=hash(evidence);
    var semantic=new Pages();
    // A new checkpoint for each attempt, as after a restart.
    java.util.function.Supplier<ObjectNode> attempt=()->{
      var checkpoint=new CodelistCheckpoint(db,context,proposal,false,"2026-03-01");
      checkpoint.advance(evidence,digest,checkpoint.offset(),"VERIFYING");
      var request=JSON.createObjectNode();
      request.putArray("extensions").add(CodelistPractice.PROFILE);
      return CodelistEvidence.exchange(tenant,request,evidence,digest,checkpoint,semantic.service,()->{});
    };
    java.util.function.IntSupplier saved=()->db.sql("select next_offset from ouf_onboarding.codelist_preliminary where tenant_id=:t")
        .param("t",tenant).query(Integer.class).single();
    semantic.down=complete?1500:1024;
    assertThatThrownBy(attempt::get).isInstanceOf(DomainFailure.class);
    assertThat(saved.getAsInt()).isEqualTo(semantic.down);
    // The pages are still there: the next attempt goes on from where it was.
    semantic.offsets.clear();
    assertThatThrownBy(attempt::get).isInstanceOf(DomainFailure.class);
    assertThat(semantic.offsets).containsExactly(semantic.down);
    int reached=semantic.down;
    semantic.down=-1;
    semantic.stored=0;
    semantic.offsets.clear();
    assertThat(attempt.get().path("verified").asBoolean()).isTrue();
    assertThat(semantic.offsets).containsExactly(reached,0,512,1024,1500);
    assertThat(saved.getAsInt()).isEqualTo(1500);
    // A reason that concerns the proof is not about the pages.
    semantic.refused=true;
    semantic.reason="SEM_ASSESS_BINDING_STALE";
    semantic.offsets.clear();
    assertThatThrownBy(attempt::get).isInstanceOf(DomainFailure.class);
    assertThat(semantic.offsets).containsExactly(1500);
    // Refused from the first page: one attempt never goes round in circles, and the refusal reaches the practice.
    semantic.reason=null;
    semantic.offsets.clear();
    assertThatThrownBy(attempt::get).isInstanceOfSatisfying(DomainFailure.class,
        f->assertThat(f.code()).isEqualTo("CODELIST_EXCHANGE_REJECTED"));
    assertThat(semantic.offsets).containsExactly(1500,0);
  }

  @Test void abandonedReservationAfterTwoDaysNeedsItsOwnProbe() {
    String t=UUID.randomUUID().toString(), binding="codelist-v1:"+t;
    for (String prior:List.of("first","pressure")) {
      if ("pressure".equals(prior)) {
        assertThatThrownBy(()->recovery.fetch(t,binding,prior,()->{
          throw new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",java.time.Duration.ofSeconds(30));
        })).isInstanceOf(DomainFailure.class);
        db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t")
            .param("t",t).update();
      }
      assertThatThrownBy(()->recovery.fetch(t,binding,prior,()->{throw new AssertionError("power loss");}))
          .isInstanceOf(AssertionError.class);
      db.sql("""
          update ouf_onboarding.api_fetch_recovery set started_at=started_at-interval '48 hours',
            deadline=deadline-interval '48 hours',retry_at=retry_at-interval '48 hours' where tenant_id=:t
          """).param("t",t).update();
      if ("first".equals(prior))
        recovery.probe(t,binding,(key,cause)->"SOURCE_OUTCOME_UNKNOWN".equals(cause)?0L:fail("wrong cause"));
      else
        assertThatThrownBy(()->recovery.fetch(t,binding,prior,()->"unexpected")).isInstanceOf(DomainFailure.class);
      assertThat(db.sql("select last_code from ouf_onboarding.api_fetch_recovery where paused and tenant_id=:t")
          .param("t",t).query(String.class).single()).isEqualTo("SOURCE_OUTCOME_UNKNOWN");
      if ("first".equals(prior))
        db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp(),next_probe_at=null where tenant_id=:t")
            .param("t",t).update();
      recovery.probe(t,binding,(key,cause)->"SOURCE_OUTCOME_UNKNOWN".equals(cause)?1L:0L);
      assertThat(recovery.fetch(t,binding,prior,()->"ok")).isEqualTo("ok");
    }
  }

  @Test void pressureDeadlineSurvivesExhaustionAndRestart() {
    String t=UUID.randomUUID().toString(), binding="codelist-v1:"+t;
    assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->{
      throw new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",java.time.Duration.ofDays(2));
    })).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.status().value()).isEqualTo(429);
      assertThat(f.code()).isEqualTo("SOURCE_RATE_LIMITED");
      assertThat(f.properties()).containsEntry("retryAfter",172800L);
    });
    recovery.probe(t,binding,(key,cause)->{throw new AssertionError("early probe");});
    assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->"early")).isInstanceOf(DomainFailure.class);
    assertThat(db.sql("""
        select last_code from ouf_onboarding.api_fetch_recovery where tenant_id=:t and paused
          and retry_at>clock_timestamp()+interval '47 hours'
        """).param("t",t).query(String.class).single()).isEqualTo("SOURCE_RATE_LIMITED");
  }

  @Test void pressureWithoutHintRequiresCapacityEvenForOperatorRenewal() {
    String t=UUID.randomUUID().toString(), binding="codelist-v1:"+t;
    assertThatThrownBy(()->recovery.fetch(t,binding,"verify",()->{
      throw new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",null);
    })).isInstanceOf(DomainFailure.class);
    UUID id=db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where tenant_id=:t and paused returning incident_id")
        .param("t",t).query(UUID.class).single();
    var actor=new PrincipalContext("reviewer",t,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of("ouf.onboarding.quarantine.release"));
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(
        new AuthorizationDecision(true,"ALLOW","test","test",1));
    var decision=new SourceApiRecovery.Budget(1,UUID.randomUUID(),"retry",1,120);
    assertThatThrownBy(()->recovery.renew(actor,id,decision)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.code()).isEqualTo("ONB_API_BUDGET_CHANGED"));
    recovery.probe(t,binding,(key,cause)->"SOURCE_RATE_LIMITED".equals(cause)?1L:0L);
    assertThat(recovery.fetch(t,binding,"verify",()->"ok")).isEqualTo("ok");
  }

  @Test void genericReadinessCannotRenewRateLimitedSources() {
    String tenant=UUID.randomUUID().toString(), binding="codelist-v1:"+UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.api_fetch_recovery
          (tenant_id,binding_ref,resource_key,deadline,retry_at,attempts,last_code,paused)
        select :t,:b,k,clock_timestamp(),clock_timestamp(),128,'SOURCE_RATE_LIMITED',true
        from (values ('one'),('two')) sources(k)
        """).param("t",tenant).param("b",binding).update();
    var generic=java.net.http.HttpHeaders.of(Map.of("OUF-Ready-Profile",List.of(CodelistPractice.PROFILE)),(k,v)->true);
    recovery.probe(tenant,binding,(resource,cause)->RowSemantic.readyEpoch(generic,resource,cause));
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_recovery where tenant_id=:t and paused and attempts=128")
        .param("t",tenant).query(Integer.class).single()).isEqualTo(2);
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp(),next_probe_at=null where tenant_id=:t").param("t",tenant).update();
    var scoped=java.net.http.HttpHeaders.of(Map.of("OUF-Ready-Profile",List.of(CodelistPractice.PROFILE),
        "OUF-Ready-Scope",List.of("one"),"OUF-Ready-Cause",List.of("SOURCE_RATE_LIMITED"),
        "OUF-Ready-Epoch",List.of("1")),(k,v)->true);
    assertThat(RowSemantic.readyEpoch(scoped,"one","SOURCE_UNAVAILABLE")).isZero();
    recovery.probe(tenant,binding,(resource,cause)->RowSemantic.readyEpoch(scoped,resource,cause));
    assertThat(db.sql("select resource_key from ouf_onboarding.api_fetch_recovery where tenant_id=:t and not paused")
        .param("t",tenant).query(String.class).list()).containsExactly("one");
  }

  @Test void exhaustedPreliminaryReadWaitsForHealthyProbeAndRetainsHistory() {
    String tenant=UUID.randomUUID().toString(), binding="codelist-v1:"+UUID.randomUUID();
    var incident=UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.api_fetch_recovery
          (incident_id,tenant_id,binding_ref,resource_key,deadline,retry_at,attempts,last_code)
        values(:i,:t,:b,'read',clock_timestamp()+interval '1 hour',clock_timestamp(),127,'SOURCE_UNAVAILABLE')
        """).param("i",incident).param("t",tenant).param("b",binding).update();
    assertThatThrownBy(()->recovery.fetch(tenant,binding,"read",()->{
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofHours(2));
    })).isInstanceOf(DomainFailure.class);
    String due="update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp(),next_probe_at=null where incident_id=:i";
    assertThat(db.sql("select paused and retry_at>clock_timestamp()+interval '119 minutes' from ouf_onboarding.api_fetch_recovery where incident_id=:i")
        .param("i",incident).query(Boolean.class).single()).isTrue();
    db.sql(due).param("i",incident).update();
    recovery.probe(tenant,binding,(resource,cause)->0L);
    assertThat(db.sql("select retry_at>clock_timestamp()+interval '59 minutes' from ouf_onboarding.api_fetch_recovery where incident_id=:i")
        .param("i",incident).query(Boolean.class).single()).isTrue();
    assertThatThrownBy(()->recovery.fetch(tenant,binding,"read",()->"unexpected")).isInstanceOf(DomainFailure.class);
    db.sql(due).param("i",incident).update();
    recovery.probe(tenant,binding,(resource,cause)->"read".equals(resource) && "SOURCE_UNAVAILABLE".equals(cause)?1L:0L);
    assertThatThrownBy(()->recovery.fetch(tenant,binding,"read",()->{
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(1));
    })).isInstanceOf(DomainFailure.class);
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where incident_id=:i")
        .param("i",incident).update();
    recovery.probe(tenant,binding,(resource,cause)->{throw new AssertionError("second probe within one hour");});
    db.sql(due).param("i",incident).update();
    recovery.probe(tenant,binding,(resource,cause)->1L);
    assertThatThrownBy(()->recovery.fetch(tenant,binding,"read",()->"unexpected")).isInstanceOf(DomainFailure.class);
    db.sql(due).param("i",incident).update();
    recovery.probe(tenant,binding,(resource,cause)->2L);
    assertThat(recovery.fetch(tenant,binding,"read",()->"recovered")).isEqualTo("recovered");
    assertThat(db.sql("select attempts from ouf_onboarding.api_fetch_session where incident_id=:i order by generation")
        .param("i",incident).query(Integer.class).list()).containsExactly(128,1,1);
    assertThat(db.sql("select resolved_at is not null from ouf_onboarding.api_fetch_incident where incident_id=:i")
        .param("i",incident).query(Boolean.class).single()).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"REVOKED","EXPIRED","REPLACED","OWNER_CHANGED","PERMISSION_LOST","MISSING"})
  void firstLotSurvivesRestartButCannotOutliveTheOwnerMandate(String change) throws Exception {
    var vectors=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts","ouf.codelist-exchange.v1","vectors.json")));
    var scope=new RowModelArchive.Scope(UUID.randomUUID(),UUID.randomUUID());
    String tenant=UUID.randomUUID().toString(),id="src1";
    String batch=hash(JSON.valueToTree(scope.analysisId())).substring(7);
    var user=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        Set.of(RowModelService.PREPARE,RowModelService.READ));
    ObjectNode ticket=vectors.at("/MANDATE/request/body").deepCopy();
    var request=(ObjectNode)ticket.get("request");
    request.put("tenant",tenant).put("practiceRef",scope.practiceRef().toString())
        .put("analysisId",scope.analysisId().toString()).put("collection","unit").put("fieldsSha256","f".repeat(64))
        .put("schemaVersion","v");
    ((ObjectNode)request.get("unitProfileRef")).put("profileId",UUID.randomUUID().toString());
    var pin=SourceUnitProfiles.Reference.parse(request.get("unitProfileRef"));
    String binding = "gateway://sources/" + scope.practiceRef();
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        values (:p,:t,:u,:b,:slot,'BINDING_AVAILABLE',:id,clock_timestamp())
        """).param("p",scope.practiceRef()).param("t",tenant).param("u",user.subjectId()).param("b",binding)
        .param("slot",scope.practiceRef().toString()).param("id",UUID.randomUUID()).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
          prepare_key,already_bound) values (:p,0,'unit',:s,'{}',:k,true)
        """).param("p",scope.practiceRef()).param("s",id).param("k",UUID.randomUUID()).update();
    // The native profile store and its Gateway metadata read are the fixture boundary.
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,
          profile_version,prepared_by,schema_version,fields_sha256,epoch,source_schema,unit_profile,schema_hash,
          extraction,readiness,status) values (:id,:t,:b,'unit',:s,1,:u,'v',:f,'test-1','{}','{}',:h,'{}','{}','READY')
        """).param("id",pin.profileId()).param("t",tenant).param("b",binding)
        .param("s",id).param("u",user.subjectId()).param("f","f".repeat(64)).param("h",pin.schemaHash()).update();
    db.sql("update ouf_onboarding.api_conversation_selection set profile_id=:id where practice_id=:p")
        .param("id",pin.profileId()).param("p",scope.practiceRef()).update();
    var policies=new AuthorizationPolicyRegistry(db,mapper,canonicalHash);
    var now=java.time.Instant.now();
    var search=new CapabilityDescriptor("ouf.semantic.search.batch","READ","ouf.semantic.search",
        Set.of(PrincipalContext.ActorType.HUMAN));
    var grant=new Grant("search",search.capabilityId(),tenant,user.subjectId(),null,null,now.minusSeconds(1),now.plusSeconds(600));
    var bundle=policies.publish(new PolicyBundle("test-"+scope.analysisId(),1,now,List.of(search),List.of(grant)),"test");
    policies.activate(bundle.bundleId(),bundle.version());
    db.sql("""
        insert into ouf_authorization.analysis_mandate_api(mandate_ref,installation,analysis_id,unit_ref,
          profile_version,profile_id,schema_hash,issuer,tenant,subject_id,client_id,mcp_workload,operations,
          policy_epoch,policy_bundle_hash,rights_hash,scopes,start_ref,command_key,issue_key,issue_hash,generation,
          state,version,authenticated_at_ms,issued_at_ms,expires_at_ms,discovery_kind,discovery_version)
        select gen_random_uuid(),'row-test',:batch,'collection:0',:v,:profile,:hash,:issuer,:tenant,:subject,
          'client','mcp',array['semantic.search.batch','semantic.discovery.request','semantic.discovery.status',
          'semantic.discovery.candidates'],repeat('a',64),:policy,repeat('b',64),array['ouf.semantic.search',
          'ouf.semantic.discovery'],gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),repeat('c',64),1,
          'ACTIVE',1,ms,ms,ms+86400000,'API_SCHEMA',1
        from (select floor(extract(epoch from clock_timestamp())*1000)::bigint ms) stamp
        """).param("batch",batch).param("profile",pin.profileId()).param("v",pin.profileVersion())
        .param("hash",pin.schemaHash().substring(7)).param("policy",bundle.contentHash().substring(7))
        .param("tenant",tenant).param("issuer",user.issuer()).param("subject",user.subjectId()).update();
    ObjectNode technical=vectors.at("/PIN_API/response/body").deepCopy();
    technical.remove(List.of("practiceState","evidenceHashes"));
    for (String k:List.of("tenant","practiceRef","unitProfileRef")) technical.set(k,request.get(k));
    var profile=technical.deepCopy().put("pinVersion",1).put("catalogHash",request.get("catalogHash").asText());
    var authority=archive.preliminary(tenant,batch,scope.practiceRef(),profile,
        new RowSemantic.Release(technical.get("catalog"),technical.get("generation")));
    when(drafts.unit(tenant,id,technical.get("unitProfileRef"))).thenReturn(Optional.of(profile));
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(
        new AuthorizationDecision(true,"ALLOW","test","test",1));
    var source=new CodelistSource(db,archive,drafts,grants);
    org.springframework.test.util.ReflectionTestUtils.setField(source,"ingestion","reader");
    org.springframework.test.util.ReflectionTestUtils.setField(source,"semantic","verifier");
    var reader=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"reader","acr","issuer","audience",
        Set.of(CodelistSource.MANDATE));
    var prober=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"reader","acr","issuer","audience",
        Set.of(CodelistSource.PROBE));
    var context=request.deepCopy();
    var checkpoint=new CodelistCheckpoint(db,context,request.get("proposal"),true,"test-1");
    checkpoint.reserve(request,technical,authority);
    var resumed=new CodelistCheckpoint(db,context,request.get("proposal"),true,"test-1");
    assertThatThrownBy(()->checkpoint.reserve(request,technical,authority)).isInstanceOf(IllegalArgumentException.class);
    resumed.reserve(request,technical,authority);
    assertThat(source.answer(reader,ticket,false).path("requestHash").asText()).isEqualTo(hash(request));
    ObjectNode probe=vectors.at("/PROBE_MANDATE/request/body").deepCopy();
    probe.set("request",request);
    assertThatThrownBy(()->source.answer(reader,probe,true)).isInstanceOf(SecurityException.class);
    assertThat(source.answer(prober,probe,true).path("healthy").asBoolean()).isTrue();
    var verifier=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",
        Set.of(RowCsvPractice.PIN));
    assertThat(source.pin(verifier,pin.profileId(),1)).isEmpty();
    var evidence=vectors.at("/FIRST_LOT/response/body/evidence");
    resumed.advance(evidence,hash(evidence),0,"VERIFYING");
    assertThat(source.pin(verifier,pin.profileId(),1).orElseThrow().at("/evidenceHashes/0").asText())
        .isEqualTo(CodelistCheckpoint.attestation(request.get("proposal"),hash(evidence)));
    assertThat(source.answer(reader,ticket,false).path("authorized").asBoolean()).isTrue();
    var wrong=ticket.deepCopy();
    ((ObjectNode)wrong.get("request")).put("generation","urn:other");
    assertThatThrownBy(()->source.answer(reader,wrong,false)).isInstanceOf(SecurityException.class);
    // A changed request cannot learn the state of the original delegation.
    for (String key:List.of("tenant","operationId","generation","field")) {
      var mismatch=probe.deepCopy();
      mismatch.withObject("/request").put(key,"other");
      assertThatThrownBy(()->source.answer(prober,mismatch,true)).isInstanceOf(SecurityException.class);
    }
    if ("MISSING".equals(change)) {
      db.sql("update ouf_onboarding.codelist_preliminary set api_mandate_ref=gen_random_uuid() where tenant_id=:t")
          .param("t",tenant).update();
      assertThatThrownBy(()->source.answer(prober,probe,true)).isInstanceOfSatisfying(DomainFailure.class,
          failure->assertThat(failure.status().value()).isEqualTo(503));
      return;
    }
    if ("PERMISSION_LOST".equals(change)) {
      // The service remains authorized. Removing the person's grant does not terminate the API registry row.
      var reduced=policies.publish(new PolicyBundle(bundle.bundleId(),2,java.time.Instant.now(),List.of(search),List.of()),"test");
      policies.activate(reduced.bundleId(),reduced.version());
      assertThatThrownBy(()->source.answer(prober,probe,true)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->source.answer(reader,ticket,false)).isInstanceOf(SecurityException.class);
    }
    var state="EXPIRED".equals(change)?"EXPIRED":"REVOKED";
    db.sql("""
        update ouf_authorization.analysis_mandate_api set state=:state,version=2,terminal_reason=:reason
        where mandate_ref=:ref
        """).param("ref",authority.mandateRef()).param("state",state)
        .param("reason","EXPIRED".equals(state)?"FIRST_ROUND_COMPLETE":"HUMAN_REVOCATION").update();
    if ("OWNER_CHANGED".equals(change)) {
      db.sql("update ouf_onboarding.api_conversation set subject_id='other' where practice_id=:p")
          .param("p",scope.practiceRef()).update();
      assertThatThrownBy(()->source.answer(prober,probe,true)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->source.answer(reader,ticket,false)).isInstanceOf(SecurityException.class);
      return;
    }
    if ("REPLACED".equals(change)) {
      // A replacement may even share the same millisecond deadline.
      db.sql("""
          insert into ouf_authorization.analysis_mandate_api(mandate_ref,installation,analysis_id,unit_ref,
            profile_version,profile_id,schema_hash,issuer,tenant,subject_id,client_id,mcp_workload,operations,
            policy_epoch,policy_bundle_hash,rights_hash,scopes,start_ref,command_key,issue_key,issue_hash,generation,
            state,version,authenticated_at_ms,issued_at_ms,expires_at_ms,discovery_kind,discovery_version)
          select gen_random_uuid(),installation,analysis_id,unit_ref,profile_version,profile_id,schema_hash,issuer,
            tenant,subject_id,client_id,mcp_workload,operations,policy_epoch,policy_bundle_hash,rights_hash,scopes,
            start_ref,command_key,gen_random_uuid(),issue_hash,generation+1,'ACTIVE',1,authenticated_at_ms,
            issued_at_ms,expires_at_ms,discovery_kind,discovery_version
          from ouf_authorization.analysis_mandate_api where mandate_ref=:ref
          """).param("ref",authority.mandateRef()).update();
      assertThat(archive.mandate(tenant,user.subjectId(),batch)).isEqualTo(pin);
      var next=archive.preliminary(tenant,batch,scope.practiceRef(),profile,
          new RowSemantic.Release(technical.get("catalog"),technical.get("generation")));
      assertThatThrownBy(()->resumed.reserve(request,technical,next)).hasMessage("CODELIST_MANDATE");
    }
    assertThatThrownBy(()->source.pin(verifier,pin.profileId(),1)).isInstanceOf(SecurityException.class);
    var terminal=source.answer(prober,probe,true);
    assertThat(terminal.path("contract").asText()).isEqualTo("ouf.codelist.probe-mandate-terminal.v1");
    assertThat(terminal.path("status").asText()).isEqualTo(state);
    assertThat(terminal.path("healthy").booleanValue()).isFalse();
    assertThatThrownBy(()->source.answer(reader,ticket,false)).isInstanceOf(SecurityException.class);
    if ("REPLACED".equals(change)) {
      db.sql("""
          update ouf_onboarding.codelist_preliminary set api_mandate_ref=null,api_mandate_generation=null
          where tenant_id=:t
          """).param("t",tenant).update();
      assertThatThrownBy(()->source.answer(prober,probe,true)).isInstanceOfSatisfying(DomainFailure.class,
          failure->assertThat(failure.status().value()).isEqualTo(503));
    }
  }

  @Test void preliminaryCheckpointFencesOldWorkersAndBindsEvidenceAfterRestart() throws Exception {
    var v=CodelistPracticeTest.vector("10-partial-coverage");
    ObjectNode evidence=v.get("evidence").deepCopy();
    evidence.put("practiceRef",UUID.randomUUID().toString());
    var proposal=v.get("proposal");
    var first=new CodelistCheckpoint(db,evidence,proposal,false,"2026-03-01");
    first.advance(evidence,hash(evidence),1,"VERIFYING");
    var resumed=new CodelistCheckpoint(db,evidence,proposal,false,"2026-03-01");
    assertThat(resumed.offset()).isEqualTo(1);
    var pin=JSON.createObjectNode().put("tenant",evidence.get("tenant").asText())
        .put("practiceRef",evidence.get("practiceRef").asText()).put("version",evidence.get("pinVersion").asInt());
    var analysis=UUID.fromString(evidence.get("analysisId").asText());
    assertThat(CodelistCheckpoint.attestations(db,pin,Set.of(UUID.randomUUID())).get("evidenceHashes").size()).isZero();
    assertThat(CodelistCheckpoint.attestations(db,pin,Set.of(UUID.randomUUID(),analysis)).at("/evidenceHashes/0").asText())
        .isEqualTo(CodelistCheckpoint.attestation(proposal,hash(evidence)));
    assertThat(CodelistCheckpoint.attestations(db,pin.put("version",2),Set.of(analysis)).get("evidenceHashes").size()).isZero();
    assertThatThrownBy(()->first.advance(evidence,hash(evidence),2,"VERIFIED")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->resumed.advance(evidence,hash(proposal),2,"VERIFIED")).isInstanceOf(IllegalArgumentException.class);
    resumed.advance(evidence,hash(evidence),2,"VERIFIED");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void ownerReadsOnlyMetadataAndFencesConcurrentThsAgainstFrozenHistory(boolean v2) throws Exception {
    RowV2ContractTest.verifyInventory();
    // Exercise the same owner with the THS gate on without opening an OAuth listener.
    var service=new RowModelService(conversation,sources,archive,grants,semantic,drafts,true,
        (java.time.Duration)org.springframework.test.util.ReflectionTestUtils.getField(configuredService,"ttl"),"verifier");
    service.v2Enabled=v2;
    var model = v2?RowV2ContractTest.model("prima"):example("prima");
    var scope = new RowModelArchive.Scope(UUID.randomUUID(),UUID.randomUUID());
    String tenant = model.get("tenant").asText();
    var user = new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        Set.of(RowModelService.PREPARE,RowModelService.READ,RowModelService.REVIEW));
    var worker = new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",
        Set.of(RowModelService.ATTEST,RowModelService.INVALIDATE));
    var allow = new AuthorizationDecision(true,"ALLOW","test","test",1);
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(allow);
    ((ObjectNode)model.at("/source/unitProfileRef")).put("profileId",UUID.randomUUID().toString());
    var pin = SourceUnitProfiles.Reference.parse(model.at("/source/unitProfileRef"));
    var id = model.at("/source/sourceId").asText();
    String binding = "gateway://sources/" + scope.practiceRef();
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        values (:p,:t,:u,:b,:slot,'BINDING_AVAILABLE',:id,clock_timestamp())
        """).param("p",scope.practiceRef()).param("t",tenant).param("u",user.subjectId()).param("b",binding)
        .param("slot",scope.practiceRef().toString()).param("id",UUID.randomUUID()).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
          prepare_key,already_bound) values (:p,0,'unit',:s,'{}',:k,true)
        """).param("p",scope.practiceRef()).param("s",id).param("k",UUID.randomUUID()).update();
    // The native profile store and its Gateway metadata read are the fixture boundary.
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,
          profile_version,prepared_by,schema_version,fields_sha256,source_schema,unit_profile,schema_hash,
          extraction,readiness,status) values (:id,:t,:b,'unit',:s,1,:u,'v',:f,'{}','{}',:h,'{}','{}','READY')
        """).param("id",pin.profileId()).param("t",tenant).param("b",binding)
        .param("s",id).param("u",user.subjectId()).param("f","f".repeat(64)).param("h",pin.schemaHash()).update();
    db.sql("update ouf_onboarding.api_conversation_selection set profile_id=:id where practice_id=:p")
        .param("id",pin.profileId()).param("p",scope.practiceRef()).update();
    var schema = model.at("/source/schemaVersion").asText();
    when(sources.verify(pin,tenant,user.subjectId())).thenReturn(Map.of("collection","unit","binding_ref",binding,
        "source_id",id,"schema_version",schema,"fields_sha256","f".repeat(64),"extraction",Map.of()));
    var raw = JSON.createObjectNode().put("collection","unit").put("fieldsSha256","f".repeat(64)).put("schemaVersion",schema);
    ObjectNode projection = model.at("/source/projection").deepCopy();
    projection.set("document",fixture("casi-riferimento/prima").at("/input/api/documento"));
    raw.set("projection",projection);
    when(sources.schemaMetadata(eq(tenant),eq(binding),eq("unit"),anyString())).thenReturn(raw);
    var release=new RowSemantic.Release(model.get("catalog"),v2?JSON.valueToTree("synthetic:release"):JSON.valueToTree(1));
    when(semantic.catalog(tenant)).thenReturn(release);
    var profile=JSON.createObjectNode().put("tenant",tenant).put("eligibleFrom",java.time.Instant.EPOCH.toString())
        .put("grain",model.at("/plan/grain").asText()).put("recordReason",model.at("/plan/groups/0/reason").asText());
    profile.putObject("policy").put("identity","key").put("temporal","none").put("authority","source")
        .put("changeRepresentation","snapshot").put("sync","deferred");
    profile.set("fields",model.at("/plan/leaves"));
    profile.set("roots",model.at("/plan/roots"));
    profile.set("nodes",model.at("/plan/nodes"));
    profile.putObject("maps").set(model.at("/plan/valueMaps/0/valueMapRef").asText(),model.at("/plan/valueMaps/0"));
    if(v2) {
      profile.put("contract",RowV2.CONTRACT);
      profile.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
      var readers=profile.putObject("readers");
      readers.set("INGESTION",profile.get("contracts"));
      readers.set("UDP",profile.get("contracts"));
      profile.set("plan",model.get("plan"));
      profile.set("evidence",model.get("evidence"));
      profile.set("unitProfileRef",model.at("/source/unitProfileRef"));
      when(drafts.unit(tenant,id,model.at("/source/unitProfileRef"))).thenReturn(Optional.of(profile));
      when(semantic.codelist(eq(tenant),any())).thenAnswer(call -> {
        ObjectNode request=call.getArgument(1);
        assertThat(request.size()).isEqualTo(10);
        assertThat(request.path("profileHash").asText()).isEqualTo(hash(model.required("source")));
        assertThat(canonical(request.get("values"))).isEqualTo("[{\"code\":\"B\"},{\"code\":\"R\"}]");
        var c=model.at("/plan/leaves/1/codelist");
        var response=JSON.createObjectNode();
        for(String k:List.of("matched","unmatched","ambiguous","rejected","assessmentRef")) response.set(k,c.required(k));
        var candidate=response.putObject("candidate");
        candidate.set("codelist",c);
        candidate.set("valueMap",model.at("/plan/valueMaps/0"));
        return response;
      });
    }
    when(drafts.profile(eq(tenant),any(),eq(release.catalog()))).thenReturn(profile);
    String batch=hash(JSON.valueToTree(scope.analysisId())).substring(7);
    var args=JSON.createObjectNode().put("batchId",batch).put("analysisId",scope.analysisId().toString()).put("expectedVersion",0);
    args.set("unitProfileRef",model.at("/source/unitProfileRef"));
    var query=args.deepCopy().put("practiceRef",scope.practiceRef().toString()).put("contract",model.path("contract").asText()).put("view","ROW_MODEL");
    query.remove("expectedVersion");
    assertThatThrownBy(()->service.project(()->user,scope,0,args)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(sources,semantic);
    var policies=new AuthorizationPolicyRegistry(db,mapper,canonicalHash);
    var bundle=policies.publish(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
        "test-"+scope.analysisId(),1,java.time.Instant.now(),List.of(),List.of()),"test");
    policies.activate(bundle.bundleId(),bundle.version());
    db.sql("""
        insert into ouf_authorization.analysis_mandate_api(mandate_ref,installation,analysis_id,unit_ref,
          profile_version,profile_id,schema_hash,issuer,tenant,subject_id,client_id,mcp_workload,operations,
          policy_epoch,policy_bundle_hash,rights_hash,scopes,start_ref,command_key,issue_key,issue_hash,generation,
          state,version,authenticated_at_ms,issued_at_ms,expires_at_ms,discovery_kind,discovery_version)
        select gen_random_uuid(),'row-test',:batch,'collection:0',:v,:profile,:hash,:issuer,:tenant,:subject,
          'client','mcp',array['semantic.search.batch','semantic.discovery.request','semantic.discovery.status',
          'semantic.discovery.candidates'],repeat('a',64),:policy,repeat('b',64),array['ouf.semantic.search',
          'ouf.semantic.discovery'],gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),repeat('c',64),1,
          'ACTIVE',1,ms,ms,ms+86400000,'API_SCHEMA',1
        from (select floor(extract(epoch from clock_timestamp())*1000)::bigint ms) stamp
        """).param("batch",batch).param("profile",pin.profileId()).param("v",pin.profileVersion())
        .param("hash",pin.schemaHash().substring(7)).param("policy",bundle.contentHash().substring(7))
        .param("tenant",tenant).param("issuer",user.issuer()).param("subject",user.subjectId()).update();
    assertThat(service.resolve(user,scope.analysisId(),args)).isEqualTo(scope);
    var wrongMediator=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"other","acr","issuer",
        "audience",user.scopes());
    assertThatThrownBy(()->service.resolve(wrongMediator,scope.analysisId(),args)).isInstanceOf(SecurityException.class);
    var manifest=v2?RowV2ContractTest.fixture("catalogo"):fixture("catalogo");
    var bad=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"other","acr","issuer","audience",
        Set.of(RowModelService.ATTEST,RowModelService.INVALIDATE));
    // Semantic verifies basis, then calls the owner twice. Capture the version actually sent.
    var attempts=new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call -> {
      ObjectNode request=call.getArgument(1);
      int revision=attempts.incrementAndGet();
      int version=request.required("expectedVersion").intValue();
      var basis=request.required("basis");
      assertThat(basis.has("result")).isFalse();
      assertThat(basis.path("revision").asInt()).isEqualTo(revision);
      String name=List.of("prima","rettifica","attesa").get(revision-1);
      var vector=v2?RowV2ContractTest.model(name):example(name);
      assertThat(basis.get("source")).isEqualTo(model.get("source"));
      assertThat(basis.get("catalog")).isEqualTo(vector.get("catalog"));
      for (int i=0;i<4;i++) assertThat(basis.at("/plan/leaves/"+i+"/target"))
          .isEqualTo(vector.at("/plan/leaves/"+i+"/target"));
      if (revision==1) assertThat(basis.get("plan")).isEqualTo(vector.get("plan"));
      if (revision==2) assertThat(basis.at("/plan/change/recheck")).isEqualTo(vector.at("/plan/change/recheck"));
      ObjectNode verified=basis.deepCopy();
      var result=verified.putObject("result").put("status","VERIFICATO_SU_SCHEMA");
      result.set("rules",vector.at("/result/rules"));
      result.set("binding",RowModel.binding(verified));
      var body=request.deepCopy();
      body.set("generation",release.generation());
      body.remove("basis");
      body.set("model",verified);
      body.set("manifest",manifest);
      if (revision==1) {
        assertThat(service.row(user,scope,query)).containsEntry("state","PROJECTED").doesNotContainKey("model");
        assertThatThrownBy(() -> service.attest(bad,scope,version,body)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.attest(user,scope,version,body)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.attest(worker,scope,version,body.deepCopy().put("generation",2))).hasMessage("ROW_RELEASE");
        var altered=body.deepCopy();
        ((ObjectNode)altered.get("manifest")).put("version","other");
        assertThatThrownBy(() -> service.attest(worker,scope,version,altered)).hasMessage("ROW_RELEASE");
        var changed=body.deepCopy();
        ((ObjectNode)changed.at("/model/plan")).put("grain","other");
        assertThatThrownBy(() -> service.attest(worker,scope,version,changed)).hasMessage("ROW_PENDING_BASIS");
      }
      var earliest=java.time.Instant.now().plus(java.time.Duration.ofHours(8));
      var recorded=service.attest(worker,scope,version,body);
      if (revision!=3)
        assertThat(service.expires(recorded)).isBetween(earliest,java.time.Instant.now().plus(java.time.Duration.ofHours(8)));
      assertThat(service.attest(worker,scope,version,body).id()).isEqualTo(recorded.id());
      assertThat(archive.read(tenant,scope,null).version()).isEqualTo(version+1);
      if(v2)return JSON.createObjectNode().put("version",recorded.version()).put("state",recorded.state())
          .put("receiptRef",recorded.id().toString());
      var assessment=JSON.createObjectNode().put("generation",1).put("catalogHash",hash(manifest));
      assessment.set("result",result);
      return assessment;
    }).when(semantic).assess(eq(tenant),any());
    var first=service.project(() -> user,scope,0,args);
    assertThat(first.version()).isEqualTo(2);
    if (v2) {
      var receipt=service.commandReceipt(scope,first);
      assertThat(receipt).containsOnlyKeys("practiceRef","version","state","next");
      assertThat(RowModelService.bounded(receipt).length).isLessThanOrEqualTo(65536);
      var order=inOrder(semantic);
      order.verify(semantic).codelist(eq(tenant),any());
      order.verify(semantic).assess(eq(tenant),any());
    }
    var page=service.page(scope,first,0,1,"FIELDS",false);
    JsonNode column=JSON.valueToTree(page.get("columns"));
    assertThat(column.get(0).has("description")).isFalse();
    assertThat(column.get(0).has("enum")).isFalse();
    assertThat(column.at("/0/field").asText()).isNotBlank();
    assertThat(page).containsEntry("hasMore",true);
    assertThat(service.row(user,scope,query)).containsEntry("analysisId",batch).containsEntry("evidenceVerified",true)
        .containsEntry("verifiedCatalog",model.get("catalog")).containsKeys("reviewUrl","reviewExpiresAt");
    var transientFailure=SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",true);
    when(semantic.catalog(tenant)).thenThrow(transientFailure).thenReturn(release);
    assertThatThrownBy(() -> service.row(user,scope,query)).isSameAs(transientFailure);
    assertThat(archive.read(tenant,scope,null).id()).isEqualTo(first.id());
    assertThatThrownBy(() -> service.row(user,scope,query.deepCopy().put("batchId","e".repeat(64))))
        .isInstanceOf(DomainFailure.class);
    UUID key=UUID.randomUUID();
    var alternative=proposal(scope,batch,first,key,0);
    var proposed=service.propose(() -> user,scope,2,1,key,alternative);
    assertThat(service.propose(() -> user,scope,2,1,key,alternative).id()).isEqualTo(proposed.id());
    assertThatThrownBy(() -> service.propose(() -> user,scope,2,1,key,alternative.deepCopy().put("reason","changed")))
        .isInstanceOf(DomainFailure.class);
    assertThatThrownBy(() -> service.decide(user,scope,3,proposed.configurationHash(),"confirm",""))
        .hasMessage("ROW_CANDIDATE_REQUIRED");
    if(v2) {
      var request=JSON.createObjectNode().put("operation","PROPOSE").put("batchId",batch).put("analysisId",scope.analysisId().toString())
          .put("commandKey",key.toString()).put("requestHash",RowIntent.original("PROPOSE",alternative).digest());
      assertThat(service.reconcile(user,request).path("status").asText()).isEqualTo("SUCCEEDED");
      assertThatThrownBy(() -> service.reconcile(user,request.deepCopy().put("requestHash",hash(args))))
          .hasMessage("IDEMPOTENCY_KEY_REUSE");
      request.put("commandKey",UUID.randomUUID().toString());
      assertThat(service.reconcile(user,request).path("status").asText()).isEqualTo("UNKNOWN");
    }
    var reviewer=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(RowModelService.REVIEW));
    var corrected=service.decide(reviewer,scope,3,proposed.configurationHash(),"changes",example("rettifica").at("/plan/change/answer").asText(),
        v2?Map.of("kind","ATTESTED","source","Verbale sintetico THS","fields",List.of("/codice"),"question","Sede o gestore?"):null);
    assertThat(corrected.version()).isEqualTo(5);
    var currentKey=UUID.randomUUID();
    var card=service.propose(() -> user,scope,5,2,currentKey,proposal(scope,batch,corrected,currentKey,-1));
    assertThat(card.version()).isEqualTo(7);
    assertThat(card.material().at("/model/revision").asInt()).isEqualTo(2);
    assertThat(card.material().at("/candidate/revision").asInt()).isEqualTo(3);
    assertThatThrownBy(() -> service.decide(user,scope,7,corrected.configurationHash(),"confirm","")).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(() -> service.decide(user,scope,5,card.configurationHash(),"confirm","")).isInstanceOf(DomainFailure.class);
    Callable<String> command=() -> {
      try { return service.decide(user,scope,7,card.configurationHash(),"confirm","").state(); }
      catch (DomainFailure stale) { return stale.code(); }
    };
    try (var pool=Executors.newFixedThreadPool(2)) {
      var outcomes=pool.invokeAll(List.of(command,command));
      assertThat(List.of(outcomes.getFirst().get(),outcomes.getLast().get()))
          .contains("ATTESA_LOTTO").allMatch(value -> Set.of("ATTESA_LOTTO","ROW_STALE_VERSION").contains(value));
    }
    var approved=archive.read(tenant,scope,null);
    assertThat(archive.read(tenant,scope,4).state()).isEqualTo("CHANGES_REQUESTED");
    if (v2) {
      when(semantic.codesEnabled()).thenReturn(true);
      var feedbackPage=service.page(scope,archive.read(tenant,scope,4),0,1,"SOURCE",true);
      JsonNode notes=JSON.valueToTree(feedbackPage.get("reviewFeedback"));
      assertThat(notes.at("/0/target").asText()).isEqualTo("/codice");
      assertThat(notes.at("/0/section").asText()).isEqualTo("FIELD");
      assertThat(notes.at("/0/reason").asText()).isEqualTo("ATTESTED");
      assertThat(notes.at("/0/note")).isEqualTo(example("rettifica").at("/plan/change/answer"));
      assertThat(notes.path(0).size()).isEqualTo(4);
      when(semantic.codesEnabled()).thenReturn(false);
    }
    assertThat(approved.version()).isEqualTo(8);
    var response=service.row(user,scope,query);
    assertThat(response).containsEntry("state","ATTESA_LOTTO").doesNotContainKeys("reviewUrl","reviewExpiresAt");
    assertThat(response.get("verifiedReceiptRef")).isEqualTo(approved.material().at("/model/result/approval/receiptRef"));
    assertThat(approved.material().at("/model/result/rules")).isEqualTo((v2?RowV2ContractTest.model("attesa"):example("attesa")).at("/result/rules"));
    assertThat(service.read(user,scope,2).state()).isEqualTo("VERIFICATO_SU_SCHEMA");
    assertThatThrownBy(() -> archive.read("another",scope,null)).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(() -> db.sql("update ouf_onboarding.row_model_history set actor='other' where analysis_id=:a")
        .param("a",scope.analysisId()).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
    var newRelease=new RowSemantic.Release(model.get("catalog"),JSON.valueToTree(2));
    when(semantic.catalog(tenant)).thenReturn(newRelease);
    var notice=JSON.createObjectNode().put("eventId",UUID.randomUUID().toString()).put("generation",2);
    notice.set("catalog",model.get("catalog"));
    assertThatThrownBy(() -> service.catalogChanged(bad,notice)).isInstanceOf(SecurityException.class);
    // THS 7 absent, correct identity. No ACK and no invalidation.
    var withoutNotice=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",
        Set.of(RowModelService.ATTEST));
    assertThatThrownBy(()->service.catalogChanged(withoutNotice,notice)).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.status().value()).isEqualTo(403);
      assertThat(f.properties()).containsEntry("capability",RowModelService.INVALIDATE);
    });
    // THS 7 restored, THS 2 absent. The same notice must still be deliverable.
    var denied=RowSemantic.translated(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",
        java.time.Duration.ofSeconds(73),"PERMISSION_DENIED",null,null,403),RowSemantic.READ);
    when(semantic.catalog(tenant)).thenThrow(denied).thenReturn(newRelease);
    assertThatThrownBy(()->service.catalogChanged(worker,notice)).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.status().value()).isEqualTo(403);
      assertThat(f.properties()).containsEntry("retryAfter",73L).containsEntry("capability",RowSemantic.READ);
    });
    assertThat(archive.read(tenant,scope,null).version()).isEqualTo(8);
    service.catalogChanged(worker,notice);
    service.catalogChanged(worker,notice);
    assertThat(service.row(user,scope,query)).containsEntry("state","INVALIDATED").containsEntry("version",9)
        .doesNotContainKeys("verifiedReceiptRef","model","reviewUrl");
    assertThat(attempts.get()).isEqualTo(3);
    db.sql("""
        update ouf_authorization.analysis_mandate_api set state='REVOKED',version=2,terminal_reason='CLOSED'
        where installation='row-test' and analysis_id=:batch
        """).param("batch",batch).update();
    assertThatThrownBy(()->service.row(user,scope,query)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->service.card(user,scope)).isInstanceOf(SecurityException.class);
    var late=JSON.createObjectNode();
    late.putObject("model").put("tenant",tenant).put("analysisId",scope.analysisId().toString());
    assertThatThrownBy(()->service.attest(worker,scope,9,late)).isInstanceOf(SecurityException.class);
    assertThat(archive.read(tenant,scope,null).version()).isEqualTo(9);
    assertThatThrownBy(()->service.project(()->user,scope,0,args)).isInstanceOf(SecurityException.class);
    verify(sources).verify(pin,tenant,user.subjectId());
    verify(sources).schemaMetadata(eq(tenant),eq(binding),eq("unit"),anyString());
    verify(sources).registerProjection(eq(tenant),eq(id),eq(pin.profileId()),any());
    verifyNoMoreInteractions(sources);
  }

  private static ObjectNode proposal(RowModelArchive.Scope scope,String batch,RowModelArchive.Event e,UUID key,int index) {
    var model=e.material().get("model");
    return JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString())
        .put("batchId",batch).put("commandKey",key.toString()).put("reason","Confrontare le letture")
        .put("expectedVersion",e.version()).put("expectedRevision",model.path("revision").asInt())
        .put("basisHash",model.at("/result/binding/basisHash").asText())
        .put("readingHash",index<0?model.at("/result/binding/planHash").asText():RowDraft.reading(model,index));
  }
}
