package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CsvDiscoveryDelivery.id;
import static it.comune.trieste.ouf.onboarding.application.CsvDiscoveryOffers.State.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** A review-local journal. Only an explicit HUMAN request can also append a term plan. */
@Service
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled","ouf.onboarding.row-model.meaning-metadata-enabled",
    "ouf.onboarding.row-model.discovery-v2-enabled"},havingValue="true")
public final class CsvDiscoveryOffers {
  private final RowCsvPractice csv;
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowSemantic semantic;
  private final RowCsvTermPlans plans;

  CsvDiscoveryOffers(RowCsvPractice csv,JdbcClient db,TransactionTemplate tx,RowSemantic semantic,RowCsvTermPlans plans) {
    this.csv=csv;
    this.db=db;
    this.tx=tx;
    this.semantic=semantic;
    this.plans=plans;
  }

  static DomainFailure stale() { return SourceApiConversation.conflict("DISCOVERY_CARD_STALE"); }
  static DomainFailure invalid() {
    return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"DISCOVERY_OFFER_INVALID","DISCOVERY_OFFER_INVALID");
  }

  enum State {
    QUEUED,SEARCHING,RETRY_WAIT,PARTIAL,CANDIDATE_AVAILABLE,NO_MATCH,BLOCKED,CANCELLED,DISMISSED,
    TERM_REVIEW_REQUIRED,READY_FOR_REVISION,STALE;

    void accept(State next,long last,long sequence) {
      boolean legal=switch(this) {
        case QUEUED,SEARCHING,RETRY_WAIT,PARTIAL -> next!=QUEUED;
        case DISMISSED -> next==CANDIDATE_AVAILABLE || next==BLOCKED || next==CANCELLED;
        case CANDIDATE_AVAILABLE -> next==BLOCKED || next==CANCELLED || next==CANDIDATE_AVAILABLE;
        default -> false;
      };
      if(!legal || sequence<=last) throw stale();
    }

    List<String> actions() {
      return switch(this) {
        case CANDIDATE_AVAILABLE -> List.of("REQUEST_OFFER","DISMISS");
        case QUEUED,SEARCHING,PARTIAL,RETRY_WAIT -> List.of("CANCEL_SEARCH");
        default -> List.of();
      };
    }

    ObjectNode column(int ordinal,UUID offer,ObjectNode verified,Instant now) {
      var out=JSON.createObjectNode().put("ordinal",ordinal).put("state",name());
      if(this==CANDIDATE_AVAILABLE) {
        if(!now.isBefore(CsvDiscoveryDelivery.expiry(verified.get("expiresAt"))))
          return STALE.column(ordinal,null,null,now);
        out.put("offerId",offer.toString()).put("requiresPublication",verified.get("published").isNull());
        for(var key:List.of("label","definition","providerName")) out.set(key,verified.required(key));
      }
      return out.set("actions",JSON.valueToTree(actions()));
    }
  }

  private record Entry(long position,int version,int ordinal,UUID operation,long sequence,UUID offer,State state,
                       ObjectNode update,ObjectNode verified) {}

  static ObjectNode unknown(RowIntent intent) {
    return JSON.createObjectNode().put("contract",CsvDiscoveryDelivery.CONTRACT).put("state","UNKNOWN")
        .put("commandKey",intent.command().toString()).put("requestHash",intent.digest());
  }

  static ObjectNode lookup(JdbcClient db,PrincipalContext actor,UUID practice,RowIntent intent) {
    return db.sql("""
        select practice_id,request_hash,receipt::text from ouf_onboarding.csv_discovery_offer
        where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:key
          and jsonb_exists(request,'discoveryUpdate')
        """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
        .param("key",intent.command()).query((r,i)->{
          if(!practice.equals(r.getObject(1,UUID.class))) throw new SecurityException();
          RowCsvAccess.sameIntent(intent.digest(),r.getString(2));
          return parseFile(r.getString(3));
        }).optional().orElse(null);
  }

  private static String digest(ObjectNode body) {
    return body.has("discoveryUpdate")?RowIntent.original("PROPOSE",body).digest():hash(body);
  }

  private ObjectNode replay(PrincipalContext actor,ObjectNode body) {
    return db.sql("""
        select request_hash,receipt::text from ouf_onboarding.csv_discovery_offer
        where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:key
        """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
        .param("key",id(body.get("commandKey"))).query((r,i)->{
          RowCsvAccess.sameIntent(digest(body),r.getString(1));
          return parseFile(r.getString(2));
        }).optional().orElse(null);
  }

  private long position(UUID challenge) {
    return db.sql("select coalesce(max(discovery_version),0) from ouf_onboarding.csv_discovery_offer where challenge_id=:c")
        .param("c",challenge).query(Long.class).single();
  }

  private List<Entry> latest(UUID challenge,int ordinal,long after) {
    return db.sql("""
        select * from (
          select distinct on (ordinal) discovery_version,practice_version,operation_id,sequence,offer_id,state,ordinal,
            (request->'discoveryUpdate')::text,verified::text
          from ouf_onboarding.csv_discovery_offer where challenge_id=:c and (:o<0 or ordinal=:o)
            and discovery_version>:after order by ordinal,discovery_version desc
        ) current_columns order by discovery_version limit 33
        """).param("c",challenge).param("o",ordinal).param("after",after)
        .query((r,i)->new Entry(r.getLong(1),r.getInt(2),r.getInt(7),r.getObject(3,UUID.class),r.getLong(4),
            r.getObject(5,UUID.class),State.valueOf(r.getString(6)),r.getString(8)==null?null:parseFile(r.getString(8)),
            r.getString(9)==null?null:parseFile(r.getString(9)))).list();
  }

  private CsvDiscoveryEvidence.Inputs inputs(RowCsvPractice.DiscoveryCard card,int ordinal,boolean lock) {
    return new CsvDiscoveryEvidence(db).inputs(card.scope(ordinal),card.model(),card.terms(),null,lock);
  }

  private boolean current(RowCsvPractice.DiscoveryCard card,ObjectNode u,CsvDiscoveryEvidence.Inputs inputs,boolean checkScan) {
    var c=card.context();
    var lexicon=inputs.lexicon();
    if(lexicon==null) return false;
    return db.sql("""
        select coalesce(e.generation=:g and e.operation_id=:op and e.evidence_hash=:hash and e.challenge_id=:c
          and e.revision=:rev and e.state='ALLOWED' and e.policy_version=:policy
          and not exists(select from ouf_onboarding.csv_discovery_end x where x.operation_id=e.operation_id)
          and e.lexicon_version=:lex and e.lexicon_hash=:digest and (not :checkScan or e.scan_hash=:scan),false)
        from ouf_onboarding.csv_discovery_eligibility e
        where e.practice_id=:p and e.ordinal=:o
        order by e.generation desc limit 1
        """)
        .param("p",c.practice()).param("o",u.get("ordinal").intValue()).param("c",c.challenge()).param("rev",c.revision())
        .param("op",id(u.get("operationId"))).param("g",u.get("classificationGeneration").intValue())
        .param("hash",u.get("evidenceHash").textValue()).param("policy",CsvDiscoveryEvidence.POLICY)
        .param("lex",lexicon.version()).param("digest",lexicon.digest())
        .param("checkScan",checkScan).param("scan",inputs.scan())
        .query(Boolean.class).optional().orElse(false);
  }

  private ObjectNode append(PrincipalContext actor,UUID practice,int version,long position,ObjectNode update,UUID offer,
                            State state,ObjectNode body,ObjectNode receipt,ObjectNode verified) {
    CsvResponseTime.check();
    int rows=db.sql("""
        insert into ouf_onboarding.csv_discovery_offer(practice_id,challenge_id,discovery_version,practice_version,
          ordinal,generation,operation_id,sequence,offer_id,state,tenant_id,issuer,subject_id,command_key,request_hash,
          request,receipt,verified)
        values(:p,:c,:v,:pv,:o,:g,:op,:seq,:id,:state,:t,:i,:s,:k,:hash,cast(:body as jsonb),
          cast(:receipt as jsonb),cast(:verified as jsonb)) on conflict do nothing
        """).param("p",practice).param("c",id(update.get("challengeId"))).param("v",position).param("pv",version)
        .param("o",update.get("ordinal").intValue()).param("g",update.get("classificationGeneration").intValue())
        .param("op",id(update.get("operationId"))).param("seq",update.get("sequence").longValue())
        .param("id",offer).param("state",state.name()).param("t",actor.tenantId()).param("i",actor.issuer())
        .param("s",actor.subjectId()).param("k",id(body.get("commandKey"))).param("hash",digest(body))
        .param("body",canonical(body)).param("receipt",canonical(receipt))
        .param("verified",verified==null?null:canonical(verified),java.sql.Types.VARCHAR).update();
    if(rows!=1) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
    return receipt;
  }

  private void checkDelivery(CsvDiscoveryDelivery u,RowCsvPractice.DiscoveryCard card,boolean lock) {
    if(db.sql("""
        select exists(select from ouf_onboarding.csv_revision r join ouf_onboarding.csv_practice p
          on p.practice_id=:p and p.tenant_id=r.tenant_id and p.issuer=r.issuer and p.subject_id=r.subject_id
          where r.command_key=:key)
        """).param("p",u.practice()).param("key",id(u.body().get("commandKey"))).query(Boolean.class).single())
      throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
    if(!current(card,u.update(),inputs(card,u.ordinal(),lock),true))
      throw SourceApiConversation.conflict("MEANING_METADATA_STALE");
    for(var old:latest(u.challenge(),u.ordinal(),0)) if(old.operation().equals(u.operation()))
      old.state().accept(u.state(),old.sequence(),u.sequence());
    if(u.state()==CANDIDATE_AVAILABLE && db.sql("""
        select exists(select from ouf_onboarding.csv_discovery_offer d
          join ouf_onboarding.csv_discovery_offer a using(offer_id)
          where d.operation_id=:op and d.state='DISMISSED' and a.verified->>'semanticId'=:iri)
        """).param("op",u.operation()).param("iri",u.update().at("/offer/semanticId").asText())
        .query(Boolean.class).single()) throw stale();
  }

  public ObjectNode deliver(Supplier<PrincipalContext> caller,ObjectNode body) {
    var u=CsvDiscoveryDelivery.parse(body);
    var actor=caller.get();
    var before=csv.discoveryCard(actor,u.challenge(),u,u.ordinal(),false);
    var prior=replay(actor,body);
    if(prior!=null) return prior;
    checkDelivery(u,before,false);
    var query=u.query(actor.tenantId());
    var evidence=new CsvDiscoveryEvidence(db);
    ObjectNode proof;
    try {
      proof=u.state()==CANDIDATE_AVAILABLE || u.state()==NO_MATCH
          ?evidence.proof(actor.tenantId(),u.operation(),()->semantic.discoveryProof(actor.tenantId(),query)):null;
    } catch(DomainFailure failure) {
      if("DISCOVERY_RELEASE_CHANGED".equals(failure.code())) {
        tx.executeWithoutResult(status->{
          var fresh=caller.get();
          var card=csv.discoveryCard(fresh,u.challenge(),u,u.ordinal(),true);
          checkDelivery(u,card,true);
          evidence.finish(u.operation(),"STALE");
        });
      }
      throw failure;
    }
    return tx.execute(status->{
      var fresh=caller.get();
      var card=csv.discoveryCard(fresh,u.challenge(),u,u.ordinal(),true);
      if(!before.equals(card)) throw stale();
      var previous=replay(fresh,body);
      if(previous!=null) return previous;
      checkDelivery(u,card,true);
      var verified=u.state()==CANDIDATE_AVAILABLE || u.state()==NO_MATCH?u.verify(query,proof,Instant.now()):null;
      if(verified!=null && !card.context().domain().equals(verified.at("/context/rowClassRef").asText())) throw invalid();
      var offer=verified==null?null:UUID.randomUUID();
      long next=position(u.challenge())+1;
      return append(fresh,u.practice(),u.version(),next,u.update(),offer,u.state(),body,u.receipt(offer,next),verified);
    });
  }

  static ObjectNode view(UUID challenge,int revision,int version,long position,boolean more,List<ObjectNode> columns) {
    return JSON.createObjectNode().put("contract","ouf.csv.discovery-view.v1").put("challengeId",challenge.toString())
        .put("revision",revision).put("practiceVersion",version).put("discoveryVersion",position)
        .put("hasMore",more).put("pollAfterSeconds",15).set("columns",JSON.valueToTree(columns));
  }

  public ObjectNode read(PrincipalContext actor,UUID challenge,long after) {
    require(after>=0,CsvDiscoveryDelivery.BAD);
    return tx.execute(status->{
      var card=csv.discoveryCard(actor,challenge,null,-1,true);
      var c=card.context();
      if(after>position(challenge)) throw stale();
      var entries=latest(challenge,-1,after);
      if(entries.isEmpty()) return null;
      var columns=new ArrayList<ObjectNode>();
      var inputs=inputs(card,entries.getFirst().ordinal(),true);
      long last=after;
      for(var entry:entries) {
        if(columns.size()==32) break;
        var state=entry.state();
        if(entry.version()!=c.version() || entry.update()!=null && !current(card,entry.update(),inputs,false)) state=STALE;
        columns.add(state.column(entry.ordinal(),entry.offer(),entry.verified(),Instant.now()));
        last=entry.position();
      }
      return view(challenge,c.revision(),c.version(),last,entries.size()>columns.size(),columns);
    });
  }

  public ObjectNode decide(PrincipalContext actor,UUID challenge,byte[] raw) {
    var decision=CsvDiscoveryDecision.parse(challenge,raw);
    return tx.execute(status->{
      var card=csv.discoveryCard(actor,challenge,null,decision.ordinal(),true);
      var c=card.context();
      var old=replay(actor,decision.body());
      if(old!=null) return old;
      if(decision.version()!=c.version() || !card.configuration().equals(decision.body().get("configurationHash").textValue())
          || position(challenge)!=decision.position()) throw stale();
      var entry=latest(challenge,decision.ordinal(),0).stream().findFirst().orElseThrow(CsvDiscoveryOffers::stale);
      if(entry.version()!=c.version() || !Objects.equals(entry.offer(),decision.offer()) || entry.update()==null
          || !current(card,entry.update(),inputs(card,decision.ordinal(),true),true)) throw stale();
      var verified=entry.verified();
      var state=decision.transition(entry.state(),verified!=null && verified.hasNonNull("published"));
      UUID request=null;
      if(decision.action()==CsvDiscoveryDecision.Action.REQUEST_OFFER) {
        if(!Instant.now().isBefore(CsvDiscoveryDelivery.expiry(verified.get("expiresAt"))))
          throw SourceApiConversation.conflict("ASSESS_RECEIPT_EXPIRED");
        request=plans.discovery(actor,c,decision.ordinal(),verified);
      }
      return append(actor,c.practice(),c.version(),decision.position()+1,entry.update(),entry.offer(),state,
          decision.body(),decision.receipt(state,request),null);
    });
  }
}
