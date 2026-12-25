package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.SourceApiThs.*;
import it.comune.trieste.ouf.onboarding.application.RowVisibility;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/published-data/api")
@ConditionalOnProperty(name={"ouf.onboarding.row-model.visibility-enabled","ouf.onboarding.published-data.enabled",
    "ouf.authorization.ths.enabled"},havingValue="true")
final class VisibilityThsApi {
  private final RowVisibility service;
  VisibilityThsApi(RowVisibility service) { this.service=service; }

  @GetMapping("/publications")
  ResponseEntity<?> publications(HttpServletRequest request) {
    var actor=principal(request);
    if(request.getQueryString()!=null) return error(400,"VISIBILITY_INVALID");
    return ok(service.publications(actor));
  }

  @GetMapping("/visibility")
  ResponseEntity<?> visibility(HttpServletRequest request) {
    var actor=principal(request);
    var id=request.getParameter("practice");
    if(id==null || !id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        || request.getParameterMap().size()!=1 || request.getParameterValues("practice").length!=1)
      return error(400,"VISIBILITY_INVALID");
    var token=csrf(request);
    return ok(service.page(actor,UUID.fromString(id)).put("csrfHeader",token.getHeaderName()).put("csrfToken",token.getToken()));
  }

  @PostMapping(value={"/visibility","/visibility/decide","/visibility/confirm"},consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> post(HttpServletRequest request,@RequestBody byte[] body) {
    var actor=principal(request);
    if(request.getQueryString()!=null) return error(400,"VISIBILITY_INVALID");
    var path=request.getRequestURI();
    return ok(service.post(actor,path.substring(path.lastIndexOf('/')+1),body));
  }

  private static ResponseEntity<?> ok(Object data) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
  }
  private static ResponseEntity<?> error(int status,String code) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code));
  }
  @ExceptionHandler(DomainFailure.class) ResponseEntity<?> domain(DomainFailure f) { return error(f.status().value(),f.code()); }
  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied() { return error(403,"THS_ACCESS_DENIED"); }
}
