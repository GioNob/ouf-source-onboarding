package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TrustedPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ouf.iam.enabled", havingValue = "true")
public class IamSecurityConfiguration {
  @Bean
  JwtDecoder jwtDecoder(
      @Value("${ouf.iam.issuer}") String issuer,
      @Value("${ouf.iam.audience}") String audience) {
    if (issuer == null || issuer.isBlank() || audience == null || audience.isBlank()) {
      throw new IllegalStateException("OUF IAM issuer and audience are required");
    }
    var decoder = NimbusJwtDecoder.withIssuerLocation(issuer).build();
    OAuth2TokenValidator<Jwt> issuerValidator = JwtValidators.createDefaultWithIssuer(issuer);
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(issuerValidator, requiredAudienceValidator(audience)));
    return decoder;
  }

  static OAuth2TokenValidator<Jwt> requiredAudienceValidator(String audience) {
    if (audience == null || audience.isBlank()) throw new IllegalArgumentException("required audience is blank");
    return jwt -> jwt.getAudience().contains(audience)
        ? OAuth2TokenValidatorResult.success()
        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "required OUF audience missing", null));
  }

  @Bean
  Converter<Jwt, ? extends AbstractAuthenticationToken> trustedJwtAuthenticationConverter(
      @Value("${ouf.iam.audience}") String audience,
      @Value("${ouf.iam.actor-type-claim:ouf_actor_type}") String actorTypeClaim) {
    return jwt -> {
      var context=verifiedPrincipal(jwt,audience,actorTypeClaim);
      Set<GrantedAuthority> authorities = new LinkedHashSet<>();
      for (String scope : context.scopes()) authorities.add(new SimpleGrantedAuthority("SCOPE_" + scope));
      return new TrustedJwtAuthenticationToken(jwt, new TrustedPrincipal(context), authorities);
    };
  }

  /** Map claims only after the caller has verified the JWT and its audience. */
  public static PrincipalContext verifiedPrincipal(Jwt jwt,String audience,String actorTypeClaim) {
    String subject = text(jwt.getClaim("ouf_subject"));
    if (subject == null) subject = jwt.getSubject();
    String tenant = text(jwt.getClaim("tenant_id"));
    String actorText = text(jwt.getClaim(actorTypeClaim));
    String acr = text(jwt.getClaim("acr"));
    if (subject == null || tenant == null || actorText == null || acr == null) {
      throw new IllegalArgumentException("required OUF identity claims are missing");
    }
    PrincipalContext.ActorType actorType;
    try {
      actorType = PrincipalContext.ActorType.valueOf(actorText);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("invalid OUF actor type", e);
    }
    String servicePrincipal = null;
    if (actorType == PrincipalContext.ActorType.SERVICE || actorType == PrincipalContext.ActorType.AI_AGENT) {
      servicePrincipal = text(jwt.getClaim("client_id"));
      if (servicePrincipal == null) servicePrincipal = text(jwt.getClaim("azp"));
    }
    if (actorType == PrincipalContext.ActorType.SERVICE && servicePrincipal == null) {
      throw new IllegalArgumentException("service principal claim is required");
    }
    Set<String> scopes = stringSet(jwt.getClaim("scope"));
    Set<String> roles = externalRoles(jwt);
    Set<String> amr = stringSet(jwt.getClaim("amr"));
    Instant authenticatedAt = instant(jwt.getClaim("auth_time"));
    var claims = new PrincipalContext.IdentityClaims(roles, acr, amr, authenticatedAt);
    return new PrincipalContext(subject, tenant, actorType, servicePrincipal, acr,
        jwt.getIssuer().toString(), audience, scopes, claims);
  }

  @Bean
  SecurityFilterChain iamSecurityFilterChain(
      HttpSecurity http,
      Converter<Jwt, ? extends AbstractAuthenticationToken> trustedJwtAuthenticationConverter) throws Exception {
    // These Authorization endpoints are stateless bearer APIs, not cookie/session APIs.
    // Therefore CSRF is disabled and state-changing requests require the explicit
    // server-side TrustedWriteProof established by the bearer authentication chain.
    http.csrf(csrf -> csrf.disable());
    http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
    http.authorizeHttpRequests(auth -> auth
        .requestMatchers(
            "/api/trusted-human/v1/authorization/**",
            "/api/trusted-human/v1/installations/**",
            "/api/trusted-human/v1/approval-challenges/**",
            "/api/onboarding/v1/sources/**",
            "/api/onboarding/v1/schema-notices",
            "/api/onboarding/v1/managed-files/**",
            "/api/onboarding/v1/source-api/recovery/**",
            "/api/internal/v1/onboarding/source-api/run-receipts/**",
            "/api/internal/v2/onboarding/row-model/pin",
            "/api/internal/v2/onboarding/row-model/source",
            "/api/internal/v2/onboarding/row-model/csv-evidence",
            "/api/internal/v1/onboarding/mapping-bundles/resolve",
            "/api/internal/v1/onboarding/mapping-evidence/resolve",
            "/api/internal/v1/onboarding/ingestion-decision",
            "/api/internal/v1/onboarding/lot-grants",
            "/api/internal/v1/onboarding/lot-candidates/resolve",
            "/api/internal/v1/onboarding/lot-runs/resolve",
            "/api/internal/v1/authorization/ingestion-decision",
            "/api/internal/v1/authorization/row-revocations",
            "/api/onboarding/v1/runtime/publications/**",
            "/api/internal/v1/onboarding/lot-outcomes",
            "/api/internal/v2/onboarding/row-model/attest",
            "/api/internal/v2/onboarding/row-model/catalog-changed",
            "/api/managed-sources/v1/files",
            "/api/internal/v1/onboarding/managed-files/content",
            "/api/internal/v1/onboarding/compatibility/ingestion-runtime",
            "/api/internal/v1/authorization/policy-bundle/**").authenticated()
        .anyRequest().permitAll());
    http.oauth2ResourceServer(oauth -> oauth.jwt(jwt -> jwt.jwtAuthenticationConverter(trustedJwtAuthenticationConverter)));
    http.addFilterAfter(new TrustedBearerPrincipalBridgeFilter(), BearerTokenAuthenticationFilter.class);
    return http.build();
  }

  private static String text(Object value) {
    if (value == null) return null;
    String text = String.valueOf(value).trim();
    return text.isEmpty() ? null : text;
  }

  private static Set<String> stringSet(Object value) {
    if (value == null) return Set.of();
    if (value instanceof String s) {
      if (s.isBlank()) return Set.of();
      var result = new LinkedHashSet<String>();
      for (String item : s.trim().split("\\s+")) if (!item.isBlank()) result.add(item);
      return Set.copyOf(result);
    }
    if (value instanceof Collection<?> values) {
      var result = new LinkedHashSet<String>();
      for (Object item : values) {
        String text = text(item);
        if (text != null) result.add(text);
      }
      return Set.copyOf(result);
    }
    return Set.of();
  }

  private static Set<String> externalRoles(Jwt jwt) {
    Object canonical=jwt.getClaim("externalRoleRefs"), legacy=jwt.getClaim("external_role_refs");
    var roles=roleArray(canonical!=null?canonical:legacy);
    if(canonical!=null && legacy!=null && !roles.equals(roleArray(legacy)))throw invalidRoles();
    return roles;
  }
  private static org.springframework.security.oauth2.core.OAuth2AuthenticationException invalidRoles(){
    return new org.springframework.security.oauth2.core.OAuth2AuthenticationException(new OAuth2Error("invalid_token","invalid external role claims",null));
  }
  private static Set<String> roleArray(Object raw){
    if(raw==null)return Set.of();
    if(!(raw instanceof Collection<?> values) || values.size()>32)throw invalidRoles();
    var roles=new LinkedHashSet<String>();int length=0;
    for(Object value:values){
      if(!(value instanceof String role) || !it.comune.trieste.ouf.onboarding.authorization.BootstrapAdministrator.validRole(role) || !roles.add(role))throw invalidRoles();
      length+=role.length()+1;
    }
    if(length>4097)throw invalidRoles();
    return Set.copyOf(roles);
  }

  private static Instant instant(Object value) {
    if (value instanceof Instant instant) return instant;
    if (value instanceof Number number) return Instant.ofEpochSecond(number.longValue());
    return null;
  }

  static final class TrustedJwtAuthenticationToken extends AbstractAuthenticationToken {
    private final Jwt jwt;
    private final TrustedPrincipal principal;

    TrustedJwtAuthenticationToken(Jwt jwt, TrustedPrincipal principal, Collection<? extends GrantedAuthority> authorities) {
      super(authorities);
      this.jwt = jwt;
      this.principal = principal;
      setAuthenticated(true);
    }

    Jwt jwt() { return jwt; }
    @Override public Object getCredentials() { return ""; }
    @Override public TrustedPrincipal getPrincipal() { return principal; }
    @Override public String getName() { return principal.getName(); }
  }

  static final class TrustedBearerPrincipalBridgeFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      var authentication = SecurityContextHolder.getContext().getAuthentication();
      if (authentication != null && authentication.isAuthenticated()
          && authentication.getPrincipal() instanceof TrustedPrincipal principal) {
        request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL, principal);
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
            && principal.context().actorType() == PrincipalContext.ActorType.HUMAN) {
          TrustedWriteProof.markStatelessBearer(request);
        }
      }
      chain.doFilter(request, response);
    }
  }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ouf.iam.enabled", havingValue = "false", matchIfMissing = true)
class IamDisabledSecurityConfiguration {
  /**
   * Suppress Spring Boot's generated default security chain when OUF IAM is not
   * enabled. The sentinel path is deliberately outside every OUF API namespace
   * and denied; real endpoints are therefore not intercepted by Spring Security
   * and retain their existing domain-level fail-closed authorization checks.
   */
  @Bean
  SecurityFilterChain iamDisabledSentinelSecurityFilterChain(HttpSecurity http) throws Exception {
    http.securityMatcher("/__ouf/iam-disabled/**");
    http.csrf(csrf -> csrf.disable());
    http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll());
    return http.build();
  }
}
