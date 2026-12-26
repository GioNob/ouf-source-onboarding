package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityStore.*;
import static it.comune.trieste.ouf.onboarding.application.OpenDataWire.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name="ouf.onboarding.open-data.enabled",havingValue="true")
final class OpenDataDelivery {
  final JdbcClient db;
  final TransactionTemplate tx;
  final String tenant;
  final OpenDataSettings config;
  final RowVisibility visibility;
  private final RowControlGateway gateway;
  private final RowSemantic semantic;
  private final Instant epoch;
  private final AtomicBoolean working=new AtomicBoolean();

  OpenDataDelivery(JdbcClient db,TransactionTemplate tx,OpenDataSettings config,RowVisibility visibility,
      RowControlGateway gateway,RowSemantic semantic,@Value("${ouf.onboarding.row-model.workload-tenant}") String tenant,
      @Value("${ouf.onboarding.row-model.permits-not-before:1970-01-01T00:00:00Z}") String cutoff) {
    this.db=db;
    this.tx=tx;
    this.tenant=tenant;
    this.config=config;
    this.visibility=visibility;
    this.gateway=gateway;
    this.semantic=semantic;
    epoch=Instant.parse(cutoff);
  }

  OpenDataFamilies families(JsonNode model) {
    return new OpenDataFamilies(model,config,semantic.catalog(tenant),q->semantic.families(tenant,q,false));
  }

  private OpenDataFamilies queuedFamilies(JsonNode model) {
    return new OpenDataFamilies(model,config,semantic.readerCatalog(tenant,true),q->semantic.families(tenant,q,true));
  }

  boolean imported() {
    return epoch.equals(Instant.EPOCH) || db.sql("""
        select exists(select from ouf_onboarding.csv_visibility_import where tenant_id=:t and epoch=:epoch)
        """).param("t",tenant).param("epoch",java.sql.Timestamp.from(epoch)).query(Boolean.class).single();
  }

  void ensure(String source) {
    db.sql("insert into ouf_onboarding.csv_open_data(tenant_id,source_id) values(:t,:s) on conflict do nothing")
        .param("t",tenant).param("s",source).update();
  }

  void refresh(String source,boolean forced) {
    db.sql("""
        update ouf_onboarding.csv_open_data set due_at=clock_timestamp()
        where tenant_id=:t and source_id=:s and due_at is null and fence is null
          and (:forced or last_read is null or last_read<clock_timestamp()-interval '30 seconds')
        """).param("t",tenant).param("s",source).param("forced",forced).update();
  }

  String policy() {
    return db.sql("""
        select jsonb_build_array(bundle_id,version,extract(epoch from activated_at))::text
          from ouf_authorization.active_policy_bundle where singleton_key
        """).query(String.class).single();
  }

  ObjectNode read(String source,boolean lock) {
    return read(source,lock,false);
  }

  ObjectNode read(String source,boolean lock,boolean page) {
    return db.sql("select journal,waiting,due_at is not null from ouf_onboarding.csv_open_data where tenant_id=:t and source_id=:s"
        +(lock?" for update":"")).param("t",tenant).param("s",source).query((r,i)->{
          var j=parseFile(r.getString(1));
          if(page && r.getBoolean(3)) j.put("verifying",true);
          if(r.getString(2)!=null) j.put("paused",true);
          if(page && r.getString(2)!=null) j.put("reason",r.getString(2));
          return j;
        }).optional().orElseGet(JSON::createObjectNode);
  }

  // Serialised with the source lock of the THS command, publication and renewal.
  void launch(String source,ObjectNode j) {
    j.remove("paused");
    db.sql("""
        update ouf_onboarding.csv_open_data set journal=cast(:j as jsonb),fence=null,checked_at=null,
          attempts=0,first_at=null,waiting=null,due_at=clock_timestamp()
        where tenant_id=:t and source_id=:s
        """).param("t",tenant).param("s",source).param("j",canonical(j)).update();
    wake(source);
  }

