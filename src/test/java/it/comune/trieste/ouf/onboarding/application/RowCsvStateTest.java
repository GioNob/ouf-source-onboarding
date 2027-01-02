package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvPractice.Phase.*;
import org.junit.jupiter.api.Test;

class RowCsvStateTest {
  @Test void identicalIsNotSupersededInChat() {
    var reply=CsvPracticeState.of(CURRENT).observe(java.util.Map.of("state","CURRENT"));
    assertThat(reply.get("workflowState").toString()).isEqualTo("CURRENT");
  }

  @Test void renewalIsOneRecordedTransitionAndCannotReopenAPass() {
    IN_REVIEW.check(IN_REVIEW);
    assertThatThrownBy(()->IN_REVIEW.check(PASS)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->APPROVED.check(PASS)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->REJECTED.check(PASS)).isInstanceOf(RuntimeException.class);
  }

  @Test void typedAssessmentKeepsPressureDistinctFromTheUnavailableEndpoint() {
    var pressure=new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",java.time.Duration.ofHours(48));
    var outage=new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
    for (boolean catalog:java.util.List.of(false,true)) {
      assertThat(RowCsvPractice.readerCause(pressure,catalog)).isEqualTo("SOURCE_RATE_LIMITED");
      assertThat(RowCsvPractice.readerCause(outage,catalog)).isEqualTo(catalog?"CATALOG_UNAVAILABLE":"SOURCE_UNAVAILABLE");
    }
  }

  @Test void onlyExplicitOutagesCanScheduleAnotherAttempt() {
    var wait=java.time.Duration.ofSeconds(500);
    assertThat(RowCsvPractice.retryDelay(new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",wait))).isEqualTo(wait);
    assertThat(RowCsvPractice.retryDelay(new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null))).isNull();
    assertThat(RowCsvPractice.retryDelay(new SecurityException())).isNull();
    assertThat(RowCsvPractice.retryDelay(new IllegalStateException())).isNull();
    var unavailable=org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
    assertThat(RowCsvPractice.retryDelay(SourceApiService.failure(unavailable,"ROW_SEMANTIC_UNAVAILABLE",false))).isNull();
    assertThat(RowCsvPractice.retryDelay(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
        unavailable,"ONB_API_SOURCE_UNAVAILABLE","wait",java.util.Map.of("retryable",true,"retryAfter",500L)))).isEqualTo(wait);
  }

  @Test void ofTwoFailuresTheLongerWaitWinsAndARefusalIsNeverHidden() {
    var brief=new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
    var asked=new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",java.time.Duration.ofSeconds(300));
    var refused=new SecurityException();
    assertThat(RowBothChecks.both(brief,asked)).isSameAs(asked).hasSuppressedException(brief);
    assertThat(RowBothChecks.both(asked,brief)).isSameAs(asked);
    assertThat(RowBothChecks.both(refused,asked)).isSameAs(refused);
    assertThat(RowBothChecks.both(brief,refused)).isSameAs(refused);
    assertThat(RowCsvPractice.retryDelay(refused)).hasSeconds(300);
  }

  @Test void unexecutableReviewCanBeCorrected() {
    PASS.check(STALE);
    IN_REVIEW.check(STALE);
    STALE.check(VERIFYING);
    assertThatThrownBy(()->STALE.check(APPROVED)).isInstanceOf(RuntimeException.class);
  }

  @Test void everyPersistedPhaseHasAPathToClosure() throws Exception {
    var sql=java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/db/migration/V70__csv_execution.sql"));
    var phases=new java.util.HashSet<String>();
    var check=sql.substring(sql.indexOf("check (phase in"),sql.indexOf("started_at"));
    var matcher=java.util.regex.Pattern.compile("'([A-Z]+)'").matcher(check);
    while(matcher.find()) phases.add(matcher.group(1));
    var closed=new java.util.HashSet<>(java.util.Set.of("VISIBLE","BLOCKED"));
    var reachable=new java.util.HashSet<>(java.util.Set.of("APPROVED"));
    for(int i=0;i<phases.size();i++) for(var edge:RowCsvFlow.values()) {
      if(closed.contains(edge.to)) closed.add(edge.from);
      if(reachable.contains(edge.from)) reachable.add(edge.to);
    }
    assertThat(closed).isEqualTo(phases);
    assertThat(reachable).isEqualTo(phases);
    assertThat(RowCsvFlow.workers()).containsExactlyInAnyOrder("APPROVED","PREFLIGHT","CHECKING","PUBLISHED","INSTALLING","PROMOTING");
    for(String phase:phases) {
      boolean grant=phase.equals("INSTALLED");
      boolean receipt=java.util.Set.of("PROMOTING","VISIBLE","BLOCKED").contains(phase);
      assertThat(RowCsvFlow.admits(phase,false,false)).isEqualTo(grant);
      assertThat(RowCsvFlow.admits(phase,true,false)).isEqualTo(phase.equals("EXECUTING"));
      assertThat(RowCsvFlow.admits(phase,true,true)).isEqualTo(receipt);
      assertThat(RowCsvFlow.admits(phase,false,true)).isFalse();
    }
  }

  @Test void everyRunOperationInEveryPhase() {
    var phases=new java.util.HashSet<String>();
    for(var edge:RowCsvFlow.values()) { phases.add(edge.from); phases.add(edge.to); }
    int cells=0;
    for(String phase:phases) for(var operation:RowCsvFlow.Operation.values()) {
      boolean running=phase.equals("EXECUTING");
      boolean complete=phase.equals("PROMOTING") || phase.equals("VISIBLE");
      boolean blocked=phase.equals("BLOCKED");
      boolean waiting=switch(operation) {
        case RECONCILE -> java.util.Set.of("PUBLISHED","INSTALLING","INSTALLED").contains(phase);
        case PROMOTE -> running;
        default -> false;
      };
      boolean allowed=switch(operation) {
        case READ -> running;
        case RAW -> running || phase.equals("PROMOTING"); // UDP may have lost its original.
        case HANDOFF,OUTCOME,RECONCILE -> running || complete || blocked;
        case PROMOTE -> complete;
      };
      assertThat(RowCsvFlow.permission(phase,operation)).as("%s %s",phase,operation)
          .isEqualTo(waiting?RowCsvFlow.Gate.WAIT:allowed?RowCsvFlow.Gate.ALLOW:RowCsvFlow.Gate.DENY);
      cells++;
    }
    assertThat(cells).isEqualTo(60);
  }

  @Test void correctionMustPassThroughAnotherCallback() {
    DRAFT.check(VERIFYING);
    VERIFYING.check(PASS);
    PASS.check(IN_REVIEW);
    IN_REVIEW.check(CHANGES_REQUESTED);
    CHANGES_REQUESTED.check(VERIFYING);
    VERIFYING.check(BLOCKED);
    BLOCKED.check(VERIFYING);
    assertThatThrownBy(()->DRAFT.check(IN_REVIEW)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->CHANGES_REQUESTED.check(PASS)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->BLOCKED.check(IN_REVIEW)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->STALE.check(PASS)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->REJECTED.check(VERIFYING)).isInstanceOf(RuntimeException.class);
  }
}
