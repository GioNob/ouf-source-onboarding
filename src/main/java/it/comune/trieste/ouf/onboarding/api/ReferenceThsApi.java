package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.authorization.ths.enabled",
    "ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
@RequestMapping("/trusted-human/onboarding/api")
class ReferenceThsApi {
  private final ReferenceReview review;
  ReferenceThsApi(ReferenceReview review) { this.review=review; }

  private static CsvHuman.Reviewer human(HttpServletRequest request) {
    if(request.getQueryString()!=null) throw new IllegalArgumentException();
    if(!(request.getAttribute(RowCsvVersionThsApi.REVIEWER) instanceof CsvHuman.Reviewer human) ||
        !human.actor().equals(SourceApiThs.principal(request))) throw new SecurityException();
    return human;
  }

  static byte[] body(HttpServletRequest request) {
    SourceApiThs.csrf(request);
    if(request.getQueryString()!=null) throw new IllegalArgumentException();
    try {
      byte[] raw=request.getInputStream().readNBytes((1<<20)+1);
      if(raw.length>1<<20) throw new IllegalArgumentException("ROW_SIZE");
      return raw;
    } catch(IOException lost) { throw new UncheckedIOException(lost); }
  }

  @GetMapping("/{practiceRef}/references")
  ResponseEntity<?> list(@PathVariable String practiceRef,HttpServletRequest request) {
    return ok(review.list(human(request),CsvHuman.id(practiceRef)));
  }

  @PostMapping(value="/{practiceRef}/references/preview",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> preview(@PathVariable String practiceRef,HttpServletRequest request) {
    return ok(review.preview(human(request),CsvHuman.id(practiceRef),body(request)));
  }

  @PostMapping(value="/{practiceRef}/references/decide",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> decide(@PathVariable String practiceRef,HttpServletRequest request) {
    return ok(review.decide(human(request),CsvHuman.id(practiceRef),body(request)));
  }

  static ResponseEntity<?> ok(Object data) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data); }
  static ResponseEntity<?> waiting(int status,long seconds) {
    long delay=Math.clamp(seconds,5,86400);
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("Retry-After",Long.toString(delay))
        .body(Map.of("status","WAITING","code","REFERENCE_INSTALL_WAIT","retryAfterSeconds",delay));
  }
  static ResponseEntity<?> reject(int status,String code) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("status","REJECTED","code",code));
  }

  @ExceptionHandler(RuntimeException.class)
  ResponseEntity<?> error(RuntimeException failure) { return failed(failure); }

  static ResponseEntity<?> failed(RuntimeException failure) {
    long delay=CsvHuman.retry(failure);
    int status=failure instanceof DomainFailure d?d.status().value():0;
    if(delay>0) return waiting(status==429?429:503,delay);
    if(failure instanceof SecurityException || status==401 || status==403) return reject(403,"REFERENCE_AUTHORITY");
    if(failure instanceof org.springframework.dao.DuplicateKeyException) return reject(409,"IDEMPOTENCY_CONFLICT");
    String code=failure instanceof DomainFailure d?d.code():String.valueOf(failure.getMessage());
    return switch(code) {
      case "REFERENCE_AUTHORITY","REFERENCE_TARGET_DENIED" -> reject(403,code);
      case "REFERENCE_VERSION_CONFLICT","REFERENCE_EVENT_CONFLICT","IDEMPOTENCY_CONFLICT",
           "REFERENCE_GROUP_CHANGED","REFERENCE_CURSOR_STALE" -> reject(409,code);
      case "REFERENCE_PREVIEW_EXPIRED","REFERENCE_LIST_EXPIRED" -> reject(410,code);
      case "REFERENCE_PREVIEW_CHANGED","THS_REVIEW_STALE_CARD" -> reject(412,"REFERENCE_PREVIEW_CHANGED");
      case "ROW_SIZE","UDP_LOT_TOO_LARGE" -> reject(413,"REFERENCE_ARGUMENTS");
      case "REFERENCE_COMPONENT_INVALID","REFERENCE_PROFILE_INVALID","REFERENCE_PRECISION_REQUIRED",
           "REFERENCE_DEFINITION_INVALID","REFERENCE_CHOICE_INVALID","REFERENCE_UNSTABLE_IDENTITY" -> reject(422,code);
      default -> reject(400,"REFERENCE_ARGUMENTS");
    };
  }
}
