package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicControl.Producer.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.URI;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.*;

class RowPeriodicOwnersTest {
  private static final String I="client-test-i", U="client-test-u", POST="ouf.onboarding.lot-grant.request";
  private static final Clock CLOCK=Clock.fixed(Instant.parse("2026-01-15T09:03:00Z"),ZoneOffset.UTC);
  private final RowControlGateway gateway=mock(RowControlGateway.class);
  private final RowPeriodicEvidence evidence=mock(RowPeriodicEvidence.class);
  private final Slots slots=mock(Slots.class);
  private final TransactionTemplate tx=mock(TransactionTemplate.class);
  private Key key;
  private Basis basis;
  private RowPeriodicEvidence.Local local;
  private ObjectNode job,c8;

  @BeforeEach void fixture() throws Exception {
    try (var in=getClass().getResourceAsStream("/row-periodic-c8.json")) {
      c8=parse(Objects.requireNonNull(in).readAllBytes());
    }
    var shared=new RowPeriodicGrantTest();
    shared.fixture();
    var input=shared.input();
    var scope=input.facts().get("scope");
    key=new Key(scope.get("tenant").asText(),scope.get("sourceId").asText(),hash(scope).substring(7));
    basis=new Basis(1,input.facts(),input.profile(),input.slot(),input.request(),input.listChanges());
    var audit=UUID.fromString(input.history().authorization().getLast().wire().get("eventId").textValue());
    local=new RowPeriodicEvidence.Local(input.archive(),input.history(),audit,UUID.randomUUID(),
        new AuthorizationPolicyRegistry.ActiveBundle("test",1,CLOCK.instant()));
    job=(ObjectNode)input.onboardingJob();
    doAnswer(call->call.<TransactionCallback<?>>getArgument(0).doInTransaction(null)).when(tx).execute(any());
    when(slots.reserved(key,input.request())).thenReturn(basis);
    when(slots.publish(eq(key),eq(1L),any())).thenReturn(true);
    when(evidence.load(key,basis)).thenReturn(local);
    for (String p:List.of("ONBOARDING","AUTHORIZATION")) {
      when(gateway.periodicBinding(key.tenant(),key.source(),p)).thenReturn(hash(JSON.valueToTree(p)));
      when(gateway.periodicRead(eq(key.tenant()),eq(key.source()),eq(p),eq("INSTALLED"),any())).thenReturn(job.deepCopy());
      when(gateway.periodicRead(eq(key.tenant()),eq(key.source()),eq(p),eq("HEAD"),any()))
          .thenReturn((ObjectNode)input.request().get("base"));
    }
  }

  private PrincipalContext actor(String client,String... scopes) {
    return new PrincipalContext("service",key.tenant(),PrincipalContext.ActorType.SERVICE,client,
        "test","issuer","audience",Set.of(scopes));
  }

  private RowPeriodicOwners replica(boolean enabled) {
    return new RowPeriodicOwners(evidence,gateway,tx,Optional.of(slots),I,U,"test-semantic",enabled,CLOCK);
  }

  private ObjectNode issue() { return replica(true).issue(actor(I,POST),key.source(),basis.request()); }

  @Test void bothReplicasRereadFourIndependentProofsForOneHash() {
    var pair=issue();
    assertEquals(pair,issue());
    assertTrue(pair.at("/grant/udpInstalled").booleanValue());
    var query=job.deepCopy();
    query.remove("state");
    var head=JSON.createObjectNode();
    head.set("scope",c8.at("/P/scope"));
    head.set("partitionKey",c8.at("/first/request/lot/partitionKey"));
    assertEquals("sha256:d4c5d2a08b0e5adfa41e69ebee934eadf9790114fb4a05ec3da8c73fe419e978",hash(head));
    for (String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      verify(gateway,times(2)).periodicRead(key.tenant(),key.source(),owner,"INSTALLED",query);
      verify(gateway,times(2)).periodicRead(key.tenant(),key.source(),owner,"HEAD",head);
    }
    verify(evidence,times(4)).retain(any(),eq(true));
    verify(evidence,times(2)).lock(key);
    when(slots.publish(eq(key),eq(1L),any())).thenReturn(false);
    assertThrows(SecurityException.class,this::issue);
  }

