package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.onboarding.application.UpdateReviewService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class UpdateThsApiTest {
  @Test void receiptAndBearerAreNotAThsSession() {
    var reviews=mock(UpdateReviewService.class);
    var api=new UpdateThsApi(reviews);
    var request=new MockHttpServletRequest();
    request.addHeader("X-OUF-Managed-File-Receipt",UUID.randomUUID().toString());
    request.addHeader("Authorization","Bearer "+UUID.randomUUID());
    assertThatThrownBy(()->api.decide(request,UUID.randomUUID(),null)).isInstanceOf(SecurityException.class);
    request.setAttribute("ouf.permissionThsSession",true);
    assertThatThrownBy(()->api.decide(request,UUID.randomUUID(),null)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(reviews);
  }
}
