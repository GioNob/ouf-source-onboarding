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
final class CsvRowAuthority extends PolicyRowAuthority {
  private final CsvExecutionRule rule;

  CsvRowAuthority(JdbcClient db,ObjectProvider<AuthorizationPolicyRegistry> registry,CsvExecutionRule rule,
      @Value("${ouf.onboarding.row-control.issuer:}") String issuer,
      @Value("${ouf.onboarding.row-control.audience:}") String audience,
      @Value("${ouf.authorization.row-control.revocation-client:}") String revoker,
      @Value("${ouf.authorization.row-control.revocation-scope:}") String revokeScope) {
    super(db,registry,issuer,audience,revoker,revokeScope);
    this.rule=rule;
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
    return read(actor,source,ref,null);
  }

  ReadProof read(PrincipalContext actor,String source,String ref,UUID practice) {
    String tenant=actor.tenantId();
    if(ref==null || ref.isBlank() || !actor.scopes().equals(Set.of(CsvExecutionRule.READ))) throw new SecurityException();
    var consent=db.sql("""
          select d.consent_until from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
            join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id and c.status='CONFIRMED'
            join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
            where p.tenant_id=:t and p.source_id=:s and x.incident is null
              and c.source_id=p.source_id and c.onboarding_version_id=x.practice_id and d.onboarding_version_id=x.practice_id
              and (cast(:practice as uuid) is null and x.facts::jsonb#>>'{scope,bundleRef}'=:ref
                or x.practice_id=:practice and x.phase='APPROVED' and x.facts is null)
              and ouf_onboarding.row_withdrawal_head(:t,:s)=0
              and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s
                and (closes or principal=:p))
              and not exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=:s and not allowed)
          """).param("t",tenant).param("s",source).param("p",actor.servicePrincipalId()).param("ref",ref)
        .param("practice",practice,java.sql.Types.OTHER)
        .query((r,i)->Optional.ofNullable(r.getTimestamp(1)).map(java.sql.Timestamp::toInstant))
        .optional().orElseThrow(SecurityException::new);
    var policy=active(tenant);
    var grant=member(policy,actor.servicePrincipalId());
    var resource=CsvExecutionRule.resource(tenant,source,CsvExecutionRule.READ);
    var now=Instant.now();
    var result=AuthorizationPolicy.evaluateWithGrants(policy,actor,resource,CsvExecutionRule.READ,"READ",now);
    if(!result.applicableGrants().contains(grant)) throw new SecurityException();
    return proof(policy,grant,actor,now,consent.orElse(null)).bounded(now,result.nextChange());
  }

  @Override String prefix(String tenant) { return rule.prefix(tenant); }
  @Override List<Grant> view(String tenant,PolicyBundle policy) { return rule.view(tenant,policy); }
  @Override boolean owns(Revocation event) {
    return db.sql("""
        select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
          where p.tenant_id=:t and p.source_id=:s)
        """).param("t",event.tenant()).param("s",event.sourceId()).query(Boolean.class).single();
  }
}
