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
  private final UUID id=UUID.randomUUID();

  MandateRecoveryTest() {
    var settings=mock(AnalysisMandateSettings.class);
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
}
