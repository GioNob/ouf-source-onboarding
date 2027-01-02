package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Recheck even completed withdrawals at a new recovery epoch. Never infer absence from a local ACK. */
record VisibilityWithdrawals(JdbcClient db,TransactionTemplate tx,RowControlGateway channel,String tenant,Instant epoch) {
  private record Work(UUID id,UUID fence,ObjectNode body,int attempt) {}
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(VisibilityWithdrawals.class);

  private Work claim() {
    db.sql("""
        insert into ouf_onboarding.csv_withdrawal_check(event_id)
        select w.event_id from ouf_onboarding.row_mapping_withdrawal_outbox w
        join ouf_onboarding.csv_practice p on p.tenant_id=w.tenant_id and p.source_id=w.source_id
        where w.tenant_id=:t and not exists(select from ouf_onboarding.csv_withdrawal_check k where k.event_id=w.event_id)
        order by w.sequence limit 50 on conflict do nothing
        """).param("t",tenant).update();
    return db.sql("""
        with head as (
          select k.event_id from ouf_onboarding.csv_withdrawal_check k join ouf_onboarding.row_control_event e using(event_id)
          where e.tenant_id=:t
            and (k.due_at<=clock_timestamp() or k.due_at is null and k.epoch is distinct from :epoch)
            and not exists(select from ouf_onboarding.row_control_event prior
              join ouf_onboarding.row_control_delivery d using(event_id)
              left join ouf_onboarding.csv_withdrawal_check h using(event_id)
              where prior.tenant_id=:t and prior.source_id=e.source_id and prior.operation='WITHDRAW'
                and prior.sequence<e.sequence and (d.state<>'ACK' or h.epoch is distinct from :epoch))
          order by k.due_at nulls first,e.sequence,e.event_id limit 1 for update of k skip locked
        ), sending as (
          update ouf_onboarding.csv_withdrawal_check k set fence=gen_random_uuid(),due_at=clock_timestamp()+interval '90 seconds',
            first_at=coalesce(first_at,clock_timestamp()),attempts=attempts+1
          from head where head.event_id=k.event_id returning k.*
        )
        select e.*,k.fence,k.attempts from sending k join ouf_onboarding.row_control_event e using(event_id)
        """).param("t",tenant).param("epoch",Timestamp.from(epoch))
        .query((r,i)->new Work(r.getObject("event_id",UUID.class),r.getObject("fence",UUID.class),
            RowDelivery.control(r),r.getInt("attempts"))).optional().orElse(null);
  }

  private boolean current(Work w) {
    return db.sql("""
        select exists(select from ouf_onboarding.csv_withdrawal_check where event_id=:id and fence=:f
          and due_at>clock_timestamp())
        """).param("id",w.id).param("f",w.fence).query(Boolean.class).single();
  }

  private boolean turn(Work w) {
    if(!current(w)) throw new RowDelivery.Transient(0);
    return true;
  }

  boolean step() {
    var w=tx.execute(status->claim());
    if(w==null) return false;
    try {
      String source=w.body.get("sourceId").asText(),ref=w.body.get("bundleRef").asText();
      var q=lookup(tenant,source,ref,UUID.randomUUID(),null);
      var reply=channel.visibility(q,true,()->turn(w));
      require(reply.has("status"),"ROW_DRIFT");
      var peer=verify(reply,q,true);
      boolean known=withdrawn(peer,ref);
      var udp=known?null:send(w,"UDP");
      ObjectNode ingestion;
      try { ingestion=send(w,"INGESTION_RUNTIME"); }
      catch(SourceApiFetchPort.Failure conflict) {
        if(!"SOURCE_REQUEST_REJECTED".equals(conflict.code())) throw conflict;
        // The first lookup can predate our own UDP dispatch. Require fresh proof before accepting a conflict.
        if(!known && !withdrawn(verify(channel.visibility(q,true,()->turn(w)),q,true),ref)) throw conflict;
        ingestion=null;
      }
      boolean withdrawn=known || ingestion==null;
      var received=ingestion;
      tx.executeWithoutResult(status->{
        if(db.sql("""
            update ouf_onboarding.csv_withdrawal_check set epoch=:epoch,udp_withdrawn=:withdrawn,
              fence=null,due_at=null,attempts=0,first_at=null,waiting=null
            where event_id=:id and fence=:f and due_at>clock_timestamp()
            """).param("epoch",Timestamp.from(epoch)).param("withdrawn",withdrawn).param("id",w.id)
            .param("f",w.fence).update()!=1) return;
        settle(w,"UDP",udp);
        settle(w,"INGESTION_RUNTIME",received);
        if(withdrawn) db.sql("""
            update ouf_onboarding.source s set status='DISABLED' where source_id=:s and status<>'DISABLED'
            and exists(select from ouf_onboarding.row_mapping_bundle b
              join ouf_onboarding.published_configuration c using(publication_id)
              where b.source_id=s.source_id and b.bundle_ref=:ref and c.active)
            """).param("s",source).param("ref",ref).update();
      });
    } catch(RuntimeException failure) {
      String reason=VisibilityDelivery.reason(failure);
      db.sql("""
          update ouf_onboarding.csv_withdrawal_check set fence=null,waiting=:reason,
            due_at=clock_timestamp()+make_interval(secs=>:seconds) where event_id=:id and fence=:f
          """).param("id",w.id).param("f",w.fence).param("reason",reason)
          .param("seconds",VisibilityDelivery.pause(w.attempt,failure)).update();
      // The same incident as every other withdrawal. The ACK closes it.
      db.sql("""
          insert into ouf_onboarding.row_delivery_incident(event_id,recipient)
          select d.event_id,d.recipient from ouf_onboarding.row_control_delivery d
          join ouf_onboarding.csv_visibility_pauses p on p.withdrawal=d.event_id
          where d.event_id=:id and d.state<>'ACK' and p.alert on conflict do nothing
          """).param("id",w.id).update();
      if(db.sql("select exists(select from ouf_onboarding.csv_visibility_pauses where alert and withdrawal=:id)")
          .param("id",w.id).query(Boolean.class).single())
        LOG.warn("VISIBILITY_DELIVERY_DELAYED operation=WITHDRAW reason={} attempts={}",reason,w.attempt);
    }
    return true;
  }

  private static boolean withdrawn(ObjectNode peer,String ref) {
    return peer!=null && peer.get("withdrawn").asBoolean() && ref.equals(peer.get("bundleRef").textValue());
  }

  private ObjectNode send(Work w,String recipient) {
    // The immutable seven fields and the event id are the owner's deduplication key.
    var reply=channel.dispatch(w.body,recipient,()->turn(w));
    RowDelivery.verifyAck(reply,w.id,hash(w.body));
    return reply;
  }

  private void settle(Work w,String recipient,ObjectNode ack) {
    // Record the alternative proof explicitly; do not manufacture a remote receipt UUID.
    String ref=ack==null?("UDP".equals(recipient)?"lookup:withdrawn":"ingestion:conflict"):ack.get("receiptRef").asText();
    db.sql("""
        update ouf_onboarding.row_control_delivery set state='ACK',fence=null,reason=null,body_hash=:h,
          duplicate=:dup,recovered=true,receipt_ref=:ref,ack_at=clock_timestamp()
        where event_id=:id and recipient=:to
        """).param("id",w.id).param("to",recipient).param("h",hash(w.body)).param("ref",ref)
        .param("dup",ack==null || ack.path("duplicate").asBoolean()).update();
  }
}
