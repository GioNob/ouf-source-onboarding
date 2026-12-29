package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * One durable claim per invocation. Neither a DB connection nor a lock survives the claim.
 * READY or PAUSED, then SENDING, then ACK or PAUSED again: a pause grows up to 15 minutes and has no end
 * while the event is valid. A revocation is always valid. BLOCKED: rejected content, or superseded and
 * never received. EXHAUSTED: no longer valid, with an unknown outcome. Both are opened again if the event is valid.
 * A decision of a CSV run that ends before its recipient accepts it leaves no missing number: Ingestion receives it
 * late, in its place (LATE), while UDP, which refuses it, gives its number to the next one (row_freeze_control).
 * A renewal is always settled: either ACK, or absent from UDP and then written again with a new validity.
 */
final class RowDelivery {
  private final JdbcClient db;

  private static final long REOPEN_NANOS=java.util.concurrent.TimeUnit.MINUTES.toNanos(1);
  private final java.util.concurrent.atomic.AtomicReference<Long> reopened=new java.util.concurrent.atomic.AtomicReference<>();

  // Keep the full dispatch margin for ordinary renewals and closures. A reduction that still has
  // time to arrive must not leave the previous (longer) authority at the consumer by design.
  static final int MARGIN_SECONDS=20;
  private static final String RENEWAL=
      "exists(select from ouf_onboarding.row_control_event r where r.event_id=d.event_id and r.renewal "
      +"and not exists(select from ouf_onboarding.row_periodic_stopped z where z.bundle_ref=r.bundle_ref))";
  private static final String REDUCTION="""
      (e.renewal and not e.closing and e.operation='MAPPING_READ' and e.fresh_until<(
        select p.fresh_until from ouf_onboarding.row_control_event p
        join ouf_onboarding.row_control_delivery a on a.event_id=p.event_id and a.recipient=d.recipient and a.state='ACK'
        where (p.tenant_id,p.source_id,p.producer,p.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
          and p.sequence<e.sequence order by p.sequence desc limit 1))
      """;
  // After a revocation of the source nothing positive leaves, not even what was written before it: the decision of
  // the other producer is still live here. It is only looked up.
  // Closing is sent although nothing is readable here: the data are still visible at UDP.
  private static final String SENDABLE="""
      (exists(select from ouf_onboarding.row_live_decision l where l.event_id=e.event_id)
          or e.closing and not exists(select from ouf_onboarding.row_control_event n
            where (n.tenant_id,n.source_id,n.producer,n.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
              and n.sequence>e.sequence))
        and e.fresh_until>clock_timestamp()+case when e.renewal and (%s) is not true
          then interval '%d seconds' else interval '0' end
        and not exists(select from ouf_onboarding.row_periodic_stopped z where z.bundle_ref=e.bundle_ref)
        and not exists(select from ouf_onboarding.csv_practice p where (p.tenant_id,p.source_id)=(e.tenant_id,e.source_id) and (
          exists(select from ouf_authorization.row_iam_revocation r where (r.tenant_id,r.source_id)=(e.tenant_id,e.source_id) and r.closes)
          or exists(select from ouf_onboarding.row_control_event n
            where (n.tenant_id,n.source_id)=(e.tenant_id,e.source_id) and not n.allowed)))
      """.formatted(REDUCTION,MARGIN_SECONDS);

