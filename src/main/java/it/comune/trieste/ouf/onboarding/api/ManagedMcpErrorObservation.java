package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.application.ManagedMcpObservation.*;

import it.comune.trieste.ouf.onboarding.application.CodelistChatProjection;
import java.util.Map;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** Project managed responses before Spring serializes either a success or a problem. */
@RestControllerAdvice
class ManagedMcpErrorObservation implements ResponseBodyAdvice<Object> {
  @Override public boolean supports(MethodParameter type,Class<? extends HttpMessageConverter<?>> converter){
    return true;
  }

  @Override public Object beforeBodyWrite(Object body,MethodParameter type,MediaType contentType,
      Class<? extends HttpMessageConverter<?>> converter,ServerHttpRequest request,ServerHttpResponse response){
    String path=request.getURI().getPath();
    boolean row=path.startsWith(RowModelApi.PATH+"/");
    if(!row && !path.startsWith("/api/internal/v1/onboarding/managed-file-mcp/")
        && !path.startsWith("/api/internal/v1/onboarding/source-revision-mcp/")) return body;
    if (body instanceof ProblemDetail problem) {
      var error=CodelistChatProjection.error(problem.getProperties());
      error.put("status",problem.getStatus());
      return with(error,State.ERROR,Reason.OWNER_ERROR);
    }
    if (body instanceof Map<?,?> map) {
      if (response instanceof ServletServerHttpResponse servlet && servlet.getServletResponse().getStatus()>=400)
        return with(CodelistChatProjection.error(map),State.ERROR,Reason.OWNER_ERROR);
      if (path.endsWith("/create") || path.endsWith("/review-read") || path.endsWith("/review-prepare")
          || path.startsWith("/api/internal/v1/onboarding/source-revision-mcp/"))
        return CodelistChatProjection.workflow(map);
    }
    return body;
  }
}
