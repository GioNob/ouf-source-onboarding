package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.id;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.fields;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingV1.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.authorization.ths.enabled",
    "ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
public class ReferenceReview {
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<CsvVersionAuthority> correspondences;
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowCsvPractice practices;
  private final RowControlGateway gateway;
  private final CsvHumanDelegation signer;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private ReferenceScheduler scheduler;
  private final org.springframework.beans.factory.ObjectProvider<CsvVersions> versions;

  ReferenceReview(JdbcClient db,TransactionTemplate tx,RowCsvPractice practices,RowControlGateway gateway,
                  CsvHumanDelegation signer,org.springframework.beans.factory.ObjectProvider<CsvVersions> versions) {
    this.db=db;
    this.tx=tx;
    this.practices=practices;
    this.gateway=gateway;
    this.signer=signer;
    this.versions=versions;
  }

  record Card(UUID id,String tenant,String source,int version,int revision,String config,Instant expiry,
              JsonNode model,JsonNode opening,Function<ObjectNode,ArrayNode> read) {
    void matches(JsonNode b) {
      require(tenant.equals(b.path("tenant").textValue()) && source.equals(b.path("sourceId").textValue())
          && id.toString().equals(b.path("practiceRef").textValue()),"REFERENCE_AUTHORITY");
      require(config.equals(b.path("configurationHash").textValue()) && revision==b.path("revision").intValue(),CHANGED);
      require(Instant.now().isBefore(expiry),"REFERENCE_PREVIEW_EXPIRED");
    }
  }

  static ArrayNode samples(JsonNode model,byte[] bytes,RowCsvChoices choices,String outcomeHash,ObjectNode binding) {
    var source=model.required("source");
    RowCsvChecked.requireOriginal(source,bytes);
    var outcome=RowCsv.freeze(model,bytes,choices).rows().outcome();
    require(hash(outcome).equals(outcomeHash),CHANGED);
    var rows=JSON.createArrayNode();
    int remaining=LIMIT-(int)size(binding);
    String separator=binding.at("/spec/separator").textValue();
    boolean regular=false;
    try(var parser=new CsvRecords(CsvFormatAdapter.decode(bytes),RowCsv.format(source.required("projection")))) {
      for(var row:parser) {
        int n=parser.count()-1;
        if(n>9999) break;
        if(outcome.path(n).asText("!").startsWith("!") || row.size()!=parser.getHeaderNames().size()) continue;
        var values=JSON.createArrayNode();
        for(var part:binding.at("/spec/components")) {
          var cell=row.get(part.get("ordinal").intValue());
          if(!RowCsv.delivered(cell).equals(cell)) { values.removeAll(); break; }
          values.add(cell);
        }
        if(values.isEmpty()) continue;
        // Keep room for a valid example even after a run of oversized cells.
        if(tokenCount(values.get(0).asText(),separator)>1024) {
          if(!regular && rows.size()==19) continue;
          values.removeAll().addNull();
        }
        var sample=JSON.createObjectNode().put("row",n);
        sample.set("values",values);
        int cost=sample.toString().getBytes(StandardCharsets.UTF_8).length+(rows.isEmpty()?0:1);
        if(cost>remaining) continue;
        remaining-=cost;
        if(!values.get(0).isNull()) regular=true;
        rows.add(sample);
        if(rows.size()==20) break;
      }
    } catch(java.io.IOException|java.io.UncheckedIOException invalid) { throw new IllegalArgumentException(COMPONENT); }
    return rows;
  }

  record Head(UUID decision,UUID practice,long version,String choice,ObjectNode binding,String compatibility,
              String model,String template,String state,boolean review,String actor) {}
  record Proposal(ObjectNode binding,Head prior,String template,String question) {
    UUID rule() { return id(binding.get("ruleId").textValue()); }
    boolean live() { return prior!=null && prior.choice.equals("CONFIRM"); }
  }

  private Head head(Card card,UUID rule) {
    return db.sql("""
        select d.*,q.state,
          coalesce(q.receipt::jsonb#>>'{state,status}'='NEEDS_REVIEW',false) or v.state='REVOKED'
          or exists(select from ouf_authorization.row_iam_revocation r
            where r.tenant_id=d.tenant_id and r.source_id=d.source_id and r.closes) blocked
        from ouf_onboarding.csv_reference_decision d
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=d.practice_id
        left join ouf_onboarding.csv_reference_delivery q using(decision_ref)
        where d.tenant_id=:t and d.source_id=:s and d.rule_id=:r and not d.refused order by d.sequence_no desc limit 1
        """).param("t",card.tenant).param("s",card.source).param("r",rule).query((r,i)->
        new Head(r.getObject("decision_ref",UUID.class),r.getObject("practice_id",UUID.class),r.getLong("version"),
            r.getString("choice"),parseFile(r.getString("binding")),r.getString("compatibility_hash"),
            r.getString("model_hash"),r.getString("template_hash"),r.getString("state"),r.getBoolean("needs_review") || r.getBoolean("blocked"),
            r.getString("actor"))).optional().orElse(null);
  }

  // Resolve by semantic property, never by guessed column name or a previous physical position.
  static ObjectNode resolve(Card card,UUID rule,JsonNode template,long version) {
    var b=JSON.createObjectNode().put("contract","ReferenceBindingV1").put("tenant",card.tenant)
        .put("sourceId",card.source).put("practiceRef",card.id.toString()).put("revision",card.revision)
        .put("configurationHash",card.config).put("ruleId",rule.toString()).put("expectedVersion",version);
    b.set("spec",template.deepCopy());
    var columns=ReferenceDiscovery.columns(card.model);
    for(var part:b.at("/spec/components")) {
      var column=columns.get(part.path("from").asText());
      require(column!=null && part.isObject(),COMPONENT);
      ((ObjectNode)part).put("ordinal",column.ordinal());
    }
    shape(b);
    return b;
  }

