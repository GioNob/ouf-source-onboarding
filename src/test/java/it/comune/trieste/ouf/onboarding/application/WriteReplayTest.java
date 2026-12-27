package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class WriteReplayTest {
  @Test void delayedStartKeepsItsOwnAckAfterTheCheckpointWasConfirmed() {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var tx=mock(org.springframework.transaction.support.TransactionTemplate.class);
    doAnswer(call->call.<org.springframework.transaction.support.TransactionCallback<?>>getArgument(0)
        .doInTransaction(null)).when(tx).execute(any());
    var conversation=new SourceApiConversation(db,tx,RowJson.JSON,null,null,null,null,null,null,null,null,true,"");
    var cadence=new SourceApiCadence(conversation,null,null,null,null,null,1,true);
    var start=new SourceApiCadence.RunReceipt(UUID.randomUUID(),"pub",UUID.randomUUID(),UUID.randomUUID(),null,false,false);
    when(db.sql(startsWith("select c.*,p.tenant_id")).param("pub",start.publicationId()).query().listOfRows())
        .thenReturn(List.of(Map.of("practice_id",UUID.randomUUID(),"tenant_id","t","source_id","s","published",true,
            "decision","CONFIRMED","publication_ref","pub","receipt_id",start.receiptId(),"run_id",start.runId(),
            "confirmed_position_ref","position:1")));
    when(db.sql(contains("row_periodic_preflight")).param("p",start.publicationId()).query(Boolean.class).single())
        .thenReturn(false);
    assertThat(cadence.observeRun("t","s",start)).containsEntry("positionConfirmed",false);
    verify(db,never()).sql(startsWith("update "));
  }

  @Test void restartBeforeCatalogAckDoesNotAdvanceTheCsvEpochTwice() {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var semantic=mock(RowSemantic.class);
    var archive=mock(RowModelArchive.class);
    var tx=mock(org.springframework.transaction.support.TransactionTemplate.class);
    doAnswer(call->call.<org.springframework.transaction.support.TransactionCallback<?>>getArgument(0)
        .doInTransaction(null)).when(tx).execute(any());
    var csv=new RowCsvPractice(db,tx,null,null,semantic,archive,null,null,null);
    var service=new RowModelService(null,null,archive,null,semantic,null,false,java.time.Duration.ofHours(1),"semantic");
    ReflectionTestUtils.setField(service,"csv",csv);
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("worker","t",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE,"semantic","acr","issuer","audience",
        Set.of(RowModelService.INVALIDATE));
    var body=RowJson.JSON.createObjectNode().put("eventId","event").put("generation",2);
    body.putObject("catalog").put("version","v2").put("publicationSetId",UUID.randomUUID().toString())
        .put("hash","sha256:"+"a".repeat(64));
    when(db.sql(contains("select practice_id from ouf_onboarding.csv_practice")).param("typed",false)
        .param("joint",false).param("third",false).param("t","t").param("cursor",null,java.sql.Types.OTHER)
        .query(UUID.class).list()).thenReturn(List.of());
    when(semantic.catalog("t")).thenReturn(new RowSemantic.Release(body.get("catalog"),body.get("generation")));
    doThrow(new IllegalStateException("before ack")).doNothing().when(archive).notifiedSuccessfully(any(),any(),any());
    when(db.sql(contains("insert into ouf_onboarding.csv_catalog_epoch")).param("t","t")
        .query(Long.class).single()).thenReturn(1L,2L);
    when(db.sql(startsWith("select epoch from")).param("t","t").query(Long.class).single()).thenReturn(1L);
    when(db.sql(contains("select csv_epoch")).param("t","t").param("id","event")
        .param("hash",RowJson.hash(body)).query().singleRow())
        .thenReturn(Collections.singletonMap("csv_epoch",null),Map.of("csv_epoch",1L));
    assertThatThrownBy(()->service.catalogChanged(actor,body)).hasMessage("before ack");
    service.catalogChanged(actor,body);
    verify(db,times(1)).sql(contains("insert into ouf_onboarding.csv_catalog_epoch"));
  }

  @Test void storedSchemaDeliveryDoesNotRunEffectAgain() {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var service=new SchemaSurveillanceService(db,new com.fasterxml.jackson.databind.ObjectMapper());
    when(db.sql(contains("select request_hash,receipt")).param("key","k").query().listOfRows())
        .thenReturn(List.of(Map.of("request_hash","h","receipt","{\"noticeId\":\"original\"}")));
    assertThat(service.deliver("k","h",()->fail("duplicate"))).containsEntry("noticeId","original");
    assertThatThrownBy(()->service.deliver("k","different",()->fail("duplicate")))
        .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.status().value()).isEqualTo(409));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
  void anAttestationRepeatedAfterALostAnswerIsTheFirstOne(boolean bound) {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var owner=mock(OnboardingService.class,CALLS_REAL_METHODS);
    ReflectionTestUtils.setField(owner,"db",db);
    var version=UUID.randomUUID();
    var hash="sha256:"+"a".repeat(64);
    var actor=new OnboardingService.Actor("worker","SERVICE",Set.of("ouf.ingestion.configuration.attest"));
    doReturn(Map.of("configuration_hash",hash,"state","ACTIVE")).when(owner).version("s",version);
    Map<String,Object> first=Map.of("compatible",true,"detail","rows=3");
    when(db.sql(startsWith("select attestation_id")).param("v",version).param("h",hash)
        .query().listOfRows()).thenReturn(List.of(first));
    if(!bound) {
      assertThat(owner.attestIngestionCompatibility("s",version,true,"rows=3",actor,"other")).isEqualTo(first);
      return;
    }
    assertThat(owner.attestIngestionCompatibilityBound("s",version,hash,true,"rows=3",actor,"other")).isEqualTo(first);
    // A probe repeated after a lost answer may count again. The verdict already given stands.
    assertThat(owner.attestIngestionCompatibilityBound("s",version,hash,true,"rows=4",actor,"other")).isEqualTo(first);
  }
}
