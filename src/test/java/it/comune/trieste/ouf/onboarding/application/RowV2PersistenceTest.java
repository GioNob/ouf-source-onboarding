package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import static it.comune.trieste.ouf.onboarding.application.RowV2ContractTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class RowV2PersistenceTest {
  @Autowired JdbcClient db;
  @Autowired TransactionTemplate tx;
  @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
  @Autowired it.comune.trieste.ouf.onboarding.domain.CanonicalHash canonicalHash;

  private static PrincipalContext worker(String tenant,String id,String scope) {
    return new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,id,"acr","issuer","audience",Set.of(scope));
  }

  @Test void bindingPrecedesFileReviewAndCannotBeReassigned() throws Exception {
    verifyInventory();
    var csv=model("esclusione");
    var pin=csv.at("/source/unitProfileRef");
    var tenant=csv.path("tenant").asText();
    var source=csv.at("/source/sourceId").asText();
    var subject=new PrincipalContext("subject",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(ManagedOnboardingReviewService.PREPARE));
    var practice=UUID.randomUUID();
    var binding=new ManagedOnboardingReviewService.RowModelBinding(RowV2.CONTRACT,"a".repeat(64),
        "40cc7fc7-786a-4c7a-89ac-43651d3cc7bf");
    var changed=new ManagedOnboardingReviewService.RowModelBinding(RowV2.CONTRACT,binding.batchId(),UUID.randomUUID().toString());
    var rule=JSON.createObjectNode().put("eligibleFrom",java.time.Instant.EPOCH.toString());
    var files=new RowFileReview(db,null,null,null,null,"");
    tx.executeWithoutResult(status->{
      db.sql("""
          insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
          values(:s,'Fixture','INTERNAL_MANAGED','MANAGED','fixture')
          """).param("s",source).update();
      db.sql("""
          insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,lock_version)
          values(:p,:s,1,'DRAFT',6)
          """).param("p",practice).param("s",source).update();
      files.bind(subject,practice,source,pin,binding,6,rule);
      files.bind(subject,practice,source,pin,binding,6,rule);
      assertThatThrownBy(()->files.bind(subject,practice,source,pin,changed,6,rule)).hasMessage("IDEMPOTENCY_KEY_REUSE");
      assertThat(db.sql("select analysis_id from ouf_onboarding.row_csv_binding where practice_id=:p")
          .param("p",practice).query(UUID.class).single().toString()).isEqualTo(binding.analysisId());
      status.setRollbackOnly();
    });
  }

  private JdbcClient.StatementSpec prepareHistoricalApiPublication(JsonNode b,UUID publication) {
    var practice=UUID.randomUUID();
    var tenant=b.at("/scope/tenant").asText();
    var source=b.at("/scope/sourceId").asText();
    var ref=b.at("/scope/bundleRef").asText();
    var version=UUID.fromString(b.get("onboardingVersionId").asText());
    var hash=b.path("configurationHash").asText();
    var nativeDoc=JSON.createObjectNode().put("bundleId",ref.substring(0,ref.indexOf(':')))
        .put("bundleVersion",b.at("/scope/bundleVersion").asText()).put("configurationHash",hash);
    db.sql("""
        insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
        values(:s,'Fixture','EXTERNAL_API','PULL','fixture')
        """).param("s",source).update();
    db.sql("""
        insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
        values(:id,:s,1,'SUPERSEDED',:h,clock_timestamp())
        """).param("id",version).param("s",source).param("h",hash).update();
    // Own the selection and pending cadence even when no other test has selected this source.
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        values(:p,:t,'author',:binding,:slot,'BINDING_AVAILABLE',gen_random_uuid(),clock_timestamp())
        """).param("p",practice).param("t",tenant).param("binding","gateway://sources/"+practice)
        .param("slot",practice.toString()).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
          prepare_key,already_bound) values(:p,0,'unit',:s,'{}',gen_random_uuid(),false)
        """).param("p",practice).param("s",source).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_cadence(practice_id,collection,source_id,version_id,publication_id,
          publication_ref,publication_time,canonical_type,configuration_hash,lock_version,poll_seconds,pages_per_poll,expires_at)
        values(:p,'unit',:s,:v,:pub,:ref,:time,:type,:h,0,1200,1,clock_timestamp()+interval '1 hour')
        """).param("p",practice).param("s",source).param("v",version).param("pub",publication)
        .param("ref",ref).param("time",java.time.Instant.now().toString()).param("type",b.at("/scope/typeCode").asText())
        .param("h",hash).update();
    return db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
          bundle,checksum,active,effective_from) values(:p,:s,:v,1,cast(:b as jsonb),:h,false,clock_timestamp())
        """).param("p",publication).param("s",source).param("v",version).param("b",canonical(nativeDoc))
        .param("h",ref.substring(ref.lastIndexOf("sha256:")));
  }

  @Test void apiPublicationWithoutTimeZeroConfirmationIsRejected() throws Exception {
    verifyInventory();
    var b=fixture("esempi/bundle-attesa");
    tx.executeWithoutResult(status -> {
      status.setRollbackOnly();
      var insert=prepareHistoricalApiPublication(b,UUID.randomUUID());
      assertThatThrownBy(insert::update).isInstanceOf(DataIntegrityViolationException.class)
          .hasMessageContaining("ONB_API_TIME_ZERO_CONFIRMATION_REQUIRED");
    });
  }

  private void historicalApiMapping(ObjectNode b,ObjectNode m,ObjectNode catalog,UUID publication) {
    var tenant=b.at("/scope/tenant").asText();
    var source=b.at("/scope/sourceId").asText();
    var ref=b.at("/scope/bundleRef").asText();
    var insert=prepareHistoricalApiPublication(b,publication);
    assertThat(db.sql("""
        update ouf_onboarding.api_conversation_cadence
        set decision='CONFIRMED',receipt_id=gen_random_uuid(),decided_at=clock_timestamp(),decided_by='author',
            quota_expires_at=clock_timestamp()+interval '2 minutes'
        where publication_id=:p and decision is null and expires_at>clock_timestamp()
        """).param("p",publication).update()).isOne();
    insert.update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
          bundle_hash,receipt_ref,artifact,approved_model,manifest) values(:ref,:id,:t,:s,:a,:h,:r,:b,:m,:manifest)
        """).param("ref",ref).param("id",publication).param("t",tenant).param("s",source)
        .param("a",UUID.fromString(m.path("analysisId").asText())).param("h",b.path("bundleHash").asText())
        .param("r",m.at("/result/approval/receiptRef").asText()).param("b",canonical(b))
        .param("m",canonical(m)).param("manifest",canonical(catalog)).update();
  }

  @Test void exactHistoricalPairCommitReplayAndDivergentPins() throws Exception {
    verifyInventory();
    var b=fixture("esempi/bundle-attesa");
    var event=withHeldRows(fixture("esempi/esito"));
    var m=model("attesa");
    var tenant=b.at("/scope/tenant").asText();
    var source=b.at("/scope/sourceId").asText();
    var ref=b.at("/scope/bundleRef").asText();
    var publication=UUID.randomUUID();
    var access=mock(AuthorizationPolicyRegistry.class);
    when(access.authorizeMappingRead(any(),any(),anyString())).thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    when(access.authorizeActive(any(),any(),anyString(),anyString(),any()))
        .thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    var codec=new RuntimePublicationEnvelope(JSON,tenant,MAX_BYTES);
    var exchange=new RowExchange(db,access,codec,"i","u");
    var ingest=worker(tenant,"i",RowExchange.WRITE);
    var udp=worker(tenant,"u",RowExchange.READ);
    var catalog=fixture("catalogo");
    tx.executeWithoutResult(status -> {
      historicalApiMapping(b,m,catalog,publication);
      assertThat(exchange.resolve(udp,ref)).isEqualTo(b);
      // Exercise the real evaluation/audit and SQL producer on this uncommitted fixture.
      var registry=new AuthorizationPolicyRegistry(db,mapper,canonicalHash);
      org.springframework.test.util.ReflectionTestUtils.setField(registry,"ingestionClient","i");
      org.springframework.test.util.ReflectionTestUtils.setField(registry,"udpClient","u");
      var policy=registry.publish(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
          "deny-"+publication,1,java.time.Instant.now(),List.of(),List.of()),"test");
      registry.activate(policy.bundleId(),policy.version());
      var denied=new RowExchange(db,registry,codec,"i","u");
      for(int attempt=0;attempt<2;attempt++)
        assertThatThrownBy(()->denied.resolve(udp,ref)).isInstanceOf(SecurityException.class);
      assertThat(db.sql("""
          select count(*) from ouf_onboarding.row_control_event where bundle_ref=:r and not allowed
            and producer='AUTHORIZATION' and operation='MAPPING_READ' and sequence=1 and authority_version=1
          """).param("r",ref).query(Integer.class).single()).isOne();
      assertThatThrownBy(() -> exchange.resolve(ingest,ref)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(() -> exchange.receive(worker(tenant,"u",RowExchange.WRITE),event)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(() -> exchange.resolve(worker("other","u",RowExchange.READ),ref)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->exchange.evidence(worker(tenant,"u",RowExchange.EVIDENCE),ref)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->exchange.evidence(worker(tenant,"i",RowExchange.READ),ref)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->exchange.resolve(worker(tenant,"other",RowExchange.READ),ref)).isInstanceOf(SecurityException.class);
      var wrong=event.deepCopy();
      ((ObjectNode)wrong.at("/lot/scope")).put("sourceId","other");
      wrong.remove("outcomeHash");
      wrong.put("outcomeHash",hash(wrong));
      assertThatThrownBy(()->exchange.receive(ingest,wrong)).isInstanceOf(SecurityException.class);
      var first=exchange.receive(ingest,event);
      var replay=new RowExchange(db,access,codec,"i","u").receive(ingest,event);
      assertThat(first.duplicate()).isFalse();
      assertThat(replay.duplicate()).isTrue();
      assertThat(first.receiptRef()).isEqualTo(replay.receiptRef());
      var reader=new PrincipalContext("reader",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
          Set.of(RowExchange.READ));
      when(access.authorizeActive(any(),any(),anyString(),anyString(),any())).thenAnswer(call->{
        it.comune.trieste.ouf.authorization.ResourceContext target=call.getArgument(1);
        boolean allowed=!"/tono".equals(target.attributes().get("field"));
        return new AuthorizationDecision(allowed,allowed?"ALLOW":"DENY","test","test",1);
      });
      var report=exchange.report(reader,UUID.fromString(m.get("analysisId").asText()),UUID.fromString(event.at("/lot/lotId").asText()));
      assertThat(report.path("assessmentUnavailable").asBoolean()).isTrue();
      assertThat(canonical(report)).doesNotContain("/tono","synthetic:distinct","synthetic:raw","468bcc9e8c2c33fb07e7a3b88170dd5e81a8a0ba85d03d58c82a3fa161477c3b");
      assertThat(report.get("measures").size()).isEqualTo(3);
      var changed=event.deepCopy();
      ((ObjectNode)changed.get("lot")).put("sequenceNo",11);
      changed.remove("outcomeHash");
      changed.put("outcomeHash",hash(changed));
      assertThatThrownBy(()->exchange.receive(ingest,changed)).isInstanceOfSatisfying(RowExchange.RejectedOutcome.class,
          conflict->assertThat(conflict.registered()).isEqualTo(first));
      assertThat(db.sql("select count(*) from ouf_onboarding.row_lot_conflict where lot_key=:k")
          .param("k",LotOutcome.key(event.get("lot"))).query(Integer.class).single()).isOne();
      doReturn(new AuthorizationDecision(false,"DENY","test","test",1)).when(access)
          .authorizeActive(any(),any(),anyString(),anyString(),any());
      when(access.authorizeMappingRead(any(),any(),anyString())).thenReturn(new AuthorizationDecision(false,"DENY","test","test",1));
      assertThatThrownBy(() -> exchange.resolve(udp,ref)).isInstanceOf(SecurityException.class);
      when(access.authorizeActive(any(),any(),anyString(),anyString(),any()))
          .thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
      db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",source).update();
      db.sql("update ouf_onboarding.source set status='ENABLED' where source_id=:s").param("s",source).update();
      assertThatThrownBy(()->exchange.receive(ingest,event)).isInstanceOf(SecurityException.class);
      assertThat(db.sql("select count(*) from ouf_onboarding.row_mapping_withdrawal_outbox where scope=:ref")
          .param("ref",ref).query(Integer.class).single()).isOne();
      assertThat(db.sql("""
          select d.recipient from ouf_onboarding.row_mapping_withdrawal_outbox w
          join ouf_onboarding.row_control_delivery d using(event_id)
          join ouf_onboarding.row_control_status s using(event_id)
          where w.scope=:ref and not s.complete and d.state='READY'
          """).param("ref",ref).query(String.class).list()).containsExactlyInAnyOrder("INGESTION_RUNTIME","UDP");
      status.setRollbackOnly();
    });
  }

  /** One source, one lot after the other: the same cases of the shared contract, from the message to the page. */
  @Test void heldRowsTravelFromTheLotToTheReport() throws Exception {
    verifyInventory();
    var b=fixture("esempi/bundle-attesa");
    var m=model("attesa");
    var tenant=b.at("/scope/tenant").asText();
    var access=mock(AuthorizationPolicyRegistry.class);
    when(access.authorizeMappingRead(any(),any(),anyString())).thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    var hidden=new java.util.concurrent.atomic.AtomicBoolean();
    when(access.authorizeActive(any(),any(),anyString(),anyString(),any())).thenAnswer(call->{
      it.comune.trieste.ouf.authorization.ResourceContext target=call.getArgument(1);
      boolean allowed=!hidden.get() || !"/tono".equals(target.attributes().get("field"));
      return new AuthorizationDecision(allowed,allowed?"ALLOW":"DENY","test","test",1);
    });
    var exchange=new RowExchange(db,access,new RuntimePublicationEnvelope(JSON,tenant,MAX_BYTES),"i","u");
    var http=new Http(exchange,tenant,b.at("/scope/sourceId").asText(),m.path("analysisId").asText());
    var catalog=fixture("catalogo");
    try {
      tx.executeWithoutResult(status->{
        status.setRollbackOnly();
        historicalApiMapping(b,m,catalog,UUID.randomUUID());
        try {
          for (var wrong:HeldRowsTest.invalid().entrySet()) {
            var reply=http.send(wrong.getValue().event());
            assertThat(reply.getStatus()).as(wrong.getKey()).isEqualTo(422);
            assertThat(reply.getContentAsString()).as(wrong.getKey())
                .isEqualTo("{\"code\":\""+wrong.getValue().code()+"\"}").doesNotContain("sha256:");
          }
          assertThat(stored()).isZero();
          for (var name:HeldRowsTest.CASES.keySet()) {
            var event=HeldRowsTest.outcome(name);
            var first=http.send(event);
            assertThat(first.getStatus()).as(name).isEqualTo(200);
            assertThat(parse(first.getContentAsByteArray()).path("duplicate").asBoolean()).isFalse();
            var again=http.send(event);
            assertThat(again.getStatus()).isEqualTo(200);
            assertThat(parse(again.getContentAsByteArray()).path("duplicate").asBoolean()).isTrue();
            assertThat(parse(again.getContentAsByteArray()).get("receiptRef"))
                .isEqualTo(parse(first.getContentAsByteArray()).get("receiptRef"));

            var held=event.get("heldRows");
            String all=http.page(event);
            assertThat(all).as(name).contains("&quot;heldRows&quot;","&quot;withoutId&quot; : "+held.get("withoutId"))
                .contains(HeldRowsTest.CASES.get(name).sentence());
            for (String list:List.of("ids","excludedIds")) {
              assertThat(all).doesNotContain("&quot;"+list+"&quot;");
              for (var id:held.get(list)) if (all.contains(id.textValue())) fail(name+" shows a fingerprint");
            }
            hidden.set(true);
            String some=http.page(event);
            assertThat(some).as(name).contains("Rapporto del lotto").doesNotContain("quarantena","heldRows","withoutId");
            for (var id:held.get("ids")) if (some.contains(id.textValue())) fail(name+" shows a fingerprint");
            hidden.set(false);
          }
          assertThat(stored()).isEqualTo(HeldRowsTest.CASES.size());

          // The same lot that tells another story is an incident, never a second receipt.
          var changed=HeldRowsTest.outcome("C1");
          ((ObjectNode)changed.get("heldRows")).put("complete",false);
          sign(changed);
          assertThat(http.send(changed).getStatus()).isEqualTo(409);
          assertThat(stored()).isEqualTo(HeldRowsTest.CASES.size());
        } catch (Exception failure) {
          throw new IllegalStateException(failure);
        }
      });
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
  }

  /** Real commits on a database of its own: the receipts are immutable and nobody could remove them. */
  @Test void aRestartAndTwoDeliveriesTogetherLeaveOneReceipt() throws Exception {
    verifyInventory();
    var b=fixture("esempi/bundle-attesa");
    var m=model("attesa");
    var tenant=b.at("/scope/tenant").asText();
    var catalog=fixture("catalogo");
    var access=mock(AuthorizationPolicyRegistry.class);
    when(access.authorizeMappingRead(any(),any(),anyString())).thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    when(access.authorizeActive(any(),any(),anyString(),anyString(),any()))
        .thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    String url=System.getenv("OUF_ONB_DB_URL"),user=System.getenv("OUF_ONB_DB_USER"),password=System.getenv("OUF_ONB_DB_PASSWORD");
    String name="ouf_receipts_"+UUID.randomUUID().toString().replace("-","");
    var base=java.net.URI.create(url.substring(5));
    var isolated="jdbc:"+new java.net.URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
    try (var conn=java.sql.DriverManager.getConnection(url,user,password);var sql=conn.createStatement();
        var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      sql.execute("create database "+name);
      try {
        var ds=new org.springframework.jdbc.datasource.DriverManagerDataSource(isolated,user,password);
        org.flywaydb.core.Flyway.configure().dataSource(ds).schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load().migrate();
        var own=new RowV2PersistenceTest();
        own.db=JdbcClient.create(ds);
        own.tx=new TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        own.tx.executeWithoutResult(status->own.historicalApiMapping(b,m,catalog,UUID.randomUUID()));
        // A new object for every delivery: nothing is remembered in the process.
        java.util.function.Function<ObjectNode,RowExchange.Receipt> deliver=event->
            new RowExchange(own.db,access,new RuntimePublicationEnvelope(JSON,tenant,MAX_BYTES),"i","u")
                .receive(worker(tenant,"i",RowExchange.WRITE),event);
        var first=own.tx.execute(status->deliver.apply(HeldRowsTest.outcome("C1")));
        var after=own.tx.execute(status->deliver.apply(HeldRowsTest.outcome("C1")));
        assertThat(first.duplicate()).isFalse();
        assertThat(after.duplicate()).isTrue();
        assertThat(after.receiptRef()).isEqualTo(first.receiptRef());

        var entered=new java.util.concurrent.CountDownLatch(1);
        var second=new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<RowExchange.Receipt>>();
        var winner=own.tx.execute(status->{
          var receipt=deliver.apply(HeldRowsTest.outcome("C5"));
          second.set(workers.submit(()->own.tx.execute(other->{
            entered.countDown();
            return deliver.apply(HeldRowsTest.outcome("C5"));
          })));
          try {
            assertThat(entered.await(20,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(()->second.get().get(500,java.util.concurrent.TimeUnit.MILLISECONDS))
                .as("it waits for the first").isInstanceOf(java.util.concurrent.TimeoutException.class);
          } catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
          return receipt;
        });
        var late=second.get().get(20,java.util.concurrent.TimeUnit.SECONDS);
        assertThat(winner.duplicate()).isFalse();
        assertThat(late.duplicate()).isTrue();
        assertThat(late.receiptRef()).isEqualTo(winner.receiptRef());
        assertThat(own.stored()).isEqualTo(2);
        assertThat(own.db.sql("select count(*) from ouf_onboarding.row_lot_conflict").query(Integer.class).single()).isZero();
      } finally { sql.execute("drop database "+name+" with (force)"); }
    }
  }

  private int stored() {
    return db.sql("select count(*) from ouf_onboarding.row_lot_outcome where bundle_ref=:r")
        .param("r",HeldRowsTest.REF).query(Integer.class).single();
  }

  /** The real endpoint. Only the identity, which Gateway and IAM would have checked, is prepared here. */
  private static final class Http {
    final org.springframework.test.web.servlet.MockMvc mvc;
    final String tenant,analysis;

    Http(RowExchange exchange,String tenant,String source,String analysis) throws Exception {
      this.tenant=tenant;
      this.analysis=analysis;
      var type=Class.forName("it.comune.trieste.ouf.onboarding.api.RowExchangeApi");
      var constructor=type.getDeclaredConstructor(RowExchange.class);
      constructor.setAccessible(true);
      var endpoint=constructor.newInstance(exchange);
      org.springframework.test.util.ReflectionTestUtils.setField(endpoint,"binding",
          mock(Class.forName("it.comune.trieste.ouf.onboarding.api.CsvBinding"),
              call->"source".equals(call.getMethod().getName())?source:null));
      mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(endpoint).build();
      org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
          mock(org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken.class));
    }

    private static final String PRINCIPAL=it.comune.trieste.ouf.authorization.ServletAuthorization.TRUSTED_PRINCIPAL;

    org.springframework.mock.web.MockHttpServletResponse send(ObjectNode event) throws Exception {
      return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
          .post("/api/internal/v1/onboarding/lot-outcomes").contentType("application/json").content(JSON.writeValueAsBytes(event))
          .requestAttr(PRINCIPAL,new it.comune.trieste.ouf.authorization.TrustedPrincipal(worker(tenant,"i",RowExchange.WRITE))))
          .andReturn().getResponse();
    }

    String page(ObjectNode event) throws Exception {
      var reader=new PrincipalContext("reader",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
          Set.of(RowExchange.READ));
      var reply=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
          .get("/trusted-human/onboarding/row-model/"+analysis+"/lots/"+event.at("/lot/lotId").asText())
          .requestAttr("ouf.permissionThsSession",true)
          .requestAttr(PRINCIPAL,new it.comune.trieste.ouf.authorization.TrustedPrincipal(reader))).andReturn().getResponse();
      assertThat(reply.getStatus()).isEqualTo(200);
      return reply.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }
  }
}
