package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/onboarding/api")
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled","ouf.onboarding.row-model.csv-version-enabled"},havingValue="true")
public class RowCsvVersionThsApi {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowCsvVersionThsApi.class);
  static final String REVIEWER="ouf.csvReviewer";
  private final CsvDestinationSelection selections;
  private final RowCsvPractice practices;

  RowCsvVersionThsApi(CsvDestinationSelection selections,RowCsvPractice practices) {
    this.selections=selections;
    this.practices=practices;
  }

  private static int parameter(HttpServletRequest request,String name) {
    String value=request.getParameter(name);
    if(value==null || request.getParameterValues(name).length!=1 || !value.matches("0|[1-9][0-9]{0,6}"))
      throw new IllegalArgumentException("ROW_ARGUMENTS");
    return Integer.parseInt(value);
  }

  @GetMapping("/destinations/{selectionRef}")
  ResponseEntity<?> destinations(@PathVariable String selectionRef,HttpServletRequest request) {
    if(request.getParameterMap().size()!=2) throw new IllegalArgumentException("ROW_ARGUMENTS");
    return ok(selections.page(SourceApiThs.principal(request),CsvHuman.id(selectionRef),
        parameter(request,"offset"),parameter(request,"limit")));
  }

  @PostMapping(value="/destinations/{selectionRef}/choose",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> choose(@PathVariable String selectionRef,HttpServletRequest request) {
    return ok(selections.choose(SourceApiThs.principal(request),CsvHuman.id(selectionRef),body(request)));
  }

  private static byte[] body(HttpServletRequest request) {
    SourceApiThs.csrf(request);
    if(request.getQueryString()!=null) throw new IllegalArgumentException("ROW_ARGUMENTS");
    try {
      var bytes=request.getInputStream().readNBytes(65537);
      if(bytes.length>65536) throw new IllegalArgumentException("ROW_SIZE");
      return bytes;
    } catch(java.io.IOException lost) { throw new java.io.UncheckedIOException(lost); }
  }

  @PostMapping(value={"/{practiceRef}/csv-version/lookup","/{practiceRef}/csv-version/differences",
      "/{practiceRef}/csv-version/renew","/{practiceRef}/csv-version/rename"},consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> version(@PathVariable String practiceRef,HttpServletRequest request) {
    var actor=SourceApiThs.principal(request);
    if(!(request.getAttribute(REVIEWER) instanceof CsvHuman.Reviewer human) || !human.actor().equals(actor))
      throw new SecurityException();
    var path=request.getRequestURI();
    var reply=practices.csvVersion(human,CsvHuman.id(practiceRef),path.substring(path.lastIndexOf('/')+1),body(request));
    return reply==null?waiting(202,"CSV_PAGE_PENDING",5):ok(reply);
  }

  private static ResponseEntity<?> ok(Object body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  private static ResponseEntity<?> waiting(int status,String code,long delay) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("Retry-After",Long.toString(delay))
        .body(Map.of("status","WAITING","code",code,"retryAfterSeconds",delay));
  }

  @ExceptionHandler(RuntimeException.class)
  ResponseEntity<?> failed(RuntimeException failure) { return error(failure); }

  static ResponseEntity<?> error(RuntimeException failure) {
    long delay=CsvHuman.retry(failure);
    if(delay>0) {
      if("CSV_PAGE_PENDING".equals(failure.getMessage())) return waiting(202,"CSV_PAGE_PENDING",delay);
      boolean limited=failure instanceof DomainFailure d && d.status().value()==429 || "RATE_LIMITED".equals(failure.getMessage());
      return limited?waiting(429,"RATE_LIMITED",delay):waiting(503,"CSV_SERVICE_WAIT",delay);
    }
    String code=failure instanceof DomainFailure d?d.code():
        failure instanceof SecurityException?"CSV_AUTHORITY":
        failure instanceof org.springframework.dao.DuplicateKeyException?"IDEMPOTENCY_CONFLICT":
        failure instanceof IllegalArgumentException?String.valueOf(failure.getMessage()):"CSV_DRIFT";
    int status=switch(code) {
      case "CSV_AUTHORITY" -> 403;
      case "CSV_BASE_CHANGED","CSV_REF","CSV_DRIFT","CSV_GROUP_CONFLICT","CSV_INCOMPLETE",
           "CSV_RENEWAL_CONFLICT","IDEMPOTENCY_CONFLICT" -> 409;
      case "CSV_COMPARISON" -> { code="CSV_REF"; yield 409; }
      case "CSV_EXPIRED","CSV_WITHDRAWN" -> 410;
      case "THS_REVIEW_STALE_CARD" -> 412;
      case "UDP_LOT_TOO_LARGE","ROW_SIZE" -> 413;
      case "CSV_RENAME","CSV_KEY_CHANGE","CSV_REPLACEMENT_CONFIRMATION","CSV_VERSION_DISABLED","CSV_RENEWAL_INVALID" -> 422;
      default -> {
        if(failure instanceof DomainFailure d && d.status().is4xxClientError() && d.status().value()!=400) {
          code="CSV_AUTHORITY";
          yield 403;
        }
        LOG.warn("CSV_VERSION_REFUSED cause={}",RowRetry.trace(failure));
        code="ROW_ARGUMENTS";
        yield 400;
      }
    };
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("status","REJECTED","code",code));
  }
}
