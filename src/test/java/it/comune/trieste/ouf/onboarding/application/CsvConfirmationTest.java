package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The DB supplies the frozen records and live decision IDs. No network or runtime credentials. */
class CsvConfirmationTest {
  private final JdbcClient db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
  private final RowControlGateway routes=mock(RowControlGateway.class);
  private final AuthorizationPolicyRegistry policies=mock(AuthorizationPolicyRegistry.class);
  private final Map<String,Object> row=new HashMap<>();
  private final List<Map<String,Object>> votes=new ArrayList<>();
  private final List<UUID> live=new ArrayList<>();
  private String tenant,source;
  private ObjectNode candidate,run,grant;
  private long until;

  private CsvExecutionAccess restart() {
    return new CsvExecutionAccess(db,policies,Optional.of(routes));
  }

  private PrincipalContext actor(String client,String scope) {
    return new PrincipalContext(client,tenant,PrincipalContext.ActorType.SERVICE,client,"1","issuer","audience",Set.of(scope));
  }

  @BeforeEach void frozen() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-execution.json")));
    var check=(ObjectNode)v.get("check");
    var facts=(ObjectNode)v.get("preflight");
    var expires=Instant.now().plusSeconds(25).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    until=expires.toEpochMilli();
    facts.put("expiresAt",expires.toString()).put("attestationExpiresAt",expires.toString());
    var proofs=v.at("/install/candidate/evidence/attestations");
    proofs.forEach(p->((ObjectNode)p).put("expiresAt",expires.toString()));
    var pair=RowCsvGrant.pair(facts,(ObjectNode)v.get("request"),check,proofs,(ObjectNode)v.at("/pair/grant/events"),
        expires,Instant.now());
    grant=(ObjectNode)pair.get("grant");
    tenant=facts.at("/scope/tenant").asText();
    source=facts.at("/scope/sourceId").asText();
    String binding=hash(facts);
    when(routes.csvProfile(tenant,source)).thenReturn(new RowControlGateway.PreflightRoute(null,binding));
    row.put("phase","EXECUTING");
    row.put("staging_ref","staging://fixture/approved");
    row.put("candidate",canonical(check));
    row.put("facts",canonical(facts));
    row.put("scope_hash",hash(facts.get("scope")).substring(7));
    row.put("practice_id",UUID.fromString(check.at("/mapping/onboardingVersionId").asText()));
    row.put("decision_id",UUID.fromString(check.at("/evidence/nativeDecision/decisionId").asText()));
    row.put("configuration_hash",check.at("/mapping/configurationHash").asText());
    row.put("content_hash",check.at("/asset/fileHash").asText());
    row.put("profile_id",UUID.fromString(check.at("/asset/unitProfileRef/profileId").asText()));
    row.put("live_bundle",canonical(check.get("publication")));
    row.put("publication_id",UUID.fromString(grant.path("publicationId").asText()));
    row.put("ingestion_run_id",UUID.fromString(grant.at("/lot/ingestionRunId").asText()));
    row.put("proofs",canonical(JSON.createObjectNode().set("items",proofs)));
    row.put("pair",canonical(pair));
    row.put("request_body",canonical(v.get("request")));
    for(var owner:List.of("ONBOARDING","AUTHORIZATION")) {
      votes.add(Map.of("producer",owner,"decision",canonical(RowIngestionDecision.response(grant,owner,true))));
      live.add(UUID.fromString(grant.at("/events/"+owner+"/0/eventId").asText()));
    }
    live.add(UUID.randomUUID());
    when(db.sql(contains("select p.source_id,p.practice_id from")).param("t",tenant).param(eq("key"),any(Object.class))
        .query().listOfRows()).thenReturn(List.of(Map.of("source_id",source,"practice_id",row.get("practice_id"))));
    when(db.sql(contains("for share")).param("s",source).query(String.class).optional()).thenReturn(Optional.of(source));
    when(db.sql(contains("select v.onboarding_version_id from")).param("t",tenant)
        .param("p",row.get("practice_id")).query(UUID.class).optional()).thenReturn(Optional.of((UUID)row.get("practice_id")));
    when(db.sql(contains("o.outcome_hash")).param("s",source).param("t",tenant).param("b",binding).param(eq("client"),any(Object.class))
        .param(eq("published"),anyBoolean()).param(eq("key"),any(Object.class)).query().listOfRows()).thenReturn(List.of(row));
    when(db.sql(contains("row_live_decision")).param("ref",facts.at("/scope/bundleRef").asText())
        .param(eq("until"),any(java.sql.Timestamp.class)).query(UUID.class).list()).thenReturn(live);
    row.put("proof_generation",0L);
    when(db.sql(contains("csv_assent")).param("generation",0L).param("p",row.get("practice_id")).query().listOfRows()).thenReturn(votes);
    candidate=facts.deepCopy().retain("scope","candidateHash","evidenceHash");
    run=JSON.createObjectNode().put("sourceId",source).put("operation","RAW")
        .put("ingestionRunId",row.get("ingestion_run_id").toString());
  }

  @Test void a09ExactCandidateTwoReadersAndNoExtension() {
    var owner=restart();
    for(var reader:List.of("i","u")) {
      var service=actor(reader,CsvExecutionAccess.CANDIDATE);
      var answer=owner.candidate(service,candidate);
      assertEquals(7,answer.size());
      assertEquals("APPROVED",answer.path("state").asText());
      assertEquals(until,answer.path("validUntil").longValue());
      assertThrows(SecurityException.class,()->owner.candidate(service,candidate.deepCopy().put("candidateHash",hash(run))));
      assertThrows(IllegalArgumentException.class,()->owner.candidate(service,candidate.deepCopy().put("extra",1)));
    }
  }

  @Test void a01a02a10a11a12a13a23BothVotesRequiredEvenAfterRestart() {
    doThrow(new SecurityException()).when(policies).requireExecution(
        argThat(a->"i".equals(a.servicePrincipalId())),eq(source),eq(CsvExecutionAccess.RUN));
    var service=actor("u",CsvExecutionAccess.RUN);
    var owner=restart();
    var answer=owner.run(service,run);
    assertEquals(11,answer.size());
    assertEquals(hash(grant),answer.get("grantHash").asText());
    assertEquals(until,answer.get("validUntil").asLong());
    assertThrows(SecurityException.class,()->owner.run(actor("i",CsvExecutionAccess.RUN),run));
    assertThrows(SecurityException.class,()->owner.run(service,run.deepCopy().put("sourceId","other")));
    assertThrows(SecurityException.class,()->owner.run(service,run.deepCopy().put("operation","QUERY")));
    for(int i=0;i<2;i++) {
      var original=votes.get(i);
      var role=(String)original.get("producer");
      votes.set(i,Map.of("producer",role,"decision",canonical(RowIngestionDecision.response(grant,role,false))));
      assertThrows(SecurityException.class,()->restart().run(service,run));
      votes.set(i,original);
    }
    live.removeFirst();
    assertThrows(SecurityException.class,()->restart().run(service,run));
    assertThrows(SecurityException.class,()->restart().file(actor("i","ouf.internal.object-storage.read"),"staging://fixture/approved"));
  }

  @Test void a03SelectorsMustAgreeWithTheAuthorizedWork() {
    var owner=restart();
    var grantRequest=(ObjectNode)parse(((String)row.get("request_body")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var caller=actor("i","ouf.onboarding.lot-grant.request");
    assertEquals(source,owner.grant(caller,grantRequest));
    ((ObjectNode)grantRequest.at("/lot/scope")).put("sourceId","other");
    assertThrows(SecurityException.class,()->owner.grant(caller,grantRequest));
    var lot=(ObjectNode)grant.get("lot");
    var writer=actor("i",RowExchange.WRITE);
    assertThrows(SecurityException.class,()->owner.outcome(writer,lot.deepCopy().put("lotId",UUID.randomUUID().toString())));
    String ref=grant.at("/scope/bundleRef").asText();
    outcome("BLOCKED",1);
    owner.outcome(writer,lot);
    owner.publication(writer,source,ref,RowExchange.WRITE);
    assertThrows(SecurityException.class,()->owner.publication(actor("u",RowExchange.READ),source,ref,RowExchange.READ));
    assertThrows(SecurityException.class,()->owner.file(actor("i","ouf.internal.object-storage.read"),"staging://fixture/approved"));
  }

  private void outcome(String phase,int count) {
    var event=JSON.createObjectNode().put("status","BLOCKED".equals(phase)?"BLOCKED":"COMPLETE")
        .put("handoffCount",count).put("handoffsHash",hash(run));
    event.set("lot",grant.get("lot"));
    var digest=hash(event);
    row.put("receipt_id",UUID.randomUUID());
    row.put("outcome_hash",digest);
    row.put("artifact",canonical(event.put("outcomeHash",digest)));
    row.put("phase",phase);
  }

  @Test void a21UdpHandoffsMayPrecedeLocalOutcomeButPromotionMustWait() {
    var udp=actor("u",CsvExecutionAccess.RUN);
    for(String op:List.of("HANDOFF","OUTCOME"))
      assertEquals(hash(grant),restart().run(udp,run.deepCopy().put("operation",op)).get("grantHash").asText());
    var promote=run.deepCopy().put("operation","PROMOTE");
    var wait=assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,()->restart().run(udp,promote));
    assertEquals(503,wait.status().value());
    assertEquals(1L,wait.properties().get("retryAfter"));
    outcome("PROMOTING",2);
    assertEquals(hash(grant),restart().run(udp,promote).get("grantHash").asText());
    row.put("outcome_hash",hash(run));
    assertThrows(SecurityException.class,()->restart().run(udp,promote));
  }

  @Test void blockedOutcomeAllowsOnlyOriginalNonemptyPrefixAndReceipt() {
    var udp=actor("u",CsvExecutionAccess.RUN);
    outcome("BLOCKED",1);
    var handoff=run.deepCopy().put("operation","HANDOFF");
    assertEquals(hash(grant),restart().run(udp,handoff).get("grantHash").asText());
    for(String op:List.of("RAW","PROMOTE"))
      assertThrows(SecurityException.class,()->restart().run(udp,run.deepCopy().put("operation",op)));
    outcome("BLOCKED",0);
    assertThrows(SecurityException.class,()->restart().run(udp,handoff));
    assertEquals(hash(grant),restart().run(udp,run.deepCopy().put("operation","OUTCOME")).get("grantHash").asText());
    live.clear();
    assertThrows(SecurityException.class,()->restart().run(udp,run.deepCopy().put("operation","OUTCOME")));
  }

  @Test void a14OnlyBoundFileAndNoNewAcquisitionDuringReconciliation() {
    var owner=restart();
    var actor=actor("i","ouf.internal.object-storage.read");
    assertEquals(row.get("content_hash"),owner.file(actor,"staging://fixture/approved"));
    assertThrows(SecurityException.class,()->owner.file(actor,"staging://fixture/elsewhere"));
    outcome("PROMOTING",2);
    assertThrows(SecurityException.class,()->owner.file(actor,"staging://fixture/approved"));
    // Ingestion has no new reading. UDP may still write the original of the same lot again, if it lost it.
    for(String op:List.of("RAW","HANDOFF","OUTCOME","PROMOTE"))
      assertEquals(op,owner.run(actor("u",CsvExecutionAccess.RUN),run.deepCopy().put("operation",op)).get("operation").asText());
  }
}
