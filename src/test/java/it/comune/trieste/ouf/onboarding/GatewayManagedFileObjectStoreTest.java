package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import it.comune.trieste.ouf.onboarding.application.GatewayManagedFileObjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import it.comune.trieste.ouf.onboarding.application.ManagedFileObjectReadFailure;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpResponse;
import java.time.*;
import java.util.concurrent.atomic.AtomicInteger;

class GatewayManagedFileObjectStoreTest {
  @Test void forbiddenStopsBeforeReadingBodyAndReturnsTypedPermanentEvidence(@TempDir Path tmp)throws Exception{
    Path token=tmp.resolve("token");Files.writeString(token,"synthetic");var builder=RestClient.builder();var server=MockRestServiceServer.bindTo(builder).build();
    var reads=new AtomicInteger();var body=new java.io.InputStream(){public int read(){reads.incrementAndGet();throw new AssertionError("forbidden body must not be read");}};
    server.expect(requestTo("https://gateway.test/internal/object-storage/v1/content?ref=object://staging/a.csv"))
        .andRespond(request->new MockClientHttpResponse(body,HttpStatus.FORBIDDEN));
    var store=new GatewayManagedFileObjectStore(builder,"https://gateway.test","/internal/object-storage/v1/content",token);
    assertThatThrownBy(()->store.read("object://staging/a.csv",1)).isInstanceOfSatisfying(ManagedFileObjectReadFailure.class,f->{
      assertThat(f.retryable()).isFalse();assertThat(f.getMessage()).isEqualTo("Gateway object read failed with status 403");});
    assertThat(reads).hasValue(0);server.verify();
  }
  @Test void transientHttpIsExplicitAndRetryAfterIsBoundedAndNotLeaked(){
    Instant now=Instant.parse("2026-10-27T00:00:00Z");
    for(int status:new int[]{408,425,429,500,502,503,504,507,599})assertThat(ManagedFileObjectReadFailure.http(status,"120",now).retryAfter()).isEqualTo(Duration.ofSeconds(120));
    assertThat(ManagedFileObjectReadFailure.http(503,"Tue, 27 Oct 2026 00:03:00 GMT",now).retryAfter()).isEqualTo(Duration.ofMinutes(3));
    for(var asked:java.util.Map.of("PRIVATE_TOKEN_CANARY",0,"999999",999999,"2678401",2678400,"99999999999999999999",2678400,"-5",0,
        "Mon, 26 Oct 2026 00:00:00 GMT",0).entrySet()){
      var failure=ManagedFileObjectReadFailure.http(503,asked.getKey(),now);
      assertThat(failure.retryable()).as(asked.getKey()).isTrue();
      assertThat(failure.retryAfter()).as(asked.getKey()).isEqualTo(Duration.ofSeconds(asked.getValue()));
      assertThat(failure.getMessage()).doesNotContain(asked.getKey());
    }
    for(int status:new int[]{400,401,403,404,409,422,499,600})assertThat(ManagedFileObjectReadFailure.http(status,null,now).retryable()).isFalse();
  }
  @Test void connectionLostDuringBodyIsRetryableAndTheNextReadCanFinish(@TempDir Path tmp)throws Exception{
    var token=Files.writeString(tmp.resolve("token"),"fixture");
    var builder=RestClient.builder();
    var server=MockRestServiceServer.bindTo(builder).build();
    var uri="https://gateway.test/content?ref=object://fixture";
    for(int code:new int[]{500,507}) server.expect(requestTo(uri)).andRespond(request->
        new MockClientHttpResponse(new byte[0],code));
    server.expect(requestTo(uri)).andRespond(request->new MockClientHttpResponse(new java.io.InputStream(){
      public int read()throws java.io.IOException{throw new java.net.SocketException();}
    },HttpStatus.OK));
    server.expect(requestTo(uri)).andRespond(request->{
      var reply=new MockClientHttpResponse(new byte[]{1},200);
      reply.getHeaders().setContentLength(2);
      return reply;
    });
    server.expect(requestTo(uri)).andRespond(withSuccess(new byte[]{1,2},MediaType.APPLICATION_OCTET_STREAM));
    var store=new GatewayManagedFileObjectStore(builder,"https://gateway.test","/content",token);
    for(int i=0;i<4;i++)assertThatThrownBy(()->store.read("object://fixture",2))
        .isInstanceOfSatisfying(ManagedFileObjectReadFailure.class,f->assertThat(f.retryable()).isTrue());
    assertThat(store.read("object://fixture",2)).containsExactly(1,2);
    server.verify();
  }
  @Test void readsStagedContentOnlyThroughTheConfiguredGatewayRoute(@TempDir Path tmp)throws Exception{Path token=tmp.resolve("token");Files.writeString(token,"first-token\n");RestClient.Builder builder=RestClient.builder();MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();byte[] expected="id,name\n1,A\n".getBytes();server.expect(requestTo("https://gateway.test/internal/object-storage/v1/content?ref=object://staging/a.csv")).andExpect(header("Authorization","Bearer first-token")).andRespond(withSuccess(expected,MediaType.APPLICATION_OCTET_STREAM));var store=new GatewayManagedFileObjectStore(builder,"https://gateway.test","/internal/object-storage/v1/content",token);assertThat(store.read("object://staging/a.csv",expected.length)).isEqualTo(expected);server.verify();}

  @Test void rejectsResponsesLargerThanTheRegisteredObject(@TempDir Path tmp)throws Exception{Path token=tmp.resolve("token");Files.writeString(token,"token");RestClient.Builder builder=RestClient.builder();MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();server.expect(requestTo("https://gateway.test/internal/object-storage/v1/content?ref=object://staging/a.csv")).andRespond(withSuccess("too-large".getBytes(),MediaType.APPLICATION_OCTET_STREAM));var store=new GatewayManagedFileObjectStore(builder,"https://gateway.test","/internal/object-storage/v1/content",token);assertThatThrownBy(()->store.read("object://staging/a.csv",3)).hasMessageContaining("registered size");server.verify();}

  @Test void readsRenewedTokenForEachRequest(@TempDir Path tmp)throws Exception{Path token=tmp.resolve("token");Files.writeString(token,"before");RestClient.Builder builder=RestClient.builder();MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();String uri="https://gateway.test/internal/object-storage/v1/content?ref=object://staging/a.csv";server.expect(requestTo(uri)).andExpect(header("Authorization","Bearer before")).andRespond(withSuccess("x".getBytes(),MediaType.APPLICATION_OCTET_STREAM));server.expect(requestTo(uri)).andExpect(header("Authorization","Bearer after")).andRespond(withSuccess("x".getBytes(),MediaType.APPLICATION_OCTET_STREAM));var store=new GatewayManagedFileObjectStore(builder,"https://gateway.test","/internal/object-storage/v1/content",token);assertThat(store.read("object://staging/a.csv",1)).hasSize(1);Files.writeString(token,"after");assertThat(store.read("object://staging/a.csv",1)).hasSize(1);server.verify();}
}
