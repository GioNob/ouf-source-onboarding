package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import com.zaxxer.hikari.HikariDataSource;

/** Component benchmark only. No listener, IAM, THS or external destination. */
@EnabledIfSystemProperty(named="row.load",matches="true")
class RowLoadTest {
  private static final int SIZE=3000, CLIENTS=100, FIELDS=1000, SEED=3205;
  private static final String TENANT="synthetic";
  private static UUID id(String prefix,int i) {
    return UUID.nameUUIDFromBytes((prefix+SEED+"-"+i).getBytes(StandardCharsets.UTF_8));
  }

  @Test void paired() throws Exception {
    RowV2ContractTest.verifyInventory();
    var url=System.getenv("OUF_ONB_DB_URL");
    var user=System.getenv("OUF_ONB_DB_USER");
    var password=System.getenv("OUF_ONB_DB_PASSWORD");
    var base=URI.create(url.substring(5));
    try (var conn=DriverManager.getConnection(url,user,password);var sql=conn.createStatement()) {
      for (boolean enabled:List.of(false,true)) {
        String name="ouf_load_"+UUID.randomUUID().toString().replace("-","");
        var local="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
        sql.execute("create database "+name);
        try (var ds=new HikariDataSource()) {
          ds.setJdbcUrl(local);
          ds.setUsername(user);
          ds.setPassword(password);
          ds.setMaximumPoolSize(12);
          Flyway.configure().dataSource(ds).schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load().migrate();
          run(JdbcClient.create(ds),enabled);
        } finally { sql.execute("drop database "+name+" with (force)"); }
      }
    }
  }

  private static void run(JdbcClient db,boolean enabled) throws Exception {
    var material=JSON.createObjectNode().put("revision",1).put("state","PROJECTED");
    if (enabled) {
      material.put("contract",RowV2.CONTRACT);
      material.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
    }
    var source=material.putObject("source").put("mode","SCHEMA").put("sourceId","fixture");
    source.set("unitProfileRef",RowV2ContractTest.model("prima").at("/source/unitProfileRef"));
    var projection=source.putObject("projection").put("operation","synthetic").put("typeName","synthetic").put("version","1");
    var doc=projection.putObject("document").put("type","object").put("nullable",false);
    var props=doc.putObject("properties");
    for (int j=0;j<FIELDS;j++) props.putObject("field"+j).put("type","string").put("nullable",false);
    doc.putArray("required").add("field0");
    projection.putArray("key").add("/field0");
    source.put("schemaHash",SourceApiSchemaV2.fingerprint("1",projection));
    var text=canonical(material);
    var digest=hash(material);
    for (int i=0;i<SIZE;i++) {
      db.sql("""
          with practice as (
            insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
              credential_state,credential_challenge,credential_expires_at)
            values (:p,:t,:subject,:binding,:slot,'BINDING_AVAILABLE',gen_random_uuid(),clock_timestamp())
            returning practice_id)
          insert into ouf_onboarding.row_model_history(tenant_id,analysis_id,practice_id,version,actor,auth_context,
              event_id,request_hash,material,material_hash)
          select :t,:a,practice_id,1,:subject,'fixture',gen_random_uuid(),:h,:material,:h from practice
          """).param("p",id("practice",i)).param("a",id("analysis",i)).param("t",TENANT)
          .param("subject","user-"+(i%CLIENTS)).param("binding","gateway://sources/"+id("practice",i))
          .param("slot",id("practice",i).toString()).param("h",digest).param("material",text).update();
    }
    var results=new ConcurrentLinkedQueue<String>();
    var status=new ConcurrentLinkedQueue<Long>();
    var pages=new ConcurrentLinkedQueue<Long>();
    var service=new RowModelService(null,null,null,null,null,null,false,Duration.ofMinutes(1),"");
    service.v2Enabled=enabled;
    for (int half=0;half<2;half++) {
      var archive=new RowModelArchive(db,null);
      try(var pool=Executors.newFixedThreadPool(CLIENTS)) {
        var tasks=new ArrayList<Callable<Void>>();
        for(int i=half*SIZE/2;i<(half+1)*SIZE/2;i++) {
          final int n=i;
          tasks.add(()->{
            var scope=new RowModelArchive.Scope(id("practice",n),id("analysis",n));
            int lag=40+new Random(SEED+n).nextInt(21);
            long start=System.nanoTime();
            Thread.sleep(lag);
            var e=archive.read(TENANT,scope,null);
            long middle=System.nanoTime();
            Thread.sleep(lag);
            var page=service.page(scope,e,(n%125)*8,8,"FIELDS",true);
            RowModelService.bounded(page);
            long end=System.nanoTime();
            status.add(middle-start);
            pages.add(end-middle);
            results.add(scope.analysisId()+","+lag+","+(middle-start)+","+(end-middle));
            return null;
          });
        }
        for(var result:pool.invokeAll(tasks)) result.get();
      }
    }
    var rows=new ArrayList<>(results);
    Collections.sort(rows);
    rows.addFirst("analysisId,simulatedDelayMs,stateNs,pageNs");
    Files.write(Path.of("target","row-load-"+enabled+".csv"),rows);
    assertThat(results).hasSize(SIZE);
    System.out.printf(Locale.ROOT,"row.load v2=%s n=%d users=%d fields=%d seed=%d state_p99_ms=%.3f page_p99_ms=%.3f%n",
        enabled,SIZE,CLIENTS,FIELDS,SEED,p99(status),p99(pages));
    if (enabled) drain(db);
  }

