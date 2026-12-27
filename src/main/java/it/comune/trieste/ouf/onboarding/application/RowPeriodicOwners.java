package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicControl.Producer.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.RowPeriodicControl.Producer;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.RowAuthority;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** C4. Each owner reads its own archive, current decisions and two private U responses. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowPeriodicOwners {
  record Key(String tenant,String source,String scopeHash) {}
  record Basis(long version,ObjectNode facts,Profile profile,Reservation slot,ObjectNode request,ObjectNode listChanges) {
    Basis frozen() {
      check(facts!=null && profile!=null && slot!=null && slot.base()!=null && request!=null && listChanges!=null);
      var copy=new Reservation(slot.publicationId(),slot.receiptId(),slot.dueAt(),slot.scopeId(),slot.snapshotGeneration(),
          slot.lotId(),slot.ingestionRunId(),slot.base().deepCopy());
      return new Basis(version,facts.deepCopy(),profile,copy,request.deepCopy(),listChanges.deepCopy());
    }
  }

  // Local reads and compare-and-publish participate in the owner's transaction.
  // current must remain readable for denials even when new admissions are disabled.
  interface Slots {
    Optional<ObjectNode> current(Key key);
    Optional<ObjectNode> issued(Key key,ObjectNode request);
    Basis reserved(Key key,ObjectNode request);
    void reject(Key key,Basis basis,String reason);
    boolean publish(Key key,long expectedVersion,ObjectNode pair);
  }

  record Approval(Producer producer,String requestHash,String binding,ObjectNode proof,ObjectNode head,Draft draft,
                  long installedGeneration,long headGeneration) {}
  record Snapshot(Basis basis,RowPeriodicEvidence.Local local,String binding,ObjectNode installed,ObjectNode head) {}
  private final TransactionTemplate tx;
  private final RowPeriodicEvidence evidence;
  private final RowControlGateway gateway;
  private final Optional<Slots> slots;
  private final String revoker,semantic;
  private final boolean switchedOff;
  private final boolean enabled;
  private final java.time.Clock clock;
  private RowPeriodicRecheck again;

  @org.springframework.beans.factory.annotation.Autowired
  RowPeriodicOwners(JdbcClient db,AuthorizationPolicyRegistry registry,RowControlGateway gateway,TransactionTemplate tx,
      Optional<Slots> slots,
      @Value("${ouf.onboarding.row-model.semantic-client:}") String semantic,
      @Value("${ouf.onboarding.row-control.periodic-enabled:false}") boolean onboarding,
      @Value("${ouf.authorization.row-control.periodic-enabled:false}") boolean authorization,
      @Value("${ouf.onboarding.source-api.time-zero-publication-enabled:false}") boolean timeZero,
      @Value("${ouf.onboarding.row-model.enabled:false}") boolean model,
      @Value("${ouf.onboarding.row-model.v2-enabled:false}") boolean v2,
      @Value("${ouf.authorization.row-control.revocation-client:}") String revoker,
      @Value("${ouf.authorization.row-control.revocation-scope:}") String revokeScope,
      @Value("${ouf.authorization.row-control.revocation-gateway-sha256:}") String revokeGateway,
      RowPeriodicRecheck again) {
    this(new RowPeriodicEvidence(db,registry),gateway,tx,slots,semantic,
        onboarding && authorization && timeZero && model && v2,java.time.Clock.systemUTC(),revoker,revokeScope,revokeGateway);
    this.again=again;
  }

  RowPeriodicOwners(RowPeriodicEvidence evidence,RowControlGateway gateway,TransactionTemplate tx,
      Optional<Slots> slots,String semantic,boolean enabled,java.time.Clock clock,
      String revoker,String revokeScope,String revokeGateway) {
    this.tx=tx;
    this.gateway=gateway;
    this.slots=slots;
    this.revoker=revoker;
    this.semantic=semantic;
    this.switchedOff=!enabled;
    this.enabled=enabled && RowAuthority.validRevoker(revoker,revokeScope,revokeGateway)
        && !revoker.equals(semantic);
    this.evidence=evidence;
    this.clock=clock;
  }

  RowPeriodicOwners with(RowPeriodicRecheck again) {
    this.again=again;
    return this;
  }

  private void caller(PrincipalContext actor,Key key,String scope) {
    if (actor.actorType()!=PrincipalContext.ActorType.SERVICE || actor.servicePrincipalId()==null
        || !actor.tenantId().equals(key.tenant()) || revoker.equals(actor.servicePrincipalId())
        || semantic.equals(actor.servicePrincipalId())
        || !actor.scopes().equals(Set.of(scope)) || key.source()==null || key.source().isBlank()
        || !key.scopeHash().matches("[a-f0-9]{64}")) throw new SecurityException();
    evidence.caller(actor,key);
  }

  private static void bound(Key key,JsonNode scope) {
    if (!key.tenant().equals(text(scope,"tenant")) || !key.source().equals(text(scope,"sourceId"))
        || !hash(scope).equals("sha256:"+key.scopeHash())) throw new SecurityException();
  }

  ObjectNode issue(PrincipalContext actor,String source,ObjectNode request) {
    var frozen=request.deepCopy();
    var scope=frozen.at("/lot/scope");
    var key=new Key(actor.tenantId(),source,hash(scope).substring(7));
    caller(actor,key,"ouf.onboarding.lot-grant.request");
    bound(key,scope);
    validateRequest(frozen,Instant.MAX);
    return verify(actor,key,frozen,null,null);
  }

  Optional<ObjectNode> answer(PrincipalContext actor,String source,String scopeHash,Producer producer) {
    var key=new Key(actor.tenantId(),source,scopeHash);
    caller(actor,key,"ouf."+producer.name().toLowerCase(Locale.ROOT)+".ingestion-decision.read");
    if (slots.isEmpty()) return Optional.empty();
    var current=slots.get().current(key);
    if (current.isEmpty()) return Optional.empty();
    var grant=current.get().deepCopy();
    bound(key,grant.required("scope"));
    var veto=evidence.denial(key,grant,producer);
    if (veto.isPresent()) return veto;
    if (evidence.denied(key,grant.required("lot")) || again!=null && again.closed(key))
      return Optional.of(RowIngestionDecision.response(grant,producer.name(),false));
    if (switchedOff) {
      throw RowCsvExecution.pending();
    }
    if (!enabled) throw new SecurityException();
    // The day of the grant is over and its lot is still waiting: the approval is verified again, never the expired proofs.
    if (again!=null && (!clock.instant().isBefore(instant(grant,"expiresAt")) || again.revalidate(key,grant)))
      return Optional.of(again.decision(key,grant,producer,actor));
    var request=JSON.createObjectNode();
    for (String field:List.of("publicationId","receiptId","dueAt","scopeId","snapshotGeneration","lot","base","commandHash"))
      request.set(field,grant.required(field));
    try {
      return Optional.of(verify(actor,key,request,producer,completeHash(grant)));
    } catch (RuntimeException failure) {
      // The verification itself can have committed a refusal, or raced a revocation.
      if (evidence.denied(key,grant.required("lot")) || again!=null && again.closed(key))
        return Optional.of(RowIngestionDecision.response(grant,producer.name(),false));
      throw failure;
    }
  }

  static ObjectNode headQuery(JsonNode lot) {
    var head=JSON.createObjectNode();
    head.set("scope",lot.required("scope"));
    return head.set("partitionKey",lot.required("partitionKey"));
  }

  private Snapshot snapshot(Key key,ObjectNode request,Producer owner) {
    var basis=slots.orElseThrow(SecurityException::new).reserved(key,request.deepCopy()).frozen();
    bound(key,basis.facts().required("scope"));
    check(basis.version()>0 && canonical(basis.request()).equals(canonical(request))
        && text(basis.facts(),"onboardingClient").equals(basis.profile().onboardingClient())
        && digest(basis.facts(),"gatewayCertificateSha256").equals(basis.profile().gatewayCertificateSha256())
        && basis.profile().policyUntil()!=null && basis.profile().fetchScope()!=null && !basis.profile().fetchScope().isBlank());
    var local=evidence.load(key,basis);
    var installed=JSON.createObjectNode();
    for (String k:List.of("tenant","sourceId","bundleRef")) installed.set(k,basis.facts().path("scope").required(k));
    installed.set("candidateHash",basis.facts().required("candidateHash"));
    installed.set("attestationRef",local.archive().at("/evidence/attestations/1/attestationRef"));
    if (basis.facts().has("extensions")) {
      CodelistPractice.requireProfile(basis.facts());
      CodelistPractice.requireProfile(local.archive().at("/evidence/attestations/1"));
      CodelistPractice.negotiate(installed);
    }
    var head=headQuery(basis.request().required("lot"));
    if (evidence.generation(key,owner.name(),installed,head)!=0) throw new SecurityException();
    return new Snapshot(basis,local,gateway.periodicBinding(key.tenant(),key.source(),owner.name()),installed,head);
  }

  private ObjectNode verify(PrincipalContext actor,Key key,ObjectNode request,Producer get,String currentHash) {
    if (!enabled || slots.isEmpty() || semantic.isBlank() || TransactionSynchronizationManager.isActualTransactionActive())
      throw new SecurityException();
    var o=new PublicationOwner();
    var a=new AuthorizationOwner();
    if (get==null) {
      evidence.authorizeRequest(actor,key);
      var issued=slots.orElseThrow().issued(key,request);
      if (issued.isPresent()) return issued.get();
    }
    if (evidence.denied(key,request.required("lot"))) throw new SecurityException();
    if (instant(request,"dueAt").isAfter(clock.instant())) throw RowCsvExecution.pending();
    if (again!=null) {
      if (get==null) again.beforeLot(key,request);
      else again.beforeDecision(key,request);
    } else evidence.refresh(key,text(request.at("/lot/scope"),"bundleRef"),tx);
    var beforeO=o.snapshotBeforeRead(key,request);
    var beforeA=a.snapshotBeforeRead(key,request);
    check(beforeO.basis().equals(beforeA.basis()) && beforeO.local().equals(beforeA.local())
        && !beforeO.binding().equals(beforeA.binding()));
    var initial=evidence.current(key,beforeO.basis());
    boolean refused=tx.execute(status->{
      evidence.lock(key);
      return evidence.refused(key,beforeO.basis(),beforeO.local(),initial);
    });
    if (refused) throw new SecurityException();
    var first=o.attest(actor,key,beforeO,get);
    var second=a.attest(actor,key,beforeA,get);
    var readers=evidence.current(key,beforeO.basis());
    ObjectNode result=tx.execute(status->{
      evidence.lock(key);
      evidence.caller(actor,key);
      if (get==null) {
        evidence.authorizeRequest(actor,key);
        // A concurrent POST can commit while the two owners read their evidence.
        var issued=slots.orElseThrow().issued(key,request);
        if (issued.isPresent()) return issued.get();
      }
      if (evidence.denied(key,request.required("lot"))) return null;
      if (evidence.refused(key,beforeO.basis(),beforeO.local(),readers)) return null;
      o.recheck(key,request,beforeO,first);
      a.recheck(key,request,beforeA,second);
      var store=slots.orElseThrow(SecurityException::new);
      if (get!=null) {
        var current=store.current(key).orElseThrow(SecurityException::new);
        check(currentHash.equals(completeHash(current)) && currentHash.equals(first.draft().grantHash()));
      }
      var outcome=evidence.outcome(request.required("lot"));
      verifyHead(request,first.head(),get!=null,outcome);
      verifyHead(request,second.head(),get!=null,outcome);
      var pair=confirm(first,second,clock.instant());
      evidence.requireSettled(key);
      evidence.requireCurrent(key,first);
      evidence.requireCurrent(key,second);
      evidence.retain(first,get==null);
      evidence.retain(second,get==null);
      if (get==null && !store.publish(key,beforeO.basis().version(),pair.deepCopy())) throw new SecurityException();
      check(instant(pair.get("grant"),"expiresAt").isAfter(clock.instant()));
      return get==null?pair:RowPeriodicControl.yes(pair.get("grant"),get);
    });
    if (result==null) throw new SecurityException();
    return result;
  }

  static ObjectNode confirm(Approval first,Approval second,Instant now) {
    if (first==null || second==null || first.producer()!=ONBOARDING || second.producer()!=AUTHORIZATION
        || first.binding().equals(second.binding()) || !first.requestHash().equals(second.requestHash())
        || !first.draft().grantHash().equals(second.draft().grantHash())
        || !canonical(first.head()).equals(canonical(second.head()))) throw new SecurityException();
    return first.draft().confirmed(RowPeriodicControl.yes(first.draft().grant(),ONBOARDING),
        RowPeriodicControl.yes(second.draft().grant(),AUTHORIZATION),now);
  }

  private abstract class Owner {
    final Producer producer;
    Owner(Producer producer) { this.producer=producer; }
    Snapshot snapshotBeforeRead(Key key,ObjectNode request) {
      return tx.execute(status->snapshot(key,request,producer));
    }
    Approval attest(PrincipalContext actor,Key key,Snapshot own,Producer get) {
      return read(producer,actor,key,own,get);
    }
    void recheck(Key key,ObjectNode request,Snapshot before,Approval approval) {
      check(approval.producer()==producer && before.equals(snapshot(key,request,producer)));
      var grant=approval.draft().grant();
      var stream=grant.path("events").path(producer.name());
      check(control(before).toString().equals(text(stream.get(stream.size()-1),"eventId")));
    }
    abstract UUID control(Snapshot own);
  }

  private final class PublicationOwner extends Owner {
    PublicationOwner() { super(ONBOARDING); }
    @Override UUID control(Snapshot own) {
      var event=own.local().history().onboarding().getLast().wire();
      check(own.basis().slot().publicationId().toString().equals(text(own.basis().request(),"publicationId")));
      return uuid(text(event,"eventId"));
    }
  }

  private final class AuthorizationOwner extends Owner {
    AuthorizationOwner() { super(AUTHORIZATION); }
    @Override UUID control(Snapshot own) {
      check(!own.local().ingestionAudit().id().equals(own.local().udpAudit().id()));
      return own.local().ingestionAudit().id();
    }
  }

  private Approval read(Producer producer,PrincipalContext actor,Key key,Snapshot snapshot,Producer get) {
    caller(actor,key,get==null?"ouf.onboarding.lot-grant.request":
        "ouf."+get.name().toLowerCase(Locale.ROOT)+".ingestion-decision.read");
    var basis=snapshot.basis();
    var facts=basis.facts();
    var local=snapshot.local();
    var until=instant(facts,"attestationExpiresAt");
    var installed=probe(key,producer,"INSTALLED",snapshot.installed(),null,until);
    var proof=installed.response();
    verifyJob(proof,facts,snapshot.installed().get("attestationRef"),facts.has("extensions"));
    var input=new Input(facts,local.archive(),basis.request(),basis.slot(),producer==ONBOARDING?proof:null,
        producer==AUTHORIZATION?proof:null,local.history(),basis.profile(),basis.listChanges());
    var draft=prepareOwner(input,clock.instant(),producer);
    var headProbe=probe(key,producer,"HEAD",snapshot.head(),get==null?basis:null,until);
    var head=headProbe.response();
    if (get==null && !canonical(basis.request().get("base")).equals(canonical(head))) {
      // Unknown/malformed responses and identity drift are not evidence of a definitive rejection.
      validateBase(head);
      bound(key,head.required("scope"));
      if (!snapshot.head().required("partitionKey").equals(head.required("partitionKey"))) throw new SecurityException();
      tx.executeWithoutResult(status->slots.orElseThrow().reject(key,basis,"HEAD_CONFLICT"));
      throw SourceApiConversation.conflict("ROW_HEAD_CONFLICT");
    }
    return new Approval(producer,hash(basis.request()),snapshot.binding(),proof.deepCopy(),head.deepCopy(),draft,
        installed.generation(),headProbe.generation());
  }

  private RowControlGateway.Probe probe(Key key,Producer producer,String operation,ObjectNode query,Basis pending,
                                         Instant until) {
    return gateway.periodicRead(key.tenant(),key.source(),producer.name(),operation,query.deepCopy(),
        ()->tx.execute(status->evidence.beginProbe(key,producer.name(),operation)),
        failure->tx.executeWithoutResult(status->{
          // U also refuses once the attestation has expired. That is the end of a day, not a veto to remember for ever.
          // Near that moment the two clocks may disagree: it is asked again.
          if ("SOURCE_ADMISSION_DENIED".equals(failure.code())) {
            if (!clock.instant().plus(RowRenewals.SKEW).isBefore(until))
              throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
            evidence.invalidate(key,producer.name(),operation,hash(query));
          }
          if (pending!=null && failure.reason()!=null)
            slots.orElseThrow().reject(key,pending,failure.reason());
        }));
  }

  // Only an existing GET can follow the same promotion. U and the immutable local COMPLETE must agree.
  static void verifyHead(JsonNode request,JsonNode head,boolean get,Optional<String> outcome) {
    var expected=(ObjectNode)request.required("base").deepCopy();
    if (get && outcome.isPresent() && !canonical(expected).equals(canonical(head))) {
      var lot=request.required("lot");
      for (String field:List.of("sequenceNo","lotId","ingestionRunId")) expected.set(field,lot.required(field));
      expected.put("outcomeHash",outcome.get()).put("visibleHash",hash(JSON.createArrayNode().add("visible").add(outcome.get())));
    }
    if (!canonical(expected).equals(canonical(head)))
      throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
          org.springframework.http.HttpStatus.CONFLICT,"ROW_HEAD_CONFLICT","Testa del lotto non concorde");
  }
}
