package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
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

class RowPeriodicProjectionTest {
  private static final String I="client-test-i", U="client-test-u";
  private static final Instant NOW=Instant.parse("2026-01-15T09:03:00Z");
  private ObjectNode vectors,first,second;
  private RowPeriodicSlot.Cadence cadence;
  private Key key;

  @BeforeEach void fixture() throws Exception {
    try (var in=getClass().getResourceAsStream("/row-periodic-c8.json")) {
      vectors=parse(Objects.requireNonNull(in).readAllBytes());
    }
    first=(ObjectNode)vectors.at("/first/request");
    second=(ObjectNode)vectors.at("/second/request");
    var scope=first.at("/lot/scope");
    key=new Key(text(scope,"tenant"),text(scope,"sourceId"),hash(scope).substring(7));
    cadence=new RowPeriodicSlot.Cadence(uuid(text(first,"receiptId")),60,NOW.minusSeconds(600),NOW,
        uuid(text(first.get("lot"),"ingestionRunId")),"api-position:"+text(first,"scopeId")+"/2");
  }

  @Test void canonicalWireAndClock() {
    Offline.verify(vectors);
    var raw=RowIngestionDecision.wire(first);
    assertEquals(first,RowIngestionDecision.writeRequest(raw,hash(first)));
    assertThrows(IllegalArgumentException.class,()->RowIngestionDecision.writeRequest(raw,hash(second)));
    assertThrows(IllegalArgumentException.class,()->RowIngestionDecision.validateGrantRequest(first.deepCopy().put("extra",true)));
    var changed=first.deepCopy();
    ((ObjectNode)changed.get("lot")).put("lotId",UUID.randomUUID().toString());
    assertThrows(IllegalArgumentException.class,()->RowIngestionDecision.validateGrantRequest(changed));
  }

  // Also usable as a standalone offline check of the C8 calculations without a database.
  static class Offline {
    public static void main(String[] args) throws Exception {
      try (var in=Offline.class.getResourceAsStream("/row-periodic-c8.json")) {
        verify(parse(Objects.requireNonNull(in).readAllBytes()));
      }
      System.out.println("C8: 27 pins, 3 requests, commands, grants and decision pairs OK");
    }
    static void verify(ObjectNode vectors) {
      check(vectors.get("pins").size()==27);
      vectors.get("pins").fields().forEachRemaining(pin->{
        JsonNode node=vectors;
        for (String part:pin.getKey().split("\\.")) node=node.required(part);
        check(hash(node).equals(pin.getValue().textValue()));
      });
      ObjectNode previous=null;
      for (String name:List.of("first","second","third")) {
        var vector=vectors.get(name);
        var req=(ObjectNode)vector.get("request");
        validateRequest(req,Instant.parse("2026-01-15T09:03:00Z"));
        check(command(req.get("lot")).equals(vector.get("command")));
        var grant=((ObjectNode)vectors.at("/first/grant")).deepCopy();
        grant.setAll(req);
        check(completeHash(grant).equals(text(vectors.get("pins"),name+".grant")));
        check(canonical(RowPeriodicControl.yes(grant,RowPeriodicControl.Producer.ONBOARDING)).equals(canonical(vector.get("O"))));
        check(canonical(RowPeriodicControl.yes(grant,RowPeriodicControl.Producer.AUTHORIZATION)).equals(canonical(vector.get("A"))));
        if (previous!=null) check(RowPeriodicSlot.partition(req.get("lot")).equals(RowPeriodicSlot.partition(previous.get("lot"))));
        var clock=new RowPeriodicSlot.Cadence(uuid(text(req,"receiptId")),60,Instant.parse("2026-01-15T08:55:00Z"),
            Instant.parse("2026-01-15T09:03:00Z"),uuid(text(vectors.at("/first/request/lot"),"ingestionRunId")),"fixture");
        var outcome=Optional.ofNullable(req.at("/base/outcomeHash").textValue());
        check(RowPeriodicSlot.advance(clock,req,previous,outcome)==0);
        for (String invalid:List.of("2026-01-15T09:04:00Z","2026-01-15T08:54:59Z")) {
          try {
            RowPeriodicSlot.advance(clock,req.deepCopy().put("dueAt",invalid),previous,outcome);
            throw new AssertionError("Invalid dueAt accepted");
          } catch (IllegalArgumentException expected) { /* closed */ }
        }
        previous=req;
      }
    }
  }