  static String columnHash(JsonNode model,JsonNode binding) {
    var leaves=RowModel.index(model.at("/plan/leaves"),"field");
    var proof=JSON.createArrayNode().add(model.at("/plan/roots/record"));
    for(var part:binding.at("/spec/components")) {
      var field=model.at("/source/projection/header").get(part.get("ordinal").intValue()).asText();
      var leaf=leaves.get(field);
      proof.addArray().add(leaf.get("target")).add(leaf.get("reader")).add(leaf.path("dataAccessLabel").asText())
          .add(leaf.path("dependsOn"));
    }
    return hash(proof);
  }

  static String modelHash(JsonNode model,JsonNode binding,JsonNode def) {
    var leaves=RowModel.index(model.at("/plan/leaves"),"field");
    var proof=JSON.createArrayNode().add(def.get("origin")).add(def.get("iri")).add(def.get("inverseIri"));
    for(var part:binding.at("/spec/components")) {
      var field=model.at("/source/projection/header").get(part.get("ordinal").intValue()).asText();
      var leaf=leaves.get(field);
      proof.addArray().add(leaf.at("/target/role")).add(leaf.get("reader")).add(leaf.get("dataAccessLabel"));
    }
    return hash(proof);
  }

  private boolean continuous(PrincipalContext actor,Card card,Proposal proposal,JsonNode def) {
    var prior=proposal.prior;
    var b=proposal.binding;
    if(prior.review || !prior.compatibility.equals(compatibility(b,def)) || !prior.model.equals(modelHash(card.model,b,def)))
      return false;
    var proof=parseFile(prior.actor);
    if(!actor.subjectId().equals(proof.path("subject").textValue()) || !actor.issuer().equals(proof.path("issuer").textValue())) return false;
    if(prior.practice.equals(card.id)) return card.config.equals(prior.binding.path("configurationHash").asText());
    return corresponds(actor,card,proposal);
  }

  private boolean corresponds(PrincipalContext actor,Card card,Proposal proposal) {
    var prior=proposal.prior;
    var b=proposal.binding;
    var owner=new CsvVersions.Owner(card.tenant,actor.issuer(),actor.subjectId());
    var visited=new HashSet<UUID>();
    var next=card;
    while(!next.id.equals(prior.practice)) {
      if(!visited.add(next.id) || !CsvVersions.replaces(next.opening)) return false;
      var destination=next.opening.required("destination");
      var historical=CsvVersionDestinations.referenceBase(db,owner,next.id,destination);
      // Only a draft at the tip can legitimately refer to a still active base.
      if(historical.isEmpty() && next!=card) return false;
      var base=historical.orElseGet(()->versions.getObject().base(owner,destination));
      var proof=base.continuity(destination);
      if(next.opening.has("continuity") && !next.opening.get("continuity").equals(proof)) return false;
      var previous=id(base.start().required("practiceRef").asText());
      var before=new Card(previous,card.tenant,card.source,0,base.start().required("revision").intValue(),
          card.config,card.expiry,base.model(),base.start(),null);
      var old=resolve(before,proposal.rule(),prior.binding.required("spec"),prior.version);
      var changes=correspondences.getObject().correspondences(new CsvComparisons.Key(next.id,next.revision),base,next.model);
      if(!sameColumns(before.model,next.model,old,b,changes)
          || !columnHash(before.model,old).equals(columnHash(next.model,b))) return false;
      next=before;
      b=old;
    }
    if(next.revision!=prior.binding.required("revision").intValue()) return false;
    adopt(card,proposal.rule(),prior.decision);
    return true;
  }

  static boolean sameColumns(JsonNode before,JsonNode after,JsonNode old,JsonNode binding,JsonNode changes) {
    if(old.at("/spec/components").size()!=binding.at("/spec/components").size()) return false;
    for(int i=0;i<binding.at("/spec/components").size();i++) {
      var left=before.at("/source/projection/header").get(old.at("/spec/components/"+i+"/ordinal").intValue());
      var right=after.at("/source/projection/header").get(binding.at("/spec/components/"+i+"/ordinal").intValue());
      boolean valid=left.equals(right);
      for(var rename:changes) if("RENAME".equals(rename.path("kind").asText()) && rename.hasNonNull("decisionRef")
          && left.equals(rename.get("from")) && right.equals(rename.get("to"))) valid=true;
      if(!valid) return false;
    }
    return true;
  }

  private void adopt(Card card,UUID rule,UUID decision) {
    db.sql("""
        insert into ouf_onboarding.csv_reference_adoption as a values(:p,:v,:r,:d)
        on conflict(practice_id,revision,rule_id) do update set decision_ref=excluded.decision_ref
          where (select sequence_no from ouf_onboarding.csv_reference_decision where decision_ref=a.decision_ref)
              < (select sequence_no from ouf_onboarding.csv_reference_decision where decision_ref=excluded.decision_ref)
        """).param("p",card.id).param("v",card.revision).param("r",rule).param("d",decision).update();
  }

  @org.springframework.beans.factory.annotation.Autowired
  ReferencePreparation preparation;

  private ReferenceDiscovery discovery(Card card,CsvHuman.Reviewer human,ReferenceWork work) {
    return new ReferenceDiscovery(db,gateway,signer,card,human,work);
  }

  private static void same(Card before,Card now) {
    require(before.version==now.version && before.revision==now.revision && before.config.equals(now.config),CHANGED);
  }

