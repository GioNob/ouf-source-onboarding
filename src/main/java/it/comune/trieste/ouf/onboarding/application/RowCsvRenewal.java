package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps promoted CSV data readable while the permission is valid. UDP shows them until the expiry of the last
 * decisions it received, so each publication is in one of these states:
 * <ul>
 * <li>VALID: before half of the validity nothing is written; later, the next decisions, if still permitted;
 * <li>IN FLIGHT: the last decision has no answer yet. Nothing follows it, so the sequence at UDP has no gap;
 * <li>LOST: UDP never received it and it can no longer be sent. A new one takes its number;
 * <li>CLOSING: the permission is missing. A decision valid for a few seconds hides the data. When the permission
 *     returns, a normal one shows the same data again.
 * </ul>
 * Revocation, withdrawal and deactivation leave the cycle: no row is selected.
 */
@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class RowCsvRenewal {
  // Long enough to be delivered before its expiry, see RowDelivery.MARGIN_SECONDS.
  static final Duration CLOSING=Duration.ofSeconds(RowDelivery.MARGIN_SECONDS+10);
  // UDP refuses for good a decision that starts in its future: room for the difference between clocks.
  private static final Duration SKEW=Duration.ofSeconds(5);
  private static final int BATCH=50,QUEUE=20;
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowCsvRenewal.class);

  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final boolean connected;
  private final AuthorizationPolicyRegistry registry;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private VisibilityDelivery visibility;
  @Value("${ouf.onboarding.row-model.udp-client:}") private String udp;
  @Value("${ouf.onboarding.row-model.workload-tenant:}") private String tenant;

  RowCsvRenewal(JdbcClient db,TransactionTemplate tx,Optional<RowControlGateway> channel,AuthorizationPolicyRegistry registry) {
    this.db=db;
    this.tx=tx;
    this.connected=channel.isPresent();
    this.registry=registry;
  }

  // A permission changed since the last examination comes first.
  private static final String DUE="""
      from ouf_onboarding.csv_execution x
      join ouf_onboarding.csv_practice p on p.practice_id=x.practice_id and p.tenant_id=:t
      join ouf_onboarding.published_configuration c on c.publication_id=x.publication_id and c.active
      join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id and v.state='ACTIVE'
      join ouf_onboarding.source s on s.source_id=p.source_id and s.status<>'DISABLED'
      join ouf_onboarding.row_mapping_bundle b on b.publication_id=x.publication_id
      join ouf_authorization.active_policy_bundle a on a.singleton_key
      where x.phase='VISIBLE' and x.incident is null
        and (x.renew_at is null or x.renew_at<=clock_timestamp()
          or (x.renew_bundle,x.renew_version) is distinct from (a.bundle_id,a.version))
        and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where tenant_id=:t and source_id=p.source_id)
        and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=p.source_id and closes)
        and not exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=p.source_id and not allowed)
      """;

  @Scheduled(fixedDelay=2000,initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void renew() {
    if(!connected || tenant.isBlank() || udp.isBlank()) return;
    List<UUID> due;
    try {
      due=db.sql("select x.practice_id "+DUE+"order by x.renew_at nulls first,x.practice_id limit "+BATCH)
          .param("t",tenant).query(UUID.class).list();
    } catch(RuntimeException unavailable) {
      LOG.warn("CSV_RENEWAL_DELAYED cause={}",unavailable.getClass().getSimpleName());
      return;
    }
    for(var practice:due) {
      try { tx.executeWithoutResult(status->examine(practice)); }
      catch(RuntimeException failure) { // The others go on.
        LOG.warn("CSV_RENEWAL_DELAYED practice={} cause={}",practice,failure.getClass().getSimpleName());
        try { postpone(practice,failure); }
        catch(RuntimeException unavailable) { return; }
      }
    }
  }

  private void postpone(UUID practice,RuntimeException failure) {
    int failures=db.sql("select renew_failures from ouf_onboarding.csv_execution where practice_id=:p")
        .param("p",practice).query(Integer.class).single();
    var active=registry.active();
    db.sql("""
        update ouf_onboarding.csv_execution set renew_at=clock_timestamp()+make_interval(secs=>:wait),
          renew_failures=least(1000,renew_failures+1),renew_bundle=:b,renew_version=:v where practice_id=:p
        """).param("wait",RowRetry.seconds(failures,failure)).param("p",practice)
        .param("b",active.map(AuthorizationPolicyRegistry.ActiveBundle::bundleId).orElse(null),java.sql.Types.VARCHAR)
        .param("v",active.map(AuthorizationPolicyRegistry.ActiveBundle::version).orElse(null),java.sql.Types.BIGINT).update();
  }

  private record Publication(String source,String ref,Instant next,int failures,String bundle,Long version) {}

  /** The last decision of a stream, and until when the last one received by UDP is valid. */
  private record Last(UUID event,boolean closing,Instant from,Instant until,boolean received,boolean lost,Instant shown) {
    boolean settled() { return received || lost; }
    Instant due(double part) { return from.plusMillis((long)(Duration.between(from,until).toMillis()*part)); }
  }

  private void examine(UUID practice) {
    // The same order as dispatch and revocation: policy, source, then the execution.
    var policy=registry.lockCsvSource(db.sql("select source_id from ouf_onboarding.csv_practice where practice_id=:p")
        .param("p",practice).query(String.class).single());
    var found=db.sql("select p.source_id,b.bundle_ref,x.renew_at,x.renew_failures,x.renew_bundle,x.renew_version "+DUE
        +"and x.practice_id=:p for update of x skip locked").param("t",tenant).param("p",practice)
        .query((r,i)->new Publication(r.getString(1),r.getString(2),r.getTimestamp(3)==null?null:r.getTimestamp(3).toInstant(),
            r.getInt(4),r.getString(5),r.getObject(6,Long.class))).optional();
    if(found.isEmpty()) return; // Another instance is examining it, or has just done.
    var x=found.get();
    var gate=visibility==null?VisibilityDelivery.Gate.ALIGNED:visibility.gate(x.source,x.ref);
    boolean changed=!policy.bundleId().equals(x.bundle) || !Objects.equals(policy.version(),x.version);
    var publish=last(x,"PUBLISH");
    var read=last(x,"MAPPING_READ");
    var until=registry.csvReadUntil(x.source,x.ref,udp);
    var now=Instant.now();
    if(changed) wake(x);
    int failures=changed?0:x.failures;
    Instant next=null; // NULL: wait for an answer, longer and longer.
    boolean expired=visibility!=null && (read.from.isBefore(visibility.epoch) || publish.from.isBefore(visibility.epoch));
    if(until.isEmpty() || gate==VisibilityDelivery.Gate.HIDE) {
      if(!read.shown.isAfter(now) || read.shown.isBefore(visibility==null?Instant.EPOCH:visibility.epoch)) {
        next=now.plusSeconds(900);
        if(gate==VisibilityDelivery.Gate.HIDE) visibility.closing(x.source);
      } else if(read.closing && read.received) {
        next=read.until;
        if(gate==VisibilityDelivery.Gate.HIDE) visibility.closing(x.source);
      }
      else if(read.settled()) {
        if(queued()) next=now.plusSeconds(1);
        else if(gate==VisibilityDelivery.Gate.HIDE) {
          registry.renewCsvRead(read.event,x.source,x.ref,udp,CLOSING,SKEW,true);
          visibility.closing(x.source);
        } else registry.renewCsvRead(read.event,x.source,x.ref,udp,CLOSING,SKEW);
      }
    } else if(gate==VisibilityDelivery.Gate.WAIT) {
      next=now.plusSeconds(2);
    } else if(read.settled() && publish.settled()) {
      // Nothing to gain when the permission itself ends with the decision.
      boolean longer=until.get().isAfter(read.until.plusSeconds(1));
      var planned=x.next==null || changed || x.failures>0?read.due(0.375):x.next;
      if(expired || read.closing || read.lost || publish.lost || longer && !planned.isAfter(now)) {
        if(registry.renewCsvRead(read.event,x.source,x.ref,udp,CLOSING,SKEW)) publish(publish.event);
      } else {
        // Spread: publications approved or recovered together do not stay together.
        next=longer?read.due(0.375+ThreadLocalRandom.current().nextDouble(0.125)):read.until;
        if(!next.isAfter(now)) next=now.plusSeconds(60);
      }
    }
    if(next!=null) failures=gate==VisibilityDelivery.Gate.WAIT?Math.max(1,failures):0;
    else next=now.plusSeconds(RowRetry.seconds(failures++));
    db.sql("""
        update ouf_onboarding.csv_execution set renew_at=:next,renew_failures=least(1000,:n),renew_bundle=:b,renew_version=:v
        where practice_id=:p
        """).param("next",java.sql.Timestamp.from(next)).param("n",failures).param("b",policy.bundleId())
        .param("v",policy.version()).param("p",practice).update();
  }

  // Waiting in the queue would consume the validity of a closing decision: write no more than can be sent at once.
  private boolean queued() {
    return db.sql("""
        select count(*)>=:n from ouf_onboarding.row_control_delivery d join ouf_onboarding.row_control_event e using(event_id)
        where d.recipient='UDP' and d.state='READY' and e.closing
        """).param("n",QUEUE).query(Boolean.class).single();
  }

  // The lookup of a waiting decision depends on the permission that has just changed.
  private void wake(Publication x) {
    db.sql("""
        update ouf_onboarding.row_control_delivery d set due_at=clock_timestamp()
        from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.renewal and e.bundle_ref=:r
          and d.recipient='UDP' and d.state='PAUSED' and d.due_at>clock_timestamp()
        """).param("r",x.ref).update();
  }

  // Same approval and same installed mapping: only the validity is new.
  private void publish(UUID prior) {
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,
          sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,renewal)
        select gen_random_uuid(),tenant_id,source_id,bundle_ref,producer,operation,stream,sequence+1,version_id,
          authority_version+1,decision_ref,true,clock_timestamp()-make_interval(secs=>:skew),
          clock_timestamp()+interval '24 hours',true
        from ouf_onboarding.row_control_event where event_id=:prior and operation='PUBLISH'
        """).param("prior",prior).param("skew",SKEW.toSeconds()).update();
  }

  private Last last(Publication x,String operation) {
    return db.sql("""
        select e.event_id,e.closing,e.effective_at,e.fresh_until,d.state='ACK',d.state<>'ACK' and d.absent_at is not null,
          coalesce((select r.fresh_until from ouf_onboarding.row_control_event r
            join ouf_onboarding.row_control_delivery k on k.event_id=r.event_id and k.recipient='UDP' and k.state='ACK'
            where (r.tenant_id,r.source_id,r.producer,r.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
            order by r.sequence desc limit 1),to_timestamp(0))
        from ouf_onboarding.row_control_event e
        join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id and d.recipient='UDP'
        where e.tenant_id=:t and e.source_id=:s and e.operation=:op
          and (e.operation='PUBLISH' or e.stream=jsonb_build_array('MAPPING_READ',cast(:r as text),cast(:u as text))::text)
          and e.bundle_ref=:r order by e.sequence desc limit 1
        """).param("t",tenant).param("s",x.source).param("op",operation).param("r",x.ref).param("u",udp)
        .query((r,i)->new Last(r.getObject(1,UUID.class),r.getBoolean(2),r.getTimestamp(3).toInstant(),r.getTimestamp(4).toInstant(),
            r.getBoolean(5),r.getBoolean(6),r.getTimestamp(7).toInstant()))
        .optional().orElseThrow(SecurityException::new);
  }
}
