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
  // Only fixed application codes can cross this boundary. Parser messages can include file contents.
  private static final java.util.Set<String> REQUEST_CODES=java.util.Set.of(
      "API_NATIVE_DRIFT","API_TYPE_UNSUPPORTED","AUTH_CAPABILITY_REGISTRATION_INVALID",
      "AUTH_CAPABILITY_REVISION_INVALID","AUTH_CAPABILITY_REVISION_TARGET_INVALID","AUTH_CSV_ID_CONFLICT",
      "AUTH_CSV_MANAGED_GRANTS_PROTECTED","AUTH_CSV_TEMPLATE_INVALID","AUTH_FEEDBACK_INVALID",
      "AUTH_GRANT_NOT_FOUND","AUTH_IDEMPOTENCY_REQUIRED","AUTH_INSTALLATION_REQUIRED",
      "AUTH_POLICY_DUPLICATE_ENTRY","AUTH_POLICY_ENTRIES_INVALID","AUTH_POLICY_INVALID",
      "AUTH_POLICY_SERVICE_CONFLICT","AUTH_POLICY_SERVICE_REQUIRED","AUTH_POLICY_TOO_LARGE",
      "AUTH_PROPOSAL_GRANT_INVALID","AUTH_PROPOSAL_INVALID","AUTH_PROPOSAL_NO_CHANGE","AUTH_RENEW_DATE_ONLY",
      "AUTH_RENEW_FROM_REQUIRED","AUTH_RENEW_INVALID_EXPIRY","AUTH_REVIEW_INVALID_INPUT",
      "AUTH_REVIEW_ROLE_INVALID","AUTH_REVIEW_SELECTOR_OR_LIMIT_INVALID","AUTH_REVOKE_MUST_NOT_HAVE_GRANT",
      "AUTH_ROLE_ASSIGNMENT_INVALID","AUTH_ROLE_CAPABILITY_INVALID","AUTH_ROLE_DUPLICATE","AUTH_ROLE_INVALID",
      "AUTH_ROLE_ISSUER_MISMATCH","AUTH_ROLE_LIMIT","AUTH_ROLE_MANAGED_GRANTS_PROTECTED",
      "AUTH_ROLE_PERMISSION_DUPLICATE","AUTH_ROLE_PROPOSAL_INVALID","AUTH_ROLE_PROTECTED_AUTHORITY",
      "AUTH_ROLE_SELECTOR_INVALID","AUTH_ROLE_SELECTOR_IN_PERMISSION","AUTH_ROLE_TENANT_REQUIRED",
      "AUTH_ROLE_VALIDITY_INVALID","AUTH_SIMULATION_CONTEXT_LIMIT","AUTH_SIMULATION_CONTEXT_REQUIRED",
      "AUTH_SIMULATION_ROLES_LIMIT","AUTH_SIMULATION_ROLE_INVALID","AUTH_TRANSFER_INVALID",
      "AUTH_UNEXPECTED_EXPIRY","CODELIST_CRITERION","CODELIST_DOUBTS_INVALID","CSV_CONSTRUCTOR","CSV_DIALECT",
      "CSV_LOCAL_KEY_INVALID","CSV_MEANING_SELECTION_INVALID","CSV_READER_BINDING_MISMATCH",
      "CSV_READING_LIMITS","CSV_STATE","INSTALLATION_ACTIVE_PRECONDITION_INVALID",
      "INSTALLATION_ACTOR_REQUIRED","INSTALLATION_CONFIGURATION_INVALID","INSTALLATION_CORRELATION_REQUIRED",
      "INSTALLATION_EXPORT_ACTOR_REQUIRED","INSTALLATION_EXPORT_CORRELATION_REQUIRED",
      "INSTALLATION_ID_REQUIRED","JSON_INVALID","ONB_API_CUSTODY_CONFIGURATION_INVALID",
      "ONB_API_EXTRACTION_INVALID","ONB_API_PLAINTEXT_FORBIDDEN","ONB_CANONICAL_MAPPING_INCOMPLETE",
      "ONB_PUBLICATION_ENVELOPE_LIMIT_INVALID","ONB_READINESS_GATEWAY_INVALID","ONB_RETRY_DELAY_INVALID",
      "ONB_REVISION_ARGUMENTS_INVALID","ONB_UNIT_REJECTED","ONB_WEIGHTED_IDENTITY_INVALID",
      "PICKER_GATEWAY_UPLOAD_INVALID","PUBLISHED_DATA_INVALID","REPORT_FIELD","ROW_ARGUMENTS","ROW_CANDIDATE",
      "ROW_COMMAND","ROW_COMPATIBILITY","ROW_EXECUTION_PINS","ROW_HEADERS","ROW_ID","ROW_IDEMPOTENCY",
      "ROW_PROFILE_DRIFT","ROW_PROFILE_REQUIRED","ROW_READING","ROW_REASON","ROW_ROUTE","ROW_VERSION",
      "ROW_VIEW","SEMANTIC_REQUIRED","THS_INGESTION_GATEWAY_INVALID","THS_PROFILE_GATEWAY_INVALID",
      "THS_RESOLUTION_GATEWAY_INVALID","THS_TABLE_REVIEW_LIMIT_INVALID","THS_TABLE_REVIEW_OWNER_URL_INVALID",
      "THS_WORKFLOW_GATEWAY_INVALID","THS_WORKFLOW_INVALID","TRANSFORM_TYPE","VALUE_EVIDENCE_MISSING");

  @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<ProblemDetail> bad(IllegalArgumentException e,HttpServletRequest request){
    String code=e.getMessage();
    String detail=code!=null && REQUEST_CODES.contains(code)?code:"Invalid request";
    ProblemDetail p=ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,detail);
    p.setTitle("ONB_BAD_REQUEST");p.setProperty("code","ONB_BAD_REQUEST");
    if(e instanceof it.comune.trieste.ouf.onboarding.authorization.PermissionExpiry.InvalidExpiry invalid)
      p.setProperty("groups",invalid.groups);
    p.setProperty("correlationId",correlation(request));p.setProperty("violations",java.util.List.of());return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);}
  private static final java.util.Set<String> CONSTRAINTS=java.util.Set.of(
      "Max","Min","NotBlank","NotEmpty","NotNull","Pattern","Positive","Size","typeMismatch");
  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<ProblemDetail> validation(MethodArgumentNotValidException e,HttpServletRequest request){
    ProblemDetail p=ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,"Request validation failed");
    p.setTitle("ONB_BAD_REQUEST");p.setProperty("code","ONB_BAD_REQUEST");p.setProperty("correlationId",correlation(request));
    p.setProperty("violations",e.getBindingResult().getFieldErrors().stream().map(x->{
      String code=x.getCode();
      return java.util.Map.of("field",x.getField(),"code",code!=null && CONSTRAINTS.contains(code)?code:"INVALID_VALUE",
          "message","Invalid field value");
    }).toList());
    return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);
  }
  @ExceptionHandler(DataAccessException.class) ResponseEntity<?> database(DataAccessException e,HttpServletRequest request){return infrastructure("ONB_PERSISTENCE_FAILURE","The onboarding persistence operation failed",e,request);}
  @ExceptionHandler(RestClientException.class) ResponseEntity<?> downstream(RestClientException e,HttpServletRequest request){return infrastructure("ONB_DEPENDENCY_FAILURE","A required governed dependency failed",e,request);}
  private static ResponseEntity<?> infrastructure(String code,String detail,Exception ignored,HttpServletRequest request){
    if (ThsErrors.isPage(request,request.getRequestURI())) return ThsErrors.html(503);
    ProblemDetail p=ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,detail);p.setTitle(code);p.setProperty("code",code);p.setProperty("correlationId",correlation(request));return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);}
  private static String correlation(HttpServletRequest r){return CorrelationFilter.get(r);}
}
