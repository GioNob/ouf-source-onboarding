package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.authorization.ServletAuthorization.principal;
import it.comune.trieste.ouf.onboarding.application.RowIngestionDecision;
import it.comune.trieste.ouf.onboarding.application.TlsIdentity;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import it.comune.trieste.ouf.onboarding.application.SourceApiFetchPort;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.RowAuthority;
import jakarta.servlet.http.HttpServletRequest;
import it.comune.trieste.ouf.onboarding.application.CsvExecutionAccess;
import org.springframework.beans.factory.annotation.Autowired;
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
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowAuthorityApi.class);
  @Autowired private CsvBinding binding;
  @Autowired private CsvExecutionAccess access;
  private final RowIngestionDecision decisions;
  private final AuthorizationPolicyRegistry registry;
  @Value("${ouf.onboarding.row-control.periodic-gateway-sha256:}") private String peer="";
  @Value("${ouf.authorization.row-control.revocation-client:}") private String revoker="";
  @Value("${ouf.authorization.row-control.revocation-scope:}") private String revokeScope="";
  @Value("${ouf.authorization.row-control.revocation-gateway-sha256:}") private String revokeGateway="";
  RowAuthorityApi(RowIngestionDecision decisions,AuthorizationPolicyRegistry registry) {
    this.decisions=decisions;
    this.registry=registry;
  }

  static com.fasterxml.jackson.databind.node.ObjectNode write(HttpServletRequest request,byte[] raw) {
    var keys=java.util.Collections.list(request.getHeaders("Idempotency-Key"));
    if (request.getQueryString()!=null || keys.size()!=1) throw new IllegalArgumentException();
    return RowIngestionDecision.writeRequest(raw,keys.getFirst());
  }

  @PostMapping(value="/api/internal/v1/onboarding/lot-grants",consumes=MediaType.APPLICATION_JSON_VALUE,
      produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> grant(HttpServletRequest request) throws IOException {
    var actor=principal(request).context();
    String capability="ouf.onboarding.lot-grant.request";
    if (request.getQueryString()!=null) return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
    String source=binding.source(request,capability);
    verifyService(request,actor,capability,peer);
    var raw=request.getInputStream().readNBytes(65537);
    if (raw.length>65536) return ResponseEntity.status(413).cacheControl(CacheControl.noStore()).build();
    com.fasterxml.jackson.databind.node.ObjectNode body;
    try {
      body=write(request,raw);
      RowIngestionDecision.validateGrantRequest(body);
    } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
      return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
    }
    boolean csv=source==null;
    if(csv!=(body.size()==4)) throw new SecurityException();
    if(csv) source=access.grant(actor,body);
    else if(access.practice(source)) throw new SecurityException();
    if (!source.equals(body.at("/lot/scope/sourceId").textValue())
        || !actor.tenantId().equals(body.at("/lot/scope/tenant").textValue())) throw new SecurityException();
    var pair=csv?decisions.csvGrant(actor,source,body):decisions.periodicGrant(actor,source,body);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
        .body(RowIngestionDecision.wire(pair));
  }

  @GetMapping("/api/internal/v1/onboarding/ingestion-decision")
  ResponseEntity<?> publication(HttpServletRequest request) { return answer(request,"ONBOARDING"); }

  @GetMapping("/api/internal/v1/authorization/ingestion-decision")
  ResponseEntity<?> authorization(HttpServletRequest request) { return answer(request,"AUTHORIZATION"); }

  private ResponseEntity<?> answer(HttpServletRequest request,String producer) {
    var scopeHash=scopeHash(request);
    var actor=principal(request).context();
    var source=binding.source(request,"ouf."+producer.toLowerCase(java.util.Locale.ROOT)+".ingestion-decision.read");
    if(source==null) {
      if(request.getHeader("Idempotency-Key")!=null) throw new SecurityException();
      if("ONBOARDING".equals(producer)) access.notice(actor,scopeHash,request.getHeader("X-OUF-Lot-State"));
      source=access.decision(actor,producer,scopeHash);
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(decisions.csvAnswer(actor,producer,scopeHash,source));
    }
    if(access.practice(source)) throw new SecurityException();
    boolean trusted=trustedPeer(request,peer);
    if (trusted) CsvBinding.markVerified(request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(decisions.answer(actor,producer,scopeHash,source,trusted));
  }

  @PostMapping("/api/internal/v1/onboarding/lot-candidates/resolve")
  ResponseEntity<?> candidate(HttpServletRequest request) throws IOException {
    return confirm(request,true);
  }

  @PostMapping("/api/internal/v1/onboarding/lot-runs/resolve")
  ResponseEntity<?> run(HttpServletRequest request) throws IOException {
    return confirm(request,false);
  }

  private ResponseEntity<?> confirm(HttpServletRequest request,boolean candidate) throws IOException {
    binding.csv(request,candidate?CsvExecutionAccess.CANDIDATE:CsvExecutionAccess.RUN);
    if(request.getQueryString()!=null || request.getHeader("Idempotency-Key")!=null
        || request.getContentType()==null || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(request.getContentType())))
      throw new SecurityException();
    int limit=4096;
    var raw=request.getInputStream().readNBytes(limit+1);
    if(raw.length>limit) throw new SecurityException();
    var body=RowModelService.request(raw);
    var actor=principal(request).context();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(!candidate?access.run(actor,body):body.has("contract")?access.recheck(actor,body):access.candidate(actor,body));
  }

  @ExceptionHandler({SourceApiFetchPort.Failure.class,SecurityException.class,IllegalArgumentException.class,
      java.time.DateTimeException.class})
  ResponseEntity<Void> dependency(RuntimeException failure,HttpServletRequest request) {
    if(CsvBinding.verified(request) && failure instanceof SourceApiFetchPort.Failure dependency
        && dependency.transientFailure()) {
      return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
          .header(HttpHeaders.RETRY_AFTER,Long.toString(dependency.callerWait())).build();
    }
    // The caller only learns that it was refused. The operator needs the check that refused it.
    LOG.warn("ROW_AUTHORITY_REFUSED path={} cause={}",request.getRequestURI(),trace(failure));
    return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
  }

  /** Types, public codes and lines of our own code. Never a message, which may hold a value. */
  static String trace(Throwable failure) {
    var out=new StringBuilder();
    for (int depth=0;failure!=null && depth<4;depth++,failure=failure.getCause()) {
      if (depth>0) out.append(" < ");
      out.append(failure.getClass().getSimpleName());
      String code=failure.getMessage();
      if (code!=null && code.matches("[A-Z][A-Z0-9_]{1,63}")) out.append(':').append(code);
      java.util.Arrays.stream(failure.getStackTrace()).filter(f->f.getClassName().startsWith("it.comune.trieste.ouf.")).limit(3)
          .forEach(f->out.append(" at ").append(f.getFileName()).append(':').append(f.getLineNumber()));
    }
    return out.toString();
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

  static String source() {
    var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
    if (!(auth instanceof IamSecurityConfiguration.TrustedJwtAuthenticationToken token)
        || !(token.jwt().getClaims().get("source_id") instanceof String value) || value.isBlank()
        || !value.matches("(?U)[^\\s\\p{Cntrl}]+"))
      throw new SecurityException();
    var claims=token.jwt().getClaims();
    if (claims.containsKey("azp") && claims.containsKey("client_id")
        && !java.util.Objects.equals(claims.get("azp"),claims.get("client_id"))) throw new SecurityException();
    return value;
  }

  static void verifyRevoker(HttpServletRequest request,it.comune.trieste.ouf.authorization.PrincipalContext actor,
                            String client,String scope,String fingerprint) {
    if (!RowAuthority.validRevoker(client,scope,fingerprint)) throw new SecurityException();
    verifyWriter(request,actor,client,scope,fingerprint);
  }

  static void verifyWriter(HttpServletRequest request,it.comune.trieste.ouf.authorization.PrincipalContext actor,
                           String client,String scope,String fingerprint) {
    if (client.isBlank() || !client.equals(actor.servicePrincipalId())) throw new SecurityException();
    verifyService(request,actor,scope,fingerprint);
  }

  static void verifyService(HttpServletRequest request,it.comune.trieste.ouf.authorization.PrincipalContext actor,
                                    String scope,String fingerprint) {
    if (request.getQueryString()!=null || scope.isBlank() || scope.matches(".*\\s.*")
        || actor.actorType()!=it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE
        || !actor.scopes().equals(java.util.Set.of(scope))
        || !trustedPeer(request,fingerprint)) throw new SecurityException();
    CsvBinding.markVerified(request);
  }

  static boolean trustedPeer(HttpServletRequest request,String fingerprint) {
    if (fingerprint.isBlank()
        || !(request.getAttribute("jakarta.servlet.request.X509Certificate") instanceof java.security.cert.X509Certificate[] chain)
        || chain.length==0) return false;
    try {
      return ("sha256:"+TlsIdentity.of(chain[0])).equals(fingerprint);
    } catch (java.security.GeneralSecurityException invalid) { return false; }
  }

  @PostMapping(value="/api/internal/v1/authorization/row-revocations",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<Void> revoke(HttpServletRequest request) throws IOException {
    var actor=principal(request).context();
    verifyRevoker(request,actor,revoker,revokeScope,revokeGateway);
    var raw=request.getInputStream().readNBytes(65537);
    if (raw.length>65536) return ResponseEntity.status(413).cacheControl(CacheControl.noStore()).build();
    var body=RowModelService.request(raw);
    if (body.size()!=7 || !body.path("revision").isIntegralNumber() || body.path("revision").longValue()<1
        || !body.path("revision").canConvertToLong() || !actor.tenantId().equals(body.path("tenant").textValue()))
      throw new SecurityException();
    for (String key:java.util.List.of("eventId","grant","tenant","sourceId","principal","effectiveAt"))
      if (!body.path(key).isTextual() || body.path(key).asText().isBlank()) throw new SecurityException();
    var id=UUID.fromString(body.required("eventId").textValue());
    if (id.equals(new UUID(0,0)) || !id.toString().equals(body.get("eventId").textValue())
        || !body.get("effectiveAt").asText().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-5][0-9](\\.[0-9]{1,6})?Z"))
      throw new SecurityException();
    var source=binding.source(request,revokeScope,revokeGateway);
    if(source!=null && !source.equals(body.get("sourceId").asText())) throw new SecurityException();
    registry.revokeMapping(actor,new RowAuthority.Revocation(id,
        body.required("grant").textValue(),body.required("tenant").textValue(),body.required("sourceId").textValue(),
        body.required("principal").textValue(),body.get("revision").longValue(),Instant.parse(body.required("effectiveAt").asText())),source==null);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @ExceptionHandler(DomainFailure.class)
  ResponseEntity<Void> paused(DomainFailure failure) {
    var reply=ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore());
    if (failure.properties().get("retryAfter") instanceof Number seconds)
      reply.header(HttpHeaders.RETRY_AFTER,Long.toString(seconds.longValue()));
    return reply.build();
  }
}
