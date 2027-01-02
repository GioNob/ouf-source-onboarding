package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import static it.comune.trieste.ouf.authorization.PermissionValidity.UNTIL_REVOKED;
import static org.junit.jupiter.api.Assertions.*;

class PermissionValidityTest {
  final ObjectMapper json=new ObjectMapper().registerModule(new JavaTimeModule())
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  final Instant start=Instant.parse("2026-01-01T00:00:00Z");
  final String tenant="tenant";

  @Test void utcBoundaryIsExclusiveForBothEndsAndBothOffsetDirections() throws Exception {
    var node=json.valueToTree(new Grant("g","read",tenant,"alice",null,null,start,UNTIL_REVOKED));
    var grant=(com.fasterxml.jackson.databind.node.ObjectNode)node;
    for(String field:List.of("validFrom","validUntil")){
      var dated=grant.deepCopy().put(field,"2099-01-01T00:30:00+01:00");
      assertDoesNotThrow(()->json.treeToValue(dated,Grant.class));
      dated.put(field,"2098-12-31T23:30:00-00:30");
      assertThrows(JsonMappingException.class,()->json.treeToValue(dated,Grant.class));
    }
  }

  @Test void rolesAndProposalsRoundTripAndFailClosed() throws Exception {
    var assignment=new OufRoleCatalogue.Assignment("a","r","alice",null,start,UNTIL_REVOKED);
    var role=new OufRoleCatalogue.Role("r","Lettore",List.of(new OufRoleCatalogue.Permission("read",null)));
    var roles=new OufRoleCatalogue.Snapshot("issuer",List.of(role),List.of(assignment));
    var request=new PermissionProposalService.Change("REPLACE_ROLES",null,null,"Attivazione",roles);
    var node=json.valueToTree(request);
    assertEquals("UNTIL_REVOKED",node.at("/roleCatalogue/assignments/0/validUntil").textValue());
    assertEquals(request,json.treeToValue(node,PermissionProposalService.Change.class));
    var human=new CapabilityDescriptor("read","READ","read",Set.of(PrincipalContext.ActorType.HUMAN));
    var compiled=OufRoleCatalogue.compile(roles,tenant,"issuer",List.of(human));
    assertEquals(UNTIL_REVOKED,compiled.getFirst().validUntil());
    var item=(com.fasterxml.jackson.databind.node.ObjectNode)node.at("/roleCatalogue/assignments/0");
    item.remove("validUntil");
    assertThrows(JsonMappingException.class,()->json.treeToValue(node,PermissionProposalService.Change.class));
    for(String invalid:new String[]{null,"","FOREVER","2099-01-01T00:00:00Z"}){
      item.put("validUntil",invalid);
      assertThrows(JsonMappingException.class,()->json.treeToValue(node,PermissionProposalService.Change.class));
    }
    for(var end:List.of(UNTIL_REVOKED,start.plusSeconds(60))){
      var grant=new Grant("g","read",tenant,"alice",null,null,start,end);
      var direct=new PermissionProposalService.Change("UPSERT","g",grant,"Attivazione");
      assertEquals(direct,json.readValue(json.writeValueAsBytes(direct),PermissionProposalService.Change.class));
    }
  }

