package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.*;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
class CsvBinding {
  private static final String VERIFIED=CsvBinding.class.getName()+".verified";

  static void markVerified(HttpServletRequest request) { request.setAttribute(VERIFIED,Boolean.TRUE); }

  static boolean verified(HttpServletRequest request) {
    return Boolean.TRUE.equals(request.getAttribute(VERIFIED));
  }

  static final String CSV_PIN="ouf.onboarding.row-control.csv-gateway-cert-sha256";

  @org.springframework.beans.factory.annotation.Autowired
  void configure(@Value("${ouf.onboarding.row-model.enabled:false}") boolean enabled,
                 @Value("${ouf.onboarding.row-model.v2-enabled:false}") boolean v2,
                 @Value("${"+CSV_PIN+":}") String pin) {
    if(enabled && v2 && !pin.matches("[0-9a-f]{64}"))
      throw new IllegalStateException("Missing or invalid "+CSV_PIN);
    authorizationPeer=pin;
  }

  static final String HEADER="X-OUF-Source-Binding";

  // MVC also binds name[] and may join repeated parameters into a single String.
  static boolean singleParameter(HttpServletRequest request,String name,String value) {
    var values=request.getParameterValues(name);
    return request.getParameterMap().size()==1 && values!=null && values.length==1
        && value!=null && !value.isBlank() && value.equals(values[0]);
  }

  @Value("${ouf.onboarding.row-control.periodic-gateway-sha256:}") private String peer="";
  private String authorizationPeer="";
  @Value("${ouf.onboarding.row-model.workload-tenant:}") private String tenant="";

  // Only an absent claim selects CSV. Gateway validates the caller's leaf, we pin Gateway's own leaf.
  String source(HttpServletRequest request,String scope) {
    return source(request,scope,scope.startsWith("ouf.authorization.")?"sha256:"+authorizationPeer:peer);
  }

  String source(HttpServletRequest request,String scope,String fingerprint) {
    if(!(SecurityContextHolder.getContext().getAuthentication() instanceof
        IamSecurityConfiguration.TrustedJwtAuthenticationToken token) || !token.isAuthenticated())
      throw new SecurityException();
    var jwt=token.jwt();
    var claims=jwt.getClaims();
    var headers=Collections.list(request.getHeaders(HEADER));
    if(claims.containsKey("source_id")) {
      if(!headers.isEmpty()) throw new SecurityException();
      return RowAuthorityApi.source();
    }
    var actor=token.getPrincipal().context();
    var client=actor.servicePrincipalId();
    var now=Instant.now();
    if(!headers.equals(List.of("OWNER")) || !request.isSecure() || !RowAuthorityApi.trustedPeer(request,fingerprint)
        || tenant.isBlank() || !tenant.equals(actor.tenantId()) || !tenant.equals(claims.get("tenant_id"))
        || !actor.equals(ServletAuthorization.principal(request).context())
        || actor.actorType()!=PrincipalContext.ActorType.SERVICE || !"SERVICE".equals(claims.get("ouf_actor_type"))
        || !actor.scopes().equals(Set.of(scope)) || !scope.equals(claims.get("scope"))
        || !client.equals(claims.getOrDefault("client_id",claims.get("azp")))
        || !client.equals(claims.getOrDefault("azp",claims.get("client_id")))
        || jwt.getExpiresAt()==null || !now.isBefore(jwt.getExpiresAt())
        || jwt.getNotBefore()!=null && now.isBefore(jwt.getNotBefore())) throw new SecurityException();
    markVerified(request);
    return null;
  }

  void csv(HttpServletRequest request,String scope) {
    if(source(request,scope)!=null) throw new SecurityException();
  }
}
