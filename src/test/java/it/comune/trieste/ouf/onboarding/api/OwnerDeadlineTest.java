package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.OpenData;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.ByteArrayOutputStream;
import java.net.http.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.csrf.*;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.test.util.ReflectionTestUtils;

class OwnerDeadlineTest {
  @Test void expiredOpenDataReadCannotStartAnotherCatalogLookup() {
    var commands=mock(OpenData.class);
    var api=new OpenDataThsApi(commands,null,null,json,"https://gateway.example");
    var request=new MockHttpServletRequest("GET","/trusted-human/published-data/api/open-data");
    var actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
    var practice=UUID.randomUUID();
    request.setParameter("practice",practice.toString());
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor));
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(CsrfToken.class.getName(),new DefaultCsrfToken("header","csrf","fixture"));
    request.setAttribute("ouf.requestStartNanos",System.nanoTime()-Duration.ofSeconds(30).toNanos());
    when(commands.page(actor,practice,false)).thenReturn(json.createObjectNode());
    try {
      SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
      assertThatThrownBy(()->api.get(request)).isInstanceOfSatisfying(DomainFailure.class,
          failure->assertThat(failure.status().value()).isEqualTo(503));
      verifyNoInteractions(commands);
    } finally { SecurityContextHolder.clearContext(); }
  }

  @Test void lateReceiptCannotStartAProfileAfterTheWaitWasReturned() throws Exception {
    var receipts=mock(PermissionDelegationVerifier.class);
    var files=mock(it.comune.trieste.ouf.onboarding.application.ManagedFileService.class);
    var profile=new ManagedFileMcpApi(receipts,files,json,null);
    var request=new MockHttpServletRequest("POST","/api/internal/v1/onboarding/managed-file-mcp/profile");
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("me","tenant",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
    var worker=new java.util.concurrent.CompletableFuture<Thread>();
    when(receipts.verifyManagedFile(any(),any(),any(),any())).thenAnswer(call->{
      worker.complete(Thread.currentThread());
      try { Thread.sleep(5000); } catch(InterruptedException ignored) { /* late verifier */ }
      return new PermissionDelegationVerifier.Delegated(actor,"same-key");
    });
    var body=json.writeValueAsBytes(Map.of("Arguments",Map.of("assetId",UUID.randomUUID())));
    request.setAttribute("ouf.requestStartNanos",System.nanoTime()-Duration.ofMillis(8250).toNanos());
    assertThatThrownBy(()->profile.profile(body,request)).isInstanceOf(DomainFailure.class);
    assertThat(worker.get(2,java.util.concurrent.TimeUnit.SECONDS).join(Duration.ofSeconds(2))).isTrue();
    verifyNoInteractions(files);
  }

  @Test void slowReceiptCannotUseAnotherFullWindow() {
    var request=new MockHttpServletRequest("POST","/api/internal/v1/onboarding/managed-file-mcp/profile");
    var receipts=mock(PermissionDelegationVerifier.class);
    var files=new ManagedFileMcpApi(receipts,null,json,null);
    when(receipts.verifyManagedFile(any(),any(),any(),any())).thenAnswer(call->{
      Thread.sleep(2000);
      throw new AssertionError("late receipt");
    });
    request.setAttribute("ouf.requestStartNanos",System.nanoTime()-Duration.ofMillis(8500).toNanos());
    assertThatThrownBy(()->files.profile(new byte[0],request))
        .isInstanceOfSatisfying(DomainFailure.class,failure->assertThat(failure.status().value()).isEqualTo(503));
  }

  private final ObjectMapper json=new ObjectMapper();

  @Test void readinessAndRecoveryHaveRoomForTheirGatewayWithinTheOuterOperation() throws Exception {
    var http=mock(HttpClient.class);
    String origin="https://gateway.example";
    var observed=new ArrayList<Duration>();
    when(http.send(any(),any())).thenAnswer(call->{
      observed.add(call.<HttpRequest>getArgument(0).timeout().orElseThrow());
      throw new java.net.http.HttpTimeoutException("fixture");
    });
    var reviews=mock(it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.class);
    var activation=new it.comune.trieste.ouf.onboarding.application.ManagedActivationCoordinator(reviews,json,origin);
    ReflectionTestUtils.setField(activation,"http",http);
    var id=UUID.randomUUID();
    when(reviews.claimActivation(any(),eq(id),any())).thenReturn(
        new it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.ActivationClaim(
            id,id,"source","hash",1,1,Map.of(),Map.of(),false,true));
    assertThatThrownBy(()->activation.activate(null,id,null,"session","Bearer fixture"))
        .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.properties()).containsEntry("retryable",true));
    when(http.sendAsync(any(),any())).thenAnswer(call->{
      observed.add(call.<HttpRequest>getArgument(0).timeout().orElseThrow());
      return java.util.concurrent.CompletableFuture.failedFuture(new HttpTimeoutException("fixture"));
    });
    var recovery=new RecoveryGateway(json,origin,http);
    assertThatThrownBy(()->recovery.get("fixture",RecoveryGateway.JOBS+"?limit=20"))
        .isInstanceOf(RecoveryGateway.Failure.class);
    assertThat(observed).containsExactly(Duration.ofSeconds(40),Duration.ofSeconds(65));
  }

  @Test void otherGatewayCallsAlsoReserveTheFiveSecondMargin() throws Exception {
    var http=mock(HttpClient.class);
    String origin="https://gateway.example";
    var observed=new ArrayList<Duration>();
    when(http.send(any(),any())).thenAnswer(call->{
      observed.add(call.<HttpRequest>getArgument(0).timeout().orElseThrow());
      throw new java.io.IOException();
    });
    var terms=new RowCsvTermGateway(http,json,java.net.URI.create(origin),"Bearer fixture");
    assertThatThrownBy(()->terms.command("create","key",json.createObjectNode()))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.application.RowCsvTermCommands.Refusal.class);
    var doubts=new CodelistDoubtsThsApi(null,json,null,origin);
    ReflectionTestUtils.setField(doubts,"http",http);
    ReflectionTestUtils.invokeMethod(doubts,"call","read",json.createObjectNode(),"fixture",Set.of(),java.util.function.Function.identity());
    assertThat(observed).containsExactly(Duration.ofSeconds(20),Duration.ofSeconds(25));
  }

  @Test void udpCallsAllowFiveSecondsBeyondTheGateway() throws Exception {
    var http=mock(HttpClient.class);
    var rows=new PublishedDataThsApi(null,null,json,"https://gateway.example");
    var preview=new OpenDataThsApi(null,null,null,json,"https://gateway.example");
    var token=new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,"fixture",Instant.now(),Instant.now().plusSeconds(120));
    var observed=new ArrayList<Duration>();
    when(http.send(any(),any())).thenAnswer(call->{
      observed.add(call.<HttpRequest>getArgument(0).timeout().orElseThrow());
      throw new IllegalStateException("stop before I/O");
    });
    for(var client:List.of(rows,preview)) ReflectionTestUtils.setField(client,"http",http);
    assertThatThrownBy(()->ReflectionTestUtils.invokeMethod(rows,"fetch",json.createObjectNode(),"Bearer fixture",new ByteArrayOutputStream()))
        .hasMessage("stop before I/O");
    assertThatThrownBy(()->ReflectionTestUtils.invokeMethod(preview,"fetch",json.createObjectNode(),token))
        .hasMessage("stop before I/O");
    assertThat(observed).containsExactly(Duration.ofSeconds(25),Duration.ofSeconds(25));
  }

  @ParameterizedTest
  @ValueSource(strings={"profile","preview","create","upload","review-prepare","review-read","prepare","read"})
  void timeSpentBeforeControllerEntryCounts(String operation) {
    boolean revision=Set.of("prepare","read").contains(operation);
    boolean slow=operation.startsWith("review-") || operation.equals("upload");
    var request=new MockHttpServletRequest("POST","/api/internal/v1/onboarding/"+
        (revision?"source-revision-mcp/":"managed-file-mcp/")+operation);
    request.setAttribute("ouf.requestStartNanos",System.nanoTime()-Duration.ofSeconds(slow?30:10).toNanos());
    var receipts=mock(PermissionDelegationVerifier.class);
    var files=new ManagedFileMcpApi(receipts,null,json,null);
    var reviews=new ManagedOnboardingReviewApi(receipts,null,json);
    var revisions=new SourceRevisionApi(receipts,null,json);
    var upload=new ManagedFileDelegatedUploadApi(receipts,null,null,null);
    byte[] body="{\"Arguments\":{}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThatThrownBy(()->{
      switch(operation) {
        case "profile" -> files.profile(body,request);
        case "preview" -> files.preview(body,request);
        case "create" -> files.create(body,request);
        case "upload" -> upload.upload(request);
        case "review-prepare" -> reviews.prepare(body,request);
        case "review-read" -> reviews.read(body,request);
        case "prepare" -> revisions.prepare(body,request);
        case "read" -> revisions.read(body,request);
        default -> throw new AssertionError();
      }
    }).isInstanceOfSatisfying(DomainFailure.class,failure->{
      assertThat(failure.status().value()).isEqualTo(503);
      assertThat(failure.properties()).containsEntry("retryable",true);
      assertThat(new ProblemHandler().domain(failure,request).getHeaders().getFirst("Retry-After")).isEqualTo("5");
    });
  }
}