  /**
   * No longer live, but still owed to Ingestion, which reads the stream as a whole and waits for a missing number.
   * It has expired or has a successor, so it grants nothing. After a withdrawal, a revocation, a refusal or the end
   * of the run it is not owed any more: it is only looked up, as any other.
   */
  private static final String LATE="""
      (d.recipient='INGESTION_RUNTIME' and e.allowed and not e.renewal and not e.closing
        and (e.fresh_until<=clock_timestamp() or exists(select from ouf_onboarding.row_control_event n
          where (n.tenant_id,n.source_id,n.producer,n.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
            and n.sequence>e.sequence))
        and e.withdrawal_head=ouf_onboarding.row_withdrawal_head(e.tenant_id,e.source_id)
        and exists(select from ouf_onboarding.row_mapping_bundle b
          join ouf_onboarding.csv_execution x on x.publication_id=b.publication_id
          join ouf_onboarding.published_configuration p on p.publication_id=b.publication_id
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
          join ouf_onboarding.source s on s.source_id=p.source_id
          where (b.tenant_id,b.source_id,b.bundle_ref)=(e.tenant_id,e.source_id,e.bundle_ref)
            and x.incident is null and x.phase not in ('VISIBLE','BLOCKED')
            and (p.active or ouf_onboarding.csv_preparing(p.publication_id)) and v.state='ACTIVE' and s.status<>'DISABLED')
        and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=e.bundle_ref)
        and not exists(select from ouf_authorization.row_iam_revocation r
          where (r.tenant_id,r.source_id)=(e.tenant_id,e.source_id) and r.closes)
        and not exists(select from ouf_onboarding.row_control_event n
          where (n.tenant_id,n.source_id)=(e.tenant_id,e.source_id) and not n.allowed))
      """;

