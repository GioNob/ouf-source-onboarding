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
    var request=JSON.createObjectNode();
    request.set("binding",binding);
    var rows=request.putArray("samples");
    int remaining=LIMIT-request.toString().getBytes(StandardCharsets.UTF_8).length;
    String separator=binding.at("/spec/separator").textValue();
    try(var parser=new CsvRecords(CsvFormatAdapter.decode(bytes),RowCsv.format(source.required("projection")))) {
      for(var row:parser) {
        int n=parser.count()-1;
        if(outcome.path(n).asText("!").startsWith("!") || row.size()!=parser.getHeaderNames().size()) continue;
        var values=JSON.createArrayNode();
        for(var part:binding.at("/spec/components")) {
          var cell=row.get(part.get("ordinal").intValue());
          if(!RowCsv.delivered(cell).equals(cell)) { values.removeAll(); break; }
          values.add(cell);
        }
        if(values.isEmpty() || tokenCount(values.get(0).asText(),separator)>1024) continue;
        var sample=JSON.createObjectNode().put("row",n);
        sample.set("values",values);
        int cost=sample.toString().getBytes(StandardCharsets.UTF_8).length+(rows.isEmpty()?0:1);
        if(cost>remaining) continue;
        remaining-=cost;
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
        where d.tenant_id=:t and d.source_id=:s and d.rule_id=:r order by d.sequence_no desc limit 1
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
    var header=card.model.at("/source/projection/header");
    var leaves=RowModel.index(card.model.at("/plan/leaves"),"field");
    for(var part:b.at("/spec/components")) {
      int found=-1;
      for(int i=0;i<Math.min(512,header.size());i++) {
        var leaf=leaves.get(header.get(i).textValue());
        if(leaf!=null && "INCLUDE".equals(leaf.path("action").asText()) &&
            "record".equals(leaf.at("/target/node").asText()) && leaf.at("/target/propertyIri").equals(part.path("from"))) {
          require(found<0,COMPONENT);
          found=i;
        }
      }
      require(found>=0 && part.isObject(),COMPONENT);
      ((ObjectNode)part).put("ordinal",found);
    }
    shape(b);
    return b;
  }

  private Map<UUID,Proposal> proposals(Card card) {
    var byOrdinal=new TreeMap<Integer,Proposal>();
    var duplicate=new HashSet<Integer>();
    record Selector(String key,String spec,String question) {}
    db.sql("select template_id,spec::text,question from ouf_onboarding.csv_reference_template where tenant_id=:t order by template_id")
        .param("t",card.tenant).query((r,i)->new Selector(r.getString(1),r.getString(2),r.getString(3))).list().forEach(entry->{
      try {
        var spec=parseFile(entry.spec);
        var rule=UUID.nameUUIDFromBytes(canonical(JSON.createArrayNode().add(card.tenant).add(card.source)
            .add(entry.key)).getBytes(StandardCharsets.UTF_8));
        var b=resolve(card,rule,spec,0);
        var prior=head(card,rule);
        if(prior!=null) {
          b.put("expectedVersion",prior.version);
          if(hash(spec).equals(prior.template))
            b=resolve(card,rule,prior.binding.get("spec"),prior.version);
        }
        int ordinal=b.at("/spec/components/0/ordinal").intValue();
        if(prior==null || !hash(spec).equals(prior.template))
          ((ObjectNode)b.get("spec")).put("precisionConfirmed",false);
        String question=entry.question;
        if(byOrdinal.putIfAbsent(ordinal,new Proposal(b,prior,hash(spec),question))!=null) duplicate.add(ordinal);
      } catch(IllegalArgumentException invalid) { /* A non-matching selector cannot exclude another column. */ }
    });
    var out=new LinkedHashMap<UUID,Proposal>();
    byOrdinal.forEach((ordinal,p)->{ if(!duplicate.contains(ordinal)) out.put(p.rule(),p); });
    return out;
  }

  /** Local form defaults for the existing THS card only. No sample, actor or authority. */
  public List<ObjectNode> defaults(PrincipalContext actor,UUID practice) {
    return proposals(practices.referenceCard(actor,practice,false)).values().stream().map(Proposal::binding).toList();
  }

  private ObjectNode definition(Card card,ObjectNode b) {
    var s=b.get("spec");
    var query=JSON.createObjectNode().put("definitionId",s.get("definitionId").textValue())
        .put("version",s.get("definitionVersion").longValue());
    var response=gateway.reference(card.tenant,card.source,RowControlGateway.DEFINITION,query,false,()->true,null);
    fields(response,"definition","definitionHash");
    require(response.get("definitionHash").equals(s.get("definitionHash")) && response.get("definition").isObject(),DEFINITION);
    var def=(ObjectNode)response.get("definition");
    boolean from="OUTBOUND".equals(s.get("direction").asText());
    require(card.model.at("/plan/roots/record").equals(def.get(from?"domain":"range")),DEFINITION);
    return def;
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
    if(!CsvVersions.replaces(card.opening)) return false;
    var owner=new CsvVersions.Owner(card.tenant,actor.issuer(),actor.subjectId());
    var base=versions.getObject().base(owner,card.opening.get("destination"));
    base.continuity(card.opening.get("destination"));
    var previous=id(base.start().get("practiceRef").textValue());
    if(!db.sql("""
        select exists(select from ouf_onboarding.csv_reference_adoption where practice_id=:p and revision=:v
          and rule_id=:r and decision_ref=:d)
        """).param("p",previous).param("v",base.start().get("revision").intValue()).param("r",proposal.rule())
        .param("d",prior.decision).query(Boolean.class).single()) return false;
    var changes=correspondences.getObject().correspondences(new CsvComparisons.Key(card.id,card.revision),base,card.model);
    var old=resolve(new Card(previous,card.tenant,card.source,0,1,card.config,card.expiry,base.model(),null,null),
        proposal.rule(),prior.binding.get("spec"),prior.version);
    for(int i=0;i<b.at("/spec/components").size();i++) {
      var left=base.model().at("/source/projection/header").get(old.at("/spec/components/"+i+"/ordinal").intValue());
      var right=card.model.at("/source/projection/header").get(b.at("/spec/components/"+i+"/ordinal").intValue());
      boolean valid=left.equals(right);
      for(var rename:changes) if(left.equals(rename.get("from")) && right.equals(rename.get("to"))) valid=true;
      if(!valid) return false;
    }
    adopt(card,proposal.rule(),prior.decision);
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

  public ObjectNode list(CsvHuman.Reviewer human,UUID practice) {
    human.active();
    var card=practices.referenceCard(human.actor(),practice,false);
    var response=JSON.createObjectNode().put("practiceRef",practice.toString()).put("revision",card.revision)
        .put("expectedVersion",card.version).put("configurationHash",card.config);
    var items=response.putArray("items");
    var cache=new HashMap<String,ObjectNode>();
    var waits=new HashMap<String,RowDelivery.Transient>();
    var header=card.model.at("/source/projection/header");
    for(var p:proposals(card).values()) {
      var b=p.binding;
      String state="PROPOSED";
      try {
        String digest=b.at("/spec/definitionHash").asText();
        if(waits.containsKey(digest)) throw waits.get(digest);
        var def=cache.computeIfAbsent(digest,k->definition(card,b));
        var check=b.deepCopy();
        ((ObjectNode)check.get("spec")).put("precisionConfirmed",true);
        validate(check,def);
        if(p.prior!=null) {
          var h=p.prior;
          if(h.state!=null && !"DELIVERED".equals(h.state)) state=h.state;
          else if(!continuous(human.actor(),card,p,def)) state="NEEDS_REVIEW";
          else state=switch(h.choice) { case "REVOKE" -> "REVOKED"; case "CONFIRM" -> "DELIVERED"; default -> "NOT_A_REFERENCE"; };
        }
        if(db.sql("""
            select exists(select from ouf_onboarding.csv_reference_preview where practice_id=:p and rule_id=:r
            and card_version=:v and expires_at>clock_timestamp())
            """).param("p",practice).param("r",p.rule()).param("v",card.version).query(Boolean.class).single()) state="PREVIEWED";
      } catch(IllegalArgumentException invalid) { state="NEEDS_REVIEW"; }
      catch(RowDelivery.Transient wait) {
        waits.put(b.at("/spec/definitionHash").asText(),wait);
        state="WAITING";
      }
      var cols=new StringJoiner(", ");
      for(var part:b.at("/spec/components")) {
        int n=part.get("ordinal").intValue();
        String label=header.get(n).asText();
        cols.add((n+1)+(label.length()<=16?" «"+label+"»":""));
      }
      String separator=b.at("/spec/separator").asText("");
      var split=switch(separator) {
        case ";" -> "dal punto e virgola";
        case "," -> "dalla virgola";
        default -> "da «"+separator+"»";
      };
      String question=p.question!=null?p.question:b.at("/spec/components").size()>1?
          "Le colonne "+cols+" identificano insieme una voce di un altro elenco?":
          "La colonna "+cols+" contiene "+(separator.isEmpty()?"un riferimento a una voce":"più riferimenti separati "+split)+" di un altro elenco?";
      items.addObject().put("ruleId",p.rule().toString()).put("ordinal",b.at("/spec/components/0/ordinal").intValue())
          .put("state",state).put("question",question);
    }
    if(!waits.isEmpty() && java.util.stream.StreamSupport.stream(items.spliterator(),false)
        .allMatch(item->"WAITING".equals(item.get("state").asText())))
      throw Collections.max(waits.values(),Comparator.comparingInt(wait->wait.retryAfter));
    human.active();
    return response;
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

  private Proposal check(Card card,ObjectNode b) {
    var p=proposals(card).get(id(b.get("ruleId").textValue()));
    allowed(card,p,b);
    return p;
  }

  private record Exam(ObjectNode document,JsonNode def,String hash) {}

  private Exam examine(CsvHuman.Reviewer human,Card card,ObjectNode b) {
    human.active();
    check(card,b);
    var def=definition(card,b);
    validate(b,def);
    var samples=card.read.apply(b);
    var query=JSON.createObjectNode();
    query.set("binding",b);
    query.set("samples",samples);
    var response=gateway.reference(card.tenant,card.source,RowControlGateway.PREVIEW,query,false,()->{
      human.active();
      var now=practices.referenceCard(human.actor(),card.id,false);
      now.matches(b);
      return now.version==card.version;
    },(bytes,client)->signer.reference(human,query,bytes,client,true));
    var doc=ReferenceBindingV1.preview(b,samples,response);
    return new Exam(doc,def,hash(doc));
  }

  public ObjectNode preview(CsvHuman.Reviewer human,UUID practice,byte[] raw) {
    var b=parse(raw);
    shape(b);
    var card=practices.referenceCard(human.actor(),practice,false);
    var exam=examine(human,card,b);
    return tx.execute(status->{
      var current=practices.referenceCard(human.actor(),practice,true);
      human.active();
      var rule=check(current,b).rule();
      require(current.version==card.version,CHANGED);
      var expiry=Instant.now().plusSeconds(900);
      if(current.expiry.isBefore(expiry)) expiry=current.expiry;
      db.sql("""
          insert into ouf_onboarding.csv_reference_preview values(:p,:r,:v,:b,:h,:x)
          on conflict(practice_id,rule_id) do update set card_version=:v,binding=:b,preview_hash=:h,expires_at=:x
          """).param("p",practice).param("r",rule).param("v",current.version).param("b",canonical(b))
          .param("h",exam.hash).param("x",java.sql.Timestamp.from(expiry)).update();
      return exam.document.put("previewHash",exam.hash).put("expectedVersion",current.version).put("expiresAt",expiry.toString());
    });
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

  private ObjectNode saved(Card card,ObjectNode c,boolean lock) {
    require(c.get("expectedVersion").longValue()==card.version && c.get("revision").intValue()==card.revision,CHANGED);
    return db.sql("""
        select binding,card_version,preview_hash,expires_at>clock_timestamp() from ouf_onboarding.csv_reference_preview
        where practice_id=:p and rule_id=:r
        """+(lock?" for update":"")).param("p",card.id).param("r",id(c.get("ruleId").textValue())).query((r,i)->{
      require(r.getBoolean(4),"REFERENCE_PREVIEW_EXPIRED");
      require(r.getLong(2)==card.version && r.getString(3).equals(c.get("previewHash").asText()),CHANGED);
      return parseFile(r.getString(1));
    }).optional().orElseThrow(()->new IllegalArgumentException(CHANGED));
  }

  public ObjectNode decide(CsvHuman.Reviewer human,UUID practice,byte[] raw) {
    human.active();
    var c=parse(raw);
    command(c);
    var actor=human.actor();
    var previous=replay(actor,practice,c);
    if(previous!=null) return previous;
    var card=practices.referenceCard(actor,practice,false);
    var b=saved(card,c,false);
    var exam=examine(human,card,b);
    require(exam.hash.equals(c.get("previewHash").asText()),CHANGED);
    return tx.execute(status->{
      var now=practices.referenceCard(actor,practice,true);
      human.active();
      var duplicate=replay(actor,practice,c);
      if(duplicate!=null) return duplicate;
      require(saved(now,c,true).equals(b),CHANGED);
      // Serialize even two still open practices for the same stable list.
      db.sql("select pg_advisory_xact_lock(hashtextextended(:r,0))")
          .param("r",c.get("ruleId").textValue()).query((r,i)->true).single();
      var p=check(now,b);
      String choice=c.get("decision").textValue();
      boolean revoke="REVOKE".equals(choice),skip="NOT_A_REFERENCE".equals(choice);
      require(!skip || !p.live(),CONFLICT);
      require(!revoke || p.live() && p.binding.get("spec").equals(b.get("spec")),CHANGED);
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
          .param("compat",compatibility(b,exam.def)).param("m",modelHash(now.model,b,exam.def)).param("template",p.template)
          .param("preview",exam.hash).param("audit",audit).param("v",version).update();
      adopt(now,p.rule(),ref);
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
      return receipt(p.rule().toString(),version,ref.toString(),choice);
    });
  }

  static String evidence(JsonNode b,String action,String preview,UUID decision) {
    var proof=JSON.createArrayNode();
    for(String k:List.of("tenant","sourceId","practiceRef","revision","ruleId","expectedVersion")) proof.add(b.get(k));
    return hash(proof.add(action).add(hash(b)).add(preview).add(decision.toString()));
  }
}
