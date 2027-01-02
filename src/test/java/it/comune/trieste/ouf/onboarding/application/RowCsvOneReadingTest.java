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
class RowCsvOneReadingTest extends RowCsvPracticeFixture {
  @Autowired RowCsvReadings readings;

  @AfterEach void restore() {
    ReflectionTestUtils.setField(csv,"execution",configured);
    ReflectionTestUtils.setField(csv,"readings",readings);
    ReflectionTestUtils.setField(csv,"readerProofs",false);
    for (var key:readings.keys(RowCsvReadings.Key.class)) readings.close(key);
  }

  interface Step { void run() throws Exception; }

  @Test void typedApprovalKeepsTheCatalogDenialUntilRecovery() throws Exception {
    ReflectionTestUtils.setField(csv,"readerProofs",true);
    var p=new Practice(PAGE,true);
    p.propose();
    p.pages();
    p.attest();
    assertThat(p.prepare()).containsEntry("state","IN_REVIEW");
    p.approve();
    doThrow(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",java.time.Duration.ZERO,null,null,null,403))
        .doReturn(p.release).when(semantic).readerCatalog(p.tenant,true);
    p.execution().resume();
    assertThat(db.sql("""
        update ouf_onboarding.csv_execution set next_at=clock_timestamp()
        where practice_id=:p and phase='APPROVED' and waiting_reason='ACCESS' and incident is null
        """).param("p",p.scope.practiceRef()).update()).isOne();
    p.publish();
  }

  static int scans(Step step) throws Exception {
    try (var counted=mockStatic(RowCsv.class,CALLS_REAL_METHODS)) {
      step.run();
      return (int)mockingDetails(RowCsv.class).getInvocations().stream()
          .filter(i->i.getMethod().getName().equals("freeze") && i.getArguments().length==6).count();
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
      // The database is shared, and one job runs at a time: those that other tests left are not of this one.
      db.sql("update ouf_onboarding.file_profile_job set state='CANCELLED',completed_at=clock_timestamp() where job_id<>:j and state in ('READY','RUNNING','RETRY_WAIT')")
          .param("j",requested).update();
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
      ChatUnitFixture.confirmCsv(files,asset,profile,tenant,"author");
      var unit=ChatUnitFixture.reference(files,asset,profile,tenant,"author","table:0");
      var open=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("assetId",asset.toString())
          .put("commandKey",UUID.randomUUID().toString()).put("readerProofsContract",RowCsvReaderProofs.V3)
          .put("batchId","a".repeat(64)).put("analysisId",UUID.randomUUID().toString()).put("expectedRevision",1);
      open.putObject("unitProfileRef").put("profileId",profile.toString()).put("profileVersion",1).put("unitRef","table:0")
          .put("schemaHash",unit.schemaHash());
      var opened=new HashMap<String,Object>();
      assertThat(counts(()->opened.putAll(csv.open(user,open,"open")))).isEqualTo(expected);
      verify(store).get(ref);
      var saved=db.sql("""
          select p.source_document,r.full_document,r.transport from ouf_onboarding.csv_practice p
          join ouf_onboarding.csv_reader_proofs r using(practice_id) where practice_id=:p
          """).param("p",opened.get("onboardingVersionId")).query().singleRow();
      var retained=JSON.valueToTree(files.retainedUnit(files.fileProfile(asset,profile),unit).asMap());
      var alone=RowCsv.prove((String)opened.get("sourceId"),retained,"projection-1",";",bytes,
          RowCsvReaderProofs.V3,new RowCsvReaderProofs.PartialRule(950,20));
      assertThat(saved).containsEntry("source_document",canonical(alone.source()))
          .containsEntry("full_document",canonical(alone.full())).containsEntry("transport",canonical(alone.transport()));
      assertThat(alone.source()).isEqualTo(RowCsv.source((String)opened.get("sourceId"),retained,"projection-1",";",bytes));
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
        .param("p",practice.scope.practiceRef()).query(String.class).single()).isEqualTo("CONTENT_CHANGED");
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
    assertThat(csv.propose(()->practice.user,practice.scope,3,ChatUnitFixture.proposal(command))).containsEntry("state","VERIFYING");
    assertThat(held()).hasSize(1).doesNotContainAnyElementsOf(old);
    assertThatThrownBy(()->practice.page(2,PAGE,PAGE)).isInstanceOf(DomainFailure.class);
    var page=practice.page(4,0,PAGE);
    assertThat(page.get("columns").has("titolo")).isFalse();
    assertThat(canonical(page)).isEqualTo(canonical(practice.expected(0)));
  }

  @Autowired ManagedFileProfiler profiler;

  @Test void oneRowTooManyIsRefusedAtOnceWithItsReason() throws Exception {
    String reason="Il file CSV ha 10.001 righe, ma questa installazione ne accetta al massimo 10.000. "
        +"Dividilo in file più piccoli e caricali uno alla volta, oppure chiedi all'amministratore di aumentare il limite.";
    // Already when it arrives.
    var inspector=new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment());
    var format=inspector.requireFormat("text/csv");
    inspector.verify(format,small(10_000));
    assertThatThrownBy(()->inspector.verify(format,small(10_001))).isInstanceOfSatisfying(DomainFailure.class,e->{
      assertThat(e.code()).isEqualTo("ONB_FILE_LIMIT_EXCEEDED");
      assertThat(e.properties()).containsEntry("limit","csv.counts");
      assertThat(e).hasMessage(reason);
    });
    // Line ends inside a cell and empty lines are not rows.
    inspector.verify(format,("a,b\n"+"\"x\ny\",1\n".repeat(9_000)+"\n".repeat(3_000)).getBytes(StandardCharsets.UTF_8));
    assertThat(profiler.csvV2(small(10_000)).metadata()).containsEntry("rows",10_000);
    var refused=catchThrowableOfType(()->profiler.csvV2(small(10_001)),IllegalArgumentException.class);
    assertThat(refused).hasMessage(reason);
    // The job of the profile ends here, and its reason reaches the person.
    assertThat(ManagedProfileFailurePolicy.classify(refused,Duration.ofSeconds(1)))
        .isEqualTo(new ManagedProfileFailurePolicy.Decision(false,reason,Duration.ZERO));
    // The same for a file whose profile was accepted under a higher limit.
    long before=practices();
    assertThatThrownBy(()->new Practice(10_001)).isInstanceOfSatisfying(DomainFailure.class,e->{
      assertThat(e.code()).isEqualTo("ONB_FILE_LIMIT_EXCEEDED");
      assertThat(e).hasMessageContaining(reason);
    });
    assertThat(practices()).isEqualTo(before);
  }

