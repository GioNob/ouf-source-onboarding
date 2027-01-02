package it.comune.trieste.ouf.onboarding.authorization;

import static org.assertj.core.api.Assertions.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CsvDraftRuleTest {
  final Instant now=Instant.now();
  final String tenant="tenant",scope="ouf.onboarding.row-model.evidence.read";
  final CsvDraftRule rule=new CsvDraftRule(true,true,tenant,"onboarding","semantic","mcp");
  final PrincipalContext actor=new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,
      "semantic","1","issuer","audience",Set.of(scope));
  final List<Grant> group=rule.compile(tenant,now.minusSeconds(1),now.plusSeconds(60));
  final List<CapabilityDescriptor> descriptors=group.stream().map(Grant::capabilityId).distinct().map(id->
      new CapabilityDescriptor(id,id.endsWith(".read")?"READ":"COMMAND",id,Set.of(PrincipalContext.ActorType.SERVICE))).toList();

  AuthorizationDecision decide(List<Grant> grants,String source) {
    var policy=new PolicyBundle("active",1,now,descriptors,grants);
    return AuthorizationPolicy.evaluate(rule.scoped(policy,tenant),actor,CsvDraftRule.resource(tenant,source,scope),scope,"READ",now);
  }

  @Test void grantIsAtomicRevocableAndNeverExtendsToApi() {
    var grants=new ArrayList<Grant>();
    grants.add(new Grant("generic",scope,tenant,null,"semantic",null,now.minusSeconds(1),now.plusSeconds(60)));
    assertThat(decide(grants,"a").allowed()).isFalse();
    grants.addAll(group);
    assertThat(decide(grants,"a").allowed()).isTrue();
    var bundle=new PolicyBundle("active",2,now,descriptors,group);
    assertThat(AuthorizationPolicy.evaluate(bundle,actor,new ResourceContext("source","a",tenant,null,Map.of("sourceRef","a")),
        scope,"READ",now).allowed()).isFalse();
    grants.remove(group.getFirst());
    assertThat(decide(grants,"a").allowed()).isFalse();
    assertThatThrownBy(()->rule.compile("other",now,now.plusSeconds(1))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->new CsvDraftRule(true,false,tenant,"onboarding","semantic","mcp")
        .compile(tenant,now,now.plusSeconds(1))).isInstanceOf(SecurityException.class);
  }

  @Test void oneProposalCoversOnlyTheConfiguredWorkloadsAndIntervals() {
    var grants=new ArrayList<Grant>();
    var template=group.getFirst();
    var seed=new Grant(CsvDraftRule.ID,CsvDraftRule.ASSESS,tenant,null,"onboarding",null,
        template.validFrom(),template.validUntil(),template.constraints());
    rule.replace(tenant,grants,seed);
    assertThat(grants).containsExactlyElementsOf(group);
    var bundle=new PolicyBundle("active",1,now,descriptors,grants);
    var resource=new ResourceContext("semantic.row-model","a",tenant,null,
        Map.of("module","SEMANTIC","sourceRef","a","sourceMode","CSV","sourceState","DRAFT"));
    for (String client:List.of("onboarding","semantic","mcp")) {
      var service=new PrincipalContext("worker",tenant,actor.actorType(),client,"1","issuer","audience",Set.of(CsvDraftRule.ASSESS));
      assertThat(AuthorizationPolicy.evaluate(bundle,service,resource,CsvDraftRule.ASSESS,"COMMAND",now).allowed())
          .isEqualTo(client.equals("onboarding"));
      assertThat(AuthorizationPolicy.evaluate(bundle,service,resource,CsvDraftRule.ASSESS,"COMMAND",seed.validUntil()).allowed()).isFalse();
    }
    assertThatThrownBy(()->rule.replace(tenant,grants,new Grant(CsvDraftRule.ID,CsvDraftRule.ASSESS,tenant,null,
        "other",null,seed.validFrom(),seed.validUntil(),seed.constraints()))).isInstanceOf(IllegalArgumentException.class);
    assertThat(grants).containsExactlyElementsOf(group);
  }

  @Test void aGenericDraftCannotPublishOrDismantleTheRule() {
    var empty=new PolicyBundle("active",1,now,descriptors,List.of());
    var approved=new PolicyBundle("active",2,now,descriptors,group);
    assertThatThrownBy(()->CsvDraftRule.preserve(empty,approved)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->CsvDraftRule.preserve(approved,empty)).isInstanceOf(SecurityException.class);
    var first=group.getFirst();
    var alias=new Grant("other",first.capabilityId(),tenant,null,first.servicePrincipalId(),null,
        first.validFrom(),first.validUntil(),first.constraints());
    assertThatThrownBy(()->CsvDraftRule.preserve(empty,new PolicyBundle("active",2,now,descriptors,List.of(alias))))
        .isInstanceOf(SecurityException.class);
    CsvDraftRule.preserve(approved,approved);
  }

  @Test void denyOnOneSourceWinsAndSurvivesRevocation() {
    var grants=new ArrayList<>(group);
    var deny=new Grant("deny",scope,tenant,null,"semantic",null,now.minusSeconds(1),now.plusSeconds(60),
        new GrantConstraints("DENY",null,"source",null,Map.of("sourceRef","b"),null,null,null,null,null));
    grants.add(deny);
    assertThat(decide(grants,"a").resourceScope()).containsEntry("sourceRef","a");
    assertThat(decide(grants,"b").decisionCode()).isEqualTo("EXPLICIT_DENY");
    rule.replace(tenant,grants,null);
    assertThat(grants).containsExactly(deny);
    assertThat(decide(grants,"a").allowed()).isFalse();
    assertThat(decide(grants,"b").decisionCode()).isEqualTo("EXPLICIT_DENY");
  }
}
