package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class RecoveryGatewayTest {
  private final HttpClient transport=mock(HttpClient.class);
  private final RecoveryGateway gateway=new RecoveryGateway(new ObjectMapper(),"https://gateway.invalid",transport);

  @Test void stoppedOwnerHasBoundedRetryHintWithoutExposingErrorBody() {
    var response=mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(503);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of("90")),(k,v)->true));
    doReturn(CompletableFuture.completedFuture(response)).when(transport).sendAsync(any(),any());
    assertThatThrownBy(()->gateway.get("fixture","/list")).isInstanceOfSatisfying(RecoveryGateway.Failure.class,f->{
      assertThat(f.status).isEqualTo(503);
      assertThat(f.after).isEqualTo(90);
    });
    verify(response,never()).body();
    verify(transport).sendAsync(any(),any());
  }

  @Test void timeoutDoesNotReplayAMutation() {
    doReturn(CompletableFuture.failedFuture(new HttpTimeoutException("test"))).when(transport).sendAsync(any(),any());
    assertThatThrownBy(()->gateway.post("fixture","/decision",Map.of()))
        .isInstanceOfSatisfying(RecoveryGateway.Failure.class,f->assertThat(f.status).isEqualTo(503));
    verify(transport).sendAsync(any(),any());
  }

  @Test void invalidConfigurationStopsTheReader() {
    var response=mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(503);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("X-OUF-Startup",List.of("invalid")),(k,v)->true));
    doReturn(CompletableFuture.completedFuture(response)).when(transport).sendAsync(any(),any());
    assertThatThrownBy(()->gateway.get("fixture","/list"))
        .isInstanceOfSatisfying(RecoveryGateway.Failure.class,f->assertThat(f.status).isEqualTo(424));
  }
}
