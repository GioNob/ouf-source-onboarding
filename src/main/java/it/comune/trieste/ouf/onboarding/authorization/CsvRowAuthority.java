package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Only the local, active policy can attest a CSV service grant. No bearer delegation. */
@Component
@org.springframework.context.annotation.Fallback
final class CsvRowAuthority implements RowAuthority {
  private final JdbcClient db;
  private final ObjectProvider<AuthorizationPolicyRegistry> registry;
  private final CsvExecutionRule rule;
  private final String issuer,audience,revoker,revokeScope;

  CsvRowAuthority(JdbcClient db,ObjectProvider<AuthorizationPolicyRegistry> registry,CsvExecutionRule rule,
      @Value("${ouf.onboarding.row-control.issuer:}") String issuer,
      @Value("${ouf.onboarding.row-control.audience:}") String audience,
      @Value("${ouf.authorization.row-control.revocation-client:}") String revoker,
      @Value("${ouf.authorization.row-control.revocation-scope:}") String revokeScope) {
    this.db=db;
    this.registry=registry;
    this.rule=rule;
    this.issuer=issuer;
    this.audience=audience;
    this.revoker=revoker;
    this.revokeScope=revokeScope;
  }

  private PolicyBundle active(String tenant) {
    var policies=registry.getObject();
    var pointer=policies.active().orElseThrow(SecurityException::new);
    return rule.scoped(policies.load(pointer.bundleId(),pointer.version()),tenant);
  }

  // Who reads, also when no permission names it.
  PrincipalContext reader(String tenant,String reader) {
    return new PrincipalContext(reader,tenant,PrincipalContext.ActorType.SERVICE,reader,CsvExecutionRule.ID,issuer,audience,
        Set.of(CsvExecutionRule.READ));
  }

  private Grant member(PolicyBundle policy,String reader) {
    return policy.grants().stream().filter(g->g.grantId().startsWith(CsvExecutionRule.ID+":")
        && CsvExecutionRule.READ.equals(g.capabilityId()) && reader.equals(g.servicePrincipalId()))
        .findFirst().orElseThrow(SecurityException::new);
  }

  @Override public PrincipalContext periodicPrincipal(String tenant,String source,String ref,String reader) {
    var policy=active(tenant);
    var grant=member(policy,reader);
    return new PrincipalContext(reader,tenant,PrincipalContext.ActorType.SERVICE,reader,
        grant.grantId(),issuer,audience,Set.of(CsvExecutionRule.READ));
  }

  @Override public ReadProof read(PrincipalContext actor,String source,String ref) {
    String tenant=actor.tenantId();
    if(ref==null || ref.isBlank() || !actor.scopes().equals(Set.of(CsvExecutionRule.READ))
        || !db.sql("""
          select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
            join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id and c.status='CONFIRMED'
            where p.tenant_id=:t and p.source_id=:s and x.incident is null
              and (x.phase='APPROVED' and x.facts is null or x.facts::jsonb#>>'{scope,bundleRef}'=:ref)
              and ouf_onboarding.row_withdrawal_head(:t,:s)=0
              and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s)
              and not exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=:s and not allowed))
          """).param("t",tenant).param("s",source).param("ref",ref).query(Boolean.class).single())
      throw new SecurityException();
    var policy=active(tenant);
    var grant=member(policy,actor.servicePrincipalId());
    var resource=CsvExecutionRule.resource(tenant,source,CsvExecutionRule.READ);
    if(!AuthorizationPolicy.evaluate(policy,actor,resource,CsvExecutionRule.READ,"READ",Instant.now()).allowed())
      throw new SecurityException();
    return new ReadProof(grant.grantId(),policy.version(),grant.validUntil());
  }

  @Override public boolean revoked(PrincipalContext sender,Revocation event) {
    if(!revoker.equals(sender.servicePrincipalId()) || !sender.scopes().equals(Set.of(revokeScope))
        || !sender.tenantId().equals(event.tenant()) || revoker.equals(event.principal())) return false;
    var policy=active(event.tenant());
    var grant=member(policy,event.principal());
    return grant.grantId().equals(event.grant()) && policy.version()==event.revision()
        && !event.effectiveAt().isBefore(grant.validFrom()) && event.effectiveAt().isBefore(grant.validUntil())
        && db.sql("""
          select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
            where p.tenant_id=:t and p.source_id=:s)
          """).param("t",event.tenant()).param("s",event.sourceId()).query(Boolean.class).single();
  }

  @Override public boolean recovery(PrincipalContext actor,String source,UUID event,String recipient,
                                    long version,String decision,String reason) { return false; }
}
