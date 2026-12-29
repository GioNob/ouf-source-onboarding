package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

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

/** A practice on a CSV file, from the opening to its candidate. The other modules are mocks. */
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
abstract class RowCsvPracticeFixture {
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
  // Its background refresh would call the registry while a test is stubbing it.
  @MockitoBean it.comune.trieste.ouf.onboarding.authorization.AuthorizationRuntimeSynchronizer synchronizer;

  static byte[] small(int rows) {
    var text=new StringBuilder("sigla;titolo\n");
    for (int i=0;i<rows;i++) text.append('M').append(i).append(';').append(i%5==3?"":i%5==4?"\"Luce; è\n🙂\"":"Ombra "+i%3).append('\n');
    return text.toString().getBytes(StandardCharsets.UTF_8);
  }

  /** Who owns the practices. Another file of the same list needs the same owner. */
  String tenant() { return UUID.randomUUID().toString(); }

  /** What the person chose before the opening. */
  void opening(ObjectNode open) {}

  /** One practice with its own file and tenant. */
  final class Practice {
    final UUID asset=UUID.randomUUID(),profile=UUID.randomUUID();
    final String tenant=tenant(),ref="object://managed-files/"+asset;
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
    final List<String> header;

    Practice(int rows) throws Exception { this(rows,false); }

    Practice(int rows,boolean typed) throws Exception { this(rows,typed,List.of("sigla","titolo"),small(rows)); }

