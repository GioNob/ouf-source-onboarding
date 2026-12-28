package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityStore.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** No HTTP wait under the journal, source or policy lock. One consumer of each fresh comparison. */
@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class VisibilityDelivery {
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final VisibilityStore store;
  private final RowControlGateway channel;
  private final String tenant;
  private final boolean enabled;
  final Instant epoch;
  private final long seconds;
  private final java.util.concurrent.atomic.AtomicBoolean working=new java.util.concurrent.atomic.AtomicBoolean();
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(VisibilityDelivery.class);

  VisibilityDelivery(JdbcClient db,TransactionTemplate tx,Optional<RowControlGateway> channel,
      @Value("${ouf.onboarding.row-model.workload-tenant:}") String tenant,
      @Value("${ouf.onboarding.row-model.visibility-enabled:false}") boolean enabled,
      @Value("${ouf.onboarding.row-model.permits-not-before:1970-01-01T00:00:00Z}") String epoch,
      @Value("${ouf.onboarding.row-model.visibility-close-seconds:60}") long seconds) {
    this.db=db;
    this.tx=tx;
    this.store=new VisibilityStore(db);
    this.channel=channel.orElse(null);
    this.tenant=tenant;
    this.enabled=enabled;
    this.epoch=Instant.parse(epoch);
    this.seconds=seconds;
    require(seconds>0,INVALID);
  }

  enum Gate { ALIGNED, WAIT, HIDE }

  // The renewal runs with the source locked. Release a realignment only once the shorter permit has
  // been queued, was already delivered or the last permit has expired. Never wait here for UDP.
  void closing(String source) {
    db.sql("""
        update ouf_onboarding.csv_visibility set journal=journal-'awaitClosing',due_at=clock_timestamp()
        where tenant_id=:t and source_id=:s and journal->>'awaitClosing'='true'
        """).param("t",tenant).param("s",source).update();
  }

  private boolean imported() {
    return epoch.equals(Instant.EPOCH) || db.sql("""
        select exists(select from ouf_onboarding.csv_visibility_import where tenant_id=:t and epoch=:epoch)
        """).param("t",tenant).param("epoch",Timestamp.from(epoch)).query(Boolean.class).single();
  }

  // Invoked with the source and execution already locked. checked_at is single-use.
  Gate gate(String source,String ref) { return gate(source,ref,true); }

  Gate gate(String source,String ref,boolean consume) {
    var m=store.read(tenant,source,true).orElse(null);
    if(m==null) {
      if(!enabled && epoch.equals(Instant.EPOCH)) return Gate.ALIGNED;
      store.ensure(tenant,source);
      return Gate.WAIT;
    }
    if(m.hidden(Instant.now(),seconds)) return Gate.HIDE;
    if(!imported()) return Gate.HIDE;
    if(m.busy()) return Gate.WAIT;
    int checked=db.sql("""
        update ouf_onboarding.csv_visibility set checked_at=case when not :consume then checked_at end
        where tenant_id=:t and source_id=:s and epoch=:epoch and fence is null
          and checked_at>clock_timestamp()-interval '30 seconds' and journal->'state'->>'bundleRef'=:ref
        """).param("t",tenant).param("s",source).param("epoch",Timestamp.from(epoch)).param("ref",ref).param("consume",consume).update();
    if(checked==1) return Gate.ALIGNED;
    db.sql("""
        update ouf_onboarding.csv_visibility set due_at=coalesce(due_at,clock_timestamp())
        where tenant_id=:t and source_id=:s
        """).param("t",tenant).param("s",source).update();
    return Gate.WAIT;
  }

  @Scheduled(fixedDelay=1000,initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void poll() {
    if(channel==null || tenant.isBlank() || !working.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try {
        // Do not dispatch an opening or let a trigger mint a withdrawal before the offline import commits.
        if(!imported()) return;
        if(enabled || !epoch.equals(Instant.EPOCH)) {
          db.sql("""
              insert into ouf_onboarding.csv_visibility(tenant_id,source_id)
              select p.tenant_id,p.source_id
              """+PUBLICATION+" where p.tenant_id=:t "+ACTIVE+"""
              and not exists(select from ouf_onboarding.csv_visibility v where v.tenant_id=p.tenant_id and v.source_id=p.source_id)
              limit 50 on conflict do nothing
              """).param("t",tenant).update();
        }
        // A new cutoff invalidates previous comparisons, even for streams that no longer renew.
        db.sql("""
            update ouf_onboarding.csv_visibility set checked_at=null,due_at=clock_timestamp()
            where tenant_id=:t and epoch is distinct from :epoch and due_at is null
            """).param("t",tenant).param("epoch",Timestamp.from(epoch)).update();
        var withdrawals=new VisibilityWithdrawals(db,tx,channel,tenant,epoch);
        for(int i=0;i<20;i++) {
          boolean work=step();
          if(enabled || !epoch.equals(Instant.EPOCH)) work|=withdrawals.step();
          if(!work) break;
        }
      } catch(RuntimeException failure) {
        LOG.warn("VISIBILITY_PAUSED cause={}",failure.getClass().getSimpleName());
      } finally { working.set(false); }
    });
  }

  record Claim(String source,String ref,UUID approval,UUID fence,int attempt,boolean invalid,ObjectNode event) {}

  private Claim claim() {
    var claim=db.sql("""
        select p.source_id,b.bundle_ref,d.decision_id,j.journal,j.attempts,j.waiting
        """+PUBLICATION+"""
        join ouf_onboarding.csv_visibility j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where p.tenant_id=:t and j.due_at<=clock_timestamp()
          and j.journal->>'awaitClosing' is distinct from 'true'
        """+ACTIVE+"""
        order by j.due_at,p.source_id limit 1 for update of j skip locked
        """).param("t",tenant).query((r,i)->{
          var m=new VisibilityMachine(tenant,r.getString(1),parseFile(r.getString(4)));
          m.launch();
          return new AbstractMap.SimpleEntry<>(m,new Claim(m.source,r.getString(2),
              m.log.has("approval")?uuid(m.log.get("approval")):r.getObject(3,UUID.class),UUID.randomUUID(),
              r.getInt(5)+1,INVALID_REQUEST.equals(r.getString(6)),m.flight()));
        }).optional();
    if(claim.isEmpty()) return null;
    var c=claim.get().getValue();
    db.sql("""
        update ouf_onboarding.csv_visibility set journal=cast(:j as jsonb),checked_at=null,
          fence=:f,first_at=coalesce(first_at,clock_timestamp()),attempts=attempts+1,due_at=clock_timestamp()+interval '60 seconds'
        where tenant_id=:t and source_id=:s
        """).param("t",tenant).param("s",c.source).param("f",c.fence)
        .param("j",canonical(claim.get().getKey().log)).update();
    return c;
  }

  private boolean current(Claim c) {
    return db.sql("""
        select exists(select 1
        """+PUBLICATION+"""
        join ouf_onboarding.csv_visibility j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where p.tenant_id=:t and p.source_id=:s and b.bundle_ref=:ref and j.fence=:f
          and j.due_at>clock_timestamp()
        """+ACTIVE+")").param("t",tenant).param("s",c.source).param("ref",c.ref).param("f",c.fence)
        .query(Boolean.class).single();
  }

  /** The turn of this worker is over, or the publication has changed: nothing was refused. */
  private boolean turn(Claim c) {
    if(!current(c)) throw new RowDelivery.Transient(0);
    return true;
  }

  /** UDP shows a new version before its receipt is recorded here. The state belongs to the data, not to one version. */
  private boolean known(Claim c,ObjectNode peer) {
    String ref=peer.get("bundleRef").asText();
    return c.ref.equals(ref) || db.sql("""
        select exists(select from ouf_onboarding.row_mapping_bundle where tenant_id=:t and source_id=:s and bundle_ref=:ref)
        """).param("t",tenant).param("s",c.source).param("ref",ref).query(Boolean.class).single();
  }

  boolean step() {
    var c=tx.execute(status->claim());
    if(c==null) return false;
    boolean sent=false;
    try {
      var query=lookup(tenant,c.source,c.ref,UUID.randomUUID(),c.event);
      var reply=channel.visibility(query,true,()->turn(c));
      var peer=verify(reply,query,true);
      require(c.event!=null || reply.has("status"),"ROW_DRIFT");
      if(peer!=null) require(known(c,peer),"ROW_DRIFT");
      // Refused as malformed and never recorded: discard it. The machine derives a new one from the state received.
      if(c.event!=null && !c.invalid && reply.has("status") && peer!=null && !peer.path("withdrawn").asBoolean()) {
        // A lost ACK is reconciled first. UDP fences old bases on OPEN and intersects CLOSE.
        sent=true;
        reply=channel.visibility(c.event,false,()->turn(c));
        peer=verify(reply,query,false);
      }
      if(peer==null) {
        db.sql("""
            update ouf_onboarding.csv_visibility set journal=jsonb_set(journal,'{hidden}','true')
            where tenant_id=:t and source_id=:s and fence=:f
            """).param("t",tenant).param("s",c.source).param("f",c.fence).update();
        throw new RowDelivery.Transient(0);
      }
      require(known(c,peer),"ROW_DRIFT");
      var remote=peer;
      boolean applied=reply.path("applied").asBoolean();
      var evidence=reply;
      tx.executeWithoutResult(status->settle(c,remote,applied,evidence));
    } catch(RuntimeException failure) {
      String reason=RowRetry.malformed(failure) && !sent?"CONFIGURATION":reason(failure); // The lookup says nothing about the event.
      db.sql("""
          update ouf_onboarding.csv_visibility set fence=null,waiting=:reason,
            due_at=clock_timestamp()+make_interval(secs=>:seconds)
          where tenant_id=:t and source_id=:s and fence=:f
          """).param("t",tenant).param("s",c.source).param("f",c.fence)
          .param("reason",reason).param("seconds",pause(c.attempt,failure)).update();
      if(db.sql("select exists(select from ouf_onboarding.csv_visibility_pauses where alert and withdrawal is null "
          +"and tenant_id=:t and source_id=:s)").param("t",tenant).param("s",c.source).query(Boolean.class).single())
        LOG.warn("VISIBILITY_DELIVERY_DELAYED operation=VISIBILITY reason={} attempts={}",reason,c.attempt);
    }
    return true;
  }

  static final String INVALID_REQUEST="REQUEST_INVALID";

  /** Diagnostics only: no value ends a delivery. Everything except SERVICE and DATABASE is a refusal. */
  static String reason(RuntimeException failure) {
    return RowRetry.malformed(failure)?INVALID_REQUEST:RowRetry.definitive(failure)?"REQUEST_REJECTED":RowRetry.reason(failure);
  }

  /**
   * WAITING, REFUSED -> the same delivery again, until UDP answers. A failure that may pass waits from 5 seconds to
   * 15 minutes. A refusal can only be repaired elsewhere (policy, route, credential): look every 15 minutes.
   * Neither the attempts nor the time spent stop it. They only raise the alert of csv_visibility_pauses.
   */
  static long pause(int attempt,RuntimeException failure) {
    boolean waiting=Set.of("SERVICE","DATABASE").contains(reason(failure));
    return RowRetry.seconds(waiting?attempt-1:Integer.MAX_VALUE,failure);
  }

  private void settle(Claim c,ObjectNode remote,boolean applied,ObjectNode evidence) {
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for update")
        .param("s",c.source).query(String.class).single();
    var m=store.read(tenant,c.source,true).orElseThrow();
    if(!current(c)) return;
    // A human command can launch a new event while an idle comparison is in the network.
    if(c.event==null && m.flight()!=null) {
      db.sql("""
          update ouf_onboarding.csv_visibility set fence=null,due_at=clock_timestamp()
          where tenant_id=:t and source_id=:s and fence=:f
          """).param("t",tenant).param("s",c.source).param("f",c.fence).update();
      return;
    }
    if(c.event!=null) require(m.flight()!=null && hash(c.event).equals(hash(m.flight())),"ROW_DRIFT");
    var before=m.current();
    m.receive(remote,applied,c.approval,Instant.now());
    // Hide before an opening, or before a realignment that nobody asked for. A refused closure never waits.
    if(m.busy() && m.log.has("ceiling") && !m.log.has("confirm") && (c.event==null
        || "OPEN".equals(m.flight().path("action").asText()))) m.log.put("awaitClosing",true);
    // The state of UDP has changed, so the new event has a reason to pass: it leaves at once and with new attempts.
    // Refused again on the same state it waits, longer and longer.
    boolean retry=m.busy() && c.event!=null && !applied && before!=null
        && before.get("number").asLong()==remote.get("number").asLong() && before.get("stateHash").equals(remote.get("stateHash"));
    if(c.event!=null && !evidence.has("status")) db.sql("""
        insert into ouf_onboarding.csv_visibility_receipt(event_id,tenant_id,source_id,body,receipt)
        values(:id,:t,:s,cast(:body as jsonb),cast(:receipt as jsonb))
        """).param("id",uuid(c.event.get("eventId"))).param("t",tenant).param("s",c.source)
        .param("body",canonical(c.event)).param("receipt",canonical(evidence)).update();
    if(!remote.equals(before) || c.event!=null)
      store.history(m,"UDP",null,c.event!=null && !applied?"REFUSED":"STATE",before,remote,
          c.event==null?null:uuid(c.event.get("decisionRef")));
    if(remote.get("withdrawn").asBoolean()) {
      // The remote withdrawal has no event identity in this protocol. The local trigger creates one for Ingestion.
      db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s and status<>'DISABLED'")
          .param("s",c.source).update();
    }
    store.wake(m);
    boolean pending=m.busy();
    db.sql("""
        update ouf_onboarding.csv_visibility set journal=cast(:j as jsonb),fence=null,epoch=:epoch,
          due_at=case when :pending then clock_timestamp()+make_interval(secs=>:delay) end,
          checked_at=case when not :pending and :idle then clock_timestamp() end,
          attempts=case when :retry then attempts else 0 end,
          first_at=case when :retry then first_at end,waiting=null
        where tenant_id=:t and source_id=:s and fence=:f
        """).param("j",canonical(m.log)).param("epoch",Timestamp.from(epoch)).param("pending",pending)
        .param("retry",retry)
        .param("delay",retry?pause(c.attempt,new RowDelivery.Transient(0)):0)
        .param("idle",c.event==null).param("t",tenant).param("s",c.source).param("f",c.fence).update();
  }
}
