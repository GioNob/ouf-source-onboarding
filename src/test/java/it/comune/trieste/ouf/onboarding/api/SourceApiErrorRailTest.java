package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.SourceApiService;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.File;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class SourceApiErrorRailTest {
  @Test void governedErrorsHaveBoundedTypedSteps() throws Exception {
    var json=new ObjectMapper();
    var api=new SourceApiMcpApi(mock(PermissionDelegationVerifier.class),mock(SourceApiService.class),json,mock(AuthorizationPolicyRegistry.class),mock(it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.class));
    var request=new MockHttpServletRequest("POST","/source.api/collections");
    var args=json.valueToTree(Map.of("bindingRef","gateway://sources/fixture"));
    request.setAttribute("sourceApiArguments",args);
    var transientError=new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","outage",
        Map.of("retryable",true,"deadline","2031-01-01T01:00:00Z","retryAfter",30));
    var unavailable=api.failed(transientError,request);
    var steps=new ArrayList<Map<?,?>>();
    for(var response:List.of(unavailable,api.invalid(),api.denied(),api.failed(new DomainFailure(
        HttpStatus.CONFLICT,"ONB_COMMAND_KEY_CONFLICT","conflict"),request))) {
      steps.add((Map<?,?>)((Map<?,?>)response.getBody()).get("next"));
    }
    var poll=steps.getFirst();
    assertThat(poll.get("action")).isEqualTo("POLL");
    assertThat(poll.get("arguments")).isEqualTo(args);
    assertThat(poll.get("tool")).isEqualTo("source.api.collections.read");
    for(var blocked:steps.subList(1,steps.size())) assertThat(blocked.get("action")).isEqualTo("BLOCKED");
    json.writeValue(new File("target/source-api-error-steps.json"),steps);
  }
}