  private enum RemoteHead { ABSENT, CURRENT, REVIEW, BLOCKED }
  // ABSENT proves only that this event was not applied. For replacements,
  // verify that the previous UDP receipt still represents the effective head.
  private boolean previousCurrent(Card card,ObjectNode event,ReferenceWork work) {
    long expected=event.at("/binding/expectedVersion").longValue();
    if(expected==0) return true;
    var previous=db.sql("""
        select q.body from ouf_onboarding.csv_reference_decision d
        join ouf_onboarding.csv_reference_delivery q using(decision_ref)
        where d.tenant_id=? and d.source_id=? and d.rule_id=? and d.version=? and not d.refused
          and q.state='DELIVERED'
        """).param(card.tenant).param(card.source).param(id(event.at("/binding/ruleId").asText())).param(expected)
        .query(String.class).optional().map(RowJson::parseFile).orElse(null);
    if(previous==null) return false;
    var receipt=gateway.reference(card.tenant,card.source,RowControlGateway.REFERENCES,ReferenceDelivery.lookup(previous),true,
        ()->{work.check(); return true;},null);
    return ReferenceDelivery.accepted(previous,receipt,true)
        && !"SUPERSEDED".equals(receipt.at("/state/status").asText());
  }

  private record Delivery(ObjectNode event,String reason) {
    boolean correctable() {
      return switch(String.valueOf(reason)) {
        case "REFERENCE_PREVIEW_CHANGED","REFERENCE_DEFINITION_INVALID","REFERENCE_COMPONENT_INVALID",
             "REFERENCE_CHOICE_INVALID","REFERENCE_PROFILE_INVALID","REFERENCE_PRECISION_REQUIRED",
             "REFERENCE_UNSTABLE_IDENTITY","REFERENCE_ARGUMENTS","REFERENCE_VERSION_CONFLICT" -> true;
        default -> false;
      };
    }
  }

  private RemoteHead lookup(Card card,Head prior,ReferenceWork work) {
    var delivery=db.sql("""
        select body,reason from ouf_onboarding.csv_reference_delivery where decision_ref=? and state in ('DELIVERED','NEEDS_REVIEW')
        """).param(prior.decision).query((r,i)->new Delivery(parseFile(r.getString(1)),r.getString(2)))
        .optional().orElseThrow(()->new IllegalArgumentException(CONFLICT));
    var event=delivery.event;
    work.dependency="UDP";
    var result=gateway.reference(card.tenant,card.source,RowControlGateway.REFERENCES,ReferenceDelivery.lookup(event),true,
        ()->{work.check(); return true;},null);
    boolean applied=ReferenceDelivery.accepted(event,result,true);
    if(applied && "SUPERSEDED".equals(result.at("/state/status").asText())) return RemoteHead.BLOCKED;
    if("NEEDS_REVIEW".equals(prior.state)) {
      work.check();
      if(applied) {
        require(db.sql("""
            update ouf_onboarding.csv_reference_delivery set state='DELIVERED',receipt=?,incident_open=false
            where decision_ref=? and state='NEEDS_REVIEW' and fence is null
              and exists(select from ouf_onboarding.csv_reference_work where fence=? and due>clock_timestamp() for update)
            """).param(canonical(result)).param(prior.decision).param(work.fence()).update()==1,CONFLICT);
      } else {
        if(!delivery.correctable() || !previousCurrent(card,event,work)) return RemoteHead.BLOCKED;
        int changed=db.sql("""
            with released as (
              update ouf_onboarding.csv_reference_decision d set refused=true
              where d.decision_ref=? and not refused and exists(
                select from ouf_onboarding.csv_reference_delivery q where q.decision_ref=d.decision_ref
                  and q.state='NEEDS_REVIEW' and q.fence is null and q.reason=? for update)
                and exists(select from ouf_onboarding.csv_reference_work where fence=? and due>clock_timestamp() for update)
              returning d.decision_ref
            )
            update ouf_onboarding.csv_reference_delivery q set incident_open=false
              from released where q.decision_ref=released.decision_ref
            """).param(prior.decision).param(delivery.reason).param(work.fence()).update();
        if(changed==0) return RemoteHead.BLOCKED;
      }
    }
    if(!applied) return RemoteHead.ABSENT;
    return !Set.of("NEEDS_REVIEW","SUPERSEDED","REVOKED").contains(result.at("/state/status").asText())
        && !"REVIEW_RULE".equals(result.at("/state/code").asText())?RemoteHead.CURRENT:RemoteHead.REVIEW;
  }

  private static ObjectNode withdrawal(Card card,UUID rule,Head prior) {
    if(!prior.practice.equals(card.id) || !card.config.equals(prior.binding.path("configurationHash").asText()))
      return resolve(card,rule,prior.binding.required("spec"),prior.version);
    var binding=prior.binding.deepCopy().put("expectedVersion",prior.version);
    shape(binding);
    card.matches(binding);
    return binding;
  }

  // A bad event receipt is local to one rule. Keep the fence and let
  // dependency outages, loss of authority and lease expiry reach ReferenceWork.
  private RemoteHead observe(Card card,Head prior,ReferenceWork work) {
    try { return lookup(card,prior,work); }
    catch(IllegalArgumentException invalid) {
      if(!"REFERENCE_EVENT_CONFLICT".equals(invalid.getMessage())) throw invalid;
      work.check();
      return RemoteHead.BLOCKED;
    }
  }

