package it.comune.trieste.ouf.onboarding.application;

import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class RowRenewalTest {
  private final AuthorizationPolicyRegistry registry=mock(AuthorizationPolicyRegistry.class);
  private final UUID prior=UUID.randomUUID();

  @Test void sourceLockHasALocalDeadline() {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query(String.class)).thenReturn(mock(JdbcClient.MappedQuerySpec.class));
    when(registry.lockCsvSource(any())).thenThrow(new IllegalStateException("busy"));
    var cycle=new RowCsvRenewal(db,null,Optional.empty(),registry);
    org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
        ()->ReflectionTestUtils.invokeMethod(cycle,"examine",prior));
    var order=inOrder(db,statement,registry);
    order.verify(db).sql(startsWith("set local lock_timeout"));
    order.verify(statement).update();
    order.verify(registry).lockCsvSource(any());
  }

  @Test void tenMinutesReplaceTwentyThreeHoursImmediately() throws Exception {
    examine(82800,Optional.of(Instant.now().plusSeconds(600)));
    verify(registry).renewCsvRead(eq(prior),eq("s"),eq("r"),any(),any());
  }

  @Test void fiveSecondsLeftCannotBecomeThirty() throws Exception {
    examine(5,Optional.empty());
    verify(registry,never()).renewCsvRead(eq(prior),eq("s"),eq("r"),any(),any());
    verify(registry,never()).renewCsvRead(eq(prior),eq("s"),eq("r"),any(),any(),anyBoolean());
  }

  @Test void reductionsOverrideCalendarsButNeverAnUnknownOutcome() {
    var now=Instant.parse("2026-12-01T10:00:00Z");
    var day=now.plusSeconds(86400);
    var permission=Optional.of(day.minusNanos(1000));
    for (boolean demand:List.of(false,true)) {
      var last=new RowRenewals.Last(prior,false,now,day,true,false,day);
      var flight=new RowRenewals.Last(prior,false,now,day,false,false,day);
      var lost=new RowRenewals.Last(prior,false,now,now.plusSeconds(5),false,true,day);
      for (var acknowledged:List.of(last,lost))
        org.junit.jupiter.api.Assertions.assertEquals(RowRenewals.Action.SHORTEN,
            RowRenewals.plan(acknowledged,permission,now,day,false,demand).action());
      org.junit.jupiter.api.Assertions.assertEquals(RowRenewals.Action.RECONCILE,
          RowRenewals.plan(flight,permission,now,day,false,demand).action());
      org.junit.jupiter.api.Assertions.assertEquals(RowRenewals.Action.CLOSE,
          RowRenewals.plan(last,Optional.empty(),now,day,false,demand).action());
      org.junit.jupiter.api.Assertions.assertEquals(day,
          RowRenewals.plan(last,Optional.of(day),now,null,false,demand).next());
    }
  }

  @SuppressWarnings({"unchecked","rawtypes"})
  private void examine(int seconds,Optional<Instant> permission) throws Exception {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    var source=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(String.class)).thenReturn(source);
    when(source.single()).thenReturn("s");
    var queued=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(Boolean.class)).thenReturn(queued);
    when(queued.single()).thenReturn(false);
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn("s");
    when(row.getString(2)).thenReturn("r");
    when(row.getTimestamp(3)).thenReturn(Timestamp.from(Instant.now().plusSeconds(3600)));
    when(statement.query(any(RowMapper.class))).thenAnswer(call->{
      var result=mock(JdbcClient.MappedQuerySpec.class);
      var mapped=call.<RowMapper<?>>getArgument(0).mapRow(row,0);
      when(result.optional()).thenReturn(Optional.of(mapped));
      return result;
    });
    when(registry.lockCsvSource("s")).thenReturn(new AuthorizationPolicyRegistry.ActiveBundle("new",2,Instant.now()));
    when(registry.csvReadUntil("s","r")).thenReturn(permission);
    var now=Instant.now();
    var last=new RowRenewals.Last(prior,false,now.minusSeconds(3600),now.plusSeconds(seconds),true,false,now.plusSeconds(seconds));
    try(var ignored=mockConstruction(RowRenewals.class,(renewals,context)->when(renewals.last(anyString())).thenReturn(last))){
      var cycle=new RowCsvRenewal(db,null,Optional.empty(),registry);
      ReflectionTestUtils.setField(cycle,"tenant","t");
      ReflectionTestUtils.invokeMethod(cycle,"examine",UUID.randomUUID());
    }
  }
}
