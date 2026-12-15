package it.comune.trieste.ouf.onboarding.application;

import static org.junit.jupiter.api.Assertions.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class CsvOwnerTest {
  @Test void contract103AndResumption() {
    var out=new HashMap<String,Object>();
    var phases=List.of("PREFLIGHT","HELD","CHECKING","INSTALLING","EXECUTING","PROMOTING","BLOCKED");
    var states=List.of("CANDIDATE_FROZEN","HELD","RESERVED","PUBLISHED","AUTHORIZED","DELIVERED","BLOCKED");
    for(int i=0;i<phases.size();i++) {
      RowCsvExecution.describe(out,phases.get(i),null,null);
      assertEquals(states.get(i),out.get("state"));
      assertEquals(i==6?"BLOCKED":"POLL",((Map<?,?>)out.get("next")).get("action"));
    }
  }

  @Test void a04to08SingleScopeAndSeparateApiBranch() {
    var key=new RowControlGateway.Key("town","$CSV","ONBOARDING","UDP","HEAD");
    var route=new RowControlGateway.Route(null,null,null,null,null,key,"client","read");
    var token=Jwt.withTokenValue("fixture").header("alg","RS256").claim("tenant_id","town")
        .claim("ouf_actor_type","SERVICE").claim("scope","read").claim("azp","client")
        .issuer("https://issuer.test").audience(List.of("gateway")).expiresAt(Instant.now().plusSeconds(120));
    var valid=token.build();
    RowControlGateway.verifyToken(valid,route,"https://issuer.test","gateway");
    for(String name:List.of("source_id","tenant_id","client_id","scope"))
      assertThrows(RuntimeException.class,()->RowControlGateway.verifyToken(Jwt.withTokenValue("test")
          .headers(h->h.putAll(valid.getHeaders())).claims(c->c.putAll(valid.getClaims()))
          .claim(name,name.equals("scope")?"read write":"other").build(),route,"https://issuer.test","gateway"));
    assertThrows(RuntimeException.class,()->RowControlGateway.verifyToken(valid,route,"https://issuer.test","other"));
    assertThrows(RuntimeException.class,()->RowControlGateway.verifyToken(token.expiresAt(Instant.EPOCH).build(),route,"https://issuer.test","gateway"));
    var api=new RowControlGateway.Route(null,null,null,null,null,
        new RowControlGateway.Key("town","csv-api","ONBOARDING","UDP","HEAD"),"client","read");
    assertThrows(RuntimeException.class,()->RowControlGateway.verifyToken(valid,api,"https://issuer.test","gateway"));
    RowControlGateway.verifyToken(token.expiresAt(Instant.now().plusSeconds(120)).claim("source_id","csv-api").build(),api,"https://issuer.test","gateway");
  }

  @Test void a01to03TamperingWithGrantOrFileProof() throws Exception {
    ObjectNode pair=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-execution.json"))).get("pair").deepCopy();
    for(String field:List.of("sourceId","tenant","bundleRef")) {
      var bad=pair.deepCopy();
      ((ObjectNode)bad.at("/grant/events/ONBOARDING/0")).put(field,"foreign");
      assertThrows(IllegalArgumentException.class,()->RowCsvGrant.validatePair(bad));
    }
    ((ObjectNode)pair.get("grant")).put("sourceCapability","other");
    assertThrows(IllegalArgumentException.class,()->RowCsvGrant.validatePair(pair));
  }

  @Test void exampleRoutesBindOnlyTheTwoProducersAndTheirExactScopes() throws Exception {
    var config=parse(Files.readAllBytes(Path.of("contracts/row-control-routes.example.json")));
    var tokens=new HashSet<String>();
    var clients=new HashMap<String,String>();
    for(var r:config.get("routes")) {
      var key=new RowControlGateway.Key(r.get("tenant").asText(),r.get("sourceId").asText(),
          r.get("producer").asText(),r.get("recipient").asText(),r.get("operation").asText());
      assertEquals("$CSV",key.source());
      String client=r.get("clientId").asText();
      assertEquals(client,clients.computeIfAbsent(key.producer(),ignored->client));
      assertTrue(tokens.add(r.get("tokenFile").asText()));
      var uri=java.net.URI.create(r.get("url").asText());
      var lookup=r.has("lookupUrl")?java.net.URI.create(r.get("lookupUrl").asText()):null;
      RowControlGateway.validate(key,uri,lookup,r.get("scope").asText());
      assertThrows(IllegalArgumentException.class,()->RowControlGateway.validate(key,uri,lookup,"other"));
    }
    assertEquals(14,tokens.size());
    assertEquals(2,new HashSet<>(clients.values()).size());
  }

  @Test void a05RejectForeignCertificate() throws Exception {
    var certificate=org.mockito.Mockito.mock(java.security.cert.X509Certificate.class);
    org.mockito.Mockito.when(certificate.getEncoded()).thenReturn(new byte[]{1,2});
    var jwt=Jwt.withTokenValue("fixture").header("alg","RS256").claim("cnf",Map.of("x5t#S256","other")).build();
    assertThrows(SecurityException.class,()->RowControlGateway.verifyCertificate(jwt,certificate));
  }

  @Test void confirmationRoutesExist() throws Exception {
    var api=Class.forName("it.comune.trieste.ouf.onboarding.api.RowAuthorityApi");
    var paths=Arrays.stream(api.getDeclaredMethods()).map(m->m.getAnnotation(org.springframework.web.bind.annotation.PostMapping.class))
        .filter(Objects::nonNull).flatMap(a->Arrays.stream(a.value())).toList();
    for(String k:List.of("lot-candidates","lot-runs"))
      assertTrue(paths.contains("/api/internal/v1/onboarding/"+k+"/resolve"));
  }

  @Test void a16to18ReconcileOriginalRequestOnly() throws Exception {
    var request=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-execution.json"))).get("request");
    var key=hash(request);
    var raw=canonical(request).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertEquals(RowIngestionDecision.writeRequest(raw,key),RowIngestionDecision.writeRequest(raw,key));
    assertThrows(IllegalArgumentException.class,()->RowIngestionDecision.writeRequest(raw,hash(JSON.createObjectNode())));
  }

  @Test void a22NoFieldReviewAuthorityInTheCsvGrant() throws Exception {
    var vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-execution.json")));
    for(var key:List.of("reviewLots","reviewFields")) {
      ObjectNode pair=vector.get("pair").deepCopy();
      ((ObjectNode)pair.get("grant")).putArray(key).add("private");
      assertThrows(IllegalArgumentException.class,()->RowCsvGrant.validatePair(pair));
    }
  }

  @Test void a21UnavailableAuthority() {
    assertThrows(SourceApiFetchPort.Failure.class,()->RowControlGateway.periodicError(503,List.of("15")));
  }
}
