package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import java.nio.file.*;
import java.sql.ResultSet;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class CodelistSourceTest {
  private final JdbcClient db=mock(JdbcClient.class);
  private final RowModelArchive archive=spy(new RowModelArchive(db));
  private final RowDraft drafts=mock(RowDraft.class);
  private final AuthorizationPolicyRegistry grants=mock(AuthorizationPolicyRegistry.class);
  private final CodelistSource source=new CodelistSource(db,archive,drafts,grants);
  private final ResultSet reservation=mock(ResultSet.class), original=mock(ResultSet.class);
  private ObjectNode probe,request,head;
  private PrincipalContext actor(String scope) {
    return new PrincipalContext("service","t1",PrincipalContext.ActorType.SERVICE,"reader","acr","issuer","audience",Set.of(scope));
  }

  // Exercise the real row mappers. PostgreSQL tests check the predicates and locks.
  @SuppressWarnings("unchecked")
  private void row(String table,ResultSet row) {
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(contains(table))).thenReturn(statement);
    when(statement.query(any(RowMapper.class))).thenAnswer(call->{
      var query=mock(JdbcClient.MappedQuerySpec.class);
      var mapped=call.<RowMapper<?>>getArgument(0).mapRow(row,0);
      when(query.optional()).thenReturn(Optional.of(mapped));
      when(query.list()).thenReturn(List.of(mapped));
      return query;
    });
  }

  @BeforeEach void setup() throws Exception {
    var vectors=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
    probe=vectors.at("/PROBE_MANDATE/request/body").deepCopy();
    request=probe.withObject("/request");
    head=vectors.at("/PIN_API/response/body").deepCopy();
    head.remove(List.of("practiceState","evidenceHashes"));
    var profile=head.deepCopy().put("pinVersion",1).put("catalogHash",request.get("catalogHash").asText());
    var ref=SourceUnitProfiles.Reference.parse(head.get("unitProfileRef"));
    when(reservation.getString(1)).thenReturn(canonical(head));
    when(reservation.getString(2)).thenReturn("owner");
    when(reservation.getString(3)).thenReturn("a".repeat(64));
    when(reservation.getString(4)).thenReturn(request.get("operationId").asText());
    when(reservation.getString(5)).thenReturn(hash(profile));
    when(reservation.getObject(7,UUID.class)).thenReturn(UUID.randomUUID());
    when(reservation.getLong(8)).thenReturn(1L);
    when(reservation.getTimestamp(9)).thenReturn(java.sql.Timestamp.from(java.time.Instant.parse(request.get("expiresAt").asText())));
    when(original.getString(1)).thenReturn("REVOKED");
    row("ouf_onboarding.codelist_preliminary",reservation);
    row("ouf_authorization.analysis_mandate_api",original);
    var policy=mock(JdbcClient.StatementSpec.class,RETURNS_DEEP_STUBS);
    when(db.sql(contains("active_policy_bundle"))).thenReturn(policy);
    when(policy.query(Long.class).optional()).thenReturn(Optional.of(1L));
    ReflectionTestUtils.setField(source,"ingestion","reader");
    ReflectionTestUtils.setField(source,"semantic","verifier");
    ReflectionTestUtils.setField(archive,"installation","test");
    ReflectionTestUtils.setField(archive,"issuer","issuer");
    ReflectionTestUtils.setField(archive,"workload","mcp");
    var provider=mock(org.springframework.beans.factory.ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(mock(AnalysisMandateRegistry.class));
    ReflectionTestUtils.setField(archive,"mandates",provider);
    doThrow(new SecurityException()).when(archive).mandate("t1","owner","a".repeat(64));
    doReturn(UUID.fromString(head.get("practiceRef").asText())).when(archive).resolve("t1","owner",ref.profileId());
    when(drafts.unit("t1","src1",head.get("unitProfileRef"))).thenReturn(Optional.of(profile));
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(
        new AuthorizationDecision(true,"ALLOW","test","test",1));
  }

  @ParameterizedTest @ValueSource(strings={"REVOKED","EXPIRED"})
  void onlyTheBoundProbeReportsTermination(String state) throws Exception {
    when(original.getString(1)).thenReturn(state);
    var expected=JSON.createObjectNode().put("contract","ouf.codelist.probe-mandate-terminal.v1")
        .put("authorized",true).put("healthy",false).put("status",state).put("requestHash",hash(request))
        .put("generation",request.get("generation").asText()).put("fence",probe.get("fence").longValue())
        .put("operation","MANDATE").put("dependency","SOURCE");
    expected.putObject("pin");
    assertEquals(expected,source.answer(actor(CodelistSource.PROBE),probe,true));
    var ticket=JSON.createObjectNode().put("action","MANDATE").put("fence",0);
    ticket.set("request",request);
    assertThrows(SecurityException.class,()->source.answer(actor(CodelistSource.MANDATE),ticket,false));
  }

  @Test void legacyReadySchemaOnlyAcceptsCurrentAndNeverResumesFromATerminalProof() throws Exception {
    var exchange=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/exchange.schema.json")));
    var schema=JSON.createObjectNode();
    var defs=schema.putObject("$defs");
    for (String name:List.of("readyMANDATE","generation")) defs.set(name,exchange.path("$defs").required(name));
    var legacy=CodelistContractTest.load(schema);
    var actor=actor(CodelistSource.PROBE);
    when(original.getString(1)).thenReturn("ACTIVE");
    // Active row with failed authorization is still a denial.
    assertThrows(SecurityException.class,()->source.answer(actor,probe,true));
    doReturn(SourceUnitProfiles.Reference.parse(head.get("unitProfileRef"))).when(archive)
        .mandate("t1","owner","a".repeat(64));
    var current=source.answer(actor,probe,true);
    legacy.part("readyMANDATE",current);
    assertFalse(current.has("contract"));
    when(original.getBoolean(2)).thenReturn(true);
    var elapsed=source.answer(actor,probe,true);
    assertEquals("EXPIRED",elapsed.required("status").asText());
    assertThrows(IllegalArgumentException.class,()->legacy.part("readyMANDATE",elapsed));
    when(original.getString(1)).thenReturn("REVOKED");
    var revoked=source.answer(actor,probe,true);
    assertEquals("REVOKED",revoked.required("status").asText());
    assertThrows(IllegalArgumentException.class,()->legacy.part("readyMANDATE",revoked));
  }

  @Test void absentOrAmbiguousRegistryEvidenceIsUnavailable() {
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(contains("analysis_mandate_api"))).thenReturn(statement);
    var rows=mock(JdbcClient.MappedQuerySpec.class);
    doReturn(rows).when(statement).query(any(RowMapper.class));
    var revoked=RowModelArchive.MandateState.REVOKED;
    when(rows.list()).thenReturn(List.of(),List.of(revoked,revoked));
    for (int attempt=0;attempt<2;attempt++) {
      var failure=assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,
          ()->source.answer(actor(CodelistSource.PROBE),probe,true));
      assertEquals(503,failure.status().value());
    }
  }

  @Test void noTerminalInformationWithoutAuthorityOrBinding() throws Exception {
    var actor=actor(CodelistSource.PROBE);
    assertThrows(SecurityException.class,()->source.answer(actor(CodelistSource.MANDATE),probe,true));
    assertThrows(IllegalArgumentException.class,()->source.answer(actor,probe.deepCopy().put("fence",0),true));
    assertThrows(IllegalArgumentException.class,()->source.answer(actor,probe.deepCopy().put("operation","SNAPSHOT"),true));
    var drift=probe.deepCopy();
    drift.withObject("/request").put("generation","urn:other");
    assertThrows(SecurityException.class,()->source.answer(actor,drift,true));
    drift.withObject("/request").set("generation",request.required("generation"));
    drift.withObject("/request").put("operationId","sha256:"+"f".repeat(64));
    assertThrows(SecurityException.class,()->source.answer(actor,drift,true));
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(
        new AuthorizationDecision(false,"DENY","test","test",1));
    assertThrows(SecurityException.class,()->source.answer(actor,probe,true));
    verifyNoInteractions(original);
  }
}
