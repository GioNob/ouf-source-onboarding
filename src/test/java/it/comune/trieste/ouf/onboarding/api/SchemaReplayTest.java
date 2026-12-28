package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

class SchemaReplayTest {
  @Test void ambiguousDeliveryKeysCannotCreateAnIssue() throws Exception {
    var service=mock(SchemaSurveillanceService.class);
    var api=new SchemaSurveillanceApi(service,mock(TrustedActorResolver.class));
    var json=new ObjectMapper();
    ReflectionTestUtils.setField(api,"json",json);
    var request=new MockHttpServletRequest();
    request.addHeader("Idempotency-Key","one");
    request.addHeader("Idempotency-Key","two");
    var body=json.writeValueAsBytes(Map.of("observedSchemaRef","r","observedFingerprint","f","classification","UNKNOWN"));
    assertThatThrownBy(()->api.report("s",body,request)).isInstanceOf(DomainFailure.class);
    verifyNoInteractions(service);
  }
}
