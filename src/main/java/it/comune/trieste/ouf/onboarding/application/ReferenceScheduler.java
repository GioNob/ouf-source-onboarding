package it.comune.trieste.ouf.onboarding.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

/** Keep the module startup barrier and leave its control scheduler free during private HTTP calls. */
@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class ReferenceScheduler {
  private final ReferenceDelivery delivery;
  private final AtomicBoolean running=new AtomicBoolean();

  private final JdbcClient db;
  private final TransactionTemplate tx;

  ReferenceScheduler(ReferenceDelivery delivery,JdbcClient db,TransactionTemplate tx) {
    this.delivery=delivery;
    this.db=db;
    this.tx=tx;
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
