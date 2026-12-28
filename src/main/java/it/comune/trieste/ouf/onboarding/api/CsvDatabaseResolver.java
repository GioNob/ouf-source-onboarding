package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.DatabaseFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/** Inspect the outer exception before MVC can select a local handler by a nested cause. */
@Component
final class CsvDatabaseResolver implements HandlerExceptionResolver, Ordered {
  // Spring searches getCause() for handler matches. Only this resolver may inspect the original.
  static final class Denied extends ResponseStatusException {
    private final Exception original;

    Denied(String reason,Exception original) {
      super(HttpStatus.FORBIDDEN,reason);
      this.original=original;
    }
  }

  @Override public int getOrder() { return HIGHEST_PRECEDENCE; }

  @Override public ModelAndView resolveException(HttpServletRequest request,HttpServletResponse response,
                                                 Object handler,Exception failure) {
    boolean permissions=handler instanceof org.springframework.web.method.HandlerMethod method
        && (method.getBeanType()==PermissionThsApi.class||method.getBeanType()==PermissionProposalApi.class
            ||method.getBeanType()==AuthorizationAdminApi.class && request.getRequestURI().startsWith(
                request.getContextPath()+"/api/trusted-human/v1/authorization/permission-proposals"));
    boolean certificates=handler instanceof org.springframework.web.method.HandlerMethod endpoint
        && (endpoint.getBeanType()==CertificateSettingsThsApi.class || endpoint.getBeanType()==CertificateSettingsInternalApi.class);
    if ((!permissions&&!certificates&&!CsvBinding.verified(request)) || response.isCommitted()) return null;
    var original=failure instanceof Denied denied?denied.original:failure;
    if (original instanceof SecurityException) return null;
    var diagnosis=DatabaseFailure.classify(original);
    if (diagnosis==DatabaseFailure.NONE) return null;
    boolean temporary=diagnosis==DatabaseFailure.TEMPORARY;
    response.setStatus(temporary?503:500);
    response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
    // The least wait. The callers are services with a growing wait of their own.
    if (temporary) response.setHeader(HttpHeaders.RETRY_AFTER,"1");
    if (temporary&&permissions) response.setHeader("X-OUF-Permission-Wait","database");
    return new ModelAndView();
  }
}