  private Set<UUID> adopted(PrincipalContext actor,Card card,Map<UUID,List<ObjectNode>> groups,ReferenceWork work,Map<UUID,RemoteHead> observed) {
    var rejected=new HashSet<UUID>();
    var rules=db.sql("""
        select distinct d.rule_id from ouf_onboarding.csv_reference_decision d
        where d.tenant_id=:t and d.source_id=:s and not d.refused
          and d.actor::jsonb->>'subject'=:subject and d.actor::jsonb->>'issuer'=:issuer
        order by d.rule_id
        """).param("t",card.tenant).param("s",card.source).param("subject",actor.subjectId())
        .param("issuer",actor.issuer()).query(UUID.class).list();
    for(var rule:rules) {
      var prior=head(card,rule);
      if(prior!=null && "NEEDS_REVIEW".equals(prior.state)) {
        var remote=observe(card,prior,work);
        observed.put(prior.decision,remote);
        if(remote==RemoteHead.BLOCKED) continue;
        if(remote==RemoteHead.ABSENT) rejected.add(rule);
        prior=head(card,rule);
      }
      if(prior==null) { rejected.add(rule); continue; }
      if(!"CONFIRM".equals(prior.choice) || !"DELIVERED".equals(prior.state)) continue;
      var decision=prior;
      var current=observed.computeIfAbsent(prior.decision,k->observe(card,decision,work));
      if(current==RemoteHead.ABSENT || current==RemoteHead.BLOCKED) continue;
      // Withdrawal is an explicit action on this owner's installed rule.
      // It does not depend on B still advertising a key or on automatic reuse.
      var proof=parseFile(prior.actor);
      if(!actor.subjectId().equals(proof.path("subject").asText()) || !actor.issuer().equals(proof.path("issuer").asText())) continue;
      ObjectNode binding;
      try { binding=withdrawal(card,rule,prior); }
      catch(IllegalArgumentException incompatible) { continue; }
      // A V138 adoption may predate the discovery index. Preserve the existing
      // rule id without assigning it to a new automatic proposal by inference.
      db.sql("""
          insert into ouf_onboarding.csv_reference_rule(tenant_id,source_id,role,property,rule_id)
          values(?,?,?,?,?) on conflict(rule_id) do nothing
          """).param(card.tenant).param(card.source).param("adopted."+rule)
          .param(binding.at("/spec/components/0/from").asText()).param(rule).update();
      var option=JSON.createObjectNode().put("ruleId",rule.toString()).put("withdrawal",true).put("precise",false);
      option.set("binding",binding);
      var ordinals=option.putArray("ordinals");
      for(var component:binding.at("/spec/components")) ordinals.add(component.get("ordinal"));
      var candidate=option.putObject("candidate");
      candidate.set("direction",binding.at("/spec/direction"));
      candidate.putArray("profileIds").add(binding.at("/spec/profileId"));
      groups.computeIfAbsent(rule,k->new ArrayList<>()).add(option);
    }
    return rejected;
  }

  private String priorState(CsvHuman.Reviewer human,Card card,Head prior,ObjectNode option,ReferenceWork work,
                            Map<UUID,RemoteHead> observed) {
    if(prior==null) return "PROPOSED";
    if(prior.state!=null && !"DELIVERED".equals(prior.state)) return prior.state;
    if("REVOKE".equals(prior.choice)) return "REVOKED";
    var rule=id(option.path("ruleId").asText());
    if("NOT_A_REFERENCE".equals(prior.choice))
      return excluded(human.actor(),card,rule,prior)?"NOT_A_REFERENCE":"NEEDS_REVIEW";
    if(!prior.template.equals(option.at("/offer/keyId").asText()) || option.at("/candidate/draft").isObject())
      return "NEEDS_REVIEW";
    try {
      var def=option.get("definition");
      var b=ReferenceOptions.binding(card,option,prior.binding.get("spec"),def);
      if(observed.computeIfAbsent(prior.decision,k->lookup(card,prior,work))!=RemoteHead.CURRENT) return "NEEDS_REVIEW";
      return continuous(human.actor(),card,new Proposal(b,prior,prior.template,null),def)?"DELIVERED":"NEEDS_REVIEW";
    } catch(IllegalArgumentException incompatible) { return "NEEDS_REVIEW"; }
  }

  private boolean excluded(PrincipalContext actor,Card card,UUID rule,Head prior) {
    if(prior.review) return false;
    var proof=parseFile(prior.actor);
    if(!actor.subjectId().equals(proof.path("subject").textValue()) || !actor.issuer().equals(proof.path("issuer").textValue())) return false;
    if(prior.practice.equals(card.id)) return card.config.equals(prior.binding.path("configurationHash").asText());
    try {
      var b=resolve(card,rule,prior.binding.get("spec"),prior.version);
      return prior.model.equals(columnHash(card.model,b)) && corresponds(actor,card,new Proposal(b,prior,prior.template,null));
    } catch(IllegalArgumentException changed) { return false; }
  }

  private ObjectNode questions(Card card,String state) {
    var result=JSON.createObjectNode().put("contract","ReferenceQuestionsV1").put("practiceRef",card.id.toString())
        .put("revision",card.revision).put("expectedVersion",card.version).put("configurationHash",card.config)
        .put("state",state).putNull("nextCursor");
    result.putArray("items");
    return result;
  }

  public ArrayNode published(CsvHuman.Reviewer human) {
    human.active();
    if(scheduler!=null) scheduler.watch(human,this);
    var actor=human.actor();
    var out=JSON.createArrayNode();
    var readable=new HashSet<UUID>();
    for(var practice:CsvVersionDestinations.publishedReferences(db,actor)) {
      try {
        var card=practices.referenceCard(actor,practice,false);
        var label=db.sql("""
            select display_name from ouf_onboarding.managed_file_asset a join ouf_onboarding.csv_practice p using(asset_id)
            where p.practice_id=? and a.tenant_id=p.tenant_id
            """).param(practice).query(String.class).optional().orElse("Elenco pubblicato");
        out.addObject().put("practiceRef",card.id.toString()).put("label",label);
        readable.add(card.id);
      } catch(SecurityException denied) { /* No signal about inaccessible sources. */ }
      catch(it.comune.trieste.ouf.onboarding.domain.DomainFailure gone) {
        if(CsvHuman.retry(gone)>0) throw gone;
      }
    }
    // Catch up one outstanding publication even when the owner has not selected a list.
    ReferenceScheduler.next(db,human,null).filter(readable::contains).ifPresent(practice->{
      try { list(human,practice); }
      catch(RuntimeException unavailable) {
        org.slf4j.LoggerFactory.getLogger(ReferenceReview.class).warn("REFERENCE_DISCOVERY_UNAVAILABLE");
      }
    });
    human.active();
    return out;
  }