    Practice(int rows,boolean typed,List<String> header,byte[] bytes) throws Exception {
      this.rows=rows;
      this.typed=typed;
      this.header=header;
      this.bytes=bytes;
      String digest=new CanonicalHash(JSON).ofBytes(bytes);
      when(store.get(ref)).thenAnswer(call->bytes.clone());
      when(semantic.catalog(tenant)).thenReturn(release);
      db.sql("""
          insert into ouf_onboarding.managed_file_asset
            (asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,tenant_id,status)
          values (:a,:ref,:h,'text/csv',:n,'author','retention://fixture',:t,'PROFILED')
          """).param("a",asset).param("ref",ref).param("h",digest).param("n",bytes.length).param("t",tenant).update();
      var columns=JSON.createArrayNode();
      for (String field:header) columns.addObject().put("name",field).put("dataType","STRING").put("nullable",false);
      db.sql("""
          insert into ouf_onboarding.file_profile
            (profile_id,asset_id,version,format,metadata,inferred_schema,candidate_keys,sample_ref,redacted_sample)
          values(:p,:a,1,'CSV',cast(:m as jsonb),cast(:columns as jsonb),'[]','object://sample/fixture','[]')
          """).param("p",profile).param("a",asset)
          .param("m",canonical(JSON.createObjectNode().put("rows",rows).put("delimiter",";"))).param("columns",canonical(columns)).update();
      ChatUnitFixture.confirmCsv(files,asset,profile,tenant,"author");
      var unit=ChatUnitFixture.reference(files,asset,profile,tenant,"author","table:0");
      open=vector.get("create").deepCopy();
      open.put("assetId",asset.toString()).put("commandKey",UUID.randomUUID().toString());
      ((ObjectNode)open.get("unitProfileRef")).put("profileId",profile.toString()).put("schemaHash",unit.schemaHash());
      var analysis=UUID.randomUUID();
      if (typed) open.put("readerProofsContract",RowCsvReaderProofs.V3).put("batchId",batch()).put("analysisId",analysis.toString())
          .put("expectedRevision",17);
      when(semantic.readerCatalog(eq(tenant),anyBoolean())).thenReturn(release);
      opening(open);
      var opened=csv.open(user,open,"open");
      id=(String)opened.get("sourceId");
      scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),analysis);
      source=RowCsv.source(id,JSON.valueToTree(files.retainedUnit(files.fileProfile(asset,profile),unit).asMap()),"projection-1",";",bytes);
      when(semantic.terms(eq(tenant),any())).thenAnswer(call->{
        // Like the registry: only the terms that were asked for, in the same order.
        var terms=terms();
        var known=RowModel.index(terms.get("terms"),"semanticId");
        var asked=terms.putArray("terms");
        for (var id:call.getArgument(1,ObjectNode.class).get("terms")) asked.add(known.get(id.asText()));
        return terms;
      });
      doThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofSeconds(60)))
          .when(semantic).assessCsv(eq(tenant),any(),any());
    }

    /** Every column after the first one is another plain property of the same record. */
    private ObjectNode terms() {
      ObjectNode terms=vector.get("terms").deepCopy();
      var sorted=new TreeMap<>(RowModel.index(terms.get("terms"),"semanticId"));
      for (var field:header.subList(2,header.size())) sorted.put("urn:fixture:prisma:"+field,
          ((ObjectNode)terms.at("/terms/2").deepCopy()).put("semanticId","urn:fixture:prisma:"+field)
              .put("revisionId",UUID.nameUUIDFromBytes(field.getBytes(StandardCharsets.UTF_8)).toString()));
      terms.putArray("terms").addAll(sorted.values());
      return terms;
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
      for (var field:header.subList(2,header.size())) {
        ObjectNode leaf=basis.at("/plan/leaves/1").deepCopy();
        leaf.put("field",field).withObject("/target").put("propertyIri","urn:fixture:prisma:"+field);
        basis.withObject("/plan").withArray("leaves").add(leaf);
      }
      basis.put("tenant",tenant).put("analysisId",scope.analysisId().toString()).set("source",source);
      RowCsvAccessTest.restrict(basis);
      ((ObjectNode)basis.at("/evidence/0")).set("detail",source.at("/observed/fileHash"));
      if (typed) {
        var proofs=RowCsv.prove(id,source.get("unitProfileRef"),"projection-1",";",bytes,RowCsvReaderProofs.V3,
            new RowCsvReaderProofs.PartialRule(950,20));
        basis.withArray("evidence").addObject().put("id",RowCsvReaderBinding.MARKER).put("kind","DECLARED")
            .put("ref",RowCsvReaderProofs.V3).put("detail",hash(proofs.transport()));
      }
      return bound(command);
    }

    void propose() { assertThat(csv.propose(()->user,scope,1,ChatUnitFixture.proposal(proposal()))).containsEntry("state","VERIFYING"); }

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
      ((ObjectNode)result.at("/rules/0")).set("fields",model.at("/source/projection/header"));
      result.set("binding",RowModel.binding(model));
      model.set("result",result);
      body.set("model",model);
      return bound(body);
    }

    void attest() {
      assertThat(csv.attest(()->worker(RowModelService.ATTEST),scope,2,callback()).state()).isEqualTo("PASS");
    }

    ObjectNode candidate;

    final RowControlGateway transport=mock(RowControlGateway.class);

    RowCsvExecution execution() {
      var route=new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("test-onboarding",hash(source),RowCsvGrant.CONTENT,
          Instant.now().plusSeconds(3600)),hash(source));
      when(transport.rehearsalProfile(tenant,id)).thenReturn(route);
      when(transport.csvProfile(tenant,id)).thenReturn(route);
      when(grants.csvRoleRead(eq(tenant),eq(id),anyString(),any(MappingReader.class),any(UUID.class))).thenAnswer(call->
          grants.csvRoleRead(tenant,id,call.getArgument(2),call.getArgument(3)));
      when(grants.csvRoleRead(eq(tenant),eq(id),anyString(),any(MappingReader.class))).thenAnswer(call->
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
      candidate=parseFile((String)row.get("candidate"));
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
          typed?RowCsvReaderProofs.PartialRule.of(doc.apply("transport")):null,false,RowCsvChoices.NONE,null),bytes,false);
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
      return RowCsv.page(basis,RowCsvFiles.columns(basis,bytes),hash(source),offset,PAGE);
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
}
