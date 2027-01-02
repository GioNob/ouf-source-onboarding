package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.RowRetry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity.BodyBuilder;

/** Keep the producer's minimum wait across status translations. Never copy arbitrary header text. */
final class ThsRetryAfter {
  // A review can read the vocabulary titles and the terms in parallel.
  private final java.util.concurrent.atomic.AtomicInteger longest=new java.util.concurrent.atomic.AtomicInteger();

  void observe(String hint) { longest.accumulateAndGet(seconds(hint),Math::max); }
  int delay() { return longest.get(); }
  BodyBuilder apply(BodyBuilder response) { return apply(response,delay()); }

  static int seconds(String hint) {
    return hint==null?0:RowRetry.hint(List.of(hint),Instant.now());
  }

  static int seconds(HttpResponse<?> owner) {
    return RowRetry.hint(owner.headers().allValues(HttpHeaders.RETRY_AFTER),Instant.now());
  }

  static int infrastructureDelay(Exception failure) {
    if(failure instanceof org.springframework.web.client.RestClientResponseException response) {
      var headers=response.getResponseHeaders();
      if(headers!=null) return seconds(headers.getFirst(HttpHeaders.RETRY_AFTER));
    }
    return 0;
  }

  static Duration csvDelay(RuntimeException failure) {
    var delay=it.comune.trieste.ouf.onboarding.application.RowCsvPractice.retryDelay(failure);
    if(failure instanceof DomainFailure domain && RowRetry.temporary(domain.status().value())) {
      long hint=seconds(domain);
      if(hint>seconds(delay)) return Duration.ofSeconds(hint);
    }
    return delay;
  }

  static long seconds(Duration delay) {
    if(delay==null || !delay.isPositive()) return 0;
    return delay.getSeconds()+(delay.getNano()==0?0:1);
  }

  static long seconds(DomainFailure failure) {
    var properties=failure.properties();
    if(Boolean.FALSE.equals(properties.get("retryable"))) return 0;
    var hint=properties.getOrDefault("retryAfter",properties.get("retryAfterSeconds"));
    return hint instanceof Number n ? Math.max(0,(long)Math.ceil(n.doubleValue())) : 0;
  }

  static BodyBuilder apply(BodyBuilder response,long seconds) {
    if(seconds>0) response.header(HttpHeaders.RETRY_AFTER,Long.toString(seconds));
    return response;
  }

  static BodyBuilder withDefault(BodyBuilder response,long seconds) {
    return apply(response,seconds>0?seconds:5);
  }
}
