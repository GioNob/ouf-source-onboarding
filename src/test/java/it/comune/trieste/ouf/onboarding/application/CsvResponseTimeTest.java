package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.ByteArrayInputStream;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

class CsvResponseTimeTest {
  @Test void nestedSemanticCallsCannotOutliveTheOwner() {
    var uri=java.net.URI.create("https://example.invalid");
    var timeout=new CsvResponseTime(Duration.ofSeconds(3)).call(
        ()->RowSemantic.request(uri,"fixture",null,"semantic",true,RowSemantic.READ).timeout().orElseThrow());
    assertThat(timeout).isPositive().isLessThan(Duration.ofSeconds(3));
  }
  @Test void ownerWindowIncludesEarlierReadsAndNeverRestartsAtDispatch() throws Exception {
    var window=new CsvResponseTime(Duration.ofMillis(900));
    var release=new CountDownLatch(1);
    try {
      assertThat(window.call(()->RowCsvPractice.awaitAssessment(()->{
        try { release.await(5,TimeUnit.SECONDS); }
        catch(InterruptedException stopped) { throw new AssertionError(stopped); }
        return Map.of("state","PASS");
      },Map.of("state","VERIFYING")))).containsEntry("state","VERIFYING");
    } finally { release.countDown(); }
    var interrupted=new CountDownLatch(1);
    var failure=catchThrowableOfType(()->new CsvResponseTime(Duration.ofMillis(250)).call(()->{
      try { Thread.sleep(5000); }
      catch(InterruptedException cancelled) { interrupted.countDown(); }
      return "late";
    }),it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
    assertThat(failure.code()).isEqualTo("CSV_SERVICE_WAIT");
    assertThat(interrupted.await(2,TimeUnit.SECONDS)).isTrue();
  }

  @Test void headersDoNotBuyAnotherTimeoutForAStalledCatalogBody() throws Exception {
    var transport=mock(HttpClient.class);
    var response=mock(HttpResponse.class);
    var closed=new CountDownLatch(1);
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn(new java.io.InputStream(){
      @Override public int read() throws java.io.IOException {
        try { if(!closed.await(3,TimeUnit.SECONDS)) throw new AssertionError("unbounded body"); }
        catch(InterruptedException stopped) { throw new AssertionError(stopped); }
        throw new java.io.IOException("closed");
      }
      @Override public void close() { closed.countDown(); }
    });
    when(transport.send(any(),any())).thenReturn(response);
    var semantic=new RowSemantic(null,"catalog","assess","","tenant");
    var request=HttpRequest.newBuilder(java.net.URI.create("https://example.invalid"))
        .timeout(Duration.ofMillis(100)).build();
    var error=catchThrowableOfType(()->ReflectionTestUtils.invokeMethod(semantic,"send",transport,request,
        false,false,false,false),SourceApiFetchPort.Failure.class);
    assertThat(error.code()).isEqualTo("SOURCE_UNAVAILABLE");
  }

  @Test void ownerDoesNotWaitForASlowRecordedAssessment() throws Exception {
    var release=new CountDownLatch(1);
    var completed=new CompletableFuture<Boolean>();
    var pending=Map.<String,Object>of("state","VERIFYING");
    try {
      long start=System.nanoTime();
      var answer=RowCsvPractice.awaitAssessment(()->{
        try {
          completed.complete(release.await(9,TimeUnit.SECONDS));
          return Map.of("state","PASS");
        } catch(InterruptedException stopped) { throw new AssertionError(stopped); }
      },pending);
      assertThat(Duration.ofNanos(System.nanoTime()-start)).isLessThan(Duration.ofSeconds(6));
      assertThat(answer).isSameAs(pending);
      assertThat(completed).isNotDone();
    } finally { release.countDown(); }
    assertThat(completed.get(3,TimeUnit.SECONDS)).isTrue();
    var fast=Map.<String,Object>of("state","PASS");
    assertThat(RowCsvPractice.awaitAssessment(()->fast,pending)).isSameAs(fast);
    assertThatThrownBy(()->RowCsvPractice.awaitAssessment(()->{throw new SecurityException();},pending))
        .isInstanceOf(SecurityException.class);
  }

  @Test void gatewayTakesTheLongerHintAndCapsItEvenOnOverflow(@TempDir Path dir) throws Exception {
    var transport=mock(HttpClient.class);
    var gateway=new GatewaySourceApiClient(new com.fasterxml.jackson.databind.ObjectMapper(),"https://example.invalid",
        "/fetch",Files.writeString(dir.resolve("token"),"fixture"),Duration.ofSeconds(5),1000);
    ReflectionTestUtils.setField(gateway,"http",transport);
    var response=mock(HttpResponse.class);
    when(transport.send(any(),any())).thenReturn(response);
    when(response.statusCode()).thenReturn(429);
    for(String asked:List.of("2764800","1e400","9".repeat(5000),"60")) {
      var header=asked.equals("60")?"2764800":"120";
      when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of(header)),(k,v)->true));
      when(response.body()).thenReturn(new ByteArrayInputStream(("{\"retryAfter\":"+asked+"}").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      var error=catchThrowableOfType(()->gateway.fetch("gateway://sources/test",Map.of(),"c"),SourceApiFetchPort.Failure.class);
      assertThat(error.retryAfter()).isEqualTo(Duration.ofDays(31));
    }
  }
}
