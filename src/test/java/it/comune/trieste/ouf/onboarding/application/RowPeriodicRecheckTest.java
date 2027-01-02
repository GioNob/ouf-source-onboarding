package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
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
  private String template(int hours) throws Exception { return template(hours,true); }

  private String template(int hours,boolean read) throws Exception {
    int key=read?hours:-hours;
    var known=templates.get(key);
    if (known!=null) return known;
    var name="ouf_recheck_"+UUID.randomUUID().toString().replace("-","");
    admin("create database "+name);
    templates.put(key,name);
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
    publish(db,new TransactionTemplate(new DataSourceTransactionManager(ds)),Instant.now().minus(hours,ChronoUnit.HOURS),read);
    return name;
  }

  private RowPeriodicProjectionTest fixture() throws Exception {
    var fixture=new RowPeriodicProjectionTest();
    fixture.fixture();
    fixture.grants=this::grantId;
    fixture.policy=policy(1,I,U);
    return fixture;
  }

  private String grantId(String reader) {
    return "periodic-v1:"+base.key.tenant()+":"+(reader.endsWith("-u")?"udp":"ingestion")+":"+READ;
  }

  private PolicyBundle policy(long version,String... readers) {
    var from=Instant.parse("2026-01-01T00:00:00Z");
    var grants=new ArrayList<Grant>();
    for (var reader:readers) {
      String id=grantId(reader);
      boolean second=grants.stream().anyMatch(g->id.equals(g.grantId()));
      grants.add(new Grant(id+(second?":2":""),READ,base.key.tenant(),null,reader,null,from,
          Instant.now().plus(90,ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS),null));
    }
    String candidate="ouf.onboarding.lot-candidate.read",post="ouf.onboarding.lot-grant.request";
    for (String id:readers) {
      String capability=id.endsWith("-u")?candidate:post;
      grants.add(new Grant("call-"+id,capability,base.key.tenant(),null,id,null,from,from.plus(5000,ChronoUnit.DAYS)));
    }
    grants.add(new Grant("other-"+version,READ,base.key.tenant(),null,"somebody",null,from,from.plusSeconds(1),null));
    var services=Set.of(PrincipalContext.ActorType.SERVICE);
    return new PolicyBundle("test",version,from,List.of(new CapabilityDescriptor(READ,"READ",READ,services),
        new CapabilityDescriptor(candidate,"READ",candidate,services),new CapabilityDescriptor(post,"COMMAND",post,services)),grants);
  }

  private PolicyBundle denied(String client) {
    var policy=policy(2,I,U);
    var grants=new ArrayList<>(policy.grants());
    var constraints=new GrantConstraints("DENY",null,"published-configuration",base.key.source(),
        Map.of("sourceRef",base.key.source()),null,null,null,null,null);
    grants.add(new Grant("deny",READ,base.key.tenant(),null,client,null,policy.publishedAt(),
        policy.publishedAt().plus(5000,ChronoUnit.DAYS),constraints));
    return new PolicyBundle("test",2,policy.publishedAt(),policy.capabilities(),grants);
  }

  private Profile profile() {
    return new Profile("test-o",base.compiled.profile().gatewayCertificateSha256(),"test.fetch",Instant.now().plus(30,ChronoUnit.DAYS));
  }

  /** Everything up to the grant of the first lot, as it is written during the first day. */
  private void publish(JdbcClient db,TransactionTemplate tx,Instant then,boolean read) throws Exception {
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
    base.seedAuthorities(db,params,frozen,mock(AuthorizationPolicyRegistry.class,RETURNS_DEEP_STUBS),control,read);
    if (!read) return;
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
          sequence_no,lot_id,run_id,request_hash,request_body,skipped,head_query_hash)
        values(:p,:t,:s,cast(:due as timestamptz),:h,:k,1,:n,:lot,:run,:rh,:r,0,:head)
        """).param("p",pub).param("t",base.key.tenant()).param("s",base.key.source()).param("due",text(issued,"dueAt"))
        .param("h",base.key.scopeHash()).param("k",RowPeriodicSlot.partition(issued.get("lot")))
        .param("n",counter(issued.get("lot"),"sequenceNo",1)).param("lot",slot.lotId()).param("run",slot.ingestionRunId())
        .param("rh",hash(issued)).param("r",canonical(issued)).param("head",hash(headQuery(issued.get("lot")))).update();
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
    return new RowPeriodicPreflight(db,gateway,true,true,true,base.compiled.profile().gatewayCertificateSha256());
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
      this(ds,ingestion,udp,profile(),"fixture");
    }

    Site(DriverManagerDataSource ds,String ingestion,String udp,Profile installed,String binding) {
      this.ingestion=ingestion;
      this.udp=udp;
      this.ds=ds;
      db=JdbcClient.create(ds);
      tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
      var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
      registry=spy(new AuthorizationPolicyRegistry(db,mapper,new CanonicalHash(mapper)));
      var owner=mock(RowAuthority.class);
      when(owner.periodicPrincipal(anyString(),anyString(),anyString(),anyString())).thenAnswer(call->{
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        if (!iam) throw new SecurityException("IAM");
        return actor(call.getArgument(3),READ);
      });
      when(owner.read(any(),anyString(),anyString())).thenAnswer(call->new RowAuthority.ReadProof(
          grantId(call.<PrincipalContext>getArgument(0).servicePrincipalId()),registry.active().orElseThrow().version(),
          Instant.now().plus(30,ChronoUnit.DAYS)));
      ReflectionTestUtils.setField(registry,"rowOwner",owner);
      ReflectionTestUtils.setField(registry,"ingestionClient",ingestion);
      ReflectionTestUtils.setField(registry,"udpClient",udp);
      when(gateway.preflightRoute(anyString(),anyString())).thenReturn(new RowControlGateway.PreflightRoute(installed,binding));
      doAnswer(call->{
        reservations.add(call.<ObjectNode>getArgument(2).deepCopy());
        return null;
      }).when(gateway).deliverPreflight(anyString(),anyString(),any(),any());
      when(gateway.check(anyString(),anyString(),eq("INGESTION_RUNTIME"),eq("CHECK"),any(),any())).thenAnswer(call->{
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        var archive=stored("select archive from ouf_onboarding.row_mapping_check where generation=0");
        assertThat(call.<ObjectNode>getArgument(4).get("evidence").has("attestations")).isFalse();
        return check.of(((ObjectNode)archive.at("/attestations/0")).put("expiresAt",
            Instant.now().plus(24,ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS).toString()));
      });
      when(gateway.check(anyString(),anyString(),eq("UDP"),eq("CHECK"),any(),any())).thenAnswer(call->{
        var archive=stored("select archive from ouf_onboarding.row_mapping_check where generation=0");
        return ((ObjectNode)archive.at("/attestations/1")).put("expiresAt",
            Instant.now().plus(24,ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS).toString());
      });
      journal=new RowPeriodicPreflight(db,gateway,true,true,true,installed.gatewayCertificateSha256());
      if (!binding.equals("fixture")) ReflectionTestUtils.setField(journal,"installation",2L);
      var store=new RowPeriodicProjection(db,journal);
      var recheck=new RowPeriodicRecheck(db,registry,gateway,tx,store,journal);
      access=new CsvExecutionAccess(db,registry,Optional.of(gateway));
      access.transactions=tx;
      access.periodic=recheck;
      var owners=new RowPeriodicOwners(new RowPeriodicEvidence(db,registry),gateway,tx,Optional.of(store),"test-semantic",
          true,LIVE,"iam","test.revoke",base.compiled.profile().gatewayCertificateSha256()).with(recheck);
      decisions=new RowIngestionDecision(db,ingestion,Optional.empty(),Optional.empty(),true,true);
      ReflectionTestUtils.setField(decisions,"periodic",owners);
      job=new RowPeriodicRenewal(db,tx,registry,journal,recheck);
      grant=store.current(base.key).orElse(null);
      if (grant==null) { question=null; return; }
      var archive=stored("select archive from ouf_onboarding.row_mapping_check where generation=0");
      var mapping=stored("select artifact from ouf_onboarding.row_mapping_bundle");
      question=JSON.createObjectNode().put("contract","ouf.lot-recheck.v1").put("effect","PROMOTE:"
          +db.sql("select outcome_hash from ouf_onboarding.row_lot_outcome").query(String.class).optional().orElse("none"))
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
      if (count("ouf_authorization.row_iam_revocation where principal='client-test-u'")>0)
        assertThatThrownBy(this::ask).isInstanceOf(SecurityException.class);
      else assertThat(ask()).isEqualTo(JSON.createObjectNode().put("state",reason).set("request",question));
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
      assertThat(received()).isEqualTo(3);
    }

    void checks(int times) { verify(gateway,times(times)).check(anyString(),anyString(),eq("INGESTION_RUNTIME"),eq("CHECK"),any(),any()); }

    void now(String cycle) {
      db.sql("update ouf_onboarding.row_periodic_renewal set "+cycle+"=clock_timestamp()-interval '1 second'").update();
    }

    int count(String from) { return db.sql("select count(*) from "+from).query(Integer.class).single(); }
  }

  // Instant.now() can be moved by a test, and the owners must live in the same day as the rest.
  private static final Clock LIVE=new Clock() {
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return Instant.now(); }
  };

  private interface UnaryAnswer { ObjectNode of(ObjectNode answer) throws Exception; }
  private interface Scenario { void run(Site site) throws Exception; }

  private void after(int hours,Scenario scenario) throws Exception {
    after(hours,true,scenario);
  }

  private void after(int hours,boolean read,Scenario scenario) throws Exception {
    var template=template(hours,read);
    var name="ouf_recheck_"+UUID.randomUUID().toString().replace("-","");
    admin("create database "+name+" template "+template);
    try {
      var ds=open(name);
      JdbcClient.create(ds).sql("update testclock.shift set distance=interval '0'").update();
      scenario.run(new Site(ds));
    } finally { admin("drop database "+name+" with (force)"); }
  }

  @Test void consentEndsAtMidnightEvenWithTwoDaysWithoutUdp() throws Exception {
    journey(100,(site,peer,hour)->{
      var midnight=Instant.now().plus(2,ChronoUnit.DAYS).truncatedTo(ChronoUnit.DAYS);
      bypass(site,"update ouf_onboarding.approval_decision set consent_until='"+midnight+"'");
      long end=Duration.between(Instant.now(),midnight).toHours()+1;
      hour.accept(12);
      site.job.run();
      assertThat(site.count("ouf_onboarding.row_control_event where renewal")).isEqualTo(2);
      assertThat(site.count("ouf_onboarding.row_control_event where allowed and fresh_until>'"+midnight+"'")).isZero();
      hour.accept(end);
      site.iam=false;
      site.job.run();
      var offline=mock(RowDelivery.Channel.class,CALLS_REAL_METHODS);
      when(offline.fingerprint(any(),any())).thenReturn(hash(site.grant));
      when(offline.exchange(any(),any(),anyBoolean())).thenThrow(new RowDelivery.Transient(0));
      assertThat(new RowDelivery(site.db).step("UDP",offline)).isTrue();
      assertThat(site.count("ouf_onboarding.row_periodic_lifecycle where state='WITHDRAWING'")).isOne();
      hour.accept(end+48);
      var resumed=new Site(site.ds);
      resumed.job.run();
      var receipts=new RowDeliveryTest.Peer() {
        @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
          if(lookup) return JSON.createObjectNode().put("eventId",text(body,"eventId")).put("bodyHash",hash(body)).put("status","ABSENT");
          assertThat(body.has("operation")).isFalse();
          return JSON.createObjectNode().put("eventId",text(body,"eventId")).put("bodyHash",hash(body))
              .put("receiptRef","receipt:"+recipient).put("duplicate",false);
        }
      };
      for(var target:List.of("UDP","INGESTION_RUNTIME")) new RowDelivery(site.db).step(target,receipts);
      assertThat(site.count("ouf_onboarding.row_periodic_lifecycle where state='WITHDRAWN'")).isOne();
      assertThat(site.count("ouf_onboarding.row_mapping_withdrawal_outbox")).isOne();
      assertThat(site.count("ouf_onboarding.row_control_event where allowed and effective_at>='"+midnight+"'")).isZero();
    });
  }

  @Test void fiftySupersededModelsCannotOccupyTheTwoFollowingBatches() throws Exception {
    after(25,site->{
      close(site,"MODEL");
      assertThat(site.count("ouf_onboarding.row_periodic_stopped")).isOne();
      // Scale the lifecycle projection only. Exercise the same selection, ordering and limit as the worker.
      site.db.sql("alter view ouf_onboarding.row_periodic_lifecycle rename to original_cycle").update();
      site.db.sql("""
          create table ouf_onboarding.row_periodic_lifecycle as
          select ('00000000-0000-0000-0000-'||lpad(n::text,12,'0'))::uuid publication_id,
            tenant_id,source_id,scope_hash,installation,case when n<=50 then state else 'ACTIVE' end state,
            case when n<=50 then closed end closed
          from ouf_onboarding.original_cycle cross join generate_series(1,150) n
          """).update();
      site.db.sql("alter table ouf_onboarding.row_periodic_renewal rename to original_schedule").update();
      site.db.sql("""
          create table ouf_onboarding.row_periodic_renewal as
          select publication_id,now()-interval '1 hour' renew_at,bundle_id renew_bundle,version renew_version,
            null::timestamptz vetoed_at from ouf_onboarding.row_periodic_lifecycle
            cross join ouf_authorization.active_policy_bundle
          """).update();
      var seen=new HashSet<UUID>();
      for(int pass=0;pass<2;pass++) {
        List<?> selected=ReflectionTestUtils.invokeMethod(site.job,"decisions");
        assertThat(selected).hasSize(50);
        for(var item:selected) {
          UUID id=(UUID)ReflectionTestUtils.getField(item,"publication");
          assertThat(seen.add(id)).isTrue();
          assertThat(id.getLeastSignificantBits()).isGreaterThan(0x50L);
          site.db.sql("update ouf_onboarding.row_periodic_renewal set renew_at=now()+interval '1 hour' where publication_id=:p")
              .param("p",id).update();
        }
      }
      assertThat(seen).hasSize(100);
    });
  }

  @Test void aCrashBetweenCheckAndActivationLeavesOnlyOneGenerationEligible() throws Exception {
    after(25,site->{
      site.db.sql("""
          insert into ouf_onboarding.row_mapping_check(challenge_id,generation,candidate_hash,archive,publication_id)
          select challenge_id,generation+1,candidate_hash,'{}',publication_id from ouf_onboarding.row_mapping_check
          """).update();
      site.job.run();
      assertThat(site.reservations).hasSize(1);
      assertThat(site.received()).isEqualTo(3);
      assertThat(site.count("ouf_onboarding.row_periodic_lifecycle")).isOne();
    });
  }

  @Test void aFreshDecisionCannotTakeBackANumberAfterPolicyConfirmation() throws Exception {
    after(1,site->{
      site.db.sql("""
          update ouf_onboarding.row_control_delivery d set state='PAUSED',attempts=1,first_at=now(),due_at=now(),reason='LOOKUP_REQUIRED',
            ack_at=null,receipt_ref=null,duplicate=null,body_hash=null
          from ouf_onboarding.row_control_event e where e.event_id=d.event_id and d.recipient='UDP'
            and e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP')
          """).update();
      var peer=new Consumers();
      peer.received.put("UDP",new ArrayList<>(site.db.sql("""
          select e.* from ouf_onboarding.row_control_event e join ouf_onboarding.row_control_delivery d using(event_id)
          where d.recipient='UDP' and d.state='ACK'
          """).query((r,n)->RowDelivery.control(r)).list()));
      site.registry.publishAndActivate(policy(2,I,U),"test");
      assertThat(new RowDelivery(site.db).step("UDP",peer)).isTrue();
      assertThat(site.count("ouf_onboarding.row_control_delivery where absent_at is not null")).isOne();
      new Site(site.ds).job.run();
      assertThat(site.count("ouf_onboarding.row_control_event where renewal and wire_sequence=1")).isOne();
      var delivery=new RowDelivery(site.db);
      for(int n=0;n<4;n++) delivery.step("UDP",peer);
      assertThat(peer.all("UDP").stream().filter(body->text(body,"scope").endsWith("\"UDP\"]"))).hasSize(1);
      assertThat(site.count("ouf_onboarding.row_control_delivery where absent_at is not null and state='BLOCKED'")).isOne();
    });
  }

  @Test void policyShorteningUpdatesBothReadersBeforeTheScheduledCheck() throws Exception {
    after(1,site->{
      site.job.run();
      var end=Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.MICROS);
      var p=policy(2,I,U);
      var grants=p.grants().stream().map(g->!READ.equals(g.capabilityId()) || !g.grantId().startsWith("periodic-v1:")?g:
          new Grant(g.grantId(),g.capabilityId(),g.tenantId(),null,g.servicePrincipalId(),null,g.validFrom(),end)).toList();
      site.registry.publishAndActivate(new PolicyBundle(p.bundleId(),2,p.publishedAt(),p.capabilities(),grants),"test");
      site.job.run();
      assertThat(site.db.sql("select fresh_until from ouf_onboarding.row_control_event where renewal and operation='MAPPING_READ'")
          .query((r,n)->r.getTimestamp(1).toInstant()).list()).containsExactly(end,end);
    });
  }

  @ParameterizedTest @ValueSource(strings={I,U})
  void removingTheLastSlotIsNotAnIamOutage(String remaining) throws Exception {
    after(1,site->{
      site.job.run();
      site.registry.publishAndActivate(policy(2,remaining),"test");
      site.job.run();
      assertThat(site.count("ouf_onboarding.row_control_event where operation='MAPPING_READ' and not allowed")).isOne();
    });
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

  @ParameterizedTest @ValueSource(strings={"third","client-test"})
  void onlyThePolicyCanRotateTheCaller(String last) throws Exception {
    after(25,site->{
      site.recover();
      var rotated=new Site(site.ds,"next-i","next-u");
      for(var name:List.of("next",last)) {
        String i=name+"-i",u=name+"-u";
        rotated.registry.publishAndActivate(policy(name.equals("next")?2:3,i,u),"test");
        for(var replica:List.of(site,rotated)) {
          var allowed=replica.access.recheck(replica.actor(u,"ouf.onboarding.lot-candidate.read"),site.question.deepCopy());
          assertThat(allowed.path("state").asText()).isEqualTo("APPROVED");
          assertThat(replica.decisions.answer(replica.actor(i,"ouf.onboarding.ingestion-decision.read"),"ONBOARDING",
              base.key.scopeHash(),base.key.source(),true).path("allowed").asBoolean()).isTrue();
          String out=name.equals("next")?U:"next-u";
          String previous=name.equals("next")?I:"next-i";
          assertThatThrownBy(()->replica.decisions.answer(replica.actor(previous,"ouf.onboarding.ingestion-decision.read"),
              "ONBOARDING",base.key.scopeHash(),base.key.source(),true)).isInstanceOf(SecurityException.class);
          assertThatThrownBy(()->replica.access.recheck(replica.actor(out,"ouf.onboarding.lot-candidate.read"),
              site.question.deepCopy())).isInstanceOf(SecurityException.class);
        }
      }
    });
  }

  private org.springframework.context.annotation.AnnotationConfigApplicationContext owners(Site site) {
    var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext();
    org.springframework.test.context.support.TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
        "ouf.onboarding.row-control.enabled=true","ouf.onboarding.row-control.periodic-enabled=true",
        "ouf.authorization.row-control.periodic-enabled=true","ouf.onboarding.row-control.issuer=issuer",
        "ouf.onboarding.row-control.audience=audience","ouf.authorization.row-control.revocation-client=iam",
        "ouf.authorization.row-control.revocation-scope=test.revoke");
    context.registerBean(JdbcClient.class,()->site.db);
    context.registerBean(com.fasterxml.jackson.databind.ObjectMapper.class,()->new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
    context.registerBean(CanonicalHash.class);
    context.register(AuthorizationPolicyRegistry.class,CsvExecutionRule.class);
    var scanner=new org.springframework.context.annotation.ClassPathBeanDefinitionScanner(context,false);
    scanner.addIncludeFilter(new org.springframework.core.type.filter.RegexPatternTypeFilter(
        java.util.regex.Pattern.compile(".*[.](CsvDraftRule|CsvRowAuthority|PeriodicRowAuthority)")));
    scanner.scan(AuthorizationPolicyRegistry.class.getPackageName());
    context.refresh();
    return context;
  }

  @Test void firstReadAfterThirtyHoursAndRevocationByTheRealOwner() throws Exception {
    after(30,false,site->{
      assertThat(site.count("ouf_onboarding.row_control_event where operation='MAPPING_READ'")).isZero();
      try(var context=owners(site)) {
        var registry=context.getBean(AuthorizationPolicyRegistry.class);
        assertThat(context.getBean(RowAuthority.class).getClass().getSimpleName()).isEqualTo("PeriodicRowAuthority");
        var store=new RowPeriodicProjection(site.db,site.journal);
        var recheck=new RowPeriodicRecheck(site.db,registry,site.gateway,site.tx,store,site.journal);
        var worker=new RowPeriodicRenewal(site.db,site.tx,registry,site.journal,recheck);
        worker.run();
        site.received();
        assertThat(site.count("ouf_onboarding.row_control_event where operation='MAPPING_READ' and sequence=1 and not renewal")).isEqualTo(2);
        var frozen=site.journal.read(base.key.tenant(),base.key.source(),base.compiled.slot().publicationId());
        request=base.bound(base.first,frozen);
        consumers(site);
        var authority=new RowPeriodicOwners(new RowPeriodicEvidence(site.db,registry),site.gateway,site.tx,
            Optional.of(store),"test-semantic",true,LIVE,"iam","test.revoke",profile().gatewayCertificateSha256()).with(recheck);
        var pair=authority.issue(site.actor(I,"ouf.onboarding.lot-grant.request"),base.key.source(),request);
        assertThat(pair.path("grant").path("snapshotGeneration").asLong()).isOne();
        registry.publishAndActivate(policy(2,"next-i","next-u"),"test");
        var sender=site.actor("iam","test.revoke");
        complete(site,new Consumers(),pair.required("grant").required("lot"));
        var next=new Site(site.ds);
        successor(next);
        for(var client:List.of(U,"next-u")) {
          var event=new RowAuthority.Revocation(UUID.randomUUID(),grantId(client),base.key.tenant(),base.key.source(),
              client,client.equals(U)?1:2,Instant.now().truncatedTo(ChronoUnit.MICROS));
          site.tx.executeWithoutResult(status->{ registry.revokeMapping(sender,event); registry.revokeMapping(sender,event); });
          assertThat(site.count("ouf_authorization.row_iam_revocation where closes")).isEqualTo(client.equals(U)?0:1);
          if(client.equals(U)) {
            site.now("renew_at");
            worker.run();
            site.received();
            ObjectNode following=null;
            for(int n=0;n<4 && following==null;n++) {
              try { following=authority.issue(site.actor("next-i","ouf.onboarding.lot-grant.request"),base.key.source(),request); }
              catch(DomainFailure wait) {
                assertThat(wait.status().value()).isEqualTo(503);
                worker.run();
                site.received();
              }
            }
            assertThat(following).isNotNull();
            assertThat(following.at("/grant/snapshotGeneration").asLong()).isEqualTo(2);
            assertThat(site.count("ouf_onboarding.row_periodic_stopped")).isZero();
          }
        }
        assertThat(site.count("ouf_onboarding.row_periodic_stopped")).isOne();
      }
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

  @Test void twoRequestsTogetherGetTheSameAnswerFromOneReservation() throws Exception {
    after(25,site->{
      try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
        for (var asked:pool.invokeAll(Collections.nCopies(4,(Callable<ObjectNode>)site::ask)))
          assertThatThrownBy(asked::get).hasCauseInstanceOf(DomainFailure.class);
        for (var round:pool.invokeAll(Collections.nCopies(4,Executors.callable(site.job::run)))) round.get();
        assertThat(site.received()).as("PUBLISH twice, UDP read once").isEqualTo(3);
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
      if ("CONFLICT".equals(cause)) {
        // Two receipts of one lot disagree: no further lot, but what the person approved stays visible.
        assertThat(site.count("ouf_onboarding.row_control_event where renewal")).isEqualTo(2);
        assertThat(site.count("ouf_onboarding.row_periodic_stopped")).isZero();
        assertThat(site.count("ouf_onboarding.row_mapping_withdrawal_outbox")).isZero();
        close(site,"IAM_REPLACED");
        site.closed("REVOKED");
        site.job.run();
        assertThat(site.count("ouf_onboarding.row_periodic_lifecycle where state='WITHDRAWING'")).isOne();
        assertThat(site.count("ouf_onboarding.row_mapping_withdrawal_outbox")).isOne();
        assertThat(site.reservations).isEmpty();
      } else assertThat(site.count("ouf_onboarding.row_control_event where renewal")).as("no new decision").isZero();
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
      case "POLICY" -> site.registry.publishAndActivate(denied(U),"test");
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
      assertThatThrownBy(site::ask).isInstanceOf(SecurityException.class);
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
      assertThat(site.received()).isEqualTo(3);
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

  private void consumers(Site site) {
    var permission=mock(AuthorizationDecision.class);
    when(permission.allowed()).thenReturn(true);
    doReturn(permission).when(site.registry).authorizeActive(any(),any(),eq("ouf.onboarding.lot-grant.request"),eq("COMMAND"),any());
    when(site.gateway.periodicBinding(anyString(),anyString(),anyString())).thenAnswer(call->call.getArgument(2));
    when(site.gateway.periodicRead(anyString(),anyString(),anyString(),anyString(),any(),any(),any())).thenAnswer(call->{
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      var query=call.<ObjectNode>getArgument(4);
      var result="HEAD".equals(call.getArgument(3))?(ObjectNode)request.get("base"):query.deepCopy().put("state","INSTALLED");
      return new RowControlGateway.Probe(result,call.<java.util.function.LongSupplier>getArgument(5).getAsLong());
    });
  }

  private ObjectNode issue(Site site) {
    return site.decisions.periodicGrant(site.actor(I,"ouf.onboarding.lot-grant.request"),base.key.source(),request);
  }

  private void successor(Site site) {
    bypass(site,"update ouf_onboarding.api_conversation_cadence set run_id='"+site.grant.at("/lot/ingestionRunId").asText()
        +"',confirmed_position_ref='api-position:"+site.grant.path("scopeId").asText()+"/2'");
    nextRequest(site,site.grant,2);
  }

  @ParameterizedTest @ValueSource(strings={"IAM","POLICY","VETO","INSTALLED","HEAD"})
  void replayReturnsOnlyTheOriginalAndRefusalSurvivesRestart(String cause) throws Exception {
    for (boolean renewed:List.of(false,true)) after(25,site->{
      if (renewed) site.recover();
      var issued=site.stored("select pair from ouf_onboarding.row_periodic_projection");
      var original=site.stored("select request_body from ouf_onboarding.row_periodic_slot");
      consumers(site);
      request=original;
      assertThat(instant(site.grant,"expiresAt")).isBefore(Instant.now());
      assertThat(canonical(issue(site))).isEqualTo(canonical(issued));
      String reason;
      if ("VETO".equals(cause)) {
        new RowPeriodicStanding(site.db,site.registry,site.journal).veto(uuid(text(site.grant,"publicationId")));
        reason="VETO";
      } else if (Set.of("INSTALLED","HEAD").contains(cause)) {
        var query=JSON.createObjectNode();
        if ("HEAD".equals(cause)) {
          query.set("scope",site.grant.get("scope"));
          query.set("partitionKey",site.grant.at("/lot/partitionKey"));
        } else {
          for (String k:List.of("tenant","sourceId","bundleRef")) query.set(k,site.grant.at("/scope/"+k));
          query.set("candidateHash",site.grant.get("candidateHash"));
          query.set("attestationRef",site.grant.at("/attestationRefs/UDP"));
        }
        site.tx.executeWithoutResult(status->new RowPeriodicEvidence(site.db,site.registry)
            .invalidate(base.key,"ONBOARDING",cause,hash(query)));
        reason="VETO";
      } else reason=close(site,cause);
      site.closed(reason);
      var restarted=new Site(site.ds);
      consumers(restarted);
      restarted.iam=false;
      restarted.job.run();
      restarted.closed(reason);
      assertThat(canonical(issue(restarted))).isEqualTo(canonical(issued));
      request=original.deepCopy().put("scopeId",UUID.randomUUID().toString());
      assertThatThrownBy(()->issue(restarted)).isInstanceOfSatisfying(DomainFailure.class,
          f->assertThat(f.status().value()).isEqualTo(409));
      successor(restarted);
      assertThatThrownBy(()->issue(restarted)).isInstanceOf(SecurityException.class);
      assertThat(site.count("ouf_onboarding.row_periodic_projection")).isOne();
      restarted.checks(0);
    });
  }

  @Test void refusalOnALiveGrantIsReturnedByTheFirstGetAndNotByReplay() throws Exception {
    after(1,site->{
      consumers(site);
      request=site.stored("select request_body from ouf_onboarding.row_periodic_slot");
      var original=site.stored("select pair from ouf_onboarding.row_periodic_projection");
      assertThat(instant(site.grant,"expiresAt")).isAfter(Instant.now());
      site.registry.publishAndActivate(denied(I),"test");
      assertThat(site.decision("ONBOARDING").path("allowed").booleanValue()).isFalse();
      assertThat(canonical(issue(site))).isEqualTo(canonical(original));
      var restarted=new Site(site.ds);
      restarted.closed("REVOKED");
      assertThat(site.count("ouf_onboarding.row_control_event where not allowed")).isOne();
    });
  }

  @ParameterizedTest @ValueSource(strings={"UDP","INGESTION_RUNTIME"})
  void absentReusesTheNumberOnlyForTheMissingRecipient(String missing) throws Exception {
    after(25,site->{
      site.job.run();
      assertThat(site.db.sql("""
          update ouf_onboarding.row_control_delivery d set state='BLOCKED',absent_at=now(),reason='SUPERSEDED_ABSENT'
          from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.renewal
            and e.operation='PUBLISH' and d.recipient=:recipient
          """).param("recipient",missing).update()).isOne();
      assertThat(site.received()).isEqualTo(2);
      site.now("renew_at");
      new Site(site.ds).job.run();
      for (String recipient:List.of("UDP","INGESTION_RUNTIME")) {
        var sent=site.db.sql("""
            select * from ouf_onboarding.row_control_event where operation='PUBLISH' and sequence=3
            """).query((r,n)->"UDP".equals(recipient)?RowDelivery.udpControl(r):RowDelivery.ingestionControl(r)).single();
        assertThat(sent.get("sequence").intValue()).isEqualTo(recipient.equals(missing)?2:3);
      }
    });
  }

  @ParameterizedTest @ValueSource(strings={"PUBLISH","MAPPING_READ"})
  void everyRenewalNeedsItsIngestionReceipt(String lost) throws Exception {
    after(25,site->{
      successor(site);
      consumers(site);
      site.job.run();
      var wire=new HashMap<String,ObjectNode>();
      var peer=new RowDeliveryTest.Peer() {
        @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
          var receipt=super.exchange(body,recipient,lookup);
          if (!lookup && "INGESTION_RUNTIME".equals(recipient)) {
            assertThat(wire.put(text(body,"producer"),body.deepCopy())).isNull();
            if (lost.equals(text(body,"operation"))) throw new RowDelivery.Transient(120);
          }
          return receipt;
        }
      };
      var queue=new RowDelivery(site.db);
      for (int n=0;n<2;n++) assertThat(queue.step("UDP",peer)).isTrue();
      assertThatThrownBy(()->issue(site)).isInstanceOf(DomainFailure.class);
      assertThat(queue.step("UDP",peer)).isTrue();
      for (int n=0;n<2;n++) assertThat(queue.step("INGESTION_RUNTIME",peer)).isTrue();
      assertThat(queue.step("INGESTION_RUNTIME",peer)).isFalse();
      var restarted=new Site(site.ds);
      consumers(restarted);
      assertThatThrownBy(()->issue(restarted)).isInstanceOfSatisfying(DomainFailure.class,
          f->assertThat(f.status().value()).isEqualTo(503));
      assertThat(site.count("ouf_onboarding.row_periodic_projection")).isOne();
      assertThat(site.db.sql("""
          update ouf_onboarding.row_control_delivery set due_at=now()
          where recipient='INGESTION_RUNTIME' and state='PAUSED'
          """).update()).isOne();
      assertThat(new RowDelivery(site.db).step("INGESTION_RUNTIME",peer)).isTrue();
      assertThat(peer.lookups).isOne();
      var grant=issue(restarted).required("grant");
      for (String producer:List.of("ONBOARDING","AUTHORIZATION")) {
        var history=grant.at("/events/"+producer);
        assertThat(history.size()).isOne();
        assertThat(history.get(0).required("sequence").asLong()).isEqualTo(2);
        var sent=wire.get(producer);
        for (String field:List.of("eventId","sequence","tenant","sourceId","effectiveAt"))
          assertThat(canonical(history.get(0).required(field))).isEqualTo(canonical(sent.required(field)));
        assertThat(history.get(0).required("version").longValue()).isEqualTo(sent.required("authorityVersion").longValue());
        assertThat(history.get(0).required("scope")).isEqualTo(grant.required("scope"));
        assertThat(history.get(0).required("revoked").booleanValue()).isFalse();
      }
    });
  }

  @ParameterizedTest @ValueSource(strings={"IAM","WITHDRAWAL","VETO"})
  void aStoppedInstallationStaysBlocked(String cause) throws Exception {
    after(1,site->{
      site.db.sql("""
          update ouf_onboarding.row_lot_delivery set state='BLOCKED',ack_at=null,receipt_ref=null,duplicate=null,
            reason='INVALID',due_at=now()
          """).update();
      if ("VETO".equals(cause))
        new RowPeriodicStanding(site.db,site.registry,site.journal).veto(uuid(text(site.grant,"publicationId")));
      else close(site,cause);
      var peer=new RowDeliveryTest.Peer();
      assertThat(new RowDelivery(site.db,true).step("UDP",peer)).isFalse();
      assertThat(site.count("ouf_onboarding.row_lot_delivery where state='BLOCKED'")).isOne();
      assertThat(peer.sends+peer.lookups).isZero();
    });
  }

  private void nextRequest(Site site,ObjectNode grant,long generation) {
    var prior=grant.required("lot");
    var head=JSON.createObjectNode();
    for(var k:List.of("scope","partitionKey","sequenceNo","lotId","ingestionRunId")) head.set(k,prior.required(k));
    var outcome=RowPeriodicEvidence.outcome(site.db,prior).orElseThrow();
    head.put("outcomeHash",outcome).put("visibleHash",hash(JSON.createArrayNode().add("visible").add(outcome)));
    long period=site.db.sql("select poll_seconds from ouf_onboarding.api_conversation_cadence").query(Long.class).single();
    var next=new Reservation(uuid(text(grant,"publicationId")),uuid(text(grant,"receiptId")),
        instant(grant,"dueAt").plusSeconds(period*Math.max(1,86400/period)).toString(),uuid(text(grant,"scopeId")),generation,
        UUID.randomUUID(),UUID.randomUUID(),head);
    request=RowPeriodicGrant.request(next,prior.get("scope"),prior.get("bundleHash"),prior.get("revision"));
  }

  @ParameterizedTest @ValueSource(ints={25,49,71})
  void aNewLotAfterTheFirstDayHasItsOwnProof(int hours) throws Exception {
    after(hours,site->{
      var original=site.stored("select archive from ouf_onboarding.row_mapping_check");
      successor(site);
      consumers(site);
      assertThatThrownBy(()->issue(site)).isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.status().value()).isEqualTo(503));
      var replica=new Site(site.ds);
      consumers(replica);
      replica.job.run();
      replica.received();
      ObjectNode pair=null;
      for(int pass=0;pass<4 && pair==null;pass++) {
        try { pair=issue(replica); }
        catch(DomainFailure wait) {
          assertThat(wait.status().value()).isEqualTo(503);
          replica.job.run();
          replica.received();
        }
      }
      assertThat(pair).isNotNull();
      var grant=pair.required("grant");
      assertThat(instant(grant,"expiresAt")).isAfter(Instant.now());
      assertThat(grant.required("publicationId")).isEqualTo(site.grant.required("publicationId"));
      assertThat(grant.required("attestationRefs")).isEqualTo(site.grant.required("attestationRefs"));
      assertThat(site.stored("select archive from ouf_onboarding.row_mapping_check")).isEqualTo(original);
      assertThat(site.count("ouf_onboarding.row_periodic_projection")).isEqualTo(2);
      assertThat(canonical(issue(site))).isEqualTo(canonical(pair));
      for(var p:RowPeriodicControl.Producer.values())
        assertThat(canonical(site.decision(p.name()))).isEqualTo(canonical(RowPeriodicControl.yes(grant,p)));
      verify(replica.gateway,times(2)).check(anyString(),anyString(),eq("UDP"),eq("CHECK"),any(),any());

      // Two daily slots queued during the outage. Finish the second, then ask for the third on the same publication.
      if (hours>=49) {
        var second=site.stored("select pair from ouf_onboarding.row_periodic_current");
        var lot=second.at("/grant/lot");
        var event=JSON.createObjectNode().put("status","COMPLETE");
        event.set("lot",lot);
        event.put("outcomeHash",hash(event));
        site.db.sql("""
            insert into ouf_onboarding.row_lot_outcome(lot_key,bundle_ref,lot_id,outcome_hash,receipt_id,artifact)
            values(:key,:ref,:id,:hash,gen_random_uuid(),:body)
            """).param("key",LotOutcome.key(lot)).param("ref",text(lot.get("scope"),"bundleRef"))
            .param("id",uuid(text(lot,"lotId"))).param("hash",text(event,"outcomeHash")).param("body",canonical(event)).update();
        nextRequest(site,(ObjectNode)second.required("grant"),3);
        assertThat(issue(site).at("/grant/snapshotGeneration").longValue()).isEqualTo(3);
        assertThat(site.count("ouf_onboarding.row_periodic_projection")).isEqualTo(3);
        assertThat(site.count("ouf_onboarding.row_periodic_attestation")).isEqualTo(2);
        verify(site.gateway).check(anyString(),anyString(),eq("UDP"),eq("CHECK"),any(),any());
      }
    });
  }

  @ParameterizedTest @ValueSource(strings={"CONSENT","POLICY"})
  void aClosureBeforeTheNextLotStopsBothChecks(String cause) throws Exception {
    after(49,site->{
      successor(site);
      consumers(site);
      assertThatThrownBy(()->issue(site)).isInstanceOf(DomainFailure.class);
      close(site,cause);
      site.job.run();
      assertThatThrownBy(()->issue(site)).isInstanceOf(SecurityException.class);
      site.checks(0);
      assertThat(site.count("ouf_onboarding.row_periodic_projection")).isOne();
    });
  }

  @Test void negativeCheckAtIssueCommitsEvenIfIamBecomesUnavailable() throws Exception {
    after(25,site->{
      successor(site);
      consumers(site);
      site.job.run();
      site.received();
      assertThatThrownBy(()->issue(site)).isInstanceOf(DomainFailure.class);
      site.received();
      site.check=answer->{ site.iam=false; return answer.put("compatible",false); };
      assertThatThrownBy(()->issue(site)).isInstanceOf(SecurityException.class);
      var restarted=new Site(site.ds);
      consumers(restarted);
      restarted.closed("VETO");
      assertThatThrownBy(()->issue(restarted)).isInstanceOf(SecurityException.class);
      assertThat(site.count("ouf_onboarding.row_periodic_attestation")).isZero();
    });
  }

  @Test void renewalsCannotOvertakeAnUnfinishedGrant() throws Exception {
    after(25,site->{
      bypass(site,"delete from ouf_onboarding.row_lot_outcome");
      site.job.run();
      var peer=new RowDeliveryTest.Peer();
      var delivery=new RowDelivery(site.db);
      assertThat(delivery.step("INGESTION_RUNTIME",peer)).isFalse();
      assertThat(delivery.step("UDP",peer)).isTrue();
      assertThat(delivery.step("UDP",peer)).isTrue();
      assertThat(site.decision("ONBOARDING").path("allowed").booleanValue()).isTrue();
      assertThat(site.count("ouf_onboarding.row_control_delivery where state='READY' and recipient='INGESTION_RUNTIME'")).isOne();
    });
  }

  @Test void thirtyHoursWithoutAnInstallReceipt() throws Exception {
    after(30,site->{
      consumers(site);
      site.db.sql("""
          update ouf_onboarding.row_lot_delivery set state='PAUSED',ack_at=null,receipt_ref=null,duplicate=null,
            attempts=128,first_at=now()-interval '30 hours',due_at=now()
          """).update();
      assertThat(site.count("ouf_onboarding.row_periodic_pauses where operation='INSTALL' and alert")).isOne();
      var channel=mock(RowDelivery.Channel.class,CALLS_REAL_METHODS);
      when(channel.fingerprint(any(),eq("UDP"))).thenReturn(hash(site.grant));
      when(channel.exchange(any(),eq("UDP"),eq(true))).thenAnswer(call->{
        var original=call.<ObjectNode>getArgument(0);
        return JSON.createObjectNode().put("eventId",text(original,"eventId")).put("bodyHash",hash(original)).put("status","ABSENT");
      });
      assertThat(new RowDelivery(site.db,true).step("UDP",channel)).isTrue();
      verify(channel).exchange(any(),eq("UDP"),eq(true));
      assertThat(site.count("ouf_onboarding.row_lot_delivery where absent_at is not null")).isOne();
      site.job.run();
      assertThat(site.received()).isGreaterThanOrEqualTo(2);
      var next=new Site(site.ds);
      consumers(next);
      for(int n=0;n<3;n++) {
        next.job.run();
        next.received();
      }
      assertThat(next.count("ouf_onboarding.row_lot_command where replaces is not null and fresh_until>now()")).isOne();
      var command=next.stored("select payload from ouf_onboarding.row_lot_command where replaces is not null");
      assertThat(next.journal.currentInstall(command)).isTrue();
      when(channel.exchange(any(),eq("UDP"),eq(false))).thenAnswer(call->{
        var sent=call.<ObjectNode>getArgument(0);
        assertThat(sent).isEqualTo(command);
        return JSON.createObjectNode().put("eventId",text(sent,"eventId")).put("bodyHash",hash(sent))
            .put("receiptRef","test").put("duplicate",false);
      });
      assertThat(new RowDelivery(next.db,true).step("UDP",channel)).isTrue();
      assertThat(next.count("ouf_onboarding.row_lot_delivery where state='ACK'")).isOne();
      assertThat(next.count("ouf_onboarding.row_periodic_pauses where operation='INSTALL'")).isZero();
      successor(next);
      assertThatThrownBy(()->issue(next)).isInstanceOf(DomainFailure.class);
      assertThat(next.received()).isEqualTo(2);
      assertThat(issue(next).at("/grant/udpInstalled").asBoolean()).isTrue();
      assertThat(next.count("ouf_onboarding.published_configuration")).isOne();
    });
  }

  @Test void aLostCheckReplyCannotPublishAfterAnotherReplicaHasFinished() throws Exception {
    after(49,site->{
      successor(site);
      consumers(site);
      site.job.run();
      site.received();
      assertThatThrownBy(()->issue(site)).isInstanceOf(DomainFailure.class);
      site.received();
      var replacement=new Site(site.ds);
      consumers(replacement);
      site.check=answer->{
        site.now("proof_at");
        assertThat(issue(replacement).at("/grant/snapshotGeneration").intValue()).isEqualTo(2);
        return answer;
      };
      assertThatThrownBy(()->issue(site)).isInstanceOf(DomainFailure.class);
      assertThat(site.count("ouf_onboarding.row_periodic_attestation")).isOne();
      assertThat(site.count("ouf_onboarding.row_periodic_owner_proof")).isEqualTo(2);
      assertThat(site.count("ouf_onboarding.row_periodic_projection")).isEqualTo(2);
      assertThat(site.count("ouf_onboarding.row_periodic_pauses where operation='ATTEST'")).isZero();
    });
  }

  @Test void aCrashBeforeHeadLeavesOnlyTheUdpCheckToRepeat() throws Exception {
    after(25,site->{
      doThrow(new AssertionError("stop")).when(site.gateway)
          .check(anyString(),anyString(),eq("UDP"),eq("CHECK"),any(),any());
      assertThatThrownBy(site.job::run).isInstanceOf(AssertionError.class);
      var resumed=new Site(site.ds);
      resumed.now("udp_at");
      resumed.job.run();
      resumed.checks(0);
      assertThat(resumed.reservations).isEmpty();
      verify(resumed.gateway).check(anyString(),anyString(),eq("UDP"),eq("CHECK"),any(),any());
      assertThat(site.count("ouf_onboarding.row_periodic_renewal where udp_at>now() and udp_since is null")).isOne();
    });
  }

  @Test void theReservationIsRenewedEvenWithoutAQuestion() throws Exception {
    after(49,site->{
      site.job.run();
      assertThat(site.reservations).hasSize(1);
      site.checks(1);
      verify(site.gateway).check(anyString(),anyString(),eq("UDP"),eq("CHECK"),any(),any());
      assertThat(site.received()).isEqualTo(3);
      new Site(site.ds).job.run();
      assertThat(site.count("ouf_onboarding.row_periodic_preflight_issue")).isEqualTo(2);
    });
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void aNewInstallationCanRebindDuringALotButAnOldReplicaCannotTakeItBack(boolean certificate) throws Exception {
    after(1,site->{
      var original=profile();
      // Both replacements have the same maximum expiry and may have the same certificate.
      bypass(site,"update ouf_onboarding.approval_decision set consent_until=now()+interval '23 hours 30 minutes'");
      var changed=new Profile(original.onboardingClient(),certificate?hash(site.grant):original.gatewayCertificateSha256(),
          original.fetchScope(),original.policyUntil());
      var rotated=new Site(site.ds,I,U,changed,"new-routes");
      rotated.waits();
      rotated.job.run();
      assertThat(rotated.reservations).hasSize(1);
      var replacement=rotated.reservations.getFirst();
      assertThat(text(replacement,"gatewayCertificateSha256")).isEqualTo(changed.gatewayCertificateSha256());
      assertThat(rotated.grant).isEqualTo(site.grant);
      assertThat(rotated.decision("AUTHORIZATION").path("grantHash").asText()).isEqualTo(completeHash(site.grant));
      site.waits();
      site.job.run();
      assertThat(site.reservations).isEmpty();
      assertThat(site.count("ouf_onboarding.row_periodic_preflight_issue")).isEqualTo(2);
      var restored=new Site(site.ds);
      ReflectionTestUtils.setField(restored.journal,"installation",3L);
      restored.waits();
      restored.now("preflight_at");
      restored.job.run();
      assertThat(restored.reservations).hasSize(1);
      assertThat(restored.decision("AUTHORIZATION").path("allowed").asBoolean()).isTrue();
      site.waits();
      site.job.run();
      assertThat(site.reservations).isEmpty();
      assertThat(site.count("ouf_onboarding.row_periodic_preflight_issue")).isEqualTo(3);
      assertThat(restored.decision("AUTHORIZATION").path("allowed").asBoolean()).isTrue();
    });
  }

  // A certificate is renewed every few months by nobody in particular: only the return to an earlier route is a choice.
  @ParameterizedTest @ValueSource(booleans={false,true})
  void aNewRouteNeedsNoNewGenerationAndTheOldReplicaStaysOut(boolean certificate) throws Exception {
    after(1,site->{
      var original=profile();
      bypass(site,"update ouf_onboarding.approval_decision set consent_until=now()+interval '23 hours 30 minutes'");
      var changed=new Profile(original.onboardingClient(),certificate?hash(site.grant):original.gatewayCertificateSha256(),
          original.fetchScope(),original.policyUntil());
      var renewed=new Site(site.ds,I,U,changed,"new-routes");
      ReflectionTestUtils.setField(renewed.journal,"installation",1L);
      renewed.waits();
      renewed.job.run();
      assertThat(renewed.reservations).hasSize(1);
      assertThat(renewed.decision("AUTHORIZATION").path("allowed").asBoolean()).isTrue();
      site.waits();
      site.job.run();
      assertThat(site.reservations).isEmpty();
      // While both replicas live, the old one can only ask again: the next turn of the new one answers.
      renewed.now("preflight_at");
      renewed.job.run();
      assertThat(renewed.reservations).hasSize(1);
      assertThat(site.count("ouf_onboarding.row_periodic_preflight_issue")).isEqualTo(2);
      assertThat(renewed.decision("AUTHORIZATION").path("allowed").asBoolean()).isTrue();
    });
  }

  @Test void unrecognisedCertificateIsVisibleAndRecoveryClearsTheAlert() throws Exception {
    after(25,site->{
      var original=profile();
      var wrong=new Profile(original.onboardingClient(),hash(site.grant),original.fetchScope(),original.policyUntil());
      when(site.gateway.preflightRoute(anyString(),anyString())).thenReturn(new RowControlGateway.PreflightRoute(wrong,"changed"));
      site.waits();
      site.job.run();
      assertThat(site.reservations).isEmpty();
      assertThat(site.count("ouf_onboarding.row_periodic_pauses where operation='PREFLIGHT' and alert")).isOne();
      var restarted=new Site(site.ds);
      restarted.now("preflight_at");
      restarted.job.run();
      assertThat(restarted.reservations).hasSize(1);
      assertThat(restarted.count("ouf_onboarding.row_periodic_pauses where operation='PREFLIGHT'")).isZero();
    });
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void aSignalDoesNotExhaustTheCheck(boolean age) throws Exception {
    after(25,site->{
      site.check=answer->null;
      site.job.run();
      site.db.sql("update ouf_onboarding.row_periodic_renewal set check_at=now(),"+
          (age?"check_since=now()-interval '25 hours'":"check_failures=127")).update();
      site.job.run();
      assertThat(site.count("ouf_onboarding.row_periodic_pauses where operation='CHECK' and alert "
          +"and due_at between now() and now()+interval '15 minutes'")).isOne();
      var restarted=new Site(site.ds);
      restarted.now("check_at");
      restarted.job.run();
      restarted.checks(1);
      assertThat(site.count("ouf_onboarding.row_periodic_pauses where operation='CHECK'")).isZero();
    });
  }

  @Test void aDisabledOwnerAlsoWaitsOnAnUnexpiredGrant() throws Exception {
    after(1,site->{
      var off=new RowPeriodicOwners(new RowPeriodicEvidence(site.db,site.registry),site.gateway,site.tx,
          Optional.of(new RowPeriodicProjection(site.db,site.journal)),"test-semantic",false,Clock.systemUTC(),
          "iam","test.revoke",profile().gatewayCertificateSha256());
      ReflectionTestUtils.setField(site.decisions,"periodic",off);
      for(var producer:RowPeriodicControl.Producer.values())
        assertThatThrownBy(()->site.decision(producer.name()))
            .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.status().value()).isEqualTo(503));
    });
  }

  @Test void switchedOffIsAWaitAndNotARefusal() throws Exception {
    after(25,site->{
      var off=new RowPeriodicPreflight(site.db,site.gateway,false,true,true,base.compiled.profile().gatewayCertificateSha256());
      var recheck=new RowPeriodicRecheck(site.db,site.registry,site.gateway,site.tx,new RowPeriodicProjection(site.db,off),off);
      for (var producer:RowPeriodicControl.Producer.values())
        assertThatThrownBy(()->recheck.decision(base.key,site.grant,producer,site.actor(I,"ouf.onboarding.ingestion-decision.read")))
            .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.status().value()).isEqualTo(503));
      close(site,"IAM");
      assertThat(recheck.decision(base.key,site.grant,RowPeriodicControl.Producer.ONBOARDING,site.actor(I,"ouf.onboarding.ingestion-decision.read")).get("allowed").booleanValue()).isFalse();
    });
  }

  @Test void missingIamOwnerDoesNotRefuseALiveGrant() throws Exception {
    after(1,site->{
      ReflectionTestUtils.setField(site.registry,"rowOwner",null);
      site.waits();
      assertThat(site.count("ouf_onboarding.row_periodic_stopped")).isZero();
      assertThat(new Site(site.ds).ask().path("state").asText()).isEqualTo("APPROVED");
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
      var evidence=new RowPeriodicEvidence(site.db,site.registry);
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
      assertThat(site.received()).isEqualTo(3);
      assertThat(load.call()).as("received").isEqualTo(before);
      assertThat(site.reservations).isEmpty();
    });
  }

  @Test void aRealRevocationOfThePreviousClientAllowsBothRenewalsAfterRestart() throws Exception {
    after(25,site->{
      try(var context=owners(site)) {
        var registry=context.getBean(AuthorizationPolicyRegistry.class);
        registry.publishAndActivate(policy(2,"next-i","next-u"),"test");
        var event=new RowAuthority.Revocation(UUID.randomUUID(),grantId(I),base.key.tenant(),base.key.source(),
            I,1,Instant.now().truncatedTo(ChronoUnit.MICROS));
        site.tx.executeWithoutResult(status->registry.revokeMapping(site.actor("iam","test.revoke"),event));
      }
      var resumed=new Site(site.ds,"next-i","next-u");
      resumed.recover();
      assertThat(resumed.reservations).hasSize(1);
      assertThat(resumed.ask().path("state").asText()).isEqualTo("APPROVED");
      assertThat(resumed.count("ouf_onboarding.row_periodic_stopped")).isZero();
      assertThat(resumed.count("ouf_authorization.row_iam_revocation where not closes")).isOne();
      assertThatThrownBy(()->site.decision("ONBOARDING")).isInstanceOf(SecurityException.class);
      for (var producer:RowPeriodicControl.Producer.values())
        assertThat(resumed.decision(producer.name()).path("allowed").asBoolean()).isTrue();
    });
  }

  /** The two real consumers, as far as numbers and lookups go. What they receive can be read again by their own code. */
  private static final class Consumers implements RowDelivery.Channel {
    final Map<String,List<ObjectNode>> received=new HashMap<>();
    final com.fasterxml.jackson.databind.node.ArrayNode journal=JSON.createArrayNode();
    boolean ingestionDown;
    private List<ObjectNode> all(String recipient) { return received.computeIfAbsent(recipient,k->new ArrayList<>()); }
    private static List<ObjectNode> stream(List<ObjectNode> all,JsonNode body) {
      return all.stream().filter(e->e.get("producer").equals(body.get("producer")) && e.get("scope").equals(body.get("scope"))).toList();
    }
    void note(String kind,JsonNode body) {
      journal.addObject().put("kind",kind).put("at",Instant.now().toString()).set("body",body.deepCopy());
    }
    @Override public String fingerprint(ObjectNode body,String recipient) { return hash(JSON.valueToTree(recipient)); }
    @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
      if (ingestionDown && "INGESTION_RUNTIME".equals(recipient)) throw new RowDelivery.Transient(120);
      var known=all(recipient).stream().filter(e->e.get("eventId").equals(body.get("eventId"))).findFirst();
      var reply=JSON.createObjectNode().put("eventId",text(body,"eventId")).put("bodyHash",hash(body));
      if (lookup && known.isEmpty()) return reply.put("status","ABSENT");
      if (known.isEmpty()) {
        var before=stream(all(recipient),body);
        // Ingestion does not count the stream of the other reader, whose renewals it never receives.
        if ("UDP".equals(recipient) || !text(body,"scope").endsWith("\"UDP\"]"))
          assertThat(body.path("sequence").asLong()).as(recipient+" number").isEqualTo(before.size()+1L);
        if (body.path("allowed").asBoolean()) assertThat(instant(body,"freshUntil")).isAfter(Instant.now());
        all(recipient).add(body.deepCopy());
        note(recipient,body);
      } else assertThat(hash(known.get())).isEqualTo(hash(body));
      return reply.put("receiptRef","receipt:"+recipient).put("duplicate",known.isPresent());
    }
    boolean readableAtUdp(String ref) {
      return java.util.stream.Stream.of("PUBLISH:"+ref,"[\"MAPPING_READ\", \""+ref+"\", \"UDP\"]").allMatch(scope->{
        var stream=all("UDP").stream().filter(e->scope.equals(text(e,"scope"))).toList();
        return !stream.isEmpty() && stream.getLast().path("allowed").asBoolean()
            && instant(stream.getLast(),"freshUntil").isAfter(Instant.now());
      });
    }
  }

  private interface Journey { void run(Site site,Consumers peer,java.util.function.LongConsumer hour) throws Exception; }

  /** The database and this thread live together from the day of the publication, {@code hours} hours ago. */
  private void journey(int hours,Journey journey) throws Exception {
    var name="ouf_recheck_"+UUID.randomUUID().toString().replace("-","");
    admin("create database "+name+" template "+template(hours));
    var behind=new java.util.concurrent.atomic.AtomicLong(hours*3600L);
    try (var clock=mockStatic(Instant.class,CALLS_REAL_METHODS)) {
      clock.when(()->Instant.now()).thenAnswer(call->Instant.ofEpochMilli(System.currentTimeMillis()).minusSeconds(behind.get()));
      var site=new Site(open(name));
      bypass(site,"delete from ouf_onboarding.row_lot_outcome");
      var peer=new Consumers();
      for (var recipient:List.of("UDP","INGESTION_RUNTIME")) peer.received.put(recipient,new ArrayList<>(site.db.sql("""
          select e.* from ouf_onboarding.row_control_event e join ouf_onboarding.row_control_delivery d using(event_id)
          where d.recipient=:r and d.state='ACK' order by e.producer,e.stream,e.sequence
          """).param("r",recipient).query((r,n)->RowDelivery.control(r)).list()));
      journey.run(site,peer,hour->{
        behind.set((hours-hour)*3600L);
        site.db.sql("update testclock.shift set distance=make_interval(secs=>:s)").param("s",-behind.get()).update();
      });
    } finally { admin("drop database "+name+" with (force)"); }
  }

  private static void deliver(Site site,Consumers peer) {
    for (int n=0;n<40;n++) {
      boolean moved=new RowDelivery(site.db).step("UDP",peer);
      if (!new RowDelivery(site.db).step("INGESTION_RUNTIME",peer) && !moved) return;
    }
    throw new AssertionError("the queue does not end");
  }

  private static void round(Site site,Consumers peer) {
    int before=site.reservations.size();
    site.job.run();
    for (var p:site.reservations.subList(before,site.reservations.size())) peer.note("P",p);
    deliver(site,peer);
  }

  private static void complete(Site site,Consumers peer,JsonNode lot) {
    var event=JSON.createObjectNode().put("status","COMPLETE").put("handoffCount",0)
        .put("handoffsHash",hash(JSON.createArrayNode()));
    event.set("lot",lot);
    event.put("outcomeHash",hash(event));
    peer.note("OUTCOME",event);
    site.db.sql("""
        insert into ouf_onboarding.row_lot_outcome(lot_key,bundle_ref,lot_id,outcome_hash,receipt_id,artifact)
        values(:key,:ref,:id,:hash,gen_random_uuid(),:body)
        """).param("key",LotOutcome.key(lot)).param("ref",text(lot.get("scope"),"bundleRef"))
        .param("id",uuid(text(lot,"lotId"))).param("hash",text(event,"outcomeHash")).param("body",canonical(event)).update();
  }

  private ObjectNode granted(Site site,Consumers peer) {
    peer.note("REQUEST",request);
    for (int n=0;n<8;n++) {
      try {
        var pair=parse(canonical(issue(site)).getBytes(StandardCharsets.UTF_8)); // As it arrives.
        peer.note("PAIR",pair);
        return pair;
      } catch (DomainFailure wait) {
        if (wait.status().value()!=503) throw wait;
        round(site,peer);
      }
    }
    throw new AssertionError("no grant");
  }

  /** What Ingestion asks when a lot goes on beyond its grant. */
  private void confirmed(Site site,Consumers peer,ObjectNode grant) {
    for (int n=0;;n++) {
      try {
        for (var producer:RowPeriodicControl.Producer.values()) {
          var answer=site.decision(producer.name());
          assertThat(answer.path("allowed").asBoolean()).isTrue();
          assertThat(text(answer,"grantHash")).isEqualTo(completeHash(grant));
          peer.note(producer.name(),answer);
        }
        return;
      } catch (DomainFailure wait) {
        assertThat(wait.status().value()).isEqualTo(503);
        assertThat(n).isLessThan(8);
        round(site,peer);
      }
    }
  }

  @Test void aLotOfTwoDaysNeverHidesTheDataAndTheNextLotsStart() throws Exception {
    journey(100,(first,peer,hour)->{
      String ref=text(first.grant.get("scope"),"bundleRef");
      peer.note("P",first.stored("select facts from ouf_onboarding.row_periodic_preflight_issue"));
      for (var recipient:List.of("INGESTION_RUNTIME","UDP")) for (var event:peer.received.get(recipient)) peer.note(recipient,event);
      peer.note("REQUEST",first.stored("select request_body from ouf_onboarding.row_periodic_slot"));
      peer.note("PAIR",first.stored("select pair from ouf_onboarding.row_periodic_projection"));
      for (var producer:RowPeriodicControl.Producer.values()) peer.note(producer.name(),RowPeriodicControl.yes(first.grant,producer));
      var profile=profile();
      var changed=new Profile(profile.onboardingClient(),hash(first.grant),profile.fetchScope(),profile.policyUntil());
      var grant=first.grant;
      var hidden=new ArrayList<Long>();
      var sites=List.of(first,new Site(first.ds));
      for (long at=1;at<=98;at++) {
        hour.accept(at);
        // The certificate of the Gateway changes while the first lot is still running.
        if (at==30) sites=List.of(new Site(first.ds,I,U,changed,"new-routes"),new Site(first.ds,I,U,changed,"new-routes"));
        var site=sites.get((int)at%2);
        if (!peer.readableAtUdp(ref)) hidden.add(at);
        round(site,peer);
        if (Set.of(26L,31L,49L,55L).contains(at)) confirmed(site,peer,grant);
        if (at==56 || at==80) {
          complete(site,peer,grant.get("lot"));
          deliver(site,peer);
          if (at==56) bypass(site,"update ouf_onboarding.api_conversation_cadence set run_id='"+grant.at("/lot/ingestionRunId").asText()
              +"',confirmed_position_ref='api-position:"+grant.path("scopeId").asText()+"/2'");
          nextRequest(site,grant,at==56?2:3);
          if (at==56) consumers(site);
          grant=(ObjectNode)granted(site,peer).required("grant");
          assertThat(instant(grant,"expiresAt")).isAfter(Instant.now());
          confirmed(site,peer,grant);
        }
      }
      var last=sites.getFirst();
      close(last,"POLICY");
      assertThat(last.decision("ONBOARDING").path("allowed").asBoolean()).isFalse();
      deliver(last,peer);
      peer.note("REFUSED",last.decision("AUTHORIZATION"));
      var file=java.nio.file.Files.createDirectories(java.nio.file.Path.of("target/periodici")).resolve("viaggio.json");
      java.nio.file.Files.writeString(file,canonical(peer.journal));
      assertThat(hidden).as("hours without a live decision at UDP").isEmpty();
      assertThat(last.count("ouf_onboarding.row_periodic_projection")).isEqualTo(3);
    });
  }
}
