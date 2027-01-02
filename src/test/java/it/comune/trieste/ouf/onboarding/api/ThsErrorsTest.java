package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.*;

class ThsErrorsTest {
  @org.junit.jupiter.api.Test void standaloneAndSessionPagesUseOneTransportClassifier() throws Exception {
    for(var asset:java.util.List.of("managed-file-picker.js","source-api-credential.js","workflow-review.js")){
      var script=new String(ThsAssets.read(asset),java.nio.charset.StandardCharsets.UTF_8);
      assertThat(script).containsOnlyOnce("const ThsTransport =");
      assertThat(script.indexOf("const ThsTransport =")).isLessThan(script.lastIndexOf("ThsTransport"));
    }
  }

  @org.junit.jupiter.api.Test void transientPagesOfferManualAndProgressiveAutomaticReloadOnlyForReads() {
    for(int status:new int[]{500,503,507}) {
      var page=ThsErrors.html(status);
      assertThat(page.getBody()).contains("Riprova subito","sessionStorage","location.reload","setTimeout");
      assertThat(page.getHeaders().getFirst("Refresh")).isNull();
    }
    var request=new MockHttpServletRequest("GET","/trusted-human/managed-files/");
    var permanent=new it.comune.trieste.ouf.onboarding.domain.DomainFailure(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR,
        "ONB_INVALID","fixture",java.util.Map.of("retryable",false));
    assertThat(new ProblemHandler().domain(permanent,request).getBody().toString()).doesNotContain("In attesa","setTimeout");
    for(int status:new int[]{400,401,403,404,410,422,501,505})
      assertThat(ThsErrors.html(status).getBody()).doesNotContain("In attesa","setTimeout");
  }

  @ParameterizedTest
  @CsvSource({"403,Accesso negato","404,Pagina non trovata","500,verifica lo stato","503,verifica lo stato","507,verifica lo stato","599,verifica lo stato"})
  void pageErrorDispatchRendersGuidanceWithoutInternalDetail(int status,String guidance) throws Exception {
    var request = new MockHttpServletRequest("GET", "/error");
    request.addHeader("Accept", "text/html");
    request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/trusted-human/semantic/missing");
    request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
    request.setAttribute(RequestDispatcher.ERROR_MESSAGE, "internal-fixture-detail");
    var response = new MockHttpServletResponse();
    var chain = new MockFilterChain();
    new ThsErrors().thsErrorPages().getFilter().doFilter(request, response, chain);
    assertThat(chain.getRequest()).isNull();
    assertThat(response.getStatus()).isEqualTo(status);
    assertThat(response.containsHeader("Refresh")).isFalse();
    assertThat(response.getContentAsString().contains("Riprova subito")).isEqualTo(status>=500);
    assertThat(response.getContentAsString()).contains(status >= 500 ? "In attesa" : "Errore " + status, guidance)
        .doesNotContain("internal-fixture-detail","Whitelabel");
  }

  @ParameterizedTest
  @CsvSource({"/trusted-human/semantic/api/missing","/api/onboarding/v1/missing"})
  void otherErrorDispatchesKeepTheirExistingHandler(String uri) throws Exception {
    var request = new MockHttpServletRequest("GET", "/error");
    request.addHeader("Accept", "text/html");
    request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, uri);
    request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 404);
    var chain = new MockFilterChain();
    new ThsErrors().thsErrorPages().getFilter().doFilter(request, new MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).isSameAs(request);
  }
}
