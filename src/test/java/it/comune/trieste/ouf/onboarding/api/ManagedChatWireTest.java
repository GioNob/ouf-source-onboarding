package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.http.server.*;
import org.springframework.mock.web.*;

class ManagedChatWireTest {
  private final ManagedMcpErrorObservation wire=new ManagedMcpErrorObservation();
  private static final String SENTINEL="192.0.2.173 02:00:00:89:05:AB FW_SENT_899 SHEET_SENT_899 13.7654321";

  @Test void noRawErrorsOrReplayedReviewFields() throws Exception {
    for (var route:List.of("managed-file-mcp/preview","managed-file-mcp/review-read","managed-file-mcp/create",
        "managed-file-mcp/review-prepare","source-revision-mcp/prepare","source-revision-mcp/read")) {
      var request=new ServletServerHttpRequest(new MockHttpServletRequest("POST","/api/internal/v1/onboarding/"+route));
      var servlet=new MockHttpServletResponse();
      var response=new ServletServerHttpResponse(servlet);
      var problem=ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,SENTINEL);
      problem.setProperty("code","ONB_BAD_REQUEST");
      problem.setProperty("unknown",SENTINEL);
      var body=Map.of("state","IN_REVIEW","unknown",SENTINEL,"diagnostics",List.of(SENTINEL),
          "next",Map.of("action","POLL","userMessage",SENTINEL,"future",SENTINEL));
      var json=new ObjectMapper();
      servlet.setStatus(400);
      for (var failure:List.of(body,problem)) {
        var result=wire.beforeBodyWrite(failure,null,MediaType.APPLICATION_JSON,null,request,response);
        assertFalse(json.writeValueAsString(result).contains(SENTINEL));
        assertEquals("ERROR",json.valueToTree(result).path("workflowState").asText());
      }
      if (!route.endsWith("/preview")) {
        servlet.setStatus(200);
        var result=json.valueToTree(wire.beforeBodyWrite(body,null,MediaType.APPLICATION_JSON,null,request,response));
        assertEquals("IN_REVIEW",result.path("state").asText());
        assertFalse(result.toString().contains(SENTINEL));
      }
    }
  }
}
