package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ssl.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.*;

/** The optional question to UDP about an original, beside the fourteen routes of the loads. */
class RowCustodyRouteTest {
  private static final String TENANT="ente-esempio";
  @TempDir Path dir;
  private final AuthorizationPolicyRegistry policies=mock(AuthorizationPolicyRegistry.class);
  private final RowCsvPractice practice=mock(RowCsvPractice.class);
  private final JdbcClient database=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
  private Consumer<String> withoutRoutes=content->{};
  private KeyPair keys;
  private java.security.cert.X509Certificate workload;
  private Consumer<SslBundle> refresh;
  private String thumbprint;

  @BeforeEach void identity() throws Exception {
    keys=KeyPairGenerator.getInstance("RSA").generateKeyPair();
    Files.write(dir.resolve("issuer"),Base64.getEncoder().encode(keys.getPublic().getEncoded()));
  }

  private Runnable beforeStart=()->{};
  /** What happens at the first uses of the key store, as when its file is not there. */
  private final Deque<RuntimeException> keyStore=new ArrayDeque<>();

  private RowControlGateway gateway(Consumer<ArrayNode> change) throws Exception {
    var profile=parse(Files.readAllBytes(Path.of("contracts/row-control-routes.example.json")));
    var routes=(ArrayNode)profile.get("routes");
    change.accept(routes);
    for(var item:routes) {
      var route=(com.fasterxml.jackson.databind.node.ObjectNode)item;
      var token=token(route.get("clientId").asText(),route.get("scope").asText(),null);
      var name=route.get("tokenFile").asText();
      route.put("tokenFile",Files.writeString(dir.resolve(name.substring(name.lastIndexOf('/')+1)),token).toString());
    }
    var ssl=mock(SslBundles.class);
    for(String name:List.of("onboarding-mtls","authorization-mtls")) {
      var tls=mock(SslBundle.class,RETURNS_DEEP_STUBS);
      when(ssl.getBundle(name)).thenReturn(tls);
      var stores=tls.getStores();
      var store=stores.getKeyStore();
      doAnswer(call->{ if(!keyStore.isEmpty()) throw keyStore.pop(); return store; }).when(stores).getKeyStore();
      when(store.aliases()).thenAnswer(call->Collections.enumeration(List.of(name)));
      when(store.isKeyEntry(name)).thenReturn(true);
      var certificate=mock(java.security.cert.X509Certificate.class,RETURNS_DEEP_STUBS);
      when(certificate.getSubjectAlternativeNames()).thenReturn(null);
      when(certificate.getExtendedKeyUsage()).thenReturn(null);
      when(certificate.getPublicKey().getEncoded()).thenReturn(name.getBytes(StandardCharsets.UTF_8));
      when(certificate.getEncoded()).thenReturn(name.getBytes(StandardCharsets.UTF_8));
      if("onboarding-mtls".equals(name)) {
        doAnswer(call->{ refresh=call.getArgument(1); return null; }).when(ssl).addBundleUpdateHandler(eq(name),any());
        when(store.getCertificateChain(name)).thenAnswer(call->new java.security.cert.Certificate[]{workload==null?certificate:workload});
      } else when(store.getCertificateChain(name)).thenReturn(new java.security.cert.Certificate[]{certificate});
      when(tls.getManagers().getTrustManagers()).thenReturn(new javax.net.ssl.TrustManager[]{mock(javax.net.ssl.X509TrustManager.class)});
      when(tls.createSslContext()).thenReturn(javax.net.ssl.SSLContext.getDefault());
    }
    var db=database;
    var query=mock(JdbcClient.StatementSpec.class,RETURNS_DEEP_STUBS);
    when(db.sql(anyString())).thenReturn(query);
    when(query.param(anyString(),any())).thenReturn(query);
    when(query.query(Boolean.class).single()).thenReturn(true);
    when(query.query(String.class).single()).thenReturn("policy");
    when(query.query(String.class).optional()).thenReturn(Optional.of("policy"));
    beforeStart.run();
    Files.writeString(dir.resolve("routes"),canonical(profile));
    withoutRoutes.accept(canonical(profile));
    var out=new RowControlGateway(db,ssl,"https://issuer.invalid","test",dir.resolve("issuer").toString(),
        dir.resolve("routes").toString());
    var tx=mock(TransactionTemplate.class);
    when(tx.execute(any())).thenAnswer(call->call.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    Map.of("transactions",provider(tx),"policies",provider(policies),"practices",provider(practice))
        .forEach((name,value)->ReflectionTestUtils.setField(out,name,value));
    return out;
  }

  @Test void renewalKeepsCsvBindingAndWaitsForTheReplacementToken() throws Exception {
    workload=it.comune.trieste.ouf.onboarding.api.RowAuthorityApiTest.certificate("primo");
    var gateway=gateway(routes->{});
    var before=gateway.rehearsalProfile(TENANT,"csv-1").binding();
    var key=new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP","CHECK");
    var old=(RowControlGateway.Route)installed(gateway,"routes").get(key);
    var digest=java.security.MessageDigest.getInstance("SHA-256");
    thumbprint=Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(workload.getEncoded()));
    Files.writeString(old.credential(),token(old.client(),old.scope(),key.source()));
    workload=it.comune.trieste.ouf.onboarding.api.RowAuthorityApiTest.certificate("rinnovato");
    refresh.accept(null);
    assertThat(gateway.rehearsalProfile(TENANT,"csv-1").binding()).isEqualTo(before);
    var renewed=gateway.workloadHttp(TENANT,old.client(),null,null);
    refresh.accept(null);
    assertThat(gateway.workloadHttp(TENANT,old.client(),null,null)).isNotSameAs(renewed);
    var routes=installed(gateway,"routes");
    var current=(RowControlGateway.Route)routes.get(key);
    assertThat(current.http()).isNotSameAs(old.http());
    var client=mock(java.net.http.HttpClient.class);
    var direct=new RowControlGateway.Route(current.post(),current.exchange(),current.lookup(),current.credential(),
        current.fingerprint(),client,key,current.client(),current.scope(),false);
    @SuppressWarnings("unchecked") var writable=(Map<RowControlGateway.Key,RowControlGateway.Route>)routes;
    writable.put(key,direct);
    org.assertj.core.api.ThrowableAssert.ThrowingCallable send=()->ReflectionTestUtils.invokeMethod(gateway,"send",
        direct,direct.post(),null,JSON.createObjectNode(),4096,4096,(java.util.function.BooleanSupplier)()->true);
    assertThatThrownBy(send).isInstanceOf(RowDelivery.Transient.class);
    verifyNoInteractions(client);
    thumbprint=Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(workload.getEncoded()));
    Files.writeString(current.credential(),token(current.client(),current.scope(),key.source()));
    var response=mock(java.net.http.HttpResponse.class);
    var session=mock(javax.net.ssl.SSLSession.class);
    when(session.getLocalCertificates()).thenReturn(new java.security.cert.Certificate[]{workload});
    when(response.sslSession()).thenReturn(Optional.of(session));
    when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of("Cache-Control",List.of("no-store")),(k,v)->true));
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn(new java.io.ByteArrayInputStream("{}".getBytes(StandardCharsets.US_ASCII)));
    doThrow(new javax.net.ssl.SSLHandshakeException("rotation")).doReturn(response).when(client).send(any(),any());
    assertThatThrownBy(send).isInstanceOf(RowDelivery.Transient.class);
    assertThatCode(send).doesNotThrowAnyException();
    verify(client,times(2)).send(any(),any());
    workload=it.comune.trieste.ouf.onboarding.api.RowAuthorityApiTest.certificate("altro-ruolo");
    refresh.accept(null);
    assertThatThrownBy(()->gateway.rehearsalProfile(TENANT,"csv-1")).isInstanceOf(DomainFailure.class);
  }

  // The Gateway serves the doubts only on its private host and only to the certificate of Onboarding.
  @Test void doubtsOfAPersonUseTheCertifiedChannelOfTheRules() throws Exception {
    var gateway=gateway(routes->{});
    var request=java.net.http.HttpRequest.newBuilder().header("Authorization","Bearer persona")
        .POST(java.net.http.HttpRequest.BodyPublishers.noBody());
    ReflectionTestUtils.setField(gateway,"references",true);
    assertThatThrownBy(()->gateway.doubts(TENANT,false,request,null)).isInstanceOf(SecurityException.class);
    var client=mock(java.net.http.HttpClient.class);
    var key=new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP",RowControlGateway.REFERENCES);
    var base=java.net.URI.create("https://privato.invalid:8443/api/internal/v1/udp/row-model/onboarding/references");
    @SuppressWarnings("unchecked") var routes=(Map<RowControlGateway.Key,RowControlGateway.Route>)installed(gateway,"routes");
    routes.put(key,new RowControlGateway.Route(base,null,null,null,"",client,key,"client","scope"));
    var sent=org.mockito.ArgumentCaptor.forClass(java.net.http.HttpRequest.class);
    for(boolean write:List.of(false,true)) new ReferenceDoubtsChannel(gateway).send(TENANT,write,request,null);
    verify(client,times(2)).send(sent.capture(),any());
    assertThat(sent.getAllValues()).extracting(r->r.uri().toString()).containsExactly(
        "https://privato.invalid:8443/api/udp/v1/governance/references/doubts/read",
        "https://privato.invalid:8443/api/udp/v1/governance/references/doubts/decide");
    assertThat(sent.getValue().headers().allValues("Authorization")).containsExactly("Bearer persona");
    assertThatThrownBy(()->gateway.doubts("altro-ente",false,request,null)).isInstanceOf(SecurityException.class);
    ReflectionTestUtils.setField(gateway,"references",false);
    assertThatThrownBy(()->gateway.doubts(TENANT,false,request,null)).isInstanceOf(SecurityException.class);
  }

  @Test void disabledRouteIsIgnoredEvenIfTheOptionalProfileRemains() throws Exception {
    var before=gateway(routes->{}).rehearsalProfile(TENANT,"csv-1");
    var off=gateway(routes->routes.add(((com.fasterxml.jackson.databind.node.ObjectNode)routes.get(0)).deepCopy().put("operation","OPEN_DATA")));
    assertThat(off.rehearsalProfile(TENANT,"csv-1").binding()).isEqualTo(before.binding());
    assertThatThrownBy(()->off.openData(JSON.createObjectNode().put("tenant",TENANT).put("sourceId","csv-1"),
        true,()->true)).isInstanceOf(SecurityException.class);
  }

  private String token(String client,String scope,String source) throws Exception {
    var claims=new JWTClaimsSet.Builder().issuer("https://issuer.invalid").audience("test").expirationTime(Date.from(Instant.now().plusSeconds(300)))
        .issueTime(new Date()).subject("service").jwtID(UUID.randomUUID().toString())
        .claim("acr","1").claim("ouf_actor_type","SERVICE").claim("tenant_id",TENANT).claim("scope",scope)
        .claim("azp",client).claim("source_id",source)
        .claim("cnf",thumbprint==null?null:Map.of("x5t#S256",thumbprint)).build();
    var token=new SignedJWT(new JWSHeader(JWSAlgorithm.RS256),claims);
    token.sign(new RSASSASigner(keys.getPrivate()));
    return token.serialize();
  }

  @SuppressWarnings("unchecked") private static <T> ObjectProvider<T> provider(T value) {
    var out=(ObjectProvider<T>)mock(ObjectProvider.class);
    when(out.getObject()).thenReturn(value);
    when(out.getIfAvailable()).thenReturn(value);
    return out;
  }

  private static Map<?,?> installed(RowControlGateway gateway,String part) {
    var all=((Configured<?>)Objects.requireNonNull(ReflectionTestUtils.getField(gateway,"installed"))).get();
    return ReflectionTestUtils.invokeMethod(all,part);
  }

  private static void remove(ArrayNode routes,String operation) {
    for(int n=routes.size()-1;n>=0;n--) if(operation.equals(routes.get(n).get("operation").asText())) {
      routes.remove(n);
      return;
    }
  }

  @Test void itIsOptionalAndDoesNotChangeTheBindingOfTheLoads() throws Exception {
    var without=gateway(routes->remove(routes,"CUSTODY")).rehearsalProfile(TENANT,"csv-1");
    var with=gateway(routes->{}).rehearsalProfile(TENANT,"csv-1");
    assertThat(with.binding()).isEqualTo(without.binding());
    // It never stands in for one of the fourteen.
    assertThatThrownBy(()->gateway(routes->remove(routes,"HEAD")).rehearsalProfile(TENANT,"csv-1")).hasMessageContaining("14 rotte");
  }

  @Test void itGoesOnlyFromOnboardingToUdpOnItsOwnPath() {
    var url=java.net.URI.create("https://gateway.invalid/api/internal/v1/lake/original-custody");
    String scope="ouf.udp.original-custody.read";
    RowControlGateway.validate(new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP","CUSTODY"),url,null,scope);
    for(var key:List.of(new RowControlGateway.Key(TENANT,"$CSV","AUTHORIZATION","UDP","CUSTODY"),
        new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","INGESTION_RUNTIME","CUSTODY")))
      assertThatThrownBy(()->RowControlGateway.validate(key,url,null,scope)).isInstanceOf(IllegalArgumentException.class);
    var key=new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP","CUSTODY");
    assertThatThrownBy(()->RowControlGateway.validate(key,java.net.URI.create(url.toString().replace("/lake/","/udp/lake/")),null,scope))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->gateway(routes->((com.fasterxml.jackson.databind.node.ObjectNode)routes.get(routes.size()-1))
        .put("sourceId","api-1")).rehearsalProfile(TENANT,"csv-1")).isInstanceOfSatisfying(DomainFailure.class,
        f->assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_INVALID"));
  }

  /** The practice may be finished or revoked: the question needs its own permission, not a load that is still approved. */
  @Test void itNeedsAnOrdinaryPermissionAndNoLoad() throws Exception {
    var gateway=gateway(routes->{});
    // The host does not exist: the request passed every check and was sent.
    assertThatThrownBy(()->ask(gateway)).isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,
        f->assertThat(f.code()).isEqualTo("SOURCE_UNAVAILABLE"));
    verify(policies).requireUdpRead(argThat(actor->actor.scopes().equals(Set.of("ouf.udp.original-custody.read"))),
        eq("csv-1"),eq("ouf.udp.original-custody.read"));
    verify(policies,never()).requireExecution(any(),any(),any());
    verifyNoInteractions(practice);
    doThrow(new SecurityException()).when(policies).requireUdpRead(any(),any(),any());
    assertThatThrownBy(()->ask(gateway)).isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,
        f->assertThat(f.code()).isEqualTo("SOURCE_ADMISSION_DENIED"));
  }

  @Test void periodicHttpRetriesTheIdenticalRequestEvenWithBadHints() throws Exception {
    var gateway=gateway(routes->{});
    var routes=installed(gateway,"routes");
    var template=new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP","CHECK");
    var route=(RowControlGateway.Route)routes.get(template);
    var client=mock(java.net.http.HttpClient.class);
    var session=mock(javax.net.ssl.SSLSession.class);
    when(session.getLocalCertificates()).thenReturn(new java.security.cert.Certificate[]{mock(java.security.cert.X509Certificate.class)});
    var file=Files.writeString(dir.resolve("periodic"),token(route.client(),route.scope(),"source"));
    var query=JSON.createObjectNode().put("sourceId","source");
    for(String operation:List.of("HEAD","INSTALLED")) {
      var key=new RowControlGateway.Key(TENANT,"source","ONBOARDING","UDP",operation);
      var direct=new RowControlGateway.Route(route.post(),route.exchange(),route.lookup(),file,route.fingerprint(),
          client,key,route.client(),route.scope(),false);
      var response=mock(java.net.http.HttpResponse.class);
      doReturn(response).when(client).send(any(),any());
      when(response.sslSession()).thenReturn(Optional.of(session));
      when(response.body()).thenAnswer(call->new java.io.ByteArrayInputStream(canonical(query).getBytes(StandardCharsets.UTF_8)));
      java.util.function.Supplier<Object> send=()->ReflectionTestUtils.invokeMethod(gateway,"send",direct,direct.post(),
          null,query,4096,4096,(java.util.function.BooleanSupplier)()->true);
      for(int code:List.of(500,501,503,599)) for(var hints:List.of(List.<String>of(),List.of("later"),List.of("2","6"))) {
        when(response.statusCode()).thenReturn(code);
        when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of("Retry-After",hints),(k,v)->true));
        assertThatThrownBy(send::get).isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,f->{
          assertThat(f.transientFailure()).isTrue();
          assertThat(f.httpStatus()).isEqualTo(code);
        });
      }
      when(response.statusCode()).thenReturn(200);
      assertThat(send.get()).isEqualTo(query);
      verify(client,atLeastOnce()).send(argThat(request->request.timeout().orElseThrow().equals(java.time.Duration.ofSeconds(40))),any());
    }
  }

  /** The files of the identity provider may arrive after the service: what needs them waits and goes on by itself. */
  @Test void theServiceStartsWithoutTheKeyAndTheTokens() throws Exception {
    beforeStart=()->{
      for(var file:dir.toFile().listFiles()) assertThat(file.delete()).isTrue();
    };
    var gateway=gateway(routes->{});
    var routes=installed(gateway,"routes");
    var key=new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP","CHECK");
    var route=(RowControlGateway.Route)routes.get(key);
    var client=mock(java.net.http.HttpClient.class);
    var direct=new RowControlGateway.Route(route.post(),route.exchange(),route.lookup(),route.credential(),route.fingerprint(),
        client,key,route.client(),route.scope(),false);
    for(String id:Arrays.asList(null,"an-id")) {
      Files.deleteIfExists(dir.resolve("issuer"));
      Files.deleteIfExists(route.credential());
      org.assertj.core.api.ThrowableAssert.ThrowingCallable send=()->ReflectionTestUtils.invokeMethod(gateway,"send",direct,direct.post(),
          id,JSON.createObjectNode(),4096,4096,(java.util.function.BooleanSupplier)()->true);
      assertThatThrownBy(send).isInstanceOf(RowDelivery.Transient.class);
      Files.writeString(route.credential(),token(route.client(),route.scope(),key.source()));
      assertThatThrownBy(send).isInstanceOf(RowDelivery.Transient.class);
      verifyNoInteractions(client);
      Files.write(dir.resolve("issuer"),Base64.getEncoder().encode(keys.getPublic().getEncoded()));
      doThrow(new java.net.ConnectException()).when(client).send(any(),any());
      assertThatThrownBy(send).isInstanceOf(RowDelivery.Transient.class);
      verify(client).send(any(),any());
      reset(client);
    }
  }

  /** Without its routes the service starts. What needs them waits, and nothing is taken from the queues. */
  @Test void theRoutesMayArriveAfterTheService() throws Exception {
    var file=dir.resolve("routes");
    var kept=new String[1];
    withoutRoutes=content->{
      kept[0]=content;
      try { Files.delete(file); } catch(java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    };
    var gateway=gateway(routes->{});
    var body=JSON.createObjectNode().put("tenant",TENANT).put("sourceId","csv-1");
    for(org.assertj.core.api.ThrowableAssert.ThrowingCallable use:List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
        ()->gateway.rehearsalProfile(TENANT,"csv-1"),()->gateway.client(TENANT,"ONBOARDING"),()->ask(gateway),
        ()->gateway.fingerprint(body,"UDP")))
      assertThatThrownBy(use).isInstanceOfSatisfying(DomainFailure.class,RowCustodyRouteTest::waits);
    clearInvocations(database);
    gateway.poll();
    verifyNoInteractions(database);
    for(String wrong:List.of("{","{\"routes\":[]}",kept[0].replace("\"scope\"","\"SENTINEL\""))) {
      Files.writeString(file,wrong);
      assertThatThrownBy(()->gateway.rehearsalProfile(TENANT,"csv-1")).isInstanceOfSatisfying(DomainFailure.class,f->{
        assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_INVALID");
        assertThat(f.status().value()).isEqualTo(500);
        assertThat(f.toString()).doesNotContain("SENTINEL",dir.toString());
      });
    }
    Files.writeString(file,kept[0]);
    assertThat(gateway.rehearsalProfile(TENANT,"csv-1").binding()).isNotNull();
    assertThat(gateway.client(TENANT,"ONBOARDING")).isEqualTo("onboarding-example");
  }

  @Test void aMissingClientCertificateIsAWaitAndAWrongOneIsAnError() throws Exception {
    keyStore.add(new IllegalStateException("SENTINEL",new java.io.UncheckedIOException(new java.io.FileNotFoundException("SENTINEL"))));
    keyStore.add(new IllegalStateException("SENTINEL"));
    var gateway=gateway(routes->{});
    assertThatThrownBy(()->gateway.rehearsalProfile(TENANT,"csv-1")).isInstanceOfSatisfying(DomainFailure.class,RowCustodyRouteTest::waits);
    assertThatThrownBy(()->gateway.rehearsalProfile(TENANT,"csv-1")).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_INVALID");
      assertThat(f.toString()).doesNotContain("SENTINEL");
    });
    assertThat(gateway.rehearsalProfile(TENANT,"csv-1").binding()).isNotNull();
  }

  private static void waits(DomainFailure failure) {
    assertThat(failure.status().value()).isEqualTo(503);
    assertThat(failure.code()).isEqualTo("ONB_CONFIGURATION_WAIT");
    assertThat(failure.properties()).containsEntry("retryable",true).containsEntry("retryAfter",60);
    assertThat(RowRetry.definitive(failure)).isFalse();
    assertThat(RowRetry.reason(failure)).isEqualTo("SERVICE");
  }

  /** The identity provider replaces the tokens while this service reads its routes. */
  @Test void aRotationDuringTheStartIsNotAWrongConfiguration() throws Exception {
    var going=new java.util.concurrent.atomic.AtomicBoolean(true);
    var rotation=new Thread[3];
    for(int n=0;n<rotation.length;n++) {
      var away=dir.resolve("away-"+n);
      rotation[n]=new Thread(()->{
        while(going.get()) for(var file:Objects.requireNonNull(dir.toFile().listFiles((d,name)->name.startsWith("ouf."))))
          try {
            Files.move(file.toPath(),away,StandardCopyOption.REPLACE_EXISTING);
            Files.move(away,file.toPath(),StandardCopyOption.REPLACE_EXISTING);
          } catch(java.io.IOException other) { /* another rotation holds it */ }
      });
    }
    beforeStart=()->{ if(!rotation[0].isAlive()) for(var thread:rotation) thread.start(); };
    try {
      for(int start=0;start<60;start++) {
        var gateway=gateway(routes->{});
        assertThat(gateway.rehearsalProfile(TENANT,"csv-1").binding()).as("start "+start).isNotNull();
      }
    } finally {
      going.set(false);
      for(var thread:rotation) thread.join();
    }
  }

  /** Only the refusal of a document that carries the rows of the file concerns its size. */
  @Test void aRefusalForSizeIsDefinitiveOnlyForADocumentWithTheRows() throws Exception {
    var gateway=gateway(routes->{});
    var routes=installed(gateway,"routes");
    var key=new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP","CHECK");
    var route=(RowControlGateway.Route)routes.get(key);
    var client=mock(java.net.http.HttpClient.class);
    var answer=mock(java.net.http.HttpResponse.class,RETURNS_DEEP_STUBS);
    var certificates=installed(gateway,"certificates");
    var session=mock(javax.net.ssl.SSLSession.class);
    when(session.getLocalCertificates()).thenReturn(new java.security.cert.Certificate[]{(java.security.cert.Certificate)certificates.get(key)});
    when(answer.sslSession()).thenReturn(Optional.of(session));
    when(answer.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of(),(name,value)->true));
    when(answer.statusCode()).thenReturn(413);
    when(answer.body()).thenAnswer(call->new java.io.ByteArrayInputStream(new byte[0]));
    doReturn(answer).when(client).send(any(),any());
    var credential=Files.writeString(dir.resolve("direct"),token(route.client(),route.scope(),key.source()));
    var direct=new RowControlGateway.Route(route.post(),route.exchange(),route.lookup(),credential,route.fingerprint(),
        client,key,route.client(),route.scope(),false);
    var rows=JSON.createObjectNode();
    rows.putObject("asset").putArray("rowHashes").add("sha256:0");
    java.util.function.BiFunction<com.fasterxml.jackson.databind.node.ObjectNode,Integer,Throwable> sent=(body,limit)->catchThrowable(()->
        ReflectionTestUtils.invokeMethod(gateway,"send",direct,direct.post(),null,body,limit,4096,(java.util.function.BooleanSupplier)()->true));
    assertThat(sent.apply(rows,65536)).isInstanceOfSatisfying(RuntimeException.class,f->assertThat(RowRetry.closes(f)).isTrue());
    assertThat(sent.apply(JSON.createObjectNode().put("sourceId","csv-1"),65536))
        .isInstanceOfSatisfying(SourceApiFetchPort.Failure.class,f->assertThat(RowRetry.closes(f)).isFalse());
    // Our own limit, before any request.
    clearInvocations(client);
    assertThat(sent.apply(rows,8)).isInstanceOfSatisfying(RuntimeException.class,f->assertThat(RowRetry.closes(f)).isTrue());
    verifyNoInteractions(client);
  }

  private com.fasterxml.jackson.databind.node.ObjectNode versionRoute() throws Exception {
    var enabled=parse(Files.readAllBytes(Path.of("contracts/row-control-routes.csv-version.example.json")));
    for(var route:enabled.get("routes"))
      if("CSV_VERSION".equals(route.path("operation").asText()))
        return (com.fasterxml.jackson.databind.node.ObjectNode)route;
    throw new AssertionError("Missing CSV_VERSION");
  }

  @Test void csvVersionRouteContract() throws Exception {
    var version=versionRoute();
    var baseline=gateway(routes->{}).rehearsalProfile(TENANT,"csv-1").binding();
    assertThat(gateway(routes->routes.add(version.deepCopy())).rehearsalProfile(TENANT,"csv-1").binding())
        .isEqualTo(baseline);
    for(Consumer<ArrayNode> invalid:List.<Consumer<ArrayNode>>of(
        routes->routes.add(version.deepCopy()).add(version.deepCopy()),
        routes->routes.add(version.deepCopy()).add(version.deepCopy().put("tokenFile","/run/other")),
        routes->routes.add(version.deepCopy().put("scope","ouf.ingestion.mapping.check")),
        routes->routes.add(version.deepCopy().put("recipient","INGESTION_RUNTIME")),
        routes->routes.add(version.deepCopy().put("tokenFile","/run/credentials/onboarding/ouf.udp.mapping.check"))))
      assertThatThrownBy(()->gateway(invalid).rehearsalProfile(TENANT,"csv-1"))
          .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_INVALID"));
  }

  /** The comparison of a version: the same permission as the check of a candidate, no approval yet, outside the binding. */
  @Test void theComparisonOfAVersionHasItsOwnOptionalRoute() throws Exception {
    var version=versionRoute();
    var gateway=gateway(routes->routes.add(version));
    assertThat(gateway.rehearsalProfile(TENANT,"csv-1").binding())
        .isEqualTo(gateway(routes->{}).rehearsalProfile(TENANT,"csv-1").binding());
    var request=JSON.createObjectNode().put("comparisonRef",UUID.randomUUID().toString());
    // The host does not exist: the request passed every check and was sent.
    assertThatThrownBy(()->gateway.version(TENANT,"csv-1","lookup",request)).isInstanceOf(RowDelivery.Transient.class);
    verify(policies).requireExecution(any(),eq("csv-1"),eq("ouf.udp.mapping.check"));
    verifyNoInteractions(practice);
    assertThatThrownBy(()->gateway(routes->{}).version(TENANT,"csv-1","lookup",request)).isInstanceOf(SecurityException.class);
    var key=new RowControlGateway.Key(TENANT,"$CSV","ONBOARDING","UDP","CSV_VERSION");
    String base="https://gateway.invalid/api/internal/v1/udp/";
    for(String path:List.of("csv-version/","csv-versions","row-model/check"))
      assertThatThrownBy(()->RowControlGateway.validate(key,java.net.URI.create(base+path),null,"ouf.udp.mapping.check"))
          .isInstanceOf(IllegalArgumentException.class);
  }

  /** The status first, then the code of the contract. Any other refusal is a disagreement between services: it waits. */
  @Test void onlyARefusalOfTheContractClosesAComparison() throws Exception {
    java.util.function.BiFunction<Integer,String,Object> answer=(status,body)->{
      try {
        return RowControlGateway.versionReply(status,List.of("7"),new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
      } catch(RuntimeException told) { return told; }
      catch(InterruptedException stopped) { throw new AssertionError(stopped); }
    };
    String refused="{\"code\":\"CSV_KEY_CHANGE\",\"instruction\":\"Ripristina la chiave.\"}";
    for(int status:List.of(408,425,429,500,503))
      assertThat(answer.apply(status,refused)).isInstanceOfSatisfying(RowDelivery.Transient.class,
          t->assertThat(RowCsvPractice.retryDelay(t)).hasSeconds(7));
    assertThat(answer.apply(422,refused)).isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,
        f->assertThat(f.code()).isEqualTo("CSV_KEY_CHANGE"));
    assertThat(answer.apply(409,"{\"state\":\"STALE\",\"code\":\"CSV_BASE_CHANGED\"}"))
        .isEqualTo(JSON.createObjectNode().put("state","STALE").put("code","CSV_BASE_CHANGED"));
    for(String body:List.of("","[]","{}","{\"code\":\"ANOTHER\"}","<html>")) for(int status:List.of(400,403,404,409,422))
      assertThat(answer.apply(status,body)).isInstanceOf(RowDelivery.Transient.class);
  }

  @Test void withoutItsRouteTheQuestionIsRefusedHere() throws Exception {
    var gateway=gateway(routes->remove(routes,"CUSTODY"));
    assertThatThrownBy(()->ask(gateway)).isInstanceOf(SecurityException.class);
  }

  private static Object ask(RowControlGateway gateway) {
    return gateway.csvCall(TENANT,"csv-1","ONBOARDING","UDP","CUSTODY",JSON.createObjectNode().put("sourceId","csv-1"),()->true);
  }
}
