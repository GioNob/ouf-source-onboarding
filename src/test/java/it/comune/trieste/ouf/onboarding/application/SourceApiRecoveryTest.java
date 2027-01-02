package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class SourceApiRecoveryTest {
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints={128,3})
  void monthlyReadCannotReopenAnExhaustedIncidentOnRestart(int attempts) {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var clock=mock(JdbcClient.MappedQuerySpec.class);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query(java.sql.Timestamp.class)).thenReturn(clock);
    var now=java.time.Instant.now();
    when(clock.single()).thenReturn(java.sql.Timestamp.from(now));
    var row=new HashMap<String,Object>();
    row.put("incident_id",UUID.randomUUID());
    row.put("generation",1L);
    row.put("binding_ref",SourceApiRecovery.REMINDER+"UDP");
    row.put("paused",false);
    row.put("attempts",attempts);
    row.put("maximum_attempts",128);
    row.put("deadline",java.sql.Timestamp.from(now.plusSeconds(attempts==128?7200:30)));
    row.put("retry_at",java.sql.Timestamp.from(now));
    for(boolean paused:List.of(false,true)) {
      row.put("paused",paused);
      var replica=new SourceApiRecovery(db,null,null);
      SourceApiRecovery.Lease lease=org.springframework.test.util.ReflectionTestUtils.invokeMethod(replica,"reserve",row);
      assertThat(lease.failure().status().value()).isEqualTo(409);
    }
    verify(statement).param("outcome","EXHAUSTED");
    verify(db,never()).sql(contains("generation=generation+1"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"csv-assessment-v1",SourceApiRecovery.TYPED,"csv-assessment-v3"})
  void continuousAssessmentKeepsItsFenceAndIncidentBeyondBothLegacyLimits(String binding) {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    var clock=mock(JdbcClient.MappedQuerySpec.class);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query()).thenReturn(result);
    when(statement.query(java.sql.Timestamp.class)).thenReturn(clock);
    var now=java.sql.Timestamp.from(java.time.Instant.now());
    when(clock.single()).thenReturn(now);
    var id=UUID.randomUUID();
    var row=new HashMap<String,Object>();
    row.put("incident_id",id);
    row.put("generation",1L);
    row.put("binding_ref",binding);
    row.put("continuous",true);
    row.put("now",now);
    row.put("paused",false);
    row.put("attempts",150);
    row.put("maximum_attempts",128);
    row.put("deadline",java.sql.Timestamp.from(now.toInstant().minusSeconds(90000)));
    row.put("retry_at",now);
    when(result.listOfRows()).thenReturn(List.of(row));
    var recovery=new SourceApiRecovery(db,null,null);
    SourceApiRecovery.Lease lease=org.springframework.test.util.ReflectionTestUtils.invokeMethod(recovery,"reserve",row);
    assertThat(lease.id()).isEqualTo(id);
    assertThat(lease.failure()).isNull();
    assertThat(lease.generation()).isOne();
    assertThat(lease.dispatchUntil()-System.nanoTime()).isPositive();
    for (long seconds:List.of(0L,7200L,2764800L)) {
      org.springframework.test.util.ReflectionTestUtils.invokeMethod(recovery,"finish",lease,"SOURCE_UNAVAILABLE",
          java.time.Duration.ofSeconds(seconds),false);
      verify(statement).param("delay",Math.clamp(seconds,900L,2678400L));
    }
    verify(statement,never()).param("outcome","EXHAUSTED");
    verify(db,never()).sql(contains("generation=generation+1"));
    verify(db,never()).sql(contains("set paused=true"));
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"codelist-v2:test","codelist-v3:test","csv-assessment-v3"})
  void jointRateLimitWithoutHintSchedulesOrdinaryRetry(String dependency) {
    var failure=catchThrowableOfType(()->RowSemantic.jointStatus(429,
        java.net.http.HttpHeaders.of(Map.of(),(k,v)->true)),SourceApiFetchPort.Failure.class);
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query()).thenReturn(result);
    var binding=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(String.class)).thenReturn(binding);
    when(binding.single()).thenReturn(dependency);
    var now=java.time.Instant.now();
    when(result.listOfRows()).thenReturn(List.of(Map.of("binding_ref",dependency,
        "now",java.sql.Timestamp.from(now),"deadline",java.sql.Timestamp.from(now.plusSeconds(86400)),
        "attempts",1,"maximum_attempts",128)));
    var lease=new SourceApiRecovery.Lease(UUID.randomUUID(),1,UUID.randomUUID(),0,false,null);
    org.springframework.test.util.ReflectionTestUtils.invokeMethod(new SourceApiRecovery(db,null,null),
        "finish",lease,failure.code(),failure.retryAfter(),false);
    verify(statement).param(eq("delay"),longThat(n->n>=5 && n<=6));
    verify(statement,never()).param("outcome","EXHAUSTED");
    verify(statement).update();
  }

  @Test void theProbeFollowsItsSwitch() {
    var recovery=mock(SourceApiRecovery.class);
    var gateway=new RowSemantic(recovery,"catalog","assess","","tenant");
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"v2",true);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"codelistUrl","codes");
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"firstLotUrl","");
    for (boolean codes:List.of(false,true)) {
      clearInvocations(recovery);
      org.springframework.test.util.ReflectionTestUtils.setField(gateway,"codes",codes);
      gateway.checkCodelistDependencies();
      verify(recovery,times(codes?1:0)).probe(eq("tenant"),startsWith("codelist-v1:"),any());
    }
  }

  @Test void typedReservationPersistsUnknownOutcomeBeforeDispatch() {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query()).thenReturn(result);
    var readers=mock(JdbcClient.MappedQuerySpec.class);
    var clock=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(Boolean.class)).thenReturn(readers);
    when(readers.single()).thenReturn(true);
    when(statement.query(java.sql.Timestamp.class)).thenReturn(clock);
    var now=java.time.Instant.now();
    when(clock.single()).thenReturn(java.sql.Timestamp.from(now));
    when(result.singleRow()).thenReturn(Map.of("binding_ref",SourceApiRecovery.TYPED,"generation",1L,
        "incident_id",UUID.randomUUID(),"deadline",java.sql.Timestamp.from(now.plusSeconds(86400)),
        "retry_at",java.sql.Timestamp.from(now),"paused",false,"attempts",0,"maximum_attempts",128));
    new SourceApiRecovery(db,null,null).enqueue("tenant",UUID.randomUUID(),1);
    verify(db).sql(argThat(sql->sql.contains("attempts=least(attempts::bigint+1") && sql.contains("SOURCE_OUTCOME_UNKNOWN")));
    verify(statement).param("probed",true);
    verify(statement).update();
  }

  @Test void positiveProbeOpensOneFencedWindowAfterQuarterHourReservation() {
    String binding="codelist-v1:semantic:test";
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query()).thenReturn(result);
    when(result.listOfRows()).thenReturn(List.of(Map.of("resource_key","read","last_code","SOURCE_UNAVAILABLE",
        "generation",1L,"ready_epoch",0L,"incident_id",UUID.randomUUID(),"fence",UUID.randomUUID())));
    new SourceApiRecovery(db,mock(org.springframework.transaction.support.TransactionTemplate.class),null).probe("tenant",binding,(key,cause)->{
      verify(statement).query();
      assertThat(cause).isEqualTo("SOURCE_UNAVAILABLE");
      return 7;
    });
    verify(db).sql(argThat(sql->sql.contains("generation=generation+1") && sql.contains("paused=false")
        && sql.contains("generation=:g") && sql.contains("fence=:f") && sql.contains("retry_at>clock_timestamp()")));
    verify(db).sql(argThat(sql->sql.contains("next_probe_at=statement_timestamp()+make_interval(secs=>:cadence)")));
    verify(statement).param("cadence",900);
    verify(statement).update();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"SOURCE_OUTCOME_UNKNOWN","SOURCE_RATE_LIMITED"})
  void readerProbeCannotAcceptUnavailabilityForAnotherCause(String cause) throws Exception {
    var gateway=new RowSemantic(null,"https://semantic.invalid/catalog","https://semantic.invalid/assess","","tenant");
    var client=mock(java.net.http.HttpClient.class);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"http",client);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"typed",true);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"v2",true);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"codes",true);
    var answer=mock(java.net.http.HttpResponse.class);
    var session=mock(javax.net.ssl.SSLSession.class);
    when(session.getLocalCertificates()).thenReturn(new java.security.cert.Certificate[]{mock(java.security.cert.Certificate.class)});
    when(answer.sslSession()).thenReturn(Optional.of(session));
    when(answer.statusCode()).thenReturn(204);
    when(client.send(any(),any())).thenAnswer(call->{
      java.net.http.HttpRequest request=call.getArgument(0);
      assertThat(request.uri().getPath()).isEqualTo("/assess");
      assertThat(request.headers().allValues("OUF-Ready-Cause")).containsExactly(cause);
      when(answer.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of(
          "OUF-Ready-Scope",request.headers().allValues("OUF-Ready-Scope"),
          "OUF-Ready-Profile",List.of("ouf.csv-reader-proofs.v1"),
          "OUF-Ready-Epoch",List.of("2"),"OUF-Ready-Cause",List.of("SOURCE_UNAVAILABLE")),(k,v)->true));
      return answer;
    });
    assertThat(gateway.readerReady("read",true,cause)).isZero();
    verify(client).send(any(),any());
  }
}
