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
  private final RowPeriodicAttestations attestations;
  private final RowPeriodicPreflight reservations;

  RowPeriodicRecheck(JdbcClient db,AuthorizationPolicyRegistry registry,RowControlGateway gateway,TransactionTemplate tx,
      Slots slots,RowPeriodicPreflight reservations) {
    this.db=db;
    this.registry=registry;
    this.gateway=gateway;
    this.tx=tx;
    this.slots=slots;
    this.standing=new RowPeriodicStanding(db,registry,reservations);
    this.reservations=reservations;
    this.attestations=new RowPeriodicAttestations(db,tx,standing,gateway,registry,slots);
    this.enabled=reservations.enabled();
  }

  boolean closed(Key key) {
    return standing.publication(key).filter(x->x.closed()!=null).isPresent();
  }

  void beforeLot(Key key,ObjectNode request) {
    if (!enabled) throw RowCsvExecution.pending();
    attestations.lot(key,request);
  }

  // A grant already issued cannot be reconstructed with different routes, a different P or newer event heads.
  boolean revalidate(Key key,ObjectNode grant) {
    // Grants issued before compact histories keep their original hash for the whole lot.
    if (grant.at("/events/ONBOARDING").size()>1 || grant.at("/events/AUTHORIZATION").size()>1) return true;
    var publication=uuid(text(grant,"publicationId"));
    try {
      if (reservations.due(publication)) return true;
    } catch (IllegalArgumentException | SecurityException unavailable) { return true; }
    return db.sql("""
        select exists(select from ouf_onboarding.row_periodic_current c
          join ouf_onboarding.row_periodic_preflight_issue i using(publication_id)
          where c.scope_hash=:h and c.publication_id=:p and i.sequence_no>1
            and not exists(select from ouf_onboarding.row_periodic_attestation a where a.request_hash=c.request_hash
              and a.preflight_hash=i.preflight_hash)
            and not exists(select from ouf_onboarding.row_periodic_preflight_issue n
              where n.publication_id=i.publication_id and n.sequence_no>i.sequence_no))
          or exists(select from ouf_onboarding.row_periodic_current c
            join ouf_onboarding.row_periodic_attestation a using(request_hash)
            where c.scope_hash=:h and c.publication_id=:p and a.valid_until>clock_timestamp()
              and (select count(*) from ouf_onboarding.row_periodic_confirmed e
                where e.event_id in (a.publish_id,a.ingestion_id,a.udp_id))<>3)
        """).param("h",key.scopeHash()).param("p",publication).query(Boolean.class).single();
  }

  void beforeDecision(Key key,ObjectNode request) { attestations.current(key,request); }

  void install(Key key,UUID prior) { attestations.install(key,prior); }

  /** The caller has verified the form of the request and that UDP is asking. */
  ObjectNode recheck(PrincipalContext actor,ObjectNode body) {
    var scope=body.required("scope");
    var key=new Key(actor.tenantId(),text(scope,"sourceId"),hash(scope).substring(7));
    tx.executeWithoutResult(status->registry.requirePeriodicCandidate(actor,key.source(),CANDIDATE));
    var x=standing.publication(key).orElseThrow(SecurityException::new);
    if (x.closed()!=null) return denied(body,x.closed());
    return waiting(x.id(),()->{
      var checked=checked(key,x.id(),"INGESTION_RUNTIME",null,()->review(actor,key,x,scope,body));
      if (checked.closed()!=null) return denied(body,checked.closed());
      long end=RowPeriodicGrant.recheckDeadline(Instant.now(),checked.held().until());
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
  Instant confirm(Key key,String consumer,java.sql.Timestamp lease) {
    var x=standing.publication(key).orElse(null);
    if (x==null || x.closed()!=null) return null;
    java.util.function.Supplier<Review> review=()->{
      var readers=standing.readers(key,x.ref());
      return tx.execute(status->{
        standing.lock(key);
        var now=standing.publication(key).orElseThrow(SecurityException::new);
        if (now.closed()!=null) return new Review(now.closed(),null);
        return standing.reserved(key,now,standing.scope(now.id()),readers).map(held->new Review(null,held))
            .orElseGet(()->new Review("REVOKED",null));
      });
    };
    var result=checked(key,x.id(),consumer,lease,review);
    if(result.closed()!=null) return null;
    if ("INGESTION_RUNTIME".equals(consumer) && db.sql("select ouf_onboarding.row_periodic_missing_reader(:r)")
        .param("r",x.ref()).query(Boolean.class).single()) {
      // Neither consumer has to invent a grant to ask for a new check. Both replies belong to this lease.
      var udp=checked(key,x.id(),"UDP",lease,review,"check_at");
      if (udp.closed()!=null) return null;
      var pair=JSON.createArrayNode().add(result.answer()).add(udp.answer());
      var readers=standing.readers(key,x.ref());
      tx.executeWithoutResult(status->{
        standing.lock(key);
        requireLease(x.id(),"check_at",lease);
        var now=standing.publication(key).orElseThrow(SecurityException::new);
        if (now.closed()!=null) return;
        var held=standing.reserved(key,now,standing.scope(x.id()),readers);
        if (held.isEmpty()) return;
        var last=held.get();
        for (var reply:List.of(result,udp))
          if (!last.facts().equals(reply.held().facts()) || !last.approved().equals(reply.held().approved()))
            throw new RowPeriodicStanding.Waiting(false);
        var end=Collections.min(List.of(last.until(),result.held().until(),udp.held().until()));
        if (!end.isAfter(Instant.now())) throw new RowPeriodicStanding.Waiting(false);
        db.sql("insert into ouf_onboarding.row_periodic_initial(preflight_hash,proofs,valid_until) values(:h,:proof,:end)")
            .param("h",hash(last.facts())).param("proof",canonical(pair)).param("end",java.sql.Timestamp.from(end)).update();
        registry.firstPeriodicReads(readers.ingestion(),readers.udp(),key.tenant(),key.source(),x.ref());
      });
    }
    return result.held().until();
  }

  /** The consumer check between two reviews: everything may change while it answers. */
  private Review checked(Key key,UUID publication,String consumer,java.sql.Timestamp lease,
                         java.util.function.Supplier<Review> review) {
    return checked(key,publication,consumer,lease,review,"UDP".equals(consumer)?"udp_at":"check_at");
  }

  private void requireLease(UUID publication,String column,java.sql.Timestamp lease) {
    if (lease!=null && !db.sql("select exists(select from ouf_onboarding.row_periodic_renewal where "
        +"publication_id=:p and "+column+"=:mine and clock_timestamp()<:mine for update)")
        .param("p",publication).param("mine",lease).query(Boolean.class).single()) throw new RowPeriodicStanding.Waiting(false);
  }

  private Review checked(Key key,UUID publication,String consumer,java.sql.Timestamp lease,
                         java.util.function.Supplier<Review> review,String column) {
    var first=review.get();
    if (first.closed()!=null) return first;
    var archive=first.held().approved().archive();
    boolean udp="UDP".equals(consumer);
    var expected=archive.at(udp?"/evidence/attestations/1":"/evidence/attestations/0");
    var bare=archive.deepCopy();
    ((ObjectNode)bare.required("evidence")).remove("attestations");
    var answer=repeated(key,bare,first.held(),consumer);
    if (answer!=null && answer.path("compatible").isBoolean() && !answer.path("compatible").booleanValue()
        && same(answer.deepCopy().put("compatible",true),expected)) {
      tx.executeWithoutResult(status->{
        standing.lock(key);
        requireLease(publication,column,lease);
        standing.requireReservation(publication,hash(first.held().facts()));
        standing.veto(publication);
      });
      return new Review("VETO",null);
    }
    var last=review.get();
    if (last.closed()!=null) return last;
    if (!first.held().facts().equals(last.held().facts())) throw new RowPeriodicStanding.Waiting(false);
    var held=last.held();
    if (answer==null || !same(answer,expected) || !archive.equals(held.approved().archive()))
      throw new RowPeriodicStanding.Waiting(false);
    var until=expiry(answer);
    return new Review(null,until.isBefore(held.until())
        ?new RowPeriodicStanding.Held(held.publication(),held.approved(),held.facts(),until):held,answer);
  }

  /** The decision on a grant whose day is over. The caller has verified who asks, and that the grant is the current one. */
  ObjectNode decision(Key key,ObjectNode grant,RowPeriodicControl.Producer producer,PrincipalContext actor) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new SecurityException();
    var x=standing.publication(key).orElseThrow(SecurityException::new);
    if (x.closed()!=null) return RowIngestionDecision.response(grant,producer.name(),false);
    return waiting(x.id(),()->{
      if (!enabled) throw new RowPeriodicStanding.Waiting(false); // Switched off, not refused.
      var readers=standing.readers(key,x.ref());
      return tx.execute(status->{
        standing.lock(key);
        var now=standing.publication(key).orElseThrow(SecurityException::new);
        registry.requirePeriodicReader(actor,key.source(),it.comune.trieste.ouf.onboarding.authorization.MappingReader.INGESTION_RUNTIME);
        if (now.closed()!=null) return RowIngestionDecision.response(grant,producer.name(),false);
        var held=standing.held(key,now,grant.required("scope"),readers);
        if (held.isEmpty()) return RowIngestionDecision.response(grant,producer.name(),false);
        // The grant is the original one: identities and content must still be the ones it was issued for.
        for (String field:List.of("scope","bundleHash","candidateHash","evidenceHash","onboardingClient","generation","withdrawalSequence"))
          check(grant.required(field).equals(held.get().facts().get(field)));
        check(now.id().toString().equals(text(grant,"publicationId")));
        check(slots.current(key).map(current->completeHash(current).equals(completeHash(grant))).orElse(false));
        // The presented peer was authenticated against the installed pin. The grant keeps the pin of its own P.
        if (!db.sql("""
            select exists(select from ouf_onboarding.row_periodic_preflight_issue i
              join ouf_onboarding.row_periodic_ack a using(preflight_hash)
              where i.publication_id=:p and i.facts::jsonb->>'gatewayCertificateSha256'=:pin)
              and not exists(select from ouf_onboarding.row_periodic_renewal
                where publication_id=:p and (preflight_at is not null or check_at is not null))
            """).param("p",now.id()).param("pin",digest(grant,"gatewayCertificateSha256")).query(Boolean.class).single())
          throw new RowPeriodicStanding.Waiting(false);
        var original=instant(grant,"expiresAt");
        if (original.isAfter(Instant.now())) {
          if (original.isAfter(held.get().until())) throw new RowPeriodicStanding.Waiting(false);
          return RowPeriodicControl.yes(grant,producer);
        }
        // Microseconds, as every other instant of a periodic grant: the clock may be finer.
        return RowIngestionDecision.renewed(grant,producer.name(),held.get().until().truncatedTo(ChronoUnit.MICROS),
            now.consent(),Instant.now().truncatedTo(ChronoUnit.MICROS));
      });
    });
  }

  /** A failure of the question refuses nothing: only an answer about what was approved does. */
  private ObjectNode repeated(Key key,ObjectNode bare,RowPeriodicStanding.Held held,String consumer) {
    try {
      return gateway.check(key.tenant(),key.source(),consumer,"CHECK",bare,()->held.until().isAfter(Instant.now()));
    } catch (SourceApiFetchPort.Failure failure) {
      if (failure.transientFailure()) throw failure; // It says itself how long to wait.
      throw new RowPeriodicStanding.Waiting(false);
    }
  }

  private record Review(String closed,RowPeriodicStanding.Held held,ObjectNode answer) {
    Review(String closed,RowPeriodicStanding.Held held) { this(closed,held,null); }
  }

  private Review review(PrincipalContext actor,Key key,RowPeriodicStanding.Publication seen,JsonNode scope,ObjectNode body) {
    if (!enabled) throw new RowPeriodicStanding.Waiting(false); // Switched off, not refused.
    var readers=standing.readers(key,seen.ref());
    return tx.execute(status->{
      standing.lock(key);
      var permission=registry.requirePeriodicCandidate(actor,key.source(),CANDIDATE);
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
      var proof=held.get();
      if(permission.isPresent() && permission.get().isBefore(proof.until()))
        proof=new RowPeriodicStanding.Held(proof.publication(),proof.approved(),proof.facts(),permission.get());
      return new Review(null,proof);
    });
  }

  /** Until when a new check is valid. One that does not say it readably is not valid. */
  private static Instant expiry(ObjectNode fresh) {
    try { return Instant.parse(fresh.path("expiresAt").asText()); }
    catch (java.time.DateTimeException unreadable) { return Instant.MIN; }
  }

  /** The same check of Ingestion, repeated: only its validity is new. */
  static boolean same(ObjectNode fresh,JsonNode stored) {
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
