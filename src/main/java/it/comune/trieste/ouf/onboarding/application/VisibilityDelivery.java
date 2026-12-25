package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityStore.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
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
        where tenant_id=:t and source_id=:s and journal->>'awaitClosing'='true' and blocked is null
        """).param("t",tenant).param("s",source).update();
  }

  private boolean imported() {
    return epoch.equals(Instant.EPOCH) || db.sql("""
        select exists(select from ouf_onboarding.csv_visibility_import where tenant_id=:t and epoch=:epoch)
        """).param("t",tenant).param("epoch",Timestamp.from(epoch)).query(Boolean.class).single();
  }

  // Invoked with the source and execution already locked. checked_at is single-use.
  Gate gate(String source,String ref) {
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
        update ouf_onboarding.csv_visibility set checked_at=null
        where tenant_id=:t and source_id=:s and epoch=:epoch and blocked is null and fence is null
          and checked_at>clock_timestamp()-interval '30 seconds' and journal->'state'->>'bundleRef'=:ref
        """).param("t",tenant).param("s",source).param("epoch",Timestamp.from(epoch)).param("ref",ref).update();
    if(checked==1) return Gate.ALIGNED;
    db.sql("""
        update ouf_onboarding.csv_visibility set due_at=coalesce(due_at,clock_timestamp())
        where tenant_id=:t and source_id=:s and blocked is null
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
            where tenant_id=:t and epoch is distinct from :epoch and due_at is null and blocked is null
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

  record Claim(String source,String ref,UUID approval,UUID fence,int attempt,Instant first,String route,ObjectNode event) {}

  private Claim claim() {
    var claim=db.sql("""
        select p.source_id,b.bundle_ref,d.decision_id,j.journal,j.attempts,j.first_at,j.route_hash
        """+PUBLICATION+"""
        join ouf_onboarding.csv_visibility j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where p.tenant_id=:t and j.due_at<=clock_timestamp() and j.blocked is null
          and j.journal->>'awaitClosing' is distinct from 'true'
        """+ACTIVE+"""
        order by j.due_at,p.source_id limit 1 for update of j skip locked
        """).param("t",tenant).query((r,i)->{
          var m=new VisibilityMachine(tenant,r.getString(1),parseFile(r.getString(4)));
          m.launch();
          var first=r.getTimestamp(6);
          return new AbstractMap.SimpleEntry<>(m,new Claim(m.source,r.getString(2),
              m.log.has("approval")?uuid(m.log.get("approval")):r.getObject(3,UUID.class),UUID.randomUUID(),
              r.getInt(5)+1,first==null?Instant.now():first.toInstant(),r.getString(7),m.flight()));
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
          and j.due_at>clock_timestamp() and j.first_at+interval '24 hours'>clock_timestamp()
        """+ACTIVE+")").param("t",tenant).param("s",c.source).param("ref",c.ref).param("f",c.fence)
        .query(Boolean.class).single();
  }

  boolean step() {
    var c=tx.execute(status->claim());
    if(c==null) return false;
    try {
      if(exhausted(c.attempt,c.first)) throw new IllegalStateException();
      String route=channel.visibilityRoute(tenant,c.source);
      require(c.route==null || c.route.equals(route),"ROW_ROUTE");
      if(db.sql("""
          update ouf_onboarding.csv_visibility set route_hash=:r where tenant_id=:t and source_id=:s and fence=:f
          """).param("t",tenant).param("s",c.source).param("f",c.fence).param("r",route).update()!=1) return true;
      var query=lookup(tenant,c.source,c.ref,UUID.randomUUID(),c.event);
      var reply=channel.visibility(query,true,()->current(c));
      var peer=verify(reply,query,true);
      require(c.event!=null || reply.has("status"),"ROW_DRIFT");
      if(peer!=null) require(c.ref.equals(peer.get("bundleRef").asText()),"ROW_DRIFT");
      if(c.event!=null && reply.has("status") && peer!=null && !peer.path("withdrawn").asBoolean()) {
        // A lost ACK is reconciled first. UDP fences old bases on OPEN and intersects CLOSE.
        reply=channel.visibility(c.event,false,()->current(c));
        peer=verify(reply,query,false);
      }
      if(peer==null) {
        db.sql("""
            update ouf_onboarding.csv_visibility set journal=jsonb_set(journal,'{hidden}','true')
            where tenant_id=:t and source_id=:s and fence=:f
            """).param("t",tenant).param("s",c.source).param("f",c.fence).update();
        throw new RowDelivery.Transient(0);
      }
      require(c.ref.equals(peer.get("bundleRef").asText()),"ROW_DRIFT");
      var remote=peer;
      boolean applied=reply.path("applied").asBoolean();
      var evidence=reply;
      tx.executeWithoutResult(status->settle(c,remote,applied,evidence));
    } catch(RuntimeException failure) {
      var pause=pause(c.attempt,c.first,failure);
      db.sql("""
          update ouf_onboarding.csv_visibility set fence=null,blocked=:reason,
            due_at=clock_timestamp()+make_interval(secs=>:seconds)
          where tenant_id=:t and source_id=:s and fence=:f
          """).param("t",tenant).param("s",c.source).param("f",c.fence)
          .param("reason",pause.reason,java.sql.Types.VARCHAR).param("seconds",pause.seconds).update();
    }
    return true;
  }

  static boolean exhausted(int attempt,Instant first) {
    return attempt>128 || !Instant.now().isBefore(first.plusSeconds(86400));
  }

  record Pause(String reason,long seconds) {}
  static Pause pause(int attempt,Instant first,RuntimeException failure) {
    if(attempt>=128 || exhausted(attempt,first)) return new Pause("EXHAUSTED",0);
    if(!(failure instanceof RowDelivery.Transient) && !(failure instanceof org.springframework.dao.TransientDataAccessException))
      return new Pause("BLOCKED",0);
    long base=new long[]{5,15,60,300,900}[Math.clamp(attempt-1,0,4)];
    long wait=base+ThreadLocalRandom.current().nextLong(base/5+1);
    if(failure instanceof RowDelivery.Transient t) wait=Math.max(wait,t.retryAfter);
    return new Pause(null,Math.min(wait,Math.max(1,Duration.between(Instant.now(),first.plusSeconds(86400)).toSeconds()+1)));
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
    if(m.busy() && m.log.has("ceiling") && !m.log.has("confirm")) m.log.put("awaitClosing",true);
    if(c.event!=null) db.sql("""
        insert into ouf_onboarding.csv_visibility_receipt(event_id,tenant_id,source_id,body,receipt)
        values(:id,:t,:s,cast(:body as jsonb),cast(:receipt as jsonb))
        """).param("id",uuid(c.event.get("eventId"))).param("t",tenant).param("s",c.source)
        .param("body",canonical(c.event)).param("receipt",canonical(evidence)).update();
    if(!remote.equals(before) || c.event!=null)
      store.history(m,"UDP",c.event!=null && !applied?"REFUSED":"STATE",before,remote,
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
          first_at=case when :retry then first_at end,route_hash=case when :retry then route_hash end
        where tenant_id=:t and source_id=:s and fence=:f
        """).param("j",canonical(m.log)).param("epoch",Timestamp.from(epoch)).param("pending",pending)
        .param("retry",pending && c.event!=null && !applied)
        .param("delay",pending && c.event!=null && !applied?pause(c.attempt,c.first,new RowDelivery.Transient(0)).seconds:0)
        .param("idle",c.event==null).param("t",tenant).param("s",c.source).param("f",c.fence).update();
  }
}
