package it.comune.trieste.ouf.onboarding.authorization;

import static org.junit.jupiter.api.Assertions.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class DiscoveryAdoptionPolicyTest {
  private static final String CAP="ouf.semantic.discovery.adopt";
  private final Instant now=Instant.parse("2026-12-30T10:00:00Z");
  private final String analysis="a".repeat(64);

  private Grant grant(String id,String effect,String resource) {
    return new Grant(id,CAP,"tenant","author",null,null,now.minusSeconds(1),now.plusSeconds(60),
        effect==null?null:new GrantConstraints(effect,null,"semantic.proposalcommand",resource,null,null,null,null,null,null));
  }

  private boolean allowed(Grant... grants) {
    var actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of("ouf.semantic.discovery"));
    var descriptor=new CapabilityDescriptor(CAP,"COMMAND","ouf.semantic.discovery",Set.of(actor.actorType()));
    var active=new PolicyBundle("active",1,now,List.of(descriptor),List.of(grants));
    var resource=new ResourceContext("semantic.proposalcommand",analysis,actor.tenantId(),null,Map.of("module","SEMANTIC"));
    return AuthorizationPolicy.evaluate(AuthorizationPolicyRegistry.adoptionPolicy(active,analysis),
        actor,resource,CAP,"COMMAND",now).allowed();
  }

  @Test void exactAnalysisOnlyAndEveryDenialSurvives() {
    var generic=grant("generic",null,null);
    var exact=grant("exact","ALLOW",analysis);
    assertFalse(allowed(generic,grant("other","ALLOW","b".repeat(64))));
    assertFalse(allowed(grant("any","ALLOW",null)));
    assertTrue(allowed(generic,exact));
    assertFalse(allowed(exact,grant("deny","DENY",null)));
    assertFalse(allowed(exact,grant("deny","DENY",analysis)));
    assertTrue(allowed(exact,grant("deny","DENY","b".repeat(64))));
  }
}
