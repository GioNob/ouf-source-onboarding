package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.UpdateAccess.*;
import static it.comune.trieste.ouf.onboarding.application.UpdateProposal.*;
import static it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.application.UpdateReviewService.*;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class UpdateWorkflowRuntimeTest {
  @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url",()->System.getenv("OUF_ONB_DB_URL"));
    r.add("spring.datasource.username",()->System.getenv("OUF_ONB_DB_USER"));
    r.add("spring.datasource.password",()->System.getenv("OUF_ONB_DB_PASSWORD"));
  }
  @Autowired JdbcClient db;
  @Autowired SuperadminAuthority authority;
  @Autowired ObjectMapper json;
  @Autowired CanonicalHash hash;
  @Autowired TransactionTemplate tx;
  final String tenant=id(),site=id(),issuer=id(),role=id(),reader=id(),producer=id(),consumer=id(),notice=id();
  final String plan="b".repeat(64), image="sha256:"+"a".repeat(64), target="sha256:"+plan;
  final PrincipalContext admin=human(null,Set.of(reader,role)),publisher=service(producer),worker=service(consumer);
  UpdateNoticeService store;
  UpdateReviewService reviews;
  UpdateReleaseService releases;
  AuthorizationPolicyRegistry registry;
  ObjectNode proposal;
  PolicyBundle policy;
  final Clock clock=mock(Clock.class);
  Instant now=Instant.parse("2026-01-01T00:00:00.999999900Z");

  static String id() { return UUID.randomUUID().toString(); }
  PrincipalContext human(String workload,Set<String> roles) {
    return new PrincipalContext(id(),tenant,HUMAN,workload,"acr",issuer,site,Set.of(READ,CONFIRM),
        new PrincipalContext.IdentityClaims(roles,"acr",Set.of(),null));
  }
  PrincipalContext service(String client) {
    return new PrincipalContext(id(),tenant,SERVICE,client,"acr",issuer,site,Set.of("ouf.updates.publish","ouf.updates.release"));
  }
  Grant grant(String permission,String external) {
    return new Grant(id(),permission,tenant,null,null,null,Instant.EPOCH,now.plus(Duration.ofDays(2)),
        new GrantConstraints("ALLOW",external,null,null,null,null,null,null,null,null));
  }
  <T> T transaction(Supplier<T> operation) { return tx.execute(s->operation.get()); }
  void restart() {
    var access=new UpdateAccess(registry,authority,issuer,tenant,site,reader,role,producer,consumer,true,true,Optional.of(clock),hash);
    store=new UpdateNoticeService(db,access,json,hash);
    reviews=new UpdateReviewService(store,access,hash,json);
    releases=new UpdateReleaseService(store,access,db,json,hash,false);
  }
  @BeforeEach void setup() {
    when(clock.instant()).thenAnswer(i->now);
    registry=mock(AuthorizationPolicyRegistry.class);
    policy=new PolicyBundle(site,1,now,List.of(new CapabilityDescriptor(READ,"READ",READ,Set.of(HUMAN)),
        new CapabilityDescriptor(CONFIRM,"EXECUTE",CONFIRM,Set.of(HUMAN))),List.of(grant(READ,reader),grant(CONFIRM,role)));
    when(registry.active()).thenReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle(site,1,now)));
    when(registry.load(site,1)).thenAnswer(i->policy);
    when(registry.authorizeActive(any(),any(),anyString(),anyString(),any())).thenAnswer(i->
        AuthorizationPolicy.evaluate(policy,i.getArgument(0),i.getArgument(1),i.getArgument(2),i.getArgument(3),i.getArgument(4)));
    restart();
    var seen=now.minusSeconds(10);
    proposal=json.createObjectNode().put("contract","ouf.update-notice.v1").put("tenantId",tenant)
        .put("installationRef",site).put("noticeId",notice).put("dedupKey",plan).put("revision",1)
        .put("componentRef",id()).put("state","READY_FOR_REVIEW").put("type","SECURITY_PATCH")
        .put("severity","MEDIUM").put("observedAt",seen.toString()).put("firstSeenAt",seen.toString())
        .put("lastSeenAt",seen.toString()).put("candidateExpiresAt",seen.plusSeconds(86400).toString())
        .put("currentImageId",image).put("targetImageId",target).put("pullRequest",1).put("artifactId",2)
        .put("baselineFingerprint",plan).put("artifactSha256",plan).put("profileFingerprint",plan);
    for (String k:List.of("scanRunRef","title","reason","severityReason","currentVersion","targetVersion","sourceRepository",
        "ciRunRef","expectedImpact","serviceInterruption","migrationSummary","compatibility","workflowRef","recoveryStrategy"))
      proposal.put(k,id());
    for (String k:List.of("deployCommit","sourceCommit","testedCommit")) proposal.put(k,"a".repeat(40));
    proposal.putArray("evidenceRefs").add("plan:"+plan).add("recovery:"+plan);
    proposal.putArray("advisoryRefs");
    proposal.putArray("affectedDependencies");
    publish();
  }
  void publish() {
    proposal.put("proposalHash",fingerprint(proposal,json,hash));
    transaction(()->store.publish(publisher,proposal));
  }
  UUID prepare() {
    var cmd=new Prepare(notice,proposal.get("revision").asInt(),id());
    var result=transaction(()->reviews.prepare(admin,cmd));
    assertThat(transaction(()->reviews.prepare(admin,cmd))).isEqualTo(result);
    return UUID.fromString(result.get("challengeId").asText());
  }
  Decision approve() { return new Decision(1,proposal.get("proposalHash").asText(),"APPROVED",id(),null,null,null,null); }
  Object release(String op,JsonNode input) { return transaction(()->releases.execute(worker,op,input)); }
  String state() { return transaction(()->store.get(notice).state()); }

  @Test void reconfirmOnlyAfterEffectiveGrantChange() {
    var challenge=prepare();
    var first=transaction(()->reviews.decide(admin,challenge,approve()));
    policy=new PolicyBundle(site,2,now,policy.capabilities(),List.of(policy.grants().getLast(),grant(READ,reader)));
    assertThat(transaction(()->releases.outbox(worker))).hasSize(1);
    policy=new PolicyBundle(site,3,now,policy.capabilities(),List.of(grant(CONFIRM,role),grant(READ,reader)));
    assertThat(transaction(()->releases.outbox(worker))).isEmpty();
    assertThat(state()).isEqualTo("EXPIRED");
    var next=prepare();
    var second=transaction(()->reviews.decide(admin,next,approve()));
    assertThat(second.get("decisionRef")).isNotEqualTo(first.get("decisionRef"));
    assertThat(transaction(()->releases.outbox(worker))).hasSize(1);
  }

  @Test void scanProgressAndLateFailureReceipt() {
    for (String state:List.of("DETECTED","BLOCKED","PREPARING","READY_FOR_REVIEW")) {
      proposal.put("state",state);
      publish();
      assertThat(state()).isEqualTo(state);
    }
    var challenge=prepare();
    var decision=transaction(()->reviews.decide(admin,challenge,approve()));
    proposal.put("state","BLOCKED");
    publish();
    assertThat(state()).isEqualTo("DISPATCH_PENDING");
    var binding=json.createObjectNode().put("key",digest(List.of(notice,1),hash))
        .put("proposalHash",proposal.path("proposalHash").asText());
    release("reserve",binding);
    binding.put("releaseRunRef",Long.toString(ThreadLocalRandom.current().nextLong(1,Long.MAX_VALUE)))
        .put("status","completed").put("conclusion","success");
    release("run",binding);
    assertThat(state()).isEqualTo("RELEASE_FAILED");
    binding.remove(List.of("status","conclusion"));
    binding.put("decisionRef",decision.path("decisionRef").asText()).put("releasePlanHash",plan)
        .put("deployCommit",proposal.path("deployCommit").asText()).put("state","RELEASE_FAILED");
    var ack=release("receipt",binding);
    restart();
    assertThat(release("receipt",binding)).isEqualTo(ack);
  }

  @Test void rolesDelegationRevocationAndStaleCards() {
    var ordinary=human(null,Set.of());
    var chat=human(id(),Set.of(reader,role));
    var challenge=prepare();
    assertThatThrownBy(()->transaction(()->store.list(ordinary,1,"0"))).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->transaction(()->store.read(ordinary,notice))).isInstanceOf(DomainFailure.class);
    for (var denied:List.of(ordinary,chat,worker,human(null,Set.of(reader)))) {
      assertThatThrownBy(()->transaction(()->reviews.decide(denied,challenge,approve()))).isInstanceOf(DomainFailure.class);
    }
    var original=policy;
    policy=new PolicyBundle(site,2,now,policy.capabilities(),List.of(grant(READ,reader)));
    assertThatThrownBy(()->transaction(()->reviews.decide(admin,challenge,approve()))).isInstanceOf(DomainFailure.class);
    policy=original;
    for (var stale:List.of(new Decision(1,plan,"APPROVED",id(),null,null,null,null),
        new Decision(2,approve().proposalHash(),"APPROVED",id(),null,null,null,null))) {
      assertThatThrownBy(()->transaction(()->reviews.decide(admin,challenge,stale))).isInstanceOf(DomainFailure.class);
    }
    proposal.put("revision",2).put("targetVersion",id());
    publish();
    assertThatThrownBy(()->transaction(()->reviews.decide(admin,challenge,approve()))).isInstanceOf(DomainFailure.class);
    assertThat(transaction(()->releases.outbox(worker))).isEmpty();
  }

  @Test void expiryExceptionAndFeedback() {
    var challenge=prepare();
    now=now.plus(Duration.ofHours(9));
    assertThatThrownBy(()->transaction(()->reviews.decide(admin,challenge,approve()))).isInstanceOf(DomainFailure.class);
    var fresh=prepare();
    String stamp=approve().proposalHash();
    for (var invalid:List.of(new Decision(1,stamp,"EXCEPTED",id(),null," ",id(),now.plusSeconds(10)),
        new Decision(1,stamp,"EXCEPTED",id(),null,id(),id(),null))) {
      assertThatThrownBy(()->transaction(()->reviews.decide(admin,fresh,invalid))).isInstanceOf(DomainFailure.class);
    }
    var exception=new Decision(1,stamp,"EXCEPTED",id(),null,id(),id(),now.plusSeconds(120));
    transaction(()->reviews.decide(admin,fresh,exception));
    assertThat(state()).isEqualTo("EXCEPTED");
    now=now.plus(Duration.ofHours(1));
    restart();
    var renewed=prepare();
    var change=new Decision(1,stamp,"CHANGES_REQUESTED",id(),Map.of("compatibility","Verificare"),null,null,null);
    transaction(()->reviews.decide(admin,renewed,change));
    restart();
    assertThat(json.valueToTree(transaction(()->store.read(admin,notice))).at("/comments/compatibility").asText()).isEqualTo("Verificare");
    proposal.put("revision",2).put("compatibility","Corretta");
    publish();
    UUID next=prepare();
    assertThat(json.valueToTree(transaction(()->reviews.card(admin,next))).at("/previous/revision").asInt()).isOne();
  }

  @Test void atomicDecisionSurvivesRollbackAndConcurrentAdministrators() throws Exception {
    UUID challenge=prepare();
    var decision=approve();
    tx.executeWithoutResult(status->{ reviews.decide(admin,challenge,decision); status.setRollbackOnly(); });
    assertThat(state()).isEqualTo("IN_REVIEW");
    assertThat(transaction(()->releases.outbox(worker))).isEmpty();
    var gate=new CyclicBarrier(2);
    try (var pool=Executors.newFixedThreadPool(2)) {
      var jobs=new ArrayList<Future<Boolean>>();
      for (var actor:List.of(admin,human(null,Set.of(reader,role)))) jobs.add(pool.submit(()->{
        gate.await(10,TimeUnit.SECONDS);
        try { transaction(()->reviews.decide(actor,challenge,approve())); return true; }
        catch (DomainFailure stale) { assertThat(stale.code()).isEqualTo("UPDATE_STALE"); return false; }
      }));
      assertThat(List.of(jobs.getFirst().get(20,TimeUnit.SECONDS),jobs.getLast().get(20,TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(true,false);
    }
    restart();
    assertThat(transaction(()->releases.outbox(worker))).hasSize(1);
  }

  @Test void interruptedDispatchReconcilesAndConsumesOnce() {
    var challenge=prepare();
    var decision=approve();
    var result=transaction(()->reviews.decide(admin,challenge,decision));
    restart();
    assertThat(transaction(()->reviews.decide(admin,challenge,decision))).isEqualTo(result);
    var conflict=new Decision(1,decision.proposalHash(),"REJECTED",decision.commandKey(),null,null,null,null);
    assertThatThrownBy(()->transaction(()->reviews.decide(admin,challenge,conflict))).isInstanceOf(DomainFailure.class);
    var binding=json.createObjectNode().put("key",digest(List.of(notice,1),hash)).put("proposalHash",decision.proposalHash());
    assertThat(release("reserve",binding)).isEqualTo(Map.of("reserved",true));
    restart();
    assertThat(transaction(()->releases.outbox(worker)).getFirst().path("delivery").asText()).isEqualTo("RESERVED");
    assertThat(release("reserve",binding)).isEqualTo(Map.of("reserved",false));
    // run_ref is globally unique, even across repeated runs against the same database.
    var seq=store.sql("select min(seq) from ouf_onboarding.update_history where "+UpdateNoticeService.SCOPE+
        " and notice_id=:id").param("id",notice).query(Long.class).single();
    binding.put("releaseRunRef","9"+seq);
    release("run",binding);
    binding.put("releasePlanHash",plan).put("deployCommit",proposal.path("deployCommit").asText())
        .put("decisionRef",result.get("decisionRef").asText());
    var original=policy;
    policy=new PolicyBundle(site,2,now,policy.capabilities(),List.of(grant(READ,reader)));
    assertThatThrownBy(()->release("consume",binding)).isInstanceOf(DomainFailure.class);
    policy=original;
    assertThat(((JsonNode)release("authorize",binding)).has("mandate")).isFalse();
    release("consume",binding);
    restart();
    assertThatThrownBy(()->release("consume",binding)).isInstanceOf(DomainFailure.class);
    binding.put("receiptRef",plan).put("state","INSTALLED").put("activeImageId",image).put("ready",true);
    assertThatThrownBy(()->release("receipt",binding)).isInstanceOf(DomainFailure.class);
    binding.put("state","RECOVERED");
    release("receipt",binding);
    restart();
    release("receipt",binding);
    assertThat(state()).isEqualTo("RECOVERED");
    assertThat(transaction(()->releases.outbox(worker))).isEmpty();
  }

  @Test void lostConsumptionResponseReconcilesWithoutReceiptReference() {
    var challenge=prepare();
    var decision=transaction(()->reviews.decide(admin,challenge,approve()));
    var binding=json.createObjectNode().put("key",digest(List.of(notice,1),hash))
        .put("proposalHash",proposal.path("proposalHash").asText());
    release("reserve",binding);
    binding.put("releaseRunRef",Long.toString(ThreadLocalRandom.current().nextLong(1,Long.MAX_VALUE)));
    release("run",binding);
    binding.put("releasePlanHash",plan).put("deployCommit",proposal.path("deployCommit").asText())
        .put("decisionRef",decision.path("decisionRef").asText());
    release("consume",binding);
    restart();
    binding.put("state","RELEASE_FAILED");
    var ack=release("receipt",binding);
    assertThat(state()).isEqualTo("RELEASE_FAILED");
    assertThat(release("receipt",binding)).isEqualTo(ack);
    assertThatThrownBy(()->release("receipt",binding.put("receiptRef",plan))).isInstanceOf(DomainFailure.class);
  }

  @Test void lostDispatchRequiresNegativeEvidenceAndHasFiniteBudget() {
    var challenge=prepare();
    var decision=approve();
    transaction(()->reviews.decide(admin,challenge,decision));
    var binding=json.createObjectNode().put("key",digest(List.of(notice,1),hash)).put("proposalHash",decision.proposalHash());
    for (int attempt=1;attempt<=2;attempt++) {
      assertThat(release("reserve",binding)).isEqualTo(Map.of("reserved",true));
      assertThat(release("unobserved",binding)).isEqualTo(Map.of("delivery","WAIT"));
      now=now.plus(Duration.ofMinutes(7));
      restart();
      assertThat(release("reserve",binding)).isEqualTo(Map.of("reserved",false));
      assertThat(release("unobserved",binding)).isEqualTo(Map.of("delivery",attempt==1?"RECONCILED":"EXHAUSTED"));
    }
    restart();
    assertThat(state()).isEqualTo("BLOCKED");
    assertThat(transaction(()->releases.outbox(worker))).isEmpty();
  }

  @Test void revisionUsesPostgresPrecisionAndRejectsOlderObservations() {
    var seen=time(proposal,"lastSeenAt");
    assertThat(transaction(()->store.get(notice).seen())).isEqualTo(seen.plusNanos(100));
    proposal.put("revision",2);
    publish();
    proposal.put("lastSeenAt",seen.plusSeconds(1).toString());
    publish();
    proposal.put("revision",3).put("lastSeenAt",seen.toString());
    assertThatThrownBy(this::publish).isInstanceOfSatisfying(DomainFailure.class,
        failure->assertThat(failure.code()).isEqualTo("UPDATE_STALE"));
  }

  @Test void deploymentDigestDeadlinesDedupAndHistoryOnly() {
    assertThat(digest(Map.of("a","è"),hash)).isEqualTo("5a282d34f8b72947b22c26ba3aa824000a95628ee0d393fa8d7a3b9fb00b109e");
    publish();
    assertThat((List<?>)transaction(()->store.list(admin,20,"0")).get("notices")).hasSize(1);
    assertThat(due(proposal)).isNull();
    for (var severity:List.of("CRITICAL","HIGH")) {
      assertThat(due(proposal.put("severity",severity))).isEqualTo(time(proposal,"firstSeenAt")
          .plus(Duration.ofHours(severity.equals("HIGH")?168:24)));
    }
    proposal.put("severity","LOW").put("revision",2);
    publish();
    assertThat((List<?>)transaction(()->store.list(admin,20,"0")).get("notices")).isEmpty();
    assertThatThrownBy(this::prepare).isInstanceOf(DomainFailure.class);
  }
}
