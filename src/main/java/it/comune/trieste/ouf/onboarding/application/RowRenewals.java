package it.comune.trieste.ouf.onboarding.application;

import java.time.*;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The decisions that UDP holds on one installed mapping: the same for a file and for a periodic source. */
final class RowRenewals {
  // UDP refuses for good a decision that starts in its future: room for the difference between clocks.
  static final Duration SKEW=Duration.ofSeconds(5);
  private final JdbcClient db;
  private final String tenant,source,ref,udp;

  RowRenewals(JdbcClient db,String tenant,String source,String ref,String udp) {
    this.db=db;
    this.tenant=tenant;
    this.source=source;
    this.ref=ref;
    this.udp=udp;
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
          and d.recipient='UDP' and d.state='PAUSED' and d.due_at>clock_timestamp()
        """).param("r",ref).update();
  }

  // Same approval and same installed mapping: only the validity is new.
  void publish(UUID prior) {
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,
          sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,renewal)
        select gen_random_uuid(),tenant_id,source_id,bundle_ref,producer,operation,stream,sequence+1,version_id,
          authority_version+1,decision_ref,true,clock_timestamp()-make_interval(secs=>:skew),
          clock_timestamp()+interval '24 hours',true
        from ouf_onboarding.row_control_event where event_id=:prior and operation='PUBLISH'
        """).param("prior",prior).param("skew",SKEW.toSeconds()).update();
  }

  Last last(String operation) {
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
        """).param("t",tenant).param("s",source).param("op",operation).param("r",ref).param("u",udp)
        .query((r,i)->new Last(r.getObject(1,UUID.class),r.getBoolean(2),r.getTimestamp(3).toInstant(),r.getTimestamp(4).toInstant(),
            r.getBoolean(5),r.getBoolean(6),r.getTimestamp(7).toInstant()))
        .optional().orElseThrow(SecurityException::new);
  }
}
