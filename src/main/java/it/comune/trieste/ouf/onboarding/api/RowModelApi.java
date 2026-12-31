package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
@RequestMapping(value=RowModelApi.PATH, produces=MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
public class RowModelApi {
  static final String PATH="/api/internal/v2/onboarding/row-model";
  static final String PIN_PATH=PATH+"/pin", SOURCE_PATH=PATH+"/source";
  private final PermissionDelegationVerifier receipts;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowCsvPractice csv;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private CodelistSource preliminary;
  private final RowModelService service;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private MeaningMetadata metadata;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private CsvDiscoveryOffers offers;

  private static final String CODE="[A-Z][A-Z_0-9]{2,79}";
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowModelApi.class);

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

  private static Scope callbackScope(ObjectNode args,String... names) {
    ObjectNode required=args.objectNode().setAll(args);
    required.remove(List.of("extensions","batchId","expectedRevision"));
    fields(required,names);
    return scope(required,names);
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

  @org.springframework.beans.factory.annotation.Value("${"+CsvBinding.CSV_PIN+":}")
  private String gatewayCert;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.csv-reader-proofs-v1:false}")
  private boolean readerProofs;
  @org.springframework.beans.factory.annotation.Value("${ouf.authorization.analysis-mandate.mcp-workload:}")
  private String mcp;

  // Gateway binds the original workload certificate. Verify our immediate TLS peer independently.
  PrincipalContext csvActor(HttpServletRequest request,String scope) {
    return serviceActor(request,scope,null);
  }

  private PrincipalContext serviceActor(HttpServletRequest request,String scope,String source) {
    var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
    if (!(auth instanceof IamSecurityConfiguration.TrustedJwtAuthenticationToken token) || !token.isAuthenticated()
        || !request.isSecure() || !(request.getAttribute("jakarta.servlet.request.X509Certificate")
            instanceof java.security.cert.X509Certificate[] chain) || chain.length==0 || chain[0]==null)
      throw new SecurityException();
    try {
      if (!TlsIdentity.of(chain[0]).equals(gatewayCert)) throw new SecurityException();
    } catch (java.security.GeneralSecurityException e) { throw new SecurityException(); }
    var jwt=token.jwt();
    var actor=token.getPrincipal().context();
    var claims=jwt.getClaims();
    String client=actor.servicePrincipalId();
    var now=java.time.Instant.now();
    if (!actor.equals(ServletAuthorization.principal(request).context()) || actor.actorType()!=PrincipalContext.ActorType.SERVICE
        || !scope.equals(claims.get("scope")) || !actor.scopes().equals(Set.of(scope)) || (source==null?claims.containsKey("source_id"):!source.equals(claims.get("source_id")))
        || jwt.getExpiresAt()==null || !now.isBefore(jwt.getExpiresAt())
        || jwt.getNotBefore()!=null && now.isBefore(jwt.getNotBefore())
        || !client.equals(claims.getOrDefault("client_id",claims.get("azp")))
        || !client.equals(claims.getOrDefault("azp",claims.get("client_id")))) throw new SecurityException();
    return actor;
  }

  static void privateHeaders(HttpServletRequest request) {
    privateHeaders(request,false);
  }

  private static void privateHeaders(HttpServletRequest request,boolean getReceipt) {
    if (request.getHeader("Idempotency-Key")!=null || "GET".equals(request.getMethod()) && request.getHeader("Content-Type")!=null)
      throw new IllegalArgumentException("ROW_HEADERS");
    for (String name:Collections.list(request.getHeaderNames())) {
      if (name.regionMatches(true,0,"X-OUF-",0,6) && !(getReceipt && SourceApiMcpApi.HEADER.equalsIgnoreCase(name))
          || Collections.list(request.getHeaders(name)).size()>1)
        throw new IllegalArgumentException("ROW_HEADERS");
    }
  }

  @PostMapping(value="/codelist/mandate",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> mandate(HttpServletRequest request) throws IOException {
    return preliminary(request,false);
  }

  @PostMapping(value="/codelist/probe",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> probe(HttpServletRequest request) throws IOException {
    return preliminary(request,true);
  }

  private ResponseEntity<?> preliminary(HttpServletRequest request,boolean probe) throws IOException {
    if (preliminary==null) return ResponseEntity.notFound().build();
    try {
      privateHeaders(request);
      if (request.getQueryString()!=null) throw new SecurityException();
      var body=RowModelService.request(read(request,131072));
      var source=body.at("/request/sourceId").textValue();
      if (source==null || source.isBlank()) throw new SecurityException();
      var actor=serviceActor(request,probe?CodelistSource.PROBE:CodelistSource.MANDATE,source);
      return csvResponse(preliminary.answer(actor,body,probe));
    } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException unavailable) {
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore()).build();
    } catch (SecurityException denied) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
    } catch (IllegalArgumentException invalid) {
      return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
    } catch (DomainFailure failure) {
      return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore()).build();
    }
  }

  @GetMapping("/pin")
  ResponseEntity<?> pin(HttpServletRequest request) {
    return frozen(request,false);
  }

  @GetMapping("/source")
  ResponseEntity<?> source(HttpServletRequest request) {
    return frozen(request,true);
  }

  private ResponseEntity<?> frozen(HttpServletRequest request,boolean source) {
    var window=OwnerWindow.csv(request);
    if (csv==null || request.getContentLengthLong()>0 || request.getHeader("Transfer-Encoding")!=null)
      throw new SecurityException();
    privateHeaders(request,true);
    var query=request.getParameterMap();
    boolean typed=readerProofs && !source && query.keySet().equals(
        Set.of("profileId","profileVersion","practiceRef","batchId","analysisId","expectedRevision"));
    if (!typed && !query.keySet().equals(Set.of("profileId","profileVersion"))
        || query.values().stream().anyMatch(a->a==null || a.length!=1 || a[0]==null || a[0].isBlank()))
      throw new SecurityException();
    if (!query.get("profileVersion")[0].matches("[1-9][0-9]{0,9}")) throw new IllegalArgumentException("ROW_ARGUMENTS");
    var id=UUID.fromString(query.get("profileId")[0]);
    if (!id.toString().equals(query.get("profileId")[0])) throw new IllegalArgumentException("ROW_ID");
    int version=Integer.parseInt(query.get("profileVersion")[0]);
    String selectors="profileId="+id+"&profileVersion="+version;
    var context=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    if (typed) {
      for (String name:List.of("practiceRef","batchId","analysisId","expectedRevision")) {
        String value=query.get(name)[0];
        selectors+="&"+name+"="+value;
        if ("expectedRevision".equals(name)) {
          if (!value.matches("0|[1-9][0-9]{0,9}") || Long.parseLong(value)>Integer.MAX_VALUE)
            throw new IllegalArgumentException("CSV_READER_BINDING_MISMATCH");
          context.put(name,Integer.parseInt(value));
        } else context.put(name,value);
      }
    }
    if (!selectors.equals(request.getQueryString())) throw new IllegalArgumentException("ROW_ARGUMENTS");
    var actor=csvActor(request,RowCsvPractice.PIN);
    var proof=request.getHeader(SourceApiMcpApi.HEADER);
    boolean delegated=actor.servicePrincipalId().equals(mcp);
    if (source && !delegated || delegated!=(proof!=null)) throw new SecurityException();
    if (delegated && !(source?SOURCE_PATH:PIN_PATH).equals(request.getRequestURI())) throw new SecurityException();
    String target=request.getRequestURI()+"?"+selectors;
    java.util.function.Supplier<PrincipalContext> owner=()->delegated?receipts.verifyCsvGet(proof,target):null;
    owner.get();
    var response=window.call(()->{
      if (typed) return csvResponse(csv.pin(actor,owner,id,version,context));
      if (!delegated && preliminary!=null) {
        var apiPin=preliminary.pin(actor,id,version);
        if (apiPin.isPresent()) return csvResponse(apiPin.get());
      }
      return csvResponse(source?csv.source(actor,owner,id,version):csv.pin(actor,owner,id,version));
    });
    if (!actor.equals(csvActor(request,RowCsvPractice.PIN))) throw new SecurityException();
    return response;
  }

  static ResponseEntity<?> csvResponse(com.fasterxml.jackson.databind.node.ObjectNode body) {
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
        .body(RowModelService.csvBytes(body));
  }

  // The envelope selects which proof to verify. Only a matching owner binding can serve CSV data.
  private String readCapability(byte[] raw) {
    if (csv!=null && ManagedOnboardingReviewService.READ.equals(RowModelService.request(raw).path("CapabilityID").textValue()))
      return ManagedOnboardingReviewService.READ;
    return RowModelService.READ;
  }

  @PostMapping(value="/meaning-metadata/verify",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> verifyMeaning(HttpServletRequest request) throws IOException {
    if(metadata==null) return ResponseEntity.notFound().build();
    return meaning(request,read(request,65536),true);
  }

  @RestController
  @ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled",
      "ouf.onboarding.row-model.meaning-metadata-enabled","ouf.onboarding.row-model.discovery-v2-enabled"},havingValue="true")
  static class AuthorityChannel {
    private final RowModelApi api;

    AuthorityChannel(RowModelApi api) { this.api=api; }

    @PostMapping(value=PATH+"/meaning-metadata/current",consumes=MediaType.APPLICATION_JSON_VALUE,
        produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> current(HttpServletRequest request) throws IOException {
      return api.currentMeaning(request);
    }
  }

  ResponseEntity<?> currentMeaning(HttpServletRequest request) throws IOException {
    if(metadata==null || !metadata.discoveryEnabled()) return ResponseEntity.notFound().build();
    try {
      if(request.getQueryString()!=null || !(PATH+"/meaning-metadata/current").equals(request.getRequestURI()))
        throw new SecurityException();
      privateHeaders(request,true);
      var service=csvActor(request,MeaningMetadata.VERIFY);
      var raw=read(request,4096);
      var args=RowModelService.request(raw);
      var proof=request.getHeader(SourceApiMcpApi.HEADER);
      receipts.verifyCurrent(proof,raw,args,service.tenantId());
      var response=OwnerWindow.csv(request).call(()->csvResponse(metadata.current(service,args)));
      receipts.verifyCurrent(proof,raw,args,service.tenantId());
      if(!service.equals(csvActor(request,MeaningMetadata.VERIFY))) throw new SecurityException();
      return response;
    } catch(RuntimeException failure) {
      return discoveryError(failure,null,false);
    }
  }

  private ResponseEntity<?> meaning(HttpServletRequest request,byte[] raw,boolean verification) {
    boolean discovery=false;
    String operation=null;
    try {
      var body=RowModelService.request(raw);
      var args=verification?body:body.required("Arguments");
      discovery=verification?args.has("contract"):MeaningMetadata.VIEW_V2.equals(args.path("view").textValue());
      String path=request.getRequestURI();
      if(request.getQueryString()!=null || !(PATH+(verification?"/meaning-metadata/verify":"/read")).equals(path))
        throw new SecurityException();
      privateHeaders(request,true);
      var service=verification?csvActor(request,MeaningMetadata.VERIFY):null;
      var proof=request.getHeader(SourceApiMcpApi.HEADER);
      java.util.function.Supplier<PrincipalContext> delegated=()->verification?receipts.verifyMeaning(proof,path,raw)
          :receipts.verifySourceApi(proof,path,ManagedOnboardingReviewService.READ,raw).principal();
      var actor=delegated.get();
      if(verification && !service.tenantId().equals(actor.tenantId())) throw new SecurityException();
      if(discovery && verification) operation=args.path("operationId").textValue();
      var result=OwnerWindow.csv(request).call(()->csvResponse(metadata.read(actor,args,verification)));
      if(!actor.equals(delegated.get()) || verification && !service.equals(csvActor(request,MeaningMetadata.VERIFY)))
        throw new SecurityException();
      return result;
    } catch(RuntimeException failure) {
      if(discovery) return discoveryError(failure,operation,false);
      return meaningError(failure);
    }
  }

  static ResponseEntity<?> discoveryError(RuntimeException failure,String operation,boolean human) {
    var out=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    var delay=ThsRetryAfter.csvDelay(failure);
    boolean denied=failure instanceof SecurityException || failure instanceof DomainFailure f
        && (f.status()==HttpStatus.FORBIDDEN || f.status()==HttpStatus.UNAUTHORIZED);
    boolean conflict=failure instanceof DomainFailure f && "IDEMPOTENCY_KEY_REUSE".equals(f.code());
    boolean malformed=failure instanceof IllegalArgumentException;
    boolean temporary=failure instanceof DomainFailure f && RowRetry.temporary(f.status().value());
    if(!denied && !malformed && !conflict && (delay!=null || temporary || RowRetry.interruptedTransport(failure))) {
      long seconds=Math.max(5,ThsRetryAfter.seconds(delay));
      out.put("status","WAITING").put("code","MEANING_VERIFICATION_UNAVAILABLE")
          .put("retryable",true).put("retryAfterSeconds",seconds);
      return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).header("Retry-After",Long.toString(seconds))
          .contentType(MediaType.APPLICATION_JSON).body(RowModelService.csvBytes(out));
    }
    out.put("status","REJECTED").put("code",malformed?"SEM_DISCOVERY_ARGUMENTS_INVALID":
        denied?"MEANING_ORIGIN_DENIED":conflict?"IDEMPOTENCY_KEY_REUSE":
        human?"DISCOVERY_CARD_STALE":"MEANING_METADATA_STALE").put("retryable",false);
    if(!malformed && !denied && operation!=null && operation.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
      out.put("operationId",operation);
    if(failure instanceof DomainFailure problem && Set.of("DISCOVERY_OFFER_INVALID","DISCOVERY_SELECTION_CONFLICT",
        "ASSESS_RECEIPT_EXPIRED","DISCOVERY_RELEASE_CHANGED","DISCOVERY_CARD_STALE","MEANING_METADATA_STALE").contains(problem.code()))
      out.put("code",problem.code());
    int status="DISCOVERY_OFFER_INVALID".equals(out.path("code").textValue())?422:malformed?400:denied?403:409;
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_JSON).body(RowModelService.csvBytes(out));
  }

  static ResponseEntity<?> meaningError(RuntimeException failure) {
    var delay=ThsRetryAfter.csvDelay(failure);
    if(delay!=null || failure instanceof DomainFailure f && RowRetry.temporary(f.status().value())
        || failure instanceof org.springframework.dao.DataAccessResourceFailureException && failure.getCause()==null
        || failure.getCause() instanceof javax.net.ssl.SSLException || RowRetry.interruptedTransport(failure)) {
      long seconds=Math.clamp(ThsRetryAfter.seconds(delay),5L,86400L);
      return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).header("Retry-After",Long.toString(seconds))
          .contentType(MediaType.APPLICATION_JSON).body(RowModelService.csvBytes(
              com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("status","WAITING")
                  .put("code","MEANING_VERIFICATION_UNAVAILABLE").put("retryAfterSeconds",seconds)));
    }
    boolean malformed=failure instanceof IllegalArgumentException;
    boolean denied=failure instanceof SecurityException || failure instanceof DomainFailure f
        && (f.status()==HttpStatus.FORBIDDEN || f.status()==HttpStatus.UNAUTHORIZED);
    return ResponseEntity.status(malformed?400:denied?403:409).cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_JSON).body(RowModelService.csvBytes(
            com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("status","REJECTED")
                .put("code",malformed?"SEM_DISCOVERY_ARGUMENTS_INVALID":denied?"MEANING_ORIGIN_DENIED":"MEANING_METADATA_STALE")));
  }

  @PostMapping(value="/project", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> project(HttpServletRequest request) throws IOException {
    var raw = read(request,65536);
    var actor=verify(request,raw,RowModelService.PREPARE);
    var args=RowModelService.request(raw).required("Arguments");
    int version=integer(args,"expectedVersion",-1);
    Scope scope;
    if (version==0) {
      if (args.has("codelistProposals")) fields(args,"batchId","analysisId","unitProfileRef","expectedVersion","codelistProposals");
      else fields(args,"batchId","analysisId","unitProfileRef","expectedVersion");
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
    var window=OwnerWindow.csv(request);
    var raw = read(request,65536);
    String capability;
    try { capability=readCapability(raw); }
    catch(IllegalArgumentException invalid) {
      if(metadata!=null) return meaningError(invalid);
      throw invalid;
    }
    if(metadata!=null && ManagedOnboardingReviewService.READ.equals(capability)
        && Set.of(MeaningMetadata.VIEW,MeaningMetadata.VIEW_V2).contains(RowModelService.request(raw).at("/Arguments/view").asText()))
      return meaning(request,raw,false);
    var p = verify(request,raw,capability);
    var args = RowModelService.request(raw).required("Arguments");
    if (ManagedOnboardingReviewService.READ.equals(capability)) {
      fields(args,"analysisId","practiceRef","batchId","unitProfileRef","contract","view");
      var scope=scope(args,"batchId","unitProfileRef","contract","view");
      var response=window.call(()->csvResponse(csv.row(p,scope,args)));
      verify(request,raw,capability);
      return response;
    }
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

  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private CsvDestinationSelection selection;

  @PostMapping(value="/destination-selection",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> selection(HttpServletRequest request) throws IOException {
    if(csv==null || selection==null) return ResponseEntity.notFound().build();
    try {
      var raw=read(request,65536);
      var actor=verify(request,raw,ManagedOnboardingReviewService.READ);
      // The signature covers the envelope of the chat. The question is its Arguments, as in the other routes.
      var result=selection.selection(actor,RowModelService.request(raw).required("Arguments").toString()
          .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      verify(request,raw,ManagedOnboardingReviewService.READ);
      return ok(result);
    } catch(RuntimeException failure) { return RowCsvVersionThsApi.error(failure); }
  }

  static byte[] destinationBytes(JsonNode lists) {
    byte[] bytes=lists.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if(bytes.length>65536) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","ROW_SIZE");
    return bytes;
  }

  /** The published lists that the person may update with a new file. */
  @PostMapping(value="/destinations", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> destinations(HttpServletRequest request) throws IOException {
    var raw=read(request,65536);
    var actor=verify(request,raw,ManagedOnboardingReviewService.READ);
    fields(RowModelService.request(raw).required("Arguments"));
    if (csv==null) return ResponseEntity.notFound().build();
    var lists=csv.destinations(actor);
    if (lists.isEmpty()) return ResponseEntity.notFound().build();
    byte[] bytes=destinationBytes(lists.get());
    verify(request,raw,ManagedOnboardingReviewService.READ);
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(bytes);
  }

  // The committed attempt may still need its last authority check after the servlet has returned.
  private ResponseEntity<?> proposeCsv(CsvResponseTime window,HttpServletRequest request,byte[] raw,
                                       String capability,Scope target,JsonNode args) {
    var proof=request.getHeader(SourceApiMcpApi.HEADER);
    var path=request.getRequestURI();
    return window.call(()->ok(csv.propose(()->receipts.verifySourceApi(proof,path,capability,raw).principal(),
        target,integer(args,"expectedVersion",-1),args)));
  }

  @PostMapping(value="/propose", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> propose(HttpServletRequest request) throws IOException {
    var window=OwnerWindow.csv(request);
    var raw=read(request,csv==null?65536:2*1024*1024);
    if (csv==null) verify(request,raw,RowModelService.PREPARE);
    var args=RowModelService.request(raw).required("Arguments");
    if(args.has("discoveryUpdate")) {
      if(csv==null || offers==null) return ResponseEntity.notFound().build();
      var cap=ManagedOnboardingReviewService.PREPARE;
      try {
        verify(request,raw,cap);
        if(raw.length>65536) throw new IllegalArgumentException();
        var proof=request.getHeader(SourceApiMcpApi.HEADER);
        var path=request.getRequestURI();
        return window.call(()->csvResponse(offers.deliver(()->receipts.verifySourceApi(proof,path,cap,raw).principal(),
            (ObjectNode)args)));
      } catch(RuntimeException failure) {
        return discoveryError(failure,args.at("/discoveryUpdate/operationId").textValue(),true);
      }
    }
    if (args.has("targetStop")) {
      if (csv==null) throw new SecurityException();
      String capability=ManagedOnboardingReviewService.PREPARE;
      verify(request,raw,capability);
      if(raw.length>65536) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","ROW_SIZE");
      fields(args,"practiceRef","analysisId","batchId","expectedVersion","commandKey","originRevision","originBasisHash","targetStop");
      id(args.get("commandKey"));
      integer(args,"originRevision",-1);
      var target=scope(args,"batchId","expectedVersion","commandKey","originRevision","originBasisHash","targetStop");
      return proposeCsv(window,request,raw,capability,target,args);
    }
    if (args.has("basis")) {
      if (csv==null) throw new SecurityException();
      String capability=ManagedOnboardingReviewService.PREPARE;
      verify(request,raw,capability);
      ObjectNode required=((ObjectNode)args).objectNode().setAll((ObjectNode)args);
      required.remove("meaningOffers");
      if (readerProofs && args.has("expectedRevision"))
        fields(required,"practiceRef","analysisId","batchId","expectedVersion","commandKey","basis","expectedRevision");
      else fields(required,"practiceRef","analysisId","batchId","expectedVersion","commandKey","basis");
      var target=scope(required,"batchId","expectedVersion","commandKey","basis","expectedRevision");
      return proposeCsv(window,request,raw,capability,target,args);
    }
    if (raw.length>65536) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","ROW_SIZE");
    if (csv!=null) verify(request,raw,RowModelService.PREPARE);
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
    var window=OwnerWindow.csv(request);
    var p=ServletAuthorization.principal(request).context();
    var args=RowModelService.request(read(request,65536));
    var scope=callbackScope(args,"practiceRef","analysisId","expectedVersion","profileHash","offset","limit");
    if (csv!=null && window.call(()->csv.contains(scope.practiceRef()))) {
      privateHeaders(request);
      var actor=csvActor(request,RowCsvPractice.EVIDENCE);
      var jwt=((IamSecurityConfiguration.TrustedJwtAuthenticationToken)
          org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()).jwt();
      var response=window.call(()->{
        var page=csv.evidence(()->{
          window.requireTime();
          if(!java.time.Instant.now().isBefore(jwt.getExpiresAt())) throw new SecurityException();
          return actor;
        },scope,integer(args,"expectedVersion",-1),args,integer(args,"offset",-1),integer(args,"limit",-1));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
            .body(RowModelService.evidenceBytes(page));
      });
      if(!actor.equals(csvActor(request,RowCsvPractice.EVIDENCE))) throw new SecurityException();
      return response;
    }
    fields(args,"practiceRef","analysisId","expectedVersion","profileHash","offset","limit");
    if (csv!=null) RowAuthorityApi.source();
    return window.call(()->{
      var page=service.evidence(p,scope,integer(args,"expectedVersion",-1),args.get("profileHash").asText(),
          integer(args,"offset",-1),integer(args,"limit",-1));
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
          .body(RowModelService.evidenceBytes(page));
    });
  }

  @PostMapping(value="/reconcile", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> reconcile(HttpServletRequest request) throws IOException {
    var window=OwnerWindow.csv(request);
    var raw=read(request,65536);
    String capability=readCapability(raw);
    var p=verify(request,raw,capability);
    var args=RowModelService.request(raw).required("Arguments");
    if (ManagedOnboardingReviewService.READ.equals(capability) && args.has("practiceRef")) {
      fields(args,"batchId","analysisId","operation","commandKey","requestHash","practiceRef");
      id(args.get("practiceRef"));
    } else fields(args,"batchId","analysisId","operation","commandKey","requestHash");
    id(args.get("analysisId"));
    id(args.get("commandKey"));
    if (ManagedOnboardingReviewService.READ.equals(capability)) {
      var response=window.call(()->csvResponse(csv.reconcile(p,args)));
      verify(request,raw,capability);
      return response;
    }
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
    if (csv!=null) {
      privateHeaders(request);
      var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
      if (!(auth instanceof IamSecurityConfiguration.TrustedJwtAuthenticationToken token)
          || token.jwt().getClaims().containsKey("source_id")) throw new SecurityException();
    }
    service.catalogChanged(principal,body);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @PostMapping(value="/attest", consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> attest(HttpServletRequest request) throws IOException {
    var p = ServletAuthorization.principal(request).context();
    if (p.actorType() != PrincipalContext.ActorType.SERVICE) throw new SecurityException();
    var args = RowModelService.request(read(request,2*1024*1024));
    var scope=callbackScope(args,"practiceRef","analysisId","model","manifest","expectedVersion","generation");
    if (csv!=null && csv.contains(scope.practiceRef())) {
      privateHeaders(request);
      return ok(receipt(csv.attest(()->csvActor(request,RowModelService.ATTEST),scope,integer(args,"expectedVersion",-1),args)));
    }
    if (args.has("batchId") || args.has("expectedRevision"))
      throw new IllegalArgumentException(readerProofs && !(args.hasNonNull("batchId") && args.hasNonNull("expectedRevision"))
          ?"CSV_READER_BINDING_MISMATCH":"ROW_ARGUMENTS");
    if (csv!=null && !RowAuthorityApi.source().equals(args.at("/model/source/sourceId").textValue()))
      throw new SecurityException();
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
    // Nobody is called for this wait: the same command goes on when the service answers.
    body.put("next",switch (e.code()) {
      case "CSV_SERVICE_WAIT" -> SourceApiNext.step("POLL",e.code(),"In attesa di un servizio. La proposta è conservata e riprende da sola.");
      case "ONB_CONFIGURATION_WAIT" -> SourceApiNext.step("POLL",e.code(),e.getMessage());
      case "CSV_ALL_ROWS_QUARANTINED" -> SourceApiNext.blocked(e.code(),"HUMAN",List.of(),
          "Nessuna riga di questo file può entrare così com'è. La pagina mostra le righe e il motivo di ciascuna."
              +(body.get("rowOutcome") instanceof com.fasterxml.jackson.databind.JsonNode rows && !rows.path("questions").isEmpty()
                  ?" La pagina mostra anche una domanda per ogni chiave con copie che possono entrare.":""));
      default -> SourceApiNext.blocked(e.code(),"OPERATOR",List.of(),"Controlla lo stato prima di proseguire.");
    });
    var response = ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore());
    if (Boolean.TRUE.equals(body.get("retryable")) && body.get("retryAfter") instanceof Number delay)
      response.header(HttpHeaders.RETRY_AFTER,Long.toString(delay.longValue()));
    return response.body(body);
  }

  @ExceptionHandler(SecurityException.class)
  ResponseEntity<?> denied() { return failure(new DomainFailure(HttpStatus.FORBIDDEN,"ROW_DENIED","ROW_DENIED")); }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<?> invalid(IllegalArgumentException e) {
    final String code = e.getMessage();
    // Codes only: other messages may carry request content.
    LOG.warn("ROW_REQUEST_INVALID cause={}",code!=null && code.matches(CODE)?code:"ROW_INVALID");
    if (RowCsvPractice.readerError(code))
      return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore())
          .body(Map.of("code",code,"next",SourceApiNext.blocked(code,"AGENT",List.of(),
              RowCsvPractice.readerInstruction(code))));
    if (e instanceof RowCsvPractice.InvalidPlan plan) {
      String message=plan.instruction().orElseGet(()->switch(code) {
        case "CSV_RECORD_PROPERTY_REQUIRED" -> "Occorre ancora verificare che cosa rappresentano le righe e quali informazioni possono essere pubblicate.";
        case "CSV_LOCAL_KEY_USAGE" -> "Verifica quali colonne distinguono le righe. Non usare il codice locale per calcoli o collegamenti.";
        case "CSV_LOCAL_KEY_INVALID" -> "Correggi la chiave locale e mantienila riservata, senza assegnarle una proprietà.";
        default -> RowCsvPractice.refused(code);
      });
      var body=new LinkedHashMap<String,Object>(Map.of("code",code,"next",SourceApiNext.blocked(code,"AGENT",List.of(),message)));
      plan.rowOutcome().ifPresent(rows->body.put("rowOutcome",rows));
      return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore()).body(body);
    }
    var abstention=RowModelService.abstention(e);
    if (abstention.isPresent()) {
      var body=new LinkedHashMap<String,Object>();
      body.put("code","CODELIST_ABSTAIN");
      body.put(preliminary==null && !java.util.Set.of("ouf.codelist.summary.v2","ouf.codelist.summary.v3")
          .contains(abstention.get().path("contract").asText())?"codelists":"codelistSummaries",List.of(abstention.get()));
      body.put("next",SourceApiNext.blocked("CODELIST_ABSTAIN","AGENT",List.of(),"Rivedi la proposta e richiedi una nuova verifica."));
      RowModelService.csvAbstention(e,body);
      return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore()).body(body);
    }
    if ("CODELIST_REVERIFY_REQUIRED".equals(code))
      return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore())
          .body(Map.of("code",code,"next",SourceApiNext.blocked(code,"AGENT",List.of(),
              "Rivedi la proposta e richiedi una nuova verifica sui dati disponibili.")));
    if ("Il vocabolario non è ancora verificato. Mantieni il valore originale della colonna.".equals(code))
      return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).cacheControl(CacheControl.noStore())
          .body(Map.of("code","CSV_VOCABULARY_UNVERIFIED","next",
              SourceApiNext.blocked("CSV_VOCABULARY_UNVERIFIED","AGENT",List.of(),code)));
    String known = code == null || !code.matches(CODE)?"ROW_INVALID":code;
    return failure(new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,known,known));
  }
}
