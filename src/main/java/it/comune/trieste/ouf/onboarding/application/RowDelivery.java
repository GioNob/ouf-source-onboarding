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

  private final boolean lot;
  private final String reader;
  RowDelivery(JdbcClient db) { this(db,null); }
  RowDelivery(JdbcClient db,String reader) { this.db=db; this.reader=reader; this.lot=reader!=null; }

  private JdbcClient.StatementSpec sql(String text) {
    return db.sql(text.replace("{queue}",lot?"ouf_onboarding.row_lot_delivery":"ouf_onboarding.row_control_delivery"));
  }

  interface Channel {
    String fingerprint(ObjectNode event,String recipient);
    default boolean authorized(ObjectNode body) { return true; }
    default ObjectNode dispatch(ObjectNode body,String recipient,java.util.function.BooleanSupplier valid) {
      if (!valid.getAsBoolean()) throw new SecurityException();
      return exchange(body,recipient,false);
    }
    ObjectNode exchange(ObjectNode event,String recipient,boolean reconcile);
  }

  static final class Transient extends RuntimeException {
    final int retryAfter;
    Transient(int seconds) { retryAfter=seconds; }
  }

  record Claim(UUID event,String recipient,UUID fence,int attempt,boolean replay,boolean csv,ObjectNode body,String digest,String route) {}

  private static Claim claim(ResultSet r,int index) throws SQLException {
    var id=r.getObject("event_id",UUID.class);
    ObjectNode body;
    if (r.getString("payload")!=null) {
      body=parse(r.getString("payload").getBytes(java.nio.charset.StandardCharsets.UTF_8));
      require(id.toString().equals(body.path("eventId").textValue())
          && r.getString("tenant_id").equals(body.path("tenant").textValue())
          && r.getString("source_id").equals(body.path("sourceId").textValue())
          && r.getString("bundle_ref").equals(body.path("bundleRef").textValue()),"ROW_DRIFT");
    } else body=control(r);
    return new Claim(id,r.getString("recipient"),r.getObject("fence",UUID.class),
        r.getInt("attempts"),r.getInt("attempts")>1 || r.getLong("session_no")>0,r.getBoolean("csv"),body,r.getString("body_hash"),r.getString("route_hash"));
  }

  static ObjectNode control(ResultSet r) throws SQLException {
      var body=JSON.createObjectNode().put("eventId",r.getString("event_id")).put("tenant",r.getString("tenant_id"))
          .put("sourceId",r.getString("source_id")).put("bundleRef",r.getString("bundle_ref"))
          .put("sequence",r.getLong("sequence")).put("version",r.getString("version_id"))
          .put("effectiveAt",r.getTimestamp("effective_at").toInstant().toString());
      if (!"WITHDRAW".equals(r.getString("operation"))) {
        body.put("producer",r.getString("producer")).put("operation",r.getString("operation"))
            .put("scope",r.getString("stream")).put("authorityVersion",r.getLong("authority_version"))
            .put("decisionRef",r.getString("decision_ref")).put("allowed",r.getBoolean("allowed"))
            .put("configRevision",r.getLong("config_revision")).put("withdrawalHead",r.getLong("withdrawal_head"))
            .put("freshUntil",r.getTimestamp("fresh_until").toInstant().toString());
      }
      return body;
  }

  private Optional<Claim> acquire(String recipient) {
    String filter=lot?"""
            and (d.attempts>0 or e.fresh_until<=clock_timestamp()
              or exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=e.bundle_ref)
              or exists(select from ouf_onboarding.row_control_event n where n.bundle_ref=e.bundle_ref and not n.allowed
                and n.stream=jsonb_build_array('MAPPING_READ',e.bundle_ref,cast(:reader as text))::text)
              or ouf_onboarding.row_lot_ready(e.bundle_ref,:reader))
          order by
        """:"""
            and (d.recipient<>'INGESTION_RUNTIME' or e.operation<>'PUBLISH' or not exists(
              select from ouf_onboarding.csv_publish_wait where publication_id=e.event_id))
            and (e.operation='WITHDRAW' or (e.config_revision is not null and e.withdrawal_head is not null
                 and e.fresh_until is not null))
            and (e.sequence=1 or (not e.allowed and e.operation<>'WITHDRAW')
              or e.allowed and not exists(select from ouf_onboarding.row_live_decision where event_id=e.event_id)
              or exists (
                select from ouf_onboarding.row_control_event p
                join ouf_onboarding.row_control_delivery a using(event_id)
                where (p.tenant_id,p.source_id,p.producer,p.stream,p.sequence)=
                      (e.tenant_id,e.source_id,e.producer,e.stream,e.sequence-1)
                  and a.recipient=d.recipient and a.state='ACK'))
          order by (e.operation='WITHDRAW') desc,e.allowed,
        """;
    String source=lot?"ouf_onboarding.row_lot_command":"ouf_onboarding.row_control_event";
    var statement=sql("""
        with head as (
          select d.event_id,d.recipient from {queue} d
          join %s e using(event_id)
          where d.recipient=:recipient and d.state in ('READY','PAUSED','SENDING')
            and d.due_at<=clock_timestamp()
          %s d.due_at,e.event_id
          limit 1 for update of d skip locked
        ), sending as (
          update {queue} d set state='SENDING',fence=gen_random_uuid(),
            attempts=attempts+1,first_at=coalesce(first_at,clock_timestamp()),
            due_at=clock_timestamp()+interval '60 seconds'
          from head h where (d.event_id,d.recipient)=(h.event_id,h.recipient)
            and attempts<128 and (first_at is null or first_at+interval '24 hours'>clock_timestamp()+interval '60 seconds')
          returning d.*
        )
        select s.*,e.* %s, exists(select from ouf_onboarding.csv_practice p
          where p.source_id=e.source_id and p.tenant_id=e.tenant_id) csv
        from sending s join %s e using(event_id)
        """.formatted(source,filter,lot?"":", null::text payload",source)).param("recipient",recipient);
    if (lot) statement.param("reader",reader);
    return statement.query(RowDelivery::claim).optional();
  }

  boolean step(String recipient,Channel channel) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("ROW_DELIVERY_TX");
    sql("""
        update {queue} set state='EXHAUSTED',reason='BUDGET',fence=null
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
      if (fenced(c,"update {queue} set body_hash=:digest,route_hash=:route")
          .param("digest",digest).param("route",route).update()!=1) return true;
      // A crash between recording the fact and settling the lease needs no remote replay.
      if(c.csv && c.replay) {
        var saved=receipt(c,digest);
        if(saved.isPresent()) {
          settle(c,saved.get(),true);
          return true;
        }
      }
      // A lookup is read-only even when the original authority is no longer live.
      boolean lookup=c.replay || !current(c);
      if (lookup) {
        ack=channel.exchange(c.body.deepCopy(),recipient,true);
        if (missing(ack,c.event,digest)) {
          if (!current(c)) {
            fenced(c,"""
                update {queue} set state='BLOCKED',reason='SUPERSEDED_ABSENT',
                  absent_at=clock_timestamp(),fence=null
                """).update();
            return true;
          }
        } else {
          acknowledge(c,ack,digest,true);
          return true;
        }
      }
      if (!channel.authorized(c.body.deepCopy())) throw new SecurityException();
      ack=channel.dispatch(c.body.deepCopy(),recipient,()->current(c));
      acknowledge(c,ack,digest,false);
    } catch (RuntimeException invalid) {
      var delay=RowCsvPractice.retryDelay(invalid);
      pause(c,delay==null?-1:(int)Math.min(86400,delay.toSeconds()));
      return true;
    }
    return true;
  }

  private Optional<ObjectNode> receipt(Claim c,String digest) {
    return db.sql("""
        select receipt_ref,duplicate from ouf_onboarding.csv_delivery_receipt
        where event_id=:e and recipient=:r and body_hash=:h
        """).param("e",c.event).param("r",c.recipient).param("h",digest)
        .query((r,i)->JSON.createObjectNode().put("receiptRef",r.getString(1)).put("duplicate",r.getBoolean(2))).optional();
  }

  private void acknowledge(Claim c,ObjectNode ack,String digest,boolean recovered) {
    verifyAck(ack,c.event,digest);
    require(!recovered || ack.get("duplicate").booleanValue(),"ROW_ACK");
    if(c.csv) {
      // Autocommit before any fence check. The first verified receipt survives withdrawal,
      // expiry and a late worker. A later duplicate cannot replace its reference.
      int inserted=db.sql("""
          insert into ouf_onboarding.csv_delivery_receipt(event_id,recipient,body_hash,receipt_ref,duplicate)
          values(:e,:r,:h,:ref,:dup) on conflict do nothing
          """).param("e",c.event).param("r",c.recipient).param("h",digest)
          .param("ref",ack.get("receiptRef").asText()).param("dup",ack.get("duplicate").booleanValue()).update();
      if(inserted==0) require(receipt(c,digest).orElseThrow().get("receiptRef").equals(ack.get("receiptRef")),"ROW_ACK");
    } else if(!recovered && !current(c)) {
      fenced(c,"update {queue} set state='PAUSED',reason='LOOKUP_REQUIRED',fence=null").update();
      return;
    }
    settle(c,ack,recovered);
  }

  private void settle(Claim c,ObjectNode ack,boolean recovered) {
    fenced(c,"""
        update {queue} set state='ACK',recovered=:recovered,fence=null,reason=null,
          ack_at=clock_timestamp(),duplicate=:dup,receipt_ref=:ref
        """).param("recovered",recovered).param("dup",ack.get("duplicate").booleanValue()).param("ref",ack.get("receiptRef").asText()).update();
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

  private boolean current(Claim c) {
    String condition=lot?"""
        and exists (select from ouf_onboarding.row_lot_command j
          where j.event_id=:id and j.fresh_until>clock_timestamp()
            and ouf_onboarding.row_lot_ready(j.bundle_ref,:reader))
        """:"""
        and exists (select from ouf_onboarding.row_control_event e where e.event_id=:id and
          (not e.allowed or exists(select from ouf_onboarding.row_live_decision where event_id=:id)))
        """;
    var check=fenced(c,"select count(*) from {queue}",condition);
    if (lot) check.param("reader",reader);
    return check.query(Integer.class).single()==1;
  }

  private JdbcClient.StatementSpec fenced(Claim c,String sql) { return fenced(c,sql,""); }

  private JdbcClient.StatementSpec fenced(Claim c,String sql,String extra) {
    return sql(sql+" "+"""
         where event_id=:id and recipient=:r and state='SENDING' and fence=:f and due_at>clock_timestamp()
        """+extra).param("id",c.event).param("r",c.recipient).param("f",c.fence);
  }

  private void pause(Claim c,int retryAfter) {
    int base=switch (c.attempt) { case 1->5; case 2->15; case 3->60; case 4->300; default->900; };
    int seconds=Math.max(retryAfter,base+ThreadLocalRandom.current().nextInt(base/5+1));
    fenced(c,"""
        update {queue} set fence=null,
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
