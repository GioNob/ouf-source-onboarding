package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.SourceApiThs.*;
import it.comune.trieste.ouf.onboarding.application.RowVisibility;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/published-data/api")
@ConditionalOnProperty(name={"ouf.onboarding.row-model.visibility-enabled","ouf.onboarding.published-data.enabled",
    "ouf.authorization.ths.enabled"},havingValue="true")
final class VisibilityThsApi {
  private final RowVisibility service;
  private final List<String> claims;
  VisibilityThsApi(RowVisibility service,
      @Value("${ouf.onboarding.row-model.visibility-name-claims:name,preferred_username}") List<String> claims) {
    this.service=service;
    this.claims=claims;
  }

  /** From the login of the verified session, never from the request. The identity stays the subject of the token. */
  private String name() {
    var user=((OAuth2AuthenticationToken)SecurityContextHolder.getContext().getAuthentication()).getPrincipal();
    if(user!=null) for(String claim:claims) if(user.getAttributes().get(claim) instanceof String raw) {
      String name=raw.replaceAll("\\p{C}","").strip();
      if(!name.isEmpty()) return name.substring(0,Math.min(200,name.length()));
    }
    return null;
  }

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
    var page=service.page(actor,UUID.fromString(id));
    // Only the person who approved gets this card, so the name is the one of this session.
    if(page.path("withdrawal") instanceof com.fasterxml.jackson.databind.node.ObjectNode card) card.put("approverName",name());
    return ok(page.put("csrfHeader",token.getHeaderName()).put("csrfToken",token.getToken()));
  }

  @PostMapping(value={"/visibility","/visibility/decide","/visibility/confirm","/visibility/seen","/withdraw"},consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> post(HttpServletRequest request,@RequestBody byte[] body) {
    var actor=principal(request);
    if(request.getQueryString()!=null) return error(400,"VISIBILITY_INVALID");
    var path=request.getRequestURI();
    return ok(service.post(actor,name(),path.substring(path.lastIndexOf('/')+1),body));
  }

  private static ResponseEntity<?> ok(Object data) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
  }
  private static ResponseEntity<?> error(int status,String code) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code));
  }
  @ExceptionHandler(DomainFailure.class) ResponseEntity<?> domain(DomainFailure f) { return ThsRetryAfter.apply(ResponseEntity.status(f.status()),ThsRetryAfter.seconds(f))
      .cacheControl(CacheControl.noStore()).body(Map.of("code",f.code())); }
  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied() { return error(403,"THS_ACCESS_DENIED"); }
}
