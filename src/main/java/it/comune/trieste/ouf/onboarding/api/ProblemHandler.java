package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.dao.DataAccessException;
import org.springframework.web.client.RestClientException;

@RestControllerAdvice
public class ProblemHandler {
  @ExceptionHandler(DomainFailure.class) ResponseEntity<?> domain(DomainFailure e,HttpServletRequest request){
    if (ThsErrors.isPage(request,request.getRequestURI())) return ThsErrors.html(e.status().value(),
        !Boolean.FALSE.equals(e.properties().get("retryable")),
        e.properties().get("retryAfter") instanceof Number seconds ? Math.max(0,seconds.intValue()) : 0);
    ProblemDetail p=ProblemDetail.forStatusAndDetail(e.status(),e.getMessage());p.setType(URI.create("urn:ouf:onboarding:error:"+e.code().toLowerCase().replace('_','-')));p.setTitle(e.code());e.properties().forEach(p::setProperty);p.setProperty("code",e.code());p.setProperty("correlationId",correlation(request));return waiting(ResponseEntity.status(e.status()),e).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);}
  /** A wait says for how long, in the header too. */
  static ResponseEntity.BodyBuilder waiting(ResponseEntity.BodyBuilder reply,DomainFailure e){
    if(Boolean.TRUE.equals(e.properties().get("retryable")) && e.properties().get("retryAfter") instanceof Number seconds)
      reply.header(HttpHeaders.RETRY_AFTER,Long.toString(seconds.longValue()));
    return reply;
  }
  @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<ProblemDetail> bad(Exception e,HttpServletRequest request){ProblemDetail p=ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,"Invalid request");p.setTitle("ONB_BAD_REQUEST");p.setProperty("code","ONB_BAD_REQUEST");
    if(e instanceof it.comune.trieste.ouf.onboarding.authorization.PermissionExpiry.InvalidExpiry invalid)
      p.setProperty("groups",invalid.groups);
    p.setProperty("correlationId",correlation(request));p.setProperty("violations",java.util.List.of());return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);}
  @ExceptionHandler(MethodArgumentNotValidException.class) ResponseEntity<ProblemDetail> validation(MethodArgumentNotValidException e,HttpServletRequest request){ProblemDetail p=ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,"Request validation failed");p.setTitle("ONB_BAD_REQUEST");p.setProperty("code","ONB_BAD_REQUEST");p.setProperty("correlationId",correlation(request));p.setProperty("violations",e.getBindingResult().getFieldErrors().stream().map(x->java.util.Map.of("field",x.getField(),"code","INVALID_VALUE","message","Invalid field value")).toList());return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);}
  @ExceptionHandler(DataAccessException.class) ResponseEntity<?> database(DataAccessException e,HttpServletRequest request){return infrastructure("ONB_PERSISTENCE_FAILURE","The onboarding persistence operation failed",e,request);}
  @ExceptionHandler(RestClientException.class) ResponseEntity<?> downstream(RestClientException e,HttpServletRequest request){return infrastructure("ONB_DEPENDENCY_FAILURE","A required governed dependency failed",e,request);}
  private static ResponseEntity<?> infrastructure(String code,String detail,Exception ignored,HttpServletRequest request){
    if (ThsErrors.isPage(request,request.getRequestURI())) return ThsErrors.html(503);
    ProblemDetail p=ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,detail);p.setTitle(code);p.setProperty("code",code);p.setProperty("correlationId",correlation(request));return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);}
  private static String correlation(HttpServletRequest r){return CorrelationFilter.get(r);}
}
