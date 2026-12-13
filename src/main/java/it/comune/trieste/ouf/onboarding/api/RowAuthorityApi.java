package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.authorization.ServletAuthorization.principal;
import it.comune.trieste.ouf.onboarding.application.RowIngestionDecision;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.RowAuthority;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
class RowAuthorityApi {
  private final RowIngestionDecision decisions;
  private final AuthorizationPolicyRegistry registry;
  RowAuthorityApi(RowIngestionDecision decisions,AuthorizationPolicyRegistry registry) {
    this.decisions=decisions;
    this.registry=registry;
  }

  @GetMapping("/api/internal/v1/onboarding/ingestion-decision")
  ResponseEntity<?> publication(HttpServletRequest request) { return answer(request,"ONBOARDING"); }

  @GetMapping("/api/internal/v1/authorization/ingestion-decision")
  ResponseEntity<?> authorization(HttpServletRequest request) { return answer(request,"AUTHORIZATION"); }

  private ResponseEntity<?> answer(HttpServletRequest request,String producer) {
    var scopeHash=scopeHash(request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(decisions.answer(principal(request).context(),producer,scopeHash,source()));
  }

  static String scopeHash(HttpServletRequest request) {
    var query=request.getQueryString();
    long length=request.getContentLengthLong();
    if (query==null || !query.matches("scopeHash=[a-f0-9]{64}") || length>0
        || request.getHeader("Transfer-Encoding")!=null) throw new SecurityException();
    if (length<0) {
      try {
        if (request.getInputStream().read()!=-1) throw new SecurityException();
      } catch (IOException failure) {
        throw new SecurityException(failure);
      }
    }
    return query.substring("scopeHash=".length());
  }

  private static String source() {
    var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
    if (!(auth instanceof IamSecurityConfiguration.TrustedJwtAuthenticationToken token)
        || !(token.jwt().getClaims().get("source_id") instanceof String value) || value.isBlank())
      throw new SecurityException();
    return value;
  }

  @PostMapping(value="/api/internal/v1/authorization/row-revocations",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<Void> revoke(HttpServletRequest request) throws IOException {
    var actor=principal(request).context();
    var raw=request.getInputStream().readNBytes(65537);
    if (raw.length>65536) throw new SecurityException();
    var body=RowModelService.request(raw);
    if (body.size()!=7 || !body.path("revision").isIntegralNumber() || !source().equals(body.path("sourceId").textValue()))
      throw new SecurityException();
    for (String key:java.util.List.of("eventId","grant","tenant","sourceId","principal","effectiveAt"))
      if (!body.path(key).isTextual() || body.path(key).asText().isBlank()) throw new SecurityException();
    registry.revokeMapping(actor,new RowAuthority.Revocation(UUID.fromString(body.required("eventId").textValue()),
        body.required("grant").textValue(),body.required("tenant").textValue(),body.required("sourceId").textValue(),
        body.required("principal").textValue(),body.get("revision").longValue(),Instant.parse(body.required("effectiveAt").asText())));
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @ExceptionHandler({SecurityException.class,IllegalArgumentException.class,java.time.DateTimeException.class})
  ResponseEntity<Void> denied() { return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build(); }
}
