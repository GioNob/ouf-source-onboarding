package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;

import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps an installed periodic source able to go on after the day of its attestations, while its approval holds.
 * The decisions held by UDP, as in {@link RowCsvRenewal}:
 * <ul>
 * <li>VALID: before half of the validity nothing is written; later, the next decisions;
 * <li>IN FLIGHT: the last decision has no answer yet, and nothing follows it;
 * <li>LOST: UDP never received it and it can no longer be sent. A new one takes its number;
 * <li>UNPROVEN: the permission cannot be verified now. Nothing is written, and the question is repeated.
 * </ul>
 * Ingestion needs a new reservation at expiry even if no lot has asked yet.
 * The check that Ingestion repeats under it: MISSING from that confirmation until Ingestion answers it. If the
 * reservation expires first, a new one is DUE and the check follows it.
 * UDP must also have a current CHECK before Ingestion can read HEAD. Its own expiry schedules the next check.
 */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowPeriodicRenewal {
  private static final int BATCH=50;
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowPeriodicRenewal.class);
  // What has ended for good. The other closures concern the effects still to be produced, not the data already shown.
  private static final Set<String> ENDED=Set.of("REVOKED","SUPERSEDED","VETO");
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final AuthorizationPolicyRegistry registry;
  private final RowPeriodicPreflight reservations;
  private final RowPeriodicStanding standing;
  private final RowPeriodicRecheck recheck;
  private final boolean enabled;

  RowPeriodicRenewal(JdbcClient db,TransactionTemplate tx,AuthorizationPolicyRegistry registry,RowPeriodicPreflight reservations,
      RowPeriodicRecheck recheck,@Value("${ouf.onboarding.row-model.ingestion-client:}") String reader,
      @Value("${ouf.onboarding.row-model.udp-client:}") String udp) {
    this.db=db;
    this.tx=tx;
    this.registry=registry;
    this.reservations=reservations;
    this.recheck=recheck;
    this.standing=new RowPeriodicStanding(db,registry,reservations,reader,udp);
    this.enabled=reservations.enabled() && !reader.isBlank() && !udp.isBlank() && !reader.equals(udp);
  }

  private record Due(UUID publication,Key key) {}

  @Scheduled(fixedDelay=2000,initialDelayString="${ouf.onboarding.row-control.periodic-renewal-initial-ms:5000}")
  void run() {
    if (!enabled) return;
    try {
      for (var due:decisions()) attempt(due,"renew",()->examine(due));
      requestExpired();
      for (var due:wanted()) leased(due,"preflight");
      for (var due:unchecked()) leased(due,"check");
      for (var due:udpChecks()) leased(due,"udp");
      for (var due:missing()) {
        try { recheck.install(due.key,due.prior); }
        catch (RuntimeException pending) {
          // IAM or a missing control can stop the attempt before CHECK has acquired its lease.
          // Preserve any lease/backoff recorded meanwhile, including a successor issued by another replica.
          db.sql("""
              update ouf_onboarding.row_periodic_renewal set proof_since=coalesce(proof_since,clock_timestamp()),
                proof_failures=least(1000,proof_failures+1),proof_reason=:reason,
                proof_at=clock_timestamp()+make_interval(secs=>:wait)
              where publication_id=:p and proof_at is not distinct from cast(:at as timestamptz)
                and preflight_at is null and vetoed_at is null
                and not exists(select from ouf_onboarding.row_lot_command where replaces=:prior)
              """).param("p",due.publication).param("prior",due.prior).param("at",due.at,java.sql.Types.TIMESTAMP)
              .param("reason",RowRetry.reason(pending)).param("wait",RowRetry.seconds(due.failures,pending)).update();
        }
      }
    } catch (RuntimeException unavailable) {
      LOG.warn("PERIODIC_RENEWAL_DELAYED cause={}",unavailable.getClass().getSimpleName());
    }
  }

  private void attempt(Due due,String cycle,Runnable step) {
    try { step.run(); }
    catch (RuntimeException failure) { // The others go on.
      LOG.warn("PERIODIC_RENEWAL_DELAYED publication={} cycle={} cause={}",due.publication,cycle,failure.getClass().getSimpleName());
      postpone(due.publication,cycle,failure,null);
    }
  }

  private record Missing(Key key,UUID prior,UUID publication,java.sql.Timestamp at,int failures) {}

  private List<Missing> missing() {
    return db.sql("""
        select f.tenant_id,f.source_id,f.scope_hash,j.event_id,f.publication_id,r.proof_at,r.proof_failures
        from ouf_onboarding.row_periodic_preflight f
        join ouf_onboarding.row_lot_command j on j.scope_hash=f.scope_hash and j.operation='INSTALL'
        join ouf_onboarding.row_lot_delivery d using(event_id)
        join ouf_onboarding.published_configuration p on p.publication_id=f.publication_id and p.active
        join ouf_onboarding.row_periodic_renewal r on r.publication_id=f.publication_id
        join ouf_onboarding.source s on s.source_id=f.source_id and s.status<>'DISABLED'
        where not exists(select from ouf_onboarding.row_periodic_stopped z where z.publication_id=f.publication_id)
          and d.state='BLOCKED' and d.absent_at is not null and j.fresh_until<=clock_timestamp()
          and not exists(select from ouf_onboarding.row_lot_command n where n.replaces=j.event_id)
          and not exists(select from ouf_onboarding.row_mapping_check c join ouf_onboarding.approval_decision a using(challenge_id)
            where c.publication_id=f.publication_id and a.consent_until<=clock_timestamp())
          and r.vetoed_at is null and r.preflight_at is null and r.check_at is null and r.udp_since is null
          and (r.proof_at is null or r.proof_at<=clock_timestamp())
          and ouf_onboarding.row_lot_ready(j.bundle_ref,'UDP')
        order by d.absent_at,j.event_id limit :n
        """).param("n",BATCH).query((r,i)->new Missing(new Key(r.getString(1),r.getString(2),r.getString(3)),
            r.getObject(4,UUID.class),r.getObject(5,UUID.class),r.getTimestamp(6),r.getInt(7))).list();
  }

  private List<Due> due(String sql) {
    return db.sql(sql).param("n",BATCH).query((r,i)->new Due(r.getObject(1,UUID.class),
        new Key(r.getString(2),r.getString(3),r.getString(4)))).list();
  }

  // A permission changed since the last examination comes first.
  private List<Due> decisions() {
    return due("""
        select f.publication_id,f.tenant_id,f.source_id,f.scope_hash from ouf_onboarding.row_periodic_preflight f
        join ouf_onboarding.published_configuration p on p.publication_id=f.publication_id and p.active
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id and v.state='ACTIVE'
        join ouf_onboarding.source s on s.source_id=f.source_id and s.status<>'DISABLED'
        join ouf_onboarding.row_lot_command j on j.scope_hash=f.scope_hash and j.operation='INSTALL'
          and j.replaces is null
        join ouf_authorization.active_policy_bundle a on a.singleton_key
        left join ouf_onboarding.row_periodic_renewal r on r.publication_id=f.publication_id
        where r.vetoed_at is null and (r.renew_at is null or r.renew_at<=clock_timestamp()
            or (r.renew_bundle,r.renew_version) is distinct from (a.bundle_id,a.version))
          and not exists(select from ouf_onboarding.row_periodic_stopped z where z.publication_id=f.publication_id)
        order by r.renew_at nulls first,f.publication_id limit :n
        """);
  }

  private void examine(Due due) {
    var seen=standing.publication(due.key).orElse(null);
    if (seen==null) return;
    if (seen.closed()!=null && ENDED.contains(seen.closed())) return;
    var readers=standing.readers(due.key,seen.ref());
    tx.executeWithoutResult(status->{
      // The same order as grants and revocation: practice, policy, source, then the row of this cycle.
      standing.lock(due.key);
      standing.open(due.publication);
      var row=db.sql("""
          select renew_at,renew_failures,renew_bundle,renew_version from ouf_onboarding.row_periodic_renewal
          where publication_id=:p for update
          """).param("p",due.publication).query().singleRow();
      var policy=registry.active().orElseThrow(SecurityException::new);
      boolean changed=!policy.bundleId().equals(row.get("renew_bundle"))
          || !Objects.equals(policy.version(),row.get("renew_version"));
      var planned=row.get("renew_at")==null?null:((java.sql.Timestamp)row.get("renew_at")).toInstant();
      var now=Instant.now();
      if (!changed && planned!=null && planned.isAfter(now)) return; // Another instance has just done it.
      int failures=changed?0:((Number)row.get("renew_failures")).intValue();
      Instant next=null; // NULL: wait for an answer, longer and longer.
      var x=standing.publication(due.key).orElseThrow(SecurityException::new);
      if (x.closed()!=null && ENDED.contains(x.closed())) next=now.plusSeconds(86400);
      else {
        var until=registry.periodicLimits(readers.ingestion(),readers.udp(),due.key.tenant(),due.key.source(),x.ref())
            .map(AuthorizationPolicyRegistry.PeriodicLimits::udp);
        if (until.isEmpty()) return; // Commit the denial before examining delivery or generations.
        if (x.closed()==null) {
          boolean drift;
          try { drift=reservations.changed(x.id()); }
          catch (SecurityException | IllegalArgumentException unproven) { drift=true; }
          if (drift) standing.want(x.id());
        }
        var held=new RowRenewals(db,due.key.tenant(),due.key.source(),x.ref());
        if (changed) held.wake();
        var publish=held.last("PUBLISH");
        var mapping=held.last("MAPPING_READ");
        var mirrored=db.sql("""
            select absent_at is not null from ouf_onboarding.row_control_delivery where event_id=:e
              and recipient='INGESTION_RUNTIME' and (state='ACK' or absent_at is not null)
            """).param("e",publish.event()).query(Boolean.class).optional();
        // Kept in the queue by the lot at work (RowDelivery), whatever its length: UDP must not wait with it.
        boolean queued=mirrored.isEmpty() && unsent(publish.event());
        if (publish.settled() && mapping.settled() && (mirrored.isPresent() || queued)) {
          // Nothing to gain when the permission itself ends with the decision.
          boolean longer=until.get().isAfter(mapping.until().plusSeconds(1));
          var start=planned==null || changed || failures>0?mapping.due(0.375):planned;
          if (mapping.lost() || publish.lost() || mirrored.orElse(false) || longer && !start.isAfter(now)) {
            if ((!queued || replaced(publish.event())) && registry.renewPeriodicRead(mapping.event(),readers.udp(),due.key.tenant(),due.key.source(),x.ref(),MappingReader.UDP,RowRenewals.SKEW))
              held.publish(publish.event());
          } else {
            // Spread: publications approved or recovered together do not stay together.
            next=longer?mapping.due(0.375+ThreadLocalRandom.current().nextDouble(0.125)):mapping.until();
            if (!next.isAfter(now)) next=now.plusSeconds(60);
          }
        }
      }
      if (next!=null) failures=0;
      else next=now.plusSeconds(RowRetry.seconds(failures++));
      db.sql("""
          update ouf_onboarding.row_periodic_renewal set renew_at=:next,renew_failures=least(1000,:n),
            renew_since=case when :n>0 then coalesce(renew_since,clock_timestamp()) end,renew_bundle=:b,renew_version=:v,
            udp_at=coalesce(udp_at,(select (c.archive::jsonb#>>'{attestations,1,expiresAt}')::timestamptz
              from ouf_onboarding.row_mapping_check c where c.publication_id=:p))
          where publication_id=:p
          """).param("next",java.sql.Timestamp.from(next)).param("n",failures).param("b",policy.bundleId())
          .param("v",policy.version()).param("p",due.publication).update();
    });
  }

  private static final String UNSENT="event_id=:e and recipient='INGESTION_RUNTIME' and state='READY' and attempts=0"
      +" and exists(select from ouf_onboarding.row_control_event where event_id=:e and renewal)";

  private boolean unsent(UUID event) {
    return db.sql("select exists(select from ouf_onboarding.row_control_delivery where "+UNSENT+")")
        .param("e",event).query(Boolean.class).single();
  }

  // Never sent, so certainly absent: its number goes to the next one. False when the queue has just taken it.
  private boolean replaced(UUID event) {
    return db.sql("update ouf_onboarding.row_control_delivery set state='BLOCKED',reason='SUPERSEDED_ABSENT',"
        +"absent_at=clock_timestamp() where "+UNSENT).param("e",event).update()==1;
  }

  // Ingestion reads P before it can even form a new request. An idle publication has no overdue grant to ask about.
  private void requestExpired() {
    db.sql("""
        insert into ouf_onboarding.row_periodic_renewal as current_cycle(publication_id,preflight_at)
        select f.publication_id,clock_timestamp()
        from ouf_onboarding.row_periodic_preflight f
        join ouf_onboarding.published_configuration p using(publication_id,source_id)
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id and v.state='ACTIVE'
        join ouf_onboarding.source s on s.source_id=f.source_id and s.status<>'DISABLED'
        join ouf_onboarding.row_mapping_bundle b on b.publication_id=f.publication_id
        join ouf_onboarding.row_mapping_check c on c.publication_id=f.publication_id
        join ouf_onboarding.approval_decision d on d.challenge_id=c.challenge_id and d.decision='APPROVE'
        join lateral (select (facts::jsonb->>'expiresAt')::timestamptz expiry
          from ouf_onboarding.row_periodic_preflight_issue where publication_id=f.publication_id
          order by sequence_no desc limit 1) i on true
        left join ouf_onboarding.row_periodic_renewal r on r.publication_id=f.publication_id
        where p.active and i.expiry<=clock_timestamp() and (d.consent_until is null or d.consent_until>clock_timestamp())
          and r.vetoed_at is null and r.check_at is null and r.preflight_at is null
          and not exists(select from ouf_onboarding.row_periodic_stopped z where z.publication_id=f.publication_id)
          and not exists(select from ouf_onboarding.row_model_history m where m.tenant_id=f.tenant_id and m.analysis_id=b.analysis_id
            and m.version>(c.archive::jsonb#>>'{thsApproval,version}')::bigint)
          and not exists(select from ouf_onboarding.row_lot_outcome o join ouf_onboarding.row_lot_conflict using(lot_key)
            where o.bundle_ref=b.bundle_ref)
        order by i.expiry,f.publication_id limit :n
        on conflict(publication_id) do update set preflight_at=excluded.preflight_at
          where current_cycle.preflight_at is null and current_cycle.check_at is null and current_cycle.vetoed_at is null
        """).param("n",BATCH).update();
  }

  private List<Due> wanted() {
    return due("""
        select f.publication_id,f.tenant_id,f.source_id,f.scope_hash from ouf_onboarding.row_periodic_renewal r
        join ouf_onboarding.row_periodic_preflight f using(publication_id)
        where r.preflight_at<=clock_timestamp() order by r.preflight_at,f.publication_id limit :n
        """);
  }

  private void leased(Due due,String cycle) {
    var mine=db.sql("update ouf_onboarding.row_periodic_renewal set "+cycle+"_at=clock_timestamp()+interval '2 minutes',"
        +cycle+"_since=coalesce("+cycle+"_since,clock_timestamp()) where publication_id=:p and "+cycle+"_at<=clock_timestamp()"
        +" returning "+cycle+"_at").param("p",due.publication).query(java.sql.Timestamp.class).optional();
    if (mine.isEmpty()) return;
    try {
      if ("udp".equals(cycle)) udpCheck(due,mine.get());
      else if ("check".equals(cycle)) check(due,mine.get());
      else reserve(due,mine.get());
    } catch (RuntimeException failure) {
      postpone(due.publication,cycle,failure,mine.get());
    }
  }

  private long permitted(Due due,java.sql.Timestamp mine) {
    var x=standing.publication(due.key).orElseThrow(SecurityException::new);
    var readers=standing.readers(due.key,x.ref());
    var withdrawal=tx.execute(status->{
      standing.lock(due.key);
      var now=standing.publication(due.key).orElseThrow(SecurityException::new);
      if (now.closed()!=null || !db.sql("""
          select exists(select from ouf_onboarding.row_periodic_renewal
            where publication_id=:p and preflight_at=:mine and preflight_at>clock_timestamp())
          """).param("p",x.id()).param("mine",mine).query(Boolean.class).single()) return null;
      var permission=standing.permitted(due.key,now,standing.scope(x.id()),readers);
      if (permission.isEmpty()) return null;
      var bare=permission.get().approved().archive().deepCopy();
      ((com.fasterxml.jackson.databind.node.ObjectNode)bare.required("evidence")).remove("attestations");
      if (!db.sql("""
          select exists(select from ouf_onboarding.row_periodic_preflight
            where publication_id=:p and candidate=:candidate)
          """).param("p",x.id()).param("candidate",RowJson.canonical(bare)).query(Boolean.class).single())
        throw new IllegalArgumentException("ROW_CANDIDATE");
      return Long.valueOf(now.withdrawal());
    });
    if (withdrawal==null) throw new SecurityException();
    return withdrawal;
  }

  private void reserve(Due due,java.sql.Timestamp mine) {
    var x=standing.publication(due.key).orElse(null);
    boolean open=x!=null && x.closed()==null;
    if (open && reservations.due(due.publication))
      reservations.renew(due.key.tenant(),due.key.source(),due.publication,mine,()->permitted(due,mine));
    db.sql("""
        update ouf_onboarding.row_periodic_renewal set preflight_at=null,preflight_failures=0,
          preflight_since=null,preflight_reason=null,check_at=case when :open then clock_timestamp() end,
          check_failures=0,check_since=null,udp_at=null,udp_since=null,udp_failures=0
        where publication_id=:p and preflight_at=:mine and preflight_at>clock_timestamp()
        """).param("open",open).param("p",due.publication).param("mine",mine).update();
  }

  private List<Due> unchecked() {
    return due("""
        select f.publication_id,f.tenant_id,f.source_id,f.scope_hash from ouf_onboarding.row_periodic_renewal r
        join ouf_onboarding.row_periodic_preflight f using(publication_id)
        where r.check_at<=clock_timestamp() order by r.check_at,f.publication_id limit :n
        """);
  }

  private void check(Due due,java.sql.Timestamp mine) {
    boolean open=standing.publication(due.key).filter(x->x.closed()==null).isPresent();
    boolean expired=open && reservations.due(due.publication);
    boolean verified=open && !expired && recheck.confirm(due.key,"INGESTION_RUNTIME",mine)!=null;
    // Only this check: another reservation may have asked for its own in the meantime.
    db.sql("""
        update ouf_onboarding.row_periodic_renewal set check_at=null,check_failures=0,check_since=null,
          udp_at=case when :verified then clock_timestamp() end,
          preflight_at=case when :expired then coalesce(preflight_at,clock_timestamp()) else preflight_at end
        where publication_id=:p and check_at=:mine and check_at>clock_timestamp()
        """).param("verified",verified).param("expired",expired).param("p",due.publication).param("mine",mine).update();
  }

  // Ingestion asks UDP for HEAD before requesting a grant. The UDP check may also end before P.
  private List<Due> udpChecks() {
    return due("""
        select f.publication_id,f.tenant_id,f.source_id,f.scope_hash from ouf_onboarding.row_periodic_renewal r
        join ouf_onboarding.row_periodic_preflight f using(publication_id)
        where r.udp_at<=clock_timestamp() and r.check_at is null and r.preflight_at is null and r.vetoed_at is null
        order by r.udp_at,f.publication_id limit :n
        """);
  }

  private void udpCheck(Due due,java.sql.Timestamp mine) {
    var publication=standing.publication(due.key);
    boolean open=publication.isPresent() && publication.get().closed()==null;
    boolean expired=open && reservations.due(due.publication);
    var until=!open || expired?null:recheck.confirm(due.key,"UDP",mine);
    db.sql("""
        update ouf_onboarding.row_periodic_renewal set udp_at=:next,udp_since=null,udp_failures=0,
          preflight_at=case when :expired then coalesce(preflight_at,clock_timestamp()) else preflight_at end
        where publication_id=:p and udp_at=:mine and udp_at>clock_timestamp()
        """).param("expired",expired).param("p",due.publication).param("mine",mine)
        .param("next",until==null?null:java.sql.Timestamp.from(until),java.sql.Types.TIMESTAMP).update();
  }

  private void postpone(UUID publication,String cycle,RuntimeException failure,java.sql.Timestamp mine) {
    standing.open(publication);
    int failures=db.sql("select "+cycle+"_failures from ouf_onboarding.row_periodic_renewal where publication_id=:p")
        .param("p",publication).query(Integer.class).single();
    var active=registry.active();
    db.sql("update ouf_onboarding.row_periodic_renewal set "+cycle+"_at=clock_timestamp()+make_interval(secs=>:wait),"
        +cycle+"_failures=least(1000,"+cycle+"_failures+1)"
        +","+cycle+"_since=coalesce("+cycle+"_since,clock_timestamp())"
        +("preflight".equals(cycle)?",preflight_reason=:reason":"")
        +("renew".equals(cycle)?",renew_bundle=:b,renew_version=:v":"")+" where publication_id=:p"
        +(mine==null?" and (renew_at is null or renew_at<=clock_timestamp() or (renew_bundle,renew_version) is distinct from (:b,:v))"
            :" and "+cycle+"_at=:mine"))
        .params(mine==null?Map.of():Map.of("mine",mine))
        .params("preflight".equals(cycle)?Map.of("reason",failure instanceof SecurityException || failure instanceof IllegalArgumentException?"CONFIGURATION":RowRetry.reason(failure)):Map.of())
        .param("wait",RowRetry.seconds(failures,failure)).param("p",publication)
        .params("renew".equals(cycle)?policy(active):Map.of()).update();
  }

  private static Map<String,Object> policy(Optional<AuthorizationPolicyRegistry.ActiveBundle> active) {
    var params=new HashMap<String,Object>();
    params.put("b",active.map(AuthorizationPolicyRegistry.ActiveBundle::bundleId).orElse(null));
    params.put("v",active.map(AuthorizationPolicyRegistry.ActiveBundle::version).orElse(null));
    return params;
  }
}
