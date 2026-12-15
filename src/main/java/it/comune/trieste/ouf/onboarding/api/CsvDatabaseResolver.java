package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.DatabaseFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/** Inspect the outer exception before MVC can select a local handler by a nested cause. */
@Component
final class CsvDatabaseResolver implements HandlerExceptionResolver, Ordered {
  @Override public int getOrder() { return HIGHEST_PRECEDENCE; }

  @Override public ModelAndView resolveException(HttpServletRequest request,HttpServletResponse response,
                                                 Object handler,Exception failure) {
    if (!CsvBinding.verified(request) || response.isCommitted()) return null;
    var diagnosis=DatabaseFailure.classify(failure);
    if (diagnosis==DatabaseFailure.NONE) return null;
    boolean temporary=diagnosis==DatabaseFailure.TEMPORARY;
    response.setStatus(temporary?503:500);
    response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
    if (temporary) response.setHeader(HttpHeaders.RETRY_AFTER,"5");
    return new ModelAndView();
  }
}
