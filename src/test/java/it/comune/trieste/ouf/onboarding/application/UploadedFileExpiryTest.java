package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.Decision;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

class UploadedFileExpiryTest extends RowCsvPracticeFixture {
  private static final String STANDARD="retention://managed-files/30d";
  @Autowired UploadedFileExpiry expiry;
  @Autowired OnboardingService onboarding;
  @Autowired ManagedOnboardingReviewService reviews;

  private UploadedFileExpiryWorker worker() {
    return new UploadedFileExpiryWorker(db,tx,expiry,storage,(RowCsvReadings)ReflectionTestUtils.getField(csv,"readings"),reviews);
  }

  /** Every file that is due, also of the other tests of this database. */
  private void work() {
    var worker=worker();
    for (int n=0;n<500 && worker.step();n++);
  }

  /** The tests share a database where a worker takes the first job of any file. */
  @AfterEach void noJobIsLeft() {
    db.sql("update ouf_onboarding.file_profile_job set state='CANCELLED',completed_at=clock_timestamp() where idempotency_key='k' and state='READY'").update();
  }

  private Practice uploaded() throws Exception { return plain(new Practice(5)); }

  private Practice plain(Practice p) {
    db.sql("update ouf_onboarding.managed_file_asset set retention_ref=:r where asset_id=:a").param("r",STANDARD).param("a",p.asset).update();
    return p;
  }

  private Practice inReview() throws Exception {
    var p=uploaded();
    p.propose();
    p.pages();
    p.attest();
    p.prepare();
    return p;
  }

