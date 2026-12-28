package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.onboarding.application.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

class RowPublicationStatusTest {
  private final ObjectMapper json=new ObjectMapper();
  private final JdbcClient db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
  private final RuntimePublicationApi api=new RuntimePublicationApi(db,new RuntimePublicationEnvelope(json,"tenant-a",2097152));
  private final RowExchange exchange=mock(RowExchange.class);
  private final String source=UUID.randomUUID().toString(),ref=UUID.randomUUID().toString();
  private final MockHttpServletRequest request=new MockHttpServletRequest();

  private void prepare(String status,boolean withdrawn) {
    TestAuthorization.bind(request,"runtime","SERVICE",Set.of("ouf.onboarding.configuration.read"));
    var binding=mock(CsvBinding.class);
    when(binding.source(eq(request),anyString())).thenReturn(source);
    ReflectionTestUtils.setField(api,"binding",binding);
    ReflectionTestUtils.setField(api,"access",mock(CsvExecutionAccess.class));
    ReflectionTestUtils.setField(api,"rowExchange",exchange);
    when(db.sql(contains("p.source_id=:value")).param("value",source).query().listOfRows())
        .thenReturn(List.of(Map.of("source_id",source,"bundle_ref",ref)));
    var rows=List.of(Map.<String,Object>of("source_id",source,"mapping_ref",ref,"source_status",status,
        "withdrawn",withdrawn,"mapping_tenant","tenant-a","publication_id",UUID.randomUUID(),"onboarding_version_id",UUID.randomUUID(),
        "bundle_version",1,"checksum","digest","bundle","{}"));
    when(db.sql(contains("p.source_id=:source")).param("source",source).query().listOfRows()).thenReturn(rows);
    // Repeating sql(contains(...)) on a deep stub can shadow the first page setup.
    var page=mock(JdbcClient.StatementSpec.class,RETURNS_DEEP_STUBS);
    when(db.sql(contains("p.source_id>:after"))).thenReturn(page);
    var first=page.param("after","");
    when(first.param("limit",20).query().listOfRows()).thenReturn(rows);
    when(first.param("limit",1).query().listOfRows()).thenReturn(rows);
    when(page.param("after",source).param("limit",1).query().listOfRows()).thenReturn(List.of());
    when(exchange.resolve(any(),eq(ref))).thenThrow(new SecurityException());
  }

  @Test void disabled() throws Exception { prepare("DISABLED",false); assertDisabled(); }
  @Test void withdrawn() throws Exception { prepare("ENABLED",true); assertDisabled(); }
  private void assertDisabled() throws Exception {
    var active=json.readTree(api.active(source,request));
    assertThat(active.path("sourceStatus").asText()).isEqualTo("DISABLED");
    assertThat(json.readTree(api.page("",20,request)).at("/items/0")).isEqualTo(active);
    verify(exchange,never()).resolve(any(),anyString());
    verify(exchange,times(2)).authorizeWithdrawal(any(),eq(source));
  }

  @Test void withdrawnSourceStillRequiresReaderPermissionEvenForCursor() throws Exception {
    prepare("DISABLED",true);
    doThrow(new SecurityException()).when(exchange).authorizeWithdrawal(any(),eq(source));
    forbidden();
    clearInvocations(exchange);
    var page=json.readTree(api.page("",1,request));
    verify(exchange).authorizeWithdrawal(any(),eq(source));
    assertThat(page.path("items").size()).isZero();
    assertThat(page.path("nextAfter").asText()).isEmpty();
  }

  @Test void temporaryDenialIsNotWithdrawal() throws Exception {
    prepare("ENABLED",false);
    forbidden();
    assertThat(json.readTree(api.page("",20,request)).path("items").size()).isZero();
  }

  @Test void noPermissionNoLookup() {
    TestAuthorization.bind(request,"runtime","SERVICE",Set.of("other"));
    forbidden();
    verifyNoInteractions(db);
  }

  private void forbidden() {
    assertThatThrownBy(()->api.active(source,request)).isInstanceOfSatisfying(ResponseStatusException.class,
        error->assertThat(error.getStatusCode().value()).isEqualTo(403));
  }
}
