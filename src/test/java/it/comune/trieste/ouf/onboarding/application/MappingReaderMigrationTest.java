package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import java.net.URI;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

class MappingReaderMigrationTest {
  @Test void decisionsRecordedUnderAClientStayAsHistoryAndNewOnesNeedARole() throws Exception {
    String url=System.getenv("OUF_ONB_DB_URL"),user=System.getenv("OUF_ONB_DB_USER"),password=System.getenv("OUF_ONB_DB_PASSWORD");
    var base=URI.create(url.substring(5));
    String name="ouf_reader_"+UUID.randomUUID().toString().replace("-","");
    String local="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
    try(var control=DriverManager.getConnection(url,user,password);var admin=control.createStatement()) {
      admin.execute("create database "+name);
      try {
        var ds=new DriverManagerDataSource(local,user,password);
        var db=JdbcClient.create(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target("105").load().migrate();
        var id=UUID.randomUUID();
        // Only the decision and what the views join: the rest of the publication does not matter here.
        tx.executeWithoutResult(status->{
          db.sql("set local session_replication_role=replica").update();
          for(int version=1;version<=2;version++) db.sql("""
              insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
              values('policy',:v,clock_timestamp(),'test',:h,'{}')
              """).param("v",version).param("h","sha256:"+String.valueOf(version).repeat(64)).update();
          db.sql("insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version,activated_at) "
              +"values(true,'policy',2,clock_timestamp())").update();
          db.sql("""
              insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,bundle_version,
                tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,decision_code,
                authentication_context_ref,decided_at)
              values(:id,'decision','policy',1,'tenant','client','client','ouf.onboarding.configuration.read','READ',true,
                'ALLOWED','acr',clock_timestamp())
              """).param("id",id).update();
          insert(db,id,1,"[\"MAPPING_READ\", \"ref\", \"client\"]");
        });
        String before=row(db,id);
        Flyway.configure().dataSource(ds).schemas("ouf_onboarding").load().migrate();
        assertThat(row(db,id)).isEqualTo(before);
        // A change of policy confirms the decisions of this view: one without a role would stop all of them.
        assertThat(db.sql("select count(*) from ouf_onboarding.row_pending_read_confirmation").query(Integer.class).single()).isZero();
        for(var each:new String[]{"client","UDP"}) {
          var next=UUID.randomUUID();
          org.assertj.core.api.ThrowableAssert.ThrowingCallable write=()->tx.executeWithoutResult(status->{
            db.sql("set local session_replication_role=replica").update();
            insert(db,next,2,"[\"MAPPING_READ\", \"ref\", \""+each+"\"]");
          });
          if(each.equals("UDP")) assertThatCode(write).doesNotThrowAnyException();
          else assertThatThrownBy(write).hasMessageContaining("row_read_role_required");
        }
      } finally {
        admin.execute("drop database if exists "+name+" with (force)");
      }
    }
  }

  private static void insert(JdbcClient db,UUID id,int sequence,String stream) {
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,
          sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision,
          withdrawal_head,config_revision)
        values(:id,'tenant','source','ref','AUTHORIZATION','MAPPING_READ',:stream,:n,gen_random_uuid(),:n,'decision',true,
          clock_timestamp(),clock_timestamp()+interval '1 hour','csv-execution-v2:tenant:udp:ouf.onboarding.configuration.read',1,0,1)
        """).param("id",id).param("stream",stream).param("n",sequence).update();
  }

  // A column added later is empty here: what was recorded is the same.
  private static String row(JdbcClient db,UUID id) {
    return db.sql("select jsonb_strip_nulls(to_jsonb(e))::text from ouf_onboarding.row_control_event e where event_id=:id")
        .param("id",id).query(String.class).single();
  }
}