  private final boolean lot;
  private volatile boolean visibility;
  private volatile java.time.Instant cutoff=java.time.Instant.EPOCH;
  void visibility(boolean enabled,java.time.Instant epoch) {
    visibility=enabled || !epoch.equals(java.time.Instant.EPOCH);
    cutoff=epoch;
  }
  RowDelivery(JdbcClient db) { this(db,false); }
  RowDelivery(JdbcClient db,boolean lot) { this.db=db; this.lot=lot; }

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
    final int retryAfter,status;
    /** Nobody answered, or the answer says nothing about when. */
    Transient(int seconds) { this(seconds,0); }
    Transient(int seconds,int status) { retryAfter=seconds; this.status=status; }
  }

  record Claim(UUID event,String recipient,UUID fence,int attempt,boolean replay,boolean csv,ObjectNode body,String digest,String route,
               java.time.Instant first) {}

  private static Claim claim(ResultSet r,int index) throws SQLException {
    var id=r.getObject("event_id",UUID.class);
    ObjectNode body;
    if (r.getString("payload")!=null) {
      body=parseFile(r.getString("payload"));
      require(id.toString().equals(body.path("eventId").textValue())
          && r.getString("tenant_id").equals(body.path("tenant").textValue())
          && r.getString("source_id").equals(body.path("sourceId").textValue())
          && r.getString("bundle_ref").equals(body.path("bundleRef").textValue()),"ROW_DRIFT");
    } else body="INGESTION_RUNTIME".equals(r.getString("recipient"))?ingestionControl(r):udpControl(r);
    return new Claim(id,r.getString("recipient"),r.getObject("fence",UUID.class),
        r.getInt("attempts"),r.getInt("attempts")>1 || r.getLong("session_no")>0,r.getBoolean("csv"),body,r.getString("body_hash"),r.getString("route_hash"),
        r.getTimestamp("first_at").toInstant());
  }

  /** Only a decision that UDP never received has another number there: see wire_sequence. */
  static ObjectNode udpControl(ResultSet r) throws SQLException { return numbered(r,"wire_sequence"); }

  /** Only a periodic renewal that Ingestion never received has another number there. */
  static ObjectNode ingestionControl(ResultSet r) throws SQLException { return numbered(r,"ingestion_sequence"); }

  private static ObjectNode numbered(ResultSet r,String recipient) throws SQLException {
    var body=control(r);
    long sequence=r.getLong(recipient);
    return r.wasNull()?body:body.put("sequence",sequence);
  }

  /** With the number of the owner. */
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

  // An event of either queue that still has to reach its recipient.
  private String valid() {
    return lot?"""
        exists(select from ouf_onboarding.row_lot_command e where e.event_id=d.event_id
          and not exists(select from ouf_onboarding.row_periodic_stopped z where z.bundle_ref=e.bundle_ref)
          and e.fresh_until>clock_timestamp() and ouf_onboarding.row_lot_ready(e.bundle_ref,'UDP'))
        """:"""
        exists(select from ouf_onboarding.row_control_event e where e.event_id=d.event_id
          and (not e.allowed or %s or %s))
        """.formatted(SENDABLE,LATE);
  }

  private static final String REVOCATION=
      "exists(select from ouf_onboarding.row_control_event v where v.event_id=d.event_id and not v.allowed)";

  // Includes the rows stopped by the previous version. The next attempt asks the recipient before sending.
  // A renewal is opened again also when it is no longer valid: until its outcome is known no other can follow.
  private String unresolvedCsv() {
    String events=lot?"row_lot_command":"row_control_event";
    return """
        (d.absent_at is null and d.reason is distinct from 'INVALID' and exists(
          select from ouf_onboarding.%s j join ouf_onboarding.row_mapping_bundle b using(bundle_ref)
          join ouf_onboarding.csv_execution x on x.publication_id=b.publication_id
          where j.event_id=d.event_id and x.reissue is not null and x.incident is null
            and j.fresh_until<=clock_timestamp() and %s))
        """.formatted(events,lot?"j.operation='INSTALL'":"j.allowed and not j.renewal");
  }

  // A missing periodic receipt must be looked up even after the original day. Only ABSENT permits a successor.
  private String periodic() {
    return """
        exists(select from ouf_onboarding.%s j join ouf_onboarding.row_mapping_bundle b using(bundle_ref)
          join ouf_onboarding.row_periodic_preflight f using(publication_id)
          where j.event_id=d.event_id and %s
            and not exists(select from ouf_onboarding.row_periodic_stopped z where z.publication_id=f.publication_id))
        """.formatted(lot?"row_lot_command":"row_control_event",lot?"j.operation='INSTALL'":"j.allowed");
  }

  // Match by bundle, including replacement events after a proved ABSENT.
  private String installing(String condition) {
    return """
        exists(select from ouf_onboarding.%s j join ouf_onboarding.row_mapping_bundle b using(bundle_ref)
          join ouf_onboarding.row_install_intent i using(publication_id)
          left join ouf_onboarding.row_install_pending q using(publication_id)
          where i.installed_at is null and j.event_id=d.event_id and %s and (%s))
        """.formatted(lot?"row_lot_command":"row_control_event",lot?"j.operation='INSTALL'":"j.allowed",condition);
  }

  private String closingLookup() {
    return installing("i.closed_at is not null and d.absent_at is null and (d.body_hash is not null or d.state='SENDING')");
  }

  private void reopen() {
    var last=reopened.get();
    long now=System.nanoTime();
    if (last!=null && now-last<REOPEN_NANOS || !reopened.compareAndSet(last,now)) return;
    sql("""
        update {queue} d set state='PAUSED',reason='LOOKUP_REQUIRED'
        where state='EXHAUSTED' and reason='BUDGET' and d.absent_at is null and %s
        """.formatted(installing("true"))).update();
    // A number that UDP has seen on the next decision never comes back, while Ingestion still waits for its own.
    // Otherwise a decision that is live again leaves again. A periodic one never does: its number goes to the next.
    String free=lot?"true":"""
        (d.absent_at is null or not exists(select from ouf_onboarding.row_control_event e
          where e.event_id=d.event_id and (d.recipient='UDP' and exists(select from ouf_onboarding.row_control_event n
              where (n.tenant_id,n.source_id,n.producer,n.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
                and n.sequence>e.sequence)
            or exists(select from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.row_periodic_preflight f
              using(publication_id) where b.bundle_ref=e.bundle_ref))))
        """;
    var statement=sql("""
        update {queue} d set state='PAUSED',reason='LOOKUP_REQUIRED',first_at=clock_timestamp(),absent_at=null,
          due_at=greatest(due_at,clock_timestamp())
        where state in ('BLOCKED','EXHAUSTED') and not %s and %s and (%s (reason is distinct from 'INVALID' or %s) and %s)
        """.formatted(installing("true"),free,"(d.absent_at is null and "+periodic()+") or "+unresolvedCsv()+" or "
            +(lot?"":"d.absent_at is null and "+RENEWAL+" or"),REVOCATION,valid()));
    statement.update();
  }

  private Optional<Claim> acquire(String recipient) {
    // A worker can run between admission of the successor and the completion tick.
    String waiting=lot?"not q.is_head or q.has_successor and d.body_hash is null and d.state<>'SENDING'":"not q.is_head";
    String filter=lot?"""
            and (not exists(select from ouf_onboarding.row_periodic_stopped z where z.bundle_ref=e.bundle_ref) or %s)
            and (d.attempts>0 or e.fresh_until<=clock_timestamp()
              or exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=e.bundle_ref)
              or exists(select from ouf_onboarding.row_control_event n where n.bundle_ref=e.bundle_ref and not n.allowed
                and n.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP'))
              or ouf_onboarding.row_lot_ready(e.bundle_ref,'UDP'))
          order by
        """.formatted(closingLookup()):"""
            and (e.operation<>'WITHDRAW' or not exists(select from ouf_onboarding.row_install_drain x
              where x.bundle_ref=e.bundle_ref and x.uncertain))
            -- Ordinary extensions wait for COMPLETE. Reductions cannot wait for the lot they limit.
            and (d.recipient<>'INGESTION_RUNTIME' or not e.renewal or e.fresh_until<=clock_timestamp() or %2$s
              or not exists(select from ouf_onboarding.row_periodic_current c
                join ouf_onboarding.row_mapping_bundle b using(publication_id,tenant_id,source_id)
                where b.bundle_ref=e.bundle_ref and not exists(
                  select from ouf_onboarding.row_lot_outcome o where o.bundle_ref=b.bundle_ref and o.lot_id=c.lot_id
                    and o.artifact::jsonb->>'status'='COMPLETE'
                    and o.artifact::jsonb->'lot'=c.request_body::jsonb->'lot'
                    and not exists(select from ouf_onboarding.row_lot_conflict where lot_key=o.lot_key))))
            and (d.recipient<>'INGESTION_RUNTIME' or e.operation<>'PUBLISH' or not exists(
              select from ouf_onboarding.csv_publish_wait w join ouf_onboarding.row_mapping_bundle b using(publication_id)
              where b.bundle_ref=e.bundle_ref and (e.fresh_until>clock_timestamp() or %1$s)))
            and (e.operation='WITHDRAW' or (e.config_revision is not null and e.withdrawal_head is not null
                 and e.fresh_until is not null))
            and (e.sequence=1 or (not e.allowed and e.operation<>'WITHDRAW')
              or e.allowed and not exists(select from ouf_onboarding.row_live_decision where event_id=e.event_id) and not %1$s
              or exists (
                select from ouf_onboarding.row_control_event p
                join ouf_onboarding.row_control_delivery a using(event_id)
                where (p.tenant_id,p.source_id,p.producer,p.stream,p.sequence)=
                      (e.tenant_id,e.source_id,e.producer,e.stream,e.sequence-1)
                  and a.recipient=d.recipient and (a.state='ACK' or a.absent_at is not null and (
                    exists(select from ouf_onboarding.row_periodic_preflight f join ouf_onboarding.row_mapping_bundle b
                      using(publication_id) where b.bundle_ref=e.bundle_ref)
                    or a.recipient='UDP' and (p.renewal
                    or exists(select from ouf_onboarding.csv_execution x join ouf_onboarding.row_mapping_bundle b using(publication_id)
                      where b.bundle_ref=e.bundle_ref and x.proof_generation>0 and x.incident is null))))))
          order by (e.operation='WITHDRAW') desc,e.allowed,e.closing desc,(%2$s) desc nulls last,
        """.formatted(LATE,REDUCTION);
    if(!lot && visibility) filter="""
        and (e.operation<>'WITHDRAW' or not exists(select from ouf_onboarding.csv_practice v
          where v.source_id=e.source_id and v.tenant_id=e.tenant_id))
        """+filter;
    String source=lot?"ouf_onboarding.row_lot_command":"ouf_onboarding.row_control_event";
    var statement=sql("""
        with head as (
          select d.event_id,d.recipient from {queue} d
          join %s e using(event_id)
          where d.recipient=:recipient and d.state in ('READY','PAUSED','SENDING')
            and d.due_at<=clock_timestamp()
            and not %s
          %s d.due_at,e.event_id
          limit 1 for update of d skip locked
        ), sending as (
          update {queue} d set state='SENDING',fence=gen_random_uuid(),
            attempts=least(128,attempts+1),first_at=coalesce(first_at,clock_timestamp()),
            due_at=clock_timestamp()+interval '60 seconds'
          from head h where (d.event_id,d.recipient)=(h.event_id,h.recipient)
          returning d.*
        )
        select s.*,e.* %s, exists(select from ouf_onboarding.csv_practice p
          where p.source_id=e.source_id and p.tenant_id=e.tenant_id) csv
        from sending s join %s e using(event_id)
        """.formatted(source,installing("i.closed_at is null and ("+waiting+")"),
            filter,lot?"":", null::text payload",source)).param("recipient",recipient);
    return statement.query(RowDelivery::claim).optional();
  }

  boolean step(String recipient,Channel channel) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("ROW_DELIVERY_TX");
    reopen();
    // A staged INSTALL, including a final LOOKUP, keeps its original clock across outages.
    var expired=sql("""
        update {queue} d set state='EXHAUSTED',reason='BUDGET',fence=null
        where recipient=:recipient and state in ('READY','SENDING','PAUSED')
          and (state<>'SENDING' or due_at<=clock_timestamp())
          and not %s and (attempts>=128 or first_at+interval '24 hours'<=clock_timestamp())
          and not %s and not %s and not %s %s
        """.formatted(installing("true"),valid(),periodic(),unresolvedCsv(),lot?"":"and not "+RENEWAL))
        .param("recipient",recipient);
    expired.update();
    var next=acquire(recipient);
    if (next.isEmpty()) return false;
    var c=next.get();
    String digest;
    ObjectNode ack;
    boolean reconciling=false;
    try {
      digest=hash(c.body);
      var route=channel.fingerprint(c.body,recipient);
      boolean revocation=c.body.path("allowed").isBoolean() && !c.body.get("allowed").booleanValue()
          || !lot && !c.body.has("operation");
      // "ANY", "RENUMBERED" or empty. The previous version does not know the number used again: it only looks
      // such a decision up, because it never sends what follows a missing one, but it records another hash.
      String kind=lot?null:db.sql("""
          select case when renewal then case when wire_sequence is null then 'ANY' else 'RENUMBERED' end else '' end
          from ouf_onboarding.row_control_event where event_id=:e
          """).param("e",c.event).query(String.class).single();
      boolean renewal=kind!=null && !kind.isEmpty();
      boolean live=current(c),late=!live && late(c);
      RowRetry.same(c.digest==null || digest.equals(c.digest) || "RENUMBERED".equals(kind),"ROW_DRIFT");
      // A renewed route can always carry a revocation, and the decisions on data already promoted.
      // So can what is no longer live: it is looked up, or it is late. Anything else waits for the route it was bound to.
      require(route!=null && route.matches("sha256:[0-9a-f]{64}")
          && (c.route==null || revocation || renewal || !live || route.equals(c.route)
              || !c.csv && sql("select exists(select from {queue} d where d.event_id=:id and "+periodic()+")")
                  .param("id",c.event).query(Boolean.class).single()),"ROW_ROUTE");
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
      // Ingestion cannot say that a decision is absent once a later one has arrived. It accepts the same one twice.
      boolean lookup=!late && (c.replay || !live);
      if (lookup) {
        reconciling=true;
        ack=channel.exchange(c.body.deepCopy(),recipient,true);
        reconciling=false;
        if (missing(ack,c.event,digest)) {
          if (!current(c)) {
            // Missing IAM can make a still-fresh decision temporarily invisible. ABSENT
            // only permits a different event once this one's authority actually expires.
            if (!c.csv && sql("select exists(select from {queue} d where d.event_id=:id and "
                +installing("q.is_head and j.fresh_until>clock_timestamp()"
                    +(lot?"":" and j.withdrawal_head=ouf_onboarding.row_withdrawal_head(j.tenant_id,j.source_id)"))+")")
                .param("id",c.event).query(Boolean.class).single()) throw new Transient(0);
            fenced(c,"""
                update {queue} set state='BLOCKED',reason='SUPERSEDED_ABSENT',
                  absent_at=clock_timestamp(),fence=null
                """).update();
            if(renewal) wakeRenewal(c,false);
            return true;
          }
        } else {
          acknowledge(c,ack,digest,true);
          return true;
        }
      }
      if (!channel.authorized(c.body.deepCopy())) throw new SecurityException();
      ack=channel.dispatch(c.body.deepCopy(),recipient,()->late?late(c):current(c));
      acknowledge(c,ack,digest,false);
    } catch (RuntimeException invalid) {
      // Refusing a LOOKUP says nothing about the original POST.
      pause(c,reconciling && lot && RowRetry.definitive(invalid) && sql(
          "select exists(select from {queue} d where d.event_id=:id and "+installing("true")+")")
          .param("id",c.event).query(Boolean.class).single()?new Transient(0):invalid);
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

  private void wakeRenewal(Claim c,boolean acknowledged) {
    for(var table:List.of("csv_execution","row_periodic_renewal"))
      db.sql("update ouf_onboarding."+table+" set renew_at=clock_timestamp() where "
          +(acknowledged?"renew_failures>0 and ":"")
          +("csv_execution".equals(table)?"phase='VISIBLE' and ":"")
          +"publication_id=(select publication_id from ouf_onboarding.row_mapping_bundle where bundle_ref=:r)")
          .param("r",c.body.required("bundleRef").asText()).update();
  }

  private void settle(Claim c,ObjectNode ack,boolean recovered) {
    int settled=fenced(c,"""
        update {queue} set state='ACK',recovered=:recovered,fence=null,reason=null,
          ack_at=clock_timestamp(),duplicate=:dup,receipt_ref=:ref
        """).param("recovered",recovered).param("dup",ack.get("duplicate").booleanValue()).param("ref",ack.get("receiptRef").asText()).update();
    // A policy change can have overtaken the send. Re-evaluate the exact stream as soon as the ACK is known.
    if(settled==1 && !lot && "MAPPING_READ".equals(c.body.path("operation").asText())) wakeRenewal(c,true);
    // The practice that waits for this receipt goes on now, not at the end of its own wait.
    if(lot && c.csv) db.sql("""
        update ouf_onboarding.csv_execution set next_at=clock_timestamp(),failures=0,waiting_reason=null,waiting_since=null
        where phase='INSTALLING' and incident is null and fence is null and publication_id=
          (select publication_id from ouf_onboarding.row_mapping_bundle where bundle_ref=:r)
        """).param("r",c.body.required("bundleRef").asText()).update();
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
    if(!lot && c.csv && c.body.path("allowed").asBoolean() && !cutoff.equals(java.time.Instant.EPOCH)
        && java.time.Instant.parse(c.body.required("effectiveAt").asText()).isBefore(cutoff)) return false;
    String condition=lot?"""
        and exists (select from ouf_onboarding.row_lot_command j
          where j.event_id=:id and j.fresh_until>clock_timestamp()
            and not exists(select from ouf_onboarding.row_periodic_stopped z where z.bundle_ref=j.bundle_ref)
            and ouf_onboarding.row_lot_ready(j.bundle_ref,'UDP'))
        """:"""
        and exists (select from ouf_onboarding.row_control_event e where e.event_id=:id and (not e.allowed or %s))
        """.formatted(SENDABLE.replace("d.recipient",":r"));
    var check=fenced(c,"select count(*) from {queue}",condition);
    return check.query(Integer.class).single()==1;
  }

  private boolean late(Claim c) {
    return !lot && fenced(c,"select count(*) from {queue}",
        "and exists (select from ouf_onboarding.row_control_event e where e.event_id=:id and "+LATE.replace("d.recipient",":r")+")")
        .query(Integer.class).single()==1;
  }

  private JdbcClient.StatementSpec fenced(Claim c,String sql) { return fenced(c,sql,""); }

  private JdbcClient.StatementSpec fenced(Claim c,String sql,String extra) {
    return sql(sql+" "+"""
         where event_id=:id and recipient=:r and state='SENDING' and fence=:f and due_at>clock_timestamp()
        """+extra).param("id",c.event).param("r",c.recipient).param("f",c.fence);
  }

  static long installDelay(int attempt,RuntimeException failure) {
    long base=switch (attempt) { case 1->5; case 2->15; case 3->60; case 4->300; default->900; };
    var requested=RowCsvPractice.retryDelay(failure);
    return Math.max(base+ThreadLocalRandom.current().nextLong(base/5+1),requested==null?0:requested.toSeconds());
  }

  static long outageDelay(RuntimeException failure) {
    var requested=RowCsvPractice.retryDelay(failure);
    return requested==null?900:Math.max(900,requested.toSeconds());
  }

  private void pause(Claim c,RuntimeException failure) {
    var waited=java.time.Duration.between(c.first,java.time.Instant.now());
    long seconds=lot && "SCHEMA".equals(c.body.at("/candidate/mapping/source/mode").textValue())
        ?installDelay(c.attempt,failure)
        :lot && c.csv && c.body.has("candidate")?RowRetry.executionDelay(c.attempt-1,failure,waited)
        :RowRetry.seconds(c.attempt-1,failure,waited);
    boolean invalid=RowRetry.definitive(failure);
    fenced(c,"""
        update {queue} d set fence=null,state=case when :invalid and (not (%s) or %s) then 'BLOCKED' else 'PAUSED' end,
          reason=case when :invalid then 'INVALID' else :reason end,
          due_at=clock_timestamp()+make_interval(secs=>case when
            (attempts>=128 or first_at+interval '24 hours'<=clock_timestamp()) and %s
            then :maximum else :delay end)
        """.formatted(periodic()+" or "+(lot?REVOCATION:REVOCATION+" or "+RENEWAL),installing("true"),installing("true")))
        .param("maximum",outageDelay(failure)).param("invalid",invalid).param("reason",RowRetry.reason(failure))
        .param("delay",seconds).update();
    // The practice that waits for this installation would wait for ever: it ends, and says why.
    if(lot && c.csv && RowRetry.tooLarge(failure)) db.sql("""
        update ouf_onboarding.csv_execution set incident=:closed,fence=null,lease_until=null
        where phase in ('PUBLISHED','INSTALLING') and incident is null and publication_id=
          (select publication_id from ouf_onboarding.row_mapping_bundle where bundle_ref=:r)
        """).param("closed",RowCsvExecution.TOO_LARGE).param("r",c.body.required("bundleRef").asText()).update();
    // The delivery goes on. The incident tells that it has been waiting for a day, and the ACK closes it.
    sql("""
        insert into ouf_onboarding.row_delivery_incident(event_id,recipient)
        select event_id,recipient from {queue} d where event_id=:id and recipient=:r and state='PAUSED' and not %s
          and (attempts>=128 or first_at+interval '24 hours'<=clock_timestamp()) on conflict do nothing
        """.formatted(installing("true"))).param("id",c.event).param("r",c.recipient).update();
  }
}
