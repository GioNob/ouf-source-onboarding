package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class SourceApiRecoveryTest {
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={SourceApiRecovery.TYPED,SourceApiRecovery.CATALOG,"codelist-v1:semantic:test"})
  void positiveProbeOpensOneFencedWindowAfterHourlyReservation(String binding) {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query()).thenReturn(result);
    when(result.listOfRows()).thenReturn(List.of(Map.of("resource_key","read","last_code","SOURCE_UNAVAILABLE",
        "generation",1L,"ready_epoch",0L,"incident_id",UUID.randomUUID(),"fence",UUID.randomUUID())));
    new SourceApiRecovery(db,null,null).probe("tenant",binding,(key,cause)->{
      verify(statement).query();
      assertThat(cause).isEqualTo("SOURCE_UNAVAILABLE");
      return 7;
    });
    verify(db).sql(argThat(sql->sql.contains("generation=generation+1") && sql.contains("paused=false")
        && sql.contains("generation=:g") && sql.contains("fence=:f") && sql.contains("retry_at>clock_timestamp()")));
    verify(db).sql(argThat(sql->sql.contains("interval '1 hour'") && !sql.contains("15 minutes")));
    verify(statement).update();
  }

  @Test void interruptedReaderHasAValidReadinessHeader() {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query()).thenReturn(result);
    var row=new HashMap<String,Object>();
    row.put("resource_key","read");
    row.put("last_code",null);
    when(result.listOfRows()).thenReturn(List.of(row));
    var causes=new ArrayList<String>();
    var recovery=new SourceApiRecovery(db,null,null);
    for (var binding:List.of(SourceApiRecovery.CATALOG,SourceApiRecovery.TYPED)) {
      recovery.probe("tenant",binding,(key,cause)->{ causes.add(cause); return 0; });
    }
    assertThat(causes).containsExactly("SOURCE_UNAVAILABLE","SOURCE_UNAVAILABLE");
    verify(statement,never()).update();
  }
}
