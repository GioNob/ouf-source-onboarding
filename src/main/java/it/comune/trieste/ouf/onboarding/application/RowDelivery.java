package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One durable claim per invocation. Neither a DB connection nor a lock survives the claim. */
final class RowDelivery {
  private final JdbcClient db;

  RowDelivery(JdbcClient db) { this.db=db; }

  interface Channel {
    String fingerprint(ObjectNode event,String recipient);
    ObjectNode exchange(ObjectNode event,String recipient,boolean reconcile);
  }

  static final class Transient extends RuntimeException {
    final int retryAfter;
    Transient(int seconds) { retryAfter=seconds; }
  }

  record Claim(UUID event,String recipient,UUID fence,int attempt,ObjectNode body,String digest,String route) {}

  private static Claim claim(ResultSet r,int index) throws SQLException {
    var id=r.getObject("event_id",UUID.class);
    var body=JSON.createObjectNode().put("eventId",id.toString()).put("tenant",r.getString("tenant_id"))
        .put("sourceId",r.getString("source_id")).put("bundleRef",r.getString("bundle_ref"))
        .put("sequence",r.getLong("sequence")).put("version",r.getString("version_id"))
        .put("effectiveAt",r.getTimestamp("effective_at").toInstant().toString());
    if (!"WITHDRAW".equals(r.getString("operation"))) {
      body.put("producer",r.getString("producer")).put("operation",r.getString("operation"))
          .put("scope",r.getString("stream")).put("authorityVersion",r.getLong("authority_version"))
          .put("decisionRef",r.getString("decision_ref")).put("allowed",r.getBoolean("allowed"));
    }
    return new Claim(id,r.getString("recipient"),r.getObject("fence",UUID.class),
        r.getInt("attempts"),body,r.getString("body_hash"),r.getString("route_hash"));
  }

  private Optional<Claim> acquire(String recipient) {
    // An expired lease is an ambiguous attempt. A later source sequence cannot
    // pass a missing predecessor, even if another replica is already sending it.
    return db.sql("""
        with head as (
          select d.event_id,d.recipient from ouf_onboarding.row_control_delivery d
          join ouf_onboarding.row_control_event e using(event_id)
          where d.recipient=:recipient and d.state in ('READY','PAUSED','SENDING')
            and d.due_at<=clock_timestamp()
            and (e.sequence=1 or exists (
              select from ouf_onboarding.row_control_event p
              join ouf_onboarding.row_control_delivery a using(event_id)
              where (p.tenant_id,p.source_id,p.producer,p.stream,p.sequence)=
                    (e.tenant_id,e.source_id,e.producer,e.stream,e.sequence-1)
                and a.recipient=d.recipient and a.state='ACK'))
          order by (e.operation='WITHDRAW') desc,d.due_at,e.event_id
          limit 1 for update of d skip locked
        ), sending as (
          update ouf_onboarding.row_control_delivery d set state='SENDING',fence=gen_random_uuid(),
            attempts=attempts+1,first_at=coalesce(first_at,clock_timestamp()),
            due_at=clock_timestamp()+interval '60 seconds'
          from head h where (d.event_id,d.recipient)=(h.event_id,h.recipient)
            and attempts<128 and (first_at is null or first_at+interval '24 hours'>clock_timestamp()+interval '60 seconds')
          returning d.*
        )
        select s.*,e.* from sending s join ouf_onboarding.row_control_event e using(event_id)
        """).param("recipient",recipient).query(RowDelivery::claim).optional();
  }

