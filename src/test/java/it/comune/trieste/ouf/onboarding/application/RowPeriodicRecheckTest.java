package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.*;

/**
 * A periodic lot still waiting when the day of its attestations is over. The database lives through that day: its
 * clock runs 25 hours behind while the publication and the grant are written, and on time when the lot starts again.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RowPeriodicRecheckTest {
  private static final String I="client-test-i",U="client-test-u",READ="ouf.onboarding.configuration.read";
  private static final Set<String> RECHECK=Set.of("contract","effect","attestationRef","candidateHash","publicationHash",
      "scope","onboardingVersionId","configurationHash","configRevision","bundleHash");
  private final Map<Integer,String> templates=new HashMap<>();
  private String url,user,password;
  private RowPeriodicProjectionTest base;
  private ObjectNode request;

  @BeforeAll void database() throws Exception {
    url=System.getenv("OUF_ONB_DB_URL");
    user=System.getenv("OUF_ONB_DB_USER");
    password=System.getenv("OUF_ONB_DB_PASSWORD");
    Assumptions.assumeTrue(url!=null && user!=null && password!=null,"isolated PostgreSQL fixture required");
  }

  @AfterAll void remove() throws Exception {
    for (var name:templates.values()) admin("drop database "+name+" with (force)");
  }

  private void admin(String statement) throws Exception {
    try (var conn=DriverManager.getConnection(url,user,password);var sql=conn.createStatement()) { sql.execute(statement); }
  }

  private DriverManagerDataSource open(String name) throws Exception {
    var from=URI.create(url.substring(5));
    // Before the catalogue, so that every function, view and default of the schema reads this clock.
    return new DriverManagerDataSource("jdbc:"+new URI(from.getScheme(),null,from.getHost(),from.getPort(),"/"+name,
        "currentSchema=testclock,pg_catalog,public",null),user,password);
  }

  /** One database for each distance in time, copied for each test. */
  private String template(int hours) throws Exception {
    var known=templates.get(hours);
    if (known!=null) return known;
    var name="ouf_recheck_"+UUID.randomUUID().toString().replace("-","");
    admin("create database "+name);
    templates.put(hours,name);
    var ds=open(name);
    var db=JdbcClient.create(ds);
    for (var sql:List.of("create schema testclock","create table testclock.shift(distance interval not null)",
        "insert into testclock.shift values(interval '"+-hours+" hours')",
        "create function testclock.clock_timestamp() returns timestamptz language sql volatile as "
            +"'select pg_catalog.clock_timestamp()+(select distance from testclock.shift)'",
        "create function testclock.transaction_timestamp() returns timestamptz language sql stable as "
            +"'select pg_catalog.now()+(select distance from testclock.shift)'",
        "create function testclock.now() returns timestamptz language sql stable as "
            +"'select pg_catalog.now()+(select distance from testclock.shift)'")) db.sql(sql).update();
    Flyway.configure().dataSource(ds).schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load().migrate();
    publish(db,new TransactionTemplate(new DataSourceTransactionManager(ds)),Instant.now().minus(hours,ChronoUnit.HOURS));
    return name;
  }

  private RowPeriodicProjectionTest fixture() throws Exception {
    var fixture=new RowPeriodicProjectionTest();
    fixture.fixture();
    fixture.grants=reader->"grant-"+reader;
    fixture.policy=policy(1,I,U);
    return fixture;
  }

  private PolicyBundle policy(long version,String... readers) {
    var from=Instant.parse("2026-01-01T00:00:00Z");
    var grants=new ArrayList<Grant>();
    for (var reader:readers) grants.add(new Grant("grant-"+reader,READ,base.key.tenant(),null,reader,null,from,
        Instant.now().plus(90,ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS),null));
    grants.add(new Grant("other-"+version,READ,base.key.tenant(),null,"somebody",null,from,from.plusSeconds(1),null));
    return new PolicyBundle("test",version,from,List.of(new CapabilityDescriptor(READ,"READ",READ,
        Set.of(PrincipalContext.ActorType.SERVICE))),grants);
  }

  private Profile profile() {
    return new Profile("test-o",base.compiled.profile().gatewayCertificateSha256(),"test.fetch",Instant.now().plus(30,ChronoUnit.DAYS));
  }

  /** Everything up to the grant of the first lot, as it is written during the first day. */
  private void publish(JdbcClient db,TransactionTemplate tx,Instant then) throws Exception {
    base=new RowPeriodicProjectionTest();
    base.fixture();
    base=fixture();
    var params=tx.execute(status->base.seed(db));
    base.confirmCadence(db,params);
    var bare=base.compiled.archive().deepCopy();
    ((ObjectNode)bare.get("evidence")).remove("attestations");
    var facts=RowPeriodicPreflight.facts(bare,profile(),0L,then);
    var pub=base.compiled.slot().publicationId();
    var control=mock(RowControlGateway.class);
    when(control.preflightRoute(anyString(),anyString())).thenReturn(new RowControlGateway.PreflightRoute(profile(),"fixture"));
    String binding=ReflectionTestUtils.invokeMethod(journal(db,control),"binding",control.preflightRoute("",""));
    db.sql("""
        insert into ouf_onboarding.row_periodic_preflight(publication_id,tenant_id,source_id,scope_hash,binding_hash,candidate)
        values(:p,:t,:s,:h,:b,:c)
        """).param("p",pub).param("t",base.key.tenant()).param("s",base.key.source()).param("h",base.key.scopeHash())
        .param("b",binding).param("c",canonical(bare)).update();
    db.sql("insert into ouf_onboarding.row_periodic_preflight_issue(publication_id,sequence_no,facts,preflight_hash) values(:p,1,:f,:h)")
        .param("p",pub).param("f",canonical(facts)).param("h",hash(facts)).update();
    db.sql("insert into ouf_onboarding.row_periodic_ack(preflight_hash) values(:h)").param("h",hash(facts)).update();
    var frozen=new RowPeriodicPreflight.Frozen(bare,facts,profile(),true);
    base.seedAuthorities(db,params,frozen,mock(AuthorizationPolicyRegistry.class,RETURNS_DEEP_STUBS),control);
    var archive=bare.deepCopy();
    archive.set("evidence",stored(db,"select archive from ouf_onboarding.row_mapping_check"));
    var issued=base.bound(base.first,frozen);
    var slot=new Reservation(pub,uuid(text(issued,"receiptId")),text(issued,"dueAt"),uuid(text(issued,"scopeId")),1,
        uuid(text(issued.get("lot"),"lotId")),uuid(text(issued.get("lot"),"ingestionRunId")),issued.get("base"));
    var job=JSON.createObjectNode().put("state","INSTALLED");
    for (var k:List.of("tenant","sourceId","bundleRef")) job.set(k,facts.get("scope").get(k));
    job.set("candidateHash",facts.get("candidateHash"));
    job.set("attestationRef",archive.at("/evidence/attestations/1/attestationRef"));
    var events=new EnumMap<RowPeriodicControl.Producer,List<RowPeriodicControl.Event>>(RowPeriodicControl.Producer.class);
    for (var producer:RowPeriodicControl.Producer.values()) events.put(producer,db.sql("""
        select * from ouf_onboarding.row_control_event where producer=:p and (operation='PUBLISH'
          or stream=ouf_onboarding.row_read_stream(bundle_ref,'INGESTION_RUNTIME'))
        """).param("p",producer.name())
        .query((r,n)->new RowPeriodicControl.Event(RowDelivery.control(r),true)).list());
    var history=new RowPeriodicControl.History(0L,false,events.get(RowPeriodicControl.Producer.ONBOARDING),
        events.get(RowPeriodicControl.Producer.AUTHORIZATION));
    var at=then.plusSeconds(120);
    var draft=RowPeriodicGrant.prepare(new Input(facts,archive,issued,slot,job,job,history,profile(),JSON.createObjectNode()),at);
    var pair=draft.confirmed(RowPeriodicControl.yes(draft.grant(),RowPeriodicControl.Producer.ONBOARDING),
        RowPeriodicControl.yes(draft.grant(),RowPeriodicControl.Producer.AUTHORIZATION),at);
    db.sql("""
        insert into ouf_onboarding.row_periodic_slot(publication_id,tenant_id,source_id,due_at,scope_hash,partition_hash,generation,
          sequence_no,lot_id,run_id,request_hash,request_body,skipped)
        values(:p,:t,:s,cast(:due as timestamptz),:h,:k,1,:n,:lot,:run,:rh,:r,0)
        """).param("p",pub).param("t",base.key.tenant()).param("s",base.key.source()).param("due",text(issued,"dueAt"))
        .param("h",base.key.scopeHash()).param("k",RowPeriodicSlot.partition(issued.get("lot")))
        .param("n",counter(issued.get("lot"),"sequenceNo",1)).param("lot",slot.lotId()).param("run",slot.ingestionRunId())
        .param("rh",hash(issued)).param("r",canonical(issued)).update();
    db.sql("insert into ouf_onboarding.row_periodic_projection(request_hash,grant_hash,pair) values(:r,:g,:p)")
        .param("r",hash(issued)).param("g",draft.grantHash()).param("p",canonical(pair)).update();
    var event=JSON.createObjectNode().put("status","COMPLETE");
    event.set("lot",issued.get("lot"));
    var outcome=hash(event);
    event.put("outcomeHash",outcome);
    db.sql("""
        insert into ouf_onboarding.row_lot_outcome(lot_key,bundle_ref,lot_id,outcome_hash,receipt_id,artifact)
        values(:key,:ref,:id,:hash,gen_random_uuid(),:body)
        """).param("key",LotOutcome.key(issued.get("lot"))).param("ref",text(issued.at("/lot/scope"),"bundleRef"))
        .param("id",slot.lotId()).param("hash",outcome).param("body",canonical(event)).update();
  }

  private static ObjectNode stored(JdbcClient db,String sql) {
    return parse(db.sql(sql).query(String.class).single().getBytes(StandardCharsets.UTF_8));
  }

  private RowPeriodicPreflight journal(JdbcClient db,RowControlGateway gateway) {
    return new RowPeriodicPreflight(db,gateway,true,true,true,I,U,base.compiled.profile().gatewayCertificateSha256());
  }

  /** The services of one instance on the database of the test. */
  private final class Site {
    final DriverManagerDataSource ds;
    final JdbcClient db;
    final TransactionTemplate tx;
    final AuthorizationPolicyRegistry registry;
    final RowControlGateway gateway=mock(RowControlGateway.class);
    final RowPeriodicPreflight journal;
    final CsvExecutionAccess access;
    final RowIngestionDecision decisions;
    final RowPeriodicRenewal job;
    final List<ObjectNode> reservations=new CopyOnWriteArrayList<>();
    final ObjectNode question,grant;
    volatile UnaryAnswer check=answer->answer;
    volatile boolean iam=true;

    final String ingestion,udp; // The current replica only.

    Site(DriverManagerDataSource ds) { this(ds,I,U); }

    Site(DriverManagerDataSource ds,String ingestion,String udp) {
      this.ingestion=ingestion;
      this.udp=udp;
      this.ds=ds;
      db=JdbcClient.create(ds);
      tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
      var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
      registry=spy(new AuthorizationPolicyRegistry(db,mapper,new CanonicalHash(mapper)));
      doNothing().when(registry).requireUdpCandidate(any(),any(),any());
      var owner=mock(RowAuthority.class);
      when(owner.periodicPrincipal(anyString(),anyString(),anyString(),anyString())).thenAnswer(call->{
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        if (!iam) throw new SecurityException("IAM");
        return actor(call.getArgument(3),READ);
      });
      when(owner.read(any(),anyString(),anyString())).thenAnswer(call->new RowAuthority.ReadProof(
          "grant-"+call.<PrincipalContext>getArgument(0).servicePrincipalId(),registry.active().orElseThrow().version(),
          Instant.now().plus(30,ChronoUnit.DAYS)));
      ReflectionTestUtils.setField(registry,"rowOwner",owner);
      ReflectionTestUtils.setField(registry,"ingestionClient",ingestion);
      ReflectionTestUtils.setField(registry,"udpClient",udp);
      when(gateway.preflightRoute(anyString(),anyString())).thenReturn(new RowControlGateway.PreflightRoute(profile(),"fixture"));
      doAnswer(call->{
        reservations.add(call.<ObjectNode>getArgument(2).deepCopy());
        return null;
      }).when(gateway).deliverPreflight(anyString(),anyString(),any(),any());
      when(gateway.check(anyString(),anyString(),eq("INGESTION_RUNTIME"),eq("CHECK"),any(),any())).thenAnswer(call->{
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        var archive=stored("select archive from ouf_onboarding.row_mapping_check");
        assertThat(call.<ObjectNode>getArgument(4).get("evidence").has("attestations")).isFalse();
        return check.of(((ObjectNode)archive.at("/attestations/0")).put("expiresAt",
            Instant.now().plus(24,ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS).toString()));
      });
      journal=new RowPeriodicPreflight(db,gateway,true,true,true,ingestion,udp,base.compiled.profile().gatewayCertificateSha256());
      var store=new RowPeriodicProjection(db,journal);
      var recheck=new RowPeriodicRecheck(db,registry,gateway,tx,store,journal,ingestion,udp);
      access=new CsvExecutionAccess(db,registry,Optional.of(gateway),ingestion,udp);
      access.transactions=tx;
      access.periodic=recheck;
      var owners=new RowPeriodicOwners(new RowPeriodicEvidence(db,registry,ingestion,udp),gateway,tx,Optional.of(store),ingestion,udp,"test-semantic",
          true,Clock.systemUTC(),"iam","test.revoke",base.compiled.profile().gatewayCertificateSha256()).with(recheck);
      decisions=new RowIngestionDecision(db,ingestion,Optional.empty(),Optional.empty(),true,true);
      ReflectionTestUtils.setField(decisions,"periodic",owners);
      job=new RowPeriodicRenewal(db,tx,registry,journal,recheck,ingestion,udp);
      grant=store.current(base.key).orElseThrow();
      var archive=stored("select archive from ouf_onboarding.row_mapping_check");
      var mapping=stored("select artifact from ouf_onboarding.row_mapping_bundle");
      question=JSON.createObjectNode().put("contract","ouf.lot-recheck.v1").put("effect","PROMOTE:"
          +db.sql("select outcome_hash from ouf_onboarding.row_lot_outcome").query(String.class).single())
          .put("publicationHash",hash(stored("select bundle::text from ouf_onboarding.published_configuration")));
      question.set("attestationRef",archive.at("/attestations/1/attestationRef"));
      question.set("candidateHash",grant.get("candidateHash"));
      for (var k:List.of("scope","onboardingVersionId","configurationHash","configRevision","bundleHash"))
        question.set(k,mapping.get(k));
      assertThat(question.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrderElementsOf(RECHECK);
    }

    ObjectNode stored(String sql) { return RowPeriodicRecheckTest.stored(db,sql); }

    PrincipalContext actor(String client,String scope) {
      return new PrincipalContext("service",base.key.tenant(),PrincipalContext.ActorType.SERVICE,client,"test","issuer",
          "audience",Set.of(scope));
    }

    ObjectNode ask() { return access.recheck(actor(udp,"ouf.onboarding.lot-candidate.read"),question.deepCopy()); }

    ObjectNode decision(String producer) {
      return decisions.answer(actor(ingestion,"ouf."+producer.toLowerCase(Locale.ROOT)+".ingestion-decision.read"),producer,
          base.key.scopeHash(),base.key.source(),true);
    }

    void waits() {
      for (var question:List.<Callable<ObjectNode>>of(this::ask,()->decision("ONBOARDING"),()->decision("AUTHORIZATION")))
        assertThatThrownBy(question::call).isInstanceOfSatisfying(DomainFailure.class,f->{
          assertThat(f.status().value()).isEqualTo(503);
          assertThat(f.properties()).containsKey("retryAfter");
        });
    }

    void closed(String reason) {
      assertThat(ask()).isEqualTo(JSON.createObjectNode().put("state",reason).set("request",question));
      for (var producer:List.of("ONBOARDING","AUTHORIZATION")) {
        var answer=decision(producer);
        assertThat(answer.get("allowed").booleanValue()).as(producer).isFalse();
        assertThat(answer.get("grantHash").textValue()).isEqualTo(completeHash(grant));
      }
    }

    int received() {
      return db.sql("""
          update ouf_onboarding.row_control_delivery set state='ACK',ack_at=now(),receipt_ref='test',duplicate=false,body_hash='test'
          where state='READY'
          """).update();
    }

    /** The two steps that nobody has to ask for: the services do them by themselves. */
    void recover() {
      waits();
      job.run();
      assertThat(received()).isEqualTo(2);
    }

    void checks(int times) { verify(gateway,times(times)).check(anyString(),anyString(),anyString(),anyString(),any(),any()); }

    void now(String cycle) {
      db.sql("update ouf_onboarding.row_periodic_renewal set "+cycle+"=clock_timestamp()-interval '1 second'").update();
    }

    int count(String from) { return db.sql("select count(*) from "+from).query(Integer.class).single(); }
  }

  private interface UnaryAnswer { ObjectNode of(ObjectNode answer) throws Exception; }
  private interface Scenario { void run(Site site) throws Exception; }

  private void after(int hours,Scenario scenario) throws Exception {
    var template=template(hours);
    var name="ouf_recheck_"+UUID.randomUUID().toString().replace("-","");
    admin("create database "+name+" template "+template);
    try {
      var ds=open(name);
      JdbcClient.create(ds).sql("update testclock.shift set distance=interval '0'").update();
      scenario.run(new Site(ds));
    } finally { admin("drop database "+name+" with (force)"); }
  }

  @Test void aChangeOfPeriodicClientsDoesNotRequireAnEarlyRenewal() throws Exception {
    after(1,site->{
      var rotated=new Site(site.ds,"next-i","next-u");
      rotated.registry.publishAndActivate(policy(2,rotated.ingestion,rotated.udp),"test");
      assertThat(rotated.ask().path("state").asText()).isEqualTo("APPROVED");
      assertThat(rotated.grant).isEqualTo(site.grant);
      assertThat(rotated.count("ouf_onboarding.row_control_event where sequence>1")).isZero();
      assertThat(rotated.received()).isZero();
    });
  }

  @Test void rotationKeepsThePeriodicReservationAndTheNextDecision() throws Exception {
    after(25,site->{
      var rotated=new Site(site.ds,"next-i","next-u");
      site.registry.publishAndActivate(policy(2,I,U,rotated.ingestion,rotated.udp),"test");
      rotated.registry.publishAndActivate(policy(3,rotated.ingestion,rotated.udp),"test");
      rotated.recover();
      assertThat(rotated.ask().path("state").asText()).isEqualTo("APPROVED");
      assertThat(rotated.grant).isEqualTo(site.grant);
      assertThat(rotated.decision("AUTHORIZATION").path("allowed").asBoolean()).isTrue();
      assertThat(rotated.count("ouf_onboarding.row_control_event where not allowed")).isZero();
      assertThat(rotated.count("ouf_onboarding.row_control_event where operation='MAPPING_READ' and sequence=2 "
          +"and stream=ouf_onboarding.row_read_stream(bundle_ref,'UDP')")).isOne();
    });
  }

  @Test void aLotStillWaitingAfterTwentyFiveHoursStartsAgainByItself() throws Exception {
    after(25,site->{
      assertThat(site.count("ouf_onboarding.row_live_decision")).as("the day is over").isZero();
      var archive=site.stored("select archive from ouf_onboarding.row_mapping_check");
      site.recover();

      // One new reservation, equal to the first except for its day. Nothing of the approval has been written again.
      assertThat(site.reservations).hasSize(1);
      var first=site.stored("select facts from ouf_onboarding.row_periodic_preflight_issue where sequence_no=1");
      var renewed=site.reservations.getFirst();
      assertThat(instant(renewed,"expiresAt")).isAfter(Instant.now().plus(23,ChronoUnit.HOURS));
      for (var k:List.of("expiresAt","attestationExpiresAt")) renewed.set(k,first.get(k));
      assertThat(renewed).isEqualTo(first);

      var before=System.currentTimeMillis();
      var answer=site.ask();
      assertThat(answer.properties()).extracting(Map.Entry::getKey)
          .containsExactlyInAnyOrder("state","proofRef","validUntil","consentExpiresAt","request");
      assertThat(answer.get("state").textValue()).isEqualTo("APPROVED");
      assertThat(answer.get("request")).isEqualTo(site.question);
      assertThat(answer.get("consentExpiresAt").isNull()).isTrue();
      assertThat(UUID.fromString(answer.get("proofRef").textValue())).isNotEqualTo(uuid(text(site.question,"attestationRef")));
      assertThat(answer.get("validUntil").longValue()).isBetween(before+1000,System.currentTimeMillis()+30000);
      System.out.println("MESSAGGIO recheck "+canonical(answer));

      for (var producer:RowPeriodicControl.Producer.values()) {
        var original=RowPeriodicControl.yes(site.grant,producer);
        var decision=site.decision(producer.name());
        System.out.println("MESSAGGIO decisione "+canonical(decision));
        var from=instant(decision,"effectiveAt");
        var until=instant(decision,"expiresAt");
        assertThat(from).isAfterOrEqualTo(instant(site.grant,"expiresAt"));
        assertThat(until).isAfter(Instant.now().plus(23,ChronoUnit.HOURS)).isBeforeOrEqualTo(from.plus(24,ChronoUnit.HOURS));
        assertThat(decision.remove("consentExpiresAt").isNull()).isTrue();
        for (var k:List.of("effectiveAt","expiresAt")) decision.set(k,original.get(k));
        assertThat(canonical(decision)).isEqualTo(canonical(original)); // What travels: a number has no Java type there.
      }
      System.out.println("MESSAGGIO grant "+canonical(site.grant));
      assertThat(site.stored("select archive from ouf_onboarding.row_mapping_check")).isEqualTo(archive);
      assertThat(site.count("ouf_onboarding.row_periodic_projection")).isOne();
      assertThat(site.count("ouf_onboarding.row_periodic_veto")).isZero();

      // The next round has nothing to do, and a day later it is the turn of the next decisions.
      site.job.run();
      assertThat(site.received()).isZero();
      assertThat(site.reservations).hasSize(1);
    });
  }

  // The client had been replaced before: its revocation is recorded, but it does not close the source.
  @Test void theRevocationOfAReplacedClientDoesNotStopTheReservations() throws Exception {
    after(25,site->{
      site.db.sql("""
          insert into ouf_authorization.row_iam_revocation(event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id,closes)
          values(gen_random_uuid(),'grant',:t,:s,'client-before',1,now(),'iam',false)
          """).param("t",base.key.tenant()).param("s",base.key.source()).update();
      site.recover();
      assertThat(site.reservations).hasSize(1);
      assertThat(site.ask().path("state").asText()).isEqualTo("APPROVED");
      for (var producer:RowPeriodicControl.Producer.values())
        assertThat(site.decision(producer.name()).path("allowed").asBoolean()).isTrue();
    });
  }

  @Test void twoRequestsTogetherGetTheSameAnswerFromOneReservation() throws Exception {
    after(25,site->{
      try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
        for (var asked:pool.invokeAll(Collections.nCopies(4,(Callable<ObjectNode>)site::ask)))
          assertThatThrownBy(asked::get).hasCauseInstanceOf(DomainFailure.class);
        for (var round:pool.invokeAll(Collections.nCopies(4,Executors.callable(site.job::run)))) round.get();
        assertThat(site.received()).as("one decision for each stream").isEqualTo(2);
        assertThat(site.count("ouf_onboarding.row_control_event where renewal")).isEqualTo(2);
        assertThat(site.count("ouf_onboarding.row_periodic_preflight_issue")).isEqualTo(2);
        assertThat(site.reservations).hasSize(1);
        var proofs=new HashSet<String>();
        for (var asked:pool.invokeAll(Collections.nCopies(4,(Callable<ObjectNode>)site::ask))) {
          var answer=asked.get(20,TimeUnit.SECONDS);
          assertThat(answer.get("state").textValue()).isEqualTo("APPROVED");
          proofs.add(answer.get("proofRef").textValue());
        }
        assertThat(proofs).as("each answer is a proof of its own").hasSize(4);
      }
    });
  }

  @ParameterizedTest @ValueSource(strings={"IAM","IAM_REPLACED","SOURCE","WITHDRAWAL","VERSION","PUBLICATION","MODEL","CONSENT","POLICY","CONFLICT"})
  void aClosureDuringTheWaitIsNeverReopened(String cause) throws Exception {
    after(25,site->{
      site.waits();
      String reason=close(site,cause);
      if ("POLICY".equals(cause)) {
        assertThat(site.ask().get("state").textValue()).isEqualTo("REVOKED");
        assertThat(site.count("ouf_onboarding.row_control_event where not allowed")).isEqualTo(1);
      }
      site.closed(reason);
      site.job.run();
      assertThat(site.reservations).as("no new reservation").isEmpty();
      if (!Set.of("CONSENT","CONFLICT").contains(cause))
        assertThat(site.count("ouf_onboarding.row_control_event where renewal")).as("no new decision").isZero();
      verify(site.gateway,never()).check(anyString(),anyString(),anyString(),anyString(),any(),any());
      if ("POLICY".equals(cause)) {
        // The permission comes back in a later policy. The refusal that consumers received stays.
        site.registry.publishAndActivate(policy(3,I,U),"test");
        site.closed("REVOKED");
      }
    });
  }

  private String close(Site site,String cause) {
    var db=site.db;
    Map<String,Object> params=Map.of("s",base.key.source(),"t",base.key.tenant(),"ref",text(site.question.get("scope"),"bundleRef"),
        "client",cause.equals("IAM")?"client-test-u":"client-before");
    switch (cause) {
      // Of a reader of that moment: a later change of client does not open the source again.
      case "IAM","IAM_REPLACED" -> db.sql("""
          insert into ouf_authorization.row_iam_revocation(event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id)
          values(gen_random_uuid(),'grant',:t,:s,:client,1,now(),'iam')
          """).params(params).update();
      case "SOURCE" -> db.sql("update ouf_onboarding.source set status='DISABLED'").update();
      case "VERSION" -> db.sql("update ouf_onboarding.onboarding_version set state='REVOKED'").update();
      case "PUBLICATION" -> db.sql("update ouf_onboarding.published_configuration set active=false").update();
      case "MODEL" -> db.sql("""
          insert into ouf_onboarding.row_model_history(tenant_id,analysis_id,practice_id,version,actor,auth_context,
            event_id,request_hash,material,material_hash)
          select tenant_id,analysis_id,practice_id,version+1,actor,auth_context,gen_random_uuid(),request_hash,material,material_hash
          from ouf_onboarding.row_model_history
          """).update();
      case "POLICY" -> site.registry.publishAndActivate(policy(2,I),"test");
      case "CONFLICT" -> db.sql("""
          insert into ouf_onboarding.row_lot_conflict(lot_key,conflicting_hash)
          select lot_key,outcome_hash from ouf_onboarding.row_lot_outcome
          """).update();
      default -> bypass(site,"CONSENT".equals(cause)
          ?"update ouf_onboarding.approval_decision set consent_until=now()-interval '1 hour'"
          :"insert into ouf_onboarding.row_mapping_withdrawal_outbox(event_id,tenant_id,source_id,scope,sequence,version,effective_at) "
              +"select gen_random_uuid(),tenant_id,source_id,bundle_ref,1,version_id,now() from ouf_onboarding.row_control_event where operation='PUBLISH'");
    }
    return switch (cause) {
      case "PUBLICATION","MODEL" -> "SUPERSEDED";
      case "CONSENT" -> "CONSENT_EXPIRED";
      case "CONFLICT" -> "CONFLICT";
      default -> "REVOKED";
    };
  }

  // Rows that only their own service may write: here the fact matters, not the way to it.
  private static void bypass(Site site,String sql) {
    site.tx.executeWithoutResult(status->{
      site.db.sql("set local session_replication_role=replica").update();
      assertThat(site.db.sql(sql).update()).isOne();
    });
  }

  @Test void whatChangesWhileIngestionAnswersCounts() throws Exception {
    after(25,site->{
      site.recover();
      site.check=answer->{
        close(site,"IAM");
        return answer;
      };
      assertThat(site.ask().get("state").textValue()).isEqualTo("REVOKED");
      site.closed("REVOKED");
    });
    after(25,site->{
      site.recover();
      site.check=answer->answer.put("compatible",false);
      assertThat(site.ask().get("state").textValue()).isEqualTo("VETO");
      site.check=answer->answer;
      site.closed("VETO");
    });
  }

  // A lot stopped before its last row: UDP has nothing to ask, only Ingestion does, and once.
  @Test void theQuestionOfIngestionAloneBringsReservationAndCheck() throws Exception {
    after(25,site->{
      assertThatThrownBy(()->site.decision("ONBOARDING")).isInstanceOf(DomainFailure.class);
      site.job.run();
      var order=inOrder(site.gateway);
      order.verify(site.gateway).deliverPreflight(anyString(),anyString(),any(),any());
      order.verify(site.gateway).check(anyString(),anyString(),eq("INGESTION_RUNTIME"),eq("CHECK"),any(),any());
      assertThat(site.received()).isEqualTo(2);
      for (var producer:List.of("ONBOARDING","AUTHORIZATION"))
        assertThat(site.decision(producer).get("allowed").booleanValue()).as(producer).isTrue();
      site.job.run();
      assertThat(site.reservations).hasSize(1);
      site.checks(1);
      assertThat(site.count("ouf_onboarding.row_periodic_veto")).isZero();
    });
  }

  @Test void aStopAfterTheReservationDoesNotLoseTheCheck() throws Exception {
    after(25,site->{
      assertThatThrownBy(()->site.decision("ONBOARDING")).isInstanceOf(DomainFailure.class);
      site.check=answer->{ throw new AssertionError("stopped"); };
      assertThatThrownBy(site.job::run).isInstanceOf(AssertionError.class).hasMessage("stopped");
      assertThat(site.reservations).hasSize(1);

      var restarted=new Site(site.ds);
      restarted.job.run();
      restarted.checks(0); // The instance that stopped may still be at work.
      restarted.now("check_at");
      restarted.job.run();
      restarted.checks(1);
      assertThat(restarted.reservations).as("already confirmed").isEmpty();

      // Stopped between the confirmation of Ingestion and its record here.
      restarted.now("preflight_at");
      restarted.job.run();
      restarted.checks(2);
      assertThat(restarted.reservations).isEmpty();
      restarted.job.run();
      restarted.checks(2);
    });
  }

  @Test void theCheckIsRepeatedUntilIngestionAnswersAboutWhatWasApproved() throws Exception {
    after(25,site->{
      assertThatThrownBy(()->site.decision("ONBOARDING")).isInstanceOf(DomainFailure.class);
      int asked=0;
      for (UnaryAnswer wrong:List.<UnaryAnswer>of(answer->null,answer->answer.put("attestationRef","ingestion:"+"0".repeat(64)),
          answer->answer.put("compatible",false).put("attestationRef","ingestion:"+"0".repeat(64)),
          answer->answer.put("expiresAt",Instant.now().minusSeconds(1).toString()),
          answer->{ throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null); },
          answer->{ throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null); })) {
        site.check=wrong;
        if (asked>0) site.now("check_at");
        site.job.run();
        site.checks(++asked);
        assertThat(site.count("ouf_onboarding.row_periodic_renewal where check_at>clock_timestamp() and vetoed_at is null"
            +" and check_failures="+asked)).isOne();
      }
      assertThat(site.reservations).hasSize(1);
      site.check=answer->answer.put("compatible",false);
      site.now("check_at");
      site.job.run();
      assertThat(site.count("ouf_onboarding.row_periodic_renewal where check_at is null and vetoed_at is not null")).isOne();
      site.closed("VETO");
    });
  }

  @Test void aClosedApprovalIsNotCheckedAndAnExpiredReservationComesFirst() throws Exception {
    after(25,site->{
      assertThatThrownBy(()->site.decision("ONBOARDING")).isInstanceOf(DomainFailure.class);
      site.check=answer->null;
      site.job.run();
      site.checks(1);
      close(site,"IAM");
      site.now("check_at");
      site.job.run();
      site.checks(1);
      assertThat(site.count("ouf_onboarding.row_periodic_renewal where check_at is null and preflight_at is null")).isOne();
    });
    after(25,site->{
      site.waits();
      site.db.sql("update ouf_onboarding.row_periodic_renewal set preflight_at=null").update();
      site.now("check_at");
      site.job.run();
      site.checks(0);
      site.job.run();
      assertThat(site.reservations).hasSize(1);
      site.checks(1);
    });
  }

  @Test void switchedOffIsAWaitAndNotARefusal() throws Exception {
    after(25,site->{
      var off=new RowPeriodicPreflight(site.db,site.gateway,false,true,true,I,U,base.compiled.profile().gatewayCertificateSha256());
      var recheck=new RowPeriodicRecheck(site.db,site.registry,site.gateway,site.tx,new RowPeriodicProjection(site.db,off),off,I,U);
      for (var producer:RowPeriodicControl.Producer.values())
        assertThatThrownBy(()->recheck.decision(base.key,site.grant,producer))
            .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.status().value()).isEqualTo(503));
      close(site,"IAM");
      assertThat(recheck.decision(base.key,site.grant,RowPeriodicControl.Producer.ONBOARDING).get("allowed").booleanValue()).isFalse();
    });
  }

  @Test void whatCannotBeVerifiedNowIsAWait() throws Exception {
    after(25,site->{
      site.recover();
      site.iam=false;
      site.waits();
      site.job.run();
      site.iam=true;
      assertThat(site.ask().get("state").textValue()).isEqualTo("APPROVED");
      // An answer about something else, or already expired, proves nothing and closes nothing.
      for (UnaryAnswer wrong:List.<UnaryAnswer>of(answer->null,answer->answer.put("attestationRef","ingestion:"+"0".repeat(64)),
          answer->answer.put("expiresAt",Instant.now().minusSeconds(1).toString()),answer->answer.put("expiresAt","domani"),
          answer->answer.put("compatible",false).put("expiresAt","domani"),
          answer->{ throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null); })) {
        site.check=wrong;
        assertThatThrownBy(site::ask).isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.status().value()).isEqualTo(503));
      }
      // A clock finer than the one of Onboarding is still a clock.
      site.check=answer->answer.put("expiresAt",Instant.now().plus(1,ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS)
          .plusNanos(123456789).toString());
      assertThat(site.ask().get("state").textValue()).isEqualTo("APPROVED");
      site.check=answer->answer;
      assertThat(site.ask().get("state").textValue()).isEqualTo("APPROVED");
      // UDP asks about something that was not approved.
      var original=site.question.deepCopy();
      site.question.put("effect","PROMOTE:sha256:"+"0".repeat(64));
      assertThat(site.ask().get("state").textValue()).isEqualTo("CONFLICT");
      site.question.setAll(original);
      site.question.put("candidateHash","sha256:"+"0".repeat(64));
      assertThat(site.ask().get("state").textValue()).isEqualTo("CONTENT_CHANGED");
      site.question.setAll(original);
      assertThat(site.ask().get("state").textValue()).isEqualTo("APPROVED");
      // The installation has been confirmed: there is nothing left to approve about it.
      site.question.put("effect","INSTALL");
      assertThatThrownBy(site::ask).isInstanceOf(DomainFailure.class);
    });
  }

  @Test void theDecisionsOfUdpAreRenewedDuringTheDayWithoutTouchingTheGrant() throws Exception {
    after(1,site->{
      var evidence=new RowPeriodicEvidence(site.db,site.registry,I,U);
      var request=JSON.createObjectNode();
      for (var k:List.of("publicationId","receiptId","dueAt","scopeId","snapshotGeneration","lot","base","commandHash"))
        request.set(k,site.grant.get(k));
      var store=new RowPeriodicProjection(site.db,site.journal);
      Callable<RowPeriodicEvidence.Local> load=()->site.tx.execute(status->evidence.load(base.key,store.reserved(base.key,request)));
      // The revocation of a client replaced before it does not concern who reads today.
      site.db.sql("""
          insert into ouf_authorization.row_iam_revocation(event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id,closes)
          values(gen_random_uuid(),'grant',:t,:s,'client-before',1,now(),'iam',false)
          """).param("t",base.key.tenant()).param("s",base.key.source()).update();
      var before=load.call();
      site.job.run();
      assertThat(site.received()).as("before half of the day nothing is written").isZero();
      site.db.sql("update ouf_onboarding.row_periodic_renewal set renew_at=now()-interval '1 second'").update();
      site.job.run();
      assertThat(site.count("ouf_onboarding.row_control_event where renewal")).isEqualTo(2);
      assertThat(load.call()).as("on its way").isEqualTo(before);
      assertThat(site.received()).isEqualTo(2);
      assertThat(load.call()).as("received").isEqualTo(before);
      assertThat(site.reservations).isEmpty();
    });
  }
}
