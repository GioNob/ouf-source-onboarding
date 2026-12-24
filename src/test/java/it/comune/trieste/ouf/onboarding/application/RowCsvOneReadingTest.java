package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

/** How many times the file is read and scanned, from the opening of the practice to its candidate. */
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
class RowCsvOneReadingTest {
  static final int PAGE=8;
  @Autowired JdbcClient db;
  @Autowired TransactionTemplate tx;
  @Autowired ManagedFileService files;
  @Autowired RowCsvPractice csv;
  @Autowired RowCsvExecution configured;
  @Autowired ObjectProvider<RowPublication> publications;
  @Autowired PublishedBundleCompiler compiler;
  @Autowired ObjectProvider<ManagedFileStagingStore> storage;
  @MockitoBean ManagedFileStagingStore store;
  @MockitoBean RowControlGateway channel;
  @MockitoBean RowSemantic semantic;
  @MockitoBean RowModelArchive archive;
  @MockitoBean AuthorizationPolicyRegistry grants;

  /** One practice with its own file and tenant. */
  final class Practice {
    final UUID asset=UUID.randomUUID(),profile=UUID.randomUUID();
    final String tenant=UUID.randomUUID().toString(),ref="object://staging/"+asset;
    final PrincipalContext user=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp",
        "acr","issuer","audience",Set.of(PREPARE,READ,RowModelService.REVIEW,"ouf.managed-source.onboarding.create"));
    final ObjectNode vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    final byte[] bytes;
    final int rows;
    final RowSemantic.Release release=new RowSemantic.Release(vector.at("/pin/catalog"),vector.at("/pin/generation"));
    final ObjectNode source,open;
    ObjectNode basis;
    String id;
    RowModelArchive.Scope scope;

    final boolean typed;

    Practice(int rows) throws Exception { this(rows,false); }

