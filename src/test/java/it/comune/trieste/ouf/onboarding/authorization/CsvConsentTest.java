package it.comune.trieste.ouf.onboarding.authorization;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

class CsvConsentTest {
  @Test void aFailedConfirmationRollsBackOnlyToTheSavepointAfterActivation() {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    var lock=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(Object.class)).thenReturn(lock);
    var registry=spy(new AuthorizationPolicyRegistry(db,null,null));
    var rule=new CsvExecutionRule(true,true,"t","o","i","u",null);
    org.springframework.test.util.ReflectionTestUtils.setField(registry,"executionRule",rule);
    org.springframework.test.util.ReflectionTestUtils.setField(registry,"csvOwner",mock(CsvRowAuthority.class));
    var now=java.time.Instant.now();
    var pointer=new AuthorizationPolicyRegistry.ActiveBundle("test",2,now);
    var policy=new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
        "test",2,now,java.util.List.of(),java.util.List.of());
    doReturn(policy).when(registry).load("test",2);
    doReturn(java.util.Optional.of(pointer)).when(registry).active();
    doThrow(new IncorrectResultSizeDataAccessException(1,2)).when(registry).confirmCsvReads();
    assertEquals(pointer,registry.activate("test",2));
    var order=inOrder(db);
    order.verify(db).sql(contains("insert into ouf_authorization.active_policy_bundle"));
    order.verify(db).sql("savepoint read_confirmation");
    order.verify(db).sql("rollback to savepoint read_confirmation");
    order.verify(db).sql("release savepoint read_confirmation");
  }

  @Test void publishedLookupDoesNotAdmitUnboundApprovedPractices() {
    var db=mock(JdbcClient.class);
    var authority=new CsvRowAuthority(db,null,null,"issuer","audience","revoker","scope");
    var actor=authority.reader("t","reader");
    // Model a published match and a second approved practice without facts.
    when(db.sql(anyString())).thenAnswer(call->{
      String sql=call.getArgument(0);
      if(sql.contains("x.facts is null") && !sql.contains("x.practice_id=:practice"))
        throw new IncorrectResultSizeDataAccessException(1,2);
      assertTrue(sql.contains("bundleRef"));
      throw new SecurityException();
    });
    assertThrows(SecurityException.class,()->authority.read(actor,"s","published"));
  }
}