  @Test void zeroGridConsolidationAndPreviousOutcome() {
    var outcome=Optional.of(text(second.get("base"),"outcomeHash"));
    assertEquals(0,RowPeriodicSlot.advance(cadence,first,null,Optional.empty()));
    assertEquals(0,RowPeriodicSlot.advance(cadence,second,first,outcome));
    assertEquals(2,RowPeriodicSlot.advance(cadence,second.deepCopy().put("dueAt",NOW.toString()),first,outcome));
    var early=second.deepCopy().put("dueAt",NOW.plusSeconds(60).toString());
    var offGrid=second.deepCopy().put("dueAt","2026-01-15T09:01:00.000001Z");
    for (var bad:List.of(early,offGrid,second.deepCopy().put("scopeId",UUID.randomUUID().toString()),
        second.deepCopy().put("snapshotGeneration",3),second.deepCopy().put("receiptId",UUID.randomUUID().toString())))
      assertThrows(IllegalArgumentException.class,()->RowPeriodicSlot.advance(cadence,bad,first,outcome));
    assertThrows(IllegalArgumentException.class,()->RowPeriodicSlot.advance(cadence,second,null,Optional.empty()));
    assertThrows(IllegalArgumentException.class,()->RowPeriodicSlot.advance(cadence,second,first,Optional.empty()));
    assertThrows(IllegalArgumentException.class,()->RowPeriodicSlot.advance(cadence,second,first,Optional.of(hash(first))));
    var pending=new RowPeriodicSlot.Cadence(cadence.receipt(),60,cadence.published(),NOW,cadence.run(),null);
    assertThrows(IllegalArgumentException.class,()->RowPeriodicSlot.advance(pending,second,first,outcome));
  }

  @Test void receiptBindsOnlyTheInitialRunAndItsPosition() {
    var receipt=new SourceApiCadence.RunReceipt(uuid(text(first,"publicationId")),text(first.at("/lot/scope"),"bundleRef"),
        cadence.receipt(),cadence.run(),cadence.position(),true,true);
    assertEquals("sha256:a8cbc04dcc7ae24fd553771d3b79b77a2fbbf8b02225f1e0fcf005992b9c7668",hash(JSON.valueToTree(receipt)));
    SourceApiCadence.firstRun(receipt,first);
    SourceApiCadence.firstRun(receipt,first);
    assertThrows(DomainFailure.class,()->SourceApiCadence.firstRun(receipt,second));
    var other=new SourceApiCadence.RunReceipt(receipt.publicationId(),receipt.publicationRef(),receipt.receiptId(),
        uuid(text(second.get("lot"),"ingestionRunId")),cadence.position(),true,true);
    assertThrows(DomainFailure.class,()->SourceApiCadence.firstRun(other,first));
    assertThrows(DomainFailure.class,()->SourceApiCadence.firstRun(receipt,first.deepCopy().put("scopeId",UUID.randomUUID().toString())));
  }

  @Test void defaultOffMissingProfileAndNoCheckBeforeAck() throws Exception {
    var control=mock(RowControlGateway.class);
    var claim=mock(ManagedOnboardingReviewService.ActivationClaim.class);
    when(claim.source()).thenReturn(key.source());
    var input=material();
    var bare=input.archive().deepCopy();
    ((ObjectNode)bare.get("evidence")).remove("attestations");
    for (boolean o:List.of(false,true)) for (boolean a:List.of(false,true)) {
      var journal=new RowPeriodicPreflight(null,control,o,a,true,I,U,o&&a?"":input.profile().gatewayCertificateSha256());
      assertThrows(SecurityException.class,()->journal.deliver(key.tenant(),input.slot().publicationId(),bare,claim));
    }
    var gateway=new RowGateway(Optional.of(control));
    var frozen=new RowPeriodicPreflight.Frozen(bare,input.facts(),input.profile(),false);
    assertThrows(IllegalArgumentException.class,()->gateway.attestPeriodic(key.tenant(),frozen,()->true));
    verifyNoInteractions(control);
    var uri=URI.create("https://gateway.invalid/api/internal/v1/ingestion/lot-preflights");
    var route=new RowControlGateway.Key(key.tenant(),key.source(),"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT");
    RowControlGateway.validate(route,uri,null,"ouf.ingestion.lot-preflight.write");
    assertThrows(IllegalArgumentException.class,()->RowControlGateway.validate(route,uri,null,RowGateway.CHECK_I));
  }

