package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CodelistMixedTest {
  private final ObjectNode vectors=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
  private final ObjectNode pin=vectors.withObject("/PIN_CSV_MIXED/response/body").deepCopy();
  private final String tenant=pin.required("tenant").asText();
  private final JdbcClient db=mock(JdbcClient.class);
  private final JdbcClient.StatementSpec sql=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
  private final java.sql.ResultSet row=mock(java.sql.ResultSet.class);
  private final RowSemantic semantic=mock(RowSemantic.class);
  private final SourceApiRecovery recovery=mock(SourceApiRecovery.class);
  private final PrincipalContext human=new PrincipalContext("operator",tenant,PrincipalContext.ActorType.HUMAN,
      "mcp","session","issuer","audience",Set.of(ManagedOnboardingReviewService.PREPARE,"ouf.managed-source.onboarding.create"));
  private RowCsvPractice practice;
  private RowModelArchive.Scope scope;

  CodelistMixedTest() throws Exception {}

  private void draft(ObjectNode args) throws Exception {
    var history=vectors.at("/PROPOSE_MIXED/history");
    scope=new RowModelArchive.Scope(UUID.fromString(pin.get("practiceRef").asText()),
        UUID.fromString(args.get("analysisId").asText()));
    var csv=history.get("csv").asText().getBytes(StandardCharsets.UTF_8);
    var proofs=RowCsv.prove(pin.get("sourceId").asText(),pin.get("unitProfileRef"),"prisma-projection-1",";",csv,pin.at("/readerProofs/contract").asText());
    assertEquals(pin.get("readerProofs"),proofs.transport());
    var stored=pin.<ObjectNode>deepCopy();
    stored.remove(List.of("readerProofs","practiceState","evidenceHashes"));
    stored.set("observedDate",history.get("observedDate"));

    when(db.sql(anyString())).thenReturn(sql);
    when(sql.update()).thenReturn(1);
    // The practice was never refused for its rows.
    var never=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var nothing=mock(JdbcClient.MappedQuerySpec.class);
    when(nothing.optional()).thenReturn(Optional.empty());
    doReturn(nothing).when(never).query(org.mockito.ArgumentMatchers.<RowMapper<Object>>any());
    when(db.sql(contains("csv_row_refusal"))).thenReturn(never);
    // The columns of this practice already have their permanent identity.
    var registered=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var known=mock(JdbcClient.MappedQuerySpec.class);
    when(known.single()).thenReturn(true);
    doReturn(known).when(registered).query(Boolean.class);
    when(db.sql(contains("ouf_onboarding.source_column_version"))).thenReturn(registered);
    var strings=mock(JdbcClient.MappedQuerySpec.class);
    when(sql.query(String.class)).thenReturn(strings);
    when(strings.list()).thenReturn(List.of(pin.at("/evidenceHashes/0").asText()));
    when(row.getObject(1,UUID.class)).thenReturn(scope.practiceRef());
    when(row.getString(2)).thenReturn(pin.get("sourceId").asText());
    when(row.getString(3)).thenReturn(human.issuer());
    when(row.getString(4)).thenReturn(human.subjectId());
    when(row.getString("issuer")).thenReturn(human.issuer());
    when(row.getString("subject_id")).thenReturn(human.subjectId());
    when(row.getObject("asset_id",UUID.class)).thenReturn(UUID.fromString(pin.get("assetId").asText()));
    when(row.getString("source_document")).thenReturn(canonical(proofs.source()));
    when(row.getString("document")).thenReturn(canonical(stored));
    when(row.getString("reader_pin_hash")).thenReturn(hash(stored));
    when(row.getString("reader_contract")).thenReturn(proofs.full().get("contract").asText());
    when(row.getString("full_document")).thenReturn(canonical(proofs.full()));
    when(row.getString("full_hash")).thenReturn(hash(proofs.full()));
    when(row.getString("transport")).thenReturn(canonical(proofs.transport()));
    when(row.getString("proof_hash")).thenReturn(hash(proofs.transport()));
    when(row.getString("batch_id")).thenReturn(args.get("batchId").asText());
    when(row.getObject("analysis_id",UUID.class)).thenReturn(scope.analysisId());
    when(row.getObject("reader_revision",Integer.class)).thenReturn(args.required("expectedRevision").intValue());
    when(row.getString("phase")).thenReturn("DRAFT");
    when(row.getInt("version")).thenReturn(1);
    when(sql.query(org.mockito.ArgumentMatchers.<RowMapper<Object>>any())).thenAnswer(call->{
      var result=mock(JdbcClient.MappedQuerySpec.class);
      var mapped=call.<RowMapper<Object>>getArgument(0).mapRow(row,0);
      when(result.optional()).thenReturn(Optional.of(mapped));
      return result;
    });

    when(semantic.codesEnabled()).thenReturn(true);
    when(semantic.readerCatalog(tenant,false)).thenReturn(new RowSemantic.Release(pin.get("catalog"),pin.get("generation")));
    when(semantic.checkpoint(any(),any(),eq(false),any())).thenReturn(mock(CodelistCheckpoint.class));
    var grants=mock(AuthorizationPolicyRegistry.class,RETURNS_DEEP_STUBS);
    when(grants.authorizeActive(any(),any(),any(),any(),any()).allowed()).thenReturn(true);
    var files=mock(ManagedFileService.class);
    when(files.confirmed(UUID.fromString(pin.get("assetId").asText()),proofs.source().at("/projection/header"))).thenReturn(true);
    when(files.fileProfile(any(),any())).thenReturn(Map.of("metadata",Map.of()));
    when(files.boundSource(any(),eq("table:0"))).thenReturn(pin.get("sourceId").asText());
    ObjectProvider<ManagedFileStagingStore> storage=mock(ObjectProvider.class);
    var store=mock(ManagedFileStagingStore.class);
    when(storage.getObject()).thenReturn(store);
    when(store.get(any())).thenReturn(csv);
    practice=new RowCsvPractice(db,new TransactionTemplate(mock(PlatformTransactionManager.class)),files,null,
        semantic,mock(RowModelArchive.class),grants,recovery,storage);
    setField(practice,"execution",mock(RowCsvExecution.class));
    setField(practice,"readerProofs",true);
    setField(practice,"mcp","mcp");
    setField(practice,"verifier","semantic");
    for (String key:List.of("pageRows","pageBytes")) setField(practice,key,1);
    for (String key:List.of("schema","policy","environment")) setField(practice,key,"test");
    for (String key:List.of("ingestion","udp")) setField(practice,key,RowV2.CONTRACTS);
    setField(practice,"since","2026-03-01T00:00:00Z");
  }

  /** Every field of the shared contract is there. The step to take is told by the practice, never as finished. */
  private static void continues(JsonNode expected,JsonNode told) {
    for (var field:expected.properties())
      if (!"next".equals(field.getKey())) assertEquals(field.getValue(),told.get(field.getKey()),field.getKey());
    assertFalse(told.required("terminal").booleanValue());
    assertEquals("source.onboarding.read",told.at("/next/tool").asText());
    assertEquals(told.get("next"),told.get("resume"));
  }

  @Test void replayOpeningAndReadChatProjectionsWithReaders() throws Exception {
    var command=vectors.withObject("/OPEN_MIXED/request/body");
    var args=command.withObject("/Arguments");
    var query=vectors.withObject("/PIN_CHAT_MIXED/request/query");
    pin.set("practiceRef",query.required("practiceRef"));
    draft(args);
    when(row.getBoolean("column_access_enabled")).thenReturn(true);
    var taken=mock(JdbcClient.MappedQuerySpec.class);
    when(taken.single()).thenReturn(false);
    when(sql.query(Boolean.class)).thenReturn(taken); // No later analysis has taken this draft.
    // The first lookup replays the persisted intent. Subsequent GETs resolve the source by profile.
    when(row.getString(2)).thenReturn(hash(args),pin.required("sourceId").asText());
    var output=JSON.createObjectNode();
    output.set("OPEN_MIXED",JSON.valueToTree(practice.open(human,args,command.required("CorrelationID").asText())));
    var mcp=new PrincipalContext("worker",tenant,PrincipalContext.ActorType.SERVICE,"mcp","acr","issuer","audience",
        Set.of(RowCsvPractice.PIN));
    var profile=UUID.fromString(query.required("profileId").asText());
    int version=query.required("profileVersion").intValue();
    ObjectNode context=query.deepCopy().without(List.of("profileId","profileVersion"));
    output.set("PIN_CHAT_MIXED",practice.pin(mcp,()->human,profile,version,context));
    var source=vectors.at("/SOURCE_CHAT_MIXED/request/query");
    output.set("SOURCE_CHAT_MIXED",practice.source(mcp,()->human,UUID.fromString(source.required("profileId").asText()),
        source.required("profileVersion").intValue()));
    Files.writeString(Path.of("target/native-reader-opening.json"),canonical(output));
    var projected=output.withObject("/SOURCE_CHAT_MIXED");
    var schema=projected.required("source");
    var readers=projected.required("readerProofs");
    var expectedOpen=vectors.withObject("/OPEN_MIXED/response/body").deepCopy().put("profileHash",hash(schema));
    continues(expectedOpen,output.required("OPEN_MIXED"));
    var expectedPin=vectors.withObject("/PIN_CHAT_MIXED/response/body").deepCopy()
        .put("profileHash",hash(schema)).put("columnCount",3).put("verification","PROFILE_VERIFIED");
    expectedPin.set("unitProfileRef",schema.required("unitProfileRef"));
    expectedPin.withObject("/typedColumns").put("proofHash",hash(readers));
    var keys=expectedPin.putArray("keyDecisions");
    for(int i=0;i<3;i++) keys.addObject().put("ordinal",i).put("code","UNKNOWN");
    assertEquals(expectedPin,output.required("PIN_CHAT_MIXED"));
    var expectedSource=vectors.withObject("/SOURCE_CHAT_MIXED/response/body").deepCopy();
    expectedSource.set("source",CodelistChatProjection.source(expectedSource.required("source")));
    expectedSource.set("readerProofs",CodelistChatProjection.readers(pin.get("readerProofs"))
        .put("profileHash",hash(schema)).put("columnCount",3));
    assertEquals(expectedSource,projected);
    for (String field:List.of("columnHash","fileHash","observed","validCount","distinctCount"))
      assertTrue(output.findValues(field).isEmpty(),field);
    assertThrows(IllegalArgumentException.class,()->practice.pin(mcp,()->human,profile,version));
    context.put("expectedRevision",17);
    assertThrows(IllegalArgumentException.class,()->practice.pin(mcp,()->human,profile,version,context));
  }

  @Test void onlySemanticDiscoveryReceivesTheTechnicalAndBothPublicDocuments() throws Exception {
    var args=vectors.withObject("/PROPOSE_MIXED/request/body/Arguments");
    draft(args);
    when(row.getBoolean("column_access_enabled")).thenReturn(true);
    var service=new PrincipalContext("worker",tenant,PrincipalContext.ActorType.SERVICE,"semantic","acr","issuer","audience",
        Set.of(RowCsvPractice.PIN));
    var mcp=new PrincipalContext("worker",tenant,PrincipalContext.ActorType.SERVICE,"mcp","acr","issuer","audience",
        Set.of(RowCsvPractice.PIN));
    var profile=UUID.fromString(pin.at("/unitProfileRef/profileId").asText());
    int version=pin.at("/unitProfileRef/profileVersion").intValue();
    var selectors=JSON.createObjectNode();
    for (String key:List.of("practiceRef","batchId","analysisId","expectedRevision")) selectors.set(key,args.required(key));
    var compact=practice.pin(mcp,()->human,profile,version,selectors);
    var projected=practice.source(mcp,()->human,profile,version);
    var discovery=practice.pin(service,()->null,profile,version);
    assertEquals(3,discovery.size());
    assertEquals(practice.pin(service,()->null,profile,version,selectors),discovery.get("pin"));
    assertEquals(compact,discovery.get("csvPin"));
    assertEquals(projected,discovery.get("csvSource"));
    assertTrue(discovery.at("/pin/readerProofs").has("fileHash"));
    for (var doc:List.of(compact,projected))
      for (String key:List.of("pin","csvPin","csvSource","fileHash","columnHash","validCount","observed","evidenceHashes"))
        assertTrue(doc.findValues(key).isEmpty(),key);
    assertThrows(SecurityException.class,()->practice.pin(mcp,()->null,profile,version));
  }

  @Test void proposeReadsTypedPinBeforeRecordingCodelistReceipt() throws Exception {
    var args=vectors.withObject("/PROPOSE_MIXED/request/body/Arguments");
    draft(args);
    var reply=(ObjectNode)vectors.at("/VERIFY_MIXED/response/body");
    var service=new PrincipalContext("worker",tenant,PrincipalContext.ActorType.SERVICE,"semantic","acr","issuer","audience",
        Set.of(RowCsvPractice.PIN));

    when(semantic.codelistCsv(eq(tenant),any(),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      call.getArgument(2,Runnable.class).run();
      var context=JSON.createObjectNode();
      var keys=List.of("practiceRef","batchId","analysisId","expectedRevision");
      for (String key:keys) if (request.has(key)) context.set(key,request.get(key));
      java.util.function.Function<ObjectNode,ObjectNode> read=echo->practice.pin(service,()->null,
          UUID.fromString(request.get("profileId").asText()),request.get("profileVersion").intValue(),echo);
      assertEquals(pin,read.apply(context.isEmpty()?null:context));
      assertEquals(vectors.at("/VERIFY_MIXED/request/body"),request);
      assertEquals(pin,read.apply(null).required("pin"));
      for (String key:keys) {
        var bad=context.deepCopy();
        bad.remove(key);
        assertEquals(RowCsvReaderProofs.BINDING,assertThrows(IllegalArgumentException.class,()->read.apply(bad)).getMessage());
        if (key.equals("expectedRevision")) bad.put(key,1);
        else bad.put(key,key.equals("batchId")?"b".repeat(64):UUID.randomUUID().toString());
        assertEquals(RowCsvReaderProofs.BINDING,assertThrows(IllegalArgumentException.class,()->read.apply(bad)).getMessage());
      }
      return reply;
    });
    // The following R1 assessment stays queued, after the vocabulary receipt is saved.
    var work=mock(SourceApiRecovery.Assessment.class,RETURNS_DEEP_STUBS);
    when(work.tenant()).thenReturn(tenant);
    when(work.practice()).thenReturn(scope.practiceRef());
    when(work.revision()).thenReturn(1);
    when(work.lease().reader()).thenReturn(true);
    when(work.lease().dispatchUntil()).thenReturn(System.nanoTime()-1);
    when(recovery.enqueue(tenant,scope.practiceRef(),1)).thenAnswer(call->{
      when(row.getInt("version")).thenReturn(2);
      when(row.getInt("revision")).thenReturn(1);
      when(row.getString("phase")).thenReturn("VERIFYING");
      return work;
    });
    when(row.getBoolean("column_access_enabled")).thenReturn(true);
    pin.put("accessPolicyRef",RowV2.CSV_POLICY);
    RowCsvAccessTest.restrict(args.withObject("/basis"));
    var result=practice.propose(()->human,scope,1,ChatUnitFixture.proposal(args));
    continues(vectors.at("/PROPOSE_MIXED/response/body"),JSON.valueToTree(result));
    verify(sql).param("receipt",canonical(reply.required("receipt")));
    verify(sql).param("candidate",canonical(reply.required("candidate")));
  }
}
