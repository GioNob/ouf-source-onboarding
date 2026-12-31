package it.comune.trieste.ouf.onboarding.authorization;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.core.simple.JdbcClient;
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

  private static final String TYPE="semantic.proposalcommand";
  private static final Map<String,String> MODULE=Map.of("module","SEMANTIC");
  private final ResourceContext resource=new ResourceContext(TYPE,analysis,"tenant",null,MODULE);
  private final Grant role=role("tenant",TYPE,null,MODULE);

  private Grant role(String tenant,String type,String id,Map<String,String> attributes) {
    return new Grant("role",CAP,tenant,null,null,null,now.minusSeconds(1),now.plusSeconds(60),
        new GrantConstraints("ALLOW","titolare",type,id,attributes,null,null,null,null,null));
  }

  private PrincipalContext actor(String... roles) {
    return new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of("ouf.semantic.discovery"),new PrincipalContext.IdentityClaims(Set.of(roles),null,null,now));
  }

  private PolicyBundle policy(Grant... grants) {
    var descriptor=new CapabilityDescriptor(CAP,"COMMAND","ouf.semantic.discovery",Set.of(PrincipalContext.ActorType.HUMAN));
    return new PolicyBundle("active",1,now,List.of(descriptor),List.of(grants));
  }

  private Evaluation evaluate(PrincipalContext actor,Instant at,Grant... grants) {
    return AuthorizationPolicy.evaluateWithGrants(AuthorizationPolicyRegistry.adoptionPolicy(policy(grants),analysis),
        actor,resource,CAP,"COMMAND",at);
  }

  private boolean allowed(Grant... grants) {
    return evaluate(actor("titolare"),now,grants).decision().allowed();
  }

  @Test void roleEndsWithAssignmentClaimOrValidity() {
    assertTrue(allowed(role));
    assertFalse(allowed());
    assertFalse(evaluate(actor(),now,role).decision().allowed());
    assertFalse(allowed(role("other",TYPE,null,MODULE)));
    assertFalse(evaluate(actor("titolare"),role.validUntil(),role).decision().allowed());
  }

  @Test void onlyExplicitScopeOrExactAnalysisSurvives() {
    var exact=grant("exact","ALLOW",analysis);
    for (var invalid:List.of(role("tenant",null,null,MODULE),role("tenant","source",null,MODULE),
        role("tenant",TYPE,null,Map.of()),role("tenant",TYPE,null,Map.of("module","OTHER")),
        role("tenant",TYPE,"b".repeat(64),MODULE),role("tenant",null,analysis,MODULE))) {
      assertFalse(allowed(invalid));
      assertEquals(List.of(exact),AuthorizationPolicyRegistry.adoptionPolicy(policy(invalid,exact),analysis).grants());
    }
  }

  @Test void applicableDenialOverridesRoleAndClearsMatches() {
    assertTrue(allowed(role,grant("other","DENY","b".repeat(64))));
    for (var deny:List.of(grant("all","DENY",null),grant("one","DENY",analysis),
        new Grant("generic",CAP,"tenant","author",null,null,now.minusSeconds(1),now.plusSeconds(60),
            new GrantConstraints("DENY",null,null,null,null,null,null,null,null,null)))) {
      var result=evaluate(actor("titolare"),now,role,deny);
      assertEquals("EXPLICIT_DENY",result.decision().decisionCode());
      assertTrue(result.applicableGrants().isEmpty());
    }
  }

  @Test void auditAndDecisionIdentifyAnalysisEvenOnRefusal() {
    var db=mock(JdbcClient.class);
    var insert=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(contains("authorization_decision_audit"))).thenReturn(insert);
    var registry=spy(new AuthorizationPolicyRegistry(db,null,null));
    doReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("active",1,now))).when(registry).active();
    doReturn(policy(role)).when(registry).load("active",1);
    var yes=registry.authorizeActive(actor("titolare"),resource,CAP,"COMMAND",now);
    var no=registry.authorizeActive(actor(),resource,CAP,"COMMAND",now);
    assertEquals("active:1:"+CAP+":"+analysis,yes.decisionRef());
    assertEquals(yes.decisionRef(),no.decisionRef());
    assertTrue(yes.allowed());
    assertFalse(no.allowed());
    verify(insert,times(2)).param("decisionRef",yes.decisionRef());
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
