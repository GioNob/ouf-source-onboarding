package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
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

  CsvVersionAuthority(JdbcClient db) { this.db=db; }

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

  /** The columns that a person says are the same are not asked for yet: without that answer the key changes. */
  @Override public boolean rename(CsvIdentityPlan.Base base,JsonNode correspondence) { return false; }
}
