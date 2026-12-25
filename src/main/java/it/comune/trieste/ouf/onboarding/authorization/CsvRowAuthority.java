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
    // The grant is the one of the revision named by the event. Policies are immutable, so a policy activated in the
    // meantime, even without this grant, can neither refuse the revocation nor its repetition.
    boolean issued=db.sql("select bundle_id from ouf_authorization.policy_bundle where version=:v")
        .param("v",event.revision()).query(String.class).list().stream()
        .flatMap(id->stored(event.tenant(),id,event.revision()))
        .anyMatch(g->g.grantId().equals(event.grant()) && CsvExecutionRule.READ.equals(g.capabilityId())
            && event.principal().equals(g.servicePrincipalId())
            && !event.effectiveAt().isBefore(g.validFrom()) && event.effectiveAt().isBefore(g.validUntil()));
    return issued && db.sql("""
          select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
            where p.tenant_id=:t and p.source_id=:s)
          """).param("t",event.tenant()).param("s",event.sourceId()).query(Boolean.class).single();
  }

  /** The grants of one stored policy. One that cannot be read proves nothing, and does not hide the others. */
  private java.util.stream.Stream<Grant> stored(String tenant,String bundle,long version) {
    try { return rule.view(tenant,registry.getObject().load(bundle,version)).stream(); }
    catch(IllegalStateException unreadable) { return java.util.stream.Stream.empty(); }
  }

  @Override public boolean recovery(PrincipalContext actor,String source,UUID event,String recipient,
                                    long version,String decision,String reason) { return false; }
}