  private void wake(String source) {
    db.sql("""
        update ouf_onboarding.csv_execution x set renew_at=null,renew_failures=greatest(1,renew_failures)
        from ouf_onboarding.csv_practice p where p.practice_id=x.practice_id and p.source_id=:s
          and p.tenant_id=:t and x.phase='VISIBLE'
        """).param("t",tenant).param("s",source).update();
  }

  static void forget(ObjectNode j) {
    j.remove(List.of("prepareId","expires","seen","seenOut","FILE","HELD","removed","draftHash","flight","prepared"));
  }

  static boolean stopping(JsonNode j) {
    return j.has("stop") || "STOP".equals(j.at("/flight/action").asText());
  }

  static void stop(ObjectNode j,String tenant,String source,UUID decision,Instant at) {
    if(stopping(j)) return;
    OpenDataRows.remember(j,j.at("/state/rule"));
    OpenDataRows.remember(j,j.path("rule"));
    forget(j);
    j.remove(List.of("result","evidence","rule","input","signals"));
    j.put("revision",decision.toString());
    if(!j.has("state")) j.put("stop",decision.toString());
    else {
      long number=Math.max(Math.addExact(j.at("/state/number").asLong(),1),j.path("minimum").asLong());
      j.remove("minimum");
      j.set("flight",event(UUID.randomUUID(),tenant,source,j.get("state"),number,"STOP",null,null,decision,at));
    }
  }

  // Only an approval opens to the internet, and nothing else sent since the last answer of UDP can.
  // An answer that does not arrive holds the ordinary data only when something may be public.
  static boolean offline(JsonNode j) {
    return !exposed(j);
  }

  VisibilityDelivery.Gate gate(String source,String ref,boolean consume) {
    ensure(source);
    var j=read(source,true);
    if(stopping(j) || !imported()) return VisibilityDelivery.Gate.HIDE;
    if(j.has("paused") && offline(j)) return VisibilityDelivery.Gate.ALIGNED;
    if(j.has("flight")) return VisibilityDelivery.Gate.WAIT;
    var ready=db.sql("""
        select exists(select from ouf_onboarding.csv_open_data where tenant_id=:t and source_id=:s
          and checked_at>greatest(clock_timestamp()-interval '30 seconds',:epoch)
          and journal->'state'->>'bundleRef'=:ref and fence is null)
        """).param("t",tenant).param("s",source).param("ref",ref).param("epoch",java.sql.Timestamp.from(epoch))
        .query(Boolean.class).single();
    if(!ready || consume) db.sql("""
        update ouf_onboarding.csv_open_data set checked_at=null,
          due_at=case when :ready then due_at else coalesce(due_at,clock_timestamp()) end
        where tenant_id=:t and source_id=:s
        """).param("t",tenant).param("s",source).param("ready",ready).update();
    return ready?VisibilityDelivery.Gate.ALIGNED:VisibilityDelivery.Gate.WAIT;
  }

  // Compute outside locks. The transaction that publishes subsequently checks this exact journal again.
  String beforeVersion(String source,JsonNode model) {
    if(!imported()) return null;
    var prior=read(source,false);
    if(stopping(prior)) return null;
    // Nothing public to protect: an ordinary file does not depend on Semantic families nor on the reading of UDP.
    if(offline(prior) && !prior.has("flight")) return hash(prior);
    if(prior.has("paused")) return null;
    var check=new OpenDataVersion(db,tenant,source);
    var matches=check.read(()->queuedFamilies(model));
    return tx.execute(status->{
      lock(source);
      var j=read(source,true);
      if(stopping(j) || j.has("paused") || !imported()) return null;
      if(publicRule(j.path("state")) && matches.unsafe(j.at("/state/rule"))
          || j.has("flight") && matches.unsafe(j.path("rule"))) {
        stop(j,tenant,source,UUID.randomUUID(),Instant.now());
        launch(source,j);
        return null;
      }
      return j.has("flight")?null:hash(j);
    });
  }

  void checkVersion(String source,String check) {
    if(!hash(read(source,true)).equals(check)) throw RowCsvExecution.pending();
  }

  private void lock(String source) {
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for update")
        .param("s",source).query(String.class).single();
  }