  public ObjectNode list(CsvHuman.Reviewer human,UUID practice) { return list(human,practice,null); }

  static boolean pending(String state,List<ObjectNode> group) {
    return Set.of("PROPOSED","PREVIEWED","WAITING_APPROVAL","NEEDS_REVIEW").contains(state)
        && group.stream().anyMatch(o->!o.has("withdrawal") && !"HUMAN_MAPPING".equals(o.at("/candidate/evidence").asText()));
  }

  public ObjectNode list(CsvHuman.Reviewer human,UUID practice,String cursor) {
    human.active();
    if(scheduler!=null) scheduler.watch(human,this);
    return questions(human,practice,cursor,human::active);
  }

  void revisit(CsvHuman.Reviewer human,UUID practice,Runnable active) {
    active.run();
    questions(human,practice,null,active);
  }

  private ObjectNode questions(CsvHuman.Reviewer human,UUID practice,String cursor,Runnable active) {
    var card=practices.referenceCard(human.actor(),practice,false);
    var work=new ReferenceWork(db,card,"DISCOVER");
    work.session(active);
    try { work.reserve(); }
    catch(RowDelivery.Transient wait) { return questions(card,"WAITING"); }
    catch(IllegalArgumentException paused) { return questions(card,"NEEDS_REVIEW"); }
    try {
      var response=questions(card,"READY");
      var pending=new HashSet<UUID>();
      var options=new ReferenceOptions(db,card,human);
      var groups=new LinkedHashMap<UUID,List<ObjectNode>>();
      for(var option:discovery(card,human,work).find())
        groups.computeIfAbsent(id(option.get("ruleId").asText()),k->new ArrayList<>()).add(option);
      var observed=new HashMap<UUID,RemoteHead>();
      var rejected=adopted(human.actor(),card,groups,work,observed);
      var interrupted=ReferencePreparation.interrupted(db,card,options.owner);
      interrupted.forEach((rule,option)->groups.put(rule,new ArrayList<>(List.of(option))));
      var header=card.model.at("/source/projection/header");
      for(var group:groups.values().stream().sorted(Comparator.comparingInt(g->g.getFirst().at("/ordinals/0").intValue())).toList()) {
        var first=group.getFirst();
        var rule=id(first.get("ruleId").asText());
        var prior=head(card,rule);
        if(prior!=null) group.sort(Comparator.comparing(o->!prior.template.equals(o.at("/offer/keyId").asText())
            || !prior.binding.at("/spec/target/sourceId").equals(o.at("/offer/sourceId"))
            || !prior.binding.at("/spec/definitionId").equals(o.at("/candidate/definitionId"))));
        group.sort(Comparator.comparing(o->"HUMAN_MAPPING".equals(o.at("/candidate/evidence").asText())));
        first=group.getFirst();
        var state=interrupted.containsKey(rule)?"WAITING_APPROVAL":rejected.contains(rule)?"NEEDS_REVIEW":priorState(human,card,prior,first,work,observed);
        var ordinals=first.path("ordinals");
        var names=new StringJoiner(", ");
        for(var n:ordinals) {
          String label=header.get(n.intValue()).asText();
          names.add(label.length()>22?"n. "+(n.intValue()+1):"«"+label+"»");
        }
        String question=ordinals.size()>1?"Le colonne "+names+" identificano insieme una voce di un altro elenco?":
            "A quale elenco rimandano i valori della colonna "+names+"?";
        if(group.stream().allMatch(o->"HUMAN_MAPPING".equals(o.at("/candidate/evidence").asText())))
          question="Colonna "+names;
        var item=response.withArray("items").addObject().put("ruleId",rule.toString())
            .put("ordinal",ordinals.get(0).intValue()).put("question",question).putNull("nextCursor");
        item.set("ordinals",ordinals);
        var choices=item.putArray("options");
        var ids=new HashSet<String>();
        for(var option:group) {
          var choice=options.offer(option,prior);
          if(option.has("recovery")) choice.put("label","Riprendi la decisione");
          String uuid=choice.path("optionId").asText();
          if(!ids.add(uuid)) continue;
          if(choice.path("requiresPublication").asBoolean() && "PROPOSED".equals(state)) state=preparation.status(id(uuid));
          choices.add(choice);
        }
        if("PROPOSED".equals(state) && db.sql("""
            select exists(select from ouf_onboarding.csv_reference_preview where practice_id=? and rule_id=?
              and card_version=? and expires_at>clock_timestamp())
            """).param(practice).param(rule).param(card.version).query(Boolean.class).single()) state="PREVIEWED";
        item.put("state",state);
        if(pending(state,group)) pending.add(rule);
        if("NEEDS_REVIEW".equals(state)) response.put("state",state);
      }
      human.active();
      same(card,practices.referenceCard(human.actor(),practice,false));
      var page=options.page(response,cursor);
      require(size(page)<=LIMIT,BAD);
      work.discovered(pending,options.firstExpiry());
      return page;
    } catch(RuntimeException failure) {
      if(work.failed(failure)>0) return questions(card,"WAITING");
      throw failure;
    }
  }

  static void allowed(Card card,Proposal proposal,ObjectNode b) {
    shape(b);
    card.matches(b);
    require(proposal!=null && proposal.rule().toString().equals(b.get("ruleId").asText()),COMPONENT);
    require(proposal.binding.get("expectedVersion").longValue()==b.get("expectedVersion").longValue(),CONFLICT);
    var spec=proposal.binding.get("spec");
    for(String k:List.of("definitionId","definitionHash","definitionVersion","direction","target","components"))
      require(spec.get(k).equals(b.get("spec").get(k)),COMPONENT);
    if(proposal.prior!=null && proposal.prior.state!=null && !"DELIVERED".equals(proposal.prior.state))
      throw new IllegalArgumentException(CONFLICT);
  }

