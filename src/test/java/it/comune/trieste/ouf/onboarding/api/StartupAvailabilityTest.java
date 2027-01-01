package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import java.time.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import okhttp3.*;
import org.junit.jupiter.api.Test;

import org.springframework.mock.env.MockEnvironment;
import it.comune.trieste.ouf.onboarding.authorization.*;
import org.springframework.mock.web.*;
import org.springframework.security.oauth2.jwt.*;

class StartupAvailabilityTest {
  private final Clock clock = mock(Clock.class);
  private final ObjectMapper json = new ObjectMapper();
  private static final String ISSUER = "https://iam.invalid";
  private void at(long seconds) { when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(seconds)); }

  @Test void periodicJobsCanRunWhileAnotherJobWaits() throws Exception {
    var startup=new StartupAvailability(null,null,null,null,mock(org.springframework.beans.factory.ObjectProvider.class),clock);
    var scheduler=startup.taskScheduler(new org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder(),2);
    scheduler.initialize();
    var release=new java.util.concurrent.CountDownLatch(1);
    try {
      scheduler.execute(()->{try { release.await(); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }});
      var next=new java.util.concurrent.CountDownLatch(1);
      scheduler.execute(next::countDown);
      assertThat(next.await(2,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    } finally { release.countDown(); scheduler.shutdown(); }
  }

  @Test void transientStatusesAndBrokenHintsNeverCloseDiscovery() {
    at(0);
    IntStream.concat(IntStream.of(408,425,429), IntStream.rangeClosed(500,599)).forEach(status -> {
      var fetch = response(status, "tomorrow");
      assertThatThrownBy(() -> fetch.get(ISSUER)).isInstanceOf(StartupCheck.Waiting.class);
    });
    assertThatThrownBy(() -> response(403, "bad").get(ISSUER)).isInstanceOf(IllegalStateException.class);
    var calls = new AtomicInteger();
    var check = new StartupCheck(clock, 60, () -> {
      if (calls.incrementAndGet() == 1) response(429, "3600").get(ISSUER);
    });
    check.poll();
    at(3599);
    check.poll();
    assertThat(calls.get()).isOne();
    at(3600);
    check.poll();
    assertThat(check.state()).isEqualTo(StartupCheck.State.READY);
  }

  @Test void after48HoursOneSlowProbeRestoresReadiness() {
    var calls=new AtomicInteger();
    var check=new StartupCheck(clock,60,()->{
      if(calls.incrementAndGet()<=129) throw new StartupCheck.Waiting();
    });
    for(int i=0;i<128;i++){ at(i*900L); check.poll(); }
    at(48*3600); check.poll();
    at(48*3600+899); check.requestRefresh(); check.poll();
    assertThat(calls.get()).isEqualTo(129);
    at(48*3600+900); check.poll();
    assertThat(check.result().failures()).isZero();
    assertThat(check.state()).isEqualTo(StartupCheck.State.READY);
  }

  private IamKeys.Fetch response(int status, String hint) {
    var http = new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder()
        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
        .header("Retry-After", hint).body(ResponseBody.create("", null)).build()).build();
    return new IamKeys.Transport(clock, http, json);
  }

  @Test void oneObserverRecoversAfterDaysThenUsesVerifiedKeysUntilExpiry() throws Exception {
    at(0);
    var key = new RSAKeyGenerator(2048).keyID("one").generate();
    var jwks = json.readTree(new com.nimbusds.jose.jwk.JWKSet(key.toPublicJWK()).toString());
    var metadata = json.createObjectNode().put("issuer",ISSUER).put("jwks_uri",ISSUER+"/keys")
        .put("token_endpoint",ISSUER+"/token").put("authorization_endpoint",ISSUER+"/login");
    var calls = new AtomicInteger();
    var keys = new IamKeys(ISSUER, "gateway", clock, url -> {
      if (calls.incrementAndGet() <= 150) throw new StartupCheck.Waiting();
      if (url.endsWith("/keys")) {
        if (calls.get() > 152) throw new StartupCheck.Waiting();
        return jwks;
      }
      return metadata;
    });
    var clients = new PermissionThsSecurity().thsRegistrations(settings(ISSUER), keys, ISSUER);
    for (int i = 0; i < 150; i++) {
      at(1100L*i);
      keys.check.poll();
    }
    IntStream.range(0,100).parallel().forEach(i ->
        assertThatThrownBy(() -> keys.decode("untrusted")).isInstanceOf(JwtException.class));
    assertThat(calls.get()).isEqualTo(150);
    at(165000);
    IntStream.range(0,100).parallel().forEach(i -> keys.check.poll());
    assertThat(keys.check.state()).isEqualTo(StartupCheck.State.READY);
    assertThat(clients.findByRegistrationId("ouf-ths").getProviderDetails().getIssuerUri()).isEqualTo(ISSUER);
    var jwt = token(key);
    assertThat(keys.decode(jwt).getSubject()).isEqualTo("user");
    assertThat(calls.get()).isEqualTo(152);
    at(165060);
    keys.check.poll();
    assertThat(keys.function()).isEqualTo("IAM_PUBLIC_KEYS");
    assertThat(keys.decode(jwt).getSubject()).isEqualTo("user");
    at(165840);
    keys.check.poll();
    assertThat(keys.decode(jwt).getSubject()).isEqualTo("user");
    at(165960);
    assertThatThrownBy(() -> keys.decode(jwt)).isInstanceOf(JwtException.class);
  }

  private MockEnvironment settings(String issuer) {
    var prefix = "spring.security.oauth2.client.registration.ouf-ths.";
    return new MockEnvironment().withProperty(prefix+"client-id","ths").withProperty(prefix+"client-secret","fixture")
        .withProperty(prefix+"provider","ente").withProperty(prefix+"authorization-grant-type","authorization_code")
        .withProperty(prefix+"redirect-uri","https://ouf.invalid/login").withProperty(prefix+"scope","openid")
        .withProperty("spring.security.oauth2.client.provider.ente.issuer-uri",issuer);
  }

  @Test void localConfigurationFailsImmediatelyAndRemoteDriftClosesAdmission() {
    at(0);
    var keys = new IamKeys(ISSUER,"gateway",clock,url -> json.createObjectNode().put("issuer","another"));
    assertThatThrownBy(() -> new IamKeys("broken","gateway",clock,url -> null)).hasMessageContaining("IAM");
    var ths = new PermissionThsSecurity();
    assertThatThrownBy(() -> ths.thsRegistrations(settings("another"),keys,ISSUER)).hasMessageContaining("issuer");
    var absent = settings(ISSUER).withProperty("spring.security.oauth2.client.registration.ouf-ths.client-secret"," ");
    assertThatThrownBy(() -> ths.thsRegistrations(absent,keys,ISSUER)).hasMessageContaining("secret");
    keys.check.poll();
    assertThat(keys.check.state()).isEqualTo(StartupCheck.State.INVALID);
  }

  @Test void migrationAndOwnerInitializationResumeBeforeAdmission() throws Exception {
    at(0);
    var source = mock(javax.sql.DataSource.class);
    var connection = mock(java.sql.Connection.class);
    when(connection.isValid(2)).thenReturn(true);
    when(source.getConnection()).thenThrow(new java.sql.SQLException("offline","08001")).thenReturn(connection);
    var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    var flyway = mock(org.flywaydb.core.Flyway.class);
    beans.registerSingleton("flyway",flyway);
    var auth = mock(AuthorizationRuntimeSynchronizer.class);
    var release = mock(ReleaseCapabilityRegistration.class);
    var startup = new StartupAvailability(source,beans.getBeanProvider(org.flywaydb.core.Flyway.class),
        auth, release, beans.getBeanProvider(JwtDecoder.class), clock);
    startup.database.poll();
    at(4);
    startup.database.poll();
    verify(source).getConnection();
    verifyNoInteractions(flyway, auth, release);
    at(6);
    startup.database.poll();
    at(20);
    startup.database.poll();
    var order = inOrder(flyway, auth, release);
    order.verify(flyway).migrate();
    order.verify(auth).initialize();
    order.verify(release).run(null);
    verifyNoMoreInteractions(flyway, auth, release);
    assertThat(startup.health().getStatus().getCode()).isEqualTo("UP");
    var chain = new MockFilterChain();
    var request = new MockHttpServletRequest("GET", "/api/onboarding/v1/sources/test");
    startup.startupBarrier().getFilter().doFilter(request, new MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).isSameAs(request);
    assertThat(StartupAvailability.temporary(new java.sql.SQLException("bad credentials","28P01"))).isFalse();
  }

  @Test void creatingDecoderDoesNotContactIssuerAndNoTokenPassesBeforeDiscovery() {
    try (var nimbus = mockStatic(NimbusJwtDecoder.class)) {
      nimbus.when(() -> NimbusJwtDecoder.withIssuerLocation("https://iam.invalid"))
          .thenThrow(new IllegalStateException("offline"));
      var decoder = new IamSecurityConfiguration().jwtDecoder("https://iam.invalid", "gateway", Duration.ofMinutes(15), clock);
      assertThatThrownBy(() -> decoder.decode("unverified")).isInstanceOf(JwtException.class);
      nimbus.verifyNoInteractions();
    }
  }

  @Test void eachChangeNamesTheDependencyAndTheErrorTypeOnly() {
    var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StartupCheck.class);
    var lines = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    lines.start();
    log.addAppender(lines);
    try {
      var calls = new AtomicInteger();
      var check = new StartupCheck("DATABASE", clock, 10, () -> {
        if (calls.incrementAndGet() < 3)
          throw new StartupCheck.Waiting(new RuntimeException(new java.sql.SQLException("role private at host.private", "53300")));
      });
      for (int hour = 0; hour < 3; hour++) { at(hour * 3600L); check.poll(); }
      assertThat(check.state()).isEqualTo(StartupCheck.State.READY);
      assertThat(lines.list).extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).containsExactly(
          "STARTUP_CHECK name=DATABASE state=WAITING cause=SQLException", "STARTUP_CHECK name=DATABASE state=READY");
    } finally {
      log.detachAppender(lines);
    }
  }

  @Test void waitingPageAutomaticallyRechecksOnlyThePage() throws Exception {
    var response = new MockHttpServletResponse();
    ThsErrors.respond(new MockHttpServletRequest("GET", "/trusted-human/onboarding/example"), response, 503);
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentAsString()).contains("In attesa", "automaticamente").doesNotContain("Errore 503");
    assertThat(response.getContentAsString()).contains("Riprova subito","location.reload");
  }

  @Test void localProbeBackoffStaysWithinFifteenMinutes() {
    var calls = new AtomicInteger();
    var probe = new StartupCheck(clock, 60, () -> {
      calls.incrementAndGet();
      throw new StartupCheck.Waiting();
    });
    for (int i = 0; i < 10; i++) {
      at(900L * i);
      probe.poll();
      assertThat(calls.get()).isEqualTo(i + 1);
    }
  }

  private String token(com.nimbusds.jose.jwk.RSAKey key) throws Exception {
    var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
        new JWTClaimsSet.Builder().subject("user").issuer(ISSUER).audience("gateway")
            .expirationTime(java.util.Date.from(Instant.parse("2099-01-01T00:00:00Z"))).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  @Test void refusedDiscoveryIsVisibleAndRechecked() throws Exception {
    at(0);
    var key = new RSAKeyGenerator(2048).keyID("one").generate();
    var jwks = json.readTree(new com.nimbusds.jose.jwk.JWKSet(key.toPublicJWK()).toString());
    var calls = new AtomicInteger();
    var keys = new IamKeys(ISSUER, "gateway", clock, url -> {
      if (calls.incrementAndGet() == 1) return response(404, "bad").get(url);
      return url.endsWith("/keys") ? jwks : json.createObjectNode().put("issuer",ISSUER).put("jwks_uri",ISSUER+"/keys");
    });
    keys.check.poll();
    assertThat(keys.check.state()).isEqualTo(StartupCheck.State.INVALID);
    assertThat(keys.function()).isEqualTo("IAM");
    at(6);
    keys.check.poll();
    assertThat(keys.decode(token(key)).getSubject()).isEqualTo("user");
  }

  @Test void strangeAnswersKeepVerifiedKeysOnlyUntilTheyExpire() throws Exception {
    var key = new RSAKeyGenerator(2048).keyID("one").generate();
    var jwt = token(key);
    var jwks = json.readTree(new com.nimbusds.jose.jwk.JWKSet(key.toPublicJWK()).toString());
    var calls = new AtomicInteger();
    var keys = new IamKeys(ISSUER, "gateway", clock, url -> {
      if (url.endsWith("/keys")) return jwks;
      int call = calls.incrementAndGet();
      if (call > 1 && call % 2 == 0) return response(404, "bad").get(url);
      return json.createObjectNode().put("issuer",call == 1 ? ISSUER : "another").put("jwks_uri",ISSUER+"/keys");
    });
    at(0);
    keys.check.poll();
    for (long second = 72; second < 900; second += 72) {
      at(second);
      keys.check.poll();
      assertThat(keys.check.state()).isEqualTo(StartupCheck.State.INVALID);
      assertThat(keys.decode(jwt).getSubject()).isEqualTo("user");
    }
    at(900);
    assertThat(keys.ready()).isFalse();
    assertThatThrownBy(() -> keys.decode(jwt)).isInstanceOf(JwtException.class);
  }

  @Test void rotationAndConcurrentMissesUseOnlyOneEarlyProbePerThirtySeconds() throws Exception {
    at(0);
    var old = new RSAKeyGenerator(2048).keyID("old").generate();
    var next = new RSAKeyGenerator(2048).keyID("next").generate();
    var known = token(old);
    var unknown = token(next);
    var calls = new AtomicInteger();
    var keys = new IamKeys(ISSUER, "gateway", clock, url -> {
      if (!url.endsWith("/keys")) {
        calls.incrementAndGet();
        return json.createObjectNode().put("issuer",ISSUER).put("jwks_uri",ISSUER+"/keys");
      }
      if (calls.get() == 2) throw new StartupCheck.Waiting();
      return json.valueToTree(new com.nimbusds.jose.jwk.JWKSet(
          (calls.get() == 1 ? old : next).toPublicJWK()).toJSONObject());
    });
    keys.check.poll();
    at(1);
    IntStream.range(0,100).parallel().forEach(i -> {
      assertThatThrownBy(() -> keys.decode(unknown)).isInstanceOf(JwtException.class);
      keys.check.poll();
    });
    assertThat(calls.get()).isEqualTo(2);
    assertThat(keys.decode(known).getSubject()).isEqualTo("user");
    at(2);
    assertThatThrownBy(() -> keys.decode(unknown)).isInstanceOf(JwtException.class);
    keys.check.poll();
    assertThat(calls.get()).isEqualTo(2);
    at(31);
    keys.check.poll();
    assertThat(keys.decode(unknown).getSubject()).isEqualTo("user");
    assertThatThrownBy(() -> keys.decode(known)).isInstanceOf(JwtException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"28P01", "08001"})
  void databaseReadinessDebouncesWithoutClosingAdmission(String sqlState) throws Exception {
    at(0);
    var source = mock(javax.sql.DataSource.class);
    var connection = mock(java.sql.Connection.class);
    when(connection.isValid(2)).thenReturn(true);
    when(source.getConnection()).thenThrow(new java.sql.SQLException("denied",sqlState)).thenReturn(connection)
        .thenThrow(new java.sql.SQLException("offline","08001"), new java.sql.SQLException("offline","08001"))
        .thenReturn(connection);
    var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    var auth = mock(AuthorizationRuntimeSynchronizer.class);
    var startup = new StartupAvailability(source,beans.getBeanProvider(org.flywaydb.core.Flyway.class),
        auth, mock(ReleaseCapabilityRegistration.class), beans.getBeanProvider(JwtDecoder.class), clock);
    startup.database.poll();
    assertThat(startup.health().getDetails()).containsEntry("DATABASE",sqlState.equals("28P01") ? "INVALID" : "WAITING");
    var page=new MockHttpServletResponse();
    startup.startupBarrier().getFilter().doFilter(new MockHttpServletRequest("GET","/trusted-human/managed-files/"),page,new MockFilterChain());
    assertThat(page.getHeader("X-OUF-Startup")).isEqualTo(sqlState.equals("28P01")?"invalid":"waiting");
    assertThat(page.getContentAsString().contains("Riprova subito")).isEqualTo(sqlState.equals("08001"));
    at(6);
    startup.database.poll();
    at(16);
    startup.database.poll();
    assertThat(startup.health().getStatus().getCode()).isEqualTo("UP");
    at(22);
    startup.database.poll();
    assertThat(startup.health().getStatus().getCode()).isEqualTo("OUT_OF_SERVICE");
    var chain = new MockFilterChain();
    var request = new MockHttpServletRequest("GET", "/api/onboarding/v1/sources/test");
    startup.startupBarrier().getFilter().doFilter(request, new MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).isSameAs(request);
    at(40);
    startup.database.poll();
    assertThat(startup.health().getStatus().getCode()).isEqualTo("UP");
    verify(auth).initialize();
  }

  @Test void onlyAnEmptyKeySetClosesBeforeTheVerifiedKeysExpire() throws Exception {
    var key = new RSAKeyGenerator(2048).keyID("one").generate();
    var jwt = token(key);
    var jwks = json.readTree(new com.nimbusds.jose.jwk.JWKSet(key.toPublicJWK()).toString());
    var http = new OkHttpClient.Builder().addInterceptor(chain -> {
      throw new javax.net.ssl.SSLHandshakeException("fixture");
    }).build();
    var calls = new AtomicInteger();
    var keys = new IamKeys(ISSUER, "gateway", clock, url -> {
      if (!url.endsWith("/keys"))
        return json.createObjectNode().put("issuer",ISSUER).put("jwks_uri",ISSUER+"/keys");
      return switch (calls.incrementAndGet()) {
        case 2 -> new IamKeys.Transport(clock,http,json).get(url);
        case 3 -> json.createObjectNode().set("keys", json.createArrayNode());
        case 4 -> throw new StartupCheck.Waiting();
        default -> jwks;
      };
    });
    at(0);
    keys.check.poll();
    assertThat(keys.decode(jwt).getSubject()).isEqualTo("user");
    for (int i = 1; i <= 3; i++) {
      at(72L * i);
      keys.check.poll();
      assertThat(keys.function()).isEqualTo("IAM_PUBLIC_KEYS");
      assertThat(keys.check.state()).isEqualTo(i == 2 ? StartupCheck.State.INVALID : StartupCheck.State.WAITING);
      // A failed handshake is a wait and keeps the verified keys. An empty key set of the verified issuer closes.
      if (i == 1) assertThat(keys.decode(jwt).getSubject()).isEqualTo("user");
      else assertThatThrownBy(() -> keys.decode(jwt)).isInstanceOf(JwtException.class);
    }
    at(288);
    keys.check.poll();
    assertThat(keys.decode(jwt).getSubject()).isEqualTo("user");
  }

  @Test void configuredExpiryClosesHttpAndReadinessEvenBetweenTicks() throws Exception {
    at(0);
    var key = new RSAKeyGenerator(2048).keyID("one").generate();
    var jwks = json.readTree(new com.nimbusds.jose.jwk.JWKSet(key.toPublicJWK()).toString());
    var keys = new IamKeys(ISSUER, "gateway", clock, url -> {
      if (clock.instant().isAfter(Instant.EPOCH)) throw new StartupCheck.Waiting();
      return url.endsWith("/keys") ? jwks : json.createObjectNode().put("issuer",ISSUER).put("jwks_uri",ISSUER+"/keys");
    }, Duration.ofSeconds(75));
    var source = mock(javax.sql.DataSource.class);
    var connection = mock(java.sql.Connection.class);
    when(connection.isValid(2)).thenReturn(true);
    when(source.getConnection()).thenReturn(connection);
    var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    beans.registerSingleton("keys", keys);
    var startup = new StartupAvailability(source,beans.getBeanProvider(org.flywaydb.core.Flyway.class),
        mock(AuthorizationRuntimeSynchronizer.class), mock(ReleaseCapabilityRegistration.class),
        beans.getBeanProvider(JwtDecoder.class), clock);
    startup.database.poll();
    keys.check.poll();
    at(60);
    keys.check.poll();
    var filter = startup.startupBarrier().getFilter();
    var request = new MockHttpServletRequest("GET", "/api/onboarding/v1/sources/test");
    var response = new MockHttpServletResponse();
    var chain = new MockFilterChain();
    filter.doFilter(request, response, chain);
    assertThat(chain.getRequest()).isSameAs(request);
    assertThat(startup.health().getStatus().getCode()).isEqualTo("UP");
    at(75);
    filter.doFilter(request, response, new MockFilterChain());
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(startup.health().getStatus().getCode()).isEqualTo("OUT_OF_SERVICE");
  }

  @Test void localInitializationFailureStillStopsStartup() throws Exception {
    at(0);
    var source = mock(javax.sql.DataSource.class);
    var connection = mock(java.sql.Connection.class);
    when(connection.isValid(2)).thenReturn(true);
    when(source.getConnection()).thenReturn(connection);
    var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    var auth = mock(AuthorizationRuntimeSynchronizer.class);
    doThrow(new IllegalStateException("local configuration")).when(auth).initialize();
    var startup = new StartupAvailability(source,beans.getBeanProvider(org.flywaydb.core.Flyway.class),
        auth, mock(ReleaseCapabilityRegistration.class), beans.getBeanProvider(JwtDecoder.class), clock);
    assertThatThrownBy(startup.database::poll).hasRootCauseMessage("local configuration");
  }
}