  @Test void ackThenIngestionThenUdpWithLiveFence() throws Exception {
    var input=material();
    var bare=input.archive().deepCopy();
    var proofs=((ObjectNode)bare.get("evidence")).remove("attestations");
    var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    var profile=new Profile("test-o",input.profile().gatewayCertificateSha256(),"test.fetch",now.plusSeconds(600));
    var facts=RowPeriodicPreflight.facts(bare,profile,0L,now);
    for (var proof:proofs) ((ObjectNode)proof).put("expiresAt",now.plusSeconds(300).toString());
    var frozen=new RowPeriodicPreflight.Frozen(bare,facts,profile,true);
    var control=mock(RowControlGateway.class);
    when(control.check(key.tenant(),key.source(),"INGESTION_RUNTIME","CHECK",bare)).thenReturn((ObjectNode)proofs.get(0));
    when(control.check(key.tenant(),key.source(),"UDP","CHECK",bare)).thenReturn((ObjectNode)proofs.get(1));
    var gateway=new RowGateway(Optional.of(control));
    var live=new java.util.concurrent.atomic.AtomicBoolean(true);
    assertThrows(IllegalArgumentException.class,()->gateway.attestPeriodic(key.tenant(),frozen,()->live.getAndSet(false)));
    verify(control,never()).check(anyString(),anyString(),eq("UDP"),anyString(),any());
    clearInvocations(control);
    assertEquals(proofs,gateway.attestPeriodic(key.tenant(),frozen,()->true));
    var order=inOrder(control);
    order.verify(control).check(key.tenant(),key.source(),"INGESTION_RUNTIME","CHECK",bare);
    order.verify(control).check(key.tenant(),key.source(),"UDP","CHECK",bare);
    ((ObjectNode)proofs.get(1)).put("attestationRef","ACK");
    assertThrows(IllegalArgumentException.class,()->gateway.attestPeriodic(key.tenant(),frozen,()->true));
  }

  private Input material() throws Exception {
    var fixture=new RowPeriodicGrantTest();
    fixture.fixture();
    return fixture.input();
  }

  @Test void vetoDuringSecondReadLeavesNoCommand() throws Exception {
    var fixture=material();
    var basis=new Basis(1,fixture.facts(),fixture.profile(),fixture.slot(),fixture.request(),fixture.listChanges());
    var gateway=mock(RowControlGateway.class);
    var slots=mock(Slots.class);
    var local=mock(RowPeriodicEvidence.class);
    var tx=mock(TransactionTemplate.class);
    doAnswer(call->call.<TransactionCallback<?>>getArgument(0).doInTransaction(null)).when(tx).execute(any());
    when(slots.reserved(eq(key),any())).thenReturn(basis);
    var audit=uuid(text(fixture.history().authorization().getLast().wire(),"eventId"));
    var snapshot=new RowPeriodicEvidence.Local(fixture.archive(),fixture.history(),audit,UUID.randomUUID(),null);
    when(local.load(key,basis)).thenReturn(snapshot,snapshot).thenThrow(new SecurityException());
    when(gateway.periodicBinding(anyString(),anyString(),anyString())).thenAnswer(c->c.getArgument(2));
    when(gateway.periodicRead(anyString(),anyString(),anyString(),eq("INSTALLED"),any()))
        .thenReturn((ObjectNode)fixture.onboardingJob());
    when(gateway.periodicRead(anyString(),anyString(),anyString(),eq("HEAD"),any()))
        .thenReturn((ObjectNode)fixture.request().get("base"));
    var owners=new RowPeriodicOwners(local,gateway,tx,Optional.of(slots),I,U,"test-semantic",true,Clock.fixed(NOW,ZoneOffset.UTC));
    var actor=new PrincipalContext("service",key.tenant(),PrincipalContext.ActorType.SERVICE,I,"test","issuer","audience",
        Set.of("ouf.onboarding.lot-grant.request"));
    assertThrows(SecurityException.class,()->owners.issue(actor,key.source(),fixture.request()));
    verify(gateway,times(4)).periodicRead(anyString(),anyString(),anyString(),anyString(),any());
    verify(slots,never()).publish(any(),anyLong(),any());
    verify(local,never()).retain(any(),anyBoolean());
  }

