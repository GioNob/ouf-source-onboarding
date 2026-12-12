package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.application.RowModelArchive.Scope;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(value="/api/internal/v2/onboarding/row-model", produces=MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
public class RowModelApi {
  private final PermissionDelegationVerifier receipts;
  private final RowModelService service;

  RowModelApi(PermissionDelegationVerifier receipts, RowModelService service) {
    this.receipts = receipts;
    this.service = service;
  }

  private static byte[] read(HttpServletRequest request, int limit) throws IOException {
    byte[] body = request.getInputStream().readNBytes(limit+1);
    if (body.length > limit) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","ROW_SIZE");
    return body;
  }

  private PrincipalContext verify(HttpServletRequest request, byte[] raw, String capability) {
    return receipts.verifySourceApi(request.getHeader(SourceApiMcpApi.HEADER), request.getRequestURI(), capability, raw).principal();
  }

  private static void fields(JsonNode args,String... names) {
    if (!args.isObject() || args.size()!=names.length || !Arrays.stream(names).allMatch(args::hasNonNull))
      throw new IllegalArgumentException("ROW_ARGUMENTS");
  }

  private static Scope scope(JsonNode args, String... names) {
    Set<String> allowed = new HashSet<>(List.of(names));
    allowed.addAll(List.of("practiceRef","analysisId"));
    args.fieldNames().forEachRemaining(k -> {
      if (!allowed.contains(k)) throw new IllegalArgumentException("ROW_ARGUMENTS");
    });
    return new Scope(id(args.path("practiceRef")),id(args.path("analysisId")));
  }

  private static UUID id(JsonNode value) {
    UUID id = UUID.fromString(value.asText());
    if (!id.toString().equals(value.textValue())) throw new IllegalArgumentException("ROW_ID");
    return id;
  }

  private static int integer(JsonNode args, String name, int fallback) {
    if (!args.has(name) && fallback >= 0) return fallback;
    var n = args.path(name);
    if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 0) throw new IllegalArgumentException("ROW_VERSION");
    return n.intValue();
  }

  @PostMapping(value="/project", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> project(HttpServletRequest request) throws IOException {
    var raw = read(request,65536);
    var actor=verify(request,raw,RowModelService.PREPARE);
    var args=RowModelService.request(raw).required("Arguments");
    int version=integer(args,"expectedVersion",-1);
    Scope scope;
    if (version==0) {
      fields(args,"batchId","analysisId","unitProfileRef","expectedVersion");
      scope=service.resolve(actor,id(args.path("analysisId")),args);
    } else {
      fields(args,"batchId","analysisId","practiceRef","unitProfileRef","expectedVersion");
      scope=scope(args,"batchId","unitProfileRef","expectedVersion");
    }
    var event=service.project(() -> verify(request,raw,RowModelService.PREPARE),scope,version,args);
    return command(scope,event,50);
  }

  @PostMapping(value="/read", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> read(HttpServletRequest request) throws IOException {
    var raw = read(request,65536);
    var p = verify(request,raw,RowModelService.READ);
    var args = RowModelService.request(raw).required("Arguments");
    if ("ROW_MODEL".equals(args.path("view").textValue())) {
      fields(args,"analysisId","practiceRef","batchId","unitProfileRef","contract","view");
      var scope=scope(args,"batchId","unitProfileRef","contract","view");
      byte[] bytes=RowModelService.bounded(service.row(p,scope,args));
      verify(request,raw,RowModelService.READ);
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(bytes);
    }
    var scope = scope(args,"view","version","offset","limit");
    Integer version = args.has("version") ? integer(args,"version",-1) : null;
    var event = service.read(p,scope,version);
    if ("ouf.row-model.v2".equals(event.material().path("contract").asText())) throw new SecurityException();
    return ok(service.page(scope,event,integer(args,"offset",0),integer(args,"limit",50),
        args.path("view").asText("FIELDS"),version != null));
  }

  @PostMapping(value="/propose", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> propose(HttpServletRequest request) throws IOException {
    var raw=read(request,65536);
    verify(request,raw,RowModelService.PREPARE);
    var args=RowModelService.request(raw).required("Arguments");
    fields(args,"analysisId","practiceRef","batchId","expectedVersion","expectedRevision","basisHash","commandKey","readingHash","reason");
    var scope=scope(args,"batchId","expectedVersion","expectedRevision","basisHash","commandKey","readingHash","reason");
    var key=id(args.get("commandKey"));
    if (key.version()!=4 || key.variant()!=2) throw new IllegalArgumentException("ROW_COMMAND");
    var event=service.propose(() -> verify(request,raw,RowModelService.PREPARE),scope,integer(args,"expectedVersion",-1),
        integer(args,"expectedRevision",-1),key,(com.fasterxml.jackson.databind.node.ObjectNode)args);
    return command(scope,event,1);
  }

  private ResponseEntity<?> command(Scope scope,RowModelArchive.Event event,int limit) {
    if (!"ouf.row-model.v2".equals(event.material().path("contract").asText()))
      return ok(service.page(scope,event,0,limit,"FIELDS",false));
    byte[] body=RowModelService.bounded(service.commandReceipt(scope,event));
    if (body.length>65536) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","ROW_SIZE");
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body);
  }

  @PostMapping(value="/csv-evidence", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> evidence(HttpServletRequest request) throws IOException {
    var p=ServletAuthorization.principal(request).context();
    var args=RowModelService.request(read(request,65536));
    fields(args,"practiceRef","analysisId","expectedVersion","profileHash","offset","limit");
    var scope=scope(args,"expectedVersion","profileHash","offset","limit");
    var page=service.evidence(p,scope,integer(args,"expectedVersion",-1),args.get("profileHash").asText(),
        integer(args,"offset",-1),integer(args,"limit",-1));
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
        .body(RowModelService.evidenceBytes(page));
  }

  @PostMapping(value="/reconcile", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> reconcile(HttpServletRequest request) throws IOException {
    var raw=read(request,65536);
    var p=verify(request,raw,RowModelService.READ);
    var args=RowModelService.request(raw).required("Arguments");
    fields(args,"batchId","analysisId","operation","commandKey","requestHash");
    id(args.get("analysisId"));
    id(args.get("commandKey"));
    var response=service.reconcile(p,(com.fasterxml.jackson.databind.node.ObjectNode)args);
    verify(request,raw,RowModelService.READ);
    return ok(response);
  }

  @PostMapping(value="/catalog-changed", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> changed(HttpServletRequest request) throws IOException {
    var principal=ServletAuthorization.principal(request).context();
    if (principal.actorType()!=PrincipalContext.ActorType.SERVICE) throw new SecurityException();
    var body=RowModelService.request(read(request,65536));
    fields(body,"eventId","catalog","generation");
    service.catalogChanged(principal,body);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @PostMapping(value="/attest", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> attest(HttpServletRequest request) throws IOException {
    var p = ServletAuthorization.principal(request).context();
    if (p.actorType() != PrincipalContext.ActorType.SERVICE) throw new SecurityException();
    var args = RowModelService.request(read(request,2*1024*1024));
    fields(args,"practiceRef","analysisId","model","manifest","expectedVersion","generation");
    var scope = scope(args,"model","manifest","expectedVersion","generation");
    var e = service.attest(p,scope,integer(args,"expectedVersion",-1),args);
    return ok(receipt(e));
  }

  static Map<String,Object> receipt(RowModelArchive.Event e) {
    var next = SourceApiNext.step("DONE","ROW_MODEL_RECORDED","Verifica registrata.");
    next.put("outcome","SUCCEEDED");
    return Map.of("version",e.version(),"state",e.state(),"receiptRef",e.id(),"next",next);
  }

  private static ResponseEntity<?> ok(Object body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  @ExceptionHandler(DomainFailure.class)
  ResponseEntity<?> failure(DomainFailure e) {
    var body = new LinkedHashMap<>(e.properties());
    body.put("code",e.code());
    body.put("next",SourceApiNext.blocked(e.code(),"OPERATOR",List.of(),"Controlla lo stato prima di proseguire."));
    var response = ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore());
    if (Boolean.TRUE.equals(body.get("retryable")) && body.get("retryAfter") instanceof Number delay)
      response.header(HttpHeaders.RETRY_AFTER,Long.toString(delay.longValue()));
    return response.body(body);
  }

  @ExceptionHandler(SecurityException.class)
  ResponseEntity<?> denied() { return failure(new DomainFailure(HttpStatus.FORBIDDEN,"ROW_DENIED","ROW_DENIED")); }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<?> invalid(IllegalArgumentException e) {
    String code = e.getMessage();
    if (code == null || !code.matches("[A-Z][A-Z_0-9]{2,79}")) code = "ROW_INVALID";
    return failure(new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,code,code));
  }
}