  private static void drain(JdbcClient db) throws Exception {
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
          operation,stream,sequence,version_id,allowed,effective_at)
        select md5('event-'||i)::uuid,'synthetic','source-'||i,'bundle-'||i,'ONBOARDING',
          'WITHDRAW','WITHDRAW',1,md5('version-'||i)::uuid,false,clock_timestamp()
        from generate_series(1,3000) as n(i)
        """).update();
    var effects=ConcurrentHashMap.<String>newKeySet();
    RowDelivery.Channel peer=new RowDelivery.Channel() {
      public String fingerprint(com.fasterxml.jackson.databind.node.ObjectNode event,String recipient) {
        return hash(JSON.valueToTree(recipient));
      }
      public com.fasterxml.jackson.databind.node.ObjectNode exchange(com.fasterxml.jackson.databind.node.ObjectNode event,
          String recipient,boolean lookup) {
        var id=event.required("eventId").asText();
        String key=recipient+id;
        try { Thread.sleep(40+new Random(SEED+key.hashCode()).nextInt(21)); }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new AssertionError(stopped); }
        assertThat(lookup).isFalse();
        assertThat(effects.add(key)).isTrue();
        return JSON.createObjectNode().put("eventId",id).put("bodyHash",hash(event))
            .put("receiptRef","synthetic:"+key).put("duplicate",false);
      }
    };
    try (var pool=Executors.newFixedThreadPool(2)) {
      var tasks=new ArrayList<Callable<Void>>();
      for (String r:List.of("INGESTION_RUNTIME","UDP")) tasks.add(()->{
        var samples=new ArrayList<Long>();
        for(int half=0;half<2;half++) {
          var queue=new RowDelivery(db);
          for(int i=0;i<SIZE/2;i++) {
            long start=System.nanoTime();
            assertThat(queue.step(r,peer)).isTrue();
            samples.add(System.nanoTime()-start);
          }
        }
        System.out.printf(Locale.ROOT,"%s n=%d ack_p99_ms=%.3f%n",r,samples.size(),p99(samples));
        return null;
      });
      for (var result:pool.invokeAll(tasks)) result.get();
    }
    var rows=db.sql("""
        select event_id,outbox_ms,ingestion_ms,udp_ms from ouf_onboarding.row_control_status
        where complete order by event_id
        """).query((rs,i)->rs.getString(1)+","+rs.getString(2)+","+rs.getString(3)+","+rs.getString(4)).list();
    assertThat(rows).hasSize(SIZE);
    assertThat(effects).hasSize(2*SIZE);
    var output=new ArrayList<>(rows);
    output.addFirst("eventId,outboxMs,ingestionMs,udpMs");
    Files.write(Path.of("target","row-ack.csv"),output);
  }

  private static double p99(Collection<Long> values) {
    return values.stream().sorted().skip((long)Math.ceil(values.size()*.99)-1).findFirst().orElseThrow()/1e6;
  }
}