  @Test void databaseRestartRaceLostRepliesAndSuccessor() throws Exception {
    var url=System.getenv("OUF_ONB_DB_URL");
    var user=System.getenv("OUF_ONB_DB_USER");
    var password=System.getenv("OUF_ONB_DB_PASSWORD");
    Assumptions.assumeTrue(url!=null && user!=null && password!=null,"isolated PostgreSQL fixture required");
    var name="ouf_projection_"+UUID.randomUUID().toString().replace("-","");
    var base=URI.create(url.substring(5));
    var isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
    try (var conn=DriverManager.getConnection(url,user,password);var sql=conn.createStatement()) {
      sql.execute("create database "+name);
      try {
        Flyway.configure().dataSource(isolated,user,password).schemas("ouf_onboarding")
            .defaultSchema("ouf_onboarding").target("64").load().migrate();
        var ds=new DriverManagerDataSource(isolated,user,password);
        var db=JdbcClient.create(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var profile=UUID.randomUUID();
        tx.executeWithoutResult(status->seed(db,profile));
        Flyway.configure().dataSource(isolated,user,password).schemas("ouf_onboarding")
            .defaultSchema("ouf_onboarding").load().migrate();
        var journal=lostPreflight(db,profile);
        var pub=uuid(text(first,"publicationId"));
        var frozen=journal.read(key.tenant(),key.source(),pub);
        var store=new RowPeriodicProjection(db,journal);
        var conversation=new SourceApiConversation(db,tx,JSON,null,null,null,null,null,null,null,null,true,"");
        var api=new SourceApiCadence(conversation,null,null,null,null,null,1,true);
        var practice=db.sql("select * from ouf_onboarding.api_conversation").query().singleRow();
        var openFields=SourceApiConversation.details(practice);
        openFields.put("sourceId",key.source());
        var selection=Map.<String,Object>of("collection","unit");
        var human=new PrincipalContext("tester",key.tenant(),PrincipalContext.ActorType.HUMAN,null,"test",
            "issuer","audience",Set.of(SourceApiConversation.READ));
        var open=api.observe(human,practice,selection,openFields).orElseThrow();
        assertEquals("TIME_ZERO_RUNNING",open.get("state"));
        assertFalse(open.containsKey("runId"));
        assertFalse(JSON.<JsonNode>valueToTree(open).at("/next/arguments").has("runId"));
        var request=bound(first,frozen);
        var replacement=request.deepCopy();
        ((ObjectNode)replacement.get("lot")).put("lotId",UUID.randomUUID().toString());
        replacement.put("commandHash",hash(command(replacement.get("lot"))));
        var start=new CountDownLatch(1);
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
          Callable<Basis> reserve=()->{
            start.await();
            return tx.execute(status->store.reserved(key,request));
          };
          var a=pool.submit(reserve);
          var b=pool.submit(reserve);
          start.countDown();
          assertEquals(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
        }
        assertThrows(DomainFailure.class,()->tx.execute(status->store.reserved(key,replacement)));
        assertTrue(store.current(key).isEmpty());
        var pair=pair(request,frozen);
        assertThrows(DomainFailure.class,()->tx.execute(status->store.publish(key,1,pair)));
        assertTrue(store.current(key).isEmpty());
        publish(db,tx,store,pair);
        var restarted=new RowPeriodicProjection(db,journal);
        assertEquals(canonical(pair.get("grant")),canonical(restarted.current(key).orElseThrow()));
        boolean replay=tx.execute(status->restarted.publish(key,1,pair));
        assertTrue(replay);
        assertThrows(DomainFailure.class,()->tx.execute(status->store.reserved(key,bound(second,frozen))));
        var event=JSON.createObjectNode().put("status","COMPLETE");
        event.set("lot",request.get("lot"));
        var outcome=hash(event);
        event.put("outcomeHash",outcome);
        db.sql("""
            insert into ouf_onboarding.row_lot_outcome(lot_key,bundle_ref,lot_id,outcome_hash,receipt_id,artifact)
            values(:key,:ref,:id,:hash,gen_random_uuid(),:body)
            """).param("key",LotOutcome.key(request.get("lot"))).param("ref",text(request.at("/lot/scope"),"bundleRef"))
            .param("id",uuid(text(request.get("lot"),"lotId"))).param("hash",outcome).param("body",canonical(event)).update();
        assertEquals(cadence.run().toString(),api.observe(human,practice,selection,openFields).orElseThrow().get("runId"));
        var receipt=new SourceApiCadence.RunReceipt(pub,text(request.at("/lot/scope"),"bundleRef"),
            cadence.receipt(),cadence.run(),cadence.position(),true,true);
        var reply=api.observeRun(key.tenant(),key.source(),receipt,()->{});
        assertEquals(reply,api.observeRun(key.tenant(),key.source(),receipt,()->{}));
        var next=second.deepCopy();
        var visible=hash(JSON.createArrayNode().add("visible").add(outcome));
        ((ObjectNode)next.get("base")).put("outcomeHash",outcome).put("visibleHash",visible);
        ((ObjectNode)next.get("lot")).put("baseVisibleHash",visible);
        var successor=bound(next,frozen);
        tx.execute(status->restarted.reserved(key,successor));
        publish(db,tx,restarted,pair(successor,frozen));
        assertThrows(DomainFailure.class,()->tx.execute(status->restarted.reserved(key,request)));
        assertEquals(2,restarted.current(key).orElseThrow().get("snapshotGeneration").intValue());
        assertEquals(reply,api.observeRun(key.tenant(),key.source(),receipt,()->{}));
        var other=new SourceApiCadence.RunReceipt(pub,receipt.publicationRef(),cadence.receipt(),
            uuid(text(next.get("lot"),"ingestionRunId")),cadence.position(),true,true);
        assertThrows(DomainFailure.class,()->api.observeRun(key.tenant(),key.source(),other,()->{}));
      } finally { sql.execute("drop database "+name+" with (force)"); }
    }
  }

  private RowPeriodicPreflight lostPreflight(JdbcClient db,UUID profileId) throws Exception {
    var input=material();
    var bare=input.archive().deepCopy();
    var evidence=(ObjectNode)bare.get("evidence");
    evidence.remove("attestations");
    var mapping=(ObjectNode)bare.get("mapping");
    for (var pointer:List.of("/mapping/source/unitProfileRef","/evidence/model/source/unitProfileRef"))
      ((ObjectNode)bare.at(pointer)).put("profileId",profileId.toString());
    mapping.remove("bundleHash");
    var digest=hash(mapping);
    mapping.put("bundleHash",digest);
    evidence.put("bundleHash",digest);
    ((ObjectNode)bare.get("publication")).putObject("syncProfile").put("pollInterval","PT1M");
    var control=mock(RowControlGateway.class);
    var profile=new Profile("test-o",input.profile().gatewayCertificateSha256(),"test.fetch",Instant.now().plusSeconds(3600));
    when(control.preflightRoute(key.tenant(),key.source())).thenReturn(new RowControlGateway.PreflightRoute(profile,"fixture"));
    var claim=mock(ManagedOnboardingReviewService.ActivationClaim.class);
    when(claim.source()).thenReturn(key.source());
    var attempts=new ArrayList<String>();
    doAnswer(call->{
      attempts.add(canonical(call.getArgument(2)));
      if (attempts.size()==1) throw SourceApiConversation.unavailable("LOST_REPLY");
      return null;
    }).when(control).deliverPreflight(anyString(),anyString(),any(),any());
    var pub=input.slot().publicationId();
    RowPeriodicPreflight journal=null;
    for (int i=0;i<2;i++) {
      var replica=spy(new RowPeriodicPreflight(db,control,true,true,true,I,U,profile.gatewayCertificateSha256()));
      doReturn(0L).when(replica).active(anyString(),any(),any(),any());
      if (i==0) {
        assertThrows(DomainFailure.class,()->replica.deliver(key.tenant(),pub,bare,claim));
        assertFalse(replica.read(key.tenant(),key.source(),pub).acknowledged());
      } else {
        assertTrue(replica.deliver(key.tenant(),pub,bare,claim).acknowledged());
        assertTrue(replica.deliver(key.tenant(),pub,bare,claim).acknowledged());
      }
      journal=replica;
    }
    assertEquals(2,attempts.size());
    assertEquals(attempts.getFirst(),attempts.getLast());
    return journal;
  }

  private ObjectNode bound(ObjectNode original,RowPeriodicPreflight.Frozen frozen) {
    var request=original.deepCopy();
    ((ObjectNode)request.get("lot")).set("bundleHash",frozen.facts().get("bundleHash"));
    return request.put("commandHash",hash(command(request.get("lot"))));
  }

  // The persistence fixture supplies synthetic V64 records. It does not certify external IAM or U.
  private ObjectNode pair(ObjectNode request,RowPeriodicPreflight.Frozen frozen) {
    var grant=((ObjectNode)vectors.at("/first/grant")).deepCopy();
    grant.setAll(frozen.facts());
    grant.setAll(request);
    var pair=JSON.createObjectNode();
    pair.set("grant",grant);
    pair.set("command",command(request.get("lot")));
    return pair;
  }

  private void publish(JdbcClient db,TransactionTemplate tx,RowPeriodicProjection store,ObjectNode pair) {
    tx.executeWithoutResult(status->{
      var grant=pair.required("grant");
      db.sql("""
          insert into ouf_onboarding.row_periodic_owner_proof(grant_hash,producer,request_hash,binding_hash,control_id,
            control_version,proof,proof_hash,base_proof)
          select :digest,e.producer,s.request_hash,e.producer,e.event_id,e.authority_version,'{}','fixture','{}'
          from ouf_onboarding.row_control_event e cross join ouf_onboarding.row_periodic_slot s where s.generation=:n
          """).param("digest",hash(grant)).param("n",grant.get("snapshotGeneration").longValue()).update();
      assertTrue(store.publish(key,grant.get("snapshotGeneration").longValue(),pair));
    });
  }

  private void seed(JdbcClient db,UUID profile) {
    var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var registry=new it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry(db,mapper,
        new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(mapper));
    registry.publishAndActivate(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
        "test",1,NOW,List.of(),List.of()),"test");
    var scope=first.at("/lot/scope");
    var params=Map.of("s",key.source(),"t",key.tenant(),"v",UUID.randomUUID(),"p",UUID.randomUUID(),"profile",profile,
        "pub",uuid(text(first,"publicationId")),"r",cadence.receipt(),"ref",text(scope,"bundleRef"),
        "type",text(scope,"typeCode"),"hash",hash(scope));
    db.sql("""
        insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
        values(:s,'test','EXTERNAL_API','PULL','test')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
        values(:v,:s,1,'ACTIVE',:hash,clock_timestamp())
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,profile_version,
          prepared_by,schema_version,fields_sha256,source_schema,unit_profile,schema_hash,extraction,readiness,status)
        values(:profile,:t,'gateway://sources/test','unit',:s,1,'tester','1',repeat('a',64),'{}','{}',:hash,'{}','{}','READY')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        values(:p,:t,'tester','gateway://sources/test','fixture','BINDING_AVAILABLE',gen_random_uuid(),clock_timestamp())
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
          prepare_key,already_bound,profile_id) values(:p,0,'unit',:s,'{}',gen_random_uuid(),false,:profile)
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_cadence(practice_id,collection,source_id,version_id,publication_id,
          publication_ref,publication_time,canonical_type,configuration_hash,lock_version,poll_seconds,pages_per_poll,
          expires_at,decision,receipt_id,decided_at,decided_by)
        values(:p,'unit',:s,:v,:pub,:ref,'2026-01-15T08:50:00Z',:type,:hash,1,60,1,clock_timestamp()+interval '1 hour',
          'CONFIRMED',:r,'2026-01-15T08:51:00Z','tester')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
          bundle,checksum,active,effective_from)
        values(:pub,:s,:v,1,'{"bindingRef":"gateway://sources/test"}',:hash,true,'2026-01-15T08:52:00Z')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
          bundle_hash,receipt_ref,artifact,approved_model,manifest)
        values(:ref,:pub,:t,:s,gen_random_uuid(),:hash,'test','{}','{}','{}')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
          stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at)
        values(gen_random_uuid(),:t,:s,:ref,'AUTHORIZATION','MAPPING_READ','test-a',1,:v,11,'read',true,now()),
              (gen_random_uuid(),:t,:s,:ref,'ONBOARDING','PUBLISH','test-o',1,:v,7,'publish',true,now())
        """).params(params).update();
  }
}
