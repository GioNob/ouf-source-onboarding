package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.http.HttpStatus;

class StagedFileCleanupTest extends RowCsvPracticeFixture {
  private static final Duration DAY=Duration.ofHours(24);

  /** An approved practice with its lot, in the given point of the run. */
  private Practice run(String phase,String incident) throws Exception {
    var p=new Practice(5);
    p.propose();
    p.pages();
    p.attest();
    p.prepare();
    p.approve();
    settle(p,phase,incident,true);
    return p;
  }

  private void settle(Practice p,String phase,String incident,boolean lot) {
    var id=JSON.createObjectNode().put("ingestionRunId",UUID.randomUUID().toString());
    var pair=JSON.createObjectNode();
    pair.putObject("command").set("lot",id);
    pair.putObject("grant").set("lot",id);
    boolean visible="VISIBLE".equals(phase);
    tx.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update(); // Neither the outcome nor the grant is needed here.
      db.sql("""
          update ouf_onboarding.csv_execution set phase=:phase,incident=:incident,pair=:pair,request_body=:body,
            receipt_id=case when :visible then gen_random_uuid() end,visible_head=case when :visible then '{}' end
          where practice_id=:p
          """).param("phase",phase).param("incident",incident,java.sql.Types.VARCHAR)
          .param("pair",lot?pair.toString():null,java.sql.Types.VARCHAR)
          .param("body",lot?JSON.createObjectNode().set("lot",id).toString():null,java.sql.Types.VARCHAR)
          .param("visible",visible).param("p",p.scope.practiceRef()).update();
    });
  }

  private StagedFileCleanup worker(Practice p) { return new StagedFileCleanup(db,tx,channel,store,p.tenant,DAY); }

  /** What UDP answers when it has one part with these bytes. */
  private ObjectNode safe(Practice p,ObjectNode question) {
    var out=question.deepCopy().put("state","SAFE");
    out.putArray("originals").addObject().put("part",1).put("contentHash",new CanonicalHash(JSON).ofBytes(p.bytes))
        .put("bytes",p.bytes.length);
    return out;
  }

  private void answers(Practice p,Consumer<ObjectNode> change) {
    doAnswer(call->{
      ObjectNode question=call.getArgument(5);
      assertThat(question.size()).isEqualTo(3);
      assertThat(question.get("contract").textValue()).isEqualTo("ouf.original-custody.v1");
      assertThat(question.get("ingestionRunId").textValue()).isEqualTo(db.sql(
          "select ingestion_run_id::text from ouf_onboarding.csv_execution where practice_id=:p")
          .param("p",p.scope.practiceRef()).query(String.class).single());
      var out=safe(p,question);
      change.accept(out);
      return out;
    }).when(channel).csvCall(eq(p.tenant),eq(p.id),eq("ONBOARDING"),eq("UDP"),eq("CUSTODY"),any(),any());
  }

  private void fails(Practice p,RuntimeException failure) {
    doThrow(failure).when(channel).csvCall(eq(p.tenant),any(),any(),any(),any(),any(),any());
  }

  private Map<String,Object> row(Practice p) {
    return db.sql("select * from ouf_onboarding.csv_staging_cleanup where practice_id=:p").param("p",p.scope.practiceRef())
        .query().singleRow();
  }

  private void state(Practice p,String state,String reason) {
    assertThat(row(p)).containsEntry("state",state).containsEntry("waiting_reason",reason)
        .containsEntry("fence",null).containsEntry("lease_until",null);
  }

  /** Every wait is over, the safety time included. */
  private void later(Practice p) {
    db.sql("""
        update ouf_onboarding.csv_staging_cleanup set next_at=clock_timestamp()-interval '1 second',
          delete_after=case when delete_after is not null then clock_timestamp()-interval '1 second' end,
          lease_until=case when lease_until is not null then clock_timestamp()-interval '1 second' end where practice_id=:p
        """).param("p",p.scope.practiceRef()).update();
  }

  private void kept(Practice p) { verify(store,never()).delete(p.ref); }

  private Practice confirmed() throws Exception {
    var p=run("VISIBLE",null);
    answers(p,x->{});
    worker(p).enroll();
    assertThat(worker(p).step()).isTrue();
    state(p,"CONFIRMED",null);
    return p;
  }

  @Test void deletesOnlyAfterTheProofAndTheSafetyTimeAndAsksAgainBeforeDeleting() throws Exception {
    var p=run("VISIBLE",null);
    answers(p,x->{});
    var worker=worker(p);
    worker.enroll();
    worker.enroll();
    assertThat(worker.step()).isTrue();
    state(p,"CONFIRMED",null);
    assertThat(db.sql("""
        select delete_after between clock_timestamp()+interval '23 hours 59 minutes' and clock_timestamp()+interval '24 hours'
          and next_at>=delete_after-interval '1 second' from ouf_onboarding.csv_staging_cleanup where practice_id=:p
        """).param("p",p.scope.practiceRef()).query(Boolean.class).single()).isTrue();
    assertThat(worker.step()).isFalse();
    kept(p);
    later(p);
    assertThat(worker.step()).isTrue();
    state(p,"DELETED",null);
    var order=inOrder(channel,store);
    order.verify(channel,times(2)).csvCall(any(),any(),any(),any(),any(),any(),any());
    order.verify(store).delete(p.ref);
    later(p.scope.practiceRef());
    worker.enroll();
    assertThat(worker.step()).isFalse();
  }

  // A deleted row refuses any change.
  private void later(UUID practice) {
    assertThatThrownBy(()->db.sql("update ouf_onboarding.csv_staging_cleanup set next_at=now() where practice_id=:p")
        .param("p",practice).update()).hasMessageContaining("CSV_STAGING_CLEANUP_IMMUTABLE");
    assertThatThrownBy(()->db.sql("delete from ouf_onboarding.csv_staging_cleanup where practice_id=:p")
        .param("p",practice).update()).hasMessageContaining("CSV_STAGING_CLEANUP_IMMUTABLE");
  }

  static List<Arguments> unusable() {
    Consumer<ObjectNode> pending=x->x.put("state","PENDING").putArray("originals");
    return List.of(
        Arguments.of("PENDING",pending),
        Arguments.of("MISMATCH",(Consumer<ObjectNode>)x->part(x).put("contentHash","sha256:"+"0".repeat(64))),
        Arguments.of("MISMATCH",(Consumer<ObjectNode>)x->part(x).put("bytes",part(x).get("bytes").intValue()+1)),
        Arguments.of("MISMATCH",(Consumer<ObjectNode>)x->part(x).put("part",2)),
        Arguments.of("MISMATCH",(Consumer<ObjectNode>)x->x.withArray("originals").add(part(x).deepCopy().put("part",2))),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->x.putArray("originals")),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->x.put("state","safe")),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->x.remove("state")),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->x.put("sourceId","another")),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->x.put("ingestionRunId",UUID.randomUUID().toString())),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->x.put("contract","ouf.original-custody.v2")),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->x.put("more",1)),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->part(x).put("bytes",part(x).get("bytes").asText())),
        Arguments.of("SERVICE",(Consumer<ObjectNode>)x->part(x).remove("contentHash")));
  }

  private static ObjectNode part(ObjectNode answer) { return (ObjectNode)answer.at("/originals/0"); }

  @ParameterizedTest @MethodSource("unusable")
  void anAnswerThatDoesNotProveTheSameFileIsAWait(String reason,Consumer<ObjectNode> change) throws Exception {
    var p=run("VISIBLE",null);
    answers(p,change);
    var worker=worker(p);
    worker.enroll();
    worker.step();
    state(p,"WAITING",reason);
    // Also when it was good at the beginning: the safety time starts again.
    answers(p,x->{});
    later(p);
    worker.step();
    state(p,"CONFIRMED",null);
    answers(p,change);
    later(p);
    worker.step();
    boolean answered=!"SERVICE".equals(reason);
    state(p,answered?"WAITING":"CONFIRMED",reason);
    kept(p);
    answers(p,x->{});
    for(int n=0;n<2;n++) {
      due(p);
      worker.step();
    }
    state(p,"DELETED",null);
  }

  static List<Arguments> outages() {
    return List.of(Arguments.of("ACCESS",new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null)),
        Arguments.of("ACCESS",new SecurityException()),
        Arguments.of("SERVICE",new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofHours(2))),
        Arguments.of("SERVICE",new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null)),
        Arguments.of("CONFIGURATION",new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null)),
        Arguments.of("CONFIGURATION",new IllegalArgumentException("ROW_ROUTE")),
        Arguments.of("CONFIGURATION",new NullPointerException()));
  }

  @ParameterizedTest @MethodSource("outages")
  void noFailureClosesOrDeletes(String reason,RuntimeException failure) throws Exception {
    var p=run("VISIBLE",null);
    fails(p,failure);
    var worker=worker(p);
    worker.enroll();
    for(int n=1;n<=3;n++) {
      assertThat(worker.step()).isFalse();
      state(p,"WAITING",reason);
      assertThat(row(p)).containsEntry("failures",n);
      later(p);
    }
    kept(p);
    answers(p,x->{});
    for(int n=0;n<2;n++) {
      assertThat(worker.step()).isTrue();
      due(p);
    }
    state(p,"DELETED",null);
  }

  private void due(Practice p) { if(!"DELETED".equals(row(p).get("state"))) later(p); }

  @Test void aRequestedDelayIsRespected() throws Exception {
    var p=run("VISIBLE",null);
    fails(p,new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofHours(2)));
    worker(p).enroll();
    worker(p).step();
    assertThat(db.sql("""
        select next_at>clock_timestamp()+interval '119 minutes' from ouf_onboarding.csv_staging_cleanup where practice_id=:p
        """).param("p",p.scope.practiceRef()).query(Boolean.class).single()).isTrue();
  }

  @Test void aFailedDeletionIsRepeatedAndNeverGoesBack() throws Exception {
    var p=confirmed();
    later(p);
    doThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_STAGING_DELETE_FAILED","x")).when(store).delete(p.ref);
    assertThat(worker(p).step()).isFalse();
    state(p,"DELETING","SERVICE");
    // UDP does not answer now: the bytes are left alone until it does.
    answers(p,x->x.put("state","PENDING").putArray("originals"));
    later(p);
    worker(p).step();
    state(p,"DELETING","PENDING");
    verify(store,times(1)).delete(p.ref);
    answers(p,x->{});
    doNothing().when(store).delete(p.ref);
    later(p);
    assertThat(worker(p).step()).isTrue();
    state(p,"DELETED",null);
    verify(store,times(2)).delete(p.ref);
  }

  /** The process stops after the bytes are gone and before this is recorded, or right before they go. */
  @ParameterizedTest @ValueSource(booleans={true,false})
  void aStopInTheMiddleOfTheDeletionIsRepaired(boolean gone) throws Exception {
    var p=confirmed();
    later(p);
    var held=new HashSet<String>(Set.of(p.ref));
    doAnswer(call->{
      if(gone) held.remove(p.ref);
      throw new StopHere();
    }).when(store).delete(p.ref);
    assertThatThrownBy(()->worker(p).step()).isInstanceOf(StopHere.class);
    assertThat(row(p)).containsEntry("state","DELETING");
    assertThat(row(p).get("fence")).isNotNull();
    assertThat(worker(p).step()).isFalse(); // The lease is still running.
    doAnswer(call->held.remove(p.ref)).when(store).delete(p.ref);
    later(p);
    assertThat(worker(p).step()).isTrue();
    state(p,"DELETED",null);
    assertThat(held).isEmpty();
  }

  private static final class StopHere extends Error {}

  @Test void twoInstancesDoNotWorkOnTheSameFile() throws Exception {
    var p=confirmed();
    later(p);
    var asked=new CountDownLatch(1);
    var go=new CountDownLatch(1);
    doAnswer(call->{
      asked.countDown();
      assertThat(go.await(20,TimeUnit.SECONDS)).isTrue();
      return safe(p,call.getArgument(5));
    }).when(channel).csvCall(eq(p.tenant),any(),any(),any(),any(),any(),any());
    try(var threads=Executors.newVirtualThreadPerTaskExecutor()) {
      var first=threads.submit(()->worker(p).step());
      assertThat(asked.await(20,TimeUnit.SECONDS)).isTrue();
      assertThat(worker(p).step()).isFalse();
      go.countDown();
      assertThat(first.get(20,TimeUnit.SECONDS)).isTrue();
    }
    state(p,"DELETED",null);
    verify(store,times(1)).delete(p.ref);
  }

  @Test void anInstanceThatLostItsLeaseDoesNotDelete() throws Exception {
    var p=confirmed();
    later(p);
    doAnswer(call->{
      java.util.function.BooleanSupplier valid=call.getArgument(6);
      assertThat(valid.getAsBoolean()).isTrue();
      later(p);
      assertThat(valid.getAsBoolean()).isFalse();
      return safe(p,call.getArgument(5));
    }).when(channel).csvCall(eq(p.tenant),any(),any(),any(),any(),any(),any());
    worker(p).step();
    kept(p);
    assertThat(row(p)).containsEntry("state","CONFIRMED");
    answers(p,x->{});
    assertThat(worker(p).step()).isTrue();
    state(p,"DELETED",null);
  }

  @ParameterizedTest @CsvSource({"VISIBLE,,true","BLOCKED,,true","BLOCKED,CONFLICT,true","INSTALLED,REVOKED,true",
      "EXECUTING,CONFLICT,true","PUBLISHED,CONSENT_EXPIRED,true","PUBLISHED,,false","INSTALLED,,false","EXECUTING,,false",
      "PROMOTING,,false","EXECUTING,BUDGET,false","EXECUTING,INTERVENTION,false","EXECUTING,VETO,false","EXECUTING,EXPIRED,false"})
  void onlyAFinishedRunEntersTheCycle(String phase,String incident,boolean settled) throws Exception {
    var p=run(phase,incident);
    worker(p).enroll();
    assertThat(db.sql("select count(*) from ouf_onboarding.csv_staging_cleanup where practice_id=:p")
        .param("p",p.scope.practiceRef()).query(Integer.class).single()).isEqualTo(settled?1:0);
  }

  /** No term exists for them: whether and when they go is not decided here. */
  @Test void aFileNeverApprovedOrNeverSentIsNotTouched() throws Exception {
    var open=new Practice(5);
    var unsent=run("VISIBLE",null);
    settle(unsent,"PUBLISHED","REVOKED",true);
    var approved=new Practice(5);
    approved.propose();
    approved.pages();
    approved.attest();
    approved.prepare();
    approved.approve();
    settle(approved,"APPROVED","REVOKED",false);
    for(var p:List.of(open,approved)) {
      worker(p).enroll();
      assertThat(worker(p).step()).isFalse();
      kept(p);
      assertThat(db.sql("select count(*) from ouf_onboarding.csv_staging_cleanup where practice_id=:p")
          .param("p",p.scope.practiceRef()).query(Integer.class).single()).isZero();
    }
    worker(unsent).enroll();
    answers(unsent,x->x.put("state","PENDING").putArray("originals"));
    worker(unsent).step();
    state(unsent,"WAITING","PENDING");
  }

  @Test void aFileThatSomebodyCanStillReadStays() throws Exception {
    var p=confirmed();
    var other=UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.managed_file_asset
          (asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,tenant_id,status)
        values (:a,:ref,:h,'text/csv',1,'author','retention://fixture',:t,'PROFILED')
        """).param("a",other).param("ref",p.ref).param("h","sha256:"+"1".repeat(64)).param("t",p.tenant).update();
    later(p);
    clearInvocations(channel);
    worker(p).step();
    state(p,"WAITING","NEEDED");
    verify(channel,never()).csvCall(any(),any(),any(),any(),any(),any(),any());
    kept(p);
    db.sql("update ouf_onboarding.managed_file_asset set staging_ref=staging_ref||'-other' where asset_id=:a").param("a",other).update();
    later(p);
    worker(p).step();
    state(p,"CONFIRMED",null);
    // The need appears while UDP answers.
    doAnswer(call->{
      db.sql("""
          insert into ouf_onboarding.managed_file_asset
            (asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,tenant_id,status)
          values (:a,:ref,:h,'text/csv',1,'author','retention://fixture',:t,'PROFILED')
          """).param("a",UUID.randomUUID()).param("ref",p.ref).param("h","sha256:"+"1".repeat(64)).param("t",p.tenant).update();
      return safe(p,call.getArgument(5));
    }).when(channel).csvCall(eq(p.tenant),any(),any(),any(),any(),any(),any());
    later(p);
    worker(p).step();
    kept(p);
    later(p);
    worker(p).step();
    state(p,"WAITING","NEEDED");
  }

  @Test void pendingAnomaliesKeepTheOriginalAfterTheSafetyTime() throws Exception {
    var p=confirmed();
    tx.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("""
          insert into ouf_onboarding.row_lot_outcome(lot_key,bundle_ref,lot_id,outcome_hash,receipt_id,artifact)
          select 'sha256:'||repeat('1',64),'fixture',gen_random_uuid(),'sha256:'||repeat('2',64),receipt_id,
            '{"anomalies":[{"code":"FORMAT","count":1}]}'
          from ouf_onboarding.csv_execution where practice_id=?
          """).param(p.scope.practiceRef()).update();
    });
    later(p);
    worker(p).step();
    state(p,"WAITING","NEEDED");
    kept(p);
  }

  @Test void aReadingInProgressKeepsTheFile() throws Exception {
    var p=confirmed();
    var job=UUID.randomUUID();
    tx.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("insert into ouf_onboarding.file_profile_job(job_id,asset_id,idempotency_key,state) values(:j,:a,'again','RETRY_WAIT')")
          .param("j",job).param("a",p.asset).update();
    });
    later(p);
    worker(p).step();
    state(p,"WAITING","NEEDED");
    kept(p);
  }

  /** The answer about a file already used must not depend on the file. */
  @Test void openingAgainAFinishedFileDoesNotReadIt() throws Exception {
    var p=confirmed();
    later(p);
    worker(p).step();
    state(p,"DELETED",null);
    long before=p.reads();
    var again=p.open.deepCopy().put("commandKey",UUID.randomUUID().toString());
    assertThatThrownBy(()->csv.open(p.user,again,"again")).isInstanceOf(DomainFailure.class);
    assertThat(p.reads()).isEqualTo(before);
  }

  @Test void theDatabaseRefusesAShortcut() throws Exception {
    var p=confirmed();
    for(String state:List.of("DELETING","DELETED")) assertThatThrownBy(()->db.sql("""
        update ouf_onboarding.csv_staging_cleanup set state=:s,deleted_at=case when :s='DELETED' then now() end where practice_id=:p
        """).param("s",state).param("p",p.scope.practiceRef()).update())
        .hasMessageContaining("CSV_STAGING_CLEANUP_TRANSITION_INVALID");
  }

  @Test void itExistsOnlyWithItsSwitch() {
    var runner=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withInitializer(context->Map.of("db",db,"tx",tx,"channel",channel,"store",store)
            .forEach(context.getBeanFactory()::registerSingleton))
        .withInitializer(context->context.getBeanFactory().setConversionService(
            org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()))
        .withUserConfiguration(StagedFileCleanup.class).withPropertyValues("ouf.onboarding.row-control.enabled=true");
    runner.run(context->assertThat(context).doesNotHaveBean(StagedFileCleanup.class));
    runner.withPropertyValues("ouf.onboarding.row-model.csv-staging-cleanup-enabled=true")
        .run(context->assertThat(context).hasSingleBean(StagedFileCleanup.class));
  }

  @Test void aNegativeAnswerIsAskedAgainWithinFifteenMinutes() {
    assertThat(StagedFileCleanup.pause(0)).isEqualTo(300);
    assertThat(StagedFileCleanup.pause(1)).isEqualTo(600);
    assertThat(StagedFileCleanup.pause(1000)).isEqualTo(900);
    assertThatThrownBy(()->new StagedFileCleanup(db,tx,channel,store,"t",Duration.ofSeconds(-1)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