  boolean step(String recipient,Channel channel) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("ROW_DELIVERY_TX");
    db.sql("""
        update ouf_onboarding.row_control_delivery set state='EXHAUSTED',reason='BUDGET',fence=null
        where recipient=:recipient and state in ('READY','SENDING','PAUSED')
          and (state<>'SENDING' or due_at<=clock_timestamp())
          and (attempts>=128 or first_at+interval '24 hours'<=greatest(due_at,clock_timestamp())+interval '60 seconds')
        """).param("recipient",recipient).update();
    var next=acquire(recipient);
    if (next.isEmpty()) return false;
    var c=next.get();
    String digest;
    ObjectNode ack;
    try {
      digest=hash(c.body);
      var route=channel.fingerprint(c.body,recipient);
      require(route!=null && route.matches("sha256:[0-9a-f]{64}")
          && (c.digest==null || digest.equals(c.digest) && route.equals(c.route)),"ROW_DRIFT");
      if (!current(c,digest,route)) throw new SecurityException();
      // Even on crash after a successful commit, look up the original key first.
      ack=channel.exchange(c.body.deepCopy(),recipient,c.attempt>1);
      if (c.attempt>1 && missing(ack,c.event,digest)) {
        if (!current(c,digest,route)) throw new SecurityException();
        ack=channel.exchange(c.body.deepCopy(),recipient,false);
      }
      verifyAck(ack,c.event,digest);
    } catch (Transient outage) {
      pause(c,outage.retryAfter);
      return true;
    } catch (RuntimeException invalid) {
      pause(c,-1);
      return true;
    }
    fenced(c,"""
        update ouf_onboarding.row_control_delivery set state='ACK',fence=null,reason=null,
          ack_at=clock_timestamp(),duplicate=:dup,receipt_ref=:ref
        """).param("dup",ack.get("duplicate").booleanValue()).param("ref",ack.get("receiptRef").asText()).update();
    return true;
  }

  private static boolean missing(ObjectNode reply,UUID id,String digest) {
    return reply.size()==3 && "ABSENT".equals(reply.path("status").textValue())
        && id.toString().equals(reply.path("eventId").textValue()) && digest.equals(reply.path("bodyHash").textValue());
  }

  static void verifyAck(ObjectNode ack,UUID event,String digest) {
    require(ack.size()==4 && event.toString().equals(ack.path("eventId").textValue())
        && digest.equals(ack.path("bodyHash").textValue()) && ack.path("duplicate").isBoolean()
        && ack.path("receiptRef").isTextual() && ack.path("receiptRef").asText().matches("[A-Za-z0-9:._/-]{1,256}"),
        "ROW_ACK");
  }

  private boolean current(Claim c,String digest,String route) {
    return fenced(c,"update ouf_onboarding.row_control_delivery set body_hash=:digest,route_hash=:route", """
        and exists (
          select from ouf_onboarding.row_control_event e where e.event_id=:id and (not e.allowed or (
            not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=e.bundle_ref)
            and exists(select from ouf_onboarding.row_mapping_bundle b
                join ouf_onboarding.published_configuration p using(publication_id,source_id)
                join ouf_onboarding.source s on s.source_id=b.source_id
                join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
                where b.bundle_ref=e.bundle_ref and b.tenant_id=e.tenant_id and b.source_id=e.source_id
                  and v.onboarding_version_id=e.version_id and v.state='ACTIVE' and p.active and s.status<>'DISABLED')
            and not exists(select from ouf_onboarding.row_control_event newer
                where newer.stream=e.stream and newer.tenant_id=e.tenant_id and newer.source_id=e.source_id
                  and newer.producer=e.producer and newer.sequence>e.sequence)
            and (e.producer='ONBOARDING' or exists(
                select from ouf_authorization.authorization_decision_audit a
                join ouf_authorization.active_policy_bundle p on (p.bundle_id,p.version)=(a.bundle_id,a.bundle_version)
                where a.decision_id=e.event_id and a.allowed and a.decision_ref=e.decision_ref and p.singleton_key))
          )))
        """).param("digest",digest).param("route",route).update()==1;
  }

  private JdbcClient.StatementSpec fenced(Claim c,String sql) { return fenced(c,sql,""); }

  private JdbcClient.StatementSpec fenced(Claim c,String sql,String extra) {
    return db.sql(sql+" "+"""
         where event_id=:id and recipient=:r and state='SENDING' and fence=:f and due_at>clock_timestamp()
        """+extra).param("id",c.event).param("r",c.recipient).param("f",c.fence);
  }

  private void pause(Claim c,int retryAfter) {
    int base=switch (c.attempt) { case 1->5; case 2->15; case 3->60; case 4->300; default->900; };
    int seconds=Math.max(retryAfter,base+ThreadLocalRandom.current().nextInt(base/5+1));
    fenced(c,"""
        update ouf_onboarding.row_control_delivery set fence=null,
          state=case when :blocked then 'BLOCKED' when attempts>=128 or
            first_at+interval '24 hours'<=clock_timestamp()+make_interval(secs=>:delay)+interval '60 seconds'
            then 'EXHAUSTED' else 'PAUSED' end,
          reason=case when :blocked then 'RECONCILIATION_REQUIRED' when attempts>=128 or
            first_at+interval '24 hours'<=clock_timestamp()+make_interval(secs=>:delay)+interval '60 seconds'
            then 'BUDGET' else 'TRANSIENT' end,
          due_at=clock_timestamp()+make_interval(secs=>:delay)
        """).param("blocked",retryAfter<0).param("delay",seconds).update();
  }
}
