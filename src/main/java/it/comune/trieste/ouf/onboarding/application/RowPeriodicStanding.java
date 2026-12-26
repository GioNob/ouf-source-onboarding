package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry.CurrentRead;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Whether the approval of a periodic source still holds at this instant, also after the day of its attestations.
 * One of three answers, and never a fourth:
 * <ul>
 * <li>CLOSED: a recorded fact ends it (refusal, withdrawal, replacement, expired consent). It never comes back;
 * <li>WAITING: something has not been proven now. Nothing is written about it, and the question can be repeated;
 * <li>HELD: source, model, owner and permissions have been verified now, until the instant given.
 * </ul>
 */
final class RowPeriodicStanding {
  /** Not proven now. {@code reservation}: Ingestion needs a new one before anything else can be verified. */
  static final class Waiting extends RuntimeException {
    final boolean reservation;
    Waiting(boolean reservation) {
      super("ROW_PERIODIC_WAIT",null,false,false);
      this.reservation=reservation;
    }
  }

  record Publication(UUID id,UUID receipt,String ref,String closed,Instant consent,long withdrawal) {}
  record Readers(CurrentRead ingestion,CurrentRead udp) {}
  record Held(Publication publication,RowPeriodicEvidence.Approved approved,ObjectNode facts,Instant until) {}

  private final JdbcClient db;
  private final AuthorizationPolicyRegistry registry;
  private final RowPeriodicEvidence evidence;
  private final RowPeriodicPreflight reservations;
  private final String reader,udp;

  RowPeriodicStanding(JdbcClient db,AuthorizationPolicyRegistry registry,RowPeriodicPreflight reservations,String reader,String udp) {
    this.db=db;
    this.registry=registry;
    this.reservations=reservations;
    this.reader=reader;
    this.udp=udp;
    this.evidence=new RowPeriodicEvidence(db,registry,reader,udp);
  }

  // Recorded facts only. A missing answer, an expired proof or a permission that cannot be read now is not one of them.
  private static final String PUBLICATION="""
      select f.publication_id,k.receipt_id,b.bundle_ref,d.consent_until,
        coalesce(ouf_onboarding.row_withdrawal_head(f.tenant_id,f.source_id),-1) withdrawal,
        case
          when s.status='DISABLED' or v.state='REVOKED' or k.decision<>'CONFIRMED' or a.status<>'CONFIRMED'
            or exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=b.bundle_ref)
            or exists(select from ouf_authorization.row_iam_revocation
              where tenant_id=f.tenant_id and source_id=f.source_id)
            or exists(select from ouf_onboarding.row_control_event
              where tenant_id=f.tenant_id and source_id=f.source_id and bundle_ref=b.bundle_ref and not allowed)
            then 'REVOKED'
          when not p.active or v.state<>'ACTIVE'
            or exists(select from ouf_onboarding.row_model_history m join ouf_onboarding.row_model_history newer
              using(tenant_id,analysis_id) where m.tenant_id=b.tenant_id and m.analysis_id=b.analysis_id
                and m.event_id::text=c.archive::jsonb#>>'{thsApproval,decisionId}' and newer.version>m.version)
            then 'SUPERSEDED'
          when r.vetoed_at is not null then 'VETO'
          when exists(select from ouf_onboarding.row_lot_outcome o join ouf_onboarding.row_lot_conflict using(lot_key)
            where o.bundle_ref=b.bundle_ref) then 'CONFLICT'
          when d.consent_until<=clock_timestamp() then 'CONSENT_EXPIRED'
        end closed
      from ouf_onboarding.row_periodic_preflight f
      join ouf_onboarding.api_conversation_cadence k using(publication_id)
      join ouf_onboarding.source s on s.source_id=f.source_id
      join ouf_onboarding.published_configuration p on p.publication_id=f.publication_id and p.source_id=f.source_id
      join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
      join ouf_onboarding.row_mapping_bundle b on (b.publication_id,b.tenant_id,b.source_id)=(f.publication_id,f.tenant_id,f.source_id)
      join ouf_onboarding.row_mapping_check c on c.publication_id=f.publication_id
      join ouf_onboarding.managed_onboarding_review q on q.challenge_id=c.challenge_id and q.readiness_generation=c.generation
      join ouf_onboarding.approval_challenge a on a.challenge_id=c.challenge_id
      join ouf_onboarding.approval_decision d on d.challenge_id=a.challenge_id and d.decision='APPROVE'
      left join ouf_onboarding.row_periodic_renewal r on r.publication_id=f.publication_id
      where f.tenant_id=:t and f.source_id=:s and f.scope_hash=:h
      """;

  Optional<Publication> publication(Key key) {
    return db.sql(PUBLICATION).param("t",key.tenant()).param("s",key.source())
        .param("h",key.scopeHash()).query((r,n)->new Publication(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
            r.getString(3),r.getString(6),r.getTimestamp(4)==null?null:r.getTimestamp(4).toInstant(),r.getLong(5))).optional();
  }

