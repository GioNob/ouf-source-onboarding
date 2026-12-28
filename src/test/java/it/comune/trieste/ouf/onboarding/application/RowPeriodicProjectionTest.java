package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.math.BigDecimal;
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
  private ObjectNode vectors,second;
  ObjectNode first;
  private RowPeriodicSlot.Cadence cadence;
  Key key;
  Input compiled;
  private String collection;
  // The fixture of RowPeriodicRecheckTest gives each reader its own permission and a policy that contains it.
  java.util.function.UnaryOperator<String> grants=reader->"test";
  it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle policy=
      new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle("test",1,NOW,List.of(),List.of());

  @BeforeEach void fixture() throws Exception {
    try (var in=getClass().getResourceAsStream("/row-periodic-c8.json")) {
      vectors=parse(Objects.requireNonNull(in).readAllBytes());
    }
    first=(ObjectNode)vectors.at("/first/request");
    second=(ObjectNode)vectors.at("/second/request");
    compiled=material();
    collection=text(compiled.archive().at("/publication/extractionProfile/selection"),"collection");
    var scope=compiled.facts().get("scope");
    key=new Key(text(scope,"tenant"),text(scope,"sourceId"),hash(scope).substring(7));
    cadence=new RowPeriodicSlot.Cadence(uuid(text(first,"receiptId")),60,NOW.minusSeconds(600),NOW,
        uuid(text(first.get("lot"),"ingestionRunId")),"api-position:"+text(first,"scopeId")+"/2");
  }

  @Test void threeDaysOfRequestsKeepTheHistoryAndTheInstalledIdentity() throws Exception {
    try (var in=getClass().getResourceAsStream("/row-periodic-continuity.json")) {
      var days=parse(Objects.requireNonNull(in).readAllBytes());
      var previous=vectors.at("/first/grant");
      for (String name:List.of("second","third")) {
        var day=days.required(name);
        var pair=day.required("pair");
        var grant=pair.required("grant");
        var p=day.required("P");
        var request=day.required("request");
        assertEquals(hash(p),text(day.get("ack"),"preflightHash"));
        assertEquals(hash(request),text(days.get("pins"),name+".request"));
        assertEquals(hash(pair),text(days.get("pins"),name+".pair"));
        assertEquals(completeHash(grant),text(days.get("pins"),name+".grant"));
        assertEquals(hash(pair.get("command")),text(request,"commandHash"));
        assertEquals(command(request.get("lot")),pair.required("command"));
        assertEquals(previous.get("publicationId"),grant.get("publicationId"));
        assertEquals(previous.get("attestationRefs"),grant.get("attestationRefs"));
        verifyJob(days.required("installedReply"),p,grant.at("/attestationRefs/UDP"));
        var at=instant(request,"dueAt");
        validateRequest(request,at);
        assertTrue(at.isAfter(instant(previous,"expiresAt")));
        assertEquals(hash(day.required("renewals")),text(days.get("pins"),name+".renewals"));
        assertEquals(2,day.required("renewals").size());
        for(var producer:RowPeriodicControl.Producer.values()) {
          var history=grant.get("events").get(producer.name());
          var earlier=previous.get("events").get(producer.name());
          assertEquals(earlier.size()+1,history.size());
          for(int i=0;i<earlier.size();i++) assertEquals(earlier.get(i),history.get(i));
          var delivery=day.required("renewals").required(producer.ordinal());
          var wire=delivery.required("body");
          var last=history.required(history.size()-1);
          assertEquals(producer.name(),text(wire,"producer"));
          for (String field:List.of("eventId","sequence","tenant","sourceId","effectiveAt"))
            assertEquals(last.required(field),wire.required(field));
          assertEquals(last.required("version"),wire.required("authorityVersion"));
          assertEquals(hash(wire),text(delivery.required("lookup"),"bodyHash"));
          for (String ack:List.of("receipt","recovered"))
            RowDelivery.verifyAck((ObjectNode)delivery.required(ack),uuid(text(wire,"eventId")),hash(wire));
          RowPeriodicControl.verifyYes(grant,producer,day.required(producer==RowPeriodicControl.Producer.ONBOARDING?"O":"A"),at);
        }
        previous=grant;
      }
    }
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
    var input=compiled;
    var bare=input.archive().deepCopy();
    ((ObjectNode)bare.get("evidence")).remove("attestations");
    for (boolean o:List.of(false,true)) for (boolean a:List.of(false,true)) {
      var journal=new RowPeriodicPreflight(null,control,o,a,true,o&&a?"":input.profile().gatewayCertificateSha256());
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
    var input=compiled;
    var bare=input.archive().deepCopy();
    var proofs=((ObjectNode)bare.get("evidence")).remove("attestations");
    var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    var profile=new Profile("test-o",input.profile().gatewayCertificateSha256(),"test.fetch",now.plusSeconds(600));
    var facts=RowPeriodicPreflight.facts(bare,profile,0L,now);
    for (var proof:proofs) ((ObjectNode)proof).put("expiresAt",now.plusSeconds(300).toString());
    var frozen=new RowPeriodicPreflight.Frozen(bare,facts,profile,true);
    var control=mock(RowControlGateway.class);
    when(control.check(eq(key.tenant()),eq(key.source()),eq("INGESTION_RUNTIME"),eq("CHECK"),eq(bare),any()))
        .thenReturn((ObjectNode)proofs.get(0));
    when(control.check(eq(key.tenant()),eq(key.source()),eq("UDP"),eq("CHECK"),eq(bare),any()))
        .thenReturn((ObjectNode)proofs.get(1));
    var gateway=new RowGateway(Optional.of(control));
    var live=new java.util.concurrent.atomic.AtomicBoolean(true);
    assertThrows(IllegalArgumentException.class,()->gateway.attestPeriodic(key.tenant(),frozen,()->live.getAndSet(false)));
    verify(control,never()).check(anyString(),anyString(),eq("UDP"),anyString(),any(),any());
    clearInvocations(control);
    java.util.function.BooleanSupplier valid=()->true;
    assertEquals(proofs,gateway.attestPeriodic(key.tenant(),frozen,valid));
    var order=inOrder(control);
    order.verify(control).check(key.tenant(),key.source(),"INGESTION_RUNTIME","CHECK",bare,valid);
    order.verify(control).check(key.tenant(),key.source(),"UDP","CHECK",bare,valid);
    ((ObjectNode)proofs.get(1)).put("attestationRef","ACK");
    assertThrows(IllegalArgumentException.class,()->gateway.attestPeriodic(key.tenant(),frozen,()->true));
  }

  @Test void candidateContextBindsPreflightWithoutLegacyOwner(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
      throws Exception {
    var ssl=mock(org.springframework.boot.ssl.SslBundles.class);
    var profile=JSON.createObjectNode();
    var routes=profile.putArray("routes");
    var pin=text(vectors.get("P"),"gatewayCertificateSha256");
    for (String recipient:List.of("UDP","INGESTION_RUNTIME")) {
      boolean udp=recipient.equals("UDP");
      String target=udp?"udp":"ingestion";
      for (String op:List.of("PREFLIGHT","CHECK","INSTALL","PUBLISH","MAPPING_READ","WITHDRAW","HEAD","INSTALLED")) {
        boolean read=Set.of("HEAD","INSTALLED").contains(op);
        if (udp && op.equals("PREFLIGHT") || !udp && (read || op.equals("INSTALL"))) continue;
        for (String producer:read?List.of("ONBOARDING","AUTHORIZATION"):
            List.of(op.equals("MAPPING_READ")?"AUTHORIZATION":"ONBOARDING")) {
          String name=producer+"-"+target+"-"+op;
          String actor=producer.toLowerCase(Locale.ROOT);
          String kind=op.equals("WITHDRAW")?"withdrawals":"decisions";
          String path=switch(op) {
            case "PREFLIGHT" -> "lot-preflights";
            case "CHECK" -> "mapping-compatibility";
            case "INSTALL" -> "lot-control/ONBOARDING/install";
            case "HEAD" -> "lot-head/"+producer;
            case "INSTALLED" -> "mapping-compatibility/installed/"+producer;
            default -> "row-model/"+actor+"/"+kind;
          };
          String scope=switch(op) {
            case "PREFLIGHT" -> "ouf.ingestion.lot-preflight.write";
            case "CHECK" -> udp?RowGateway.CHECK_U:RowGateway.CHECK_I;
            case "INSTALL" -> "ouf.udp.lot.onboarding.install";
            case "HEAD","INSTALLED" -> "ouf.udp.lot."+actor+"."+op.toLowerCase(Locale.ROOT)+".read";
            default -> "ouf."+target+"."+actor+"."+kind+".write";
          };
          String url="https://gateway.invalid/api/internal/v1/"+target+"/"+path;
          var route=routes.addObject().put("tenant",key.tenant()).put("sourceId",key.source()).put("producer",producer)
              .put("recipient",recipient).put("operation",op).put("url",url).put("scope",scope).put("clientId",name)
              .put("sslBundle",name).put("tokenFile",java.nio.file.Files.createFile(dir.resolve(name)).toString());
          if (Set.of("PREFLIGHT","CHECK").contains(op)) route.put("exchangeUrl",url.replace("gateway.","exchange."));
          if (op.equals("PREFLIGHT")) route.put("fetchScope","test.fetch").put("gatewayCertificateSha256",pin)
              .put("policyUntil",Instant.now().plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
          else if (!read && !op.equals("CHECK")) route.put("lookupUrl",url+"/lookup");
          var tls=mock(org.springframework.boot.ssl.SslBundle.class,RETURNS_DEEP_STUBS);
          when(ssl.getBundle(name)).thenReturn(tls);
          var store=tls.getStores().getKeyStore();
          when(store.aliases()).thenReturn(Collections.enumeration(List.of(name)));
          when(store.isKeyEntry(name)).thenReturn(true);
          var certificate=mock(java.security.cert.X509Certificate.class,RETURNS_DEEP_STUBS);
          when(certificate.getSubjectAlternativeNames()).thenReturn(null);
          when(certificate.getExtendedKeyUsage()).thenReturn(null);
          when(certificate.getPublicKey().getEncoded()).thenReturn(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
          when(certificate.getEncoded()).thenReturn(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
          when(store.getCertificateChain(name)).thenReturn(new java.security.cert.Certificate[]{certificate});
          when(tls.getManagers().getTrustManagers()).thenReturn(new javax.net.ssl.TrustManager[]{mock(javax.net.ssl.X509TrustManager.class)});
          when(tls.createSslContext()).thenReturn(javax.net.ssl.SSLContext.getDefault());
        }
      }
    }
    var publicKey=java.security.KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();
    var pem=java.nio.file.Files.write(dir.resolve("issuer"),Base64.getEncoder().encode(publicKey.getEncoded()));
    var file=java.nio.file.Files.writeString(dir.resolve("routes"),canonical(profile));
    try (var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
      org.springframework.test.context.support.TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
          "ouf.onboarding.row-control.enabled=true","ouf.onboarding.row-control.periodic-enabled=true",
          "ouf.authorization.row-control.periodic-enabled=true","ouf.onboarding.source-api.time-zero-publication-enabled=true",
          "ouf.onboarding.row-control.issuer=test","ouf.onboarding.row-control.audience=test",
          "ouf.onboarding.row-control.issuer-public-key="+pem.toString().replace('\\','/'),
          "ouf.onboarding.row-control.routes-file="+file.toString().replace('\\','/'),
          "ouf.onboarding.row-model.ingestion-client="+I,"ouf.onboarding.row-model.udp-client="+U,
          "ouf.onboarding.row-control.periodic-gateway-sha256="+pin);
      context.registerBean(JdbcClient.class,()->mock(JdbcClient.class));
      context.registerBean(SourceApiRecovery.class,()->mock(SourceApiRecovery.class));
      context.registerBean(org.springframework.boot.ssl.SslBundles.class,()->ssl);
      context.register(RowControlGateway.class,RowPeriodicPreflight.class);
      context.refresh();
      var control=context.getBean(RowControlGateway.class);
      var installed=(org.springframework.beans.factory.ObjectProvider<?>)
          org.springframework.test.util.ReflectionTestUtils.getField(control,"periodic");
      assertSame(context.getBean(RowPeriodicPreflight.class),installed.getObject());
      assertEquals(pin,control.preflightRoute(key.tenant(),key.source()).profile().gatewayCertificateSha256());
      assertThrows(SecurityException.class,()->control.preflightRoute(key.tenant(),"unknown"));
      assertFalse(control.authorized(JSON.createObjectNode().put("disposition","APPLIED")));
      // A rotated issuer key is used without a restart. An unreadable one never falls back to the old key.
      java.util.function.Supplier<Object> decoder=()->org.springframework.test.util.ReflectionTestUtils.invokeMethod(control,"decoder");
      var before=decoder.get();
      assertSame(before,decoder.get());
      var rotated=java.security.KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();
      java.nio.file.Files.write(pem,Base64.getEncoder().encode(rotated.getEncoded()));
      assertNotSame(before,decoder.get());
      java.nio.file.Files.writeString(pem,"incomplete");
      assertThrows(IllegalStateException.class,decoder::get);
    }
  }

  private Input material() throws Exception {
    var fixture=new RowPeriodicGrantTest();
    fixture.fixture();
    return fixture.input();
  }

  private Basis basis(Input fixture) {
    return new Basis(1,fixture.facts(),fixture.profile(),fixture.slot(),fixture.request(),fixture.listChanges());
  }

  private void useRecovery(RowControlGateway gateway,SourceApiRecovery recovery) {
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"recovery",recovery);
    doCallRealMethod().when(gateway).periodicRead(anyString(),anyString(),anyString(),anyString(),any(),any(),any());
  }

  private RowPeriodicOwners owners(Input fixture,RowControlGateway gateway,Slots slots,RowPeriodicEvidence local) {
    var tx=mock(TransactionTemplate.class);
    doAnswer(call->call.<TransactionCallback<?>>getArgument(0).doInTransaction(null)).when(tx).execute(any());
    doCallRealMethod().when(tx).executeWithoutResult(any());
    var recovery=mock(SourceApiRecovery.class);
    doAnswer(call->call.<java.util.function.Supplier<?>>getArgument(3).get()).when(recovery)
        .fetch(anyString(),anyString(),anyString(),any());
    useRecovery(gateway,recovery);
    when(slots.reserved(eq(key),any())).thenReturn(basis(fixture));
    when(gateway.periodicBinding(anyString(),anyString(),anyString())).thenAnswer(c->c.getArgument(2));
    when(gateway.periodicExchange(anyString(),anyString(),anyString(),eq("INSTALLED"),any()))
        .thenReturn((ObjectNode)fixture.onboardingJob());
    return new RowPeriodicOwners(local,gateway,tx,Optional.of(slots),"test-semantic",true,Clock.fixed(NOW,ZoneOffset.UTC),
        "iam","test.revoke",hash(fixture.facts()));
  }

  private RowPeriodicEvidence.Local snapshot(Input fixture) {
    var audit=uuid(text(fixture.history().authorization().getLast().wire(),"eventId"));
    return new RowPeriodicEvidence.Local(fixture.archive(),fixture.history(),
        new AuthorizationPolicyRegistry.ReaderAudit(audit,"service",MappingReader.INGESTION_RUNTIME,"test",1),
        new AuthorizationPolicyRegistry.ReaderAudit(UUID.randomUUID(),"service",MappingReader.UDP,"test",1),
        new AuthorizationPolicyRegistry.ActiveBundle("test",1,NOW));
  }

  @Test void vetoDuringSecondReadLeavesNoCommand() throws Exception {
    var fixture=compiled;
    var gateway=mock(RowControlGateway.class);
    var slots=mock(Slots.class);
    var local=mock(RowPeriodicEvidence.class);
    var owners=owners(fixture,gateway,slots,local);
    var snapshot=snapshot(fixture);
    when(local.load(key,basis(fixture))).thenReturn(snapshot,snapshot).thenThrow(new SecurityException());
    when(gateway.periodicExchange(anyString(),anyString(),anyString(),eq("HEAD"),any()))
        .thenReturn((ObjectNode)fixture.request().get("base"));
    var actor=serviceActor("ouf.onboarding.lot-grant.request");
    assertThrows(SecurityException.class,()->owners.issue(actor,key.source(),fixture.request()));
    verify(gateway,times(4)).periodicExchange(anyString(),anyString(),anyString(),anyString(),any());
    verify(slots,never()).publish(any(),anyLong(),any());
    verify(local,never()).retain(any(),anyBoolean());
  }

  @Test void unrelatedHeadCannotReleaseReservation() throws Exception {
    var fixture=compiled;
    var gateway=mock(RowControlGateway.class);
    var slots=mock(Slots.class);
    var local=mock(RowPeriodicEvidence.class);
    var owners=owners(fixture,gateway,slots,local);
    when(local.load(key,basis(fixture))).thenReturn(snapshot(fixture));
    var base=(ObjectNode)fixture.request().get("base");
    var unrelated=base.deepCopy().put("partitionKey",text(base,"partitionKey")+"-other");
    var query=JSON.createObjectNode().put("partitionKey",text(base,"partitionKey"));
    query.set("scope",base.get("scope"));
    var actor=serviceActor("ouf.onboarding.lot-grant.request");
    when(gateway.periodicExchange(key.tenant(),key.source(),"ONBOARDING","HEAD",query)).thenReturn(unrelated,base);
    when(gateway.periodicExchange(key.tenant(),key.source(),"AUTHORIZATION","HEAD",query)).thenReturn(unrelated);
    assertThrows(SecurityException.class,()->owners.issue(actor,key.source(),fixture.request()));
    verify(gateway,never()).periodicExchange(key.tenant(),key.source(),"AUTHORIZATION","HEAD",query);
    assertThrows(SecurityException.class,()->owners.issue(actor,key.source(),fixture.request()));
    verify(gateway,times(2)).periodicExchange(key.tenant(),key.source(),"ONBOARDING","HEAD",query);
    verify(gateway).periodicExchange(key.tenant(),key.source(),"AUTHORIZATION","HEAD",query);
    verify(slots,never()).reject(any(),any(),anyString());
    verify(slots,never()).publish(any(),anyLong(),any());
    verify(local,never()).retain(any(),anyBoolean());
  }

  @Test void quotaReplayComparesLoadByValueAndPreservesOtherFields() {
    var original=Map.<String,Object>of("quota",Map.of("estimatedLoad",1E+1,"limit",1),"commandKey","key");
    var replay=Map.<String,Object>of("quota",Map.of("estimatedLoad",10,"limit",1),"commandKey","key");
    assertEquals(normalizedQuota(original),normalizedQuota(replay));
    assertNotEquals(normalizedQuota(original),normalizedQuota(
        Map.of("quota",Map.of("estimatedLoad",11,"limit",1),"commandKey","key")));
    assertNotEquals(normalizedQuota(original),normalizedQuota(
        Map.of("quota",Map.of("estimatedLoad",10,"limit",1.0),"commandKey","key")));
    assertNotEquals(normalizedQuota(original),normalizedQuota(
        Map.of("quota",replay.get("quota"),"commandKey","changed")));
  }

  private static Map<String,Object> normalizedQuota(Map<String,Object> receipt) {
    // jsonb may render an exponent as an integer. Preserve every other field and type.
    var copy=new HashMap<>(receipt);
    var quota=new HashMap<Object,Object>((Map<?,?>)receipt.get("quota"));
    var load=(Number)quota.get("estimatedLoad");
    quota.put("estimatedLoad",new BigDecimal(load.toString()).stripTrailingZeros());
    copy.put("quota",quota);
    return copy;
  }

  @FunctionalInterface
  private interface DatabaseScenario {
    void run(DriverManagerDataSource ds,JdbcClient db,TransactionTemplate tx,Map<String,Object> params) throws Exception;
  }

  private void withDatabase(DatabaseScenario scenario) throws Exception {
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
        var params=tx.execute(status->seed(db));
        scenario.run(ds,db,tx,params);
      } finally { sql.execute("drop database "+name+" with (force)"); }
    }
  }

  @Test void databaseQuotaReopenAndReplay() throws Exception {
    withDatabase((ds,db,tx,params)->{
      Flyway.configure().dataSource(ds).schemas("ouf_onboarding").load().migrate();
      quotaReopen(db,tx,params);
    });
  }

  @Test void expiredPreflightGetsOneNewIssueAndIndependentAck() throws Exception {
    withDatabase((ds,db,tx,params)->{
      confirmCadence(db,params);
      Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target("84").load().migrate();
      var bare=compiled.archive().deepCopy();
      ((ObjectNode)bare.get("evidence")).remove("attestations");
      var gateway=mock(RowControlGateway.class);
      var profile=new Profile("test-o",compiled.profile().gatewayCertificateSha256(),"test.fetch",Instant.now().plusSeconds(3600));
      var route=new RowControlGateway.PreflightRoute(profile,"fixture");
      when(gateway.preflightRoute(key.tenant(),key.source())).thenReturn(route);
      var journal=new RowPeriodicPreflight(db,gateway,true,true,true,profile.gatewayCertificateSha256());
      var claim=mock(ManagedOnboardingReviewService.ActivationClaim.class);
      when(claim.source()).thenReturn(key.source());
      when(claim.version()).thenReturn((UUID)params.get("v"));
      when(claim.hash()).thenReturn((String)params.get("hash"));
      when(claim.challenge()).thenReturn((UUID)params.get("challenge"));
      var pub=compiled.slot().publicationId();
      String binding=org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal,"binding",route);
      var old=RowPeriodicPreflight.facts(bare,profile,0,Instant.now().minusSeconds(172800));
      db.sql("""
          insert into ouf_onboarding.row_periodic_preflight
            (publication_id,tenant_id,source_id,scope_hash,binding_hash,candidate,facts,preflight_hash)
          values(:pub,:t,:s,:scope,:bindingHash,:bare,:old,:digest)
          """).params(params).param("bindingHash",binding).param("scope",hash(old.get("scope")).substring(7))
          .param("bare",canonical(bare)).param("old",canonical(old)).param("digest",hash(old)).update();
      var incident=UUID.randomUUID();
      var recovery=Map.of("tenant",key.tenant(),"id",incident,"oldKey","PREFLIGHT:"+hash(old),
          "newKey","PREFLIGHT:"+hash(bare),"binding","row-periodic:ONBOARDING");
      db.sql("""
          insert into ouf_onboarding.api_fetch_recovery
            (tenant_id,binding_ref,resource_key,deadline,retry_at,incident_id,generation,attempts,last_code)
          values(:tenant,:binding,:oldKey,now()+interval '1 day',now()+interval '48 hours',:id,2,7,'SOURCE_UNAVAILABLE')
          """).params(recovery).update();
      db.sql("""
          insert into ouf_onboarding.api_fetch_incident(incident_id,tenant_id,binding_ref,resource_key,resolved_at)
          values(:id,:tenant,:binding,:oldKey,null),(gen_random_uuid(),:tenant,:binding,:oldKey,now())
          """).params(recovery).update();
      db.sql("""
          insert into ouf_onboarding.api_fetch_session
          values(:id,1,now()-interval '2 days',now()-interval '1 day',128,86400,12,null,null,null,'EXHAUSTED')
          """).params(recovery).update();
      db.sql("insert into ouf_onboarding.row_periodic_ack(preflight_hash) values(:digest)").param("digest",hash(old)).update();
      Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target("104").load().migrate();
      var restarted=new SourceApiRecovery(db,tx,null);
      assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,()->
          restarted.fetch(key.tenant(),"row-periodic:ONBOARDING","PREFLIGHT:"+hash(bare),()->fail("early probe")));
      assertEquals(2,db.sql("""
          select count(*) from ouf_onboarding.api_fetch_incident
          where tenant_id=:tenant and binding_ref=:binding and resource_key=:newKey
          """).params(recovery).query(Integer.class).single());
      assertTrue(db.sql("""
          select exists(select from ouf_onboarding.api_fetch_recovery r
            join ouf_onboarding.api_fetch_session s using(incident_id)
            where incident_id=:id and r.resource_key=:newKey and r.attempts=7 and r.generation=2
              and s.generation=1 and s.attempts=12 and retry_at>now()+interval '47 hours')
          """).params(recovery).query(Boolean.class).single());
      // The assertions above cover the V87 conversion. Exercise today's writer on today's schema.
      Flyway.configure().dataSource(ds).schemas("ouf_onboarding").load().migrate();
      assertThrows(IllegalArgumentException.class,()->journal.read(key.tenant(),key.source(),pub));
      try (var pool=Executors.newFixedThreadPool(2)) {
        Callable<RowPeriodicPreflight.Frozen> renew=()->journal.deliver(key.tenant(),pub,bare,claim);
        var both=pool.invokeAll(List.of(renew,renew));
        var current=both.getFirst().get();
        assertTrue(current.acknowledged());
        assertEquals(current.facts(),both.getLast().get().facts());
        assertNotEquals(old,current.facts());
        assertEquals(canonical(bare),canonical(current.candidate()));
        // Someone approves an unrelated permission, then the service restarts.
        assertEquals(1,db.sql("update ouf_authorization.active_policy_bundle set activated_at=activated_at+interval '1 minute' where singleton_key").update());
        var again=new RowPeriodicPreflight(db,gateway,true,true,true,profile.gatewayCertificateSha256());
        assertEquals(current.facts(),again.read(key.tenant(),key.source(),pub).facts());
        assertEquals(current.facts(),again.deliver(key.tenant(),pub,bare,claim).facts());
        assertEquals(List.of(hash(old),hash(current.facts())),db.sql("""
            select preflight_hash from ouf_onboarding.row_periodic_preflight_issue
            join ouf_onboarding.row_periodic_ack using(preflight_hash) where publication_id=:p order by sequence_no
            """).param("p",pub).query(String.class).list());
      }
      db.sql("update ouf_onboarding.api_conversation_cadence set quota_expires_at=clock_timestamp() where publication_id=:p")
          .param("p",pub).update();
      assertThrows(SecurityException.class,()->journal.deliver(key.tenant(),pub,bare,claim));
    });
  }

  @Test void databaseTwoRevisionsHaveOneHeadUntilCompletion() throws Exception {
    withDatabase((ds,db,tx,params)->{
      confirmCadence(db,params);
      Flyway.configure().dataSource(ds).schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load().migrate();
      var firstId=(UUID)params.get("pub");
      var secondId=UUID.randomUUID();
      var second=new HashMap<>(params);
      second.put("p",UUID.randomUUID());
      second.put("pub",secondId);
      second.put("v",UUID.randomUUID());
      second.put("r",UUID.randomUUID());
      second.put("challenge",UUID.randomUUID());
      second.put("decision",UUID.randomUUID());
      second.put("revision",((Number)params.get("revision")).longValue()+1);
      db.sql("""
          insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
          values(:v,:s,2,'APPROVED',:hash,clock_timestamp())
          """).params(second).update();
      db.sql("""
          insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
            credential_state,credential_challenge,credential_expires_at)
          select :p,tenant_id,subject_id,binding_ref,custody_slot,credential_state,gen_random_uuid(),credential_expires_at
          from ouf_onboarding.api_conversation
          """).params(second).update();
      db.sql("""
          insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
            prepare_key,already_bound,profile_id) values(:p,0,:collection,:s,'{}',gen_random_uuid(),true,:profile)
          """).params(second).update();
      db.sql("""
          insert into ouf_onboarding.api_conversation_cadence(practice_id,collection,source_id,version_id,publication_id,
            publication_ref,publication_time,canonical_type,configuration_hash,lock_version,poll_seconds,pages_per_poll,
            expires_at,decision,receipt_id,decided_at,decided_by)
          select :p,collection,source_id,:v,:pub,'second',publication_time,canonical_type,configuration_hash,lock_version,
            poll_seconds,pages_per_poll,expires_at,decision,:r,decided_at,decided_by
          from ouf_onboarding.api_conversation_cadence
          """).params(second).update();
      for(var item:List.of(params,second)) {
        db.sql("""
            insert into ouf_onboarding.row_periodic_preflight(publication_id,tenant_id,source_id,scope_hash,binding_hash,candidate)
            values(:pub,:t,:s,cast(:pub as text),'binding','{}')
            """).params(item).update();
        db.sql("""
            insert into ouf_onboarding.row_install_intent(publication_id,tenant_id,source_id,revision,lock_version)
            values(:pub,:t,:s,:revision,1)
            """).params(item).update();
      }
      String head="select publication_id from ouf_onboarding.row_install_pending where is_head";
      assertEquals(firstId,db.sql(head).query(UUID.class).single());
      db.sql("update ouf_onboarding.row_install_intent set installed_at=now() where publication_id=:p")
          .param("p",firstId).update();
      assertEquals(secondId,db.sql(head).query(UUID.class).single());
    });
  }

  private UUID stage(JdbcClient db,Map<String,Object> base,int number,boolean expired,Instant until) {
    var p=new HashMap<>(base);
    p.put("ordinal",number);
    p.put("command","approval-"+number);
    p.put("expired",expired);
    p.put("revision",number);
    if (number>1) {
      for (String id:List.of("p","pub","v","challenge","decision","r","analysis","event")) p.put(id,UUID.randomUUID());
      p.put("ref","revision-"+number);
      db.sql("""
          insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
          values(:v,:s,:ordinal,'APPROVED',:hash,now())
          """).params(p).update();
      db.sql("""
          insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
            credential_state,credential_challenge,credential_expires_at)
          values(:p,:t,'tester',:binding,'fixture','BINDING_AVAILABLE',gen_random_uuid(),now())
          """).params(p).update();
      db.sql("""
          insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
            prepare_key,already_bound,profile_id) values(:p,0,:collection,:s,'{}',gen_random_uuid(),true,:profile)
          """).params(p).update();
    }
    confirmCadence(db,p);
    var candidate=compiled.archive().deepCopy();
    ((ObjectNode)candidate.get("evidence")).remove("attestations");
    var mapping=(ObjectNode)candidate.get("mapping");
    mapping.put("onboardingVersionId",p.get("v").toString()).put("configRevision",number);
    ((ObjectNode)mapping.get("scope")).put("bundleRef",p.get("ref").toString()).put("bundleVersion",String.valueOf(number));
    mapping.remove("bundleHash");
    mapping.put("bundleHash",hash(mapping));
    ((ObjectNode)candidate.get("publication")).put("bundleVersion",String.valueOf(number))
        .put("createdFromOnboardingVersion",p.get("v").toString());
    var facts=compiled.facts().deepCopy().put("expiresAt",until.toString());
    db.sql("""
        insert into ouf_onboarding.row_periodic_preflight(publication_id,tenant_id,source_id,scope_hash,binding_hash,candidate)
        values(:pub,:t,:s,:scope,'binding',:candidate)
        """).params(p).param("scope",hash(mapping.get("scope")).substring(7)).param("candidate",canonical(candidate)).update();
    db.sql("""
        insert into ouf_onboarding.row_periodic_preflight_issue(publication_id,sequence_no,facts,preflight_hash)
        values(:pub,1,:facts,:digest)
        """).params(p).param("facts",canonical(facts)).param("digest",hash(candidate)).update();
    db.sql("""
        insert into ouf_onboarding.row_install_intent(publication_id,tenant_id,source_id,revision,lock_version)
        select :pub,:t,:s,:revision,lock_version from ouf_onboarding.onboarding_version where onboarding_version_id=:v
        """).params(p).update();
    seedAuthorities(db,p,new RowPeriodicPreflight.Frozen(candidate,facts,compiled.profile(),true),
        mock(AuthorizationPolicyRegistry.class,RETURNS_DEEP_STUBS),mock(RowControlGateway.class),true,true);
    return (UUID)p.get("pub");
  }

  private static void together(Runnable step) throws Exception {
    var start=new CyclicBarrier(2);
    try (var pool=Executors.newFixedThreadPool(2)) {
      Callable<Void> work=()->{ start.await(10,TimeUnit.SECONDS); step.run(); return null; };
      var one=pool.submit(work);
      var two=pool.submit(work);
      one.get(60,TimeUnit.SECONDS);
      two.get(60,TimeUnit.SECONDS);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "REFUSED,2","REFUSED,3","REVOKED,2","REVOKED,3","LOST,2","LOST,3","ABSENT,2","ABSENT,3",
      "EXPIRED,2","EXPIRED,3","OUTAGE,2","OUTAGE,3","SUPERSEDED,2","SUPERSEDED,3"})
  void databaseInstallChain(String scenario,int count) throws Exception {
    withDatabase((ds,db,tx,params)->{
      Flyway.configure().dataSource(ds).schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load().migrate();
      // Advance the persisted retry deadlines, never sleep or depend on the JVM wall clock.
      var origin=db.sql("select now()").query(java.sql.Timestamp.class).single().toInstant();
      var until=origin.plusSeconds(3600);
      var old=stage(db,params,1,scenario.equals("EXPIRED"),until);
      var journal=mock(RowPeriodicPreflight.class);
      when(journal.enabled()).thenReturn(true);
      var onboarding=mock(OnboardingService.class);
      doAnswer(call->db.sql("select source_id from ouf_onboarding.source where source_id=:s for update")
          .params(params).query(String.class).single()).when(onboarding).lockPublication(anyString());
      var projections=mock(RuntimeProjectionService.class);
      Runnable tick=()->new RowPeriodicInstall(db,tx,journal,onboarding,projections).complete();
      var trace=new CopyOnWriteArrayList<String>();
      var offline=new java.util.concurrent.atomic.AtomicBoolean(scenario.equals("OUTAGE"));
      boolean lost=scenario.equals("LOST") || scenario.equals("ABSENT");
      var peer=new RowDelivery.Channel() {
        public String fingerprint(ObjectNode body,String recipient) { return hash(body); }
        public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          int revision=body.at("/candidate/mapping/configRevision").asInt();
          trace.add(revision==0?"withdraw-"+recipient:(lookup?"lookup-":"install-")+revision);
          var ack=JSON.createObjectNode().put("eventId",text(body,"eventId")).put("bodyHash",hash(body));
          if (revision==1) {
            if (offline.get()) throw new RowDelivery.Transient(0,503);
            if (scenario.equals("REFUSED")) throw new RowRetry.Definitive("ROW_INSTALL_REFUSED");
            if (lost && !lookup) throw new AssertionError("crash after dispatch");
            if (lookup && !scenario.equals("LOST")) return ack.put("status","ABSENT");
          }
          return ack.put("receiptRef","udp:receipt").put("duplicate",lookup);
        }
      };
      Runnable send=()->new RowDelivery(db,true).step("UDP",peer);
      if (lost) assertEquals("crash after dispatch",assertThrows(AssertionError.class,send::run).getMessage());
      if (scenario.equals("REFUSED") || offline.get()) send.run();
      if (lost || scenario.equals("REVOKED"))
        db.sql("update ouf_onboarding.onboarding_version set state='REVOKED' where onboarding_version_id=:v").params(params).update();
      UUID last=old;
      for(int n=2;n<=count;n++) last=stage(db,params,n,false,until);
      String head="select publication_id from ouf_onboarding.row_install_pending where is_head";
      if (scenario.equals("SUPERSEDED")) assertFalse(new RowDelivery(db,true).step("UDP",peer));
      together(tick);
      if (offline.get()) {
        db.sql("""
            update ouf_onboarding.row_lot_delivery set first_at=:first,attempts=:attempts,due_at=:due where state='PAUSED'
            """).param("first",java.sql.Timestamp.from(origin.minusSeconds(90000))).param("attempts",count==2?1:127)
            .param("due",java.sql.Timestamp.from(origin)).update();
        for(int n=0;n<2;n++) {
          together(send);
          assertEquals(1,db.sql("select count(*) from ouf_onboarding.row_delivery_incident").query(Integer.class).single());
          assertEquals("EXHAUSTED",RowPeriodicInstall.status(db,(UUID)params.get("v")).orElseThrow());
          assertEquals(1,db.sql("""
              update ouf_onboarding.row_lot_delivery set due_at=:due where state='PAUSED' and attempts=:attempts
                and due_at>=:minimum and due_at<=clock_timestamp()+interval '900 seconds'
              """).param("due",java.sql.Timestamp.from(origin)).param("attempts",count==2?2+n:128)
              .param("minimum",java.sql.Timestamp.from(origin.plusSeconds(900))).update());
        }
        offline.set(false);
        together(send);
        together(tick);
        verify(projections).publish(eq(old),anyMap());
      } else {
        String reason=lost?"REVOKED":scenario;
        assertEquals(reason,RowPeriodicInstall.status(db,(UUID)params.get("v")).orElseThrow());
        assertThrows(org.springframework.dao.DataAccessException.class,()->db.sql(
            "update ouf_onboarding.row_install_intent set closed_at=null,closed_reason=null where publication_id=:p")
            .param("p",old).update());
      }
      if (lost) {
        assertTrue(db.sql(head).query(UUID.class).list().isEmpty());
        assertFalse(new RowDelivery(db).step("UDP",peer));
        assertEquals(1,db.sql("update ouf_onboarding.row_lot_delivery set due_at=:due where state='SENDING'")
            .param("due",java.sql.Timestamp.from(origin)).update());
        together(send);
        assertEquals(List.of("install-1","lookup-1"),trace);
      }
      if (lost || scenario.equals("REVOKED")) {
        for(String target:List.of("UDP","INGESTION_RUNTIME")) {
          assertTrue(db.sql(head).query(UUID.class).list().isEmpty());
          assertFalse(db.sql("select ouf_onboarding.row_install_advance(:p,0,1)").param("p",last).query(Boolean.class).single());
          together(()->new RowDelivery(db).step(target,peer));
        }
        assertTrue(trace.contains("withdraw-UDP"));
        assertTrue(db.sql("select ouf_onboarding.row_install_advance(:p,0,1)").param("p",last).query(Boolean.class).single());
      }
      assertEquals(last,db.sql(head).query(UUID.class).single());
      together(send);
      together(tick);
      tick.run();
      assertEquals(last,db.sql("select publication_id from ouf_onboarding.published_configuration where active").query(UUID.class).single());
      verify(projections).publish(eq(last),anyMap());
      assertEquals("install-"+count,trace.getLast());
      assertEquals(1,Collections.frequency(trace,"install-"+count));
      if(count==3) assertFalse(trace.contains("install-2"));
      if(Set.of("SUPERSEDED","REVOKED","EXPIRED").contains(scenario)) assertFalse(trace.contains("install-1"));
    });
  }

  @Test void databaseOnlyVerifiedInstallSwitchesTheScheduleAfterLostReply() throws Exception {
    withDatabase((ds,db,tx,params)->{
      confirmCadence(db,params);
      Flyway.configure().dataSource(ds).schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load().migrate();
      var journal=lostPreflight(db,params);
      var pub=(UUID)params.get("pub");
      var frozen=journal.read(key.tenant(),key.source(),pub);
      db.sql("""
          insert into ouf_onboarding.row_install_intent(publication_id,tenant_id,source_id,revision,lock_version)
          select :pub,:t,:s,:revision,lock_version from ouf_onboarding.onboarding_version where onboarding_version_id=:v
          """).params(params).update();
      seedAuthorities(db,params,frozen,mock(AuthorizationPolicyRegistry.class,RETURNS_DEEP_STUBS),
          mock(RowControlGateway.class),true,true);
      var projections=mock(RuntimeProjectionService.class);
      var service=new RowPeriodicInstall(db,tx,journal,mock(OnboardingService.class),projections);
      service.complete();
      assertFalse(db.sql("select active from ouf_onboarding.published_configuration").query(Boolean.class).single());
      assertEquals("WAITING",RowPeriodicInstall.status(db,(UUID)params.get("v")).orElseThrow());
      var sent=new ArrayList<ObjectNode>();
      var channel=new RowDelivery.Channel() {
        public String fingerprint(ObjectNode event,String recipient) { return hash(event); }
        public ObjectNode exchange(ObjectNode event,String recipient,boolean lookup) {
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          if (!lookup) {
            assertTrue(journal.currentInstall(event));
            sent.add(event);
            throw new RowDelivery.Transient(0,503);
          }
          assertEquals(List.of(event),sent);
          return JSON.createObjectNode().put("eventId",event.get("eventId").asText()).put("duplicate",true)
              .put("bodyHash",hash(event)).put("receiptRef","udp:installed");
        }
      };
      assertTrue(new RowDelivery(db,true).step("UDP",channel));
      assertEquals(1,db.sql("update ouf_onboarding.row_lot_delivery set due_at=now() where state='PAUSED'").update());
      assertTrue(new RowDelivery(db,true).step("UDP",channel));
      assertEquals("ACK",RowPeriodicInstall.status(db,(UUID)params.get("v")).orElseThrow());
      assertEquals(1,sent.size());
      service.complete();
      service.complete();
      verify(projections,times(1)).publish(eq(pub),anyMap());
      assertTrue(db.sql("select active from ouf_onboarding.published_configuration").query(Boolean.class).single());
      assertEquals("ACTIVE",db.sql("select state from ouf_onboarding.onboarding_version").query(String.class).single());
    });
  }

  @Test void databaseRestartRaceLostRepliesAndSuccessor() throws Exception {
    withDatabase((ds,db,tx,params)->{
        var profile=(UUID)params.get("profile");
        confirmCadence(db,params);
        Flyway.configure().dataSource(ds).schemas("ouf_onboarding")
            .defaultSchema("ouf_onboarding").load().migrate();
        var journal=lostPreflight(db,params);
        var pub=uuid(text(first,"publicationId"));
        var frozen=journal.read(key.tenant(),key.source(),pub);
        var control=mock(RowControlGateway.class);
        var registry=mock(AuthorizationPolicyRegistry.class,RETURNS_DEEP_STUBS);
        useRecovery(control,new SourceApiRecovery(db,tx,registry));
        seedAuthorities(db,params,frozen,registry,control);
        var install=parse(db.sql("select payload from ouf_onboarding.row_lot_command").query(String.class).single()
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(journal.currentInstall(install));
        assertFalse(journal.currentInstall(install.deepCopy().put("eventId",UUID.randomUUID().toString())));
        var store=new RowPeriodicProjection(db,journal);
        var conversation=new SourceApiConversation(db,tx,JSON,null,null,null,null,null,null,null,null,true,"");
        var api=new SourceApiCadence(conversation,null,null,null,null,null,1,true);
        var practice=db.sql("select * from ouf_onboarding.api_conversation").query().singleRow();
        var openFields=SourceApiConversation.details(practice);
        openFields.put("sourceId",key.source());
        var selection=Map.<String,Object>of("collection",collection);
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
        var post=service(db,tx,store,control,registry);
        var actor=serviceActor("ouf.onboarding.lot-grant.request");
        var bad=request.deepCopy();
        for (String part:List.of("base","lot")) ((ObjectNode)bad.get(part)).put("partitionKey","other");
        ((ObjectNode)bad.get("lot")).put("lotId",UUID.randomUUID().toString()).put("ingestionRunId",UUID.randomUUID().toString());
        bad.put("commandHash",hash(command(bad.get("lot"))));
        var head=new java.util.concurrent.atomic.AtomicReference<>((ObjectNode)request.get("base"));
        var reading=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var sequence=new java.util.concurrent.atomic.AtomicInteger();
        when(control.periodicExchange(anyString(),anyString(),anyString(),eq("HEAD"),any())).thenAnswer(call->{
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          switch (sequence.incrementAndGet()) {
            case 1 -> throw new RowDelivery.Transient(0);
            case 2 -> {
              var discordant=(ObjectNode)vectors.at("/second/request/base").deepCopy();
              discordant.set("scope",request.at("/lot/scope"));
              discordant.put("partitionKey","other");
              return discordant;
            }
            case 3 -> RowControlGateway.periodicError(403,List.of(),true);
            case 4 -> {
              return head.get().deepCopy().put("partitionKey","other");
            }
            case 6 -> {
              reading.countDown();
              assertTrue(release.await(20,TimeUnit.SECONDS));
            }
          }
          return head.get().deepCopy();
        });
        assertEquals("ONB_API_SOURCE_UNAVAILABLE",assertThrows(DomainFailure.class,
            ()->post.periodicGrant(actor,key.source(),bad)).code());
        assertEquals(1,db.sql("""
            update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()-interval '1 second'
            where last_code='SOURCE_UNAVAILABLE' and fence is null and not paused
            """).update());
        assertEquals("ROW_SLOT_CONFLICT",assertThrows(DomainFailure.class,()->post.periodicGrant(actor,key.source(),request)).code());
        assertEquals("ROW_HEAD_CONFLICT",assertThrows(DomainFailure.class,()->post.periodicGrant(actor,key.source(),bad)).code());
        var denied=bad.deepCopy();
        ((ObjectNode)denied.get("lot")).put("lotId",UUID.randomUUID().toString()).put("ingestionRunId",UUID.randomUUID().toString());
        denied.put("commandHash",hash(command(denied.get("lot"))));
        assertThrows(SourceApiFetchPort.Failure.class,()->post.periodicGrant(actor,key.source(),denied));
        assertEquals("HEAD_DENIED",db.sql("select state from ouf_onboarding.row_periodic_attempt where request_hash=:hash")
            .param("hash",hash(denied)).query(String.class).single());
        assertEquals(1,db.sql("select count(*) from ouf_onboarding.row_periodic_veto where operation='HEAD'")
            .query(Integer.class).single());
        assertThrows(SecurityException.class,()->post.periodicGrant(actor,key.source(),request));
        assertEquals("PENDING",db.sql("select state from ouf_onboarding.row_periodic_attempt where request_hash=:hash")
            .param("hash",hash(request)).query(String.class).single());
        assertEquals("ROW_SLOT_CONFLICT",assertThrows(DomainFailure.class,
            ()->post.periodicGrant(actor,key.source(),replacement)).code());
        assertTrue(store.current(key).isEmpty());
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
          var lost=pool.submit(()->{
            post.periodicGrant(actor,key.source(),request);
            throw new java.io.EOFException("lost after commit");
          });
          try {
            assertTrue(reading.await(20,TimeUnit.SECONDS));
            assertTrue(store.current(key).isEmpty());
            assertEquals(0,db.sql("select count(*) from ouf_onboarding.row_periodic_owner_proof").query(Integer.class).single());
            assertEquals("ROW_SLOT_CONFLICT",assertThrows(DomainFailure.class,
                ()->post.periodicGrant(actor,key.source(),replacement)).code());
          } finally { release.countDown(); }
          assertInstanceOf(java.io.EOFException.class,assertThrows(ExecutionException.class,
              ()->lost.get(20,TimeUnit.SECONDS)).getCause());
        }
        var original=db.sql("select pair from ouf_onboarding.row_periodic_projection").query(String.class).single();
        var restarted=new RowPeriodicProjection(db,journal);
        var replica=service(db,tx,restarted,control,registry);
        clearInvocations(control);
        var pair=replica.periodicGrant(actor,key.source(),request.deepCopy());
        assertEquals(original,canonical(pair));
        verify(control,never()).periodicExchange(anyString(),anyString(),anyString(),anyString(),any());
        tx.executeWithoutResult(status->restarted.reject(key,restarted.reserved(key,request),"HEAD_DENIED"));
        assertEquals("VALIDATED",db.sql("select state from ouf_onboarding.row_periodic_attempt where request_hash=:hash")
            .param("hash",hash(request)).query(String.class).single());
        assertEquals(command(request.get("lot")),pair.get("command"));
        assertEquals(canonical(pair.get("grant")),canonical(restarted.current(key).orElseThrow()));
        for (var producer:RowPeriodicControl.Producer.values()) {
          var reader=serviceActor("ouf."+producer.name().toLowerCase(Locale.ROOT)+".ingestion-decision.read");
          var answer=replica.answer(reader,producer.name(),key.scopeHash(),key.source(),true);
          assertEquals(canonical(RowPeriodicControl.yes(pair.get("grant"),producer)),canonical(answer));
        }
        assertEquals(2,db.sql("select count(*) from ouf_onboarding.row_periodic_owner_proof").query(Integer.class).single());
        assertEquals("HEAD_CONFLICT",db.sql("select state from ouf_onboarding.row_periodic_attempt where request_hash=:hash")
            .param("hash",hash(bad)).query(String.class).single());
        assertEquals(1,db.sql("select count(*) from ouf_onboarding.row_periodic_slot").query(Integer.class).single());
        assertEquals(1,db.sql("select count(*) from ouf_onboarding.row_periodic_projection").query(Integer.class).single());
        assertThrows(DomainFailure.class,()->replica.periodicGrant(actor,key.source(),bad));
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
        var next=second.deepCopy().put("dueAt",instant(request,"dueAt").plusSeconds((long)params.get("seconds")).toString());
        var visible=hash(JSON.createArrayNode().add("visible").add(outcome));
        ((ObjectNode)next.get("base")).put("outcomeHash",outcome).put("visibleHash",visible);
        ((ObjectNode)next.get("lot")).put("baseVisibleHash",visible);
        var successor=bound(next,frozen);
        head.set((ObjectNode)successor.get("base"));
        replica.periodicGrant(actor,key.source(),successor);
        assertEquals(original,canonical(replica.periodicGrant(actor,key.source(),request)));
        boundResume(db,api,human,profile);
        assertThrows(DomainFailure.class,()->tx.execute(status->restarted.reserved(key,request)));
        assertEquals(2,restarted.current(key).orElseThrow().get("snapshotGeneration").intValue());
        assertEquals(reply,api.observeRun(key.tenant(),key.source(),receipt,()->{}));
        var other=new SourceApiCadence.RunReceipt(pub,receipt.publicationRef(),cadence.receipt(),
            uuid(text(next.get("lot"),"ingestionRunId")),cadence.position(),true,true);
        assertThrows(DomainFailure.class,()->api.observeRun(key.tenant(),key.source(),other,()->{}));
    });
  }

  private RowPeriodicPreflight lostPreflight(JdbcClient db,Map<String,Object> params) throws Exception {
    var input=compiled;
    var bare=input.archive().deepCopy();
    ((ObjectNode)bare.get("evidence")).remove("attestations");
    var control=mock(RowControlGateway.class);
    var profile=new Profile("test-o",input.profile().gatewayCertificateSha256(),"test.fetch",Instant.now().plusSeconds(3600));
    when(control.preflightRoute(key.tenant(),key.source())).thenReturn(new RowControlGateway.PreflightRoute(profile,"fixture"));
    var claim=mock(ManagedOnboardingReviewService.ActivationClaim.class);
    when(claim.source()).thenReturn(key.source());
    when(claim.version()).thenReturn((UUID)params.get("v"));
    when(claim.hash()).thenReturn((String)params.get("hash"));
    when(claim.challenge()).thenReturn((UUID)params.get("challenge"));
    var attempts=new ArrayList<String>();
    doAnswer(call->{
      attempts.add(canonical(call.getArgument(2)));
      if (attempts.size()==1) throw SourceApiConversation.unavailable("LOST_REPLY");
      return null;
    }).when(control).deliverPreflight(anyString(),anyString(),any(),any());
    var pub=input.slot().publicationId();
    RowPeriodicPreflight journal=null;
    for (int i=0;i<2;i++) {
      var replica=new RowPeriodicPreflight(db,control,true,true,true,profile.gatewayCertificateSha256());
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

  ObjectNode bound(ObjectNode original,RowPeriodicPreflight.Frozen frozen) {
    var request=original.deepCopy();
    ((ObjectNode)request.get("base")).set("scope",frozen.facts().get("scope"));
    var lot=(ObjectNode)request.get("lot");
    lot.set("scope",frozen.facts().get("scope"));
    lot.set("bundleHash",frozen.facts().get("bundleHash"));
    lot.set("revision",frozen.candidate().at("/mapping/model/revision"));
    return request.put("commandHash",hash(command(request.get("lot"))));
  }

  private PrincipalContext serviceActor(String scope) {
    return new PrincipalContext("service",key.tenant(),PrincipalContext.ActorType.SERVICE,I,"test","issuer","audience",Set.of(scope));
  }

  private RowIngestionDecision service(JdbcClient db,TransactionTemplate tx,Slots store,RowControlGateway control,
                                       AuthorizationPolicyRegistry registry) {
    var owners=new RowPeriodicOwners(new RowPeriodicEvidence(db,registry),control,tx,Optional.of(store),
        "test-semantic",true,Clock.systemUTC(),"iam","test.revoke",hash(compiled.facts()));
    var service=new RowIngestionDecision(db,I,Optional.empty(),Optional.empty(),true,true);
    org.springframework.test.util.ReflectionTestUtils.setField(service,"periodic",owners);
    return service;
  }

  private void boundResume(JdbcClient db,SourceApiCadence api,PrincipalContext human,UUID profile) {
    var practice=UUID.randomUUID();
    var other=UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,profile_version,
          prepared_by,schema_version,fields_sha256,source_schema,unit_profile,schema_hash,extraction,readiness,status)
        select :other,tenant_id,binding_ref,collection,source_id,2,prepared_by,schema_version,fields_sha256,
          source_schema,unit_profile,schema_hash,extraction,readiness,status from ouf_onboarding.api_unit_snapshot
        """).param("other",other).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        select :p,tenant_id,subject_id,binding_ref,custody_slot,credential_state,gen_random_uuid(),credential_expires_at
          from ouf_onboarding.api_conversation
        """).param("p",practice).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
          prepare_key,already_bound,profile_id) values(:p,0,:collection,:s,'{}',gen_random_uuid(),true,:profile)
        """).param("p",practice).param("s",key.source()).param("profile",other).param("collection",collection).update();
    var row=db.sql("select * from ouf_onboarding.api_conversation where practice_id=:p").param("p",practice).query().singleRow();
    var entry=Map.<String,Object>of("collection",collection,"source_id",key.source(),"profile_id",other,"already_bound",true);
    assertFalse(api.completeBoundSelections(human,practice));
    assertEquals("SOURCE_API_SELECTION_CHANGED",assertThrows(DomainFailure.class,
        ()->api.observe(human,row,entry,SourceApiConversation.details(row))).code());
    db.sql("update ouf_onboarding.api_conversation_selection set profile_id=:profile where practice_id=:p")
        .param("p",practice).param("profile",profile).update();
    assertTrue(api.completeBoundSelections(human,practice));
  }

  @SuppressWarnings("unchecked")
  private void quotaReopen(JdbcClient db,TransactionTemplate tx,Map<String,Object> params) {
    var human=new PrincipalContext("tester",key.tenant(),PrincipalContext.ActorType.HUMAN,null,"test",
        "issuer","audience",Set.of(SourceApiConversation.READ,SourceApiConversation.CADENCE));
    var practice=(UUID)params.get("p");
    var version=(UUID)params.get("v");
    var profile=(UUID)params.get("profile");
    var sources=mock(SourceApiService.class);
    var reviews=mock(ManagedOnboardingReviewService.class);
    var onboarding=mock(OnboardingService.class);
    var envelopes=mock(RuntimePublicationEnvelope.class);
    when(envelopes.tenant()).thenReturn(key.tenant());
    var snapshot=Map.<String,Object>of("schema_version","1","fields_sha256","a".repeat(64));
    when(sources.snapshot(profile)).thenReturn(Optional.of(snapshot));
    when(sources.result(snapshot)).thenReturn(Map.of("unitProfileRef",Map.of("profileId",profile.toString())));
    var schema=mock(SourceApiSchema.Entry.class);
    when(schema.schemaVersion()).thenReturn("1");
    when(schema.fieldsSha256()).thenReturn("a".repeat(64));
    when(schema.retention()).thenReturn("PT24H");
    when(sources.readSchema(anyString(),anyString(),anyString(),anyString())).thenReturn(new SourceApiService.SchemaRead(schema,null));
    when(reviews.readApiConversation(human,key.source(),profile)).thenReturn(Optional.of(Map.of("state","APPROVED",
        "challengeStatus","CONFIRMED","lockVersion",1L,"onboardingVersionId",version,"configurationHash",params.get("hash"))));
    when(onboarding.cadencedPublication(any(),anyLong(),any())).thenReturn(Map.of("bundleId","test","bundleVersion","1",
        "checksum",params.get("hash"),"objectTypes",List.of(Map.of("typeCode","test"))));
    org.springframework.beans.factory.ObjectProvider<SourceApiCadence> provider=mock(org.springframework.beans.factory.ObjectProvider.class);
    var hashes=new CanonicalHash(JSON);
    var conversation=spy(new SourceApiConversation(db,tx,JSON,hashes,sources,reviews,null,null,null,null,provider,true,"https://ths.invalid"));
    doReturn(true).when(conversation).permitted(eq(human),anyString(),anyString(),anyString(),anyString());
    doReturn(Map.of("windows",List.of(Map.of("limitRef","test","windowSeconds",600,"maxRequests",1))))
        .when(conversation).control(eq(human),eq("quota"),anyString(),anyMap());
    var api=new SourceApiCadence(conversation,sources,onboarding,reviews,envelopes,hashes,1,true);
    when(provider.getObject()).thenReturn(api);
    var initial=uuid((String)conversation.open(human,practice,null).get("commandKey"));
    var refused=api.set(human,practice,collection,key.source(),version,1,"PT1M",initial,"quota");
    assertEquals("QUOTA_EXCEEDED",refused.get("state"));
    var next=uuid((String)conversation.open(human,practice,null).get("commandKey"));
    assertNotEquals(initial,next);
    assertEquals(refused.get("commandKey"),next.toString());
    assertEquals(next.toString(),conversation.open(human,practice,null).get("commandKey"));
    var accepted=api.set(human,practice,collection,key.source(),version,1,"PT10M",next,"corrected");
    assertEquals("TIME_ZERO_CONFIRMATION_REQUIRED",accepted.get("state"));
    assertEquals(accepted,api.set(human,practice,collection,key.source(),version,1,"PT10M",next,"replay"));
    var replay=api.set(human,practice,collection,key.source(),version,1,"PT1M",initial,"replay");
    assertEquals(normalizedQuota(refused),normalizedQuota(replay));
  }

  Map<String,Object> seed(JdbcClient db) {
    var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var registry=new AuthorizationPolicyRegistry(db,mapper,new CanonicalHash(mapper));
    registry.publishAndActivate(policy,"test");
    var mapping=compiled.archive().get("mapping");
    var scope=mapping.get("scope");
    var evidence=compiled.archive().get("evidence");
    var unit=mapping.at("/source/unitProfileRef");
    var params=new HashMap<String,Object>(Map.of("s",key.source(),"t",key.tenant(),
        "v",uuid(text(mapping,"onboardingVersionId")),"p",UUID.randomUUID(),"profile",uuid(text(unit,"profileId")),
        "pub",compiled.slot().publicationId(),"r",cadence.receipt(),"ref",text(scope,"bundleRef"),
        "type",text(scope,"typeCode"),"hash",text(mapping,"configurationHash")));
    params.put("challenge",uuid(text(evidence.get("nativeDecision"),"challengeId")));
    params.put("decision",uuid(text(evidence.get("nativeDecision"),"decisionId")));
    params.put("analysis",uuid(text(mapping.get("model"),"analysisId")));
    params.put("event",uuid(text(evidence.get("thsApproval"),"decisionId")));
    params.put("version",counter(evidence.get("thsApproval"),"version",1));
    params.put("revision",counter(mapping,"configRevision",1));
    params.put("binding",text(compiled.archive().get("publication"),"bindingRef"));
    params.put("collection",collection);
    params.put("schemaHash",text(unit,"schemaHash"));
    params.put("profileVersion",counter(unit,"profileVersion",1));
    params.put("seconds",Duration.parse(text(compiled.archive().at("/publication/syncProfile"),"pollInterval")).toSeconds());
    db.sql("""
        insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
        values(:s,'test','EXTERNAL_API','PULL','test')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
        values(:v,:s,1,'APPROVED',:hash,clock_timestamp())
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,profile_version,
          prepared_by,schema_version,fields_sha256,source_schema,unit_profile,schema_hash,extraction,readiness,status)
        values(:profile,:t,:binding,:collection,:s,:profileVersion,'tester','1',repeat('a',64),'{}','{}',:schemaHash,'{}','{}','READY')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        values(:p,:t,'tester',:binding,'fixture','BINDING_AVAILABLE',gen_random_uuid(),clock_timestamp())
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
          prepare_key,already_bound,profile_id) values(:p,0,:collection,:s,'{}',gen_random_uuid(),false,:profile)
        """).params(params).update();
    return params;
  }

  void confirmCadence(JdbcClient db,Map<String,Object> params) {
    db.sql("""
        insert into ouf_onboarding.api_conversation_cadence(practice_id,collection,source_id,version_id,publication_id,
          publication_ref,publication_time,canonical_type,configuration_hash,lock_version,poll_seconds,pages_per_poll,
          expires_at,decision,receipt_id,decided_at,decided_by)
        values(:p,:collection,:s,:v,:pub,:ref,'2026-01-15T08:50:00Z',:type,:hash,1,:seconds,1,clock_timestamp()+interval '1 hour',
          'CONFIRMED',:r,'2026-01-15T08:51:00Z','tester')
        """).params(params).update();
    db.sql("""
        insert into ouf_onboarding.approval_challenge(challenge_id,onboarding_version_id,source_id,configuration_hash,
          status,expires_at,confirmed_at,config_revision) values(:challenge,:v,:s,:hash,'CONFIRMED',now(),now(),:revision)
        """).params(params).update();
    // Older fixture migrations predate consent_until.
    boolean expired=Boolean.TRUE.equals(params.get("expired"));
    db.sql("""
        insert into ouf_onboarding.approval_decision(decision_id,challenge_id,onboarding_version_id,actor_subject,
          decision,target_hash,authentication_context_ref,config_revision%s)
        values(:decision,:challenge,:v,'tester','APPROVE',:hash,'test',:revision%s)
        """.formatted(expired?",consent_until":"",expired?",timestamp with time zone '2000-01-01 00:00:00Z'":""))
        .params(params).update();
    db.sql("""
        insert into ouf_onboarding.managed_onboarding_review(tenant_id,subject_id,command_key,request_hash,source_id,
          onboarding_version_id,challenge_id,configuration_hash,readiness_phase,readiness_lease_until)
        values(:t,'tester',:command,:hash,:s,:v,:challenge,:hash,'CHECKING_IDENTITY',now()+interval '1 hour')
        """).params(params).param("command",params.getOrDefault("command","test")).update();
  }

  void seedAuthorities(JdbcClient db,Map<String,Object> params,RowPeriodicPreflight.Frozen frozen,
                               AuthorizationPolicyRegistry registry,RowControlGateway control) {
    seedAuthorities(db,params,frozen,registry,control,true);
  }

  void seedAuthorities(JdbcClient db,Map<String,Object> params,RowPeriodicPreflight.Frozen frozen,
                       AuthorizationPolicyRegistry registry,RowControlGateway control,boolean read) {
    seedAuthorities(db,params,frozen,registry,control,read,false);
  }

  private void seedAuthorities(JdbcClient db,Map<String,Object> params,RowPeriodicPreflight.Frozen frozen,
                       AuthorizationPolicyRegistry registry,RowControlGateway control,boolean read,boolean pending) {
    var archive=frozen.candidate().deepCopy();
    var evidence=(ObjectNode)archive.get("evidence");
    var mapping=archive.get("mapping");
    var facts=frozen.facts();
    var refs=evidence.putArray("attestations");
    var udpRef=UUID.randomUUID().toString();
    for (String consumer:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=refs.addObject().put("consumer",consumer).put("compatible",true)
          .put("attestationRef",consumer.equals("UDP")?udpRef:"ingestion:"+hash(frozen.candidate()).substring(7));
      for (String k:List.of("configurationHash","configRevision","bundleHash")) proof.set(k,mapping.get(k));
      proof.set("expiresAt",facts.get("expiresAt"));
    }
    var material=JSON.createObjectNode();
    for (String k:List.of("model","manifest","generation")) material.set(k,evidence.get(k));
    material.putObject("decision").put("action","confirm").put("channel","THS")
        .set("configurationHash",evidence.at("/thsApproval/configurationHash"));
    db.sql("""
        insert into ouf_onboarding.row_model_history(tenant_id,analysis_id,practice_id,version,actor,auth_context,
          event_id,request_hash,material,material_hash) values(:t,:analysis,:p,:version,'tester','test',:event,:hash,:m,:mh)
        """).params(params).param("m",canonical(material)).param("mh",hash(material)).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_check(challenge_id,generation,candidate_hash,archive,publication_id)
        values(:challenge,0,:candidate,:archive,:pub)
        """).params(params).param("candidate",hash(frozen.candidate())).param("archive",canonical(evidence)).update();
    db.sql("update ouf_onboarding.managed_onboarding_review set readiness_phase='ACTIVE'").update();
    db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
          bundle,checksum,active,effective_from)
        values(:pub,:s,:v,:number,cast(:doc as jsonb),:checksum,:active,'2026-01-15T08:52:00Z')
        """).params(params).param("number",params.getOrDefault("ordinal",1)).param("active",!pending).param("doc",canonical(archive.get("publication")))
        .param("checksum",text(archive.get("publication"),"checksum")).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
          bundle_hash,receipt_ref,artifact,approved_model,manifest)
        values(:ref,:pub,:t,:s,:analysis,:bh,:receipt,:mapping,:model,:manifest)
        """).params(params).param("bh",text(mapping,"bundleHash")).param("receipt",text(evidence,"receiptRef"))
        .param("mapping",canonical(mapping)).param("model",canonical(evidence.get("model")))
        .param("manifest",canonical(evidence.get("manifest"))).update();
    db.sql("insert into ouf_onboarding.row_control_limits values(:t,:s,100,10,24) on conflict do nothing").params(params).update();
    if (Boolean.TRUE.equals(params.get("expired"))) return;
    var expiry=instant(facts,"expiresAt");
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
          stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until)
        values(gen_random_uuid(),:t,:s,:ref,'ONBOARDING','PUBLISH','PUBLISH:'||:ref,1,:v,7,cast(:decision as text),true,now(),:until)
        """).params(params).param("until",java.sql.Timestamp.from(expiry)).update();
    if (!pending) db.sql("update ouf_onboarding.onboarding_version set state='ACTIVE' where onboarding_version_id=:v")
        .params(params).update();
    for (String reader:read?List.of(I,U):List.<String>of()) {
      var id=UUID.randomUUID();
      db.sql("""
          insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,bundle_version,
            tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,decision_code,authentication_context_ref)
          values(:id,'read','test',1,:t,'service',:reader,'ouf.onboarding.configuration.read','READ',true,'ALLOW','test')
          """).params(params).param("id",id).param("reader",reader).update();
      db.sql("""
          insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
            stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision)
          select decision_id,:t,:s,:ref,'AUTHORIZATION','MAPPING_READ',
            ouf_onboarding.row_read_stream(:ref,:role),1,:v,11,'read',true,decided_at,:until,:grant,1
          from ouf_authorization.authorization_decision_audit where decision_id=:id
          """).param("role",reader.equals(I)?"INGESTION_RUNTIME":"UDP").params(params).param("id",id).param("until",java.sql.Timestamp.from(expiry))
          .param("grant",grants.apply(reader)).update();
      when(registry.periodicReader(eq(key.tenant()),eq(key.source()),eq((String)params.get("ref")),eq(reader.equals(I)?MappingReader.INGESTION_RUNTIME:MappingReader.UDP),any()))
          .thenReturn(new AuthorizationPolicyRegistry.ReaderAudit(id,"service",reader.equals(I)?MappingReader.INGESTION_RUNTIME:MappingReader.UDP,grants.apply(reader),1));
    }
    db.sql("""
        update ouf_onboarding.row_control_delivery set state='ACK',ack_at=now(),receipt_ref='test',duplicate=false,body_hash='test'
        where event_id in (select event_id from ouf_onboarding.row_control_event where bundle_ref=:ref)
        """).params(params).update();
    var install=RowLotCommands.install(UUID.randomUUID(),archive,JSON.getNodeFactory().missingNode());
    RowLotCommands.enqueue(db,install,"INSTALL",(String)params.get("ref"),expiry);
    if (!pending) db.sql("""
        update ouf_onboarding.row_lot_delivery set state='ACK',ack_at=now(),receipt_ref='test',duplicate=false,body_hash=:hash
        """).param("hash",hash(install)).update();
    when(registry.active()).thenReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("test",1,NOW)));
    when(registry.authorizeActive(any(),any(),eq("ouf.onboarding.lot-grant.request"),eq("COMMAND"),any()).allowed()).thenReturn(true);
    when(control.periodicBinding(anyString(),anyString(),anyString())).thenAnswer(call->call.getArgument(2));
    when(control.periodicExchange(anyString(),anyString(),anyString(),eq("INSTALLED"),any())).thenAnswer(call->{
      assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
      var query=call.<ObjectNode>getArgument(4);
      assertEquals(udpRef,text(query,"attestationRef"));
      return query.deepCopy().put("state","INSTALLED");
    });
  }
}
