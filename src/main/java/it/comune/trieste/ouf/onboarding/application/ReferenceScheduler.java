package it.comune.trieste.ouf.onboarding.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

/** Keep the module startup barrier and leave its control scheduler free during private HTTP calls. */
@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class ReferenceScheduler {
  private final ReferenceDelivery delivery;
  private final AtomicBoolean running=new AtomicBoolean();
  private final AtomicBoolean searching=new AtomicBoolean();
  private final Queue<Watch> waiting=new java.util.concurrent.ConcurrentLinkedQueue<>();

  private final JdbcClient db;
  private final TransactionTemplate tx;

  ReferenceScheduler(ReferenceDelivery delivery,JdbcClient db,TransactionTemplate tx) {
    this.delivery=delivery;
    this.db=db;
    this.tx=tx;
  }

  // Only live THS requests supply identity metadata. Never store a bearer or manufacture a new expiry.
  private static final String WATCH=ReferenceScheduler.class.getName()+".watch";
  private static final class Watch implements HttpSessionBindingListener {
    final CsvHuman.Reviewer human;
    final ReferenceReview review;
    final Set<UUID> denied=new HashSet<>();
    volatile boolean bound;
    UUID after;
    Watch(CsvHuman.Reviewer human,ReferenceReview review) {
      this.human=human;
      this.review=review;
    }
    @Override public void valueBound(HttpSessionBindingEvent event) { bound=true; }
    @Override public void valueUnbound(HttpSessionBindingEvent event) { bound=false; }
    void active() {
      if(!bound) throw new SecurityException();
      human.active();
    }
  }

  void watch(CsvHuman.Reviewer human,ReferenceReview review) {
    if(!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request)) return;
    var session=request.getRequest().getSession(false);
    if(session==null) return;
    if(session.getAttribute(WATCH) instanceof Watch prior && prior.human.equals(human)) return;
    var watch=new Watch(human,review);
    session.setAttribute(WATCH,watch);
    waiting.add(watch);
  }

  static Optional<UUID> next(JdbcClient db,CsvHuman.Reviewer human,UUID after) {
    human.active();
    var actor=human.actor();
    return db.sql("select p.practice_id "+CsvVersionDestinations.LISTED+"""
        and p.practice_id>:after
        and exists(select from ouf_onboarding.csv_reference_dependency dep
          where dep.tenant_id=p.tenant_id and dep.practice_id=p.practice_id and dep.revision=rv.revision
            and dep.generation>dep.examined)
        and not exists(select from ouf_onboarding.csv_reference_work w
          where w.practice_id=p.practice_id and w.operation='DISCOVER'
            and (w.state='BLOCKED' or w.dependency='REJECTED' or w.due>clock_timestamp()
              or w.state<>'DONE' and (w.began+interval '24 hours'<=clock_timestamp()
                or w.attempts>=128 and (w.dependency is not null or w.state='RUNNING'))))
        order by p.practice_id limit 1
        """).param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId())
        .param("after",after==null?new UUID(0,0):after).query(UUID.class).optional();
  }

  void revisit() {
    var watch=waiting.poll();
    if(watch==null) return;
    try {
      watch.active();
      watch.after=next(db,watch.human,watch.after).orElse(null);
      if(watch.after!=null && !watch.denied.contains(watch.after)) {
        try { watch.review.revisit(watch.human,watch.after,watch::active); }
        catch(SecurityException denied) {
          // A denied source must not prevent examination of the owner's other practices.
          watch.denied.add(watch.after);
        }
      }
    } catch(SecurityException denied) {
      watch.bound=false;
    } finally {
      if(watch.bound && java.time.Instant.now().isBefore(watch.human.expiresAt())) waiting.add(watch);
    }
  }

  private record Wake(long generation,String tenant,UUID practice,String type,int offset) {}

  // Index only the confirmed local model. No delegated read and no samples in this transaction.
  void index() {
    tx.executeWithoutResult(status->{
      var wake=db.sql("""
          select generation,tenant_id,practice_id,record_type,column_offset from ouf_onboarding.csv_reference_wake
          where state='READY' order by generation limit 1 for update skip locked
          """).query((r,i)->new Wake(r.getLong(1),r.getString(2),r.getObject(3,UUID.class),r.getString(4),r.getInt(5)))
          .optional().orElse(null);
      if(wake==null) return;
      if(wake.practice!=null && wake.type==null) {
        try {
          var model=db.sql("select b.approved_model "+VisibilityStore.PUBLICATION+
              " where p.practice_id=? and p.tenant_id=? "+VisibilityStore.ACTIVE)
              .param(wake.practice).param(wake.tenant).query(String.class).optional().map(RowJson::parseFile).orElse(null);
          if(model!=null) {
            var columns=new ArrayList<>(ReferenceDiscovery.columns(model).values());
            int end=Math.min(columns.size(),wake.offset+200);
            String type=ReferenceBindingV1.iri(model.at("/plan/roots/record"));
            ReferenceDiscovery.register(db,wake.tenant,model.at("/source/sourceId").asText(),wake.practice,
                model.required("revision").intValue(),type,columns.subList(wake.offset,end),new HashMap<>());
            db.sql("update ouf_onboarding.csv_reference_wake set column_offset=?,record_type=? where generation=?")
                .param(end).param(end==columns.size()?type:null).param(wake.generation).update();
            return;
          }
        } catch(IllegalArgumentException invalid) {
          db.sql("update ouf_onboarding.csv_reference_wake set state='BLOCKED' where generation=?")
              .param(wake.generation).update();
          return;
        }
      }
      int count=db.sql("""
          with batch as (
            select practice_id,rule_id,target_type from ouf_onboarding.csv_reference_dependency
            where tenant_id=:tenant and generation<:g and (target_type='' or target_type=:type or :type='')
            order by practice_id,rule_id,target_type limit 200 for update
          )
          update ouf_onboarding.csv_reference_dependency d set generation=:g from batch b
          where d.practice_id=b.practice_id and d.rule_id=b.rule_id and d.target_type=b.target_type and d.generation<:g
          """).param("tenant",wake.tenant).param("type",Objects.toString(wake.type,"")).param("g",wake.generation).update();
      if(count<200) db.sql("delete from ouf_onboarding.csv_reference_wake where generation=?").param(wake.generation).update();
    });
    db.sql("""
        delete from ouf_onboarding.csv_reference_scan where (scope,position) in
          (select scope,position from ouf_onboarding.csv_reference_scan where expires_at<=clock_timestamp() limit 200)
        """).update();
    db.sql("""
        delete from ouf_onboarding.csv_reference_cursor where token in
          (select token from ouf_onboarding.csv_reference_cursor where expires_at<=clock_timestamp() limit 200)
        """).update();
    db.sql("""
        delete from ouf_onboarding.csv_reference_option where option_id in
          (select o.option_id from ouf_onboarding.csv_reference_option o where o.expires_at<=clock_timestamp()
          and not exists(select from ouf_onboarding.csv_reference_preparation p where p.option_id=o.option_id) limit 200)
        """).update();
  }

  @Scheduled(fixedDelay=2000)
  void tick() {
    if(!waiting.isEmpty() && searching.compareAndSet(false,true))
      Thread.ofVirtual().name("reference-discovery").start(()->{
        try { revisit(); }
        catch(RuntimeException failure) {
          org.slf4j.LoggerFactory.getLogger(ReferenceScheduler.class).warn("REFERENCE_DISCOVERY_WAIT");
        } finally { searching.set(false); }
      });
    if(!running.compareAndSet(false,true)) return;
    Thread.ofVirtual().name("reference-delivery").start(()->{
      try {
        delivery.drain();
        index();
      } catch(RuntimeException failure) {
        org.slf4j.LoggerFactory.getLogger(ReferenceScheduler.class).warn("REFERENCE_INDEX_WAIT");
      }
      finally { running.set(false); }
    });
  }
}
