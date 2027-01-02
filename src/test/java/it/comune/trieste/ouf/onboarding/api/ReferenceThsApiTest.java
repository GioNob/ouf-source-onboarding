package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;

class ReferenceThsApiTest {
  @Test void featureAbsentAndDisabled() throws Exception {
    var runner=new ApplicationContextRunner().withUserConfiguration(ReferenceThsApi.class,ReferenceDoubtsThsApi.class)
        .withPropertyValues("ouf.authorization.ths.enabled=true","ouf.onboarding.row-model.enabled=true",
            "ouf.onboarding.row-model.v2-enabled=true");
    for(var context:List.of(runner,runner.withPropertyValues("ouf.onboarding.row-model.references-enabled=false")))
      context.run(ctx->{
        assertNull(ctx.getStartupFailure());
        assertTrue(ctx.getBeansOfType(ReferenceThsApi.class).isEmpty());
        assertTrue(ctx.getBeansOfType(ReferenceDoubtsThsApi.class).isEmpty());
      });
    for(boolean versions:List.of(true,false)) {
      var disabled=ThsAssets.read("workflow-review.js",versions);
      assertArrayEquals(disabled,ThsAssets.read("workflow-review.js",versions,false));
      assertFalse(new String(disabled,StandardCharsets.UTF_8).contains("ReferenceReview"));
      assertTrue(new String(ThsAssets.read("workflow-review.js",versions,true),StandardCharsets.UTF_8).contains("ReferenceReview.mount"));
    }
  }

  @Test void closedErrorsAndUnavailability() {
    for(var status:List.of(408,425,429,500,502,503,504)) {
      var response=ReferenceThsApi.failed(new DomainFailure(HttpStatus.valueOf(status),"REFERENCE_AUTHORITY","hidden",
          Map.of("retryAfter",75)));
      assertEquals(status==429?429:503,response.getStatusCode().value());
      assertEquals(status==429?"RATE_LIMITED":"REFERENCE_INSTALL_WAIT",((Map<?,?>)response.getBody()).get("code"));
      assertEquals("75",response.getHeaders().getFirst("Retry-After"));
      assertFalse(response.getBody().toString().contains("hidden"));
    }
    for(var failure:List.of(new java.io.UncheckedIOException(new javax.net.ssl.SSLException("hidden")),
        new org.springframework.dao.DataAccessResourceFailureException("hidden")))
      assertEquals(503,ReferenceThsApi.failed(failure).getStatusCode().value());
    assertEquals(403,ReferenceThsApi.failed(new SecurityException()).getStatusCode().value());
    assertEquals(412,ReferenceThsApi.failed(new IllegalArgumentException("REFERENCE_PREVIEW_CHANGED")).getStatusCode().value());
    var api=new ReferenceThsApi(null);
    assertThrows(SecurityException.class,()->api.list(UUID.randomUUID().toString(),new org.springframework.mock.web.MockHttpServletRequest()));
  }
  @Test void errorPairsStayClosed() {
    for(var pair:Map.of("IDEMPOTENCY_CONFLICT",409,"REFERENCE_CURSOR_STALE",409,"REFERENCE_EVENT_CONFLICT",409,
        "REFERENCE_COMPONENT_INVALID",422,"ROW_SIZE",413).entrySet()) {
      var reply=ReferenceThsApi.failed(new IllegalArgumentException(pair.getKey()));
      assertEquals(pair.getValue(),reply.getStatusCode().value());
      assertEquals(pair.getValue()==413?"REFERENCE_ARGUMENTS":pair.getKey(),((Map<?,?>)reply.getBody()).get("code"));
    }
  }
}
