package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvTermCommands;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Flow;

/** In-memory HTTP peer. Replay the controller bytes without opening a socket. */
public final class SemanticVectorServer {
  private final ObjectMapper json=new ObjectMapper();
  public final Map<String,JsonNode> cases=new LinkedHashMap<>();
  public final Deque<String> queue=new ArrayDeque<>();
  public final RowCsvTermCommands.Gateway gateway;
  public String lose;

  static byte[] body(HttpRequest request) {
    var subscriber=HttpResponse.BodySubscribers.ofByteArray();
    request.bodyPublisher().get().subscribe(new Flow.Subscriber<ByteBuffer>() {
      public void onSubscribe(Flow.Subscription s){subscriber.onSubscribe(s);}
      public void onNext(ByteBuffer b){subscriber.onNext(List.of(b));}
      public void onError(Throwable t){subscriber.onError(t);}
      public void onComplete(){subscriber.onComplete();}
    });
    return subscriber.getBody().toCompletableFuture().join();
  }

  static Map<String,JsonNode> vectors() throws Exception {
    var json=new ObjectMapper();
    var cases=new LinkedHashMap<String,JsonNode>();
    try(var stream=SemanticVectorServer.class.getResourceAsStream("/review-batch/human-commands.json")) {
      var bytes=stream.readAllBytes();
      assertEquals("3a8fb5346e3fad8b5d05d07390457a6fd79af0eefe73764d2c77cb71204b173d",
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
      for(var c:json.readTree(bytes).required("cases")) cases.put(c.required("case").asText(),c);
      assertEquals(63,cases.size());
    }
    return cases;
  }

  public SemanticVectorServer() throws Exception {
    cases.putAll(vectors());
    var http=mock(HttpClient.class);
    gateway=new RowCsvTermGateway(http,json,URI.create("https://semantic.invalid"),"Bearer fixture");
    when(http.send(any(),any())).thenAnswer(call->{
      var request=call.<HttpRequest>getArgument(0);
      assertFalse(queue.isEmpty(),request.toString());
      String name=queue.remove();
      var c=Objects.requireNonNull(cases.get(name),name);
      assertEquals(c.get("method").asText(),request.method(),name);
      assertEquals("https://semantic.invalid"+c.get("route").asText(),request.uri().toString(),name);
      assertEquals(c.at("/headers/Idempotency-Key").textValue(),request.headers().firstValue("Idempotency-Key").orElse(null),name);
      if(request.bodyPublisher().isPresent()) {
        assertEquals(c.get("body"),json.readTree(body(request)),name);
      } else assertTrue(c.get("body").isNull());
      if(name.equals(lose)) {
        lose=null;
        throw new HttpTimeoutException("fixture");
      }
      var sink=call.<HttpResponse.BodyHandler<Void>>getArgument(1).apply(mock(HttpResponse.ResponseInfo.class));
      sink.onSubscribe(mock(Flow.Subscription.class));
      sink.onNext(List.of(ByteBuffer.wrap(json.writeValueAsBytes(c.required("response")))));
      sink.onComplete();
      var reply=mock(HttpResponse.class);
      when(reply.statusCode()).thenReturn(c.get("httpStatus").intValue());
      when(reply.headers()).thenReturn(HttpHeaders.of(Map.of(),(n,v)->true));
      return reply;
    });
  }
}