  private long practices() { return db.sql("select count(*) from ouf_onboarding.csv_practice").query(Long.class).single(); }

  @Test void otherLimitsLeaveAnOpenPracticeAsItIs() throws Exception {
    var practice=new Practice(3*PAGE);
    var stored=db.sql("select policy_hash from ouf_onboarding.csv_practice where practice_id=:p")
        .param("p",practice.scope.practiceRef()).query(String.class).single();
    // The digest of the versions with their limits in the code.
    assertThat(stored).isEqualTo(hash(JSON.valueToTree(List.of("projection-1","1","test","2020-01-01T00:00:00Z",
        RowV2.CONTRACTS,RowV2.CONTRACTS,10485760,10000,2000000,512,2097152))));
    var limits=ReflectionTestUtils.getField(csv,"limits");
    try {
      ReflectionTestUtils.setField(csv,"limits",new CsvLimits(CsvLimits.ROWS,CsvLimits.BYTES,CsvLimits.CELLS));
      assertThat(ReflectionTestUtils.<String>invokeMethod(csv,"policyDigest")).isEqualTo(stored);
      practice.propose();
      practice.same(practice.pages());
      practice.attest();
      assertThat(practice.prepare()).containsEntry("state","IN_REVIEW");
      practice.approve();
      practice.publish();
      assertThat(canonical(practice.candidate)).isEqualTo(canonical(practice.compiledAgain()));
    } finally {
      ReflectionTestUtils.setField(csv,"limits",limits);
      ReflectionTestUtils.setField(csv,"execution",configured);
    }
  }
}