  private Head check(Card card,ObjectNode option) {
    var prior=head(card,id(option.get("ruleId").asText()));
    require(prior==null?option.get("head").isNull():prior.decision.toString().equals(option.get("head").textValue())
        && prior.version==option.get("version").longValue(),CONFLICT);
    if(prior!=null && prior.state!=null && !"DELIVERED".equals(prior.state)) throw new IllegalArgumentException(CONFLICT);
    return prior;
  }

  public ObjectNode prepare(CsvHuman.Reviewer human,UUID practice,byte[] raw,RowCsvTermCommands.Gateway remote) {
    human.active();
    var selector=parse(raw);
    var card=practices.referenceCard(human.actor(),practice,false);
    var options=new ReferenceOptions(db,card,human);
    var option=options.selected(selector,true,preparation.pending(card,selector));
    if(option.has("recovery")) {
      // Only a distinct owner-issued continuation can resume a frozen intent.
      // The prepare envelope never supplies the decision, version or hash.
      var command=preparation.recover(card,id(option.required("recovery").asText()),options.owner);
      require(command.required("ruleId").equals(selector.get("ruleId")),CHANGED);
      decide(human,practice,RowCsvTermCommands.payload(command),remote);
      // The preparation projection is refreshed by GET, never return a
      // decision receipt under the Gateway's prepare response schema.
      return ReferencePreparation.response(selector,"PREPARING",null);
    }
    var work=new ReferenceWork(db,card,"PREPARE");
    try { work.reserve(); }
    catch(RowDelivery.Transient wait) { return ReferencePreparation.response(selector,"PREPARING",null); }
    try {
      preparation.available(card,id(selector.required("ruleId").asText()));
      check(card,option);
      discovery(card,human,work).recheck(option,false);
      var result=preparation.prepare(human,card,selector,option,remote,work);
      work.done();
      return result;
    } catch(RuntimeException failure) {
      if(work.failed(failure)>0) return ReferencePreparation.response(selector,"PREPARING",null);
      throw failure;
    }
  }

  private record Exam(ObjectNode document,ObjectNode binding,ObjectNode def,String hash,Instant expiry) {}

  private Exam examine(CsvHuman.Reviewer human,Card card,ObjectNode option,ObjectNode selector,String nonce,ReferenceWork work) {
    human.active();
    var prior=check(card,option);
    if(option.path("withdrawal").asBoolean()) {
      require(prior!=null && "CONFIRM".equals(prior.choice)
          && Set.of(RemoteHead.CURRENT,RemoteHead.REVIEW).contains(lookup(card,prior,work)),CONFLICT);
      var binding=withdrawal(card,id(selector.get("ruleId").asText()),prior);
      require(canonical(binding).equals(canonical(option.required("binding"))),CHANGED);
      var doc=JSON.createObjectNode().put("contract","ReferenceLocalPreviewResultV1").putNull("publication");
      for(String field:List.of("ruleId","optionId","expectedVersion","revision")) doc.set(field,selector.required(field));
      doc.putArray("examples");
      var proof=JSON.createArrayNode().add("REVOKE").add(prior.decision.toString()).add(nonce).add(selector).add(binding);
      return new Exam(doc,binding,null,hash(proof),Collections.min(List.of(Instant.now().plusSeconds(900),card.expiry,human.expiresAt())));
    }
    var catalog=discovery(card,human,work);
    var c=option.get("candidate");
    ObjectNode publication=null,def;
    Instant expiry=Collections.min(List.of(Instant.now().plusSeconds(900),card.expiry,human.expiresAt()));
    if(c.hasNonNull("draft")) {
      var plan=preparation.prepared(human,card,selector,option);
      catalog.recheck(option,plan.has("intent"));
      def=RowCsvTermCommands.referenceDefinition(plan.at("/items/0"));
      var deadline=Instant.parse(plan.get("expiresAt").asText());
      if(!plan.has("decisionProof") && deadline.isBefore(expiry)) expiry=deadline;
      publication=JSON.createObjectNode().put("reviewBatchId",plan.get("batch").asText()).put("reviewHash",plan.get("hash").asText())
          .put("label",plan.at("/items/0/create/labels/it").asText())
          .put("description",ReferencePreparation.description(plan));
    } else {
      catalog.recheck(option,false);
      def=catalog.definition(c);
      require(def.equals(option.get("definition")),CHANGED);
    }
    require(Instant.now().isBefore(expiry),"REFERENCE_PREVIEW_EXPIRED");
    var b=ReferenceOptions.binding(card,option,selector,def);
    card.matches(b);
    var leaves=RowModel.index(card.model.at("/plan/leaves"),"field");
    var readers=new ArrayList<String>();
    for(var component:b.at("/spec/components")) {
      var field=card.model.at("/source/projection/header").get(component.get("ordinal").intValue()).asText();
      readers.add(leaves.get(field).required("reader").asText());
    }
    var rows=ReferenceBindingV1.examples(b.get("spec"),card.read.apply(b),validate(b,def),readers);
    require(!rows.isEmpty(),COMPONENT);
    var doc=JSON.createObjectNode().put("contract","ReferenceLocalPreviewResultV1").put("ruleId",selector.get("ruleId").asText())
        .put("optionId",selector.get("optionId").asText()).put("expectedVersion",card.version).put("revision",card.revision);
    doc.set("publication",publication);
    doc.set("examples",rows);
    var proof=JSON.createObjectNode().put("nonce",nonce);
    proof.set("selection",selector);
    proof.set("binding",b);
    proof.set("examples",rows);
    proof.set("snapshotHash",option.get("snapshotHash"));
    proof.set("definition",def);
    proof.set("publication",publication);
    return new Exam(doc,b,def,hash(proof),expiry);
  }

