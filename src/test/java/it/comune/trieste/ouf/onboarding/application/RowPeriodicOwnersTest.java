package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicControl.Producer.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.URI;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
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
    local=new RowPeriodicEvidence.Local(input.archive(),input.history(),readerAudit(audit,I),readerAudit(UUID.randomUUID(),U),
        new AuthorizationPolicyRegistry.ActiveBundle("test",1,CLOCK.instant()));
    job=(ObjectNode)input.onboardingJob();
    doAnswer(call->call.<TransactionCallback<?>>getArgument(0).doInTransaction(null)).when(tx).execute(any());
    doCallRealMethod().when(tx).executeWithoutResult(any());
    var recovery=mock(SourceApiRecovery.class);
    doAnswer(call->call.<Supplier<?>>getArgument(3).get()).when(recovery).fetch(anyString(),anyString(),anyString(),any());
    useRecovery(recovery);
    when(slots.reserved(key,input.request())).thenReturn(basis);
    doThrow(new SecurityException()).when(evidence).caller(eq(actor(U,POST)),any());
    when(slots.publish(eq(key),eq(1L),any())).thenReturn(true);
    when(evidence.load(key,basis)).thenReturn(local);
    for (String p:List.of("ONBOARDING","AUTHORIZATION")) {
      when(gateway.periodicBinding(key.tenant(),key.source(),p)).thenReturn(hash(JSON.valueToTree(p)));
      when(gateway.periodicExchange(eq(key.tenant()),eq(key.source()),eq(p),eq("INSTALLED"),any())).thenReturn(job.deepCopy());
      when(gateway.periodicExchange(eq(key.tenant()),eq(key.source()),eq(p),eq("HEAD"),any()))
          .thenReturn((ObjectNode)input.request().get("base"));
    }
  }

  private String grantId(String id) {
    return "periodic-v1:"+key.tenant()+":"+(id.equals(U)?"udp":"ingestion")+":"+RowExchange.READ;
  }

  private static AuthorizationPolicyRegistry.ReaderAudit readerAudit(UUID id,String reader) {
    return new AuthorizationPolicyRegistry.ReaderAudit(id,"service",reader.equals(I)?MappingReader.INGESTION_RUNTIME:MappingReader.UDP,"grant-"+reader,1);
  }

  private PrincipalContext actor(String client,String... scopes) {
    return new PrincipalContext("service",key.tenant(),PrincipalContext.ActorType.SERVICE,client,
        "test","issuer","audience",Set.of(scopes));
  }

  private RowPeriodicOwners replica(boolean enabled) {
    return new RowPeriodicOwners(evidence,gateway,tx,Optional.of(slots),"test-semantic",enabled,CLOCK,
        "iam","test.revoke",hash(job));
  }

  private ObjectNode issue() { return replica(true).issue(actor(I,POST),key.source(),basis.request()); }

  @Test void winnerDuringRemoteChecksIsReturnedWithoutPublishingAgain() {
    var winner=issue();
    clearInvocations(slots,evidence);
    when(slots.issued(key,basis.request())).thenReturn(Optional.empty(),Optional.of(winner));
    assertEquals(winner,issue());
    verify(slots,never()).publish(any(),anyLong(),any());
    verify(evidence,never()).retain(any(),anyBoolean());
  }

  @Test void replayRereadsFourIndependentProofsForOneHash() {
    var pair=issue();
    assertEquals(pair,issue());
    assertTrue(pair.at("/grant/udpInstalled").booleanValue());
    var query=job.deepCopy();
    query.remove("state");
    var head=JSON.createObjectNode();
    head.set("scope",basis.facts().get("scope"));
    head.set("partitionKey",c8.at("/first/request/lot/partitionKey"));
    assertEquals(basis.request().at("/base/scope"),head.get("scope"));
    for (String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      verify(gateway,times(2)).periodicExchange(key.tenant(),key.source(),owner,"INSTALLED",query);
      verify(gateway,times(2)).periodicExchange(key.tenant(),key.source(),owner,"HEAD",head);
    }
    verify(evidence,times(4)).retain(any(),eq(true));
    verify(evidence,times(4)).lock(key);
    when(slots.publish(eq(key),eq(1L),any())).thenReturn(false);
    assertThrows(SecurityException.class,this::issue);
  }

  @Test void incompleteRevocationChannelClosesBothPositivePaths() {
    var pin=hash(job);
    for (var profile:List.of(List.of("","test.revoke",pin),List.of("iam","",pin),List.of("iam","test.revoke",""),
        List.of("bad client","test.revoke",pin),List.of("iam","two scopes",pin),List.of("iam","test.revoke","sha256:1"))) {
      var service=new RowPeriodicOwners(evidence,gateway,tx,Optional.of(slots),"test-semantic",true,CLOCK,
          profile.get(0),profile.get(1),profile.get(2));
      assertThrows(SecurityException.class,()->service.issue(actor(I,POST),key.source(),basis.request()));
      var grant=(ObjectNode)c8.at("/first/grant").deepCopy();
      grant.set("scope",basis.facts().get("scope"));
      grant.setAll(basis.request());
      when(slots.current(key)).thenReturn(Optional.of(grant));
      assertThrows(SecurityException.class,()->service.answer(actor(I,"ouf.authorization.ingestion-decision.read"),
          key.source(),key.scopeHash(),AUTHORIZATION));
    }
    verifyNoInteractions(gateway);
  }

  @Test void periodicErrorsPreserveC1Classification() {
    for (int status:List.of(400,409,413)) {
      var failure=assertThrows(SourceApiFetchPort.Failure.class,()->RowControlGateway.periodicError(status,List.of()));
      assertFalse(failure.transientFailure());
      assertEquals(status,RowControlGateway.periodicFailure(failure).status().value());
    }
    assertEquals("SOURCE_ADMISSION_DENIED",assertThrows(SourceApiFetchPort.Failure.class,
        ()->RowControlGateway.periodicError(403,List.of())).code());
    for (int status:List.of(408,425,429,500,501,502,503,504,599)) {
      var failure=assertThrows(SourceApiFetchPort.Failure.class,()->RowControlGateway.periodicError(status,List.of("120")));
      assertTrue(failure.transientFailure(),"HTTP "+status);
      assertEquals(status==429?"SOURCE_RATE_LIMITED":"SOURCE_UNAVAILABLE",failure.code());
      assertEquals(Duration.ofSeconds(120),failure.retryAfter());
    }
    assertFalse(assertThrows(SourceApiFetchPort.Failure.class,
        ()->RowControlGateway.periodicError(202,List.of())).transientFailure());
  }

  @Test void aDenialThreeSecondsBeforeExpiryLeavesTheSameRequestPending() {
    var denied=assertThrows(SourceApiFetchPort.Failure.class,()->RowControlGateway.periodicError(403,List.of(),true));
    doThrow(denied).doReturn(basis.request().get("base")).when(gateway)
        .periodicExchange(anyString(),anyString(),eq("ONBOARDING"),eq("HEAD"),any());
    var fresh=basis.facts().deepCopy();
    var end=CLOCK.instant().plusSeconds(3).toString();
    basis.facts().put("attestationExpiresAt",end).put("expiresAt",end);
    var failure=assertThrows(SourceApiFetchPort.Failure.class,this::issue);
    assertTrue(failure.transientFailure());
    verify(slots,never()).reject(any(),any(),any());
    verify(evidence,never()).invalidate(any(),any(),any(),any());
    basis.facts().setAll(fresh);
    var restarted=new RowPeriodicOwners(evidence,gateway,tx,Optional.of(slots),"test-semantic",true,
        Clock.offset(CLOCK,Duration.ofSeconds(6)),"iam","test.revoke",hash(job));
    assertNotNull(restarted.issue(actor(I,POST),key.source(),basis.request()).get("grant"));
  }

  @Test void identityDriftRefusesWithoutRollingBackOrCreatingADenial() {
    var registry=new AuthorizationPolicyRegistry(null,null,null);
    var drift=new AuthorizationPolicyRegistry.CurrentRead(actor(U,RowExchange.READ),null);
    var audit=new AuthorizationPolicyRegistry.ReaderAudit(UUID.randomUUID(),"prior-subject",MappingReader.UDP,"grant-"+U,1);
    assertTrue(registry.refused(drift,audit,key.tenant(),key.source(),"ref",CLOCK.instant(),null));
  }

  @Test void headVetoPrecedesRecoverySettlement() {
    var recovery=mock(SourceApiRecovery.class);
    useRecovery(recovery);
    var head=JSON.createObjectNode();
    head.set("scope",basis.facts().get("scope"));
    head.set("partitionKey",basis.request().at("/lot/partitionKey"));
    var denied=assertThrows(SourceApiFetchPort.Failure.class,()->RowControlGateway.periodicError(403,List.of(),true));
    doThrow(denied).when(gateway).periodicExchange(key.tenant(),key.source(),"AUTHORIZATION","HEAD",head);
    doAnswer(call->{
      try { return call.<Supplier<?>>getArgument(3).get(); }
      catch (SourceApiFetchPort.Failure failure) {
        verify(evidence).invalidate(key,"AUTHORIZATION","HEAD",hash(head));
        verify(slots).reject(key,basis,"HEAD_DENIED");
        throw new StoppedAfterVeto();
      }
    }).when(recovery).fetch(anyString(),anyString(),anyString(),any());
    assertThrows(StoppedAfterVeto.class,this::issue);
    verify(slots,never()).publish(any(),anyLong(),any());
  }

  @Test void headConflictReleasesOnlyTheAttemptWithoutVetoingTheQuery() {
    var conflict=assertThrows(SourceApiFetchPort.Failure.class,()->RowControlGateway.periodicError(409,List.of(),true));
    doThrow(conflict)
        .when(gateway).periodicExchange(anyString(),anyString(),eq("AUTHORIZATION"),eq("HEAD"),any());
    assertEquals(409,assertThrows(DomainFailure.class,this::issue).status().value());
    verify(slots).reject(key,basis,"HEAD_CONFLICT");
    verify(evidence,never()).invalidate(any(),anyString(),anyString(),anyString());
    verify(slots,never()).publish(any(),anyLong(),any());
  }

  @Test void replayedDenialCannotRejectAnotherReservation() {
    var recovery=mock(SourceApiRecovery.class);
    useRecovery(recovery);
    doAnswer(call->call.<Supplier<?>>getArgument(3).get()).when(recovery).fetch(anyString(),anyString(),anyString(),any());
    doThrow(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null))
        .when(recovery).fetch(anyString(),anyString(),eq(RowControlGateway.recoveryResource("HEAD",key.source())),any());
    assertThrows(SourceApiFetchPort.Failure.class,this::issue);
    verify(slots,never()).reject(any(),any(),anyString());
    verify(evidence,never()).invalidate(any(),anyString(),anyString(),anyString());
    verify(slots,never()).publish(any(),anyLong(),any());
  }

  @Test void disabledIncompleteOrWrongCallerNeverProbes() {
    assertThrows(SecurityException.class,()->replica(false).issue(actor(I,POST),key.source(),basis.request()));
    assertThrows(SecurityException.class,()->replica(true).issue(actor(U,POST),key.source(),basis.request()));
    assertThrows(SecurityException.class,()->replica(true).issue(actor(I,POST,"other"),key.source(),basis.request()));
    assertThrows(SecurityException.class,()->replica(true).issue(actor(I,POST),"other",basis.request()));
    var missing=new RowPeriodicOwners(evidence,gateway,tx,Optional.empty(),"semantic",true,CLOCK,
        "iam","test.revoke",hash(job));
    assertThrows(SecurityException.class,()->missing.issue(actor(I,POST),key.source(),basis.request()));
    verifyNoInteractions(gateway);
  }

  @Test void absentOwnerPendingJobWrongPinAndForbiddenNeverPublish() {
    doReturn(job.deepCopy().put("state","PENDING"),job.deepCopy().put("attestationRef",
        local.archive().at("/evidence/attestations/0/attestationRef").asText()))
        .doThrow(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null))
        .when(gateway).periodicExchange(anyString(),anyString(),eq("AUTHORIZATION"),eq("INSTALLED"),any());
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
    var changed=new RowPeriodicEvidence.Local(local.archive(),local.history(),readerAudit(UUID.randomUUID(),I),
        local.udpAudit(),local.policy());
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

  private interface DatabaseTest {
    void run(JdbcClient db,TransactionTemplate transactions,AuthorizationPolicyRegistry registry,RowAuthority owner) throws Exception;
  }

  private void database(DatabaseTest test) throws Exception {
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
        org.springframework.test.util.ReflectionTestUtils.setField(registry,"ingestionClient",I);
        org.springframework.test.util.ReflectionTestUtils.setField(registry,"udpClient",U);
        test.run(db,transactions,registry,owner);
      } finally { sql.execute("drop database "+name+" with (force)"); }
    }
  }

  @Test void concurrentRevocationCommitsBothVetoesBeforeGetAndLookupSurvivesCrash() throws Exception {
    database((db,transactions,registry,owner)->{
        // This negative vector uses the original C8 scope, independent of the compiled archive.
        var scope=c8.at("/P/scope");
        key=new Key(scope.get("tenant").asText(),scope.get("sourceId").asText(),hash(scope).substring(7));
        transactions.executeWithoutResult(status->registry.publishAndActivate(
            new PolicyBundle("test",1,CLOCK.instant(),List.of(),List.of()),"test"));
        seed(db);
        var archive=new RowPeriodicEvidence(db,registry);
        // Exercise V64 idempotence and the binding fence separately from the V62 veto.
        var input=new RowPeriodicGrant.Input(basis.facts(),local.archive(),basis.request(),basis.slot(),
            job,job.deepCopy(),local.history(),basis.profile(),basis.listChanges());
        var draft=RowPeriodicGrant.prepare(input,CLOCK.instant());
        var approval=new Approval(AUTHORIZATION,hash(basis.request()),hash(job),job,
            (ObjectNode)basis.request().get("base"),draft,1,1);
        archive.retain(approval,true);
        archive.retain(approval,true);
        archive.retain(approval,false);
        var drift=new Approval(AUTHORIZATION,approval.requestHash(),hash(c8.get("P")),job,approval.head(),draft,1,1);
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
        var disabled=new RowPeriodicOwners(new RowPeriodicEvidence(db,registry),gateway,transactions,
            Optional.of(slots),"test-semantic",false,CLOCK,"","","");
        assertThrows(SecurityException.class,()->disabled.answer(actor(I,"ouf.authorization.ingestion-decision.read"),
            key.source(),key.scopeHash(),AUTHORIZATION));
        var answer=archive.denial(key,grant,AUTHORIZATION).orElseThrow();
        assertEquals(canonical(c8.get("deny")),canonical(answer));
        assertEquals(c8.at("/pins/deny").textValue(),hash(answer));
        verifyNoInteractions(gateway);
    });
  }

  private static final class StoppedBeforeVeto extends Error {}
  private static final class StoppedAfterVeto extends Error {}
  private static final class StoppedAfterSettlement extends Error {}

  // Exercise the gateway's actual recovery boundary, replacing just the HTTP exchange.
  private void useRecovery(SourceApiRecovery recovery) {
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"recovery",recovery);
    doCallRealMethod().when(gateway).periodicRead(anyString(),anyString(),anyString(),anyString(),any(),any(),any());
  }

  @Test void badGatewayPausesTheSameReadAcrossRestart() throws Exception {
    database((db,transactions,registry,owner)->{
      var query=job.deepCopy();
      query.remove("state");
      doAnswer(call->{
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        RowControlGateway.periodicError(502,List.of("120"));
        return null;
      }).when(gateway).periodicExchange(eq(key.tenant()),eq(key.source()),eq("ONBOARDING"),eq("INSTALLED"),eq(query));
      for (int n=0;n<2;n++) {
        useRecovery(new SourceApiRecovery(db,transactions,registry));
        var paused=assertThrows(DomainFailure.class,()->gateway.periodicRead(key.tenant(),key.source(),
            "ONBOARDING","INSTALLED",query,()->1L,failure->fail("502 must not veto")));
        assertEquals(503,paused.status().value());
        assertEquals(true,paused.properties().get("retryable"));
        if (n==0) assertEquals(120L,paused.properties().get("retryAfter"));
      }
      assertEquals(1,db.sql("""
          select attempts from ouf_onboarding.api_fetch_recovery
          where last_code='SOURCE_UNAVAILABLE' and not paused and fence is null
            and maximum_attempts=128 and maximum_seconds=86400
            and retry_at>=started_at+interval '120 seconds'
          """).query(Integer.class).single());
      verify(gateway).periodicExchange(key.tenant(),key.source(),"ONBOARDING","INSTALLED",query);
    });
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"success","deny","denyWithUdpDrift","revision","403",
      "crashBeforeVeto","takeoverBackoff","takeoverSettled","crashAfterVeto","crashAfter403","withdraw","revocation"})
  void realOwnersFenceLatePublication(String scenario) throws Exception {
    database((db,transactions,registry,owner)->{
      useRecovery(new SourceApiRecovery(db,transactions,registry) {
        @Override <T> T fetch(String tenant,String binding,String resource,Supplier<T> call) {
          if ("crashAfterVeto".equals(scenario)) return super.fetch(tenant,binding,resource,()->{
            try { return call.get(); }
            catch (SourceApiFetchPort.Failure failure) {
              assertEquals("SOURCE_ADMISSION_DENIED",failure.code());
              throw new StoppedAfterVeto();
            }
          });
          try { return super.fetch(tenant,binding,resource,call); }
          catch (SourceApiFetchPort.Failure failure) {
            if ("crashAfter403".equals(scenario) && "SOURCE_ADMISSION_DENIED".equals(failure.code()))
              throw new StoppedAfterSettlement();
            throw failure;
          }
        }
      });
      var expiry=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusSeconds(3600);
      var facts=basis.facts().deepCopy().put("expiresAt",expiry.toString()).put("attestationExpiresAt",expiry.toString());
      var archive=local.archive().deepCopy();
      archive.at("/evidence/attestations").forEach(proof->((ObjectNode)proof).put("expiresAt",expiry.toString()));
      var profile=new RowPeriodicGrant.Profile(basis.profile().onboardingClient(),basis.profile().gatewayCertificateSha256(),
          basis.profile().fetchScope(),expiry);
      var request=basis.request().deepCopy().put("dueAt",expiry.minusSeconds(3660).toString());
      var previous=basis.slot();
      var slot=new RowPeriodicGrant.Reservation(previous.publicationId(),previous.receiptId(),request.get("dueAt").asText(),
          previous.scopeId(),previous.snapshotGeneration(),previous.lotId(),previous.ingestionRunId(),previous.base());
      basis=new Basis(1,facts,profile,slot,request,basis.listChanges());
      when(slots.reserved(key,request)).thenReturn(basis);
      var capability=RowExchange.READ;
      var from=expiry.minusSeconds(7200);
      var grants=new ArrayList<Grant>();
      var revision=new java.util.concurrent.atomic.AtomicLong(1);
      boolean deny=Set.of("deny","denyWithUdpDrift").contains(scenario);
      for (String id:List.of(I,U)) {
        grants.add(new Grant(grantId(id),capability,key.tenant(),null,id,null,from,expiry,null));
        var principal=id.equals(U) && "denyWithUdpDrift".equals(scenario)
            ?new PrincipalContext("changed-subject",key.tenant(),PrincipalContext.ActorType.SERVICE,U,
                "test","issuer","audience",Set.of(capability))
            :actor(id,capability);
        when(owner.periodicPrincipal(key.tenant(),key.source(),facts.at("/scope/bundleRef").asText(),id))
            .thenReturn(principal);
        when(owner.read(eq(principal),eq(key.source()),anyString())).thenAnswer(call->{
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          return new RowAuthority.ReadProof(grantId(id),id.equals(U)?revision.get():1,expiry);
        });
      }
      if (deny) {
        var constraints=new GrantConstraints("DENY",null,"published-configuration",key.source(),
            Map.of("sourceRef",key.source()),null,null,null,null,null);
        grants.add(new Grant("deny",capability,key.tenant(),null,I,null,from.plusSeconds(1800),expiry,constraints));
      }
      var descriptor=new CapabilityDescriptor(capability,"READ",capability,Set.of(PrincipalContext.ActorType.SERVICE));
      var post=new CapabilityDescriptor(POST,"COMMAND",POST,Set.of(PrincipalContext.ActorType.SERVICE));
      grants.add(new Grant("request",POST,key.tenant(),null,I,null,from,expiry,null));
      var policy=new PolicyBundle("test",1,from,List.of(descriptor,post),grants);
      if (deny) {
        var resource=new it.comune.trieste.ouf.authorization.ResourceContext("published-configuration",key.source(),
            key.tenant(),null,Map.of("sourceRef",key.source(),"module","ONBOARDING"));
        assertTrue(it.comune.trieste.ouf.authorization.AuthorizationPolicy.evaluate(policy,actor(I,capability),
            resource,capability,"READ",from.plusSeconds(60)).allowed());
        assertEquals("EXPLICIT_DENY",it.comune.trieste.ouf.authorization.AuthorizationPolicy.evaluate(policy,
            actor(I,capability),resource,capability,"READ",Instant.now()).decisionCode());
      }
      transactions.executeWithoutResult(status->{
        registry.publishAndActivate(policy,"test");
        publication(db,archive,from,expiry);
      });
      var peer=new RowDeliveryTest.Peer();
      for (String recipient:List.of("INGESTION_RUNTIME","UDP"))
        for (int n=0;n<3;n++) assertTrue(new RowDelivery(db).step(recipient,peer));
      var first=replica(db,registry,transactions);
      var second=replica(db,registry,transactions);
      var caller=actor(I,POST);
      assertEquals(503,assertThrows(DomainFailure.class,()->first.issue(caller,key.source(),request)).status().value());
      verify(gateway,never()).periodicExchange(anyString(),anyString(),anyString(),anyString(),any());
      assertTrue(new RowDelivery(db,true).step("UDP",peer));
      assertEquals("ACK",db.sql("select state from ouf_onboarding.row_lot_delivery").query(String.class).single());
      if ("success".equals(scenario)) {
        var pair=first.issue(caller,key.source(),request);
        assertEquals(pair,second.issue(caller,key.source(),request));
        assertEquals(2,proofCount(db));
        when(slots.current(key)).thenReturn(Optional.of((ObjectNode)pair.get("grant")));
        var answer=second.answer(actor(I,"ouf.authorization.ingestion-decision.read"),key.source(),key.scopeHash(),
            AUTHORIZATION).orElseThrow();
        assertEquals(hash(pair.get("grant")),answer.get("grantHash").asText());
        return;
      }
      if (deny) {
        assertThrows(SecurityException.class,()->first.issue(caller,key.source(),request));
        assertEquals(List.of(I),db.sql("""
            select service_principal_id from ouf_authorization.authorization_decision_audit where not allowed
            """).query(String.class).list());
        assertEquals(List.of("INGESTION_RUNTIME","UDP"),db.sql("""
            select d.recipient from ouf_onboarding.row_control_event e
            join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id
            join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id
            where not e.allowed and not a.allowed and a.decision_code='EXPLICIT_DENY' and d.state='READY'
              and a.service_principal_id=:reader and e.operation='MAPPING_READ' and e.sequence=2
            order by d.recipient
            """).param("reader",I).query(String.class).list());
        verify(gateway,never()).periodicExchange(anyString(),anyString(),anyString(),anyString(),any());
      } else {
        var read=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        var afterFourthRead=new java.util.concurrent.atomic.AtomicBoolean();
        var denied=new java.util.concurrent.atomic.AtomicBoolean();
        boolean takeover=scenario.startsWith("takeover");
        boolean interrupted=takeover || "crashBeforeVeto".equals(scenario);
        var unavailable=new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call->{
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          if (unavailable.getAndSet(false)) RowControlGateway.periodicError(502,List.of("120"));
          if (denied.get()) {
            try { RowControlGateway.periodicError(403,List.of()); }
            catch (SourceApiFetchPort.Failure failure) {
              if (interrupted) throw new StoppedBeforeVeto();
              throw failure;
            }
          }
          return job.deepCopy();
        }).when(gateway).periodicExchange(anyString(),anyString(),eq("ONBOARDING"),eq("INSTALLED"),any());
        doAnswer(call->{
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          afterFourthRead.set(true);
          return request.get("base").deepCopy();
        }).when(gateway).periodicExchange(anyString(),anyString(),eq("AUTHORIZATION"),eq("HEAD"),any());
        doAnswer(call->{
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          if (afterFourthRead.compareAndSet(true,false)) {
            read.countDown();
            assertTrue(resume.await(20,TimeUnit.SECONDS));
          }
          return new RowAuthority.ReadProof(grantId(I),1,expiry);
        }).when(owner).read(eq(actor(I,capability)),eq(key.source()),anyString());
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
          var late=pool.submit(()->first.issue(caller,key.source(),request));
          try {
            assertTrue(read.await(20,TimeUnit.SECONDS));
            switch (scenario) {
              case "crashBeforeVeto","takeoverBackoff","takeoverSettled" -> {
                denied.set(true);
                assertThrows(StoppedBeforeVeto.class,()->second.issue(caller,key.source(),request));
                denied.set(false);
                assertEquals(1,db.sql("select count(*) from ouf_onboarding.api_fetch_recovery where fence is not null")
                    .query(Integer.class).single());
                assertEquals(0,db.sql("select count(*) from ouf_onboarding.row_periodic_veto").query(Integer.class).single());
                if (takeover) {
                  unavailable.set(true);
                  takeOver(db,transactions,registry,request,"takeoverSettled".equals(scenario));
                }
              }
              case "403","crashAfterVeto","crashAfter403" -> {
                denied.set(true);
                if ("crashAfterVeto".equals(scenario))
                  assertThrows(StoppedAfterVeto.class,()->second.issue(caller,key.source(),request));
                else if ("crashAfter403".equals(scenario))
                  assertThrows(StoppedAfterSettlement.class,()->second.issue(caller,key.source(),request));
                else assertThrows(SourceApiFetchPort.Failure.class,()->second.issue(caller,key.source(),request));
                denied.set(false);
                assertEquals("crashAfterVeto".equals(scenario)?1:0,
                    db.sql("select count(*) from ouf_onboarding.api_fetch_recovery").query(Integer.class).single());
                var query=job.deepCopy();
                query.remove("state");
                assertEquals(1,db.sql("""
                    select count(*) from ouf_onboarding.row_periodic_veto where tenant_id=:t and source_id=:s
                      and scope_hash=:h and producer='ONBOARDING' and operation='INSTALLED' and query_hash=:q
                    """).param("t",key.tenant()).param("s",key.source()).param("h",key.scopeHash())
                    .param("q",hash(query)).query(Integer.class).single());
                assertEquals(0,db.sql("select count(*) from ouf_onboarding.row_control_event where not allowed")
                    .query(Integer.class).single());
              }
              case "withdraw" -> {
                assertEquals(1,db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s")
                    .param("s",key.source()).update());
                assertEquals(1,db.sql("select count(*) from ouf_onboarding.row_mapping_withdrawal_outbox")
                    .query(Integer.class).single());
              }
              case "revision" -> revision.incrementAndGet();
              case "revocation" -> {
                var sender=actor("iam","test.revoke");
                var revoke=new RowAuthority.Revocation(UUID.randomUUID(),grantId(I),key.tenant(),key.source(),I,2,Instant.now());
                when(owner.revoked(sender,revoke)).thenReturn(true);
                transactions.executeWithoutResult(status->registry.revokeMapping(sender,revoke));
              }
              default -> fail(scenario);
            }
          } finally { resume.countDown(); }
          var error=assertThrows(ExecutionException.class,()->late.get(20,TimeUnit.SECONDS));
          if (interrupted) {
            var failure=assertInstanceOf(DomainFailure.class,error.getCause());
            assertEquals(503,failure.status().value());
            assertEquals("takeoverSettled".equals(scenario)?"ROW_PROBE_SUPERSEDED":"ROW_PROBE_PENDING",failure.code());
          } else assertInstanceOf(SecurityException.class,error.getCause());
        }
      }
      useRecovery(new SourceApiRecovery(db,transactions,registry));
      var restarted=replica(db,registry,transactions);
      if ("takeoverSettled".equals(scenario)) {
        verify(slots,never()).publish(any(),anyLong(),any());
        assertEquals(0,proofCount(db));
        assertTrue(restarted.issue(caller,key.source(),request).at("/grant/udpInstalled").booleanValue());
        verify(slots).publish(any(),anyLong(),any());
        assertEquals(2,proofCount(db));
        return;
      }
      if ("crashBeforeVeto".equals(scenario) || "takeoverBackoff".equals(scenario)) {
        var waiting=assertThrows(DomainFailure.class,()->restarted.issue(caller,key.source(),request));
        assertEquals(503,waiting.status().value());
        int attempts="takeoverBackoff".equals(scenario)?2:1;
        assertEquals(attempts,db.sql("select attempts from ouf_onboarding.api_fetch_recovery").query(Integer.class).single());
        assertEquals(attempts+1L,db.sql("""
            select generation from ouf_onboarding.row_periodic_probe
            where producer='ONBOARDING' and operation='INSTALLED'
            """).query(Long.class).single());
      } else assertThrows(SecurityException.class,()->restarted.issue(caller,key.source(),request));
      verify(slots,never()).publish(any(),anyLong(),any());
      assertEquals(0,proofCount(db));
    });
  }

  private void takeOver(JdbcClient db,TransactionTemplate transactions,AuthorizationPolicyRegistry registry,
      ObjectNode request,boolean settle) {
    // Expire only the abandoned attempt. Keep the incident, deadline and consumed attempt.
    var incident=db.sql("""
        update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()-interval '1 second'
        where attempts=1 and fence is not null returning incident_id
        """).query(UUID.class).single();
    useRecovery(new SourceApiRecovery(db,transactions,registry));
    var successor=replica(db,registry,transactions);
    var retry=assertThrows(DomainFailure.class,()->successor.issue(actor(I,POST),key.source(),request));
    assertEquals(503,retry.status().value());
    assertEquals(120L,retry.properties().get("retryAfter"));
    assertEquals(incident,db.sql("""
        select incident_id from ouf_onboarding.api_fetch_recovery where attempts=2
          and last_code='SOURCE_UNAVAILABLE' and fence is null and not paused and retry_at>clock_timestamp()
        """).query(UUID.class).single());
    if (settle) {
      // Settle just this V52 read. No new grant or veto can mask a stale publication.
      assertEquals(1,db.sql("""
          update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()-interval '1 second'
          where incident_id=:id
          """).param("id",incident).update());
      var query=job.deepCopy();
      query.remove("state");
      var archive=new RowPeriodicEvidence(db,registry);
      var recovered=gateway.periodicRead(key.tenant(),key.source(),"ONBOARDING","INSTALLED",query,
          ()->transactions.execute(status->archive.beginProbe(key,"ONBOARDING","INSTALLED")),
          failure->fail("unexpected veto"));
      assertEquals(job,recovered.response());
      assertEquals(4L,recovered.generation());
      assertEquals(0,db.sql("select count(*) from ouf_onboarding.api_fetch_recovery").query(Integer.class).single());
    }
    assertEquals(0,db.sql("select count(*) from ouf_onboarding.row_periodic_veto").query(Integer.class).single());
  }

  private static int proofCount(JdbcClient db) {
    return db.sql("select count(*) from ouf_onboarding.row_periodic_owner_proof").query(Integer.class).single();
  }

  private RowPeriodicOwners replica(JdbcClient db,AuthorizationPolicyRegistry registry,TransactionTemplate transactions) {
    return new RowPeriodicOwners(new RowPeriodicEvidence(db,registry),gateway,transactions,Optional.of(slots),
        "test-semantic",true,Clock.systemUTC(),"iam","test.revoke",hash(job));
  }

  private void publication(JdbcClient db,ObjectNode archive,Instant from,Instant expiry) {
    var p=archive.get("publication");
    var m=archive.get("mapping");
    var e=archive.get("evidence");
    var material=JSON.createObjectNode();
    for (String field:List.of("model","manifest","generation")) material.set(field,e.get(field));
    material.putObject("decision").put("action","confirm").put("channel","THS")
        .set("configurationHash",e.at("/thsApproval/configurationHash"));
    var params=new HashMap<String,Object>();
    params.put("s",key.source());
    params.put("t",key.tenant());
    params.put("practice",UUID.randomUUID());
    params.put("pub",basis.slot().publicationId());
    params.put("receipt",basis.slot().receiptId());
    params.put("v",UUID.fromString(m.get("onboardingVersionId").asText()));
    params.put("challenge",UUID.fromString(e.at("/nativeDecision/challengeId").asText()));
    params.put("decision",UUID.fromString(e.at("/nativeDecision/decisionId").asText()));
    params.put("analysis",UUID.fromString(m.at("/model/analysisId").asText()));
    params.put("ths",UUID.fromString(e.at("/thsApproval/decisionId").asText()));
    params.put("version",e.at("/thsApproval/version").intValue());
    params.put("cfg",m.get("configurationHash").asText());
    params.put("revision",m.get("configRevision").longValue());
    params.put("ref",m.at("/scope/bundleRef").asText());
    params.put("type",m.at("/scope/typeCode").asText());
    params.put("collection",p.at("/extractionProfile/selection/collection").asText());
    params.put("until",java.sql.Timestamp.from(expiry));
    params.put("at",java.sql.Timestamp.from(from.plusSeconds(60)));
    db.sql("""
        insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
        values(:s,'test','EXTERNAL_API','PULL','test')
        """).params(params).update();
    db.sql("insert into ouf_onboarding.row_control_limits values(:t,:s,40,4,48)").params(params).update();
    db.sql("""
        insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
        values(:v,:s,1,'ACTIVE',:cfg,:at)
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        values(:practice,:t,'operator',:binding,'slot','BINDING_AVAILABLE',gen_random_uuid(),:until)
        """).params(params).param("binding",p.get("bindingRef").asText()).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,
          prepare_arguments,prepare_key,already_bound) values(:practice,0,:collection,:s,'{}',gen_random_uuid(),false)
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_cadence(practice_id,collection,source_id,version_id,publication_id,
          publication_ref,publication_time,canonical_type,configuration_hash,lock_version,poll_seconds,pages_per_poll,
          expires_at,decision,receipt_id,decided_at,decided_by)
        values(:practice,:collection,:s,:v,:pub,:ref,:time,:type,:cfg,0,3600,1,:until,'CONFIRMED',:receipt,:at,'operator')
        """).params(params).param("time",from.toString()).update();
    db.sql("""
        insert into ouf_onboarding.approval_challenge(challenge_id,onboarding_version_id,source_id,configuration_hash,
          status,expires_at,confirmed_at,config_revision) values(:challenge,:v,:s,:cfg,'CONFIRMED',:until,:at,:revision)
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.approval_decision(decision_id,challenge_id,onboarding_version_id,actor_subject,
          decision,target_hash,authentication_context_ref,config_revision)
        values(:decision,:challenge,:v,'operator','APPROVE',:cfg,'test',:revision)
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.managed_onboarding_review(tenant_id,subject_id,command_key,request_hash,source_id,
          onboarding_version_id,challenge_id,configuration_hash,readiness_phase)
        values(:t,'operator','test',:cfg,:s,:v,:challenge,:cfg,'ACTIVE')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.row_model_history(tenant_id,analysis_id,practice_id,version,actor,auth_context,
          event_id,request_hash,material,material_hash)
        values(:t,:analysis,:practice,:version,'operator','test',:ths,:cfg,:material,:digest)
        """).params(params).param("material",canonical(material)).param("digest",hash(material)).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_check values(:challenge,0,:digest,:archive,:pub)
        """).params(params).param("digest",basis.facts().get("candidateHash").asText()).param("archive",canonical(e)).update();
    db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,
          bundle_version,bundle,checksum,active,effective_from)
        values(:pub,:s,:v,1,cast(:body as jsonb),:checksum,true,:at)
        """).params(params).param("body",canonical(p)).param("checksum",p.get("checksum").asText()).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
          bundle_hash,receipt_ref,artifact,approved_model,manifest)
        values(:ref,:pub,:t,:s,:analysis,:digest,:receiptRef,:mapping,:model,:manifest)
        """).params(params).param("digest",m.get("bundleHash").asText()).param("receiptRef",e.get("receiptRef").asText())
        .param("mapping",canonical(m)).param("model",canonical(e.get("model"))).param("manifest",canonical(e.get("manifest"))).update();
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
          stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until)
        values(:pub,:t,:s,:ref,'ONBOARDING','PUBLISH','PUBLISH:'||:ref,1,:v,:revision,cast(:decision as text),true,:at,:until)
        """).params(params).update();
    for (String id:List.of(I,U)) {
      params.put("audit",UUID.randomUUID());
      params.put("reader",id);
      params.put("role",id.equals(I)?"INGESTION_RUNTIME":"UDP");
      params.put("verdict","test:1:"+RowExchange.READ);
      db.sql("""
          insert into ouf_authorization.authorization_decision_audit values(:audit,:verdict,'test',1,:t,'service',:reader,
            'ouf.onboarding.configuration.read','READ',true,'ALLOW','test',:at)
          """).params(params).update();
      db.sql("""
          insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
            stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision)
          values(:audit,:t,:s,:ref,'AUTHORIZATION','MAPPING_READ',
            ouf_onboarding.row_read_stream(:ref,:role),
            1,:v,1,:verdict,true,:at,:until,:grant,1)
          """).params(params).param("grant",grantId(id)).update();
    }
    var install=RowLotCommands.install(UUID.randomUUID(),archive,archive.path("asset"));
    RowLotCommands.enqueue(db,install,"INSTALL",params.get("ref").toString(),expiry);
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
          ouf_onboarding.row_read_stream(:ref,'INGESTION_RUNTIME'),
          1,:v,11,'read',true,'2026-01-15T08:55:00Z')
        """).params(params).update();
  }
}
