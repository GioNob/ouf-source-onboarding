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
 * Three cycles for each publication. The decisions held by UDP, as in {@link RowCsvRenewal}:
 * <ul>
 * <li>VALID: before half of the validity nothing is written; later, the next decisions;
 * <li>IN FLIGHT: the last decision has no answer yet, and nothing follows it;
 * <li>LOST: UDP never received it and it can no longer be sent. A new one takes its number;
 * <li>UNPROVEN: the permission cannot be verified now. Nothing is written, and the question is repeated.
 * </ul>
 * The reservation of Ingestion: NOT NEEDED until a lot asks for it, then DUE until Ingestion confirms the new one.
 * The check that Ingestion repeats under it: MISSING from that confirmation until Ingestion answers it. If the
 * reservation expires first, a new one is DUE and the check follows it.
 * A closed approval leaves all of them.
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
  private final String udp;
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
    this.udp=udp;
    this.enabled=reservations.enabled() && !reader.isBlank() && !udp.isBlank() && !reader.equals(udp);
  }

  private record Due(UUID publication,Key key) {}

  @Scheduled(fixedDelay=2000,initialDelayString="${ouf.onboarding.row-control.periodic-renewal-initial-ms:5000}")
  void run() {
    if (!enabled) return;
    try {
      for (var due:decisions()) attempt(due,"renew",()->examine(due));
      for (var due:wanted()) attempt(due,"preflight",()->reserve(due));
      for (var due:unchecked()) attempt(due,"check",()->check(due));
    } catch (RuntimeException unavailable) {
      LOG.warn("PERIODIC_RENEWAL_DELAYED cause={}",unavailable.getClass().getSimpleName());
    }
  }

  private void attempt(Due due,String cycle,Runnable step) {
    try { step.run(); }
    catch (RuntimeException failure) { // The others go on.
      LOG.warn("PERIODIC_RENEWAL_DELAYED publication={} cycle={} cause={}",due.publication,cycle,failure.getClass().getSimpleName());
      postpone(due.publication,cycle,failure);
    }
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
        join ouf_onboarding.row_lot_delivery d on d.event_id=j.event_id and d.state='ACK'
        join ouf_authorization.active_policy_bundle a on a.singleton_key
        left join ouf_onboarding.row_periodic_renewal r on r.publication_id=f.publication_id
        where r.vetoed_at is null and (r.renew_at is null or r.renew_at<=clock_timestamp()
            or (r.renew_bundle,r.renew_version) is distinct from (a.bundle_id,a.version))
          and not exists(select from ouf_onboarding.row_control_event e where e.tenant_id=f.tenant_id and e.source_id=f.source_id
            and e.bundle_ref=j.bundle_ref and not e.allowed)
          and not exists(select from ouf_authorization.row_iam_revocation i where i.tenant_id=f.tenant_id and i.source_id=f.source_id
            and i.closes)
        order by r.renew_at nulls first,f.publication_id limit :n
        """);
  }

  private void examine(Due due) {
    var seen=standing.publication(due.key).orElse(null);
    if (seen==null) return;
    var read=ENDED.contains(String.valueOf(seen.closed()))?null:standing.read(due.key,seen.ref(),udp);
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
        var until=registry.periodicReadUntil(read,due.key.tenant(),due.key.source(),x.ref(),MappingReader.UDP);
        var held=new RowRenewals(db,due.key.tenant(),due.key.source(),x.ref());
        if (changed) held.wake();
        var publish=held.last("PUBLISH");
        var mapping=held.last("MAPPING_READ");
        if (until.isEmpty()) next=now.plusSeconds(86400); // The refusal has just been recorded: it closes the source.
        else if (publish.settled() && mapping.settled()) {
          // Nothing to gain when the permission itself ends with the decision.
          boolean longer=until.get().isAfter(mapping.until().plusSeconds(1));
          var start=planned==null || changed || failures>0?mapping.due(0.375):planned;
          if (mapping.lost() || publish.lost() || longer && !start.isAfter(now)) {
            if (registry.renewPeriodicRead(mapping.event(),read,due.key.tenant(),due.key.source(),x.ref(),MappingReader.UDP,RowRenewals.SKEW))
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
          update ouf_onboarding.row_periodic_renewal set renew_at=:next,renew_failures=least(1000,:n),renew_bundle=:b,renew_version=:v
          where publication_id=:p
          """).param("next",java.sql.Timestamp.from(next)).param("n",failures).param("b",policy.bundleId())
          .param("v",policy.version()).param("p",due.publication).update();
    });
  }

  private List<Due> wanted() {
    return due("""
        select f.publication_id,f.tenant_id,f.source_id,f.scope_hash from ouf_onboarding.row_periodic_renewal r
        join ouf_onboarding.row_periodic_preflight f using(publication_id)
        where r.preflight_at<=clock_timestamp() order by r.preflight_at,f.publication_id limit :n
        """);
  }

  private void reserve(Due due) {
    // One instance at a time. After a crash the next attempt starts by itself.
    if (db.sql("""
        update ouf_onboarding.row_periodic_renewal set preflight_at=clock_timestamp()+interval '2 minutes'
        where publication_id=:p and preflight_at<=clock_timestamp()
        """).param("p",due.publication).update()==0) return;
    var x=standing.publication(due.key).orElse(null);
    boolean open=x!=null && x.closed()==null;
    if (open && reservations.due(due.publication))
      reservations.renew(due.key.tenant(),due.key.source(),due.publication,()->
          standing.publication(due.key).filter(now->now.closed()==null).orElseThrow(SecurityException::new).withdrawal());
    // Together: a stop before this repeats the step, and the reservation already confirmed is not sent again.
    db.sql("""
        update ouf_onboarding.row_periodic_renewal set preflight_at=null,preflight_failures=0,
          check_at=case when :open then clock_timestamp() end,check_failures=0 where publication_id=:p
        """).param("open",open).param("p",due.publication).update();
  }

  private List<Due> unchecked() {
    return due("""
        select f.publication_id,f.tenant_id,f.source_id,f.scope_hash from ouf_onboarding.row_periodic_renewal r
        join ouf_onboarding.row_periodic_preflight f using(publication_id)
        where r.check_at<=clock_timestamp() order by r.check_at,f.publication_id limit :n
        """);
  }

  private void check(Due due) {
    var mine=db.sql("""
        update ouf_onboarding.row_periodic_renewal set check_at=clock_timestamp()+interval '2 minutes'
        where publication_id=:p and check_at<=clock_timestamp() returning check_at
        """).param("p",due.publication).query(java.sql.Timestamp.class).optional();
    if (mine.isEmpty()) return;
    boolean expired=reservations.due(due.publication);
    if (!expired) recheck.confirm(due.key);
    // Only this check: another reservation may have asked for its own in the meantime.
    db.sql("""
        update ouf_onboarding.row_periodic_renewal set check_at=null,check_failures=0,
          preflight_at=case when :expired then coalesce(preflight_at,clock_timestamp()) else preflight_at end
        where publication_id=:p and check_at=:mine
        """).param("expired",expired).param("p",due.publication).param("mine",mine.get()).update();
  }

  private void postpone(UUID publication,String cycle,RuntimeException failure) {
    standing.open(publication);
    int failures=db.sql("select "+cycle+"_failures from ouf_onboarding.row_periodic_renewal where publication_id=:p")
        .param("p",publication).query(Integer.class).single();
    var active=registry.active();
    db.sql("update ouf_onboarding.row_periodic_renewal set "+cycle+"_at=clock_timestamp()+make_interval(secs=>:wait),"
        +cycle+"_failures=least(1000,"+cycle+"_failures+1)"
        +("renew".equals(cycle)?",renew_bundle=:b,renew_version=:v":"")+" where publication_id=:p")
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