  public ObjectNode preview(CsvHuman.Reviewer human,UUID practice,byte[] raw) {
    human.active();
    var selector=parse(raw);
    var card=practices.referenceCard(human.actor(),practice,false);
    var option=new ReferenceOptions(db,card,human).selected(selector,false);
    require(!option.has("recovery"),ReferenceOptions.INVALID);
    var nonce=UUID.randomUUID().toString();
    var work=new ReferenceWork(db,card,"PREVIEW");
    work.reserve();
    try {
      preparation.available(card,id(selector.required("ruleId").asText()));
      var exam=examine(human,card,option,selector,nonce,work);
      var stored=JSON.createObjectNode().put("nonce",nonce);
      stored.set("selection",selector);
      var result=exam.document.put("previewHash",exam.hash).put("expiresAt",exam.expiry.toString());
      require(size(result)<=LIMIT,BAD);
      return tx.execute(status->{
        var current=practices.referenceCard(human.actor(),practice,true);
        same(card,current);
        human.active();
        check(current,option);
        db.sql("""
            insert into ouf_onboarding.csv_reference_preview values(:p,:r,:v,:b,:h,:x)
            on conflict(practice_id,rule_id) do update set card_version=:v,binding=:b,preview_hash=:h,expires_at=:x
            """).param("p",practice).param("r",id(selector.get("ruleId").asText())).param("v",current.version)
            .param("b",canonical(stored)).param("h",exam.hash).param("x",java.sql.Timestamp.from(exam.expiry)).update();
        work.done();
        return result;
      });
    } catch(RuntimeException failure) {
      long delay=work.failed(failure);
      if(delay>0) throw new RowDelivery.Transient((int)delay,CsvHuman.rateLimited(failure)?429:503);
      throw failure;
    }
  }

  private ObjectNode replay(PrincipalContext actor,UUID practice,ObjectNode c) {
    return db.sql("""
        select rule_id,version,decision_ref,choice,practice_id,command_hash,actor,source_id
        from ouf_onboarding.csv_reference_decision where tenant_id=:t and command_key=:k
        """).param("t",actor.tenantId()).param("k",id(c.get("commandKey").textValue())).query((r,i)->{
      var proof=parseFile(r.getString("actor"));
      if(!actor.subjectId().equals(proof.get("subject").asText()) || !actor.issuer().equals(proof.get("issuer").asText()))
        throw new SecurityException();
      practices.referenceAuthority(actor,r.getString("source_id"));
      require(practice.equals(r.getObject("practice_id",UUID.class)) && hash(c).equals(r.getString("command_hash")),"IDEMPOTENCY_CONFLICT");
      return receipt(r.getString(1),r.getLong(2),r.getString(3),r.getString(4));
    }).optional().orElse(null);
  }

  static ObjectNode receipt(String rule,long version,String ref,String choice) {
    return JSON.createObjectNode().put("ruleId",rule).put("version",version).put("decisionRef",ref)
        .put("state",switch(choice) {case "CONFIRM" -> "APPROVED"; case "REVOKE" -> "REVOKED"; default -> "NOT_A_REFERENCE";});
  }

  private ObjectNode saved(Card card,ObjectNode c,boolean lock,boolean published) {
    require(c.get("expectedVersion").longValue()==card.version && c.get("revision").intValue()==card.revision,CHANGED);
    return db.sql("""
        select binding,card_version,preview_hash,expires_at>clock_timestamp() from ouf_onboarding.csv_reference_preview
        where practice_id=:p and rule_id=:r
        """+(lock?" for update":"")).param("p",card.id).param("r",id(c.get("ruleId").textValue())).query((r,i)->{
      require(published || r.getBoolean(4),"REFERENCE_PREVIEW_EXPIRED");
      require(r.getLong(2)==card.version && r.getString(3).equals(c.get("previewHash").asText()),CHANGED);
      return parseFile(r.getString(1));
    }).optional().orElseThrow(()->new IllegalArgumentException(CHANGED));
  }

  public ObjectNode decide(CsvHuman.Reviewer human,UUID practice,byte[] raw) {
    return decide(human,practice,raw,null);
  }

