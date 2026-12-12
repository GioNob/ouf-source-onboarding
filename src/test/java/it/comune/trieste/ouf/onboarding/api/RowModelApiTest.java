package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RowModelApiTest {
  @Test void headersAloneCannotAttestOrDecide() {
    var service = mock(RowModelService.class);
    var api = new RowModelApi(mock(PermissionDelegationVerifier.class),service);
    var ths = new RowModelThs(service);
    var request = new MockHttpServletRequest();
    request.addHeader("X-OUF-Actor","HUMAN");
    assertThatThrownBy(() -> api.attest(request)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> ths.decide(request,UUID.randomUUID(),UUID.randomUUID(),1,"hash","confirm",""))
        .isInstanceOf(SecurityException.class);
    verifyNoInteractions(service);
  }

  @Test void gatewayProofBindsRawBodyAndV2RouteBeforeParsing() {
    var service = mock(RowModelService.class);
    var receipts = mock(PermissionDelegationVerifier.class);
    var api = new RowModelApi(receipts,service);
    var request = new MockHttpServletRequest("POST","/api/internal/v2/onboarding/row-model/read");
    byte[] body = {0};
    request.setContent(body);
    request.addHeader(SourceApiMcpApi.HEADER,"invalid");
    when(receipts.verifySourceApi("invalid",request.getRequestURI(),RowModelService.READ,body))
        .thenThrow(new SecurityException());
    assertThatThrownBy(() -> api.read(request)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(service);
  }
}
