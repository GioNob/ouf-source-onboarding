package it.comune.trieste.ouf.onboarding.authorization;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;

class MandateRecoveryTest {
  private final MandateIam iam=mock(MandateIam.class);
  private final AnalysisMandateRegistry registry=mock(AnalysisMandateRegistry.class);
  private final JdbcClient db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
  private final MandateRecovery service;
  private final AnalysisMandateSettings settings=mock(AnalysisMandateSettings.class);
  private final UUID id=UUID.randomUUID();

  MandateRecoveryTest() {
    when(settings.local()).thenReturn(new AnalysisMandateSettings.Local("tenant","plan","aud","operator","revoke","probe",1,null));
    when(settings.issuer()).thenReturn("issuer");
    when(settings.thsClient()).thenReturn("ths");
    when(settings.installation()).thenReturn("site");
    when(settings.mcpWorkload()).thenReturn("work");
    service=new MandateRecovery(settings,iam,db,registry);
  }

  private PrincipalContext actor(String tenant,String... scopes) {
    return new PrincipalContext("subject",tenant,PrincipalContext.ActorType.HUMAN,null,"login","issuer","aud",Set.of(scopes));
  }
  private void current(String subject,String... roles) {
    var person=new MandateIam.Person(subject,"tenant",List.of(roles));
    when(iam.authenticate("Bearer fixture")).thenReturn(new MandateIam.Authentication(person,"ths",List.of("revoke"),Long.MAX_VALUE));
  }

  @Test void ownerIndexIsScopedBeforeLimitAndCannotRevokeAsOperator() {
    var owner=actor("tenant");
    assertThatThrownBy(()->service.revoke(owner,"fixture",id,4,8)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(iam,registry);
    var query=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(query);
    var items=mock(JdbcClient.MappedQuerySpec.class);
    when(query.query(any(org.springframework.jdbc.core.RowMapper.class))).thenReturn(items);
    when(items.list()).thenReturn(List.of());
    assertThat(service.list(owner,"fixture").canWrite()).isFalse();
    verify(query).param("operator",false);
    verify(query).param("subject","subject");
    verify(query).param("tenant","tenant");
    var sql=ArgumentCaptor.forClass(String.class);
    verify(db).sql(sql.capture());
    assertThat(sql.getValue().split("subject_id=:subject",-1)).hasSize(4);
    assertThat(sql.getValue()).contains("installation=:installation","state='ACTIVE'","limit 51");
  }

  @Test void deniedBeforeQueryOrMutationOnWrongTenantIdentityOrMissingCurrentRole() {
    assertThatThrownBy(()->service.list(actor("other","revoke"),"fixture")).isInstanceOf(SecurityException.class);
    var actor=actor("tenant","revoke");
    current("other","operator");
    assertThatThrownBy(()->service.list(actor,"fixture")).isInstanceOf(SecurityException.class);
    current("subject","unrelated");
    assertThatThrownBy(()->service.revoke(actor,"fixture",id,4,8)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(registry,db);
  }

  @Test void operatorUsesRegistryWithOriginalGenerationVersionAndHumanEvidence() {
    current("subject","operator");
    service.revoke(actor("tenant","revoke"),"fixture",id,4,8);
    var command=ArgumentCaptor.forClass(AnalysisMandate.Revoke.class);
    verify(registry).revoke(command.capture(),eq("Bearer fixture"));
    var request=command.getValue();
    request.validate();
    assertThat(request.mandateRef()).isEqualTo(id.toString());
    assertThat(request.generation()).isEqualTo(4);
    assertThat(request.expectedVersion()).isEqualTo(8);
  }

  @Test void newPlanSessionNeedsOnlyItsCurrentBearerAndAnEmptyCursor() throws Exception {
    var person=new MandateIam.Person("subject","tenant",List.of("reader"));
    when(iam.authenticate("Bearer fresh")).thenReturn(new MandateIam.Authentication(person,"plan",List.of(),Long.MAX_VALUE));
    var query=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(query);
    var items=mock(JdbcClient.MappedQuerySpec.class);
    when(query.query(any(org.springframework.jdbc.core.RowMapper.class))).thenReturn(items);
    var held=new MandateRecovery.Item(id,7,1,null,UUID.randomUUID(),Long.MAX_VALUE);
    when(items.list()).thenReturn(List.of(held));
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var cert=mock(java.security.cert.X509Certificate.class);
    when(cert.getEncoded()).thenReturn(new byte[]{1,2,3});
    var pin=it.comune.trieste.ouf.onboarding.application.TlsIdentity.of(cert);
    when(settings.gatewayCertSha256()).thenReturn(pin);
    when(settings.isLocal()).thenReturn(true);
    var type=it.comune.trieste.ouf.onboarding.api.AnalysisMandateApi.class;
    var controller=org.springframework.beans.BeanUtils.instantiateClass(type.getDeclaredConstructor(
        AnalysisMandateSettings.class,AnalysisMandateRegistry.class,com.fasterxml.jackson.databind.ObjectMapper.class),
        settings,registry,json);
    org.springframework.test.util.ReflectionTestUtils.setField(controller,"recovery",service);
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
    var path="/api/internal/v1/authorization/analysis-mandates/";
    java.util.function.Function<String,org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder> call=
        action->org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+action).secure(true)
            .requestAttr("jakarta.servlet.request.X509Certificate",new java.security.cert.X509Certificate[]{cert})
            .header("Authorization","Bearer fresh").contentType("application/json");
    var result=mvc.perform(call.apply("mine").content("{}")).andReturn().getResponse();
    assertThat(result.getStatus()).isEqualTo(200);
    var selected=json.readTree(result.getContentAsByteArray()).at("/items/0");
    assertThat(selected.required("id").asText()).isEqualTo(id.toString());
    verify(query).param("operator",false);
    verify(query).param("subject","subject");
    verify(query).param("tenant","tenant");
    verifyNoInteractions(registry);
    var rights=new LocalMandateRights(settings,iam,new MandateClock(System::currentTimeMillis,System::nanoTime,
        now->true,2000,10000),null,null);
    var binding=new AnalysisMandate.Binding("analysis","","profile","schema","issuer","tenant","subject",
        "plan","work","start","command","epoch",List.of(),null,null,null,null);
    var revoke=new AnalysisMandate.Revoke(selected.get("id").asText(),selected.get("generation").longValue(),
        selected.get("version").longValue(),UUID.randomUUID().toString());
    when(registry.revoke(eq(revoke),eq("Bearer fresh"))).thenAnswer(invocation->{
      var decision=(LocalMandateRights.LocalEvidence)rights.fetch(binding,1,7,"revoke",null,"Bearer fresh");
      assertThat(decision.revoker().id()).isEqualTo("subject");
      return new AnalysisMandate.View(id.toString(),7,2,"REVOKED","analysis",Long.MAX_VALUE,null);
    });
    var response=mvc.perform(call.apply("revoke").content(json.writeValueAsBytes(revoke))).andReturn().getResponse();
    assertThat(json.readTree(response.getContentAsByteArray()).required("state").asText()).isEqualTo("REVOKED");
    verify(iam,times(2)).authenticate("Bearer fresh");
    current("subject","operator");
    assertThatThrownBy(()->service.mine("Bearer fixture",new MandateRecovery.Cursor(null,0)))
        .isInstanceOf(SecurityException.class);
    verify(db,times(1)).sql(anyString());
  }
}