  record Work(String source,String ref,UUID practice,UUID fence,long attempt,ObjectNode journal,OpenDataPhase phase) {}

  @Scheduled(fixedDelay=1000,initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void poll() {
    if(!working.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try {
        if(!imported()) return;
        for(int i=0;i<16;i++) {
          if(!step(false)) return;
        }
      } catch(RuntimeException failure) {
        org.slf4j.LoggerFactory.getLogger(OpenDataDelivery.class).warn("OPEN_DATA_PAUSED cause={}",failure.getClass().getSimpleName());
      } finally { working.set(false); }
    });
  }

  // Reserve independent control capacity for removal even if another source is slow.
  private final AtomicBoolean removing=new AtomicBoolean();
  @Scheduled(fixedDelay=500)
  void urgent() {
    if(!removing.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try {
        if(imported()) step(true);
      } catch(RuntimeException failure) {
        org.slf4j.LoggerFactory.getLogger(OpenDataDelivery.class).warn("OPEN_DATA_STOP_PAUSED cause={}",failure.getClass().getSimpleName());
      } finally { removing.set(false); }
    });
  }

  boolean step(boolean urgent) {
    var w=tx.execute(status->claim(urgent));
    if(w==null) return false;
    deliver(w);
    return true;
  }

  /** Withdrawn, and UDP has not yet said again that nothing of it is on the internet. */
  private static final String UNCONFIRMED="""
      j.tenant_id=:t and s.status='DISABLED' and (j.journal->'leaving' is null or j.due_at is null or j.due_at<=clock_timestamp())
        and not (coalesce(j.journal->'state'->>'withdrawn'='true' or j.journal->>'absent'='true',false)
          and coalesce(j.last_read>=:epoch,false))
      """;
  /** The publication was withdrawn, and UDP and Ingestion have confirmed it. Nothing else is ever sent for it. */
  private static final String WITHDRAWN="""
      and s.status='DISABLED' and exists(select from ouf_onboarding.row_mapping_withdrawal_outbox w where w.scope=b.bundle_ref and
      """+RECEIVED+")";

  /**
   * Any phase -> WITHDRAWING. The receipt of UDP already closed the edition: one read confirms it here, and again after
   * a recovery. A request still on its way loses its turn, whatever its pause or its attempts were.
   */
  private Work withdrawing() {
    // This runs at every idle step. Two tables tell that nothing waits, whatever the number of the past withdrawals.
    if(!db.sql("select exists(select from ouf_onboarding.csv_open_data j join ouf_onboarding.source s using(source_id) where "+UNCONFIRMED+")")
        .param("t",tenant).param("epoch",java.sql.Timestamp.from(epoch)).query(Boolean.class).single()) return null;
    var w=db.sql("select p.source_id,b.bundle_ref,p.practice_id,j.attempts,j.journal "+PUBLICATION+"""
        join ouf_onboarding.csv_open_data j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where
        """+UNCONFIRMED+WITHDRAWN+" order by j.journal->'leaving' is not null,j.due_at,p.source_id limit 1 for update of j skip locked")
        .param("t",tenant).param("epoch",java.sql.Timestamp.from(epoch)).query((r,i)->{
          var j=parseFile(r.getString(5));
          boolean started=j.has("leaving");
          if(!started) j.put("leaving",exposed(j));
          OpenDataRows.remember(j,j.path("rule"));
          forget(j);
          j.remove(List.of("stop","absent"));
          return new Work(r.getString(1),r.getString(2),r.getObject(3,UUID.class),UUID.randomUUID(),started?r.getLong(4)+1:1,j,
              OpenDataPhase.WITHDRAWING);
        }).optional().orElse(null);
    if(w!=null) db.sql("""
        update ouf_onboarding.csv_open_data set journal=cast(:j as jsonb),attempts=:n,fence=:f,checked_at=null,blocked=false,
          first_at=case when :n>1 then coalesce(first_at,clock_timestamp()) else clock_timestamp() end,
          waiting=null,due_at=clock_timestamp()+interval '90 seconds'
        where tenant_id=:t and source_id=:s
        """).param("t",tenant).param("s",w.source).param("f",w.fence).param("n",w.attempt).param("j",canonical(w.journal)).update();
    return w;
  }

  /** Something is, or could still be, on the internet. */
  static boolean exposed(JsonNode j) {
    return publicRule(j.path("state")) || j.has("unsettled") || "APPROVE".equals(j.at("/flight/action").asText()) || stopping(j);
  }

  private Work claim(boolean urgent) {
    // The warning survives a later successful receipt. A long Retry-After does not defer the warning.
    db.sql("""
        insert into ouf_onboarding.csv_open_data_history(tenant_id,source_id,practice_id,actor,kind,decision_id)
        select j.tenant_id,j.source_id,p.practice_id,'ONBOARDING','STOP_DELAYED',
            cast(coalesce(j.journal->>'stop',j.journal->'flight'->>'decisionRef') as uuid)
        from ouf_onboarding.csv_open_data j join ouf_onboarding.csv_practice p using(tenant_id,source_id)
        where j.tenant_id=:t and j.phase in ('STOP_BASE','STOP') and j.first_at+interval '24 hours'<=clock_timestamp()
          and not exists(select from ouf_onboarding.csv_open_data_history h
            where h.tenant_id=j.tenant_id and h.source_id=j.source_id and h.kind='STOP_DELAYED'
              and h.decision_id=cast(coalesce(j.journal->>'stop',j.journal->'flight'->>'decisionRef') as uuid))
        on conflict do nothing
        """).param("t",tenant).update();
    db.sql("""
        select j.source_id from ouf_onboarding.csv_open_data j join ouf_onboarding.source s using(source_id)
        where j.tenant_id=:t and j.phase in ('PREPARE','APPROVE','COMPUTING')
          and (j.fence is null or j.due_at<=clock_timestamp())
          and (j.attempts>=128 and j.due_at<=clock_timestamp()
          or j.first_at+interval '24 hours'<=clock_timestamp())
        order by j.source_id limit 50 for update of s,j skip locked
        """).param("t",tenant).query(String.class).list().forEach(this::abandon);
    var w=db.sql("select p.source_id,b.bundle_ref,p.practice_id,j.attempts,j.journal,j.phase "+PUBLICATION+"""
        join ouf_onboarding.csv_open_data j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where p.tenant_id=:t and j.due_at<=clock_timestamp()
          and (j.phase in ('STOP_BASE','STOP','READ') or j.attempts<128
            and (j.first_at is null or j.first_at+interval '24 hours'>clock_timestamp()))
          and (:any or j.phase in ('STOP_BASE','STOP'))
        """+ACTIVE+"""
        order by (j.phase in ('STOP_BASE','STOP')) desc,j.due_at,p.source_id
        limit 1 for update of j skip locked
        """).param("t",tenant).param("any",!urgent).query((r,i)->new Work(r.getString(1),r.getString(2),
            r.getObject(3,UUID.class),UUID.randomUUID(),r.getLong(4)+1,parseFile(r.getString(5)),OpenDataPhase.valueOf(r.getString(6)))).optional().orElse(null);
    if(w!=null) db.sql("""
        update ouf_onboarding.csv_open_data set attempts=attempts+1,fence=:f,checked_at=null,
          first_at=coalesce(first_at,clock_timestamp()),due_at=clock_timestamp()+interval '90 seconds'
        where tenant_id=:t and source_id=:s
        """).param("t",tenant).param("s",w.source).param("f",w.fence).update();
    // Last: it only confirms what UDP has already closed, and a removal never waits behind it.
    return w!=null?w:withdrawing();
  }

  private boolean current(Work w) {
    if(w.phase==OpenDataPhase.WITHDRAWING) return db.sql("select exists(select 1 "+PUBLICATION+"""
        join ouf_onboarding.csv_open_data j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where p.tenant_id=:t and p.source_id=:s and b.bundle_ref=:ref and j.fence=:f and j.due_at>clock_timestamp()
        """+WITHDRAWN+")").param("t",tenant).param("s",w.source).param("ref",w.ref).param("f",w.fence)
        .param("epoch",java.sql.Timestamp.from(epoch)).query(Boolean.class).single();
    return db.sql("select exists(select 1 "+PUBLICATION+"""
        join ouf_onboarding.csv_open_data j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where p.tenant_id=:t and p.source_id=:s and b.bundle_ref=:ref and j.fence=:f
          and j.due_at>clock_timestamp() and (j.phase in ('STOP_BASE','STOP','READ')
            or j.first_at+interval '24 hours'>clock_timestamp())
        """+ACTIVE+")").param("t",tenant).param("s",w.source).param("ref",w.ref).param("f",w.fence)
        .query(Boolean.class).single();
  }

  // A positive command may be reconciled after a policy change, but cannot be sent on the old authority.
  private boolean authorized(Work w) {
    var j=w.journal;
    return current(w) && w.practice.toString().equals(j.path("practice").asText())
        && policy().equals(j.path("policy").asText())
        && Instant.now().isBefore(Instant.parse(j.required("expires").asText()))
        && db.sql("""
            select exists(select from ouf_onboarding.csv_visibility v
              join ouf_onboarding.csv_execution x on x.practice_id=:p
              join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id
              where v.tenant_id=:t and v.source_id=:s and v.journal->'state'->>'stateHash'=:h
                and v.journal->'flight' is null and v.journal->'pending' is null and v.journal->'hidden' is null
                and v.journal->'confirm' is null and (d.consent_until is null or d.consent_until>clock_timestamp()))
            """).param("t",tenant).param("s",w.source).param("p",w.practice)
            .param("h",j.required("visibilityHash").asText()).query(Boolean.class).single();
  }

  private void deliver(Work w) {
    try {
      var j=w.journal;
      var event=(ObjectNode)j.get("flight");
      var query=VisibilityWire.lookup(tenant,w.source,w.ref,UUID.randomUUID(),event);
      boolean stop=w.phase==OpenDataPhase.STOP;
      ObjectNode reply=null,peer=null;
      if(w.phase.lookup(w.attempt)) {
        reply=gateway.openData(query,true,()->current(w));
        peer=verify(reply,query,true);
        require(event!=null || reply.has("status"),"OPEN_DATA_DRIFT");
        if(peer==null && w.phase!=OpenDataPhase.WITHDRAWING) throw new RowDelivery.Transient(0);
      }
      if(event!=null && (reply==null || reply.has("status") && !peer.path("withdrawn").asBoolean())) {
        boolean valid=stop || same(j.required("state"),peer) && w.ref.equals(peer.path("bundleRef").asText())
            && w.ref.equals(event.path("bundleRef").asText()) && Instant.now().isBefore(Instant.parse(j.required("expires").asText()))
            && (!"APPROVE".equals(event.path("action").asText()) || event.get("draftHash").equals(peer.at("/draft/draftHash")));
        if(valid && !stop) {
          valid=authorized(w);
          if(valid) {
            var model=db.sql("""
                select c.model from ouf_onboarding.csv_execution x
                join ouf_onboarding.csv_review r using(practice_id,challenge_id)
                join ouf_onboarding.csv_receipt c using(practice_id,revision) where x.practice_id=:p
                """).param("p",w.practice).query(String.class).single();
            valid=queuedFamilies(parseFile(model)).generation.equals(j.path("generation").asText());
          }
        }
        if(valid) {
          reply=gateway.openData(event,false,()->stop?current(w):authorized(w));
          peer=verify(reply,query,false);
        }
      }
      if(peer!=null && peer.hasNonNull("published")) {
        var name=peer.at("/rule/name").asText();
        require(name.matches("[a-z0-9]+(-[a-z0-9]+)*") && name.length()<=80
            && (config.publicBaseUrl()+"/"+name).equals(peer.at("/published/url").asText()),"OPEN_DATA_DRIFT");
      }
      if(peer!=null && !w.ref.equals(peer.path("bundleRef").asText())) require(db.sql("""
          select exists(select from ouf_onboarding.row_mapping_bundle where tenant_id=:t and source_id=:s and bundle_ref=:r)
          """).param("t",tenant).param("s",w.source).param("r",peer.required("bundleRef").asText()).query(Boolean.class).single(),
          "OPEN_DATA_DRIFT");
      var received=peer;
      var evidence=reply;
      tx.executeWithoutResult(status->settle(w,received,event,evidence));
    } catch(RuntimeException failure) {
      long delay=w.phase.delay(failure,w.attempt);
      if(delay<0) tx.executeWithoutResult(status->{
        lock(w.source);
        if(db.sql("select 1 from ouf_onboarding.csv_open_data where tenant_id=:t and source_id=:s and fence=:f for update")
            .param("t",tenant).param("s",w.source).param("f",w.fence).query(Integer.class).optional().isPresent()) abandon(w.source);
      });
      else db.sql("""
          update ouf_onboarding.csv_open_data set fence=null,waiting=:reason,
            due_at=clock_timestamp()+make_interval(secs=>:wait)
          where tenant_id=:t and source_id=:s and fence=:f
          """).param("t",tenant).param("s",w.source).param("f",w.fence).param("wait",delay)
          .param("reason",VisibilityDelivery.reason(failure)).update();
    }
  }

  // A draft or an approval that cannot succeed is dropped and the person can ask again. The next reading takes the
  // true state from UDP: if the lost command was applied after all, requiresStop removes it from the internet.
  // The source is already locked, as for the renewal: launch also writes its execution.
  private void abandon(String source) {
    var j=read(source,true);
    if("APPROVE".equals(j.at("/flight/action").asText())) j.put("unsettled",true);
    j.remove("paused");
    forget(j);
    j.put("result","REFUSED");
    launch(source,j);
  }

  private void settle(Work w,ObjectNode peer,ObjectNode event,ObjectNode reply) {
    lock(w.source);
    var j=read(w.source,true);
    if(!current(w)) return;
    j.remove("paused");
    boolean applied=reply.path("applied").asBoolean();
    String action=event==null?"":event.required("action").asText();
    if(event!=null) {
      db.sql("""
          insert into ouf_onboarding.csv_open_data_history(tenant_id,source_id,practice_id,actor,kind,decision_id,event,receipt)
          values(:t,:s,:p,'UDP',:kind,:id,cast(:event as jsonb),cast(:receipt as jsonb))
          """).param("t",tenant).param("s",w.source).param("p",w.practice).param("kind",applied?action+"_DONE":"REFUSED")
          .param("id",VisibilityWire.uuid(event.get("decisionRef"))).param("event",canonical(event)).param("receipt",canonical(reply)).update();
    }
    var next=w.phase.receive(j,peer,applied,tenant,w.source,Instant.now());
    if(peer!=null && peer.path("withdrawn").asBoolean())
      db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",w.source).update();
    boolean retry=next==OpenDataPhase.Next.RETRY_STOP;
    boolean continuing=retry || next==OpenDataPhase.Next.SEND_STOP && w.phase.removing();
    long delay=switch(next) {
      case IDLE, SEND_STOP -> 0;
      case POLL_DRAFT -> 5;
      case RETRY_STOP -> w.phase.delay(new RowDelivery.Transient(0),w.attempt);
    };
    db.sql("""
        update ouf_onboarding.csv_open_data set journal=cast(:j as jsonb),
          attempts=case when :continuing then attempts else 0 end,
          first_at=case when :continuing then first_at end,waiting=case when :retry then 'REFUSED' end,
          fence=null,last_read=clock_timestamp(),checked_at=case when :idle then clock_timestamp() end,
          due_at=case when not :idle then clock_timestamp()+make_interval(secs=>:delay) end
        where tenant_id=:t and source_id=:s and fence=:f
        """).param("t",tenant).param("s",w.source).param("f",w.fence).param("j",canonical(j))
        .param("idle",next==OpenDataPhase.Next.IDLE).param("continuing",continuing)
        .param("retry",retry).param("delay",delay).update();
    if(next!=OpenDataPhase.Next.POLL_DRAFT || event!=null) wake(w.source);
  }
}
