package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.http.server.*;
import org.springframework.mock.web.*;

/** Exercise the actual response advice without a servlet container or network. */
public final class ChatbotWire {
  private ChatbotWire() {}

  private static Object write(String path,int status,Object body) {
    var request=new ServletServerHttpRequest(new MockHttpServletRequest("POST","/api/internal/"+path));
    var servlet=new MockHttpServletResponse();
    servlet.setStatus(status);
    return new ManagedMcpErrorObservation().beforeBodyWrite(body,null,MediaType.APPLICATION_JSON,null,
        request,new ServletServerHttpResponse(servlet));
  }

  public static Object workflow(String path,Object body) {
    return write("v1/onboarding/managed-file-mcp/"+path,200,body);
  }

  public static Object error(String privateText) {
    var problem=ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY,privateText);
    problem.setProperty("code","ONB_UNIT_REJECTED");
    problem.setProperty("rejection",Map.of("code","XLSX_HEADER_INVALID","at",privateText));
    return write("v1/onboarding/managed-file-mcp/preview",422,problem);
  }

  public static Object rejected(RuntimeException failure) {
    var api=new RowModelApi(null,null);
    var response=failure instanceof DomainFailure domain?api.failure(domain):api.invalid((IllegalArgumentException)failure);
    return write("v2/onboarding/row-model/propose",response.getStatusCode().value(),response.getBody());
  }

  public static Object waiting(String privateText) {
    var response=new RowModelApi(null,null).failure(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,
        "CSV_SERVICE_WAIT",privateText,Map.of("retryable",true,"retryAfter",15)));
    return write("v2/onboarding/row-model/propose",response.getStatusCode().value(),response.getBody());
  }
}
