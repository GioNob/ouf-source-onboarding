package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RowCsvValuesThsApiTest {
  private final ObjectMapper json=new ObjectMapper();
  private final ManagedOnboardingReviewService reviews=mock(ManagedOnboardingReviewService.class);
  private final PrincipalContext actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,"ouf-ths","acr","issuer","audience",Set.of());
  private final UUID id=UUID.randomUUID();
  // With the page of the card and its owner API, as in the module.
  private final MockMvc mvc=MockMvcBuilders.standaloneSetup(new RowCsvValuesThsApi(reviews,json),
      new WorkflowThsApi(mock(OAuth2AuthorizedClientService.class),json,"https://gateway.invalid"),
      new ManagedOnboardingHumanApi(reviews,mock(TrustedActorResolver.class),null,new ReviewTermsReader(json,""),json))
      .setControllerAdvice(new ProblemHandler()).build();

  @BeforeEach void session() { SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class)); }
  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  private MockHttpServletResponse ask(String query) throws Exception {
    return mvc.perform(get("/trusted-human/onboarding/api/"+id+"/values"+query)
        .requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor))
        .requestAttr("ouf.permissionThsSession",true)).andReturn().getResponse();
  }

  @Test void theAnswerIsNeverStoredByAnyone() throws Exception {
    when(reviews.humanValues(actor,id,32)).thenReturn(json.createObjectNode().put("rows",1));
    var reply=ask("?from=32");
    assertThat(reply.getStatus()).isEqualTo(200);
    assertThat(reply.getContentAsString()).isEqualTo("{\"rows\":1}");
    assertThat(reply.getHeader("Cache-Control")).isEqualTo("no-store");
  }

  @Test void withoutTheSessionOfThePageThereIsNoAnswer() throws Exception {
    var principal=new TrustedPrincipal(actor);
    var path="/trusted-human/onboarding/api/"+id+"/values?from=0";
    // A bearer token gives a principal, never the session of the page.
    assertThat(mvc.perform(get(path).requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,principal).header("Authorization","Bearer x"))
        .andReturn().getResponse().getStatus()).isEqualTo(404);
    SecurityContextHolder.clearContext();
    assertThat(mvc.perform(get(path).requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,principal).requestAttr("ouf.permissionThsSession",true))
        .andReturn().getResponse().getStatus()).isEqualTo(404);
    // The owner API that Gateway exposes has no such address.
    for (String route:List.of("/values?from=0","/review/values?from=0"))
      assertThat(mvc.perform(get("/api/trusted-human/v1/approval-challenges/"+id+route).requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,principal))
          .andReturn().getResponse().getStatus()).isEqualTo(404);
    verifyNoInteractions(reviews);
  }

  @Test void malformedRequestsAreRefusedBeforeReading() throws Exception {
    for (String query:List.of("","?from=","?from=-1","?from=01","?from=10000","?from=x","?from=0&from=1","?from=0&column=2"))
      assertThat(ask(query).getStatus()).as(query).isEqualTo(400);
    verifyNoInteractions(reviews);
  }

  @Test void declaredRateLimitWithoutAnExtraRetryFlagKeepsItsDuration() throws Exception {
    doThrow(new DomainFailure(HttpStatus.TOO_MANY_REQUESTS,"BUSY","private",Map.of("retryAfter",3600)))
        .when(reviews).humanValues(actor,id,0);
    var reply=ask("?from=0");
    assertThat(reply.getStatus()).isEqualTo(503);
    assertThat(reply.getHeader("Retry-After")).isEqualTo("3600");
    assertThat(reply.getContentAsString()).doesNotContain("private");
  }

  @Test void everyFailureHasItsOwnOutcomeAndNoDetail() throws Exception {
    var cases=new LinkedHashMap<RuntimeException,String>();
    cases.put(new SecurityException("segreto"),"404 CSV_VALUES_NOT_VISIBLE");
    cases.put(new DomainFailure(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED","segreto"),"404 CSV_VALUES_NOT_VISIBLE");
    cases.put(new DomainFailure(HttpStatus.BAD_REQUEST,"CSV_VALUES_COLUMN","segreto"),"400 THS_REVIEW_INVALID");
    cases.put(new DomainFailure(HttpStatus.GONE,"CSV_FILE_GONE","segreto"),"410 CSV_FILE_GONE");
    cases.put(new DomainFailure(HttpStatus.CONFLICT,"CSV_FILE_CHANGED","segreto"),"409 CSV_FILE_CHANGED");
    cases.put(new DomainFailure(HttpStatus.CONFLICT,"ROW_STALE_VERSION","segreto"),"412 THS_REVIEW_STALE_CARD");
    cases.put(new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","segreto",Map.of("state","STALE","message","segreto")),
        "412 THS_REVIEW_STALE_CARD");
    cases.put(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_VALUES_WAIT","segreto",Map.of("retryable",true,"retryAfter",5)),"503 CSV_VALUES_WAIT");
    cases.put(new org.springframework.dao.DataIntegrityViolationException("segreto"),"500 CSV_VALUES_FAILED");
    cases.put(new IllegalArgumentException("segreto"),"500 CSV_VALUES_FAILED");
    for (var entry:cases.entrySet()) {
      doThrow(entry.getKey()).when(reviews).humanValues(actor,id,0);
      var reply=ask("?from=0");
      assertThat(reply.getStatus()+" "+json.readTree(reply.getContentAsString()).path("code").asText()).isEqualTo(entry.getValue());
      assertThat(reply.getContentAsString()).doesNotContain("segreto");
      assertThat(reply.getHeader("Cache-Control")).isEqualTo("no-store");
      assertThat(reply.getHeader("Retry-After")).isEqualTo(reply.getStatus()==503?"5":null);
    }
    doThrow(new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","x",Map.of("state","VERIFYING")))
        .when(reviews).humanValues(actor,id,0);
    var checking=ask("?from=0");
    assertThat(checking.getStatus()).isEqualTo(412);
    assertThat(json.readTree(checking.getContentAsString()))
        .isEqualTo(json.createObjectNode().put("code","THS_REVIEW_STALE_CARD").put("state","VERIFYING"));
  }

  @Test void noRouteWithoutThePageAndTheTables() {
    var context=new ApplicationContextRunner().withUserConfiguration(RowCsvValuesThsApi.class)
        .withBean(ObjectMapper.class);
    context.withPropertyValues("ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true")
        .run(c->assertThat(c).hasNotFailed().doesNotHaveBean(RowCsvValuesThsApi.class));
    context.withPropertyValues("ouf.authorization.ths.enabled=true","ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true")
        .run(c->assertThat(c.getStartupFailure()).as("the route is wanted, and asks for its service")
            .hasMessageContaining("rowCsvValuesThsApi").hasMessageContaining("ManagedOnboardingReviewService"));
  }
}
