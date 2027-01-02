package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name="ouf.onboarding.row-model.csv-version-enabled",havingValue="true")
public final class CsvDestinationSelection {
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowModelArchive archive;
  private final CsvVersionDestinations lists;
  @Value(ReviewCardLifetime.PROPERTY) private Duration lifetime=Duration.ofHours(8);

  CsvDestinationSelection(JdbcClient db,TransactionTemplate tx,RowModelArchive archive,CsvVersionDestinations lists) {
    this.db=db;
    this.tx=tx;
    this.archive=archive;
    this.lists=lists;
  }

  private JdbcClient.StatementSpec owned(PrincipalContext actor,String statement) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || !actor.scopes().contains(ManagedOnboardingReviewService.READ))
      throw new SecurityException();
    return db.sql(statement).param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId());
  }

  private record Selection(UUID ref,UUID mandate,String plan,Instant expiry,long version,UUID choice,String digest,
                           ObjectNode destination,boolean superseded) {
    ObjectNode reply(String state) {
      var out=JSON.createObjectNode().put("selectionRef",ref.toString()).put("state",state).put("expiresAt",expiry.toString());
      out.set("destination","SELECTED".equals(state)?destination:null);
      return out;
    }
  }

  private static final String OWN="tenant_id=:t and issuer=:i and subject_id=:u";
  private Selection read(PrincipalContext actor,UUID ref) {
    return owned(actor,"""
        select s.*,exists(select from ouf_onboarding.csv_destination_selection n
          where (n.tenant_id,n.issuer,n.subject_id,n.plan_id)=(s.tenant_id,s.issuer,s.subject_id,s.plan_id)
            and n.selection_revision>s.selection_revision) superseded
        from ouf_onboarding.csv_destination_selection s where selection_ref=:ref and
        """+OWN+" for update of s").param("ref",ref).query((r,i)->new Selection(ref,r.getObject("mandate_ref",UUID.class),
        r.getString("plan_id"),r.getTimestamp("expires_at").toInstant(),r.getLong("version"),r.getObject("choice_key",UUID.class),
        r.getString("choice_hash"),r.getString("destination")==null?null:parseFile(r.getString("destination")),
        r.getBoolean("superseded"))).optional().orElseThrow(SecurityException::new);
  }

  private String state(PrincipalContext actor,Selection s) {
    if(!Instant.now().isBefore(s.expiry)) return "EXPIRED";
    if(s.superseded || archive.selectionMandate(actor,s.plan).filter(m->m.ref().equals(s.mandate)).isEmpty()) return "STALE";
    if(s.destination==null) return "PENDING";
    return current(actor,s.destination)?"SELECTED":"STALE";
  }

  private boolean current(PrincipalContext actor,ObjectNode destination) {
    if("NEW".equals(destination.path("mode").asText())) return true;
    String source=destination.required("sourceId").textValue();
    if(!lists.allowed(actor,source)) throw new SecurityException();
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for share")
        .param("s",source).query(String.class).optional().orElseThrow(SecurityException::new);
    var owner=new CsvVersions.Owner(actor.tenantId(),actor.issuer(),actor.subjectId());
    return lists.latest(owner,source).isPresent() && lists.base(owner,destination).isPresent();
  }

  private void lockPlan(PrincipalContext actor,String plan) {
    var scope=hash(JSON.valueToTree(List.of(actor.tenantId(),actor.issuer(),actor.subjectId(),plan)));
    db.sql("select pg_advisory_xact_lock(hashtextextended(:plan,136))").param("plan",scope).query((r,i)->true).single();
  }

  private UUID create(PrincipalContext actor,ObjectNode b) {
    String plan=b.get("analysisId").textValue();
    long rev=b.get("selectionRevision").longValue();
    UUID key=CsvHuman.id(b.get("commandKey").textValue());
    // The same plan cannot publish a choice while a later revision supersedes it.
    lockPlan(actor,plan);
    var prior=owned(actor,"select selection_ref,plan_id,selection_revision from ouf_onboarding.csv_destination_selection where "+OWN+
        " and command_key=:key").param("key",key).query((r,i)->{
          require(plan.equals(r.getString(2)) && rev==r.getLong(3),"IDEMPOTENCY_CONFLICT");
          return r.getObject(1,UUID.class);
        }).optional();
    if(prior.isPresent()) return prior.get();
    var mandate=archive.selectionMandate(actor,plan).orElseThrow(SecurityException::new);
    var ref=UUID.randomUUID();
    owned(actor,"""
        insert into ouf_onboarding.csv_destination_selection
          (selection_ref,mandate_ref,plan_id,selection_revision,tenant_id,issuer,subject_id,command_key,expires_at)
        values(:ref,:m,:plan,:r,:t,:i,:u,:key,least(clock_timestamp()+:life*interval '1 second',:expiry))
        on conflict do nothing
        """).param("ref",ref).param("m",mandate.ref()).param("plan",plan).param("r",rev).param("key",key)
        .param("life",ReviewCardLifetime.checked(lifetime).toSeconds())
        .param("expiry",java.sql.Timestamp.from(mandate.expiry())).update();
    return owned(actor,"select selection_ref from ouf_onboarding.csv_destination_selection where "+OWN+
        " and plan_id=:plan and selection_revision=:r and command_key=:key")
        .param("plan",plan).param("r",rev).param("key",key).query(UUID.class).optional()
        .orElseThrow(()->new IllegalArgumentException("IDEMPOTENCY_CONFLICT"));
  }

  public ObjectNode selection(PrincipalContext actor,byte[] raw) {
    if(actor.servicePrincipalId()==null) throw new SecurityException();
    var b=CsvHuman.selector("selection",raw);
    return tx.execute(status->{
      var s=read(actor,b.has("selectionRef")?CsvHuman.id(b.get("selectionRef").textValue()):create(actor,b));
      return s.reply(state(actor,s));
    });
  }

  private void pending(PrincipalContext actor,Selection s) {
    String state=state(actor,s);
    require(!"EXPIRED".equals(state),"CSV_EXPIRED");
    require("PENDING".equals(state),"THS_REVIEW_STALE_CARD");
  }

  /** Assign an opaque handle only when shown. An old handle never points at a newer publication. */
  private UUID option(UUID ref,CsvVersionDestinations.Entry entry) {
    var dest=entry.item().get("destination");
    return db.sql("""
        insert into ouf_onboarding.csv_destination_option as o(selection_ref,source_id,option_id,destination)
        values(:ref,:source,:id,:d)
        on conflict(selection_ref,source_id) do update set option_id=o.option_id
          where excluded.destination is not distinct from o.destination
        returning option_id
        """).param("ref",ref).param("source",entry.source()).param("id",UUID.randomUUID())
        .param("d",dest==null?null:canonical(dest),java.sql.Types.VARCHAR).query(UUID.class).optional()
        .orElseThrow(()->new IllegalArgumentException("CSV_BASE_CHANGED"));
  }

  public ObjectNode page(PrincipalContext actor,UUID ref,int offset,int limit) {
    require(offset>=0 && offset<=1000000 && limit>=1 && limit<=50,CsvHuman.BAD);
    return tx.execute(status->{
      var s=read(actor,ref);
      pending(actor,s);
      var out=JSON.createObjectNode().put("selectionRef",ref.toString()).put("version",s.version).putNull("nextOffset");
      var items=out.putArray("items");
      String after="";
      int index=0;
      scan: while(true) {
        var chunk=lists.entries(actor,after,100);
        for(var entry:chunk) {
          after=entry.source();
          if(!lists.allowed(actor,after) || index++<offset) continue;
          if(items.size()==limit) {
            out.put("nextOffset",offset+limit);
            break scan;
          }
          var row=entry.item();
          var name=row.get("name").asText();
          var item=items.addObject().put("optionId",option(ref,entry).toString())
              .put("name",name.substring(0,name.offsetByCodePoints(0,Math.min(512,name.codePointCount(0,name.length())))));
          for(String field:List.of("visibleSince","visibleRows","reasonCode")) item.set(field,row.get(field));
        }
        if(chunk.size()<100) break;
      }
      pending(actor,s);
      return out;
    });
  }

  public ObjectNode choose(PrincipalContext actor,UUID ref,byte[] raw) {
    var b=CsvHuman.selector("choose",raw);
    var key=CsvHuman.id(b.get("commandKey").textValue());
    return tx.execute(status->{
      var plan=owned(actor,"select plan_id from ouf_onboarding.csv_destination_selection where selection_ref=:ref and "+OWN)
          .param("ref",ref).query(String.class).optional().orElseThrow(SecurityException::new);
      lockPlan(actor,plan);
      var s=read(actor,ref);
      if(key.equals(s.choice)) {
        require(hash(b).equals(s.digest),"IDEMPOTENCY_CONFLICT");
        return s.reply(state(actor,s));
      }
      pending(actor,s);
      require(b.get("expectedVersion").longValue()==s.version,"THS_REVIEW_STALE_CARD");
      var destination=b.get("optionId").isNull()?JSON.createObjectNode().put("mode","NEW"):
          db.sql("select destination from ouf_onboarding.csv_destination_option where selection_ref=:ref and option_id=:id and destination is not null")
            .param("ref",ref).param("id",CsvHuman.id(b.get("optionId").textValue()))
            .query(String.class).optional().map(RowJson::parseFile).orElseThrow(()->new IllegalArgumentException("CSV_REF"));
      require(current(actor,destination),"CSV_BASE_CHANGED");
      require(db.sql("""
          update ouf_onboarding.csv_destination_selection set destination=:d,choice_key=:k,choice_hash=:h,version=version+1
          where selection_ref=:ref and version=:v and expires_at>clock_timestamp()
          """).param("ref",ref).param("v",s.version).param("d",canonical(destination)).param("k",key).param("h",hash(b))
          .update()==1,"THS_REVIEW_STALE_CARD");
      var saved=read(actor,ref);
      require("SELECTED".equals(state(actor,saved)),"THS_REVIEW_STALE_CARD");
      return saved.reply("SELECTED");
    });
  }
}
