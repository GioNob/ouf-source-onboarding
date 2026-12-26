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

  @Test void anApprovedRunWaitsWhenTheServicesDisagreeOnARequest() {
    var malformed=new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
    assertThat(RowRetry.closes(malformed)).isFalse();
    assertThat(RowRetry.reason(malformed)).isEqualTo("CONFIGURATION");
    assertThat(RowRetry.closes(new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null))).isTrue();
    assertThat(RowRetry.closes(new RowRetry.Definitive("CSV_INCOMPATIBLE"))).isTrue();
  }

  @Test void aFileTooLargeForAServiceIsNeverSentAgain() {
    var refused=new SourceApiFetchPort.Failure("SOURCE_RESPONSE_TOO_LARGE",null,null,null,null,413);
    assertThat(RowRetry.closes(refused)).isTrue();
    assertThat(RowRetry.definitive(refused)).isTrue();
    // An answer that is too long says nothing about the file.
    assertThat(RowRetry.closes(new SourceApiFetchPort.Failure("SOURCE_RESPONSE_TOO_LARGE",null))).isFalse();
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

  @Test void aWrongHintNeverFreezesAPractice() {
    int day=86400;
    var date=java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.withZone(java.time.ZoneOffset.UTC);
    // Further than a month is a day: ignoring it would ask too often, obeying it would freeze the practice.
    for(String later:List.of("2678401","99999999999","99999999999999999999999",
        date.format(java.time.Instant.now().plus(Duration.ofDays(40))),date.format(java.time.Instant.parse("2199-01-01T00:00:00Z"))))
      assertThat(RowRetry.hint(List.of(later))).as(later).isEqualTo(day);
    assertThat(RowRetry.hint(List.of(" 7200 "))).isEqualTo(7200);
    assertThat(RowRetry.hint(List.of("172800"))).isEqualTo(172800);
    assertThat(RowRetry.hint(List.of("2678400"))).isEqualTo(2678400);
    // The queues of every service follow the same rule.
    for(int asked:List.of(172800,2678400)) {
      assertThat(RowRetry.seconds(0,new RowDelivery.Transient(asked,425))).isEqualTo(asked);
      assertThat(RowRetry.seconds(0,new RowDelivery.Transient(asked,425),Duration.ZERO)).isEqualTo(asked);
    }
    assertThat(RowRetry.seconds(0,new RowDelivery.Transient(2678401,503))).isEqualTo(day);
    assertThat(RowRetry.seconds(0,new RowDelivery.Transient(2678401,503),Duration.ZERO)).isEqualTo(day);
    assertThat(RowRetry.hint(List.of(date.format(java.time.Instant.now().plusSeconds(100))))).isBetween(95,100);
    for(String none:List.of("","later","-5","1.5",date.format(java.time.Instant.now().minusSeconds(100))))
      assertThat(RowRetry.hint(List.of(none))).as(none).isZero();
    assertThat(RowRetry.hint(List.of())).isZero();
    assertThat(RowRetry.hint(List.of("2","6"))).isZero();
  }

  private static SourceApiFetchPort.Failure answered(int status) {
    return new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ZERO,null,null,null,status);
  }

  /** The waits of one operation that keeps failing in the same way, from a clock that starts at zero. */
  private static List<Long> waits(RuntimeException failure,int count) {
    var out=new ArrayList<Long>();
    long at=0;
    for(int i=0;i<count;i++) {
      out.add(RowRetry.seconds(i,failure,Duration.ofSeconds(at)));
      at+=out.getLast();
    }
    return out;
  }

  @Test void aNeighbourThatIsNotReadyYetIsAskedAgainSoonAndOnlyOnce() {
    int[][] expected={{1,2},{2,3},{4,6},{15,18},{60,72},{300,360},{750,900},{750,900}};
    for(RuntimeException soon:List.of(answered(503),answered(500),answered(425),new RowDelivery.Transient(0,502))) {
      var waits=waits(soon,expected.length);
      for(int i=0;i<expected.length;i++) assertThat(waits.get(i)).as("wait "+i).isBetween((long)expected[i][0],(long)expected[i][1]);
    }
    // A request for more time wins at every step, and so does a limit on the requests.
    assertThat(RowRetry.seconds(0,new RowDelivery.Transient(40,503),Duration.ZERO)).isEqualTo(40);
    for(int status:List.of(429,504,408,0))
      assertThat(RowRetry.seconds(0,answered(status),Duration.ZERO)).as("status "+status).isBetween(5L,6L);
    assertThat(RowRetry.seconds(0,new RowDelivery.Transient(0),Duration.ZERO)).isBetween(5L,6L);
    // Failures of another kind after the short waits go on from the time already waited, not from their number.
    assertThat(RowRetry.seconds(3,new RowDelivery.Transient(0),Duration.ofSeconds(8))).isBetween(15L,18L);
  }

  /** A thousand practices and six hours of outage. The clock is the sum of the waits. */
  @Test void aLongOutageDoesNotBecomeAStorm() {
    int practices=1000,hours=6*3600;
    var kinds=List.of(new RowDelivery.Transient(0),answered(503),RowCsvExecution.pending());
    long[][] asked=new long[kinds.size()][hours];
    for(int kind=0;kind<kinds.size();kind++) for(int p=0;p<practices;p++) {
      int failures=0;
      for(long at=0;at<hours;at+=RowRetry.seconds(failures++,kinds.get(kind),Duration.ofSeconds(at))) asked[kind][(int)at]++;
    }
    long ladder=Arrays.stream(asked[0]).sum(),soon=Arrays.stream(asked[1]).sum(),pending=Arrays.stream(asked[2]).sum();
    assertThat(soon).as("three requests more for each practice").isLessThanOrEqualTo(ladder+4L*practices);
    assertThat(Arrays.stream(asked[1],60,hours).sum()).isLessThanOrEqualTo(Arrays.stream(asked[0],60,hours).sum()+practices);
    for(int second=1;second<hours;second++) assertThat(asked[1][second]).as("second "+second).isLessThanOrEqualTo(practices*3/5);
    // Work in progress is read more only at the beginning: about 57 reads, against 48 from a first wait of 5 seconds.
    assertThat(pending).isLessThanOrEqualTo(60L*practices);
  }

  @Test void workRunningElsewhereIsReadAgainInProportionToTheWait() {
    var running=RowCsvExecution.pending();
    long elapsed=0;
    int reads=0;
    while(elapsed<120) {
      long wait=RowRetry.seconds(reads++,running,Duration.ofSeconds(elapsed));
      assertThat(wait).isBetween(1L,Math.max(2L,elapsed*3/10+1));
      elapsed+=wait;
    }
    assertThat(RowRetry.seconds(3,running,Duration.ofDays(2))).isBetween(750L,900L);
    assertThat(running.properties()).containsEntry("retryAfter",1L);
  }
}