  public ObjectNode decide(CsvHuman.Reviewer human,UUID practice,byte[] raw,RowCsvTermCommands.Gateway remote) {
    human.active();
    var c=parse(raw);
    command(c);
    var actor=human.actor();
    var previous=replay(actor,practice,c);
    if(previous!=null) return previous;
    var card=practices.referenceCard(actor,practice,false);
    practices.referenceAuthority(actor,card.source);
    var options=new ReferenceOptions(db,card,human);
    var intent="CONFIRM".equals(c.get("decision").textValue())?preparation.submitted(card,c,options.owner):null;
    boolean resume=intent!=null;
    ObjectNode stored=resume?(ObjectNode)intent.required("preview"):saved(card,c,false,false);
    require(stored.get("selection") instanceof ObjectNode,CHANGED);
    var selector=(ObjectNode)stored.get("selection");
    require(selector.path("ruleId").equals(c.get("ruleId")),CHANGED);
    var work=new ReferenceWork(db,card,"DECIDE");
    boolean publish=resume;
    try { work.reserve(); }
    catch(RowDelivery.Transient wait) {
      if(publish) return ReferencePreparation.response(selector,"RECONCILING",null);
      throw wait;
    }
    try {
      if(!resume) preparation.available(card,id(c.required("ruleId").asText()));
      if(resume) {
        if(!intent.has("sent") && c.required("expectedVersion").longValue()==card.version
            && c.required("revision").intValue()==card.revision) {
          // A frozen, never-sent intent is not a publication receipt. Do not
          // issue it against another revision or a superseded selection.
          var original=options.selected(selector,false,true);
          check(card,original);
          require(saved(card,c,false,true).equals(stored),CHANGED);
          card.matches(intent.required("examined"));
        }
        preparation.publish(human,card,selector,c,(ObjectNode)intent.required("examined"),stored,remote,work);
        require(saved(card,c,false,true).equals(stored),CHANGED);
      }
      var option=options.selected(selector,false,resume);
      require(!option.has("recovery") && option.path("withdrawal").asBoolean()=="REVOKE".equals(c.get("decision").textValue()),ReferenceOptions.INVALID);
      publish="CONFIRM".equals(c.get("decision").textValue()) && option.at("/candidate/draft").isObject();
      var exam=examine(human,card,option,selector,stored.path("nonce").asText(),work);
      require(exam.hash.equals(c.get("previewHash").asText()),CHANGED);
      var b=exam.binding;
      if(publish) {
        if(!resume) {
          require(saved(card,c,false,false).equals(stored),CHANGED);
          preparation.publish(human,card,selector,c,b,stored,remote,work);
        } else require(canonical(b).equals(canonical(intent.required("examined"))),CHANGED);
        var catalog=discovery(card,human,work);
        require(exam.def.equals(catalog.definition(b.get("spec"))),CHANGED);
        catalog.recheck(option,true);
      }
      final boolean publishing=publish;
      return tx.execute(status->{
        var now=practices.referenceCard(actor,practice,true);
        practices.referenceAuthority(actor,now.source);
        human.active();
        var duplicate=replay(actor,practice,c);
        if(duplicate!=null) { work.done(); return duplicate; }
        require(saved(now,c,true,publishing).equals(stored),CHANGED);
        same(card,now);
        now.matches(b);
        // Serialize even two still open practices for the same stable list.
        db.sql("select pg_advisory_xact_lock(hashtextextended(:r,0))")
            .param("r",c.get("ruleId").textValue()).query((r,i)->true).single();
        var prior=check(now,option);
        var p=new Proposal(b,prior,option.has("withdrawal")?prior.template:option.at("/offer/keyId").asText(),null);
        String choice=c.get("decision").textValue();
        boolean revoke="REVOKE".equals(choice),skip="NOT_A_REFERENCE".equals(choice);
        require(!skip || !p.live(),CONFLICT);
        require(!revoke || p.live() && withdrawal(now,p.rule(),prior).equals(b),CHANGED);
        var ref=UUID.randomUUID();
        long version=b.get("expectedVersion").longValue()+(skip?0:1);
        String action=skip?choice:revoke?"REVOKE":"INSTALL";
        var audit=evidence(b,action,exam.hash,ref);
        db.sql("""
            insert into ouf_onboarding.csv_reference_decision(tenant_id,source_id,rule_id,practice_id,command_key,command_hash,
              decision_ref,choice,actor,client_id,binding,compatibility_hash,model_hash,template_hash,preview_hash,evidence_hash,version)
            values(:t,:s,:r,:p,:k,:h,:d,:c,:a,:client,:b,:compat,:m,:template,:preview,:audit,:v)
            """).param("t",now.tenant).param("s",now.source).param("r",p.rule()).param("p",practice)
            .param("k",id(c.get("commandKey").textValue())).param("h",hash(c)).param("d",ref).param("c",choice)
            .param("a",canonical(ReferenceDelivery.proof(actor))).param("client",human.client()).param("b",canonical(b))
            .param("compat",revoke?prior.compatibility:compatibility(b,exam.def)).param("m",revoke?prior.model:skip?columnHash(now.model,b):modelHash(now.model,b,exam.def)).param("template",p.template)
            .param("preview",exam.hash).param("audit",audit).param("v",version).update();
        adopt(now,p.rule(),ref);
        db.sql("""
            update ouf_onboarding.csv_reference_work set pending_rules=array_remove(pending_rules,?)
            where practice_id=? and operation='DISCOVER' and tenant_id=?
            """).param(p.rule()).param(practice).param(now.tenant).update();
        if(!skip) {
          UUID event=UUID.randomUUID();
          var body=JSON.createObjectNode().put("eventId",event.toString()).put("action",action)
              .put("previewHash",exam.hash).put("decisionRef",ref.toString());
          body.set("binding",b);
          require(size(body)<=LIMIT,BAD);
          db.sql("insert into ouf_onboarding.csv_reference_delivery(event_id,decision_ref,body,body_hash) values(:e,:d,:b,:h)")
              .param("e",event).param("d",ref).param("b",canonical(body)).param("h",hash(body)).update();
        }
        db.sql("delete from ouf_onboarding.csv_reference_preview where practice_id=:p and rule_id=:r")
            .param("p",practice).param("r",p.rule()).update();
        if(publishing) preparation.complete(selector,c);
        work.done();
        return receipt(p.rule().toString(),version,ref.toString(),choice);
      });
    } catch(RuntimeException failure) {
      if(publish && failure instanceof IllegalArgumentException && CHANGED.equals(failure.getMessage()))
        preparation.changed(selector,c,work);
      long delay=work.failed(failure);
      if(delay>0 && publish) return ReferencePreparation.response(selector,"RECONCILING",null);
      if(delay>0) throw new RowDelivery.Transient((int)delay,CsvHuman.rateLimited(failure)?429:503);
      throw failure;
    }
  }

  static String evidence(JsonNode b,String action,String preview,UUID decision) {
    var proof=JSON.createArrayNode();
    for(String k:List.of("tenant","sourceId","practiceRef","revision","ruleId","expectedVersion")) proof.add(b.get(k));
    return hash(proof.add(action).add(hash(b)).add(preview).add(decision.toString()));
  }
}
