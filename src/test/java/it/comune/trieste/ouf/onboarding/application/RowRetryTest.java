package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class RowRetryTest {
  @Test void onlyInvalidContentIsDefinitive() {
    for(String code:List.of("SOURCE_REQUEST_INVALID","SOURCE_REQUEST_REJECTED"))
      assertThat(RowRetry.definitive(new SourceApiFetchPort.Failure(code,null))).isTrue();
    assertThat(RowRetry.definitive(new RowRetry.Definitive("CSV_DRIFT"))).isTrue();
    for(var passing:List.of(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null),
        new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",null),new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null),
        new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null),new SecurityException(),new IllegalStateException(),
        new IllegalArgumentException(),new org.springframework.dao.QueryTimeoutException("test"),
        new org.springframework.security.oauth2.jwt.JwtException("expired"),new RowDelivery.Transient(0),
        SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false)))
      assertThat(RowRetry.definitive(passing)).as(passing.toString()).isFalse();
  }

  @Test void waitsGrowToFifteenMinutesAndRespectTheOwner() {
    long previous=0;
    for(int failures=0;failures<200;failures++) {
      long wait=RowRetry.seconds(failures,new IllegalStateException());
      assertThat(wait).isBetween(5L,900L);
      if(failures<5) assertThat(wait).isGreaterThan(previous);
      previous=wait;
    }
    assertThat(RowRetry.seconds(0,new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",Duration.ofHours(2)))).isEqualTo(7200);
  }
}
