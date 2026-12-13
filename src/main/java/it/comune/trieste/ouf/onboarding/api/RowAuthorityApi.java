package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.authorization.ServletAuthorization.principal;
import it.comune.trieste.ouf.onboarding.application.RowIngestionDecision;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import it.comune.trieste.ouf.onboarding.application.SourceApiFetchPort;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.RowAuthority;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
class RowAuthorityApi {
  private final RowIngestionDecision decisions;
  private final AuthorizationPolicyRegistry registry;
  @Value("${ouf.authorization.row-control.revocation-client:}") private String revoker="";
  @Value("${ouf.authorization.row-control.revocation-scope:}") private String revokeScope="";
  @Value("${ouf.authorization.row-control.revocation-gateway-sha256:}") private String revokeGateway="";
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
    var claims=token.jwt().getClaims();
    if (claims.containsKey("azp") && claims.containsKey("client_id")
        && !java.util.Objects.equals(claims.get("azp"),claims.get("client_id"))) throw new SecurityException();
    return value;
  }

  static void verifyRevoker(HttpServletRequest request,it.comune.trieste.ouf.authorization.PrincipalContext actor,
                            String client,String scope,String fingerprint) {
    if (request.getQueryString()!=null || !RowAuthority.validRevoker(client,scope,fingerprint)
        || actor.actorType()!=it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE
        || !client.equals(actor.servicePrincipalId()) || !actor.scopes().equals(java.util.Set.of(scope))
        || !(request.getAttribute("jakarta.servlet.request.X509Certificate") instanceof java.security.cert.X509Certificate[] chain)
        || chain.length==0) throw new SecurityException();
    try {
      chain[0].checkValidity();
      var digest=java.security.MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
      if (!("sha256:"+java.util.HexFormat.of().formatHex(digest)).equals(fingerprint)) throw new SecurityException();
    } catch (java.security.GeneralSecurityException invalid) { throw new SecurityException(); }
  }

  @PostMapping(value="/api/internal/v1/authorization/row-revocations",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<Void> revoke(HttpServletRequest request) throws IOException {
    var actor=principal(request).context();
    verifyRevoker(request,actor,revoker,revokeScope,revokeGateway);
    var raw=request.getInputStream().readNBytes(65537);
    if (raw.length>65536) return ResponseEntity.status(413).cacheControl(CacheControl.noStore()).build();
    var body=RowModelService.request(raw);
    if (body.size()!=7 || !body.path("revision").isIntegralNumber() || body.path("revision").longValue()<1
        || !source().equals(body.path("sourceId").textValue()) || !actor.tenantId().equals(body.path("tenant").textValue()))
      throw new SecurityException();
    for (String key:java.util.List.of("eventId","grant","tenant","sourceId","principal","effectiveAt"))
      if (!body.path(key).isTextual() || body.path(key).asText().isBlank()) throw new SecurityException();
    var id=UUID.fromString(body.required("eventId").textValue());
    if (id.equals(new UUID(0,0)) || !id.toString().equals(body.get("eventId").textValue())
        || !body.get("effectiveAt").asText().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-5][0-9](\\.[0-9]{1,6})?Z"))
      throw new SecurityException();
    registry.revokeMapping(actor,new RowAuthority.Revocation(id,
        body.required("grant").textValue(),body.required("tenant").textValue(),body.required("sourceId").textValue(),
        body.required("principal").textValue(),body.get("revision").longValue(),Instant.parse(body.required("effectiveAt").asText())));
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @ExceptionHandler(DomainFailure.class)
  ResponseEntity<Void> paused(DomainFailure failure) {
    var reply=ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore());
    if (failure.properties().get("retryAfter") instanceof Number seconds)
      reply.header(HttpHeaders.RETRY_AFTER,Long.toString(seconds.longValue()));
    return reply.build();
  }

  @ExceptionHandler({SecurityException.class,IllegalArgumentException.class,java.time.DateTimeException.class,
      SourceApiFetchPort.Failure.class})
  ResponseEntity<Void> denied() { return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build(); }
}