  @Test void permanentCsvRuleWorksForNewSourcesAndExistingReadersAfterOneYear() throws Exception {
    var factory=new StaticListableBeanFactory();
    factory.addBean("clients",(CsvExecutionRule.Clients)(t,role)->"ONBOARDING".equals(role)?"onb":"auth");
    var rule=new CsvExecutionRule(true,true,tenant,"onb","ing","udp",factory.getBeanProvider(CsvExecutionRule.Clients.class));
    var grants=rule.compile(tenant,start,UNTIL_REVOKED);
    var capabilities=grants.stream().map(Grant::capabilityId).distinct()
        .map(c->new CapabilityDescriptor(c,c.endsWith(".read")?"READ":"COMMAND",CsvExecutionRule.scope(c),
            Set.of(PrincipalContext.ActorType.SERVICE))).toList();
    var bundle=new PolicyBundle("site",1,start,capabilities,grants);
    var stored=json.writeValueAsBytes(bundle);
    var restored=json.readValue(stored,PolicyBundle.class);
    assertTrue(rule.complete(tenant,restored.grants()));
    assertEquals(new CanonicalHash(json).of(bundle),new CanonicalHash(json).of(restored));
    for(int day:List.of(91,366)){
      var now=start.plus(Duration.ofDays(day));
      var upload="upload-"+day;
      var scoped=rule.scoped(restored,tenant);
      for(String cap:List.of("ouf.ingestion.lot-preflight.write",CsvExecutionRule.FILE)){
        boolean file=cap.equals(CsvExecutionRule.FILE);
        var client=file?"ing":"onb";
        var service=new PrincipalContext(client,tenant,PrincipalContext.ActorType.SERVICE,client,
            "ref","issuer","audience",Set.of(CsvExecutionRule.scope(cap)));
        assertTrue(AuthorizationPolicy.evaluate(scoped,service,CsvExecutionRule.resource(tenant,upload,cap),
            cap,file?"READ":"COMMAND",now).allowed());
      }
      for(String source:List.of("existing",upload)){
        for(var g:List.of("ing","udp")){
          var actor=new PrincipalContext(g,tenant,PrincipalContext.ActorType.SERVICE,g,"ref","issuer","audience",Set.of(CsvExecutionRule.READ));
          var resource=CsvExecutionRule.resource(tenant,source,CsvExecutionRule.READ);
          var result=AuthorizationPolicy.evaluateWithGrants(rule.scoped(restored,tenant),actor,resource,CsvExecutionRule.READ,"READ",now);
          assertTrue(result.decision().allowed());
          var grant=result.applicableGrants().getFirst();
          var proof=PolicyRowAuthority.proof(restored,grant,actor,now,null);
          assertEquals(now.plusSeconds(86400),proof.expiresAt());
          assertEquals(now.plusSeconds(60),PolicyRowAuthority.proof(restored,grant,actor,now,now.plusSeconds(60)).expiresAt());
          assertEquals(now.plusSeconds(86395),proof.bounded(now.minusSeconds(5),null).expiresAt());
          var removed=new ArrayList<>(restored.grants());
          rule.replace(tenant,removed,null);
          var revoked=new PolicyBundle("site",2,now,capabilities,removed);
          assertFalse(AuthorizationPolicy.evaluate(rule.scoped(revoked,tenant),actor,resource,CsvExecutionRule.READ,"READ",now).allowed());
        }
      }
    }
  }

  @Test void authenticationExpiryAndTemporaryGrantBindTheExactProof() {
    var actor=new PrincipalContext("svc",tenant,PrincipalContext.ActorType.SERVICE,"svc","ref","issuer","audience",Set.of("read"),
        new PrincipalContext.IdentityClaims(Set.of(),"1",Set.of(),start));
    var auth=new GrantConstraints("ALLOW",null,null,null,null,null,null,null,null,120L);
    var permanent=new Grant("p","read",tenant,null,"svc",null,start,UNTIL_REVOKED,auth);
    var temporaryGrant=new Grant("t","read",tenant,null,"svc",null,start,start.plusSeconds(30));
    var descriptor=new CapabilityDescriptor("read","READ","read",Set.of(PrincipalContext.ActorType.SERVICE));
    var policy=new PolicyBundle("site",1,start,List.of(descriptor),List.of(permanent,temporaryGrant));
    assertEquals(start.plusSeconds(30),PolicyRowAuthority.proof(policy,temporaryGrant,actor,start,null).expiresAt());
    var now=start.plusSeconds(30);
    assertThrows(SecurityException.class,()->PolicyRowAuthority.proof(policy,temporaryGrant,actor,now,null));
    assertEquals(start.plusSeconds(120),PolicyRowAuthority.proof(policy,permanent,actor,now,null).expiresAt());
  }
}
