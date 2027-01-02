package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Only role grants of the active periodic policy may stand for the service that reads the publication. */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class PeriodicRowAuthority extends PolicyRowAuthority {
  PeriodicRowAuthority(JdbcClient db,ObjectProvider<AuthorizationPolicyRegistry> registry,
      @Value("${ouf.onboarding.row-control.issuer:}") String issuer,
      @Value("${ouf.onboarding.row-control.audience:}") String audience,
      @Value("${ouf.authorization.row-control.revocation-client:}") String revoker,
      @Value("${ouf.authorization.row-control.revocation-scope:}") String revokeScope) {
    super(db,registry,issuer,audience,revoker,revokeScope);
  }

  static String namespace(String tenant) { return "periodic-v1:"+tenant+":"; }
  @Override String prefix(String tenant) { return namespace(tenant); }

  static List<Grant> members(String tenant,PolicyBundle policy,MappingReader role) {
    return role.readers(namespace(tenant),policy.grants()).stream()
        .filter(g->tenant.equals(g.tenantId()) && CsvExecutionRule.READ.equals(g.capabilityId())
            && g.servicePrincipalId()!=null && !g.servicePrincipalId().isBlank()
            && (g.constraints()==null || "ALLOW".equals(g.constraints().effect()))).toList();
  }

  @Override List<Grant> view(String tenant,PolicyBundle policy) {
    return Arrays.stream(MappingReader.values()).flatMap(role->members(tenant,policy,role).stream()).toList();
  }

  static Grant member(String tenant,PolicyBundle policy,String client,Instant now) {
    var matches=Arrays.stream(MappingReader.values()).flatMap(role->members(tenant,policy,role).stream())
        .filter(g->g.servicePrincipalId().equals(client) && !now.isBefore(g.validFrom()) && now.isBefore(g.validUntil())).toList();
    if (matches.size()!=1) throw new SecurityException();
    return matches.getFirst();
  }

  static MappingReader role(String tenant,PolicyBundle policy,String client) {
    return MappingReader.ofGrant(namespace(tenant),member(tenant,policy,client,Instant.now()).grantId());
  }

  @Override boolean successor(Revocation event,PolicyBundle policy,Grant grant,Instant at) {
    var actor=new PrincipalContext(grant.servicePrincipalId(),event.tenant(),PrincipalContext.ActorType.SERVICE,
        grant.servicePrincipalId(),grant.grantId(),issuer,audience,Set.of(CsvExecutionRule.READ));
    var resource=new ResourceContext("published-configuration",event.sourceId(),event.tenant(),null,
        Map.of("module","ONBOARDING","sourceRef",event.sourceId()));
    var single=new PolicyBundle(policy.bundleId(),policy.version(),policy.publishedAt(),policy.capabilities(),List.of(grant));
    return AuthorizationPolicy.evaluate(single,actor,resource,CsvExecutionRule.READ,"READ",at).allowed()
        && AuthorizationPolicy.evaluate(policy,actor,resource,CsvExecutionRule.READ,"READ",at).allowed();
  }

  @Override boolean owns(Revocation event) {
    return db.sql("""
        select exists(select from ouf_onboarding.row_periodic_preflight where tenant_id=:t and source_id=:s)
        """).param("t",event.tenant()).param("s",event.sourceId()).query(Boolean.class).single();
  }

  @Override public PrincipalContext periodicPrincipal(String tenant,String source,String ref,String reader) {
    var grant=member(tenant,registry.getObject().periodicPolicy(),reader,Instant.now());
    if (issuer.isBlank() || audience.isBlank()) throw AuthorizationPolicyRegistry.unavailable();
    return new PrincipalContext(reader,tenant,PrincipalContext.ActorType.SERVICE,reader,grant.grantId(),issuer,audience,
        Set.of(CsvExecutionRule.READ));
  }

  @Override public ReadProof read(PrincipalContext actor,String source,String ref) {
    String tenant=actor.tenantId(),client=actor.servicePrincipalId();
    if (actor.actorType()!=PrincipalContext.ActorType.SERVICE || !actor.scopes().equals(Set.of(CsvExecutionRule.READ))
        || revoker.equals(client)) throw new SecurityException();
    var consent=db.sql("""
            select consent_until from ouf_onboarding.row_periodic_lifecycle
              where tenant_id=:t and source_id=:s and bundle_ref=:r and state in ('ACTIVE','WAITING')
                and not exists(select from ouf_authorization.row_iam_revocation
                  where tenant_id=:t and source_id=:s and (closes or principal=:client))
            """).param("t",tenant).param("s",source).param("r",ref).param("client",client)
        .query((r,i)->Optional.ofNullable(r.getTimestamp(1)).map(java.sql.Timestamp::toInstant))
        .optional().orElseThrow(SecurityException::new);
    var policy=registry.getObject().periodicPolicy();
    var now=Instant.now();
    var grant=member(tenant,policy,client,now);
    // The registry evaluates all denials under the source lock, then verifies this exact grant separately.
    return proof(policy,grant,actor,now,consent.orElse(null));
  }
}
