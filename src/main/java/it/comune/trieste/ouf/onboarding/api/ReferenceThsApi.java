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
@RequestMapping("/trusted-human/onboarding")
class ReferenceThsApi {
  private final ReferenceReview review;
  ReferenceThsApi(ReferenceReview review) { this.review=review; }

  private static CsvHuman.Reviewer human(HttpServletRequest request) {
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

  @org.springframework.beans.factory.annotation.Autowired
  private RowCsvTermPlanThsApi terms;

  @GetMapping("/references/")
  ResponseEntity<byte[]> published(HttpServletRequest request) throws IOException {
    var human=human(request);
    var csrf=SourceApiThs.csrf(request);
    var context=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
        .put("csrfHeader",csrf.getHeaderName()).put("csrfToken",csrf.getToken());
    context.set("lists",review.published(human));
    var html=ResolutionThsApi.asset("references-page.html",MediaType.TEXT_HTML);
    var utf8=java.nio.charset.StandardCharsets.UTF_8;
    var meta="<meta name=\"reference-review\" content=\""+SourceApiThs.esc(context.toString())+"\">";
    String page=new String(html.getBody(),utf8).replace("</head>",meta+"</head>");
    return new ResponseEntity<>(page.getBytes(utf8),html.getHeaders(),html.getStatusCode());
  }

  @GetMapping("/references/review.js")
  ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    human(request);
    return ResolutionThsApi.asset("references-page.js",MediaType.valueOf("text/javascript"));
  }

  @GetMapping("/api/{practiceRef}/references")
  ResponseEntity<?> list(@PathVariable String practiceRef,HttpServletRequest request) {
    var params=request.getParameterMap();
    if(!params.isEmpty() && (!params.keySet().equals(Set.of("cursor")) || params.get("cursor").length!=1))
      throw new IllegalArgumentException();
    return ok(review.list(human(request),CsvHuman.id(practiceRef),request.getParameter("cursor")));
  }

  @PostMapping(value="/api/{practiceRef}/references/renew/{operation}",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> renew(@PathVariable String practiceRef,@PathVariable String operation,HttpServletRequest request) {
    return ok(review.renew(human(request),CsvHuman.id(practiceRef),operation,body(request)));
  }

  @PostMapping(value="/api/{practiceRef}/references/prepare",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> prepare(@PathVariable String practiceRef,HttpServletRequest request) {
    return result(review.prepare(human(request),CsvHuman.id(practiceRef),body(request),terms.remote(request)));
  }

  private static ResponseEntity<?> result(com.fasterxml.jackson.databind.node.ObjectNode result) {
    if(Set.of("PREPARING","PUBLISHING","RECONCILING").contains(result.path("state").asText()))
      return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).header("Retry-After","5").body(result);
    return ok(result);
  }

  @PostMapping(value="/api/{practiceRef}/references/preview",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> preview(@PathVariable String practiceRef,HttpServletRequest request) {
    return ok(review.preview(human(request),CsvHuman.id(practiceRef),body(request)));
  }

  @PostMapping(value="/api/{practiceRef}/references/decide",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> decide(@PathVariable String practiceRef,HttpServletRequest request) {
    return result(review.decide(human(request),CsvHuman.id(practiceRef),body(request),terms.remote(request)));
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
    if(failure instanceof RowCsvTermCommands.Refusal refused) {
      if(refused.delay!=null) return waiting(503,refused.delay.toSeconds());
      if(Set.of("LOGIN_REQUIRED","REVOKED").contains(refused.reason)) return reject(403,"REFERENCE_AUTHORITY");
      return reject(422,"REFERENCE_DEFINITION_INVALID");
    }
    long delay=CsvHuman.retry(failure);
    int status=failure instanceof DomainFailure d?d.status().value():0;
    if(delay>0) return waiting(status==429?429:503,delay);
    if(failure instanceof SecurityException || status==401 || status==403) return reject(403,"REFERENCE_AUTHORITY");
    if(failure instanceof org.springframework.dao.DuplicateKeyException) return reject(409,"IDEMPOTENCY_CONFLICT");
    String code=failure instanceof DomainFailure d?d.code():String.valueOf(failure.getMessage());
    return switch(code) {
      case "REFERENCE_GROUP_NOT_FOUND" -> reject(404,code);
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
