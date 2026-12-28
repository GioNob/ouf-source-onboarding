package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.RowExchange;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

class OutcomeReplayTest {
  @Test void conflictingOutcomeIdentifiesOnlyTheRegisteredReceipt() throws Exception {
    var api=new RowExchangeApi(mock(RowExchange.class));
    var prior=new RowExchange.Receipt(UUID.randomUUID(),"sha256:"+"a".repeat(64),false);
    var reply=api.invalid(new RowExchange.RejectedOutcome(prior),new MockHttpServletRequest("POST","/"));
    assertThat(reply.getStatusCode().value()).isEqualTo(409);
    assertThat(reply.getBody()).isEqualTo(Map.of("code","ONB_LOT_OUTCOME_CONFLICT",
        "receiptRef",prior.receiptRef(),"outcomeHash",prior.outcomeHash()));
  }
  @Test void sourceBoundDeliveryCannotReuseAnotherOutcomeKey() throws Exception {
    var exchange=mock(RowExchange.class);
    var api=new RowExchangeApi(exchange);
    var binding=mock(CsvBinding.class);
    ReflectionTestUtils.setField(api,"binding",binding);
    var actor=new PrincipalContext("worker","t",PrincipalContext.ActorType.SERVICE,"ingestion","acr","issuer","audience",
        Set.of("ouf.onboarding.lot-outcome.write"));
    var request=new MockHttpServletRequest();
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor));
    when(binding.source(eq(request),anyString())).thenReturn("s");
    request.addHeader("Idempotency-Key","sha256:"+"a".repeat(64));
    request.setContent(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(Map.of(
        "lot",Map.of("scope",Map.of("sourceId","s","tenant","t")),"outcomeHash","sha256:"+"b".repeat(64))));
    assertThat(api.receive(request).getStatusCode().value()).isEqualTo(409);
    verify(exchange,never()).receive(any(),any());
  }
}