  @Test void disabledIncompleteOrWrongCallerNeverProbes() {
    assertThrows(SecurityException.class,()->replica(false).issue(actor(I,POST),key.source(),basis.request()));
    assertThrows(SecurityException.class,()->replica(true).issue(actor(U,POST),key.source(),basis.request()));
    assertThrows(SecurityException.class,()->replica(true).issue(actor(I,POST,"other"),key.source(),basis.request()));
    assertThrows(SecurityException.class,()->replica(true).issue(actor(I,POST),"other",basis.request()));
    var missing=new RowPeriodicOwners(evidence,gateway,tx,Optional.empty(),I,U,"semantic",true,CLOCK);
    assertThrows(SecurityException.class,()->missing.issue(actor(I,POST),key.source(),basis.request()));
    verifyNoInteractions(gateway);
  }

  @Test void absentOwnerPendingJobWrongPinAndForbiddenNeverPublish() {
    doReturn(job.deepCopy().put("state","PENDING"),job.deepCopy().put("attestationRef",
        local.archive().at("/evidence/attestations/0/attestationRef").asText()))
        .doThrow(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null))
        .when(gateway).periodicRead(anyString(),anyString(),eq("AUTHORIZATION"),eq("INSTALLED"),any());
    assertThrows(IllegalArgumentException.class,this::issue);
    assertThrows(IllegalArgumentException.class,this::issue);
    assertThrows(SourceApiFetchPort.Failure.class,this::issue);
    assertThrows(SecurityException.class,()->RowPeriodicOwners.confirm(null,null,CLOCK.instant()));
    when(gateway.periodicBinding(key.tenant(),key.source(),"AUTHORIZATION"))
        .thenReturn(hash(JSON.valueToTree("ONBOARDING")));
    assertThrows(IllegalArgumentException.class,this::issue);
    verify(slots,never()).publish(any(),anyLong(),any());
  }

  @Test void changedVersionOrWithdrawalAfterReadFencesLateReplies() {
    var changed=new RowPeriodicEvidence.Local(local.archive(),local.history(),UUID.randomUUID(),local.udpAudit(),local.policy());
    when(evidence.load(key,basis)).thenReturn(local,local,changed,local,local).thenThrow(new SecurityException());
    assertThrows(IllegalArgumentException.class,this::issue);
    assertThrows(SecurityException.class,this::issue);
    verify(slots,never()).publish(any(),anyLong(),any());
    verify(evidence,never()).retain(any(),anyBoolean());
  }

  @Test void v61AndV62GapBlockEvenIdenticalReplay() {
    issue();
    var history=local.history();
    var gap=history.authorization().getFirst().wire().deepCopy().put("sequence",2);
    for (var blocked:List.of(new RowPeriodicControl.History(1L,true,history.onboarding(),history.authorization()),
        new RowPeriodicControl.History(0L,false,history.onboarding(),List.of(new RowPeriodicControl.Event(gap,true))))) {
      when(evidence.load(key,basis)).thenReturn(new RowPeriodicEvidence.Local(local.archive(),blocked,local.ingestionAudit(),
          local.udpAudit(),local.policy()));
      assertThrows(IllegalArgumentException.class,this::issue);
    }
    verify(slots).publish(any(),anyLong(),any());
  }

  @Test void promotedHeadRequiresMatchingLocalCompleteAndOnlyServesGet() {
    for (String name:List.of("first","second","third")) {
      var request=c8.get(name).get("request");
      var promoted=(ObjectNode)c8.get(name).get("result");
      var digest=Optional.of(promoted.get("outcomeHash").asText());
      verifyHead(request,request.get("base"),false,Optional.empty());
      verifyHead(request,promoted,true,digest);
      assertEquals(409,assertThrows(DomainFailure.class,()->verifyHead(request,promoted,false,digest)).status().value());
      assertThrows(DomainFailure.class,()->verifyHead(request,promoted,true,Optional.empty()));
      assertThrows(DomainFailure.class,()->verifyHead(request,promoted.deepCopy()
          .put("ingestionRunId",UUID.randomUUID().toString()),true,digest));
    }
  }

  @Test void bothGetsRecheckTheCurrentGrantAndRejectPointerDrift() {
    var pair=issue();
    var grant=(ObjectNode)pair.get("grant");
    when(slots.current(key)).thenReturn(Optional.of(grant));
    for (var producer:List.of(ONBOARDING,AUTHORIZATION)) {
      var scope="ouf."+producer.name().toLowerCase(Locale.ROOT)+".ingestion-decision.read";
      var answer=replica(true).answer(actor(I,scope),key.source(),key.scopeHash(),producer).orElseThrow();
      assertEquals(hash(grant),answer.get("grantHash").asText());
      assertTrue(answer.get("allowed").booleanValue());
      assertEquals(producer.name(),answer.get("producer").asText());
    }
    when(slots.current(key)).thenReturn(Optional.of(grant),Optional.of(grant.deepCopy().put("snapshotGeneration",2)));
    assertThrows(IllegalArgumentException.class,()->replica(true).answer(actor(I,"ouf.authorization.ingestion-decision.read"),
        key.source(),key.scopeHash(),AUTHORIZATION));
    verify(slots).publish(any(),anyLong(),any());
  }

  @Test void routesDoNotShareOwnerOrScope() {
    for (String p:List.of("ONBOARDING","AUTHORIZATION")) for (String op:List.of("HEAD","INSTALLED")) {
      var route=new RowControlGateway.Key(key.tenant(),key.source(),p,"UDP",op);
      var prefix="https://gateway.invalid/api/internal/v1/udp/"+(op.equals("HEAD")?"lot-head/":"mapping-compatibility/installed/");
      var scope="ouf.udp.lot."+p.toLowerCase(Locale.ROOT)+"."+op.toLowerCase(Locale.ROOT)+".read";
      RowControlGateway.validate(route,URI.create(prefix+p),null,scope);
      assertThrows(IllegalArgumentException.class,()->RowControlGateway.validate(route,URI.create(prefix+p),null,scope+".extra"));
      assertThrows(IllegalArgumentException.class,()->RowControlGateway.validate(route,URI.create(prefix+
          (p.equals("ONBOARDING")?"AUTHORIZATION":"ONBOARDING")),null,scope));
    }
  }

  @Test void concurrentRevocationCommitsBothVetoesBeforeGetAndLookupSurvivesCrash() throws Exception {
    var url=System.getenv("OUF_ONB_DB_URL");
    var user=System.getenv("OUF_ONB_DB_USER");
    var password=System.getenv("OUF_ONB_DB_PASSWORD");
    Assumptions.assumeTrue(url!=null && user!=null && password!=null,"isolated PostgreSQL fixture required");
    var name="ouf_owners_"+UUID.randomUUID().toString().replace("-","");
    var base=URI.create(url.substring(5));
    var isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
    try (var conn=DriverManager.getConnection(url,user,password);var sql=conn.createStatement()) {
      sql.execute("create database "+name);
      try {
        Flyway.configure().dataSource(isolated,user,password).schemas("ouf_onboarding")
            .defaultSchema("ouf_onboarding").load().migrate();
        var ds=new DriverManagerDataSource(isolated,user,password);
        var db=JdbcClient.create(ds);
        var transactions=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var json=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var registry=new AuthorizationPolicyRegistry(db,json,new CanonicalHash(json));
        var owner=mock(RowAuthority.class);
        org.springframework.test.util.ReflectionTestUtils.setField(registry,"rowOwner",owner);
        transactions.executeWithoutResult(status->registry.publishAndActivate(
            new PolicyBundle("test",1,CLOCK.instant(),List.of(),List.of()),"test"));
        seed(db);
        var archive=new RowPeriodicEvidence(db,registry,I,U);
        // Exercise V64 idempotence and the binding fence separately from the V62 veto.
        var input=new RowPeriodicGrant.Input(basis.facts(),local.archive(),basis.request(),basis.slot(),
            job,job.deepCopy(),local.history(),basis.profile(),basis.listChanges());
        var draft=RowPeriodicGrant.prepare(input,I,CLOCK.instant());
        var approval=new Approval(AUTHORIZATION,hash(basis.request()),hash(job),job,
            (ObjectNode)basis.request().get("base"),draft);
        archive.retain(approval,true);
        archive.retain(approval,true);
        archive.retain(approval,false);
        var drift=new Approval(AUTHORIZATION,approval.requestHash(),hash(c8.get("P")),job,approval.head(),draft);
        assertThrows(IllegalArgumentException.class,()->archive.retain(drift,true));
        assertEquals(1,db.sql("select count(*) from ouf_onboarding.row_periodic_owner_proof").query(Integer.class).single());
        var sender=actor("iam","test.revoke");
        var revoke=new RowAuthority.Revocation(UUID.randomUUID(),"test-grant",key.tenant(),key.source(),I,12,
            Instant.parse(c8.at("/deny/effectiveAt").asText()));
        assertThrows(SecurityException.class,()->registry.revokeMapping(sender,revoke));
        when(owner.revoked(sender,revoke)).thenReturn(true);
        var start=new CountDownLatch(1);
        Callable<Void> task=()->{
          start.await();
          transactions.executeWithoutResult(status->registry.revokeMapping(sender,revoke));
          return null;
        };
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
          var first=pool.submit(task);
          var second=pool.submit(task);
          start.countDown();
          first.get(20,TimeUnit.SECONDS);
          second.get(20,TimeUnit.SECONDS);
        }
        assertEquals(1,db.sql("select count(*) from ouf_authorization.row_iam_revocation").query(Integer.class).single());
        assertEquals(2,db.sql("""
            select count(*) from ouf_onboarding.row_control_delivery d
            join ouf_onboarding.row_control_event e using(event_id)
            join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id
            where not e.allowed and not a.allowed and a.decision_code='IAM_REVOKED' and d.state='READY'
            """).query(Integer.class).single());
        var peer=new RowDeliveryTest.Peer() {
          @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
            assertFalse(body.get("allowed").booleanValue());
            var reply=super.exchange(body,recipient,lookup);
            if ("UDP".equals(recipient) && !lookup) throw new AssertionError("crash after commit");
            return reply;
          }
        };
        assertEquals("crash after commit",assertThrows(AssertionError.class,()->new RowDelivery(db).step("UDP",peer)).getMessage());
        assertTrue(new RowDelivery(db).step("INGESTION_RUNTIME",peer));
        assertEquals(1,db.sql("""
            update ouf_onboarding.row_control_delivery set due_at=clock_timestamp()-interval '1 second'
            where recipient='UDP' and state='SENDING'
            """).update());
        assertTrue(new RowDelivery(db).step("UDP",peer));
        assertEquals(2,peer.sends);
        assertEquals(1,peer.lookups);
        assertEquals(1,db.sql("select count(*) from ouf_onboarding.row_control_status where complete")
            .query(Integer.class).single());
        var grant=(ObjectNode)c8.at("/third/grant");
        when(slots.current(key)).thenReturn(Optional.of(grant));
        var disabled=new RowPeriodicOwners(new RowPeriodicEvidence(db,registry,I,U),gateway,transactions,
            Optional.of(slots),I,U,"test-semantic",false,CLOCK);
        var answer=disabled.answer(actor(I,"ouf.authorization.ingestion-decision.read"),key.source(),key.scopeHash(),
            AUTHORIZATION).orElseThrow();
        assertEquals(canonical(c8.get("deny")),canonical(answer));
        assertEquals(c8.at("/pins/deny").textValue(),hash(answer));
        verifyNoInteractions(gateway);
      } finally { sql.execute("drop database "+name+" with (force)"); }
    }
  }

  private void seed(JdbcClient db) {
    var params=Map.of("s",key.source(),"t",key.tenant(),"v",UUID.randomUUID(),
        "pub",UUID.fromString(c8.at("/third/grant/publicationId").asText()),"ref",c8.at("/P/scope/bundleRef").asText(),
        "hash",c8.at("/P/bundleHash").asText(),"reader",I,"audit",UUID.fromString(c8.at("/third/grant/events/AUTHORIZATION/0/eventId").asText()));
    db.sql("""
        insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
        values(:s,'test','INTERNAL_MANAGED','MANAGED','test')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
        values(:v,:s,1,'ACTIVE',:hash,clock_timestamp())
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,
          bundle_version,bundle,checksum,active,effective_from)
        values(:pub,:s,:v,1,jsonb_build_object('configurationHash',cast(:hash as text)),:hash,true,clock_timestamp())
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
          bundle_hash,receipt_ref,artifact,approved_model,manifest)
        values(:ref,:pub,:t,:s,gen_random_uuid(),:hash,'test','{"configRevision":4}','{}','{}')
        """).params(params).update();
    db.sql("""
        insert into ouf_authorization.authorization_decision_audit values(:audit,'read','test',1,:t,'subject',:reader,
          'ouf.onboarding.configuration.read','READ',true,'ALLOW','test',now())
        """).params(params).update();
    // Historical unproven positive cannot be sent. Its sequence still anchors the C8 negative.
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
          stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at)
        values(:audit,:t,:s,:ref,'AUTHORIZATION','MAPPING_READ',
          jsonb_build_array('MAPPING_READ',cast(:ref as text),cast(:reader as text))::text,
          1,:v,11,'read',true,'2026-01-15T08:55:00Z')
        """).params(params).update();
  }
}
