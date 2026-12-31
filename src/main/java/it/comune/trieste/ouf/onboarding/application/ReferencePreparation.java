package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingV1.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.fields;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.id;
import it.comune.trieste.ouf.onboarding.application.ReferenceReview.Card;
import org.springframework.jdbc.core.simple.JdbcClient;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.State.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** A single relationship in the existing Semantic proposal and batch protocol. */
@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.authorization.ths.enabled",
    "ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class ReferencePreparation {
  private final JdbcClient db;
  private final RowCsvPractice csv;
  private final String namespace,owner,authority;

  ReferencePreparation(JdbcClient db,RowCsvPractice csv,
      @Value("${ouf.onboarding.csv-terms.namespace:}") String namespace,
      @Value("${ouf.onboarding.csv-terms.owner-ref:}") String owner,
      @Value("${ouf.onboarding.csv-terms.authority-ref:}") String authority) {
    this.db=db;
    this.csv=csv;
    this.namespace=namespace;
    this.owner=owner;
    this.authority=authority;
  }

  private void authorize(CsvHuman.Reviewer human,Card card,boolean publish) {
    human.active();
    var current=csv.referenceCard(human.actor(),card.id(),false);
    if(publish) csv.referenceAuthority(human.actor(),card.source());
    require(card.version()==current.version() && card.config().equals(current.config()),CHANGED);
    for(var capability:publish?List.of("review","approve","publish"):
        List.of("propose","review.prepare","proposal.read","approval.request","review")) {
      String op=Set.of("review","proposal.read").contains(capability)?"READ":"COMMAND";
      if(!csv.termPermission(human.actor(),capability,op)) throw new SecurityException();
    }
  }

  private final class Plan {
    final UUID option;
    final ObjectNode doc;
    long version;
    Plan(UUID option,ObjectNode doc,long version) {
      this.option=option;
      this.doc=doc;
      this.version=version;
    }
    void save(ReferenceWork work) {
      work.check();
      var key=doc.at("/intent/commandKey").textValue();
      require(db.sql("""
          update ouf_onboarding.csv_reference_preparation set document=:doc,version=version+1,
            intent_key=:key,intent_hash=:hash
          where option_id=:id and version=:v and not completed and exists(
            select from ouf_onboarding.csv_reference_work w join ouf_onboarding.csv_reference_option o using(practice_id)
            where o.option_id=:id and w.fence=:f and w.due>clock_timestamp() for update of w)
          """).param("doc",canonical(doc)).param("key",key==null?null:id(key)).param("hash",key==null?null:hash(doc.get("intent")))
          .param("id",option).param("f",work.fence()).param("v",version).update()==1,CONFLICT);
      version++;
    }
  }

  private Plan load(UUID option) {
    return db.sql("select document,version from ouf_onboarding.csv_reference_preparation where option_id=? and not completed")
        .param(option).query((r,i)->new Plan(option,parseFile(r.getString(1)),r.getLong(2))).optional().orElse(null);
  }

  boolean pending(Card card,JsonNode selector) {
    return db.sql("""
        select exists(select from ouf_onboarding.csv_reference_preparation p
          where p.tenant_id=? and p.option_id::text=? and p.command_hash=? and not p.completed and p.intent_key is null)
        """).param(card.tenant()).param(selector.path("optionId").asText()).param(hash(selector)).query(Boolean.class).single();
  }

  String status(UUID option) {
    var p=load(option);
    if(p==null) return "PROPOSED";
    return switch(RowCsvTermPlan.state(p.doc)) {
      case PREPARING -> "PREPARING_DEFINITION";
      case READY -> "WAITING_APPROVAL";
      default -> "NEEDS_REVIEW";
    };
  }

  static ObjectNode response(JsonNode selector,String state,JsonNode plan) {
    var reply=JSON.createObjectNode().put("contract","ReferencePreparationV1").put("state",state)
        .put("ruleId",selector.path("ruleId").asText()).put("optionId",selector.path("optionId").asText())
        .putNull("reviewBatchId").putNull("reviewHash").putNull("expiresAt");
    if(plan!=null && "READY".equals(state)) {
      reply.set("reviewBatchId",plan.required("batch"));
      reply.set("reviewHash",plan.required("hash"));
      reply.set("expiresAt",plan.required("expiresAt"));
    }
    return reply;
  }

  ObjectNode prepare(CsvHuman.Reviewer human,Card card,ObjectNode selector,ObjectNode option,
                     RowCsvTermCommands.Gateway remote,ReferenceWork work) {
    authorize(human,card,false);
    require(option.at("/candidate/draft").isObject(),ReferenceOptions.INVALID);
    var uuid=id(selector.get("optionId").asText());
    require(!db.sql("""
        select exists(select from ouf_onboarding.csv_reference_preparation
          where tenant_id=? and command_key=? and command_hash<>?)
        """).param(card.tenant()).param(id(selector.get("commandKey").asText())).param(hash(selector))
        .query(Boolean.class).single(),"IDEMPOTENCY_CONFLICT");
    var p=load(uuid);
    var initial=RowCsvTermPlan.reference(option.get("candidate"),namespace,owner,authority);
    if(p==null) {
      db.sql("""
          insert into ouf_onboarding.csv_reference_preparation(option_id,tenant_id,semantic_id,command_key,command_hash,document)
          values(?,?,?,?,?,?) on conflict do nothing
          """).param(uuid).param(card.tenant()).param(initial.at("/items/0/create/semanticId").asText())
          .param(id(selector.get("commandKey").asText())).param(hash(selector)).param(canonical(initial)).update();
      // A prepared relationship is common to the tenant. Transfer only an idle,
      // identical proposal, after checking the live batch with this HUMAN.
      var existing=db.sql("""
          select option_id,document,version from ouf_onboarding.csv_reference_preparation
          where tenant_id=? and semantic_id=? and not completed
          """).param(card.tenant()).param(initial.at("/items/0/create/semanticId").asText())
          .query((r,i)->new Plan(r.getObject(1,UUID.class),parseFile(r.getString(2)),r.getLong(3))).optional().orElseThrow(
              ()->new IllegalArgumentException(CONFLICT));
      if(!uuid.equals(existing.option)) {
        require(!existing.doc.has("intent") && initial.at("/items/0/create").equals(existing.doc.at("/items/0/create")),CONFLICT);
        if(RowCsvTermPlan.state(existing.doc)==READY && Instant.now().isBefore(Instant.parse(existing.doc.path("expiresAt").asText())))
          RowCsvTermCommands.card(existing.doc,remote.card(existing.doc.required("batch").asText()),false,Instant.now());
        work.check();
        require(db.sql("""
            update ouf_onboarding.csv_reference_preparation p set option_id=:newId,version=version+1
            where option_id=:oldId and version=:v and not completed and intent_key is null
              and exists(select from ouf_onboarding.csv_reference_work where fence=:f and due>clock_timestamp() for update)
              and not exists(select from ouf_onboarding.csv_reference_option o join ouf_onboarding.csv_reference_work w using(practice_id)
                where o.option_id=:oldId and w.fence<>:f and w.due>clock_timestamp())
            """).param("newId",uuid).param("oldId",existing.option).param("v",existing.version).param("f",work.fence())
            .update()==1,CONFLICT);
      }
      p=load(uuid);
    }
    require(p!=null && initial.at("/items/0/create").equals(p.doc.at("/items/0/create")),CONFLICT);
    var plan=p;
    work.dependency="SEMANTIC";
    if(RowCsvTermPlan.state(plan.doc)==READY && !Instant.now().isBefore(Instant.parse(plan.doc.path("expiresAt").asText())))
      RowCsvTermCommands.renew(plan.doc);
    for(int n=0;n<6 && RowCsvTermPlan.state(plan.doc)==PREPARING;n++) {
      require(!plan.doc.path("pendingDuplicate").asBoolean() && !plan.doc.has("publishedDuplicates"),CONFLICT);
      authorize(human,card,false);
      work.check();
      // A replay of the failed HTTP request cannot confirm a missing receipt.
      // Only a new explicit prepare may confirm. The Semantic key never changes.
      if(plan.doc.has("retryRequestedBy")) {
        if(selector.get("commandKey").equals(plan.doc.get("retryRequestedBy")))
          throw new RowCsvTermCommands.Refusal("CONFIRM_RETRY",null);
        plan.doc.remove("retryRequestedBy");
        plan.doc.put("confirmedRetry",true);
      }
      try { RowCsvTermCommands.step(plan.doc,remote,doc->plan.save(work)); }
      catch(RowCsvTermCommands.Refusal failure) {
        if("CONFIRM_RETRY".equals(failure.reason)) {
          plan.doc.set("retryRequestedBy",selector.get("commandKey"));
          plan.save(work);
        }
        throw failure;
      }
      plan.save(work);
      require(!plan.doc.path("pendingDuplicate").asBoolean() && !plan.doc.has("publishedDuplicates"),CONFLICT);
    }
    require(RowCsvTermPlan.state(plan.doc)==READY && !plan.doc.has("intent"),CONFLICT);
    return response(selector,"READY",plan.doc);
  }

  ObjectNode prepared(CsvHuman.Reviewer human,Card card,JsonNode selector,JsonNode option) {
    authorize(human,card,false);
    var p=load(id(selector.get("optionId").asText()));
    require(p!=null && Set.of(READY,PUBLISHING,REFRESHING).contains(RowCsvTermPlan.state(p.doc)),CHANGED);
    var create=RowCsvTermPlan.reference(option.get("candidate"),namespace,owner,authority).at("/items/0/create");
    require(create.equals(p.doc.at("/items/0/create")),CHANGED);
    return p.doc;
  }

  // A submitted decision has its own lifecycle, independent of preview TTL.
  // Never send a new decision from this path.
  ObjectNode submitted(Card card,ObjectNode command,String owner) {
    return db.sql("""
        select p.document,p.intent_hash from ouf_onboarding.csv_reference_preparation p
        join ouf_onboarding.csv_reference_option o using(option_id)
        where p.tenant_id=? and p.intent_key=? and o.practice_id=? and o.owner_hash=? and not p.completed
        """).param(card.tenant()).param(id(command.get("commandKey").asText())).param(card.id()).param(owner)
        .query((r,i)->{
          require(hash(command).equals(r.getString(2)),"IDEMPOTENCY_CONFLICT");
          return parseFile(r.getString(1));
        }).optional().filter(doc->doc.has("sent")).orElse(null);
  }

  /** Freeze command and examined binding before the first HUMAN mutation. A restart reads the batch first. */
  void publish(CsvHuman.Reviewer human,Card card,ObjectNode selector,ObjectNode command,ObjectNode binding,JsonNode preview,
               RowCsvTermCommands.Gateway remote,ReferenceWork work) {
    authorize(human,card,true);
    work.dependency="SEMANTIC";
    var p=load(id(selector.get("optionId").asText()));
    require(p!=null,CHANGED);
    require(!db.sql("""
        select exists(select from ouf_onboarding.csv_reference_preparation
          where tenant_id=? and intent_key=? and intent_hash<>?)
        """).param(card.tenant()).param(id(command.get("commandKey").asText())).param(hash(command))
        .query(Boolean.class).single(),"IDEMPOTENCY_CONFLICT");
    if(RowCsvTermPlan.state(p.doc)==READY) {
      RowCsvTermCommands.decide(p.doc,JSON.createObjectNode().put("decision","APPROVED").put("refresh",true)
          .put("expectedContentHash",p.doc.required("hash").asText()));
      p.doc.set("intent",command);
      p.doc.set("examined",binding);
      p.doc.set("preview",preview);
      p.save(work);
    }
    require(command.equals(p.doc.get("intent")) && canonical(binding).equals(canonical(p.doc.required("examined"))),CONFLICT);
    if(RowCsvTermPlan.state(p.doc)==PUBLISHING) {
      RowCsvTermCommands.step(p.doc,remote,doc->{authorize(human,card,true); p.save(work);});
      if(RowCsvTermPlan.state(p.doc)==READY || RowCsvTermPlan.state(p.doc)==PREPARING)
        p.doc.remove(List.of("intent","examined","preview"));
      p.save(work);
    }
    require(RowCsvTermPlan.state(p.doc)==REFRESHING && p.doc.has("decisionProof"),CHANGED);
    authorize(human,card,true);
  }

  void changed(JsonNode selector,JsonNode command,ReferenceWork work) {
    // The relationship was published. Never attach the old consent to a different projection.
    db.sql("""
        update ouf_onboarding.csv_reference_preparation set completed=true,version=version+1,
          document=jsonb_set(document::jsonb,'{bindingState}',to_jsonb('NEEDS_REVIEW'::text))::text
        where option_id=? and intent_hash=? and not completed and document::jsonb->'decisionProof' is not null
          and exists(select from ouf_onboarding.csv_reference_work where fence=? and due>clock_timestamp() for update)
        """).param(id(selector.get("optionId").asText())).param(hash(command)).param(work.fence()).update();
  }

  void complete(JsonNode selector,JsonNode command) {
    require(db.sql("""
        update ouf_onboarding.csv_reference_preparation set completed=true,version=version+1
        where option_id=? and intent_hash=? and not completed
        """).param(id(selector.get("optionId").asText())).param(hash(command)).update()==1,CONFLICT);
  }
}
