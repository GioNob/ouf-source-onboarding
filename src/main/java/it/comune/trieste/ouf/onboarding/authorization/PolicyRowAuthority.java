package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The same activation history and replacement boundary for both families of mapping readers. */
abstract class PolicyRowAuthority implements RowAuthority {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(PolicyRowAuthority.class);
  final JdbcClient db;
  final ObjectProvider<AuthorizationPolicyRegistry> registry;
  final String issuer,audience,revoker,revokeScope;

  PolicyRowAuthority(JdbcClient db,ObjectProvider<AuthorizationPolicyRegistry> registry,String issuer,String audience,
                     String revoker,String revokeScope) {
    this.db=db;
    this.registry=registry;
    this.issuer=issuer;
    this.audience=audience;
    this.revoker=revoker;
    this.revokeScope=revokeScope;
  }

  static ReadProof proof(PolicyBundle policy,Grant grant,PrincipalContext actor,Instant now,Instant consent) {
    var end=grant.validUntil();
    var constraints=grant.constraints();
    if(constraints!=null && constraints.maxAuthenticationAgeSeconds()!=null) {
      if(actor.claims()==null || actor.claims().authenticatedAt()==null) throw new SecurityException();
      var auth=actor.claims().authenticatedAt().plusSeconds(constraints.maxAuthenticationAgeSeconds());
      if(auth.isBefore(end)) end=auth;
    }
    var proof=new ReadProof(grant.grantId(),policy.version(),end).bounded(now,consent);
    if(now.isBefore(grant.validFrom()) || !now.isBefore(proof.expiresAt())) throw new SecurityException();
    return proof;
  }

  abstract String prefix(String tenant);
  abstract List<Grant> view(String tenant,PolicyBundle policy);
  abstract boolean owns(Revocation event);
  boolean successor(Revocation event,PolicyBundle policy,Grant grant,Instant at) { return true; }

  @Override public boolean revoked(PrincipalContext sender,Revocation event) {
    if(revoker.isBlank() || revokeScope.isBlank() || !revoker.equals(sender.servicePrincipalId())
        || !sender.scopes().equals(Set.of(revokeScope)) || !sender.tenantId().equals(event.tenant())
        || revoker.equals(event.principal()) || !owns(event)) return false;
    // The grant is the one of the revision named by the event. Policies are immutable, so a policy activated in the
    // meantime, even without this grant, can neither refuse the revocation nor its repetition.
    boolean named=false;
    var unreadable=new ArrayList<String>();
    for(String bundle:db.sql("select bundle_id from ouf_authorization.policy_bundle where version=:v order by bundle_id")
        .param("v",event.revision()).query(String.class).list()) {
      List<Grant> grants;
      try { grants=view(event.tenant(),registry.getObject().load(bundle,event.revision())); }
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
    LOG.warn("ROW_REVOCATION_POLICY_UNREADABLE version={} bundles={} outcome={} action=RESTORE_POLICY_BUNDLE",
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
  public boolean closes(Revocation event) {
    List<Grant> today;
    try { today=today(event.tenant()); }
    catch(IllegalStateException damaged) {
      // Nobody can read under this policy: the sender repeats the event.
      LOG.warn("ROW_REVOCATION_POLICY_UNREADABLE outcome=WAITING action=RESTORE_POLICY_BUNDLE");
      throw unverified();
    }
    if(reads(today,event.principal())) return true;
    return replacedAt(event).map(at->!event.effectiveAt().isAfter(at)).orElse(true);
  }

  private List<Grant> today(String tenant) {
    var policies=registry.getObject();
    var pointer=policies.active().orElseThrow(PolicyRowAuthority::unverified);
    return view(tenant,policies.load(pointer.bundleId(),pointer.version()));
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
    String prefix=prefix(event.tenant());
    var role=MappingReader.ofGrant(prefix,event.grant());
    Instant since=null;
    boolean successor=false;
    for(var each:db.sql("select bundle_id,version,activated_at from ouf_authorization.policy_activation order by activation desc")
        .query((r,i)->new Activation(r.getString(1),r.getLong(2),r.getTimestamp(3).toInstant())).list()) {
      List<Grant> grants;
      PolicyBundle policy;
      try {
        policy=registry.getObject().load(each.bundle(),each.version());
        grants=view(event.tenant(),policy);
      }
      catch(IllegalStateException damaged) {
        if(successor) return Optional.of(since); // It may have been the reader.
        // Either this client or another was the last reader. The rule is withdrawn: nobody reads while the sender waits.
        LOG.warn("ROW_REVOCATION_POLICY_UNREADABLE version={} bundles=[{}] outcome=WAITING action=RESTORE_POLICY_BUNDLE",
            each.version(),each.bundle());
        throw unverified();
      }
      if(reads(grants,event.principal())) return successor?Optional.of(since):Optional.empty();
      successor|=role.readers(prefix,grants).stream().anyMatch(g->successor(event,policy,g,each.at()));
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
