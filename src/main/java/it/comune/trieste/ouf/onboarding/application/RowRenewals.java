package it.comune.trieste.ouf.onboarding.application;

import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The decisions that UDP holds on one installed mapping: the same for a file and for a periodic source. */
final class RowRenewals {
  // UDP refuses for good a decision that starts in its future: room for the difference between clocks.
  static final Duration SKEW=Duration.ofSeconds(5);
  private final JdbcClient db;
  private final String tenant,source,ref;

  RowRenewals(JdbcClient db,String tenant,String source,String ref) {
    this.db=db;
    this.tenant=tenant;
    this.source=source;
    this.ref=ref;
  }

  enum Action { WAIT, RECONCILE, SHORTEN, RENEW, CLOSE }
  record Plan(Action action,Instant next) {
    boolean issue() { return action==Action.SHORTEN || action==Action.RENEW; }
  }

  // A reduction precedes every calendar and does not depend on delivery of a different stream.
  // Never reuse an ambiguous number. A lost event can hide an older ACK with a later deadline.
  static Plan plan(Last last,Optional<Instant> permission,Instant now,Instant scheduled,boolean replace,boolean onDemand) {
    if (!last.settled()) return new Plan(Action.RECONCILE,null);
    if (permission.isEmpty()) {
      if (!last.shown.isAfter(now)) return new Plan(Action.WAIT,now.plusSeconds(900));
      if (last.closing && last.received || !last.shown.isAfter(now.plusSeconds(RowDelivery.MARGIN_SECONDS)))
        return new Plan(Action.WAIT,last.shown);
      return new Plan(Action.CLOSE,null);
    }
    var end=permission.get();
    if (end.isBefore(last.shown))
      return new Plan(Action.SHORTEN,null);
    if (replace || last.lost || last.closing || !last.until.isAfter(now)) return new Plan(Action.RENEW,null);
    if (onDemand || !end.isAfter(last.until.plusSeconds(1))) return new Plan(Action.WAIT,last.until);
    if (!(scheduled==null?last.due(0.375):scheduled).isAfter(now)) return new Plan(Action.RENEW,null);
    return new Plan(Action.WAIT,last.due(0.375+ThreadLocalRandom.current().nextDouble(0.125)));
  }

  // This stream is sent to both consumers. A successor needs the outcome at both of them.
  Optional<Last> ingestion() {
    return db.sql("""
        select e.event_id,e.effective_at,e.fresh_until,d.state='ACK' and i.state='ACK',
          (d.state='ACK' or d.absent_at is not null) and (i.state='ACK' or i.absent_at is not null)
            and (d.absent_at is not null or i.absent_at is not null),
          coalesce((select max(head.fresh_until) from (
            select distinct on (ack.recipient) p.fresh_until
            from ouf_onboarding.row_control_event p
            join ouf_onboarding.row_control_delivery ack on ack.event_id=p.event_id and ack.state='ACK'
            where (p.tenant_id,p.source_id,p.producer,p.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
              and ack.recipient in ('UDP','INGESTION_RUNTIME')
            order by ack.recipient,p.sequence desc
          ) head),to_timestamp(0))
        from ouf_onboarding.row_control_event e
        join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id and d.recipient='UDP'
        join ouf_onboarding.row_control_delivery i on i.event_id=e.event_id and i.recipient='INGESTION_RUNTIME'
        where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:r
          and e.stream=ouf_onboarding.row_read_stream(:r,'INGESTION_RUNTIME')
        order by e.sequence desc limit 1
        """).param("t",tenant).param("s",source).param("r",ref)
        .query((r,i)->new Last(r.getObject(1,UUID.class),false,r.getTimestamp(2).toInstant(),r.getTimestamp(3).toInstant(),
            r.getBoolean(4),r.getBoolean(5),r.getTimestamp(6).toInstant())).optional();
  }

  /** The last decision of a stream, and until when the last one received by UDP is valid. */
  record Last(UUID event,boolean closing,Instant from,Instant until,boolean received,boolean lost,Instant shown) {
    boolean settled() { return received || lost; }
    Instant due(double part) { return from.plusMillis((long)(Duration.between(from,until).toMillis()*part)); }
  }

  // The lookup of a waiting decision depends on the permission that has just changed.
  void wake() {
    db.sql("""
        update ouf_onboarding.row_control_delivery d set due_at=clock_timestamp()
        from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.renewal and e.bundle_ref=:r
          and d.state='PAUSED' and d.due_at>clock_timestamp()
        """).param("r",ref).update();
  }

  // Same approval and same installed mapping: only the validity is new.
  void publish(UUID prior,Instant until) {
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,
          sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,renewal)
        select gen_random_uuid(),tenant_id,source_id,bundle_ref,producer,operation,stream,sequence+1,version_id,
          authority_version+1,decision_ref,true,clock_timestamp()-make_interval(secs=>:skew),
          least(:until,clock_timestamp()+interval '24 hours'),true
        from ouf_onboarding.row_control_event where event_id=:prior and operation='PUBLISH'
        """).param("until",java.sql.Timestamp.from(until)).param("prior",prior).param("skew",SKEW.toSeconds()).update();
  }

  Last last(String operation) { return find(operation).orElseThrow(SecurityException::new); }

  java.util.Optional<Last> find(String operation) {
    return db.sql("""
        select e.event_id,e.closing,e.effective_at,e.fresh_until,d.state='ACK',d.state<>'ACK' and d.absent_at is not null,
          coalesce((select r.fresh_until from ouf_onboarding.row_control_event r
            join ouf_onboarding.row_control_delivery k on k.event_id=r.event_id and k.recipient='UDP' and k.state='ACK'
            where (r.tenant_id,r.source_id,r.producer,r.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
            order by r.sequence desc limit 1),to_timestamp(0))
        from ouf_onboarding.row_control_event e
        join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id and d.recipient='UDP'
        where e.tenant_id=:t and e.source_id=:s and e.operation=:op
          and (e.operation='PUBLISH' or e.stream=ouf_onboarding.row_read_stream(:r,'UDP'))
          and e.bundle_ref=:r order by e.sequence desc limit 1
        """).param("t",tenant).param("s",source).param("op",operation).param("r",ref)
        .query((r,i)->new Last(r.getObject(1,UUID.class),r.getBoolean(2),r.getTimestamp(3).toInstant(),r.getTimestamp(4).toInstant(),
            r.getBoolean(5),r.getBoolean(6),r.getTimestamp(7).toInstant()))
        .optional();
  }
}