  /** As if this many days had passed for this file, in the state where it is. */
  private void pass(Practice p,int days) {
    tx.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("""
          update ouf_onboarding.uploaded_file_expiry set counted_from=counted_from-make_interval(days=>:n),
            notice_at=notice_at-make_interval(days=>:n),next_at=clock_timestamp()-interval '1 second' where asset_id=:a
          """).param("n",days).param("a",p.asset).update();
    });
  }

  private void soon(Practice p) {
    db.sql("""
        update ouf_onboarding.uploaded_file_expiry set next_at=clock_timestamp()-interval '1 second',
          lease_until=case when fence is not null then clock_timestamp()-interval '1 second' end where asset_id=:a and state<>'EXPIRED'
        """).param("a",p.asset).update();
  }

  private void expire(Practice p) {
    pass(p,23);
    work();
    pass(p,7);
    work();
  }

  private Map<String,Object> row(Practice p) {
    return db.sql("select e.*,a.status from ouf_onboarding.uploaded_file_expiry e join ouf_onboarding.managed_file_asset a using(asset_id) where asset_id=:a")
        .param("a",p.asset).query().singleRow();
  }

  private Map<String,Object> told(Practice p) { return expiry.of(List.of(p.asset)).get(p.asset); }

  @SuppressWarnings("unchecked") private Map<String,Object> listed(Practice p) {
    return ((List<Map<String,Object>>)files.ownedAssets(p.tenant,"author",10,null).get("items")).getFirst();
  }

  private long daysLeft(Practice p) {
    return Math.round(Duration.between(Instant.now(),Instant.parse((String)told(p).get("at"))).toMinutes()/1440d);
  }

  private void kept(Practice p) {
    verify(store,never()).delete(p.ref);
    assertThat(row(p)).containsEntry("status","PROFILED");
  }

  private void gone(org.assertj.core.api.ThrowableAssert.ThrowingCallable use) {
    assertThatThrownBy(use).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.status()).isEqualTo(HttpStatus.GONE);
      assertThat(f.code()).isEqualTo("ONB_FILE_EXPIRED");
      assertThat(f.getMessage()).startsWith("Il file è scaduto il ").contains("carica di nuovo il file");
    });
  }

  private Map<String,Object> decide(Practice p,String action) {
    return csv.decide(p.user,(UUID)p.review.get("challengeId"),p.scope.practiceRef(),action,
        new Decision((String)p.review.get("configurationHash"),(int)p.review.get("version")),"test");
  }

  @Test void theCardTellsTheDateAtOnceThenTheNoticeAndThePracticeTellsTheExpiry() throws Exception {
    var p=inReview();
    @SuppressWarnings("unchecked") var card=(Map<String,Object>)csv.card(p.user,(UUID)p.review.get("challengeId"),p.scope.practiceRef()).get("fileExpiry");
    assertThat(card).containsEntry("phase","SCHEDULED");
    assertThat((String)card.get("note")).startsWith("Il file scade il ").endsWith("se nessuno lo approva.");
    assertThat(daysLeft(p)).isEqualTo(30);
    assertThat(listed(p)).containsEntry("status","PROFILED").containsEntry("fileExpiry",card);

    pass(p,22);
    work();
    assertThat(row(p)).containsEntry("state","WAITING");
    assertThat(told(p)).containsEntry("phase","SCHEDULED");
    pass(p,1);
    work();
    assertThat(row(p)).containsEntry("state","NOTIFIED");
    assertThat(daysLeft(p)).isEqualTo(7);
    assertThat(told(p)).containsEntry("phase","NOTICE");
    assertThat(listed(p)).containsEntry("fileExpiry",told(p)); // What the chatbot reads when the person asks.
    pass(p,6);
    work();
    kept(p);

    pass(p,1);
    work();
    verify(store).delete(p.ref);
    assertThat(row(p)).containsEntry("state","EXPIRED").containsEntry("status","EXPIRED").containsEntry("term_days",30)
        .containsEntry("reason","NEVER_APPROVED").containsEntry("fence",null);
    assertThat(row(p).get("expired_at")).isNotNull();
    assertThat(listed(p)).containsEntry("status","EXPIRED");
    assertThat(told(p)).containsEntry("phase","EXPIRED");
    var read=csv.latest(p.user,p.id,p.scope.practiceRef());
    assertThat(read).containsEntry("state","HELD").containsEntry("message",told(p).get("note"));
    assertThat(read.get("next").toString()).contains("CSV_FILE_EXPIRED","BLOCKED","chiedi alla chat un nuovo collegamento");
    gone(()->csv.card(p.user,(UUID)p.review.get("challengeId"),p.scope.practiceRef()));
    gone(()->decide(p,"confirm"));
    gone(()->csv.open(p.user,p.open,"again"));
    gone(()->files.requestProfile(p.asset,"again"));
    gone(()->files.previewProfile(p.asset,p.profile,p.tenant,"author"));
    gone(()->files.unitView(p.asset,p.profile,p.tenant,"author","UNIT","table:0",null,null,null));
    work();
    verify(store).delete(p.ref);
  }

  @Test void nobodyElseLearnsThatAFileHasExpired() throws Exception {
    var p=inReview();
    expire(p);
    var other=new it.comune.trieste.ouf.authorization.PrincipalContext("other",p.tenant,p.user.actorType(),"mcp","acr","issuer","audience",p.user.scopes());
    assertThatThrownBy(()->csv.card(other,(UUID)p.review.get("challengeId"),p.scope.practiceRef()))
        .satisfies(f->assertThat(f.toString()).doesNotContain("ONB_FILE_EXPIRED","scaduto"));
  }

  @Test void afterTheExpiryNoTableKeepsAValueOfTheFile() throws Exception {
    byte[] bytes="sigla;titolo\nM0;Zanzibar segreta\nM1;Quokka riservato\n".getBytes(StandardCharsets.UTF_8);
    for (int n=0;n<3;n++) {
      boolean codelists=n==1;
      var p=plain(new Practice(2,false,List.of("sigla","titolo"),bytes));
      if (n==2) { // Also the revisions, the receipts and the card.
        p.propose();
        p.pages();
        p.attest();
        p.prepare();
      }
      tx.executeWithoutResult(status->{
        db.sql("set local session_replication_role=replica").update();
        db.sql("""
            update ouf_onboarding.file_profile set redacted_sample='[{"titolo":"Zanzibar segreta"}]',distinct_cell_values='Quokka riservato',
              metadata=metadata||'{"sheets":[{"name":"uno","sample":["Quokka riservato"]}]}' where asset_id=:a
            """).param("a",p.asset).update();
      });
      if (codelists) db.sql("update ouf_onboarding.file_profile set codelist_protected=true where asset_id=:a").param("a",p.asset).update();
      assertThat(holding("Zanzibar")).isNotEmpty();
      expire(p);
      assertThat(row(p)).containsEntry("state","EXPIRED");
      assertThat(holding("Zanzibar")).isEmpty();
      assertThat(holding("Quokka")).isEmpty();
      assertThat(csv.latest(p.user,p.id,p.scope.practiceRef())).containsEntry("state","HELD");
    }
  }

  private List<String> holding(String value) {
    return db.sql("select table_name from information_schema.tables where table_schema='ouf_onboarding' and table_type='BASE TABLE'")
        .query(String.class).list().stream().filter(table->db.sql("select exists(select from ouf_onboarding."+table+" x where x::text like :v)")
            .param("v","%"+value+"%").query(Boolean.class).single()).toList();
  }

  @ParameterizedTest @ValueSource(strings={"RETENTION","APPROVED","PROCESSING","PROFILING","CITED"})
  void aProtectedFileIsNeverDeletedAndHasNoDate(String why) throws Exception {
    var p="APPROVED".equals(why)?inReview():uploaded();
    switch (why) {
      case "RETENTION" -> db.sql("update ouf_onboarding.managed_file_asset set retention_ref='retention://legal/fixture' where asset_id=:a")
          .param("a",p.asset).update();
      case "APPROVED" -> p.approve();
      case "PROCESSING" -> p.propose();
      case "PROFILING" -> db.sql("insert into ouf_onboarding.file_profile_job(job_id,asset_id,idempotency_key) values(gen_random_uuid(),:a,'k')")
          .param("a",p.asset).update();
      default -> {
        String source="other-"+UUID.randomUUID();
        db.sql("insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref) values(:s,:s,'INTERNAL_MANAGED','MANAGED','author')")
            .param("s",source).update();
        db.sql("""
            insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration)
            values(gen_random_uuid(),:s,1,'DRAFT',jsonb_build_object('extractionProfile',jsonb_build_object('runtime',jsonb_build_object('stagingRef',:r))))
            """).param("s",source).param("r",p.ref).update();
      }
    }
    expire(p);
    pass(p,400);
    work();
    kept(p);
    assertThat(row(p)).containsEntry("state","WAITING");
    assertThat(told(p)).isNull();
    assertThat(listed(p)).doesNotContainKey("fileExpiry");
  }

  @Test void aProtectionThatEndsLateStillLeavesTheWholeNotice() throws Exception {
    var p=uploaded();
    var job=UUID.randomUUID();
    db.sql("insert into ouf_onboarding.file_profile_job(job_id,asset_id,idempotency_key) values(:j,:a,'k')").param("j",job).param("a",p.asset).update();
    pass(p,100);
    work();
    db.sql("update ouf_onboarding.file_profile_job set state='CANCELLED',completed_at=clock_timestamp() where job_id=:j").param("j",job).update();
    soon(p);
    work();
    assertThat(row(p)).containsEntry("state","NOTIFIED");
    assertThat(daysLeft(p)).isEqualTo(7);
    kept(p);
  }

  @Test void aNoticeInterruptedByAStopStartsAgainInFull() throws Exception {
    for (boolean renewed:new boolean[]{false,true}) {
      var p=uploaded();
      pass(p,23);
      work();
      assertThat(row(p)).containsEntry("state","NOTIFIED");
      pass(p,8);
      stopped(p,"2 days");
      if (renewed) term(p,0,20); // The first thing that somebody does after the restart.
      work();
      kept(p);
      assertThat(row(p)).containsEntry("state","NOTIFIED");
      assertThat(daysLeft(p)).isEqualTo(7);
      pass(p,6);
      work();
      kept(p);
      pass(p,1);
      stopped(p,"23 hours"); // An ordinary pause.
      work();
      assertThat(row(p)).containsEntry("state","EXPIRED");
    }
  }

  @Test void aStopIsNotForgottenWhileSomebodyUsesThePractice() throws Exception {
    var p=due();
    stopped(p,"2 days");
    tx.executeWithoutResult(status->{
      db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:p for update")
          .param("p",p.scope.practiceRef()).query(UUID.class).single();
      try (var pool=Executors.newSingleThreadExecutor()) {
        pool.submit(()->{ work(); return null; }).get(60,TimeUnit.SECONDS);
      } catch (Exception failure) { throw new IllegalStateException(failure); }
    });
    soon(p);
    work();
    kept(p);
    assertThat(daysLeft(p)).isEqualTo(7);
  }

  /** ouf did not look at this file for so long. */
  private void stopped(Practice p,String time) {
    db.sql("update ouf_onboarding.uploaded_file_expiry set next_at=clock_timestamp()-cast(:t as interval) where asset_id=:a")
        .param("t",time).param("a",p.asset).update();
  }

  private Map<String,Object> term(Practice p,int version,int days) {
    return expiry.change(p.tenant,"admin","issuer","acr",UUID.randomUUID(),version,days);
  }

  @Test void aShorterTermNeverDeletesAtOnceAndALongerOneSavesTheFilesAlreadyWarned() throws Exception {
    var p=uploaded();
    pass(p,20);
    assertThat(expiry.preview(p.tenant,10)).containsEntry("files",1L).containsEntry("expiringNow",0L).containsEntry("expiringThen",1L);
    term(p,0,10);
    assertThat(daysLeft(p)).isEqualTo(7);
    work();
    work();
    kept(p);
    assertThat(row(p)).containsEntry("state","NOTIFIED");
    assertThat(daysLeft(p)).isEqualTo(7);
    pass(p,6);
    term(p,1,60);
    work();
    assertThat(row(p)).containsEntry("state","WAITING");
    assertThat(told(p)).containsEntry("phase","SCHEDULED");
    assertThat(daysLeft(p)).isEqualTo(34);
    pass(p,10);
    work();
    kept(p);
    assertThatThrownBy(()->db.sql("update ouf_onboarding.uploaded_file_expiry set state='NOTIFIED',notice_at=clock_timestamp() where asset_id=:a; "
        +"update ouf_onboarding.uploaded_file_expiry set state='EXPIRING',expired_at=clock_timestamp(),term_days=1,reason='NEVER_APPROVED' where asset_id=:a")
        .param("a",p.asset).update()).hasMessageContaining("UPLOADED_FILE_EXPIRY_TRANSITION_INVALID");
  }

  @Test void theTermBelongsToOneTenantHasLimitsAndKeepsWhoChangedIt() throws Exception {
    var p=uploaded();
    var other=uploaded();
    assertThat(expiry.settings(p.tenant)).containsEntry("days",30).containsEntry("version",0).containsEntry("changes",List.of());
    for (int days:new int[]{-1,0,6,366}) for (var use:List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
        ()->term(p,0,days),()->expiry.preview(p.tenant,days)))
      assertThatThrownBy(use).isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("ONB_FILE_TERM_LIMITS"));
    var key=UUID.randomUUID();
    for (int n=0;n<2;n++) assertThat(expiry.change(p.tenant,"admin","issuer","acr",key,0,45)).containsEntry("days",45).containsEntry("version",1);
    assertThatThrownBy(()->term(p,0,50)).isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("ONB_FILE_TERM_STALE"));
    assertThatThrownBy(()->term(p,1,45)).isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("ONB_FILE_TERM_UNCHANGED"));
    term(p,1,20);
    @SuppressWarnings("unchecked") var changes=(List<Map<String,Object>>)expiry.settings(p.tenant).get("changes");
    assertThat(changes).hasSize(2);
    assertThat(changes.getFirst()).containsEntry("by","admin").containsEntry("from",45).containsEntry("to",20).containsKey("at");
    assertThat(daysLeft(p)).isEqualTo(20);
    assertThat(daysLeft(other)).isEqualTo(30);
    assertThat(expiry.settings(other.tenant)).containsEntry("days",30);
    for (String change:List.of("delete from ouf_onboarding.uploaded_file_term where tenant_id=:t","update ouf_onboarding.uploaded_file_term set days=99 where tenant_id=:t"))
      assertThatThrownBy(()->db.sql(change).param("t",p.tenant).update()).hasMessageContaining("IMMUTABLE");
  }

  @Test void twoAdministratorsTogetherLeaveOneChange() throws Exception {
    var p=uploaded();
    var results=together(()->term(p,0,40),()->term(p,0,50));
    assertThat(results.stream().filter(DomainFailure.class::isInstance)).singleElement()
        .satisfies(f->assertThat(((DomainFailure)f).code()).isEqualTo("ONB_FILE_TERM_STALE"));
    assertThat(expiry.settings(p.tenant)).containsEntry("version",1);
  }

  private List<Object> together(Callable<?>... all) throws Exception {
    var gate=new CyclicBarrier(all.length);
    try (var pool=Executors.newFixedThreadPool(all.length)) {
      var results=new ArrayList<Future<Object>>();
      for (var one:all) results.add(pool.submit(()->{
        gate.await();
        try { return one.call(); } catch (RuntimeException failure) { return failure; }
      }));
      var out=new ArrayList<>();
      for (var result:results) out.add(result.get(60,TimeUnit.SECONDS));
      return out;
    }
  }

  private boolean approved(Practice p) {
    return db.sql("select exists(select from ouf_onboarding.approval_decision where onboarding_version_id=:p and decision='APPROVE')")
        .param("p",p.scope.practiceRef()).query(Boolean.class).single();
  }

  private Practice due() throws Exception {
    var p=inReview();
    pass(p,23);
    work();
    pass(p,7);
    ReflectionTestUtils.setField(csv,"execution",p.execution());
    return p;
  }

  @Test void anApprovalInProgressComesFirstAndTheFileStays() throws Exception {
    var p=due();
    tx.executeWithoutResult(status->{
      decide(p,"confirm");
      try (var pool=Executors.newSingleThreadExecutor()) {
        assertThat(pool.submit(()->worker().step()).get(30,TimeUnit.SECONDS)).isTrue(); // The other files do not wait.
      } catch (Exception failure) { throw new IllegalStateException(failure); }
    });
    assertThat(row(p)).containsEntry("state","NOTIFIED").containsEntry("waiting_reason","PENDING");
    soon(p);
    work();
    kept(p);
    assertThat(approved(p)).isTrue();
    assertThat(told(p)).isNull();
  }

  @Test void anApprovalAfterTheExpiryHasBegunIsRefusedAlsoWhileTheContentIsStillThere() throws Exception {
    var p=due();
    doThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_STAGING_DELETE_FAILED","x")).when(store).delete(p.ref);
    work();
    assertThat(row(p)).containsEntry("state","EXPIRING");
    gone(()->decide(p,"confirm"));
    assertThat(approved(p)).isFalse();
  }

  @Test void onlyOneWinsWhenApprovalAndExpiryMeet() throws Exception {
    var outcomes=new TreeSet<Boolean>();
    for (int n=0;n<12;n++) {
      var p=due();
      long head=n*12L;
      together(()->decide(p,"confirm"),()->{ Thread.sleep(head); return worker().step(); });
      soon(p);
      work();
      boolean approved=approved(p);
      outcomes.add(approved);
      assertThat(row(p)).containsEntry("status",approved?"PROFILED":"EXPIRED");
      verify(store,times(approved?0:1)).delete(p.ref);
      assertThat(db.sql("select count(*) from ouf_onboarding.csv_execution where practice_id=:p").param("p",p.scope.practiceRef())
          .query(Integer.class).single()).isEqualTo(approved?1:0);
    }
    assertThat(outcomes).isNotEmpty();
  }

  @Test void theOtherPracticesAreRefusedInTheSameTransactionOfTheirApproval() throws Exception {
    var p=uploaded();
    var actor=new OnboardingService.Actor("author","HUMAN_USER",Set.of());
    String source="legacy-"+UUID.randomUUID();
    onboarding.createSource(source,source,"INTERNAL_MANAGED","MANAGED","author",Map.of(),actor,"c");
    var version=(UUID)onboarding.createVersion(source,Map.of("extractionProfile",Map.of("selection",Map.of("assetId",p.asset.toString()))),actor,"c")
        .get("onboarding_version_id");
    db.sql("update ouf_onboarding.onboarding_version set state='IN_REVIEW',frozen_at=clock_timestamp(),configuration_hash='sha256:'||repeat('a',64) where onboarding_version_id=:v")
        .param("v",version).update();
    var challenge=(UUID)onboarding.createChallenge(source,version,actor,"c").get("challenge_id");
    db.sql("update ouf_onboarding.managed_file_asset set source_id=:s where asset_id=:a").param("s",source).param("a",p.asset).update();
    db.sql("insert into ouf_onboarding.managed_file_unit_binding(asset_id,unit_ref,source_id) values(:a,'table:1',:s)")
        .param("a",p.asset).param("s",source).update();
    expire(p);
    assertThat(row(p)).containsEntry("status","EXPIRED");
    gone(()->onboarding.confirm(source,version,challenge,actor,"c","acr"));
    assertThat(db.sql("select status from ouf_onboarding.approval_challenge where challenge_id=:c").param("c",challenge)
        .query(String.class).single()).isEqualTo("INVALIDATED");
    assertThat(onboarding.version(source,version)).containsEntry("state","REJECTED");
  }

  @Test void anUnreachableStorageIsAWaitThatEndsByItself() throws Exception {
    var p=due();
    doThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_STAGING_DELETE_FAILED","x")).when(store).delete(p.ref);
    work();
    soon(p);
    work();
    assertThat(row(p)).containsEntry("state","EXPIRING").containsEntry("waiting_reason","SERVICE").containsEntry("failures",2)
        .containsEntry("fence",null);
    doNothing().when(store).delete(p.ref);
    assertThat(worker().step()).isFalse(); // Not before its time.
    soon(p);
    work();
    assertThat(row(p)).containsEntry("state","EXPIRED").containsEntry("waiting_reason",null);
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void aRestartHalfwayFinishesTheSameExpiry(boolean removed) throws Exception {
    var p=due();
    var calls=new AtomicInteger();
    doAnswer(call->{
      if (calls.incrementAndGet()==1) throw new AssertionError(removed?"stopped after the removal":"stopped before the removal");
      return null;
    }).when(store).delete(p.ref);
    assertThatThrownBy(this::work).isInstanceOf(AssertionError.class);
    assertThat(row(p)).containsEntry("state","EXPIRING").containsEntry("status","EXPIRED");
    work(); // The lease of the stopped process is still valid.
    assertThat(calls).hasValue(1);
    soon(p);
    work();
    assertThat(calls).hasValue(2);
    assertThat(row(p)).containsEntry("state","EXPIRED").containsEntry("fence",null);
  }

  @Test void twoProcessesDeleteOnce() throws Exception {
    var p=due();
    doAnswer(call->{ Thread.sleep(300); return null; }).when(store).delete(p.ref);
    assertThat(together(()->{ work(); return 1; },()->{ work(); return 1; },()->{ work(); return 1; })).containsOnly(1);
    verify(store).delete(p.ref);
    assertThat(row(p)).containsEntry("state","EXPIRED");
  }

  @Test void theDatabaseRefusesShortcuts() throws Exception {
    var p=uploaded();
    for (String change:List.of("delete from ouf_onboarding.uploaded_file_expiry where asset_id=:a",
        "update ouf_onboarding.uploaded_file_expiry set counted_from=counted_from-interval '40 days' where asset_id=:a",
        "update ouf_onboarding.uploaded_file_expiry set state='EXPIRING',notice_at=clock_timestamp(),expired_at=clock_timestamp(),term_days=30,reason='NEVER_APPROVED' where asset_id=:a",
        "update ouf_onboarding.managed_file_asset set status='EXPIRED' where asset_id=:a"))
      assertThatThrownBy(()->db.sql(change).param("a",p.asset).update()).as(change).hasMessageContaining("UPLOADED_FILE_EXPIRY_");
    expire(p);
    for (String change:List.of("update ouf_onboarding.managed_file_asset set status='STAGED' where asset_id=:a",
        "update ouf_onboarding.uploaded_file_expiry set state='WAITING' where asset_id=:a"))
      assertThatThrownBy(()->db.sql(change).param("a",p.asset).update()).as(change).hasMessageContaining("UPLOADED_FILE_EXPIRY_");
  }

  @ParameterizedTest @CsvSource({"30,6,7,365","30,7,6,365","5,7,7,365","400,7,7,365","30,7,7,4000"})
  void anInvalidInstallationDoesNotStart(int days,int notice,int min,int max) {
    assertThatThrownBy(()->new UploadedFileExpiry(db,tx,days,notice,min,max,STANDARD)).isInstanceOf(IllegalArgumentException.class);
  }
}
