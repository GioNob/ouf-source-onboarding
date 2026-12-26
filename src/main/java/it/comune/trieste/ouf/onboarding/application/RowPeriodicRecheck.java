package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

/**
 * D-166 for periodic sources: what UDP and Ingestion ask about a lot that is still waiting when the day of its
 * attestation is over. The forms are the ones already used for a file, `ouf.lot-recheck.v1` and the renewed decision.
 * Nothing here extends an expired proof: the approval of the person is verified again, with the permissions of now and
 * a new check by Ingestion, for the one effect that has not been produced yet.
 */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowPeriodicRecheck {
  private static final String CANDIDATE="ouf.onboarding.lot-candidate.read";
  private final JdbcClient db;
  private final AuthorizationPolicyRegistry registry;
  private final RowControlGateway gateway;
  private final TransactionTemplate tx;
  private final Slots slots;
  private final RowPeriodicStanding standing;
  private final boolean enabled;

  RowPeriodicRecheck(JdbcClient db,AuthorizationPolicyRegistry registry,RowControlGateway gateway,TransactionTemplate tx,
      Slots slots,RowPeriodicPreflight reservations,
      @Value("${ouf.onboarding.row-model.ingestion-client:}") String reader,
      @Value("${ouf.onboarding.row-model.udp-client:}") String udp) {
    this.db=db;
    this.registry=registry;
    this.gateway=gateway;
    this.tx=tx;
    this.slots=slots;
    this.standing=new RowPeriodicStanding(db,registry,reservations,reader,udp);
    this.enabled=reservations.enabled() && !reader.isBlank() && !udp.isBlank() && !reader.equals(udp);
  }

  /** The caller has verified the form of the request and that UDP is asking. */
  ObjectNode recheck(PrincipalContext actor,ObjectNode body) {
    var scope=body.required("scope");
    var key=new Key(actor.tenantId(),text(scope,"sourceId"),hash(scope).substring(7));
    tx.executeWithoutResult(status->registry.requireUdpCandidate(actor,key.source(),CANDIDATE));
    var x=standing.publication(key).orElseThrow(SecurityException::new);
    if (x.closed()!=null) return denied(body,x.closed());
    return waiting(x.id(),()->{
      var checked=checked(key,x.id(),()->review(actor,key,x,scope,body));
      if (checked.closed()!=null) return denied(body,checked.closed());
      long end=Math.min(System.currentTimeMillis()+30000,checked.held().until().toEpochMilli());
      if (end<=System.currentTimeMillis()) throw new RowPeriodicStanding.Waiting(false);
      var consent=checked.held().publication().consent();
      return JSON.createObjectNode().put("state","APPROVED").put("proofRef",UUID.randomUUID().toString())
          .put("validUntil",end).put("consentExpiresAt",consent==null?null:consent.toString())
          .<ObjectNode>set("request",body.deepCopy());
    });
  }

  /**
   * Ingestion checks the mapping again under its new reservation, also when nobody but itself is waiting: without this
   * check a lot stopped before its last row would never go on. Nothing to do once the approval is closed; otherwise it
   * returns only when Ingestion has answered about what was approved.
   */
  void confirm(Key key) {
    var x=standing.publication(key).orElse(null);
    if (x==null || x.closed()!=null) return;
    checked(key,x.id(),()->{
      var readers=standing.readers(key,x.ref());
      return tx.execute(status->{
        standing.lock(key);
        var now=standing.publication(key).orElseThrow(SecurityException::new);
        if (now.closed()!=null) return new Review(now.closed(),null);
        return standing.reserved(key,now,standing.scope(now.id()),readers).map(held->new Review(null,held))
            .orElseGet(()->new Review("REVOKED",null));
      });
    });
  }

  /** The check of Ingestion between two reviews: everything may change while it answers. */
  private Review checked(Key key,UUID publication,java.util.function.Supplier<Review> review) {
    var first=review.get();
    if (first.closed()!=null) return first;
    var archive=first.held().approved().archive();
    var expected=archive.at("/evidence/attestations/0");
    var bare=archive.deepCopy();
    ((ObjectNode)bare.required("evidence")).remove("attestations");
    var answer=repeated(key,bare,first.held());
    var last=review.get();
    if (last.closed()!=null) return last;
    if (answer!=null && answer.path("compatible").isBoolean() && !answer.path("compatible").booleanValue()
        && same(answer.deepCopy().put("compatible",true),expected)) {
      tx.executeWithoutResult(status->standing.veto(publication));
      return new Review("VETO",null);
    }
    var held=last.held();
    if (answer==null || !same(answer,expected) || !archive.equals(held.approved().archive()))
      throw new RowPeriodicStanding.Waiting(false);
    var until=expiry(answer);
    return until.isBefore(held.until())
        ?new Review(null,new RowPeriodicStanding.Held(held.publication(),held.approved(),held.facts(),until)):last;
  }

  /** The decision on a grant whose day is over. The caller has verified who asks, and that the grant is the current one. */
  ObjectNode decision(Key key,ObjectNode grant,RowPeriodicControl.Producer producer) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new SecurityException();
    var x=standing.publication(key).orElseThrow(SecurityException::new);
    if (x.closed()!=null) return RowIngestionDecision.response(grant,producer.name(),false);
    return waiting(x.id(),()->{
      if (!enabled) throw new RowPeriodicStanding.Waiting(false); // Switched off, not refused.
      var readers=standing.readers(key,x.ref());
      return tx.execute(status->{
        standing.lock(key);
        var now=standing.publication(key).orElseThrow(SecurityException::new);
        if (now.closed()!=null) return RowIngestionDecision.response(grant,producer.name(),false);
        var held=standing.held(key,now,grant.required("scope"),readers);
        if (held.isEmpty()) return RowIngestionDecision.response(grant,producer.name(),false);
        // The grant is the original one: identities and content must still be the ones it was issued for.
        for (String field:List.of("scope","bundleHash","candidateHash","evidenceHash","onboardingClient","gatewayCertificateSha256"))
          check(grant.required(field).equals(held.get().facts().get(field)));
        check(now.id().toString().equals(text(grant,"publicationId")));
        // Microseconds, as every other instant of a periodic grant: the clock may be finer.
        return RowIngestionDecision.renewed(grant,producer.name(),held.get().until().truncatedTo(ChronoUnit.MICROS),
            now.consent(),Instant.now().truncatedTo(ChronoUnit.MICROS));
      });
    });
  }

  /** A failure of the question refuses nothing: only an answer about what was approved does. */
  private ObjectNode repeated(Key key,ObjectNode bare,RowPeriodicStanding.Held held) {
    try {
      return gateway.check(key.tenant(),key.source(),"INGESTION_RUNTIME","CHECK",bare,()->held.until().isAfter(Instant.now()));
    } catch (SourceApiFetchPort.Failure failure) {
      if (failure.transientFailure()) throw failure; // It says itself how long to wait.
      throw new RowPeriodicStanding.Waiting(false);
    }
  }

  private record Review(String closed,RowPeriodicStanding.Held held) {}

  private Review review(PrincipalContext actor,Key key,RowPeriodicStanding.Publication seen,JsonNode scope,ObjectNode body) {
    if (!enabled) throw new RowPeriodicStanding.Waiting(false); // Switched off, not refused.
    var readers=standing.readers(key,seen.ref());
    return tx.execute(status->{
      standing.lock(key);
      registry.requireUdpCandidate(actor,key.source(),CANDIDATE);
      var x=standing.publication(key).orElseThrow(SecurityException::new);
      if (x.closed()!=null) return new Review(x.closed(),null);
      var held=standing.held(key,x,scope,readers);
      if (held.isEmpty()) return new Review("REVOKED",null);
      var archive=held.get().approved().archive();
      var mapping=archive.required("mapping");
      for (String k:List.of("scope","onboardingVersionId","configurationHash","configRevision","bundleHash"))
        if (!mapping.required(k).equals(body.get(k))) return new Review("CONTENT_CHANGED",null);
      if (!text(held.get().facts(),"candidateHash").equals(text(body,"candidateHash"))
          || !hash(archive.required("publication")).equals(text(body,"publicationHash"))
          || !archive.at("/evidence/attestations/1/attestationRef").equals(body.get("attestationRef")))
        return new Review("CONTENT_CHANGED",null);
      String effect=text(body,"effect");
      if ("INSTALL".equals(effect)) {
        // Only while the installation has no answer yet.
        if (!Set.of("READY","SENDING","PAUSED").contains(held.get().approved().install()))
          throw new RowPeriodicStanding.Waiting(false);
      } else {
        // One lot at a time: only the outcome of the last one may still have to be shown.
        var lot=slots.current(key).orElseThrow(()->new RowPeriodicStanding.Waiting(false)).required("lot");
        var outcome=RowPeriodicEvidence.outcome(db,lot).orElseThrow(()->new RowPeriodicStanding.Waiting(false));
        if (!effect.equals("PROMOTE:"+outcome)) return new Review("CONFLICT",null);
      }
      return new Review(null,held.get());
    });
  }

  /** Until when a new check is valid. One that does not say it readably is not valid. */
  private static Instant expiry(ObjectNode fresh) {
    try { return Instant.parse(fresh.path("expiresAt").asText()); }
    catch (java.time.DateTimeException unreadable) { return Instant.MIN; }
  }

  /** The same check of Ingestion, repeated: only its validity is new. */
  private static boolean same(ObjectNode fresh,JsonNode stored) {
    var expected=((ObjectNode)stored).deepCopy();
    if (!expiry(fresh).isAfter(Instant.now())) return false;
    expected.set("expiresAt",fresh.get("expiresAt"));
    return expected.equals(fresh);
  }

  private static ObjectNode denied(ObjectNode body,String reason) {
    return JSON.createObjectNode().put("state",reason).set("request",body.deepCopy());
  }

  private ObjectNode waiting(UUID publication,java.util.function.Supplier<ObjectNode> answer) {
    try { return answer.get(); }
    catch (RowPeriodicStanding.Waiting later) {
      // Outside the transaction that has found it missing, otherwise the request would be lost with it.
      if (later.reservation) tx.executeWithoutResult(status->standing.want(publication));
      throw RowCsvExecution.pending();
    }
  }
}