  ObjectNode scope(UUID publication) {
    return (ObjectNode)parse(db.sql("select candidate from ouf_onboarding.row_periodic_preflight where publication_id=:p")
        .param("p",publication).query(String.class).single().getBytes(java.nio.charset.StandardCharsets.UTF_8))
        .at("/mapping/scope");
  }

  void lock(Key key) { evidence.lock(key); }

  /** The identities that read, with the permission each has now. Outside transactions: it may ask another service. */
  Readers readers(Key key,String ref) {
    try { return new Readers(read(key,ref,reader),read(key,ref,udp)); }
    catch (SecurityException unproven) { throw new Waiting(false); }
  }

  CurrentRead read(Key key,String ref,String client) { return registry.currentRead(key.tenant(),key.source(),ref,client); }

  /** As {@link #reserved}, and UDP too holds the decisions of now. */
  Optional<Held> held(Key key,Publication x,com.fasterxml.jackson.databind.JsonNode scope,Readers readers) {
    var reserved=reserved(key,x,scope,readers);
    if (reserved.isEmpty()) return reserved;
    var limits=db.sql("""
        select distinct on (e.stream) e.fresh_until from ouf_onboarding.row_live_decision e
        join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id and d.recipient='UDP' and d.state='ACK'
        where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:r
          and (e.operation='PUBLISH' or e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP'))
        order by e.stream,e.sequence desc
        """).param("t",key.tenant()).param("s",key.source()).param("r",x.ref())
        .query((r,n)->r.getTimestamp(1).toInstant()).list();
    if (limits.size()!=2) throw new Waiting(false); // The renewal of what UDP holds is on its way.
    var held=reserved.get();
    return Optional.of(new Held(x,held.approved(),held.facts(),earliest(held.until(),limits)));
  }

  private static Instant earliest(Instant until,List<Instant> limits) {
    for (var limit:limits) if (limit.isBefore(until)) until=limit;
    if (!until.isAfter(Instant.now())) throw new Waiting(false);
    return until;
  }

  /**
   * Approval, permissions and reservation of Ingestion. The caller holds {@link #lock}. A permission removed by the
   * policy is recorded here, so the caller must commit.
   */
  Optional<Held> reserved(Key key,Publication x,com.fasterxml.jackson.databind.JsonNode scope,Readers readers) {
    var approval=permitted(key,x,scope,readers);
    if (approval.isEmpty()) return Optional.empty();
    var until=approval.get().until();
    var approved=approval.get().approved();
    try {
      if (reservations.due(x.id())) throw new Waiting(true);
    } catch (SecurityException | IllegalArgumentException drift) { throw new Waiting(true); }
    ObjectNode facts;
    try {
      var frozen=reservations.read(key.tenant(),key.source(),x.id());
      var bare=approved.archive().deepCopy();
      ((ObjectNode)bare.required("evidence")).remove("attestations");
      check(frozen.acknowledged() && canonical(frozen.candidate()).equals(canonical(bare)));
      facts=frozen.facts();
    } catch (SecurityException | IllegalArgumentException unproven) { throw new Waiting(true); }
    var limits=new ArrayList<>(List.of(instant(facts,"expiresAt")));
    if (x.consent()!=null) limits.add(x.consent());
    return Optional.of(new Held(x,approved,facts,earliest(until,limits)));
  }

  record Permission(RowPeriodicEvidence.Approved approved,Instant until) {}

  Optional<Permission> permitted(Key key,Publication x,com.fasterxml.jackson.databind.JsonNode scope,Readers readers) {
    Instant until=null;
    boolean removed=false;
    RowPeriodicEvidence.Approved approved;
    try {
      approved=evidence.approved(key,scope,x.id(),x.receipt(),false);
      for (var entry:Map.of(MappingReader.INGESTION_RUNTIME,readers.ingestion(),MappingReader.UDP,readers.udp()).entrySet()) {
        var end=registry.periodicReadUntil(entry.getValue(),key.tenant(),key.source(),x.ref(),entry.getKey());
        removed|=end.isEmpty();
        if (end.isPresent() && (until==null || end.get().isBefore(until))) until=end.get();
      }
    } catch (SecurityException | IllegalArgumentException unproven) { throw new Waiting(false); }
    if (removed) return Optional.empty();
    return Optional.of(new Permission(approved,until));
  }

  private void row(UUID publication) {
    db.sql("insert into ouf_onboarding.row_periodic_renewal(publication_id) values(:p) on conflict do nothing")
        .param("p",publication).update();
  }

  /** Somebody is waiting for a new reservation. One request or many, only one is sent. */
  void want(UUID publication) {
    row(publication);
    db.sql("""
        update ouf_onboarding.row_periodic_renewal set preflight_at=clock_timestamp(),preflight_failures=0
        where publication_id=:p and preflight_at is null
        """).param("p",publication).update();
  }

  void veto(UUID publication) {
    row(publication);
    db.sql("""
        update ouf_onboarding.row_periodic_renewal set vetoed_at=clock_timestamp()
        where publication_id=:p and vetoed_at is null
        """).param("p",publication).update();
  }

  /** For the examination of one publication by one instance at a time. */
  void open(UUID publication) { row(publication); }
}
