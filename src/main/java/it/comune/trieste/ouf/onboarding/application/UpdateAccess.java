package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="UPDATE_NOTICE_STORE_ENABLED",havingValue="true")
public class UpdateAccess {
  static final String READ="ouf.updates.read", CONFIRM="ouf.updates.confirm";
  final String tenant, installation;
  final Clock clock;
  final boolean ths, dispatch;
  final String confirmer;
  private final String issuer, reader, producer, consumer;
  private final AuthorizationPolicyRegistry registry;
  private final SuperadminAuthority authority;
  private final CanonicalHash hash;

  public UpdateAccess(AuthorizationPolicyRegistry registry, SuperadminAuthority authority,
      @Value("${ouf.iam.issuer}") String issuer, @Value("${UPDATE_TENANT}") String tenant,
      @Value("${UPDATE_INSTALLATION_REF}") String installation, @Value("${UPDATE_READ_ROLE}") String reader,
      @Value("${UPDATE_CONFIRM_ROLE:}") String confirmer, @Value("${UPDATE_PRODUCER_CLIENT}") String producer,
      @Value("${UPDATE_RELEASE_CLIENT:}") String consumer,
      @Value("#{${UPDATE_THS_ENABLED:false} && ${ouf.authorization.ths.enabled:false}}") boolean ths,
      @Value("${UPDATE_RELEASE_OUTBOX_ENABLED:false}") boolean dispatch, Optional<Clock> clock, CanonicalHash hash) {
    this.hash=hash;
    this.clock=clock.orElseGet(Clock::systemUTC);
    this.registry=registry;
    this.authority=authority;
    this.issuer=issuer;
    this.tenant=tenant;
    this.installation=installation;
    this.reader=reader;
    this.confirmer=confirmer;
    this.producer=producer;
    this.consumer=consumer;
    this.ths=ths;
    this.dispatch=dispatch;
    if (List.of(issuer,tenant,installation,reader,producer).stream().anyMatch(String::isBlank)
        || producer.equals(consumer) || (ths && confirmer.isBlank()) || (dispatch && consumer.isBlank()))
      throw new IllegalArgumentException("UPDATE_CONFIGURATION_INVALID");
  }

  static void require(boolean valid) {
    if (!valid) throw new DomainFailure(HttpStatus.FORBIDDEN,"UPDATE_ACCESS_DENIED","UPDATE_ACCESS_DENIED");
  }

  void service(PrincipalContext actor, boolean publish) {
    require(actor!=null && actor.actorType()==PrincipalContext.ActorType.SERVICE
        && tenant.equals(actor.tenantId()) && issuer.equals(actor.issuer())
        && (publish ? producer : consumer).equals(actor.servicePrincipalId())
        && actor.scopes().contains(publish ? "ouf.updates.publish" : "ouf.updates.release"));
    authority.lock();
  }

  boolean canConfirm(PrincipalContext actor) {
    try { human(actor,true); return true; }
    catch (DomainFailure denied) { return false; }
  }

  String human(PrincipalContext actor, boolean confirm) {
    String role=confirm ? confirmer : reader;
    String permission=confirm ? CONFIRM : READ;
    require(actor!=null && actor.actorType()==PrincipalContext.ActorType.HUMAN
        && tenant.equals(actor.tenantId()) && issuer.equals(actor.issuer())
        && (!confirm || (ths && actor.servicePrincipalId()==null))
        && actor.scopes().contains(permission) && actor.claims()!=null
        && actor.claims().externalRoleRefs().contains(role));
    authority.lock();
    var pointer=registry.active().orElseThrow(()->new SecurityException("UPDATE_POLICY_REQUIRED"));
    var policy=registry.load(pointer.bundleId(),pointer.version());
    var resource=new ResourceContext("capability",installation,tenant,null,Map.of());
    var now=clock.instant();
    String operation=confirm ? "EXECUTE" : "READ";
    // Respect all DENYs. A named ALLOW can never substitute for the installation role.
    require(registry.authorizeActive(actor,resource,permission,operation,now).allowed());
    var grants=policy.grants().stream().filter(g->g.subjectId()==null && g.servicePrincipalId()==null
        && g.constraints()!=null && role.equals(g.constraints().externalRoleRef())).toList();
    // Evaluate each role grant after the global DENY check. Ignore unrelated grants and ordering.
    var effective=grants.stream().filter(g->permission.equals(g.capabilityId()))
        .filter(g->AuthorizationPolicy.evaluate(new AuthorizationPolicy.PolicyBundle(policy.bundleId(),
            policy.version(),policy.publishedAt(),policy.capabilities(),List.of(g)),
            actor,resource,permission,operation,now).allowed())
        .sorted(Comparator.comparing(AuthorizationPolicy.Grant::grantId)).toList();
    require(!effective.isEmpty());
    return hash.of(List.of(role,effective));
  }
}
