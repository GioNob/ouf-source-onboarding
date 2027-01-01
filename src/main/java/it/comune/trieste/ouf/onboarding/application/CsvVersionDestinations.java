package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.HttpStatus;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name="ouf.onboarding.row-model.csv-version-enabled",havingValue="true")
final class CsvVersionDestinations {
  private final JdbcClient db;
  private final AuthorizationPolicyRegistry grants;

  CsvVersionDestinations(JdbcClient db,AuthorizationPolicyRegistry grants) {
    this.db=db;
    this.grants=grants;
  }

  boolean allowed(PrincipalContext actor,String source) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || !actor.scopes().containsAll(Set.of(READ,PREPARE)))
      return false;
    var resource=new ResourceContext("source",source,actor.tenantId(),null,Map.of("sourceRef",source));
    return grants.authorizeActive(actor,resource,READ,"READ",Instant.now()).allowed()
        && grants.authorizeActive(actor,resource,PREPARE,"COMMAND",Instant.now()).allowed();
  }

  boolean reviewer(PrincipalContext actor,String source) {
    var resource=new ResourceContext("source",source,actor.tenantId(),null,Map.of("sourceRef",source));
    return allowed(actor,source) && actor.scopes().contains(RowModelService.REVIEW)
        && grants.authorizeActive(actor,resource,RowModelService.REVIEW,"COMMAND",Instant.now()).allowed();
  }

  static final String LISTED=VisibilityStore.PUBLICATION+"""
      join ouf_onboarding.csv_review rv on rv.practice_id=p.practice_id and rv.challenge_id=x.challenge_id
      left join ouf_onboarding.csv_comparison j on j.practice_id=p.practice_id and j.revision=rv.revision
        and j.tenant_id=p.tenant_id and j.source_id=p.source_id
      join ouf_onboarding.row_lot_outcome o on o.receipt_id=x.receipt_id and o.bundle_ref=b.bundle_ref
      join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id and a.tenant_id=p.tenant_id
      where p.tenant_id=:t and p.issuer=:i and p.subject_id=:u and s.owner_ref=p.subject_id
        and s.source_kind='INTERNAL_MANAGED' and s.acquisition_mode='MANAGED'
        and s.metadata->>'managedTenantId'=p.tenant_id and v.source_id=p.source_id
        and cast(p.source_document as jsonb)->>'mode'='CSV'
        and not exists(select from ouf_onboarding.csv_visibility z where z.tenant_id=p.tenant_id
          and z.source_id=p.source_id and (z.journal->'state'->>'withdrawn')='true')
      """+VisibilityStore.ACTIVE;
  static List<UUID> publishedReferences(JdbcClient db,PrincipalContext actor) {
    return db.sql("select p.practice_id "+LISTED+" order by p.practice_id")
        .param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId()).query(UUID.class).list();
  }

  static boolean publishedReference(JdbcClient db,PrincipalContext actor,UUID practice) {
    return db.sql("select exists(select 1 "+LISTED+" and p.practice_id=:p)")
        .param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId())
        .param("p",practice).query(Boolean.class).single();
  }

  private static final String OWNED=LISTED+" and j.practice_id is not null ";

  record Entry(String source,ObjectNode item) {}

  /**
   * Older lists have only a name and a reason. Versioned lists include the exact REPLACE selector and
   * since when the current version is visible, and how many of its rows are. The kept ones are visible too.
   */
  ArrayNode list(PrincipalContext actor) {
    var out=JSON.createArrayNode();
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || !actor.scopes().contains(PREPARE)) return out;
    for(var entry:entries(actor,"",Integer.MAX_VALUE)) if(allowed(actor,entry.source())) out.add(entry.item());
    return out;
  }

  /** Stop when the projected UTF-8 envelope would overflow, even for a very large private list. */
  ArrayNode chat(PrincipalContext actor) {
    var out=JSON.createArrayNode();
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || !actor.scopes().contains(PREPARE)) return out;
    String after="";
    long bytes=2;
    while(true) {
      var chunk=entries(actor,after,100);
      for(var entry:chunk) {
        after=entry.source();
        if(!allowed(actor,after)) continue;
        var item=CodelistChatProjection.destination(entry.item());
        bytes+=size(item)+(out.isEmpty()?0:1);
        if(bytes>65536) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","ROW_SIZE");
        out.add(item);
      }
      if(chunk.size()<100) return out;
    }
  }

  List<Entry> entries(PrincipalContext actor,String after,int limit) {
    return db.sql("""
        select p.source_id,p.practice_id,b.bundle_ref,a.display_name,coalesce(x.visible_at,o.created_at),
          (o.artifact::jsonb->>'represented')::bigint+(j.checkpoint::jsonb#>>'{result,counts,kept}')::bigint,
          j.practice_id is null
        """+LISTED+" and p.source_id>:after order by p.source_id limit :limit")
        .param("after",after).param("limit",limit)
        .param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId())
        .query((r,i)->{
          var item=JSON.createObjectNode().put("name",Objects.toString(r.getString(4),"Pubblicazione"));
          String source=r.getString(1);
          if(r.getBoolean(7)) return new Entry(source,item.put("reasonCode","CSV_BEFORE_VERSIONS"));
          item.putObject("destination").put("mode","REPLACE").put("sourceId",source)
              .put("basePracticeRef",r.getString(2)).put("basePublicationRef",r.getString(3));
          item.put("visibleSince",r.getTimestamp(5).toInstant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString())
              .put("visibleRows",r.getLong(6));
          return new Entry(source,item);
        }).list();
  }

  /** Recheck a selection with the generation freshly attested by UDP for this publication. */
  CsvIdentityPlan.Base current(PrincipalContext actor,JsonNode destination,UUID verifiedGeneration) {
    CsvComparison.SCHEMA.part("destination",destination);
    String source=destination.required("sourceId").asText();
    if(!allowed(actor,source)) throw new SecurityException();
    return base(new CsvVersions.Owner(actor.tenantId(),actor.issuer(),actor.subjectId()),destination)
        .map(b->new CsvIdentityPlan.Base(b.model(),b.start(),b.outcome(),verifiedGeneration.toString(),b.decisionId()))
        .orElseThrow(()->SourceApiConversation.conflict("CSV_BASE_CHANGED"));
  }

  /** The practice holds a share lock on the source. Never use the opening selector as evidence of today's head. */
  Optional<CsvIdentityPlan.Base> latest(CsvVersions.Owner owner,String source) {
    // UDP can already have moved the head, even before its receipt reaches Onboarding.
    if (db.sql("""
        select exists(select from ouf_onboarding.csv_execution x
          join ouf_onboarding.csv_practice p using(practice_id)
          where p.tenant_id=:t and p.source_id=:s and
            (x.phase in ('EXECUTING','PROMOTING') and
              (x.incident is null or x.incident not in ('BASE_CHANGED','SUPERSEDED',:rejected))
              or x.observed_head is not null and x.visible_head is null))
        """).param("t",owner.tenant()).param("s",source)
        .param("rejected",RowCsvExecution.OUTCOME_ERRORS.keySet()).query(Boolean.class).single())
      throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_PROMOTION_PENDING","CSV_PROMOTION_PENDING");
    return db.sql("select p.practice_id,b.bundle_ref "+OWNED+" and p.source_id=:s")
        .param("t",owner.tenant()).param("i",owner.issuer()).param("u",owner.subject()).param("s",source)
        .query((r,i)->JSON.createObjectNode().put("mode","REPLACE").put("sourceId",source)
            .put("basePracticeRef",r.getString(1)).put("basePublicationRef",r.getString(2)))
        .optional().flatMap(destination->base(owner,destination));
  }

  /** Historical predecessor only for the already promoted replacement, never as a new destination. */
  static Optional<CsvIdentityPlan.Base> referenceBase(JdbcClient db,CsvVersions.Owner owner,UUID current,JsonNode destination) {
    return db.sql("select b.approved_model,j.opening,o.artifact,d.decision_id "+VisibilityStore.PUBLICATION+"""
        join ouf_onboarding.csv_review rv on rv.practice_id=p.practice_id and rv.challenge_id=x.challenge_id
        join ouf_onboarding.csv_comparison j on j.practice_id=p.practice_id and j.revision=rv.revision
        join ouf_onboarding.row_lot_outcome o on o.receipt_id=x.receipt_id and o.bundle_ref=b.bundle_ref
        join ouf_onboarding.csv_practice newer on newer.base_practice=p.practice_id and newer.source_id=p.source_id
        join ouf_onboarding.onboarding_version head on head.onboarding_version_id=newer.practice_id
        where newer.practice_id=:current and head.state in ('ACTIVE','SUPERSEDED') and newer.tenant_id=p.tenant_id
          and newer.issuer=p.issuer and newer.subject_id=p.subject_id
          and p.tenant_id=:t and p.issuer=:i and p.subject_id=:u and p.practice_id=:p
          and v.state='SUPERSEDED' and not c.active and b.bundle_ref=:bundle and x.phase='VISIBLE'
        """).param("current",current).param("t",owner.tenant()).param("i",owner.issuer()).param("u",owner.subject())
        .param("p",CsvHuman.id(destination.required("basePracticeRef").asText())).param("bundle",destination.required("basePublicationRef").asText())
        .query((r,i)->new CsvIdentityPlan.Base(parseFile(r.getString(1)),parseFile(r.getString(2)),
            parseFile(r.getString(3)),null,r.getString(4))).optional();
  }

  /** The current version of a list of this owner, without its generation. The caller authorizes the operation. */
  Optional<CsvIdentityPlan.Base> base(CsvVersions.Owner owner,JsonNode destination) {
    CsvComparison.SCHEMA.part("destination",destination);
    String source=destination.required("sourceId").asText();
    var base=db.sql("select b.approved_model,j.opening,o.artifact,d.decision_id "+OWNED+"""
         and p.source_id=:s and p.practice_id=:p and b.bundle_ref=:b
        """).param("t",owner.tenant()).param("i",owner.issuer()).param("u",owner.subject())
        .param("s",source).param("p",UUID.fromString(destination.required("basePracticeRef").asText()))
        .param("b",destination.required("basePublicationRef").asText())
        .query((r,i)->new CsvIdentityPlan.Base(parseFile(r.getString(1)),parseFile(r.getString(2)),
            parseFile(r.getString(3)),null,r.getString(4)))
        .optional();
    base.ifPresent(b->b.continuity(destination));
    return base;
  }
}
