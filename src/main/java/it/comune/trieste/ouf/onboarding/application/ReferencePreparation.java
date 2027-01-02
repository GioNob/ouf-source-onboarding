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

  // Semantic returns rejected relationships to DRAFT. Revalidate the very
  // same revision under a new command series and batch. The stable context
  // lets Semantic attach its supersedes evidence for CHANGES_REQUESTED.
  static void successor(ObjectNode initial,ObjectNode previous,RowCsvTermCommands.Gateway remote) {
    var outcome=previous.path("outcome");
    require(Set.of("REJECTED","CHANGES_REQUESTED").contains(outcome.path("decision").asText())
        && previous.at("/items/0/create").equals(initial.at("/items/0/create")),CHANGED);
    var item=initial.withObject("/items/0");
    for(String field:List.of("revisionId","artifactId","created"))
      item.set(field,previous.required("items").get(0).required(field));
    initial.set("reviewContextRef",previous.required("reviewContextRef"));
    initial.set("maxItems",previous.required("maxItems"));
    // The CREATE observation can still be REJECTED. The decided batch
    // provides the exact post-decision row version, scoped to this proposer.
    var page=RowCsvTermCommands.readPages(remote,initial.required("reviewContextRef").asText(),
        outcome.required("reviewBatchId").asText(),"DECIDED","csv1:"+initial.get("planId").asText()+":previous:",
        null,part->require(part.path("itemCount").asInt()==1 && part.path("items").size()==1
            && !part.hasNonNull("nextItemsOffset"),CHANGED));
    var row=page.requiredAt("/items/0");
    require(item.get("revisionId").equals(row.path("revisionId"))
        && outcome.get("decision").equals(row.path("itemState"))
        && outcome.get("decision").equals(row.at("/reviewFeedback/decision"))
        && Objects.equals(outcome.path("comment").textValue(),row.at("/reviewFeedback/comment").textValue())
        && row.path("rowVersion").isIntegralNumber() && row.path("rowVersion").canConvertToLong()
        && row.path("rowVersion").longValue()>previous.at("/items/0/rowVersion").longValue(),CHANGED);
    item.set("initialVersion",row.get("rowVersion"));
    initial.set("previousReview",outcome);
  }

  private void close(Plan p,JsonNode observed,ReferenceWork work) {
    var doc=p.doc;
    require(doc.required("hash").equals(observed.path("target_content_hash")),CHANGED);
    var check=doc.deepCopy();
    if(RowCsvTermPlan.state(check)==READY)
      RowCsvTermCommands.decide(check,JSON.createObjectNode().put("decision","APPROVED").put("refresh",true)
          .put("expectedContentHash",check.required("hash").asText()));
    // Validate the entire submitted manifest, including revision and position.
    // The boolean only denotes a match with *our* submitted approval.
    RowCsvTermCommands.card(check,observed,true,Instant.now());
    var item=observed.requiredAt("/items/0");
    var outcome=doc.putObject("outcome").put("cardDigest",hash(observed));
    outcome.set("reviewBatchId",doc.required("batch"));
    outcome.set("decision",item.required("decision"));
    if(item.hasNonNull("comment")) outcome.set("comment",item.get("comment"));
    if(RowCsvTermPlan.state(doc)!=CANCELLED) RowCsvTermPlan.move(doc,CANCELLED);
    work.check();
    require(db.sql("""
        update ouf_onboarding.csv_reference_preparation set completed=true,version=version+1,document=?
        where option_id=? and version=? and not completed
          and exists(select from ouf_onboarding.csv_reference_work where fence=? and due>clock_timestamp() for update)
        """).param(canonical(doc)).param(p.option).param(p.version).param(work.fence()).update()==1,CONFLICT);
    throw new IllegalArgumentException(CHANGED);
  }

  private void refresh(Plan p,RowCsvTermCommands.Gateway remote,ReferenceWork work) {
    if(RowCsvTermPlan.state(p.doc)!=READY && RowCsvTermPlan.state(p.doc)!=CANCELLED) return;
    work.dependency="SEMANTIC";
    work.check();
    var observed=remote.card(p.doc.required("batch").asText());
    require(p.doc.get("batch").equals(observed.path("challenge_id"))
        && "REVIEW_BATCH".equals(observed.path("kind").asText()),CHANGED);
    switch(observed.path("status").asText()) {
      case "DECIDED" -> close(p,observed,work);
      case "EXPIRED" -> RowCsvTermCommands.renew(p.doc);
      case "OPEN" -> {
        if(!Instant.now().isBefore(Instant.parse(observed.required("expires_at").asText())))
          RowCsvTermCommands.renew(p.doc);
        else RowCsvTermCommands.card(p.doc,observed,false,Instant.now());
      }
      default -> throw new IllegalArgumentException(CHANGED);
    }
  }

  static String description(JsonNode plan) {
    var review=plan.path("previousReview");
    if(review.isMissingNode()) return "Questa relazione potrà essere usata anche per altri elenchi dello stesso tipo.";
    String prefix="REJECTED".equals(review.path("decision").asText())?"Rifiuto. ":"Modifiche. ";
    var comment=java.text.Normalizer.normalize(review.path("comment").asText(""),java.text.Normalizer.Form.NFC)
        .replaceAll("[\\p{Cc}\\p{Cf}]"," ").strip();
    String text=(prefix+comment).strip();
    return text.codePointCount(0,text.length())<=512?text:text.substring(0,text.offsetByCodePoints(0,511))+"…";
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
          where tenant_id=? and command_key=? and (command_hash<>? or completed))
        """).param(card.tenant()).param(id(selector.get("commandKey").asText())).param(hash(selector))
        .query(Boolean.class).single(),"IDEMPOTENCY_CONFLICT");
    var p=load(uuid);
    var initial=RowCsvTermPlan.reference(option.get("candidate"),namespace,owner,authority);
    work.dependency="SEMANTIC";
    if(p==null) {
      var last=db.sql("""
          select document from ouf_onboarding.csv_reference_preparation
          where tenant_id=? and semantic_id=? and completed order by preparation_no desc limit 1
          """).param(card.tenant()).param(initial.at("/items/0/create/semanticId").asText())
          .query(String.class).optional().map(RowJson::parseFile);
      last.filter(doc->Set.of("CHANGES_REQUESTED","REJECTED").contains(doc.at("/outcome/decision").asText()))
          .ifPresent(doc->successor(initial,doc,remote));
      work.check();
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
        refresh(existing,remote,work);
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
    refresh(plan,remote,work);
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
    require(RowCsvTermPlan.state(plan.doc)==READY && !plan.doc.has("intent")
        && !plan.doc.required("batch").equals(plan.doc.at("/previousReview/reviewBatchId")),CONFLICT);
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

  // Only authenticated owners may see an opaque continuation. Even another
  // session with a different grant snapshot must not overwrite this preview.
  static Map<UUID,ObjectNode> interrupted(JdbcClient db,Card card,String owner) {
    var plans=new LinkedHashMap<UUID,ObjectNode>();
    db.sql("""
        select o.rule_id,p.document,o.choice,p.intent_hash from ouf_onboarding.csv_reference_preparation p
          join ouf_onboarding.csv_reference_option o using(option_id)
        where p.tenant_id=? and o.practice_id=? and o.owner_hash=? and p.intent_key is not null and not p.completed
        order by p.preparation_no
        """).param(card.tenant()).param(card.id()).param(owner).query((r,i)->{
          var plan=parseFile(r.getString(2));
          require(hash(plan.required("intent")).equals(r.getString(4)),CONFLICT);
          var option=parseFile(r.getString(3));
          option.set("recovery",plan.required("intent").required("commandKey"));
          plans.put(r.getObject(1,UUID.class),option);
          return true;
        }).list();
    return plans;
  }

  void available(Card card,UUID rule) {
    require(!db.sql("""
        select exists(select from ouf_onboarding.csv_reference_preparation p
          join ouf_onboarding.csv_reference_option o using(option_id)
          join ouf_onboarding.csv_practice c using(practice_id)
          where p.tenant_id=? and c.source_id=? and o.rule_id=? and p.intent_key is not null and not p.completed)
        """).param(card.tenant()).param(card.source()).param(rule).query(Boolean.class).single(),CONFLICT);
  }

  private ObjectNode frozen(Card card,UUID key,String owner) {
    return db.sql("""
        select p.document,p.intent_hash from ouf_onboarding.csv_reference_preparation p
        join ouf_onboarding.csv_reference_option o using(option_id)
        where p.tenant_id=? and p.intent_key=? and o.practice_id=? and o.owner_hash=? and not p.completed
        """).param(card.tenant()).param(key).param(card.id()).param(owner).query((r,i)->{
          var plan=parseFile(r.getString(1));
          require(hash(plan.required("intent")).equals(r.getString(2))
              && key.toString().equals(plan.at("/intent/commandKey").asText()),CONFLICT);
          return plan;
        }).optional().orElse(null);
  }

  ObjectNode recover(Card card,UUID key,String owner) {
    var plan=frozen(card,key,owner);
    require(plan!=null,CHANGED);
    return plan.required("intent").deepCopy();
  }

  ObjectNode submitted(Card card,ObjectNode command,String owner) {
    var plan=frozen(card,id(command.get("commandKey").asText()),owner);
    require(plan==null || command.equals(plan.get("intent")),"IDEMPOTENCY_CONFLICT");
    return plan;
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
    if(RowCsvTermPlan.state(p.doc)==CANCELLED) refresh(p,remote,work);
    if(RowCsvTermPlan.state(p.doc)==READY) {
      refresh(p,remote,work);
      require(RowCsvTermPlan.state(p.doc)==READY,CHANGED);
      RowCsvTermCommands.decide(p.doc,JSON.createObjectNode().put("decision","APPROVED").put("refresh",true)
          .put("expectedContentHash",p.doc.required("hash").asText()));
      p.doc.set("intent",command);
      p.doc.set("examined",binding);
      p.doc.set("preview",preview);
      p.save(work);
    }
    require(command.equals(p.doc.get("intent")) && canonical(binding).equals(canonical(p.doc.required("examined"))),CONFLICT);
    if(RowCsvTermPlan.state(p.doc)==PUBLISHING) {
      // Reconcile an old card, but never send its choice on a different revision.
      if(command.required("expectedVersion").longValue()!=card.version() || command.required("revision").intValue()!=card.revision())
        p.doc.put("stale",true);
      RowCsvTermCommands.step(p.doc,remote,doc->{authorize(human,card,true); p.save(work);});
      if(RowCsvTermPlan.state(p.doc)==CANCELLED) close(p,remote.card(p.doc.required("batch").asText()),work);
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
