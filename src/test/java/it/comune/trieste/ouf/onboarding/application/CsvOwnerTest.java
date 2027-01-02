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
  @Test void rehearsalReadsOnlyTheLocalProfileBeforeHumanConfirmation() {
    var profile=new RowControlGateway.PreflightRoute(new RowPeriodicGrant.Profile("client","pin",
        RowCsvGrant.CONTENT,Instant.now().plusSeconds(600)),"binding");
    var gateway=org.mockito.Mockito.mock(RowControlGateway.class);
    org.mockito.Mockito.when(gateway.csvProfile("tenant","draft")).thenThrow(new SecurityException("not yet approved"));
    org.mockito.Mockito.when(gateway.rehearsalProfile("tenant","draft")).thenReturn(profile);
    var worker=new RowCsvExecution(null,null,Optional.of(gateway),null,null,
        new RuntimePublicationEnvelope(JSON,"tenant",2097152),null,null,null);
    Map.of("reader","worker-i","udp","worker-u","tenant","tenant")
        .forEach((name,value)->org.springframework.test.util.ReflectionTestUtils.setField(worker,name,value));
    assertSame(profile,worker.rehearsalRoute("tenant","draft"));
    org.mockito.Mockito.verify(gateway).rehearsalProfile("tenant","draft");
    org.mockito.Mockito.verifyNoMoreInteractions(gateway);
  }

  @Test void contract103AndResumption() {
    var out=new HashMap<String,Object>();
    var phases=List.of("PREFLIGHT","HELD","CHECKING","INSTALLING","EXECUTING","PROMOTING","BLOCKED");
    var states=List.of("CANDIDATE_FROZEN","HELD","RESERVED","PUBLISHED","AUTHORIZED","OUTCOME_READY","BLOCKED");
    for(int i=0;i<phases.size();i++) {
      RowCsvExecution.describe(out,phases.get(i),null,null);
      RowSchema.next(out.get("next"));
      assertEquals(states.get(i),out.get("state"));
      assertEquals(i==6?"BLOCKED":"POLL",((Map<?,?>)out.get("next")).get("action"));
    }
  }

  @Test void a04to08SingleScopeAndSeparateApiBranch() {
    var key=new RowControlGateway.Key("town","$CSV","ONBOARDING","UDP","HEAD");
    var route=new RowControlGateway.Route(null,null,null,null,null,null,key,"client","read");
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
    var api=new RowControlGateway.Route(null,null,null,null,null,null,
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
    assertEquals(15,tokens.size()); // The last one is the optional question about an original.
    assertEquals(2,new HashSet<>(clients.values()).size());
  }

  /** The exchange host refuses plain messages, the ordinary one serves every practice without vocabularies. */
  @Test void onlyNegotiatedMessagesUseTheExchangeHost() {
    var plain=java.net.URI.create("https://plain.test/x");
    var exchange=java.net.URI.create("https://exchange.test/x");
    var key=new RowControlGateway.Key("town","$CSV","ONBOARDING","INGESTION_RUNTIME","PREFLIGHT");
    var route=new RowControlGateway.Route(plain,exchange,null,null,null,null,key,"client","read");
    var facts=JSON.createObjectNode().put("reserved",true);
    assertEquals(plain,route.target(facts));
    facts.putArray("extensions").add(CodelistProfiles.V3);
    assertEquals(exchange,route.target(facts));
    var candidate=JSON.createObjectNode();
    var leaf=candidate.putObject("mapping").putArray("include").addObject().put("field","seats");
    assertEquals(plain,route.target(candidate));
    leaf.putObject("codelist").put("contract",CodelistCsvV2.PUBLISHED3);
    assertEquals(exchange,route.target(candidate));
    assertEquals(plain,new RowControlGateway.Route(plain,null,null,null,null,null,key,"client","read").target(candidate));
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

  @Test void wrongIdempotencyKeyIsRejected() throws Exception {
    var request=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-execution.json"))).get("request");
    var key=hash(request);
    var raw=canonical(request).getBytes(java.nio.charset.StandardCharsets.UTF_8);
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

  @Test void onlyDurableMatchingOutcomesOpenPromotionOrPrefixReconciliation() throws Exception {
    var pair=(ObjectNode)parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-execution.json"))).get("pair");
    var event=JSON.createObjectNode().put("status","BLOCKED").put("handoffCount",1).put("handoffsHash",hash(pair));
    event.set("lot",pair.at("/command/lot"));
    String digest=hash(event);
    event.put("outcomeHash",digest);
    CsvExecutionAccess.verifyOutcome("BLOCKED",pair,event,digest);
    assertThrows(SecurityException.class,()->CsvExecutionAccess.verifyOutcome("PROMOTING",pair,event,digest));
    assertThrows(SecurityException.class,()->CsvExecutionAccess.verifyOutcome("BLOCKED",pair,
        event.deepCopy().put("handoffCount",2),digest));
    var other=pair.deepCopy();
    ((ObjectNode)other.at("/command/lot")).put("ingestionRunId",UUID.randomUUID().toString());
    assertThrows(SecurityException.class,()->CsvExecutionAccess.verifyOutcome("BLOCKED",other,event,digest));
    var handoff=RowCsvFlow.Operation.HANDOFF;
    RowCsvFlow.requireRun("BLOCKED",handoff,event);
    assertThrows(SecurityException.class,()->RowCsvFlow.requireRun("BLOCKED",handoff,event.deepCopy().put("handoffCount",0)));
    assertThrows(SecurityException.class,()->RowCsvFlow.requireRun("PROMOTING",RowCsvFlow.Operation.PROMOTE,null));
    var pending=assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,
        ()->RowCsvFlow.requireRun("EXECUTING",RowCsvFlow.Operation.PROMOTE,null));
    assertEquals(503,pending.status().value());
    assertEquals(1L,pending.properties().get("retryAfter"));
  }

  @Test void canonicalNextValidatesTerminalStatesAndClosedShape() {
    var out=new HashMap<String,Object>();
    var outcome=JSON.createObjectNode().put("represented",1).put("status","COMPLETE");
    for(String k:List.of("blocks","anomalies","excluded")) outcome.putArray(k);
    RowCsvExecution.describe(out,"VISIBLE",JSON.createObjectNode().put("bundleRef","ref").put("typeCode","kind"),outcome);
    ObjectNode next=JSON.valueToTree(RowSchema.next(out.get("next")));
    assertEquals("DONE",next.get("action").asText());
    assertThrows(IllegalArgumentException.class,()->RowSchema.next(next.deepCopy().put("message","wrong")));
    assertThrows(IllegalArgumentException.class,()->RowSchema.next(next.deepCopy().put("action","POLL")));
    assertThrows(IllegalArgumentException.class,()->RowSchema.next(next.deepCopy().put("deadline","invalid")));
  }

  @Test void waitingUpdatesTheCanonicalMessage() {
    var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.class,
        org.mockito.Mockito.RETURNS_DEEP_STUBS);
    var id=UUID.randomUUID();
    var now=Instant.now();
    Map<String,Object> row=Map.of("phase","PREFLIGHT","started_at",java.sql.Timestamp.from(now),
        "next_at",java.sql.Timestamp.from(now.plusSeconds(60)));
    org.mockito.Mockito.when(db.sql(org.mockito.ArgumentMatchers.anyString()).param("p",id).query().listOfRows())
        .thenReturn(List.of(row));
    org.mockito.Mockito.when(db.sql(org.mockito.ArgumentMatchers.anyString()).param("p",id)
        .param(org.mockito.ArgumentMatchers.eq("passing"),org.mockito.ArgumentMatchers.any())
        .query(org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Optional<String>>>any()).optional())
        .thenReturn(Optional.of(Optional.empty()));
    var channel=org.mockito.Mockito.mock(RowControlGateway.class);
    org.mockito.Mockito.when(channel.csvProfile(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any()))
        .thenReturn(new RowControlGateway.PreflightRoute(null,"routes"));
    var worker=new RowCsvExecution(db,null,Optional.of(channel),null,null,null,null,null,null);
    var out=new HashMap<String,Object>();
    out.put("sourceId","fixture");
    out.put("onboardingVersionId",id);
    worker.progress(id,out);
    var next=(Map<?,?>)out.get("next");
    RowSchema.next(next);
    assertEquals(out.get("message"),next.get("userMessage"));
    assertFalse(next.containsKey("message"));
  }
}
