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
            where o.option_id=:id and w.fence=:f and w.due>clock_timestamp()
              and w.began+w.max_seconds*interval '1 second'>clock_timestamp() for update of w)
          """).param("doc",canonical(doc)).param("key",key==null?null:id(key)).param("hash",key==null?null:hash(doc.get("intent")))
          .param("id",option).param("f",work.fence()).param("v",version).update()==1,CONFLICT);
      version++;
    }
  }

  private Plan load(UUID option) {
    return db.sql("select document,version from ouf_onboarding.csv_reference_preparation where option_id=? and not completed")
        .param(option).query((r,i)->new Plan(option,parseFile(r.getString(1)),r.getLong(2))).optional().orElse(null);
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
      RowCsvTermCommands.step(plan.doc,remote,doc->plan.save(work));
      plan.save(work);
      require(!plan.doc.path("pendingDuplicate").asBoolean() && !plan.doc.has("publishedDuplicates"),CONFLICT);
    }
    require(RowCsvTermPlan.state(plan.doc)==READY && !plan.doc.has("intent"),CONFLICT);
    return response(selector,"READY",plan.doc);
  }

  ObjectNode prepared(CsvHuman.Reviewer human,Card card,JsonNode selector,JsonNode option) {
    authorize(human,card,true);
    var p=load(id(selector.get("optionId").asText()));
    require(p!=null && Set.of(READY,PUBLISHING,REFRESHING).contains(RowCsvTermPlan.state(p.doc)),CHANGED);
    var create=RowCsvTermPlan.reference(option.get("candidate"),namespace,owner,authority).at("/items/0/create");
    require(create.equals(p.doc.at("/items/0/create")),CHANGED);
    return p.doc;
  }

  /** Freeze command and examined binding before the first HUMAN mutation. A restart reads the batch first. */
  void publish(CsvHuman.Reviewer human,Card card,ObjectNode selector,ObjectNode command,ObjectNode binding,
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
      p.save(work);
    }
    require(command.equals(p.doc.get("intent")) && canonical(binding).equals(canonical(p.doc.required("examined"))),CONFLICT);
    if(RowCsvTermPlan.state(p.doc)==PUBLISHING) {
      RowCsvTermCommands.step(p.doc,remote,doc->{authorize(human,card,true); p.save(work);});
      p.save(work);
    }
    require(RowCsvTermPlan.state(p.doc)==REFRESHING && p.doc.has("decisionProof"),CHANGED);
    authorize(human,card,true);
  }

  void complete(JsonNode selector,JsonNode command) {
    require(db.sql("""
        update ouf_onboarding.csv_reference_preparation set completed=true,version=version+1
        where option_id=? and intent_hash=? and not completed
        """).param(id(selector.get("optionId").asText())).param(hash(command)).update()==1,CONFLICT);
  }
}
