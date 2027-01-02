package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;
import static org.assertj.core.api.Assertions.*;

import static it.comune.trieste.ouf.onboarding.authorization.LocalMandatePolicyTest.SCOPES;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KeycloakMandateIamTest {
  static class Fixture implements AutoCloseable {
    final HttpServer server;
    final KeycloakMandateIam iam;
    final AnalysisMandateSettings settings;
    final AtomicInteger users = new AtomicInteger();
    private final String root;
    volatile String tenant = "city", subject = "alice", scopes = "\"ouf.semantic.search\",\"ouf.semantic.discovery\"";
    volatile String roles = "[{\"name\":\"staff\"},{\"name\":\"reader\"}]";
    volatile boolean enabled = true, active = true;
    volatile int status = 200, age = 0;
    volatile String audience = "aud";
    volatile String operatorRoles = "[{\"name\":\"operator\"}]";

    Fixture(Path dir, String realm) throws Exception {
      this(dir,realm,null);
    }

    Fixture(Path dir, String realm, String scopesAttribute) throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
      var root = "http://127.0.0.1:" + server.getAddress().getPort();
      String issuer = "https://iam.example/realms/" + realm;
      var secret = Files.writeString(dir.resolve("synthetic"), "fixture");
      var config = new AnalysisMandateSettings.Local("city","plan","aud","operator","revoke",
          "kernel",10000,new AnalysisMandateSettings.Keycloak(realm,
          URI.create(issuer+"/token"),URI.create(issuer+"/introspect"),URI.create("https://iam.example/admin/realms/"+realm+"/users"),
          "reader",secret,"trust","tenant","kind",scopesAttribute,"tenant",2000,16384));
      settings = new AnalysisMandateSettings("site",issuer,"mcp","ths","a".repeat(64),null,null,2000,
          AnalysisMandateSettings.Mode.LOCAL,config);
      server.createContext("/", exchange -> {
        try (exchange) {
          String path = exchange.getRequestURI().getPath();
          String form = new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
          String auth = exchange.getRequestHeaders().getFirst("Authorization");
          String result;
          if (path.equals("/realms/"+realm+"/token") && auth.startsWith("Basic ") && form.equals("grant_type=client_credentials")) {
            result = "{\"access_token\":\"lookup\",\"token_type\":\"Bearer\",\"expires_in\":60}";
          } else if (path.equals("/realms/"+realm+"/introspect") && auth.startsWith("Basic ")) {
            boolean operator = form.contains("token=operator");
            result = """
                {"active":%s,"iss":"%s","aud":["%s"],"tenant":"city","sub":"%s","client_id":"%s",
                 "token_type":"Bearer","scope":"revoke","exp":%d}
                """.formatted(active,issuer,audience,operator?"bob":"alice",operator?"ths":"plan",
                    System.currentTimeMillis()/1000+60);
          } else if (auth.equals("Bearer lookup") && path.startsWith("/admin/realms/"+realm+"/users/")) {
            if (path.endsWith("/role-mappings/realm/composite")) {
              result = path.contains("/bob/") ? operatorRoles : roles;
            } else {
              users.incrementAndGet();
              result = """
                  {"id":"%s","enabled":%s,"attributes":{"tenant":["%s"],"kind":["HUMAN"],"scopes":[%s]}}
                  """.formatted(path.endsWith("/bob")?"bob":subject,enabled,tenant,scopes);
            }
          } else {
            exchange.sendResponseHeaders(400,-1);
            return;
          }
          exchange.getResponseHeaders().set("Age",Integer.toString(age));
          exchange.getResponseHeaders().set("Retry-After","15");
          exchange.getResponseHeaders().set("Content-Type","application/json");
          var bytes = result.getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status,bytes.length);
          exchange.getResponseBody().write(bytes);
        }
      });
      server.start();
      this.root = root;
      iam = start();
    }

    KeycloakMandateIam start() {
      return new KeycloakMandateIam(settings,new ObjectMapper(),HttpClient.newHttpClient(),
          uri -> URI.create(root+uri.getRawPath()));
    }

    MandateIam.Person current() { return iam.current("alice","city",SCOPES); }
    @Override public void close() { server.stop(0); }
  }

  @Test void noPositiveCacheAndNoCrossIdentityOrStaleResponse(@TempDir Path temp) throws Exception {
    for (String realm : List.of("ouf","existing")) {
      try (var f = new Fixture(temp,realm,"scopes")) {
        assertThat(f.current().roles()).containsExactly("reader","staff");
        f.roles = "[{\"name\":\"staff\"}]";
        assertThat(f.current().roles()).containsExactly("staff");
        f.enabled=false;
        assertThatThrownBy(f::current).hasMessage("PRINCIPAL_INACTIVE");
        f.enabled=true;
        f.subject="bob";
        assertThatThrownBy(f::current).hasMessage("CURRENT_RIGHTS_DENIED");
        f.subject="alice";
        f.tenant="other";
        assertThatThrownBy(f::current).hasMessage("CURRENT_RIGHTS_DENIED");
        f.tenant="city";
        f.scopes="\"ouf.semantic.search\"";
        assertThatThrownBy(f::current).hasMessage("RIGHTS_CHANGED");
        f.age=99;
        assertThatThrownBy(f::current).hasMessage("RIGHTS_EVIDENCE_INVALID");
        f.status=503;
        assertThatThrownBy(f::current).isInstanceOfSatisfying(Failure.class, e -> {
          assertThat(e.error).isEqualTo(CURRENT_RIGHTS_UNAVAILABLE);
          assertThat(e.retryAfter).isEqualTo("15");
        });
        f.status=200;
        f.age=0;
        f.roles=" ".repeat(17000)+"[]";
        f.scopes="\"ouf.semantic.search\",\"ouf.semantic.discovery\"";
        assertThatThrownBy(f::current).hasMessage("RIGHTS_EVIDENCE_INVALID");
        assertThat(f.users.get()).isGreaterThanOrEqualTo(6);
      }
    }
  }

  /** Keycloak reached directly sends no Date: a proxy used to add it, and the product must not depend on one. */
  @Test void anAnswerWithoutDateIsReceivedNow() {
    long now=1_800_000_000_000L;
    java.util.function.Function<Map<String,List<String>>,Boolean> fresh=
        headers->KeycloakMandateIam.fresh(java.net.http.HttpHeaders.of(headers,(name,value)->true),now-50,now,2000);
    java.util.function.LongFunction<String> date=at->java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
        .format(java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneOffset.UTC));
    assertThat(fresh.apply(Map.of())).isTrue();
    assertThat(fresh.apply(Map.of("Date",List.of(date.apply(now))))).isTrue();
    assertThat(fresh.apply(Map.of("Date",List.of(date.apply(now-5000))))).isFalse();
    assertThat(fresh.apply(Map.of("Date",List.of(date.apply(now+5000))))).isFalse();
    assertThat(fresh.apply(Map.of("Date",List.of("ieri")))).isFalse();
    assertThat(fresh.apply(Map.of("Date",List.of(date.apply(now),date.apply(now))))).isFalse();
    assertThat(fresh.apply(Map.of("Age",List.of("30")))).isFalse();
  }

  @Test void theClientSecretMayArriveLater(@TempDir Path temp) throws Exception {
    try (var f = new Fixture(temp,"ouf")) {
      var secret = temp.resolve("synthetic");
      Files.delete(secret);
      var iam = f.start();
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> iam.current("alice","city",SCOPES)).isInstanceOfSatisfying(Failure.class, e -> {
          assertThat(e.error).isEqualTo(CURRENT_RIGHTS_UNAVAILABLE);
          assertThat(e.retryAfter).isEqualTo("60");
        });
        assertThat(f.users).hasValue(i);
        Files.writeString(secret,"fixture");
        assertThat(iam.current("alice","city",SCOPES).roles()).containsExactly("reader","staff");
        Files.delete(secret);
      }
      Files.writeString(secret,"two words");
      assertThatThrownBy(() -> iam.current("alice","city",SCOPES)).hasMessage("RIGHTS_EVIDENCE_INVALID");
      assertThat(f.users).hasValue(2);
    }
  }

  @Test void defaultDoesNotRequireUserScopeMapping(@TempDir Path temp) throws Exception {
    try (var f = new Fixture(temp,"ouf")) {
      f.scopes="";
      assertThat(f.current().roles()).containsExactly("reader","staff");
    }
  }

  @Test void introspectionIsForRevocationOnly(@TempDir Path temp) throws Exception {
    try (var f = new Fixture(temp,"ouf")) {
      f.active=false;
      f.current();
      assertThatThrownBy(() -> f.iam.authenticate("Bearer holder")).hasMessage("HUMAN_AUTHENTICATION_REQUIRED");
      f.active=true;
      assertThat(f.iam.authenticate("Bearer operator").person().roles()).containsExactly("operator");
      f.audience="elsewhere";
      assertThatThrownBy(() -> f.iam.authenticate("Bearer holder")).hasMessage("REVOCATION_DENIED");
    }
  }

  @Test void lockWaitConsumesEvidenceAndOperatorRequiresCurrentAuthority(@TempDir Path temp) throws Exception {
    try (var f = new Fixture(temp,"ouf")) {
      var tick = new java.util.concurrent.atomic.AtomicLong();
      long start = System.currentTimeMillis();
      var clock = new MandateClock(() -> start + tick.get()/1000000, tick::get, now -> true, 2000, 10000);
      var policies = new AuthorizationPolicyRegistry(null,null,LocalMandatePolicyTest.HASH) {
        @Override public it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle lockMandatePolicy() {
          tick.addAndGet(10000000000L);
          return LocalMandatePolicyTest.bundle("policy", 1, java.time.Instant.ofEpochMilli(start));
        }
      };
      var provider = new LocalMandateRights(f.settings,f.iam,clock,policies,LocalMandatePolicyTest.HASH);
      var binding = new Binding("id","asset","profile","schema",f.settings.issuer(),"city","alice",
          "plan","mcp","start","command","epoch",SCOPES,null,null,null,null);
      var evidence = (LocalMandateRights.LocalEvidence) provider.fetch(binding,1,1,"dispatch",null,null);
      evidence.check(start,2000);
      assertThatThrownBy(() -> evidence.admit(new Row(null,binding,"","","",binding.operations(),LocalMandatePolicyTest.MFA,start,null),
          () -> start+10000,epoch -> {}))
          .hasMessage("RIGHTS_EVIDENCE_INVALID");
      for (String token : List.of("holder","operator")) {
        var actor = (LocalMandateRights.LocalEvidence) provider.fetch(binding,1,1,"revoke",null,"Bearer "+token);
        actor.check(start+10000,2000);
        assertThat(actor.revoker().id()).isEqualTo(token.equals("holder")?"alice":"bob");
      }
      f.operatorRoles="[]";
      assertThatThrownBy(() -> provider.fetch(binding,1,1,"revoke",null,"Bearer operator"))
          .hasMessage("REVOCATION_DENIED");
    }
  }
}
