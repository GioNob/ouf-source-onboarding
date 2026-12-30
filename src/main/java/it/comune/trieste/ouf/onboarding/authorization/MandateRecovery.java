package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Scoped index only. The registry remains the sole writer and checks current rights again. */
@Service
@ConditionalOnProperty(name="ouf.authorization.analysis-mandate.enabled",havingValue="true")
@ConditionalOnProperty(name="ouf.authorization.analysis-mandate.mode",havingValue="LOCAL")
public class MandateRecovery {
  private final AnalysisMandateSettings settings;
  private final MandateIam iam;
  private final JdbcClient db;
  private final AnalysisMandateRegistry registry;

  MandateRecovery(AnalysisMandateSettings settings, MandateIam iam, JdbcClient db, AnalysisMandateRegistry registry) {
    this.settings = settings;
    this.iam = iam;
    this.db = db;
    this.registry = registry;
  }

  public record Item(UUID id, long generation, long version, UUID assetId, UUID profileId, long expiresAtMs) {}
  public record Page(List<Item> items, boolean truncated, boolean canWrite) {}

  boolean operator(PrincipalContext principal, String token) {
    var local = settings.local();
    if (principal.actorType() != PrincipalContext.ActorType.HUMAN || !principal.issuer().equals(settings.issuer())
        || !principal.tenantId().equals(local.tenant())) throw new SecurityException();
    if (!principal.scopes().contains(local.revokeScope())) return false;
    var auth = iam.authenticate("Bearer " + token);
    if (!settings.thsClient().equals(auth.client()) || !principal.subjectId().equals(auth.person().subject())
        || !principal.tenantId().equals(auth.person().tenant()) || auth.expiresAtMs() <= System.currentTimeMillis())
      throw new SecurityException();
    return auth.scopes().contains(local.revokeScope()) && auth.person().roles().contains(local.operatorRole());
  }

  private static final String ACTIVE = """
      select mandate_ref, generation, version, %s as asset_id, profile_id, expires_at_ms
      from ouf_authorization.%s
      where installation=:installation and issuer=:issuer and tenant=:tenant and mcp_workload=:workload
        and state='ACTIVE' and expires_at_ms > extract(epoch from statement_timestamp()) * 1000
        and (:operator or subject_id=:subject)
        and (cast(:after as uuid) is null or (expires_at_ms,mandate_ref)>(:expiry,cast(:after as uuid)))
      """;
  private static final String INDEX = ACTIVE.formatted("asset_id","analysis_mandate") + " union all "
      + ACTIVE.formatted("asset_id","analysis_mandate_file_unit") + " union all "
      + ACTIVE.formatted("null::uuid","analysis_mandate_api") + " order by expires_at_ms, mandate_ref limit 51";

  public Page list(PrincipalContext principal, String token) {
    boolean operator = operator(principal, token);
    return index(principal.subjectId(),operator,null,0);
  }

  /** No identity, analysis or conversation supplied by the caller. The cursor is only a seek key. */
  public record Cursor(UUID after, long expiry) {}

  public Page mine(String bearer, Cursor cursor) {
    if (bearer==null || cursor.expiry()<0 || (cursor.after()==null)!=(cursor.expiry()==0))
      throw new SecurityException();
    var auth=iam.authenticate(bearer);
    if (!settings.local().planClient().equals(auth.client()) ||
        !settings.local().tenant().equals(auth.person().tenant()) ||
        !AnalysisMandate.identity(auth.person().subject()) || auth.expiresAtMs()<=System.currentTimeMillis())
      throw new SecurityException();
    return index(auth.person().subject(),false,cursor.after(),cursor.expiry());
  }

  private Page index(String subject,boolean operator,UUID after,long expiry) {
    var items = db.sql(INDEX).param("installation",settings.installation()).param("issuer",settings.issuer())
        .param("tenant",settings.local().tenant()).param("workload",settings.mcpWorkload())
        .param("operator",operator).param("subject",subject)
        .param("after",after,java.sql.Types.OTHER).param("expiry",expiry)
        .query((r,i) -> new Item(r.getObject("mandate_ref", UUID.class),r.getLong("generation"),r.getLong("version"),
            r.getObject("asset_id", UUID.class),r.getObject("profile_id", UUID.class),r.getLong("expires_at_ms"))).list();
    return new Page(items.stream().limit(50).toList(),items.size()>50,operator);
  }

  public void revoke(PrincipalContext principal, String token, UUID id, long generation, long version) {
    if (!operator(principal, token)) throw new SecurityException();
    registry.revoke(new AnalysisMandate.Revoke(id.toString(),generation,version,UUID.randomUUID().toString()),
        "Bearer " + token);
  }
}
