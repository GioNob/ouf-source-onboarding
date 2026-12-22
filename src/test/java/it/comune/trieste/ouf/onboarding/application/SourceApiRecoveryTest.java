package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class SourceApiRecoveryTest {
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
