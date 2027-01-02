package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Read again before and after every exchange. The person was authorized when the comparison was asked for and will be
 * again on the card: here only what may have been withdrawn in the meantime. UDP checks the objects of every page.
 */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-model.csv-version-enabled",havingValue="true")
final class CsvVersionAuthority implements CsvComparisons.Authority {
  private final JdbcClient db;

  private final CsvVersionDestinations destinations;

  CsvVersionAuthority(JdbcClient db,CsvVersionDestinations destinations) {
    this.db=db;
    this.destinations=destinations;
  }

  @Override public void check(JsonNode opening,JsonNode pageRequest) {
    if(!db.sql("""
        select exists(select from ouf_onboarding.csv_practice p
          join ouf_onboarding.source s on s.source_id=p.source_id and s.status<>'DISABLED' and s.owner_ref=p.subject_id
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state in ('DRAFT','ACTIVE','SUPERSEDED')
          where p.practice_id=:p and p.tenant_id=:t and p.source_id=:s and p.opening is not null
            and p.source_document::jsonb#>>'{observed,fileHash}'=:file
            and ouf_onboarding.row_withdrawal_head(p.tenant_id,p.source_id)=0
            and not exists(select from ouf_authorization.row_iam_revocation r
              where r.tenant_id=p.tenant_id and r.source_id=p.source_id and r.closes)
            and not exists(select from ouf_onboarding.row_control_event e
              where e.tenant_id=p.tenant_id and e.source_id=p.source_id and not e.allowed))
        """).param("p",UUID.fromString(opening.required("practiceRef").asText()))
        .param("t",opening.required("tenant").asText()).param("s",opening.required("sourceId").asText())
        .param("file",opening.required("fileHash").asText()).query(Boolean.class).single()) throw new SecurityException();
  }

  @Override public boolean permits(it.comune.trieste.ouf.authorization.PrincipalContext actor,
                                   CsvComparisons.Key key,CsvComparisons.Renewal renewal) {
    return current(actor,key);
  }

  @Override public void reviewer(CsvHuman.Reviewer person,CsvComparisons.Key key) {
    person.active();
    if(!current(person.actor(),key)) throw new SecurityException();
  }

  private boolean current(it.comune.trieste.ouf.authorization.PrincipalContext actor,CsvComparisons.Key key) {
    return actor.servicePrincipalId()==null && db.sql("""
        select p.source_id from ouf_onboarding.csv_practice p
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='DRAFT'
          join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
          where p.practice_id=:p and p.tenant_id=:t and p.issuer=:i and p.subject_id=:u
            and t.revision=:r and t.phase in ('PASS','IN_REVIEW')
        """).param("p",key.practice()).param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId())
        .param("r",key.revision()).query(String.class).optional().filter(source->destinations.reviewer(actor,source)).isPresent();
  }

  @Override public JsonNode correspondences(CsvComparisons.Key key,CsvIdentityPlan.Base base,JsonNode model) {
    return db.sql("""
        select d.evidence,d.decision_ref,n.codelist_proposals from ouf_onboarding.csv_rename_decision d
          join ouf_onboarding.csv_practice p using(practice_id,tenant_id,issuer,subject_id)
          join ouf_onboarding.csv_revision n on n.practice_id=d.practice_id and n.revision=d.revision
          where d.practice_id=:p and d.revision=:r and p.source_id=:s and p.tenant_id=:t
        """).param("p",key.practice()).param("r",key.revision()).param("s",base.start().get("sourceId").asText())
        .param("t",base.start().get("tenant").asText()).query((r,i)->{
          var e=parseFile(r.getString(1));
          var lists=r.getString(3)==null?null:parseFile(r.getString(3));
          // The decision precedes the verification of the lists: compare what the person chose.
          require(matches(e,base) && hash(CodelistPractice.unverified(RowDraft.basis(model),lists))
              .equals(e.path("nextHash").asText()),"CSV_DRIFT");
          var changes=changes(base.model(),model,e.required("pairs"),r.getObject(2,UUID.class));
          require(changes.equals(e.get("changes")),"CSV_RENAME");
          return (JsonNode)changes;
        }).optional().orElseGet(JSON::createArrayNode);
  }

  private static boolean matches(JsonNode proof,CsvIdentityPlan.Base base) {
    return hash(base.model()).equals(proof.path("baseHash").asText())
        && base.start().required("practiceRef").equals(proof.at("/destination/basePracticeRef"))
        && base.outcome().requiredAt("/lot/scope/bundleRef").equals(proof.at("/destination/basePublicationRef"));
  }

  static com.fasterxml.jackson.databind.node.ArrayNode changes(JsonNode before,JsonNode after,JsonNode pairs,UUID decision) {
    var changes=JSON.createArrayNode();
    for(var pair:pairs) {
      var from=before.at("/source/projection/header").path(pair.required("fromOrdinal").intValue()).asText("");
      var to=after.at("/source/projection/header").path(pair.required("toOrdinal").intValue()).asText("");
      require(!from.isEmpty() && !to.isEmpty() && from.codePointCount(0,from.length())<=256
          && to.codePointCount(0,to.length())<=256 && !from.equals(to),"CSV_RENAME");
      changes.addObject().put("kind","RENAME").put("from",from).put("to",to).put("decisionRef",decision.toString());
    }
    return changes;
  }
}
