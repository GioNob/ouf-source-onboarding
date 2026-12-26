package it.comune.trieste.ouf.onboarding.authorization;

import static org.junit.jupiter.api.Assertions.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CsvExecutionRuleTest {
  @Test void onePreparationTwoNewSourcesIndependentDenialThenRevoke() {
    var factory=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    factory.registerSingleton("routes",(CsvExecutionRule.Clients)(tenant,producer)->
        producer.equals("ONBOARDING")?"onb":"auth");
    var rule=new CsvExecutionRule(true,true,"town","onb","ing","udp",factory.getBeanProvider(CsvExecutionRule.Clients.class));
    var now=Instant.now();
    var start=now.minusSeconds(1);
    var end=now.plusSeconds(600);
    var compiled=rule.compile("town",start,end);
    assertEquals(List.of("onb"),compiled.stream().filter(g->g.capabilityId().equals("ouf.udp.onboarding.visibility.write"))
        .map(Grant::servicePrincipalId).toList());
    assertFalse(compiled.stream().anyMatch(g->g.capabilityId().equals("ouf.onboarding.visibility.close-others")));
    var caps=compiled.stream().map(Grant::capabilityId).distinct().map(id->new CapabilityDescriptor(id,
        id.endsWith(".read")?"READ":"COMMAND",CsvExecutionRule.scope(id),Set.of(PrincipalContext.ActorType.SERVICE))).toList();
    var grants=new ArrayList<Grant>();
    var cap="ouf.onboarding.configuration.read";
    var actor=new PrincipalContext("ing","town",PrincipalContext.ActorType.SERVICE,"ing","1","issuer","audience",Set.of(cap));
    java.util.function.Predicate<String> canRead=s->AuthorizationPolicy.evaluate(
        rule.scoped(new PolicyBundle("active",1,now,caps,grants),"town"),actor,
        CsvExecutionRule.resource("town",s,cap),cap,"READ",now).allowed();
    String a=UUID.randomUUID().toString(),b=UUID.randomUUID().toString();
    grants.add(new Grant("generic",cap,"town",null,"ing",null,start,end));
    assertFalse(canRead.test(a));
    var seed=compiled.getFirst();
    rule.replace("town",grants,new Grant("csv-execution-v2",seed.capabilityId(),"town",null,
        seed.servicePrincipalId(),null,start,end,seed.constraints()));
    assertTrue(canRead.test(a));
    assertTrue(canRead.test(b));
    grants.add(new Grant("veto",cap,"town",null,"ing",null,start,end,
        new GrantConstraints("DENY",null,null,a,null,null,null,null,null,null)));
    assertFalse(canRead.test(a));
    assertTrue(canRead.test(b));
    assertThrows(SecurityException.class,()->CsvDraftRule.preserve(null,new PolicyBundle("active",1,now,caps,grants)));
    assertThrows(SecurityException.class,()->rule.compile("other",start,end));
    assertEquals(List.of("udp"),compiled.stream().filter(g->g.capabilityId().equals("ouf.onboarding.lot-run.read"))
        .map(Grant::servicePrincipalId).toList());
    assertTrue(compiled.stream().noneMatch(g->g.capabilityId().equals("urban.object.search")
        || g.capabilityId().contains("distinct")));
    rule.replace("town",grants,null);
    assertFalse(canRead.test(b));
  }
}
