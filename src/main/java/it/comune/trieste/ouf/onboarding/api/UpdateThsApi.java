package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.UpdateReviewService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/updates")
@ConditionalOnProperty(name={"UPDATE_NOTICE_STORE_ENABLED","UPDATE_THS_ENABLED","ouf.authorization.ths.enabled"},havingValue="true")
public class UpdateThsApi {
  private final UpdateReviewService reviews;
  public UpdateThsApi(UpdateReviewService reviews) { this.reviews=reviews; }

  static PrincipalContext session(HttpServletRequest request) {
    if (!Boolean.TRUE.equals(request.getAttribute("ouf.permissionThsSession"))
        || !(request.getAttribute(CsrfToken.class.getName()) instanceof CsrfToken))
      throw new SecurityException("UPDATE_SESSION_REQUIRED");
    return ServletAuthorization.principal(request).context();
  }
  @ExceptionHandler(SecurityException.class)
  ResponseEntity<?> denied() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
        .body(Map.of("code","UPDATE_SESSION_REQUIRED"));
  }
  @GetMapping("/")
  public ResponseEntity<byte[]> page(HttpServletRequest request) throws IOException {
    reviews.session(session(request));
    return WorkflowThsApi.asset("update-review.html",MediaType.parseMediaType("text/html;charset=UTF-8"));
  }
  @GetMapping("/review.js")
  public ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    reviews.session(session(request));
    return WorkflowThsApi.asset("update-review.js",MediaType.valueOf("text/javascript"));
  }
  @GetMapping("/review.css")
  public ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    reviews.session(session(request));
    return WorkflowThsApi.asset("update-review.css",MediaType.valueOf("text/css"));
  }
  @GetMapping("/api/{id}")
  public ResponseEntity<?> card(HttpServletRequest request,@PathVariable UUID id) {
    var card=reviews.card(session(request),id);
    var csrf=(CsrfToken)request.getAttribute(CsrfToken.class.getName());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
        "card",card,"csrfHeader",csrf.getHeaderName(),"csrfToken",csrf.getToken()));
  }
  @PostMapping("/api/{id}")
  public ResponseEntity<?> decide(HttpServletRequest request,@PathVariable UUID id,
                                  @RequestBody UpdateReviewService.Decision command) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reviews.decide(session(request),id,command));
  }
}
