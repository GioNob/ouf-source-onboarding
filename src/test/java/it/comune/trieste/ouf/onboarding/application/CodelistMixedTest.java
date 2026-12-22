package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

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
  @Test void proposeReadsTypedPinBeforeRecordingCodelistReceipt() throws Exception {
    var vectors=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
    var args=vectors.at("/PROPOSE_MIXED/request/body/Arguments");
    var history=vectors.at("/PROPOSE_MIXED/history");
    var pin=vectors.at("/PIN_CSV_MIXED/response/body");
    var reply=(ObjectNode)vectors.at("/VERIFY_MIXED/response/body");
    var tenant=pin.get("tenant").asText();
    var scope=new RowModelArchive.Scope(UUID.fromString(args.get("practiceRef").asText()),
        UUID.fromString(args.get("analysisId").asText()));
    var csv=history.get("csv").asText().getBytes(StandardCharsets.UTF_8);
    var proofs=RowCsv.prove(pin.get("sourceId").asText(),pin.get("unitProfileRef"),"prisma-projection-1",";",csv);
    assertEquals(pin.get("readerProofs"),proofs.transport());
    var stored=pin.<ObjectNode>deepCopy();
    stored.remove(List.of("readerProofs","practiceState","evidenceHashes"));
    stored.set("observedDate",history.get("observedDate"));

    var human=new PrincipalContext("operator",tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        Set.of(ManagedOnboardingReviewService.PREPARE));
    var service=new PrincipalContext("worker",tenant,PrincipalContext.ActorType.SERVICE,"semantic","acr","issuer","audience",
        Set.of(RowCsvPractice.PIN));
    var db=mock(JdbcClient.class);
    var sql=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(sql);
    when(sql.update()).thenReturn(1);
    var strings=mock(JdbcClient.MappedQuerySpec.class);
    when(sql.query(String.class)).thenReturn(strings);
    when(strings.list()).thenReturn(List.of(pin.at("/evidenceHashes/0").asText()));
    var row=mock(java.sql.ResultSet.class);
    when(row.getObject(1,UUID.class)).thenReturn(scope.practiceRef());
    when(row.getString(2)).thenReturn(pin.get("sourceId").asText());
    when(row.getString("issuer")).thenReturn(human.issuer());
    when(row.getString("subject_id")).thenReturn(human.subjectId());
    when(row.getObject("asset_id",UUID.class)).thenReturn(UUID.fromString(pin.get("assetId").asText()));
    when(row.getString("source_document")).thenReturn(canonical(proofs.source()));
    when(row.getString("document")).thenReturn(canonical(stored));
    when(row.getString("reader_pin_hash")).thenReturn(hash(stored));
    when(row.getString("full_document")).thenReturn(canonical(proofs.full()));
    when(row.getString("full_hash")).thenReturn(hash(proofs.full()));
    when(row.getString("transport")).thenReturn(canonical(proofs.transport()));
    when(row.getString("proof_hash")).thenReturn(hash(proofs.transport()));
    when(row.getString("batch_id")).thenReturn(args.get("batchId").asText());
    when(row.getObject("analysis_id",UUID.class)).thenReturn(scope.analysisId());
    when(row.getObject("reader_revision",Integer.class)).thenReturn(17);
    when(row.getString("phase")).thenReturn("DRAFT");
    when(row.getInt("version")).thenReturn(1);
    when(sql.query(org.mockito.ArgumentMatchers.<RowMapper<Object>>any())).thenAnswer(call->{
      var result=mock(JdbcClient.MappedQuerySpec.class);
      var mapped=call.<RowMapper<Object>>getArgument(0).mapRow(row,0);
      when(result.optional()).thenReturn(Optional.of(mapped));
      return result;
    });

    var semantic=mock(RowSemantic.class);
    when(semantic.codesEnabled()).thenReturn(true);
    when(semantic.readerCatalog(tenant,false)).thenReturn(new RowSemantic.Release(pin.get("catalog"),pin.get("generation")));
    when(semantic.checkpoint(any(),any(),eq(false),any())).thenReturn(mock(CodelistCheckpoint.class));
    var grants=mock(AuthorizationPolicyRegistry.class,RETURNS_DEEP_STUBS);
    when(grants.authorizeActive(any(),any(),any(),any(),any()).allowed()).thenReturn(true);
    var files=mock(ManagedFileService.class);
    when(files.boundSource(any(),eq("table:0"))).thenReturn(pin.get("sourceId").asText());
    ObjectProvider<ManagedFileStagingStore> storage=mock(ObjectProvider.class);
    var store=mock(ManagedFileStagingStore.class);
    when(storage.getObject()).thenReturn(store);
    when(store.get(any())).thenReturn(csv);
    var recovery=mock(SourceApiRecovery.class);
    var practice=new RowCsvPractice(db,new TransactionTemplate(mock(PlatformTransactionManager.class)),files,null,
        semantic,mock(RowModelArchive.class),grants,recovery,storage);
    setField(practice,"readerProofs",true);
    setField(practice,"mcp","mcp");
    setField(practice,"verifier","semantic");
    for (String key:List.of("maxBytes","maxRows","maxCells","pageRows","pageBytes")) setField(practice,key,1);
    for (String key:List.of("schema","policy","environment")) setField(practice,key,"test");
    for (String key:List.of("ingestion","udp")) setField(practice,key,RowV2.CONTRACTS);
    setField(practice,"since","2026-03-01T00:00:00Z");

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
      assertEquals(RowCsvReaderProofs.BINDING,assertThrows(IllegalArgumentException.class,()->read.apply(null)).getMessage());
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
    var result=practice.propose(()->human,scope,1,args);
    assertEquals(vectors.at("/PROPOSE_MIXED/response/body"),JSON.valueToTree(result));
    verify(sql).param("receipt",canonical(reply.required("receipt")));
    verify(sql).param("candidate",canonical(reply.required("candidate")));
  }
}
