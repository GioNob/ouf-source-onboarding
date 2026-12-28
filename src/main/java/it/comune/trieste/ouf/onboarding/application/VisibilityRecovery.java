package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityStore.*;
import static it.comune.trieste.ouf.onboarding.application.VisibilityWire.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

/** Offline image entry point. No application context, scheduler, web server, storage or outbound client. */
public final class VisibilityRecovery {
  private final JdbcClient db;
  private final VisibilityStore store;
  private final String tenant;
  private final Instant epoch;
  private OpenDataRecovery internet;

  VisibilityRecovery(JdbcClient db,String tenant,Instant epoch) {
    this.db=db;
    store=new VisibilityStore(db);
    this.tenant=tenant;
    this.epoch=epoch;
  }

  private static String env(String name) {
    String value=System.getenv(name);
    require(value!=null && !value.isBlank(),INVALID);
    return value;
  }

  public static void run(String[] args) {
    try {
      require(args.length==2,INVALID);
      var ds=new DriverManagerDataSource(env("OUF_ONB_DB_URL"),env("OUF_ONB_DB_USER"),env("OUF_ONB_DB_PASSWORD"));
      var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
      tx.setIsolationLevel(TransactionTemplate.ISOLATION_SERIALIZABLE);
      boolean exporting=args[0].equals("esporta");
      var command=new VisibilityRecovery(JdbcClient.create(ds),env("OUF_ONB_ROW_MODEL_WORKLOAD_TENANT"),
          exporting?Instant.EPOCH:Instant.parse(env("OUF_ONB_ROW_MODEL_PERMITS_NOT_BEFORE")));
      if(Boolean.parseBoolean(System.getenv("OUF_ONB_OPEN_DATA_ENABLED")))
        command.internet=new OpenDataRecovery(command.db,command.tenant);
      if(exporting) {
        var file=Path.of(args[1]);
        var snapshot=tx.execute(status->command.snapshot());
        var temp=Files.createTempFile(file.toAbsolutePath().getParent(),"visibility-",".tmp",
            java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        try {
          Files.writeString(temp,canonical(snapshot));
          Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
      } else {
        require(args[0].equals("importa"),INVALID);
        var input=args[1].equals("--senza-elenco")?null:JSON.readTree(Files.readString(Path.of(args[1])));
        require(input!=null || args[1].equals("--senza-elenco"),INVALID);
        tx.executeWithoutResult(status->command.restore(input));
      }
    } catch(Exception failure) {
      // No driver messages, payloads, database addresses or credentials on stderr.
      throw new IllegalStateException("VISIBILITY_RECOVERY_FAILED");
    }
  }

  ObjectNode snapshot() {
    var snapshot=JSON.createObjectNode().put("contract","ouf.visibility.recovery.v1").put("tenant",tenant);
    var items=snapshot.putArray("publications");
    db.sql("select p.source_id,b.bundle_ref,j.journal "+PUBLICATION+"""
        left join ouf_onboarding.csv_visibility j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
        where p.tenant_id=:t
        """+ACTIVE+" order by p.source_id").param("t",tenant).query((r,i)->{
          var item=JSON.createObjectNode().put("sourceId",r.getString(1)).put("bundleRef",r.getString(2));
          ObjectNode journal=r.getString(3)==null?JSON.createObjectNode():parseFile(r.getString(3));
          item.set("state",journal.path("state").isMissingNode()?JSON.nullNode():journal.get("state"));
          var pending=item.putObject("pending");
          for(String section:List.of("sending","pending")) if(journal.has(section)) pending.setAll((ObjectNode)journal.get(section));
          if(journal.has("ceiling")) item.set("ceiling",journal.get("ceiling"));
          if(internet!=null) item.set("openData",internet.snapshot(r.getString(1)));
          return item;
        }).list().forEach(items::add);
    var withdrawals=snapshot.putArray("withdrawals");
    db.sql("""
        select e.*,k.actor,k.actor_name,k.reason,k.card_hash from ouf_onboarding.row_control_event e
        left join ouf_onboarding.csv_withdrawal_check k using(event_id)
        where e.tenant_id=:t and e.operation='WITHDRAW' and exists(
          select from ouf_onboarding.csv_practice p where p.source_id=e.source_id and p.tenant_id=e.tenant_id)
        order by e.source_id,e.sequence
        """).param("t",tenant).query((r,i)->{
          var item=JSON.createObjectNode().put("actor",r.getString("actor"))
              .put("name",r.getString("actor_name")).put("reason",r.getString("reason"))
              .put("cardHash",r.getString("card_hash"))
              .put("at",r.getTimestamp("effective_at").toInstant().toString());
          item.set("message",RowDelivery.control(r));
          return item;
        }).list().forEach(withdrawals::add);
    return snapshot.put("checksum",hash(snapshot));
  }

  void restore(JsonNode input) {
    require(epoch.isAfter(Instant.EPOCH) && !epoch.isAfter(Instant.now()),INVALID);
    if(input!=null) {
      require(input.isObject() && "ouf.visibility.recovery.v1".equals(input.path("contract").asText())
          && tenant.equals(input.path("tenant").asText()) && input.path("publications").isArray()
          && input.path("withdrawals").isArray(),INVALID);
      ObjectNode copy=input.deepCopy();
      var checksum=copy.remove("checksum");
      require(hash(copy).equals(checksum.asText()),INVALID);
    }
    String digest=input==null?EMPTY:hash(input);
    if(db.sql("""
        insert into ouf_onboarding.csv_visibility_import(tenant_id,epoch,digest) values(:t,:epoch,:h) on conflict do nothing
        """).param("t",tenant).param("epoch",Timestamp.from(epoch)).param("h",digest).update()==0) {
      require(digest.equals(db.sql("select digest from ouf_onboarding.csv_visibility_import where tenant_id=:t and epoch=:epoch")
          .param("t",tenant).param("epoch",Timestamp.from(epoch)).query(String.class).single()),INVALID);
      return;
    }
    var exported=new HashMap<String,JsonNode>();
    if(input!=null) {
      var disabled=new TreeSet<String>();
      for(var entry:input.required("withdrawals")) importWithdrawal(entry,disabled);
      // The trigger sees all original outbox rows, including those for preceding versions.
      for(String source:disabled) db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s and status<>'DISABLED'")
          .param("s",source).update();
      for(var item:input.required("publications")) exported.put(item.required("bundleRef").asText(),item);
    }
    var active=db.sql("select p.source_id,b.bundle_ref "+PUBLICATION+" where p.tenant_id=:t "+ACTIVE+" for update of s")
        .param("t",tenant).query((r,i)->Map.entry(r.getString(1),r.getString(2))).list();
    for(var entry:active) {
      String source=entry.getKey(),ref=entry.getValue();
      var item=exported.remove(ref);
      if(internet!=null) internet.restore(source,item,epoch);
      store.ensure(tenant,source);
      var m=store.read(tenant,source,true).orElseThrow();
      // A stale opening must not leave the restored queue. Fold every unresolved restriction back in.
      if(m.log.has("sending")) m.log.withObject("/pending").setAll((ObjectNode)m.log.remove("sending"));
      m.log.remove(List.of("flight","card","review","ceiling","restoreLimit","awaitClosing"));
      m.log.put("hidden",true);
      if(item==null || item.required("state").isNull()) m.log.put("confirm",epoch.toString());
      else {
        require(source.equals(item.required("sourceId").asText()),INVALID);
        var saved=item.required("state");
        if(!saved.isNull()) {
          state(saved);
          require(ref.equals(saved.get("bundleRef").asText()),INVALID);
          var limit=saved.required("open");
          if(item.has("ceiling")) limit=intersect(limit,item.get("ceiling"));
          if(m.current()!=null) {
            var removed=minus(m.current().get("open"),limit);
            if(!empty(removed)) m.close(iris(removed.get("columns")),iris(removed.get("links")),UUID.randomUUID(),epoch);
          }
          m.log.set("restoreLimit",limit);
        }
        item.required("pending").fields().forEachRemaining(e->{
          var pending=e.getValue();
          m.close(iris(pending.required("columns")),iris(pending.required("links")),UUID.fromString(e.getKey()),
              Instant.parse(pending.required("at").asText()));
        });
      }
      store.save(m);
      db.sql("""
          update ouf_onboarding.csv_visibility set fence=null,checked_at=null,epoch=null,
            attempts=0,first_at=null,waiting=null,due_at=clock_timestamp()
          where tenant_id=:t and source_id=:s
          """).param("t",tenant).param("s",source).update();
    }
    if(!exported.isEmpty()) System.err.println("VISIBILITY_MISSING_PUBLICATIONS "+exported.size());
  }

  private void importWithdrawal(JsonNode item,Set<String> disabled) {
    var body=item.required("message");
    require(body.size()==7 && tenant.equals(body.required("tenant").asText()),INVALID);
    var id=uuid(body.required("eventId"));
    var source=body.required("sourceId").asText();
    var ref=body.required("bundleRef").asText();
    var version=uuid(body.required("version"));
    if(!db.sql("""
        select exists(select from ouf_onboarding.row_mapping_bundle b
          join ouf_onboarding.published_configuration c using(publication_id)
          join ouf_onboarding.csv_practice p on p.practice_id=c.onboarding_version_id
          where b.tenant_id=:t and b.source_id=:s and b.bundle_ref=:ref and p.practice_id=:v)
        """).param("t",tenant).param("s",source).param("ref",ref).param("v",version).query(Boolean.class).single()) {
      System.err.println("VISIBILITY_MISSING_WITHDRAWAL "+id);
      return;
    }
    db.sql("""
        insert into ouf_onboarding.row_mapping_withdrawal_outbox(event_id,tenant_id,source_id,scope,sequence,version,effective_at)
        values(:id,:t,:s,:ref,:n,:v,:at) on conflict(scope) do nothing
        """).param("id",id).param("t",tenant).param("s",source).param("ref",ref)
        .param("n",body.required("sequence").asLong()).param("v",version)
        .param("at",Timestamp.from(Instant.parse(body.required("effectiveAt").asText()))).update();
    var frozen=db.sql("select * from ouf_onboarding.row_control_event where event_id=:id and operation='WITHDRAW'")
        .param("id",id).query((r,i)->RowDelivery.control(r)).single();
    require(canonical(body).equals(canonical(frozen)),INVALID);
    db.sql("""
        insert into ouf_onboarding.csv_withdrawal_check(event_id,actor,actor_name,reason,card_hash) values(:id,:a,:name,:r,:card)
        on conflict(event_id) do update set epoch=null,udp_withdrawn=false,fence=null,actor=excluded.actor,
          actor_name=excluded.actor_name,reason=excluded.reason,card_hash=excluded.card_hash,
          attempts=0,first_at=null,waiting=null,due_at=clock_timestamp()
        """).param("id",id).param("a",item.required("actor").textValue(),java.sql.Types.VARCHAR)
        .param("name",item.required("name").textValue(),java.sql.Types.VARCHAR)
        .param("r",item.required("reason").textValue(),java.sql.Types.VARCHAR)
        .param("card",item.path("cardHash").textValue(),java.sql.Types.VARCHAR).update();
    db.sql("""
        update ouf_onboarding.row_control_delivery set state='READY',fence=null,receipt_ref=null,ack_at=null,
          duplicate=null,reason=null,due_at=clock_timestamp() where event_id=:id
        """).param("id",id).update();
    disabled.add(source);
  }
}
