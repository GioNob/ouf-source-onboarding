package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Only the local, active policy can attest a CSV service grant. No bearer delegation. */
@Component
@org.springframework.context.annotation.Fallback
final class CsvRowAuthority implements RowAuthority {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(CsvRowAuthority.class);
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
              and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s
                and (closes or principal=:p))
              and not exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=:s and not allowed))
          """).param("t",tenant).param("s",source).param("p",actor.servicePrincipalId()).param("ref",ref).query(Boolean.class).single())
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
    if(!db.sql("""
          select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
            where p.tenant_id=:t and p.source_id=:s)
          """).param("t",event.tenant()).param("s",event.sourceId()).query(Boolean.class).single()) return false;
    // The grant is the one of the revision named by the event. Policies are immutable, so a policy activated in the
    // meantime, even without this grant, can neither refuse the revocation nor its repetition.
    boolean named=false;
    var unreadable=new ArrayList<String>();
    for(String bundle:db.sql("select bundle_id from ouf_authorization.policy_bundle where version=:v order by bundle_id")
        .param("v",event.revision()).query(String.class).list()) {
      List<Grant> grants;
      try { grants=rule.view(event.tenant(),registry.getObject().load(bundle,event.revision())); }
      catch(IllegalStateException damaged) {
        unreadable.add(bundle);
        continue;
      }
      for(var g:grants) if(names(g,event)) {
        if(!event.effectiveAt().isBefore(g.validFrom()) && event.effectiveAt().isBefore(g.validUntil())) return true;
        named=true;
      }
    }
    if(named || unreadable.isEmpty()) return false;
    // The policy in force can name the same permission: its revocation needs nothing else. The configuration of this
    // process proves nothing, because during a rotation two processes may have two.
    boolean reader=false;
    try { reader=today(event.tenant()).stream().anyMatch(g->names(g,event)); }
    catch(IllegalStateException damaged) { reader=false; } // Neither can be read: it is a wait.
    LOG.warn("CSV_REVOCATION_POLICY_UNREADABLE version={} bundles={} outcome={} action=RESTORE_POLICY_BUNDLE",
        event.revision(),unreadable,reader?"REVOKED":"WAITING");
    if(reader) return true;
    // Not a reader of today, but it must not come back. The sender repeats the event until the policy can be read.
    throw unverified();
  }

  /**
   * <pre>
   *   revoked client                                     effect of the event, fixed when it is recorded
   *   named by the active policy-----------------------> the source ends, a new approval is needed
   *   nobody has read in its role after it-------------> the same: it is still the last reader
   *   replaced, revoked from a later moment------------> only that client is out, the source goes on
   *   replaced, revoked from that moment or before-----> the source ends: it was reading when already revoked
   *   replaced, nobody knows when----------------------> the source ends
   *   the active policy cannot be read-----------------> none yet: the sender repeats the event
   * </pre>
   * The caller holds the active policy and the source. Only the policies decide, never the configuration of this
   * process: while the reader changes, two processes may have two.
   */
  boolean closes(Revocation event) {
    List<Grant> today;
    try { today=today(event.tenant()); }
    catch(IllegalStateException damaged) {
      // Nobody can read under this policy: the sender repeats the event.
      LOG.warn("CSV_REVOCATION_POLICY_UNREADABLE outcome=WAITING action=RESTORE_POLICY_BUNDLE");
      throw unverified();
    }
    if(reads(today,event.principal())) return true;
    return replacedAt(event).map(at->!event.effectiveAt().isAfter(at)).orElse(true);
  }

  private List<Grant> today(String tenant) {
    var policies=registry.getObject();
    var pointer=policies.active().orElseThrow(SecurityException::new);
    return rule.view(tenant,policies.load(pointer.bundleId(),pointer.version()));
  }

  private static boolean reads(List<Grant> grants,String client) {
    return grants.stream().anyMatch(g->CsvExecutionRule.READ.equals(g.capabilityId()) && client.equals(g.servicePrincipalId()));
  }

  /**
   * When the policies in force stopped naming the client, by the clock of the database.
   * Empty: not known, or nobody has taken its place, whatever the slot.
   */
  private Optional<Instant> replacedAt(Revocation event) {
    record Activation(String bundle,long version,Instant at) {}
    String prefix=rule.prefix(event.tenant());
    var role=MappingReader.ofGrant(prefix,event.grant());
    Instant since=null;
    boolean successor=false;
    for(var each:db.sql("select bundle_id,version,activated_at from ouf_authorization.policy_activation order by activation desc")
        .query((r,i)->new Activation(r.getString(1),r.getLong(2),r.getTimestamp(3).toInstant())).list()) {
      List<Grant> grants;
      try { grants=rule.view(event.tenant(),registry.getObject().load(each.bundle(),each.version())); }
      catch(IllegalStateException damaged) {
        if(successor) return Optional.of(since); // It may have been the reader.
        // Either this client or another was the last reader. The rule is withdrawn: nobody reads while the sender waits.
        LOG.warn("CSV_REVOCATION_POLICY_UNREADABLE version={} bundles=[{}] outcome=WAITING action=RESTORE_POLICY_BUNDLE",
            each.version(),each.bundle());
        throw unverified();
      }
      if(reads(grants,event.principal())) return successor?Optional.of(since):Optional.empty();
      successor|=!role.readers(prefix,grants).isEmpty();
      since=each.at();
    }
    return Optional.empty();
  }

  private static DomainFailure unverified() {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_REVOCATION_UNVERIFIED","La revoca non è ancora verificabile",
        Map.of("retryable",true,"retryAfter",60));
  }

  private static boolean names(Grant g,Revocation event) {
    return g.grantId().equals(event.grant()) && CsvExecutionRule.READ.equals(g.capabilityId())
        && event.principal().equals(g.servicePrincipalId());
  }

  @Override public boolean recovery(PrincipalContext actor,String source,UUID event,String recipient,
                                    long version,String decision,String reason) { return false; }
}
