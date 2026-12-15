package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvPractice.Phase.*;
import org.junit.jupiter.api.Test;

class RowCsvStateTest {
  @Test void renewalIsOneRecordedTransitionAndCannotReopenAPass() {
    IN_REVIEW.check(IN_REVIEW);
    assertThatThrownBy(()->IN_REVIEW.check(PASS)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->APPROVED.check(PASS)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->REJECTED.check(PASS)).isInstanceOf(RuntimeException.class);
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
