package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.sql.DriverManager;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RowDeliveryTest {
  private static final String I="INGESTION_RUNTIME", U="UDP";

  // Substitute only the remote, committing its receipt before the simulated lost response.
  static class Peer implements RowDelivery.Channel {
    final Map<String,ObjectNode> effects=new HashMap<>();
    int sends,lookups;
    public String fingerprint(ObjectNode body,String recipient) { return hash(JSON.valueToTree(recipient)); }
    public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
      String id=body.get("eventId").asText(),key=recipient+id;
      if (reconcile) {
        lookups++;
        return effects.get(key).deepCopy().put("duplicate",true);
      }
      sends++;
      var reply=JSON.createObjectNode().put("eventId",id).put("bodyHash",hash(body))
          .put("receiptRef","receipt:"+key).put("duplicate",false);
      assertThat(effects.putIfAbsent(key,reply)).isNull();
      if (recipient.equals(U) && "source".equals(body.path("sourceId").asText())
          && body.path("sequence").asInt()==1) throw new RowDelivery.Transient(120);
      return reply;
    }
  }

  @Test void ackMustBindOriginalBytesAndIdentity() {
    var id=UUID.randomUUID();
    var body=JSON.createObjectNode().put("sequence",1);
    var ack=JSON.createObjectNode().put("bodyHash",hash(body)).put("eventId",id.toString())
        .put("receiptRef","receipt").put("duplicate",true);
    RowDelivery.verifyAck(ack,id,hash(body));
    assertThatThrownBy(()->RowDelivery.verifyAck(ack,UUID.randomUUID(),hash(body))).hasMessage("ROW_ACK");
    assertThatThrownBy(()->RowDelivery.verifyAck(ack,id,hash(body.deepCopy().put("sequence",2)))).hasMessage("ROW_ACK");
    assertThatThrownBy(()->RowDelivery.verifyAck(ack.put("extra",1),id,hash(body))).hasMessage("ROW_ACK");
  }

  private void insert(JdbcClient db,int sequence) {
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
          operation,stream,sequence,version_id,allowed,effective_at)
        values(gen_random_uuid(),'fixture','source',:ref,'ONBOARDING','WITHDRAW','WITHDRAW',:seq,
          gen_random_uuid(),false,clock_timestamp())
        """).param("seq",sequence).param("ref","bundle:"+sequence).update();
  }

  @Test void independentAcksGapRestartAndDurableExhaustion() throws Exception {
    var url=System.getenv("OUF_ONB_DB_URL");
    var user=System.getenv("OUF_ONB_DB_USER");
    var password=System.getenv("OUF_ONB_DB_PASSWORD");
    String name="ouf_delivery_"+UUID.randomUUID().toString().replace("-","");
    var base=URI.create(url.substring(5));
    var isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
    try(var conn=DriverManager.getConnection(url,user,password);var sql=conn.createStatement()) {
      sql.execute("create database "+name);
      try {
        Flyway.configure().dataSource(isolated,user,password).schemas("ouf_onboarding")
            .defaultSchema("ouf_onboarding").load().migrate();
        var db=JdbcClient.create(new DriverManagerDataSource(isolated,user,password));
        var peer=new Peer();
        var queue=new RowDelivery(db);
        insert(db,2);
        assertThat(queue.step(I,peer)).isFalse();
        insert(db,1);
        assertThat(queue.step(I,peer)).isTrue();
        assertThat(queue.step(U,peer)).isTrue();
        assertThat(queue.step(I,peer)).isTrue();
        assertThat(queue.step(I,peer)).isFalse();
        assertThat(queue.step(U,peer)).isFalse();
        var completed="select count(*) from ouf_onboarding.row_control_status where complete";
        assertThat(db.sql(completed).query(Integer.class).single()).isZero();
        assertThat(db.sql("""
            update ouf_onboarding.row_control_delivery set due_at=clock_timestamp()
            where state='PAUSED' and due_at>=first_at+interval '120 seconds'
            """).update()).isOne();
        var restart=new RowDelivery(db);
        assertThat(restart.step(U,peer)).isTrue();
        assertThat(restart.step(U,peer)).isTrue();
        assertThat(peer.lookups).isOne();
        assertThat(peer.sends).isEqualTo(4);
        assertThat(db.sql(completed).query(Integer.class).single()).isEqualTo(2);
        insert(db,3);
        db.sql("""
            update ouf_onboarding.row_control_delivery set state='SENDING',fence=gen_random_uuid(),
              attempts=case when recipient='UDP' then 128 else 5 end,
              first_at=clock_timestamp()-interval '25 hours',due_at=clock_timestamp()-interval '1 second'
            where state='READY'
            """).update();
        for (String r:List.of(I,U)) assertThat(new RowDelivery(db).step(r,peer)).isFalse();
        assertThat(db.sql("select count(*) from ouf_onboarding.row_control_delivery where state='EXHAUSTED'")
            .query(Integer.class).single()).isEqualTo(2);
        insert(db,4);
        assertThat(restart.step(I,peer)).isFalse();
        assertThat(restart.step(U,peer)).isFalse();
        assertThat(peer.sends).isEqualTo(4);
        db.sql("""
            insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
              operation,stream,sequence,version_id,allowed,effective_at)
            values(gen_random_uuid(),'fixture','independent','other','ONBOARDING','WITHDRAW','WITHDRAW',1,
              gen_random_uuid(),false,clock_timestamp())
            """).update();
        var stale=new Peer() {
          @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
            var result=super.exchange(body,recipient,reconcile);
            if (reconcile) return result;
            db.sql("""
                update ouf_onboarding.row_control_delivery set due_at=clock_timestamp()-interval '1 second'
                where event_id=:event and recipient=:r
                """).param("event",UUID.fromString(body.required("eventId").asText())).param("r",recipient).update();
            return result;
          }
        };
        assertThat(restart.step(I,stale)).isTrue();
        assertThat(db.sql(completed).query(Integer.class).single()).isEqualTo(2);
        assertThat(new RowDelivery(db).step(I,stale)).isTrue();
        assertThat(stale.sends).isOne();
        assertThat(stale.lookups).isOne();
        assertThat(db.sql("""
            select state from ouf_onboarding.row_control_delivery d join ouf_onboarding.row_control_event e using(event_id)
            where e.source_id='independent' and d.recipient='INGESTION_RUNTIME'
            """).query(String.class).single()).isEqualTo("ACK");
        var beforeCommit=new Peer() {
          ObjectNode original;
          @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
            if (original==null) {
              assertThat(reconcile).isFalse();
              original=body.deepCopy();
              throw new RowDelivery.Transient(0);
            }
            assertThat(body).isEqualTo(original);
            if (reconcile) {
              lookups++;
              return JSON.createObjectNode().put("status","ABSENT")
                  .put("eventId",body.required("eventId").asText()).put("bodyHash",hash(body));
            }
            assertThat(lookups).isOne();
            return super.exchange(body,recipient,false);
          }
        };
        assertThat(restart.step(U,beforeCommit)).isTrue();
        assertThat(beforeCommit.effects).isEmpty();
        assertThat(db.sql("""
            update ouf_onboarding.row_control_delivery set due_at=clock_timestamp()
            where recipient='UDP' and state='PAUSED' and attempts=1
            """).update()).isOne();
        assertThat(new RowDelivery(db).step(U,beforeCommit)).isTrue();
        assertThat(beforeCommit.effects).hasSize(1);
        assertThat(db.sql(completed).query(Integer.class).single()).isEqualTo(3);
        assertThat(restart.step(U,beforeCommit)).isFalse();
      } finally { sql.execute("drop database "+name+" with (force)"); }
    }
  }
}
