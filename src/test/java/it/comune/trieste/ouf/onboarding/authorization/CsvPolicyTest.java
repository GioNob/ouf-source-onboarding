package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.authorization.PermissionProposalService.Change;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

public class CsvPolicyTest {
 public static final String TENANT="tenant-a", ISSUER="https://fixture/realms/ouf";
 public final CsvDraftRule draft=new CsvDraftRule(true,true,TENANT,"onboarding","semantic","mcp");
 public final CsvExecutionRule execution;
 public final List<Change> entries=new ArrayList<>();
 public final Map<String,CapabilityDescriptor> descriptors=new LinkedHashMap<>();
 public CsvPolicyTest(){
  var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
  beans.registerSingleton("routes",(CsvExecutionRule.Clients)(t,p)->p.equals("ONBOARDING")?"onboarding":"authorization");
  execution=new CsvExecutionRule(true,true,TENANT,"onboarding","ingestion","udp",beans.getBeanProvider(CsvExecutionRule.Clients.class));
  ReflectionTestUtils.setField(execution,"openData",true);
  var from=Instant.parse("2026-01-01T00:00:00Z");
  var until=from.plusSeconds(86400*365*3);
  var role=new OufRoleCatalogue.Role("operator","Operatore",List.of(new OufRoleCatalogue.Permission("ouf.system.status",null)));
  entries.add(new Change("REPLACE_ROLES",null,null,"Ruoli",new OufRoleCatalogue.Snapshot(ISSUER,List.of(role),
      List.of(new OufRoleCatalogue.Assignment("staff","operator",null,"ente:it",from,until)))));
  for(String row:List.of("onboarding ouf.semantic.row-model.read","ingestion ouf.semantic.row-model.read","udp ouf.semantic.row-model.read",
      "csv-draft-v2","csv-execution-v2","ingestion ouf.udp.lot.ingestion.head.read","ingestion ouf.udp.lot-outcome.write",
      "semantic ouf.onboarding.row-model.invalidate","ingestion ouf.semantic.codelist.artifact.read","udp ouf.semantic.codelist.artifact.read")){
   Grant grant;
   if(row.startsWith("csv-")){
    CsvRule rule=row.equals(CsvDraftRule.ID)?draft:execution;
    var members=rule.compile(TENANT,from,until);
    members.forEach(g->register(g.capabilityId()));
    var first=members.getFirst();
    grant=new Grant(row,first.capabilityId(),TENANT,null,"onboarding",null,from,until,first.constraints());
   }else{
    var parts=row.split(" ");
    String cap=parts[1], module=cap.startsWith("ouf.udp.")?"UDP":cap.startsWith("ouf.semantic.")?"SEMANTIC":null;
    register(cap);
    grant=new Grant(parts[0]+"-"+cap,cap,TENANT,null,parts[0],null,from,until,
      new GrantConstraints("ALLOW",null,module==null?"source":module.equals("UDP")?"ingestion-intake":"semantic.row-model",
        null,module==null?Map.of():Map.of("module",module),null,null,null,null,null));
   }
   entries.add(new Change("UPSERT",grant.grantId(),grant,"Consenti "+row));
  }
 }
 private void register(String cap){
  descriptors.put(cap,new CapabilityDescriptor(cap,cap.endsWith(".read")?"READ":"COMMAND",CsvExecutionRule.scope(cap),Set.of(PrincipalContext.ActorType.SERVICE)));
 }
 public Change batch(ObjectMapper json){
  return json.convertValue(Map.of("operation","INSTALL_CSV_POLICY","reason","Politica CSV","entries",entries),Change.class);
 }
 public void configure(PermissionProposalService service){
  ReflectionTestUtils.setField(service,"csv",draft);
  ReflectionTestUtils.setField(service,"execution",execution);
 }
 @Test void administrativePreparationRequiresActiveAdminAndOnlyAcceptsInstallation(){
  var json=new ObjectMapper().findAndRegisterModules();
  var review=mock(AuthorizationReviewService.class);
  var service=new PermissionProposalService(null,json,null,null,null,review,null,null,null,null);
  var p=new PrincipalContext("admin",TENANT,PrincipalContext.ActorType.HUMAN,null,"1",ISSUER,"gateway",Set.of("authorization.policy.admin"));
  assertThatThrownBy(()->service.prepareInstallation(p,entries.getFirst(),"one")).isInstanceOf(IllegalArgumentException.class);
  when(review.authorized(p)).thenThrow(new SecurityException());
  assertThatThrownBy(()->service.prepareInstallation(p,batch(json),"two")).isInstanceOf(SecurityException.class);
  assertThatThrownBy(()->service.installationStatus(p,UUID.randomUUID())).isInstanceOf(SecurityException.class);
 }
 @Test void installationRequiresLocalClientIdentities(){
  var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
  var rule=new CsvExecutionRule(true,true,TENANT,"onboarding","ingestion","udp",beans.getBeanProvider(CsvExecutionRule.Clients.class));
  var start=Instant.now();
  assertThatThrownBy(()->rule.compile(TENANT,start,start.plusSeconds(60))).isInstanceOf(SecurityException.class);
 }
 @Test void orderedCompilationMatchesElevenSinglesAndRejectsConflicts()throws Exception{
  var json=new ObjectMapper().findAndRegisterModules();
  var change=batch(json);
  var registry=mock(CapabilityRevisionRegistry.class);
  descriptors.forEach((k,v)->when(registry.require(k,1)).thenReturn(v));
  var store=new OufRoleCatalogueStore(null,json,ISSUER,registry);
  var service=new PermissionProposalService(null,json,null,null,null,null,null,store,new PermissionConstraintCatalogue(json),registry);
  configure(service);
  var p=new PrincipalContext("admin",TENANT,PrincipalContext.ActorType.HUMAN,null,"1",ISSUER,"gateway",Set.of());
  var empty=new OufRoleCatalogue.Snapshot(ISSUER,List.of(),List.of());
  var time=Instant.now();
  var base=new PolicyBundle("test",1,time,List.of(new CapabilityDescriptor("ouf.system.status","READ","status",Set.of(PrincipalContext.ActorType.HUMAN))),List.of());
  var both=compile(service,p,base,change,empty);
  var current=base;
  var roles=empty;
  for(var entry:entries){
   current=compile(service,p,current,entry,roles);
   if(entry.roleCatalogue()!=null)roles=entry.roleCatalogue();
  }
  assertThat(both).isEqualTo(new PolicyBundle("test",2,time,current.capabilities(),current.grants()));
  assertThat(both.grants()).hasSize(41);
  execution.overlap("second","");
  assertThat(compile(service,p,base,change,empty)).isNotEqualTo(both);
  entries.add(entries.get(1));
  assertThatThrownBy(()->compile(service,p,base,batch(json),empty)).isInstanceOf(IllegalArgumentException.class);
  entries.removeLast();
  var original=entries.get(1).grant();
  entries.add(new Change("UPSERT","other",new Grant("other",original.capabilityId(),TENANT,null,original.servicePrincipalId(),
      null,original.validFrom(),original.validUntil()),"Conflitto"));
  assertThatThrownBy(()->compile(service,p,base,batch(json),empty)).hasMessage("AUTH_POLICY_SERVICE_CONFLICT");
  entries.removeLast();
  var bad=new OufRoleCatalogue.Role("superadmin","Riservato",List.of());
  var previous=entries.set(0,new Change("REPLACE_ROLES",null,null,"Ruolo non valido",new OufRoleCatalogue.Snapshot(ISSUER,List.of(bad),List.of())));
  assertThatThrownBy(()->compile(service,p,base,batch(json),empty)).hasMessage("AUTH_ROLE_INVALID");
  entries.set(0,previous);
  entries.add(new Change("REVOKE","bad",null,"No"));
  assertThatThrownBy(()->compile(service,p,base,batch(json),empty)).isInstanceOf(IllegalArgumentException.class);
 }
 @Test void contractBindsElevenEntriesAndRejectsNestedOrOversizeBatches()throws Exception{
  var json=new ObjectMapper().findAndRegisterModules();
  var api=json.readTree(new java.io.File("openapi/permission-proposals-v1.yaml"));
  var example=api.path("paths").path("/api/internal/v1/authorization/permissions/propose").path("post")
      .path("requestBody").path("content").path("application/json").path("example");
  var change=json.treeToValue(example.required("Arguments"),Change.class);
  assertThat(change.entries()).hasSize(11);
  assertThat(json.writeValueAsBytes(example).length).isLessThan(65536);
  assertThat(json.readValue(json.writeValueAsBytes(change),Change.class)).isEqualTo(change);
  entries.add(change);
  assertThatThrownBy(()->batch(json)).isInstanceOf(IllegalArgumentException.class);
  entries.removeLast();
  while(entries.size()<33)entries.add(entries.getFirst());
  assertThatThrownBy(()->batch(json)).isInstanceOf(IllegalArgumentException.class);
 }
 private PolicyBundle compile(PermissionProposalService service,PrincipalContext p,PolicyBundle base,Change change,OufRoleCatalogue.Snapshot roles){
  service.validate(change,p);
  return service.compile(p,base,change,roles,base.publishedAt());
 }
}
