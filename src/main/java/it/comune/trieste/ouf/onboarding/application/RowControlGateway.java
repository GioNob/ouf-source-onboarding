package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Private outbound only. May drain withdrawals even after admission has closed. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowControlGateway implements RowDelivery.Channel {
  record Key(String tenant,String source,String producer,String recipient,String operation) {}
  record Route(URI post,URI lookup,Path credential,String fingerprint,HttpClient http) {}
  private final Map<Key,Route> routes=new HashMap<>();
  private final RowDelivery delivery;
  private final Set<String> busy=ConcurrentHashMap.newKeySet();
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowControlGateway.class);

  RowControlGateway(JdbcClient db,SslBundles ssl,
      @Value("${ouf.onboarding.row-control.routes-file}") String file) throws IOException {
    delivery=new RowDelivery(db);
    ObjectNode profile;
    try (var in=Files.newInputStream(Path.of(file))) { profile=parse(in.readNBytes(MAX_BYTES+1)); }
    require(profile.size()==1 && profile.path("routes").isArray() && !profile.path("routes").isEmpty(),"ROW_ROUTE");
    var owners=new HashMap<String,String>();
    var clients=new HashMap<String,HttpClient>();
    var grants=new HashMap<String,String>();
    for (var item:profile.get("routes")) {
      require(item.isObject() && item.size()==10,"ROW_ROUTE");
      for (String field:List.of("tenant","sourceId","producer","recipient","operation","url","lookupUrl",
          "sslBundle","tokenFile","scope"))
        require(item.path(field).isTextual() && !item.path(field).asText().isBlank(),"ROW_ROUTE");
      String producer=item.get("producer").asText(),recipient=item.get("recipient").asText();
      String operation=item.get("operation").asText(),bundle=item.get("sslBundle").asText();
      require(Set.of("INGESTION_RUNTIME","UDP").contains(recipient)
          && ("AUTHORIZATION".equals(producer) && "MAPPING_READ".equals(operation)
          || "ONBOARDING".equals(producer) && Set.of("WITHDRAW","PUBLISH").contains(operation)),"ROW_ROUTE");
      Key key=new Key(item.get("tenant").asText(),item.get("sourceId").asText(),producer,recipient,operation);
      var token=Path.of(item.get("tokenFile").asText()).toAbsolutePath().normalize();
      var grant=canonical(JSON.createArrayNode().add(key.tenant).add(key.source).add(producer).add(recipient)
          .add(item.get("scope").asText()));
      require(grant.equals(grants.computeIfAbsent(token.toString(),unused->grant)),"ROW_SCOPE");
      for (var identity:List.of("tls:"+bundle,"token:"+token))
        require(producer.equals(owners.computeIfAbsent(identity,k->producer)),"ROW_IDENTITY");
      var http=clients.computeIfAbsent(bundle,name->{
        var tls=ssl.getBundle(name);
        require(tls.getStores().getKeyStore()!=null && tls.getStores().getTrustStore()!=null,"ROW_TLS");
        try {
          var store=tls.getStores().getKeyStore();
          int keys=0;
          for (String alias:Collections.list(store.aliases())) if (store.isKeyEntry(alias)) {
            var certificate=(java.security.cert.X509Certificate)store.getCertificate(alias);
            certificate.checkValidity();
            String publicKey=Base64.getEncoder().encodeToString(certificate.getPublicKey().getEncoded());
            require(producer.equals(owners.computeIfAbsent("key:"+publicKey,k->producer)),"ROW_IDENTITY");
            keys++;
          }
          require(keys==1,"ROW_TLS");
        } catch (java.security.GeneralSecurityException invalid) { throw new IllegalStateException("ROW_TLS"); }
        return HttpClient.newBuilder().sslContext(tls.createSslContext()).followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(4)).build();
      });
      var post=endpoint(item.get("url").asText());
      var lookup=endpoint(item.get("lookupUrl").asText());
      require(!post.equals(lookup) && routes.putIfAbsent(key,new Route(post,lookup,token,hash(item),http))==null,"ROW_ROUTE");
    }
    for (var key:routes.keySet()) {
      var other="UDP".equals(key.recipient)?"INGESTION_RUNTIME":"UDP";
      var route=routes.get(new Key(key.tenant,key.source,key.producer,other,key.operation));
      require(route!=null && !route.post.equals(routes.get(key).post) && !route.lookup.equals(routes.get(key).lookup),"ROW_ROUTE");
    }
  }

  void requireRoutes(String tenant,String source) {
    for (String recipient:List.of("INGESTION_RUNTIME","UDP")) {
      for (String operation:List.of("WITHDRAW","PUBLISH","MAPPING_READ")) {
        String owner="MAPPING_READ".equals(operation)?"AUTHORIZATION":"ONBOARDING";
        require(routes.containsKey(new Key(tenant,source,owner,recipient,operation)),"ROW_ROUTE");
      }
    }
  }

  private static URI endpoint(String url) {
    var uri=URI.create(url);
    require("https".equals(uri.getScheme()) && uri.getHost()!=null && uri.getRawQuery()==null
        && uri.getFragment()==null && uri.getUserInfo()==null && uri.normalize().equals(uri),"ROW_ROUTE");
    return uri;
  }

  @Scheduled(fixedDelayString="${ouf.onboarding.row-control.poll-ms:1000}")
  void poll() {
    for (String recipient:List.of("INGESTION_RUNTIME","UDP")) {
      if (busy.add(recipient)) Thread.startVirtualThread(()->{
        try { delivery.step(recipient,this); }
        catch (RuntimeException unavailable) { LOG.warn("ROW_DELIVERY_UNAVAILABLE recipient={}",recipient); }
        finally { busy.remove(recipient); }
      });
    }
  }

  private Route route(ObjectNode body,String recipient) {
    var key=new Key(body.required("tenant").asText(),body.required("sourceId").asText(),
        body.path("producer").asText("ONBOARDING"),recipient,body.path("operation").asText("WITHDRAW"));
    return Objects.requireNonNull(routes.get(key));
  }

  @Override public String fingerprint(ObjectNode body,String recipient) { return route(body,recipient).fingerprint; }

  @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
    var route=route(body,recipient);
    String id=body.required("eventId").asText();
    var payload=reconcile ? JSON.createObjectNode().put("eventId",id).put("bodyHash",hash(body))
        .put("tenant",body.required("tenant").asText()).put("sourceId",body.required("sourceId").asText()) : body;
    try {
      String token;
      try (var stream=Files.newInputStream(route.credential)) {
        byte[] raw=stream.readNBytes(16385);
        token=new String(raw,StandardCharsets.US_ASCII).strip();
        require(raw.length<=16384 && token.matches("[A-Za-z0-9._~+/-]+=*"),"ROW_CREDENTIAL");
      }
      var request=HttpRequest.newBuilder(reconcile?route.lookup:route.post).timeout(Duration.ofSeconds(12))
          .header("Accept","application/json").header("Content-Type","application/json")
          .header("Authorization","Bearer "+token).header("Idempotency-Key",id)
          .POST(HttpRequest.BodyPublishers.ofString(canonical(payload))).build();
      var response=route.http.send(request,HttpResponse.BodyHandlers.ofInputStream());
      try (var in=response.body()) {
        require(response.sslSession().map(s->s.getLocalCertificates()).filter(c->c.length>0).isPresent(),"ROW_TLS");
        int status=response.statusCode();
        if (Set.of(408,429,502,503,504).contains(status)) {
          var retry=response.headers().allValues("Retry-After");
          require(retry.size()<=1,"ROW_RETRY");
          throw new RowDelivery.Transient(ManagedActivationCoordinator.retryAfter(retry.isEmpty()?"":retry.getFirst()));
        }
        require(status==200,"ROW_RESPONSE");
        var read=CompletableFuture.supplyAsync(()->{
          try { return in.readNBytes(4097); } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        var bytes=read.get(8,TimeUnit.SECONDS);
        require(bytes.length<=4096,"ROW_RESPONSE");
        return parse(bytes);
      }
    } catch (ConnectException | HttpTimeoutException | TimeoutException timeout) {
      throw new RowDelivery.Transient(0);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("ROW_CANCELLED");
    } catch (IOException | ExecutionException invalid) {
      throw new IllegalStateException("ROW_UNVERIFIED");
    }
  }
}
