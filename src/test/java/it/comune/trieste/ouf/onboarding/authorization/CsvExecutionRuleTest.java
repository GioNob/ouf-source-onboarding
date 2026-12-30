package it.comune.trieste.ouf.onboarding.authorization;

import static org.junit.jupiter.api.Assertions.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CsvExecutionRuleTest {
  @Test void optionalCatalogueIsRegisteredOnlyWithExplicitOptIn() {
    var context=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withUserConfiguration(ReleaseCapabilityRegistration.class)
        .withBean(CapabilityRevisionRegistry.class,()->org.mockito.Mockito.mock(CapabilityRevisionRegistry.class))
        .withBean(com.fasterxml.jackson.databind.ObjectMapper.class,()->new com.fasterxml.jackson.databind.ObjectMapper())
        .withPropertyValues("ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true");
    for(String flag:List.of("","false","true")) {
      var configured=flag.isEmpty()?context:context.withPropertyValues("ouf.onboarding.open-data.enabled="+flag);
      configured.run(c->{
        c.getBean(ReleaseCapabilityRegistration.class).run(null);
        var registry=c.getBean(CapabilityRevisionRegistry.class);
        var calls=org.mockito.Mockito.mockingDetails(registry).getInvocations().stream()
            .filter(call->call.getMethod().getName().equals("register")).toList();
        assertTrue(calls.stream().anyMatch(call->call.getArgument(2).equals("release:catalogue/row-model-v2-capabilities.json")));
        var origins=calls.stream().filter(call->call.<CapabilityDescriptor>getArgument(1).capabilityId()
            .equals("ouf.udp.onboarding.open-data.write")).map(call->call.<String>getArgument(2)).toList();
        assertEquals(flag.equals("true")?List.of("release:catalogue/open-data-capabilities.json"):List.of(),origins);
      });
    }
  }

  @Test void openDataScopeRequiresOptInAndBelongsOnlyToOnboarding() {
    var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    beans.registerSingleton("routes",(CsvExecutionRule.Clients)(t,p)->p.equals("ONBOARDING")?"o":"a");
    var rule=new CsvExecutionRule(true,true,"t","o","i","u",beans.getBeanProvider(CsvExecutionRule.Clients.class));
    var start=Instant.now();
    String scope="ouf.udp.onboarding.open-data.write";
    assertFalse(rule.compile("t",start,start.plusSeconds(60)).stream().anyMatch(g->scope.equals(g.capabilityId())));
    var baseline=rule.compile("t",start,start.plusSeconds(60));
    org.springframework.test.util.ReflectionTestUtils.setField(rule,"openData",false);
    assertEquals(baseline,rule.compile("t",start,start.plusSeconds(60)));
    org.springframework.test.util.ReflectionTestUtils.setField(rule,"openData",true);
    assertEquals(baseline,rule.compile("t",start,start.plusSeconds(60)).stream()
        .filter(g->!scope.equals(g.capabilityId())).toList());
    assertEquals(List.of("o"),rule.compile("t",start,start.plusSeconds(60)).stream()
        .filter(g->scope.equals(g.capabilityId())).map(Grant::servicePrincipalId).toList());
  }

  @Test void turningPublicationOnOrOffKeepsTheApprovedRuleAndTheSameRequestAddsIt() {
    var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    beans.registerSingleton("routes",(CsvExecutionRule.Clients)(t,p)->p.equals("ONBOARDING")?"o":"a");
    var rule=new CsvExecutionRule(true,true,"t","o","i","u",beans.getBeanProvider(CsvExecutionRule.Clients.class));
    Instant start=Instant.now(),end=start.plusSeconds(600);
    String scope="ouf.udp.onboarding.open-data.write";
    var grants=new ArrayList<>(rule.compile("t",start,end));
    var seed=grants.getFirst();
    var request=new Grant(CsvExecutionRule.ID,seed.capabilityId(),"t",null,"o",null,start,end,seed.constraints());
    var catalogue=java.util.stream.Stream.concat(grants.stream().map(Grant::capabilityId),java.util.stream.Stream.of(scope)).distinct()
        .map(id->new CapabilityDescriptor(id,"EXECUTE",id,Set.of(PrincipalContext.ActorType.SERVICE))).toList();
    java.util.function.Supplier<List<Grant>> usable=()->rule.scoped(new PolicyBundle("p",1,start,catalogue,grants),"t").grants();
    var before=List.copyOf(grants);

    org.springframework.test.util.ReflectionTestUtils.setField(rule,"openData",true);
    assertEquals(before,usable.get());
    assertFalse(usable.get().stream().anyMatch(g->scope.equals(g.capabilityId())));
    rule.replace("t",grants,request);
    assertEquals(before.size()+1,grants.size());
    assertTrue(grants.containsAll(before));
    assertEquals(grants,usable.get());

    org.springframework.test.util.ReflectionTestUtils.setField(rule,"openData",false);
    assertEquals(grants,usable.get());
    grants.removeFirst();
    assertTrue(usable.get().isEmpty());
  }

  @Test void rotationPreservesSlotsAcrossReplicasAndRequiresEveryPermission() {
    var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    beans.registerSingleton("routes",(CsvExecutionRule.Clients)(t,p)->p.equals("ONBOARDING")?"o":"a");
    var routes=beans.getBeanProvider(CsvExecutionRule.Clients.class);
    var old=new CsvExecutionRule(true,true,"t","o","i","u",routes);
    var next=new CsvExecutionRule(true,true,"t","o","j","v",routes);
    Instant start=Instant.now(),end=start.plusSeconds(600);
    var grants=new ArrayList<>(old.compile("t",start,end));
    var seed=grants.getFirst();
    var request=new Grant(CsvExecutionRule.ID,seed.capabilityId(),"t",null,"o",null,start,end,seed.constraints());
    var caps=grants.stream().map(Grant::capabilityId).distinct().map(id->new CapabilityDescriptor(id,
        id.endsWith(".read")?"READ":"COMMAND",CsvExecutionRule.scope(id),Set.of(PrincipalContext.ActorType.SERVICE))).toList();
    java.util.function.Supplier<PolicyBundle> policy=()->new PolicyBundle("p",1,start,caps,grants);
    old.overlap("j","v");
    old.replace("t",grants,request);
    assertEquals(28+11,grants.size());
    assertEquals(grants,next.scoped(policy.get(),"t").grants());
    var udp=grants.stream().filter(g->"u".equals(g.servicePrincipalId())).toList();
    for(var g:udp) grants.add(new Grant(g.grantId()+":3",g.capabilityId(),"t",null,"third",null,start,end,g.constraints()));
    assertTrue(next.scoped(policy.get(),"t").grants().isEmpty());
    grants.removeIf(g->g.grantId().endsWith(":3"));
    var missing=grants.removeLast();
    assertTrue(next.scoped(policy.get(),"t").grants().isEmpty());
    grants.add(missing);
    var second=grants.stream().filter(g->g.grantId().endsWith(":2")).toList();
    assertEquals(11,second.size());
    next.replace("t",grants,request);
    assertTrue(grants.containsAll(second));
    assertEquals(grants,old.scoped(policy.get(),"t").grants());
    next.overlap("i","u");
    next.replace("t",grants,request);
    assertTrue(grants.containsAll(second));
    next.overlap("i","i");
    assertThrows(SecurityException.class,()->next.compile("t",start,end));
    next.overlap("v","");
    assertThrows(SecurityException.class,()->next.compile("t",start,end));
  }

  @Test void onePreparationTwoNewSourcesIndependentDenialThenRevoke() {
    var factory=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    factory.registerSingleton("routes",(CsvExecutionRule.Clients)(tenant,producer)->
        producer.equals("ONBOARDING")?"onb":"auth");
    var rule=new CsvExecutionRule(true,true,"town","onb","ing","udp",factory.getBeanProvider(CsvExecutionRule.Clients.class));
    var now=Instant.now();
    var start=now.minusSeconds(1);
    var end=now.plusSeconds(600);
    var compiled=rule.compile("town",start,end);
    var summary=Set.of("ouf.ingestion.onboarding.quarantines.read","ouf.udp.lot.onboarding.quarantine.read");
    var previous=compiled.stream().filter(g->!summary.contains(g.capabilityId())).toList();
    assertTrue(rule.complete("town",previous));
    assertEquals(List.of("onb","onb"),compiled.stream().filter(g->summary.contains(g.capabilityId()))
        .map(Grant::servicePrincipalId).toList());
    assertFalse(rule.complete("town",compiled.stream().filter(g->!"ouf.ingestion.onboarding.quarantines.read".equals(g.capabilityId())).toList()));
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