    Practice(int rows,boolean typed) throws Exception {
      this.rows=rows;
      this.typed=typed;
      var text=new StringBuilder("sigla;titolo\n");
      for (int i=0;i<rows;i++) text.append('M').append(i).append(';').append(i%5==3?"":i%5==4?"\"Luce; è\n🙂\"":"Ombra "+i%3).append('\n');
      bytes=text.toString().getBytes(StandardCharsets.UTF_8);
      String digest=new CanonicalHash(JSON).ofBytes(bytes);
      when(store.get(ref)).thenAnswer(call->bytes.clone());
      when(semantic.catalog(tenant)).thenReturn(release);
      db.sql("""
          insert into ouf_onboarding.managed_file_asset
            (asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,tenant_id,status)
          values (:a,:ref,:h,'text/csv',:n,'author','retention://fixture',:t,'PROFILED')
          """).param("a",asset).param("ref",ref).param("h",digest).param("n",bytes.length).param("t",tenant).update();
      var columns=JSON.createArrayNode();
      for (String field:List.of("sigla","titolo")) columns.addObject().put("name",field).put("dataType","STRING").put("nullable",false);
      db.sql("""
          insert into ouf_onboarding.file_profile
            (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample)
          values(:p,:a,1,'CSV',cast(:m as jsonb),cast(:columns as jsonb),'[]','object://sample/fixture','[]')
          """).param("p",profile).param("a",asset)
          .param("m",canonical(JSON.createObjectNode().put("rows",rows).put("delimiter",";"))).param("columns",canonical(columns)).update();
      var unit=files.unitView(asset,profile,tenant,"author","UNIT","table:0",null,null,null);
      open=vector.get("create").deepCopy();
      open.put("assetId",asset.toString()).put("commandKey",UUID.randomUUID().toString());
      ((ObjectNode)open.get("unitProfileRef")).put("profileId",profile.toString()).put("schemaHash",(String)unit.get("schemaHash"));
      var analysis=UUID.randomUUID();
      if (typed) open.put("readerProofsContract",RowCsvReaderProofs.V3).put("batchId",batch()).put("analysisId",analysis.toString())
          .put("expectedRevision",17);
      when(semantic.readerCatalog(eq(tenant),anyBoolean())).thenReturn(release);
      var opened=csv.open(user,open,"open");
      id=(String)opened.get("sourceId");
      scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),analysis);
      source=RowCsv.source(id,open.get("unitProfileRef"),"projection-1",";",bytes);
      when(semantic.terms(eq(tenant),any())).thenAnswer(call->vector.get("terms").deepCopy());
      doThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60)))
          .when(semantic).assessCsv(eq(tenant),any(),any());
    }

    String batch() { return vector.at("/rounds/0/proposal/batchId").asText(); }

    ObjectNode bound(ObjectNode body) {
      return typed?body.put("batchId",batch()).put("expectedRevision",17):body;
    }

    PrincipalContext worker(String capability) {
      return new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",Set.of(capability));
    }

    ObjectNode proposal() {
      ObjectNode command=vector.at("/rounds/0/proposal").deepCopy();
      command.put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString())
          .put("commandKey",UUID.randomUUID().toString());
      basis=command.withObject("/basis");
      basis.put("tenant",tenant).put("analysisId",scope.analysisId().toString()).set("source",source);
      if (typed) {
        var proofs=RowCsv.prove(id,open.get("unitProfileRef"),"projection-1",";",bytes,RowCsvReaderProofs.V3,
            new RowCsvReaderProofs.PartialRule(990,100));
        ((ObjectNode)basis.at("/evidence/0")).set("detail",source.at("/observed/fileHash"));
        basis.withArray("evidence").addObject().put("id",RowCsvReaderBinding.MARKER).put("kind","DECLARED")
            .put("ref",RowCsvReaderProofs.V3).put("detail",hash(proofs.transport()));
      }
      return bound(command);
    }

    void propose() { assertThat(csv.propose(()->user,scope,1,proposal())).containsEntry("state","VERIFYING"); }

    ObjectNode page(int version,int offset,int limit) {
      var body=JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString())
          .put("expectedVersion",version).put("profileHash",hash(source)).put("offset",offset).put("limit",limit);
      return csv.evidence(()->worker(RowFileReview.EVIDENCE),scope,version,bound(body),offset,limit);
    }

    List<ObjectNode> pages() {
      var out=new ArrayList<ObjectNode>();
      for (Integer next=0;next!=null;) {
        out.add(page(2,next,PAGE));
        next=out.getLast().get("nextOffset").isNull()?null:out.getLast().get("nextOffset").intValue();
      }
      return out;
    }

    ObjectNode callback() {
      ObjectNode body=vector.at("/rounds/0/callback").deepCopy();
      body.put("practiceRef",scope.practiceRef().toString()).put("analysisId",scope.analysisId().toString());
      ObjectNode model=basis.deepCopy();
      var result=(ObjectNode)body.at("/model/result");
      result.set("binding",RowModel.binding(model));
      model.set("result",result);
      body.set("model",model);
      return bound(body);
    }

    void attest() {
      assertThat(csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback()).state()).isEqualTo("PASS");
    }

    ObjectNode candidate;

    RowCsvExecution execution() {
      var transport=mock(RowControlGateway.class);
      var route=new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("test-onboarding",hash(source),RowCsvGrant.CONTENT,
          Instant.now().plusSeconds(3600)),hash(source));
      when(transport.rehearsalProfile(tenant,id)).thenReturn(route);
      when(transport.csvProfile(tenant,id)).thenReturn(route);
      when(grants.csvRead(eq(tenant),eq(id),anyString(),anyString())).thenAnswer(call->
          new AuthorizationPolicyRegistry.CurrentRead(worker("ouf.onboarding.configuration.read"),
              new it.comune.trieste.ouf.onboarding.authorization.RowAuthority.ReadProof("fixture",1,Instant.now().plusSeconds(7200))));
      var out=new RowCsvExecution(db,tx,Optional.of(transport),publications,compiler,
          new RuntimePublicationEnvelope(JSON,tenant,2097152),grants,semantic,storage);
      Map.of("reader","worker-i","udp","worker-u","tenant",tenant,"practice",csv,
          "readings",ReflectionTestUtils.getField(csv,"readings"))
          .forEach((name,value)->ReflectionTestUtils.setField(out,name,value));
      return out;
    }

    Map<String,Object> review;

    void approve() {
      ReflectionTestUtils.setField(csv,"execution",execution());
      assertThat(csv.decide(user,(UUID)review.get("challengeId"),scope.practiceRef(),"confirm",
          new Decision((String)review.get("configurationHash"),(int)review.get("version")),"test")).containsEntry("state","APPROVED");
    }

    void publish() {
      execution().resume();
      var row=db.sql("select phase,incident,candidate from ouf_onboarding.csv_execution where practice_id=:p")
          .param("p",scope.practiceRef()).query().singleRow();
      assertThat(row).containsEntry("incident",null).containsEntry("phase","PREFLIGHT");
      candidate=parse(((String)row.get("candidate")).getBytes(StandardCharsets.UTF_8));
    }

    /** The same approval compiled from the file alone. */
    ObjectNode compiledAgain() {
      var row=db.sql("""
          select c.model,c.manifest,rp.transport,r.term_configuration,d.decision_id,d.config_revision,d.target_hash,x.started_at,r.challenge_id,k.document
          from ouf_onboarding.csv_execution x join ouf_onboarding.csv_review r using(practice_id,challenge_id)
          join ouf_onboarding.csv_receipt c using(practice_id,revision)
          join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id
          join ouf_onboarding.csv_pin k on k.practice_id=x.practice_id
          left join ouf_onboarding.csv_reader_proofs rp on rp.practice_id=x.practice_id
          where x.practice_id=:p""").param("p",scope.practiceRef()).query().singleRow();
      java.util.function.Function<String,ObjectNode> doc=name->parse(((String)row.get(name)).getBytes(StandardCharsets.UTF_8));
      return RowCsvCompiler.compile(compiler,new RowCsvCompiler.Approval(scope.practiceRef(),(UUID)row.get("challenge_id"),
          (UUID)row.get("decision_id"),(String)row.get("target_hash"),((Number)row.get("config_revision")).intValue(),
          doc.apply("model"),doc.apply("manifest"),doc.apply("term_configuration"),doc.apply("document").get("generation").asText(),
          ref,((java.sql.Timestamp)row.get("started_at")).toInstant(),"test","1",
          doc.apply("document").at("/typedColumns/proofHash").textValue(),
          typed?RowCsvReaderProofs.PartialRule.of(doc.apply("transport")):null,false),bytes,false);
    }

    Map<String,Object> prepare() {
      ReflectionTestUtils.setField(csv,"execution",execution());
      var cmd=new Prepare(id,scope.practiceRef(),3,UUID.randomUUID().toString(),null,null,
          SourceUnitProfiles.Reference.parse(open.get("unitProfileRef")),
          new RowModelBinding(RowV2.CONTRACT,vector.at("/rounds/0/proposal/batchId").asText(),scope.analysisId().toString()));
      return review=csv.prepare(user,cmd,hash(JSON.valueToTree(cmd)));
    }

    /** The page as the complete file gives it, without any reuse. */
    JsonNode expected(int offset) {
      return RowCsv.page(basis,RowCsv.snapshot(basis,bytes),hash(source),offset,PAGE);
    }

    void same(List<ObjectNode> pages) {
      int offset=0;
      for (var page:pages) {
        assertThat(canonical(page)).isEqualTo(canonical(expected(offset)));
        offset+=PAGE;
      }
      assertThat(offset).isGreaterThanOrEqualTo(rows);
    }

    long reads() {
      return mockingDetails(store).getInvocations().stream()
          .filter(i->i.getMethod().getName().equals("get") && ref.equals(i.getArgument(0))).count();
    }
  }

  @BeforeEach void allowed() {
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any()))
        .thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
  }

  @Autowired RowCsvReadings readings;

  @AfterEach void restore() {
    ReflectionTestUtils.setField(csv,"execution",configured);
    ReflectionTestUtils.setField(csv,"readings",readings);
    ReflectionTestUtils.setField(csv,"readerProofs",false);
    for (var key:readings.keys(RowCsvReadings.Key.class)) readings.close(key);
  }

  interface Step { void run() throws Exception; }

  static int scans(Step step) throws Exception {
    try (var counted=mockStatic(RowCsv.class,CALLS_REAL_METHODS)) {
      step.run();
      return (int)mockingDetails(RowCsv.class).getInvocations().stream()
          .filter(i->i.getMethod().getName().equals("freeze") && i.getArguments().length==5).count();
    }
  }

  @ParameterizedTest @CsvSource({"1,false","4,false","16,false","1,true","4,true","16,true"})
  void readingsDoNotGrowWithTheRows(int count,boolean typed) throws Exception {
    ReflectionTestUtils.setField(csv,"readerProofs",typed);
    var practice=new Practice(count*PAGE,typed);
    long start=practice.reads();
    var counted=new TreeMap<String,List<Long>>();
    var pages=new ArrayList<ObjectNode>();
    var steps=new LinkedHashMap<String,Step>();
    steps.put("1 proposta",practice::propose);
    steps.put("2 pagine",()->pages.addAll(practice.pages()));
    steps.put("3 attestazione",practice::attest);
    steps.put("4 scheda",()->assertThat(practice.prepare()).containsEntry("state","IN_REVIEW"));
    steps.put("5 approvazione",practice::approve);
    steps.put("6 pacchetto",practice::publish);
    for (var step:steps.entrySet()) {
      long before=practice.reads();
      int scans=scans(step.getValue());
      counted.put(step.getKey(),List.of(practice.reads()-before,(long)scans));
    }
    System.out.println("LETTURE pagine="+count+" con tipi="+typed+" [depositi, scansioni] "+counted+" totale="+(practice.reads()-start));
    assertThat(pages).hasSize(count);
    practice.same(pages);
    assertThat(counted).isEqualTo(Map.of("1 proposta",List.of(1L,1L),"2 pagine",List.of(0L,0L),
        "3 attestazione",List.of(0L,0L),"4 scheda",List.of(1L,0L),"5 approvazione",List.of(1L,0L),"6 pacchetto",List.of(1L,0L)));
    assertThat(canonical(practice.candidate)).isEqualTo(canonical(practice.compiledAgain()));
    assertThat(practice.candidate.at("/asset/rowHashes")).hasSize(practice.rows);
    assertThat(readings.keys(RowCsvReadings.Key.class)).isEmpty();
  }

  private static int counts(Step step) throws Exception {
    try (var counted=mockStatic(RowCsv.class,CALLS_REAL_METHODS)) {
      step.run();
      return (int)mockingDetails(RowCsv.class).getInvocations().stream().filter(i->i.getMethod().getName().equals("count")).count();
    }
  }

  @ParameterizedTest @CsvSource({"false,true,0","true,true,1","false,false,1"})
  void theOpeningUsesTheCountsOfTheProfile(boolean restarted,boolean counting,int expected) throws Exception {
    for (var bean:List.of(csv,files)) ReflectionTestUtils.setField(bean,"readerProofs",counting);
    ReflectionTestUtils.setField(files,"rowModel",true);
    ReflectionTestUtils.setField(files,"rowV2",true);
    try {
      var asset=UUID.randomUUID();
      String tenant=asset.toString(),ref="object://staging/"+asset;
      var bytes="\uFEFFcodice;data;nota\n001;31/12/2025; \n;;\n-7;01/02/2026;\"a;\nb\"\n+5;x;è🙂;;\n".getBytes(StandardCharsets.UTF_8);
      when(store.get(ref)).thenReturn(bytes);
      db.sql("""
          insert into ouf_onboarding.managed_file_asset
            (asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,tenant_id)
          values (:a,:ref,:h,'text/csv',:n,'author','retention://fixture',:t)
          """).param("a",asset).param("ref",ref).param("h",new CanonicalHash(JSON).ofBytes(bytes)).param("n",bytes.length)
          .param("t",tenant).update();
      var requested=(UUID)files.requestMcpProfile(asset,"key",null).get("job_id");
      var job=files.claimProfile("worker",Duration.ofMinutes(2),Instant.now()).orElseThrow();
      assertThat(job.get("job_id")).isEqualTo(requested);
      files.completeProfile(requested,"worker",((Number)job.get("generation")).longValue(),bytes,"object://sample/fixture");
      var profile=db.sql("select profile_id from ouf_onboarding.file_profile where asset_id=:a").param("a",asset).query(UUID.class).single();
      assertThat(readings.keys(RowCsvTally.Key.class)).hasSize(counting?1:0);
      if (restarted) use(replica(1<<20));
      ReflectionTestUtils.setField(csv,"readerProofs",true);
      var user=new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,"mcp",
          "acr","issuer","audience",Set.of(PREPARE,READ,RowModelService.REVIEW,"ouf.managed-source.onboarding.create"));
      var published=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json"))).get("pin");
      when(semantic.readerCatalog(eq(tenant),anyBoolean()))
          .thenReturn(new RowSemantic.Release(published.get("catalog"),published.get("generation")));
      var unit=files.unitView(asset,profile,tenant,"author","UNIT","table:0",null,null,null);
      var open=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("assetId",asset.toString())
          .put("commandKey",UUID.randomUUID().toString()).put("readerProofsContract",RowCsvReaderProofs.V3)
          .put("batchId","a".repeat(64)).put("analysisId",UUID.randomUUID().toString()).put("expectedRevision",1);
      open.putObject("unitProfileRef").put("profileId",profile.toString()).put("profileVersion",1).put("unitRef","table:0")
          .put("schemaHash",(String)unit.get("schemaHash"));
      var opened=new HashMap<String,Object>();
      assertThat(counts(()->opened.putAll(csv.open(user,open,"open")))).isEqualTo(expected);
      verify(store).get(ref);
      var saved=db.sql("""
          select p.source_document,r.full_document,r.transport from ouf_onboarding.csv_practice p
          join ouf_onboarding.csv_reader_proofs r using(practice_id) where practice_id=:p
          """).param("p",opened.get("onboardingVersionId")).query().singleRow();
      var alone=RowCsv.prove((String)opened.get("sourceId"),open.get("unitProfileRef"),"projection-1",";",bytes,
          RowCsvReaderProofs.V3,new RowCsvReaderProofs.PartialRule(990,100));
      assertThat(saved).containsEntry("source_document",canonical(alone.source()))
          .containsEntry("full_document",canonical(alone.full())).containsEntry("transport",canonical(alone.transport()));
      assertThat(alone.source()).isEqualTo(RowCsv.source((String)opened.get("sourceId"),open.get("unitProfileRef"),"projection-1",";",bytes));
      assertThat(alone.source().at("/observed/rowCount").intValue()).isEqualTo(3);
    } finally {
      ReflectionTestUtils.setField(files,"readerProofs",false);
      ReflectionTestUtils.setField(files,"rowV2",true);
    }
  }

  @Test void withoutAnyReuseThePackageIsTheSame() throws Exception {
    use(replica(0));
    var practice=new Practice(2*PAGE);
    practice.propose();
    practice.same(practice.pages());
    assertThat(scans(practice::attest)).isOne();
    assertThat(scans(practice::prepare)).isOne();
    assertThat(scans(practice::approve)).isOne();
    assertThat(scans(practice::publish)).isOne();
    assertThat(canonical(practice.candidate)).isEqualTo(canonical(practice.compiledAgain()));
  }

  @Test void aFileThatChangedAfterTheApprovalIsNeverPublished() throws Exception {
    var practice=new Practice(2*PAGE);
    practice.propose();
    practice.pages();
    practice.attest();
    practice.prepare();
    practice.approve();
    assertThat(readings.keys(RowCsvChecked.Key.class)).hasSize(1);
    practice.bytes[practice.bytes.length-2]^=1;
    assertThatThrownBy(practice::publish).isInstanceOf(AssertionError.class);
    assertThat(db.sql("select incident from ouf_onboarding.csv_execution where practice_id=:p and candidate is null")
        .param("p",practice.scope.practiceRef()).query(String.class).single()).isEqualTo("INVALID");
  }

  @Test void aRejectedCardReleasesTheDigests() throws Exception {
    var practice=new Practice(2*PAGE);
    practice.propose();
    practice.pages();
    practice.attest();
    practice.prepare();
    assertThat(readings.keys(RowCsvChecked.Key.class)).hasSize(1);
    csv.decide(practice.user,(UUID)practice.review.get("challengeId"),practice.scope.practiceRef(),"reject",
        new Decision((String)practice.review.get("configurationHash"),(int)practice.review.get("version")),"test");
    assertThat(readings.keys(RowCsvReadings.Key.class)).isEmpty();
  }

  private RowCsvReadings replica(long bytes) {
    return new RowCsvReadings(bytes,Duration.ofMinutes(5),Duration.ofMinutes(30),Duration.ofSeconds(30),System::nanoTime);
  }

  private void use(RowCsvReadings store) { ReflectionTestUtils.setField(csv,"readings",store); }

  private List<RowCsvReading.Key> held() {
    return ((RowCsvReadings)ReflectionTestUtils.getField(csv,"readings")).keys(RowCsvReading.Key.class);
  }

  @Test void twoVerificationsAtOnceNeverMixTheirPages() throws Exception {
    var both=List.of(new Practice(5*PAGE),new Practice(9*PAGE+3));
    for (var practice:both) practice.propose();
    use(replica(1<<20)); // Nothing left from the proposals: both start from the file.
    var before=both.stream().map(Practice::reads).toList();
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var results=new ArrayList<Map.Entry<Practice,Future<List<ObjectNode>>>>();
      for (int i=0;i<3;i++) for (var practice:both) results.add(Map.entry(practice,pool.submit(practice::pages)));
      for (var result:results) result.getKey().same(result.getValue().get());
    }
    for (int i=0;i<both.size();i++) assertThat(both.get(i).reads()-before.get(i)).isOne();
    assertThat(held()).hasSize(2);
    both.getFirst().attest();
    assertThat(held()).extracting(RowCsvReading.Key::practice).containsExactly(both.getLast().scope.practiceRef());
    both.getLast().attest();
    assertThat(held()).isEmpty();
  }

  @Test void aRestartOrAnotherReplicaBetweenTwoPagesReadsTheFileAgain() throws Exception {
    var practice=new Practice(4*PAGE);
    practice.propose();
    long before=practice.reads();
    for (int i=0;i<4;i++) {
      if (i==1 || i==3) use(replica(1<<20));
      assertThat(canonical(practice.page(2,i*PAGE,PAGE))).isEqualTo(canonical(practice.expected(i*PAGE)));
    }
    assertThat(practice.reads()-before).isEqualTo(2);
    practice.attest();
  }

  @Test void withoutMemoryEveryPageIsReadAndStillRight() throws Exception {
    for (long limit:List.of(0L,2048L)) {
      use(replica(limit));
      var practice=new Practice(4*PAGE);
      practice.propose();
      long before=practice.reads();
      practice.same(practice.pages());
      assertThat(practice.reads()-before).isEqualTo(4);
      assertThat(held()).isEmpty();
      practice.attest();
    }
  }

  @Test void aFileThatChangedIsRefusedWhenItIsReadAgain() throws Exception {
    var practice=new Practice(2*PAGE);
    practice.propose();
    practice.page(2,0,PAGE);
    practice.bytes[practice.bytes.length-2]^=1;
    use(replica(1<<20));
    assertThatThrownBy(()->practice.page(2,PAGE,PAGE)).hasMessage("CSV_HASH");
    assertThat(held()).isEmpty();
  }

  @Test void aRevocationBetweenTwoPagesDeniesThemAndReleasesTheValues() throws Exception {
    var practice=new Practice(3*PAGE);
    practice.propose();
    practice.page(2,0,PAGE);
    long before=practice.reads();
    // Another practice is not touched by the revocation of the first one.
    var other=new Practice(PAGE);
    other.propose();
    csv.releaseReadings();
    assertThat(held()).hasSize(2);
    doThrow(new SecurityException()).when(archive).tableMandate(eq(practice.tenant),anyString(),anyString(),anyString(),any(),any(),anyBoolean());
    assertThatThrownBy(()->practice.page(2,PAGE,PAGE)).isInstanceOf(SecurityException.class);
    csv.releaseReadings();
    assertThat(held()).extracting(RowCsvReading.Key::practice).containsExactly(other.scope.practiceRef());
    assertThat(practice.reads()).isEqualTo(before);
  }

  @Test void theDisabledSourceAndTheServicePermissionStopEveryPage() throws Exception {
    var practice=new Practice(2*PAGE);
    practice.propose();
    practice.page(2,0,PAGE);
    doThrow(new SecurityException()).when(grants).requireCsv(any(),eq(practice.id),anyString());
    assertThatThrownBy(()->practice.page(2,PAGE,PAGE)).isInstanceOf(SecurityException.class);
    doNothing().when(grants).requireCsv(any(),eq(practice.id),anyString());
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",practice.id).update();
    assertThatThrownBy(()->practice.page(2,PAGE,PAGE)).isInstanceOf(DomainFailure.class);
    csv.releaseReadings();
    assertThat(held()).isEmpty();
  }

  @Test void aNewRevisionBetweenTwoPagesNeverReceivesTheOldValues() throws Exception {
    var practice=new Practice(3*PAGE);
    practice.propose();
    practice.page(2,0,PAGE);
    var old=held();
    var next=new RowSemantic.Release(practice.release.catalog(),JSON.getNodeFactory().textNode("next"));
    when(semantic.catalog(practice.tenant)).thenReturn(next);
    assertThatThrownBy(()->practice.page(2,PAGE,PAGE)).isInstanceOf(DomainFailure.class);
    csv.invalidate(practice.worker(RowModelService.INVALIDATE),next);
    assertThat(held()).isEmpty();
    // The second revision leaves out a column.
    var command=practice.proposal().put("expectedVersion",3);
    practice.basis.put("revision",2);
    var leaf=(ObjectNode)practice.basis.at("/plan/leaves/1");
    leaf.put("action","EXCLUDE").put("verdict","ABSTAIN").remove(List.of("target","reader"));
    assertThat(csv.propose(()->practice.user,practice.scope,3,command)).containsEntry("state","VERIFYING");
    assertThat(held()).hasSize(1).doesNotContainAnyElementsOf(old);
    assertThatThrownBy(()->practice.page(2,PAGE,PAGE)).isInstanceOf(DomainFailure.class);
    var page=practice.page(4,0,PAGE);
    assertThat(page.get("columns").has("titolo")).isFalse();
    assertThat(canonical(page)).isEqualTo(canonical(practice.expected(0)));
  }
}
