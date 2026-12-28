package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.sql.DriverManager;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** The periodic continuity arrives after the withdrawals and the open data, on an installation that has already run them. */
class PeriodicMigrationTest {
  @ParameterizedTest @ValueSource(strings={"107","113","114","119"})
  void itRunsWhereverTheInstallationHadStoppedAndLeavesTheSameSchema(String stopped) throws Exception {
    String url=System.getenv("OUF_ONB_DB_URL"),user=System.getenv("OUF_ONB_DB_USER"),password=System.getenv("OUF_ONB_DB_PASSWORD");
    var base=URI.create(url.substring(5));
    String name="ouf_periodic_"+UUID.randomUUID().toString().replace("-","");
    var schemas=new ArrayList<List<String>>();
    try(var control=DriverManager.getConnection(url,user,password);var admin=control.createStatement()) {
      for(String target:List.of("0",stopped)) {
        admin.execute("create database "+name);
        try {
          var ds=new DriverManagerDataSource("jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),
              "/"+name,base.getQuery(),null),user,password);
          var db=JdbcClient.create(ds);
          String row="select jsonb_strip_nulls(to_jsonb(e))::text from ouf_onboarding.row_control_event e";
          String before=null;
          if(!target.equals("0")) {
            Flyway.configure().dataSource(ds).schemas("ouf_onboarding").target(target).load().migrate();
            // A decision of a file, already written by the version that is running.
            try(var one=ds.getConnection();var write=one.createStatement()) {
              write.execute("set session_replication_role=replica");
              write.execute("""
                  insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,
                    sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,withdrawal_head,config_revision)
                  values(gen_random_uuid(),'tenant','source','ref','ONBOARDING','PUBLISH','PUBLISH:ref',1,gen_random_uuid(),1,
                    'decision',true,clock_timestamp(),clock_timestamp()+interval '1 hour',0,1)
                  """);
            }
            before=db.sql(row).query(String.class).single();
          }
          Flyway.configure().dataSource(ds).schemas("ouf_onboarding").load().migrate();
          if(before!=null) assertThat(db.sql(row).query(String.class).single()).isEqualTo(before);
          assertThat(db.sql("select count(*) from ouf_onboarding.row_periodic_lifecycle").query(Integer.class).single()).isZero();
          schemas.add(db.sql("""
              select 'function '||p.oid::regprocedure||md5(pg_get_functiondef(p.oid)) from pg_proc p
                join pg_namespace n on n.oid=p.pronamespace where n.nspname like 'ouf\\_%' and p.prokind='f'
              union all select 'view '||c.oid::regclass||md5(pg_get_viewdef(c.oid)) from pg_class c
                join pg_namespace n on n.oid=c.relnamespace where n.nspname like 'ouf\\_%' and c.relkind='v'
              union all select 'column '||table_schema||'.'||table_name||'.'||column_name||' '||data_type||' '||is_nullable
                from information_schema.columns where table_schema like 'ouf\\_%'
              union all select 'index '||indexdef from pg_indexes where schemaname like 'ouf\\_%'
              union all select 'trigger '||pg_get_triggerdef(t.oid) from pg_trigger t where not t.tgisinternal
              order by 1
              """).query(String.class).list());
        } finally {
          admin.execute("drop database if exists "+name+" with (force)");
        }
      }
    }
    assertThat(schemas.getLast()).isEqualTo(schemas.getFirst()).hasSizeGreaterThan(100);
  }
}
