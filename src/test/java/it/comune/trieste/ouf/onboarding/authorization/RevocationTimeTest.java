package it.comune.trieste.ouf.onboarding.authorization;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class RevocationTimeTest {
  @Test void onlyDenialsMayTakeEffectEarly() {
    var now=Instant.parse("2030-01-01T00:00:00Z");
    var registry=new AuthorizationPolicyRegistry(null,null,null);
    registry.revocationSkew(37);
    assertThat(registry.revocationTime().skewMs()).isEqualTo(37);
    var time=new RowAuthority.RevocationTime(now,37);
    assertThat(time.decisionAt(now.plusMillis(37))).isEqualTo(now);
    assertThat(time.decisionAt(now.minusSeconds(1))).isEqualTo(now.minusSeconds(1));
    assertThatThrownBy(()->time.decisionAt(now.plusMillis(37).plusNanos(1))).isInstanceOf(DomainFailure.class);
    var grant=mock(it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant.class);
    when(grant.validFrom()).thenReturn(now.plusMillis(1));
    when(grant.validUntil()).thenReturn(now.plusSeconds(60));
    when(grant.grantId()).thenReturn("grant");
    var policy=mock(it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle.class);
    assertThatThrownBy(()->PolicyRowAuthority.proof(policy,grant,null,now,null)).isInstanceOf(SecurityException.class);
  }

  @Test void verifiedRevocationWaitsOnlyOutsideTheClockMargin() {
    var db=mock(JdbcClient.class);
    var sql=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(sql);
    var strings=mock(JdbcClient.MappedQuerySpec.class);
    when(sql.query(String.class)).thenReturn(strings);
    when(strings.optional()).thenReturn(Optional.of("active"));
    when(strings.list()).thenReturn(List.of("bundle"));
    when(sql.query()).thenReturn(mock(JdbcClient.ResultQuerySpec.class));
    when(sql.update()).thenReturn(1);
    var registry=new AuthorizationPolicyRegistry(db,null,null);
    var owner=mock(CsvRowAuthority.class);
    ReflectionTestUtils.setField(registry,"csvOwner",owner);
    var actor=new PrincipalContext("sender","tenant",PrincipalContext.ActorType.SERVICE,"iam","acr","issuer","audience",Set.of());
    var at=Instant.parse("2030-01-01T00:00:00Z");
    var event=new RowAuthority.Revocation(UUID.randomUUID(),MappingReader.UDP.grant("",CsvExecutionRule.READ,1),
        "tenant","source","reader",1,at);
    when(owner.prefix("tenant")).thenReturn("");
    when(owner.closes(event)).thenReturn(true);
    var before=at.minusMillis(2001);
    var boundary=at.minusMillis(2000);
    try(var time=mockStatic(Instant.class,CALLS_REAL_METHODS)) {
      time.when(Instant::now).thenReturn(before);
      assertThatThrownBy(()->registry.revokeMapping(actor,event,true)).isInstanceOf(SecurityException.class);
      when(owner.revoked(actor,event)).thenReturn(true);
      for(int i=0;i<2;i++)
        assertThatThrownBy(()->registry.revokeMapping(actor,event,true)).isInstanceOfSatisfying(DomainFailure.class,e->{
          assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
          assertThat(e.code()).isEqualTo("ROW_REVOCATION_NOT_DUE");
          assertThat(e.properties()).containsEntry("retryable",true).containsEntry("retryAfter",5);
        });
      verify(sql,never()).update();
      time.when(Instant::now).thenReturn(boundary);
      registry.revokeMapping(actor,event,true);
      verify(sql,times(2)).update();
      verify(sql).param("at",Timestamp.from(at));
      verify(sql).param("at",Timestamp.from(boundary));
    }
  }
}
