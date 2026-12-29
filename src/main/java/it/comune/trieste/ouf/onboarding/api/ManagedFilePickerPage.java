package it.comune.trieste.ouf.onboarding.api;

import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import it.comune.trieste.ouf.onboarding.application.ExcelTables;
import it.comune.trieste.ouf.onboarding.application.CsvLimits;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.beans.factory.annotation.Value;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.net.URI;
import java.net.HttpURLConnection;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.ManagedFileStagingStore;
import it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff;
import it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff.UploadState;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;

/** Session-backed browser adapter to the existing governed upload capability. */
@RestController
@ConditionalOnBean(ManagedFileStagingStore.class)
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="ouf.managed-file-picker.gateway-upload-url")
public class ManagedFilePickerPage {
  // Forwarding can call back into staging in this JVM. It must not hold the worker's permit.
  private static final java.util.concurrent.Semaphore FORWARD=new java.util.concurrent.Semaphore(1);
  private final ManagedFileContentInspector inspector;
  private final URI uploadUrl;
  private final OAuth2AuthorizedClientService clients;
  private final TrustedActorResolver actors;
  private final ObjectMapper json;
  private final ManagedFileChatHandoff handoffs;

  public ManagedFilePickerPage(@Value("${ouf.managed-file-picker.gateway-upload-url}") String url,
      @Value("${ouf.managed-file-picker.internal-network:false}") boolean internalNetwork,
      OAuth2AuthorizedClientService clients, TrustedActorResolver actors, ObjectMapper json,
      ManagedFileChatHandoff handoffs, ManagedFileContentInspector inspector) {
    this.inspector = inspector;
    this.uploadUrl = URI.create(url);
    String host=uploadUrl.getHost();
    boolean legacy=internalNetwork && "ouf-apisix".equals(host) && uploadUrl.getPort()==9080;
    if (host==null || uploadUrl.getRawUserInfo()!=null || uploadUrl.getRawQuery()!=null || uploadUrl.getRawFragment()!=null
        || !"/api/managed-sources/v1/files".equals(uploadUrl.getRawPath())
        || !("https".equals(uploadUrl.getScheme()) || "http".equals(uploadUrl.getScheme())
            && (legacy || java.util.Set.of("localhost","127.0.0.1").contains(host))))
      throw new IllegalArgumentException("PICKER_GATEWAY_UPLOAD_INVALID");
    this.clients = clients;
    this.actors = actors;
    this.json = json;
    this.handoffs = handoffs;
  }

  private PrincipalContext requireSession(HttpServletRequest request) {
    if (!Boolean.TRUE.equals(request.getAttribute("ouf.permissionThsSession")))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "THS_SESSION_REQUIRED");
    actors.requireHuman(request, "ouf.managed-source.file.upload");
    return ServletAuthorization.principal(request).context();
  }

  @GetMapping("/trusted-human/managed-files/")
  public ResponseEntity<byte[]> page(HttpServletRequest request) throws IOException {
    requireSession(request);
    return asset("managed-file-picker.html", MediaType.TEXT_HTML, inspector, json);
  }

  @GetMapping("/trusted-human/managed-files/session")
  public ResponseEntity<Map<String,String>> session(HttpServletRequest request) {
    var principal = requireSession(request);
    var csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
    if (csrf == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "THS_CSRF_REQUIRED");
    var body = new java.util.HashMap<String,String>();
    body.put("csrfToken", csrf.getToken());
    body.put("csrfHeader", csrf.getHeaderName());
    String handoff = request.getParameter("handoff");
    String direct = request.getParameter("receipt");
    if (handoff != null && direct != null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    if (handoff != null || direct != null) {
      UUID id = receiptId(handoff != null ? handoff : direct);
      body.putAll(handoffs.picker(id,direct!=null,principal.tenantId(),principal.subjectId()));
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  private static UUID receiptId(String value) {
    try { return UUID.fromString(value); }
    catch (IllegalArgumentException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
  }

  @PostMapping(path="/trusted-human/managed-files/upload",params="abandon")
  public ResponseEntity<Void> abandon(@RequestParam(value="handoff",required=false) UUID handoff,
      @RequestParam(value="receipt",required=false) UUID receipt,@RequestParam("version") long version,
      HttpServletRequest request) {
    var p=requireSession(request);
    if((handoff==null)==(receipt==null)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    handoffs.abandon(receipt==null?handoff:receipt,receipt!=null,version,p.tenantId(),p.subjectId());
    return ResponseEntity.noContent().build();
  }

  public record Rejection(String code) {}

  @PostMapping("/trusted-human/managed-files/rejection")
  public ResponseEntity<Void> reject(@RequestParam("handoff") UUID handoff,
      @org.springframework.web.bind.annotation.RequestBody Rejection rejection, HttpServletRequest request) {
    var principal = requireSession(request);
    if (rejection == null || rejection.code() == null || !java.util.Set.of("FORMAT_UNSUPPORTED", "SIZE_INVALID").contains(rejection.code()))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "UPLOAD_REJECTION_INVALID");
    handoffs.reject(handoff, principal.tenantId(), principal.subjectId(), rejection.code());
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  /** Read only. No staging, receipt reservation or session copy of workbook contents. */
  @PostMapping(path="/trusted-human/managed-files/upload",params="preview")
  public ResponseEntity<?> preview(HttpServletRequest request,
      @RequestParam(value="sheet",required=false) Integer sheet,
      @RequestParam(value="header",required=false) Integer header,
      @RequestParam(value="handoff",required=false) UUID handoff) throws IOException {
    var principal = requireSession(request);
    if (handoff != null) handoffs.checkUpload(handoff,principal.tenantId(),principal.subjectId());
    var format = inspector.uploadFormat(request.getContentType());
    if (ManagedFileContentInspector.CSV.equals(format.mediaType())) {
      try (var source=request.getInputStream()) {
        byte[] bytes=verifiedBody(source,request.getContentLengthLong(),format,inspector);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("columns",inspector.csvHeader(bytes)));
      }
    }
    if (!format.excel()) throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    try (var reader=inspector.excel().reserve();var source = request.getInputStream()) {
      byte[] bytes = verifiedBody(source,request.getContentLengthLong(),format,inspector);
      var proposal = reader.preview(bytes,format.extension(),sheet,header,request.getHeader(ManagedFileStagingApi.NAMES));
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(proposal);
    } catch (DomainFailure failure) {
      if (!failure.code().startsWith("ONB_EXCEL_")) throw failure;
      return ProblemHandler.waiting(ResponseEntity.status(failure.status()),failure).cacheControl(CacheControl.noStore())
          .body(Map.of("code",failure.code(),"detail",failure.getMessage()));
    }
  }

  /** Browser session adapter; invokes the one existing Gateway upload API. */
  @PostMapping(path="/trusted-human/managed-files/upload",params={"!preview","!profileId","!abandon"})
  public ResponseEntity<Map<String,String>> upload(HttpServletRequest request,
      @RequestHeader("X-Content-SHA256") String hash,
      @RequestParam(value="handoff",required=false) UUID handoff) throws IOException {
    var principal = requireSession(request);
    long declaredSize = request.getContentLengthLong();
    var format = inspector.uploadFormat(request.getContentType());
    String choice = request.getHeader(ManagedFileStagingApi.CHOICE);
    if (format.excel()) ExcelTables.Choice.parse(choice);
    inspector.checkSize(format, declaredSize);
    if (declaredSize == 0 || !hash.matches("sha256:[0-9a-f]{64}"))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "UPLOAD_METADATA_INVALID");
    if (ManagedFileContentInspector.CSV.equals(format.mediaType()) && !hash.equals(request.getHeader("X-Confirmed-CSV")))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"ONB_HEADER_NOT_CONFIRMED");
    if (handoff != null) handoffs.checkUpload(handoff, principal.tenantId(), principal.subjectId());
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (!(auth instanceof OAuth2AuthenticationToken session))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "THS_SESSION_REQUIRED");
    var client = clients.loadAuthorizedClient(session.getAuthorizedClientRegistrationId(), session.getName());
    if (client == null || !"ouf-ths".equals(client.getClientRegistration().getRegistrationId()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "THS_SESSION_REQUIRED");
    if ((format.excel() || format.spatial()) && !FORWARD.tryAcquire()) return busy(null,format);
    try {
      return forward(request,hash,handoff,principal,format,client,choice,declaredSize);
    } finally { if (format.excel() || format.spatial()) FORWARD.release(); }
  }

  HttpURLConnection openUpload() throws IOException {
    return (HttpURLConnection) uploadUrl.toURL().openConnection();
  }

  private ResponseEntity<Map<String,String>> forward(HttpServletRequest request,String hash,UUID handoff,
      PrincipalContext principal,ManagedFileContentInspector.Format format,OAuth2AuthorizedClient client,
      String choice,long declaredSize) throws IOException {
    String names=request.getHeader(ManagedFileStagingApi.NAMES);
    if (!format.excel() && (names!=null || choice!=null)) throw ExcelTables.Failure.WRONG_FORMAT.error();
    if (names!=null && !names.matches("[!-~]{1,4096}")) throw ExcelTables.Failure.NAMES.error();
    byte[] verified;
    try (var source = request.getInputStream()) {
      verified = verifiedBody(source, declaredSize, format, inspector);
    }
    if (ManagedFileContentInspector.CSV.equals(format.mediaType())) {
      if (!hash.equals(ExcelTables.digest(verified)))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"ONB_HEADER_NOT_CONFIRMED");
      inspector.csvHeader(verified);
    }
    String direct = request.getHeader(ManagedFileStagingApi.RECEIPT);
    if (handoff!=null && direct!=null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    if (handoff==null) {
      if(direct==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"UPLOAD_RECEIPT_REQUIRED");
    }
    String fileName=request.getHeader(ManagedFileStagingApi.FILE_NAME);
    if(fileName!=null && !fileName.matches("[!-~]{1,3072}")) fileName=null;
    String version=request.getHeader("X-Upload-Version");
    long generation=version==null?0:Long.parseLong(version);
    var budget=OwnerWindow.nested(java.time.Duration.ofSeconds(40),60);
    var upload=handoffs.begin(handoff,direct==null?null:receiptId(direct),generation,principal.tenantId(),
        principal.subjectId(),hash,format.mediaType(),fileName,choice,names);
    var deadline=new it.comune.trieste.ouf.onboarding.application.CsvResponseTime(System.nanoTime(),budget);
    String originalName=fileName;
    try {
      return deadline.call(()->{
        try { return sendUpload(upload,client,format,verified,hash,originalName,choice,names,generation,budget); }
        catch(IOException failure) { throw new java.io.UncheckedIOException(failure); }
      });
    } catch(java.io.UncheckedIOException failure) { throw failure.getCause(); }
  }

  private ResponseEntity<Map<String,String>> sendUpload(ManagedFileChatHandoff.Upload upload,OAuth2AuthorizedClient client,
      ManagedFileContentInspector.Format format,byte[] verified,String hash,String fileName,String choice,String names,
      long generation,java.time.Duration budget) throws IOException {
    HttpURLConnection connection=null;
    boolean decided=false;
    try {
      connection=openUpload();
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(5000);
      connection.setReadTimeout((int)Math.max(1,budget.toMillis()));
      connection.setRequestMethod("POST");
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(verified.length);
      connection.setRequestProperty("Authorization", "Bearer " + client.getAccessToken().getTokenValue());
      connection.setRequestProperty("Content-Type", format.mediaType());
      connection.setRequestProperty("X-Content-SHA256", hash);
      connection.setRequestProperty(ManagedFileStagingApi.RECEIPT,upload.attempt().toString());
      if (format.excel()) connection.setRequestProperty(ManagedFileStagingApi.CHOICE,choice);
      if (names!=null) connection.setRequestProperty(ManagedFileStagingApi.NAMES,names);
      if(fileName!=null)connection.setRequestProperty(ManagedFileStagingApi.FILE_NAME,fileName);
      it.comune.trieste.ouf.onboarding.application.CsvResponseTime.check();
      try (var target = connection.getOutputStream()) {
        target.write(verified);
      }
      int code = connection.getResponseCode();
      if(code!=201) {
        boolean startup=code==503 && "waiting".equals(connection.getHeaderField("X-OUF-Startup"));
        boolean busy=(format.excel() || format.spatial()) && code==429 && readerBusy(connection.getErrorStream());
        var phase=startup || busy ? UploadState.NOT_STARTED :
            java.util.Set.of(400,401,403,413,415,422).contains(code)?UploadState.REJECTED:UploadState.UNKNOWN;
        decided=true;
        handoffs.transition(upload,phase);
        if(busy || startup) {
          var after=connection.getHeaderField("Retry-After");
          var reply=ResponseEntity.status(code).cacheControl(CacheControl.noStore())
              .header("X-Upload-Version",Long.toString(generation+1));
          ThsRetryAfter.withDefault(reply,ThsRetryAfter.seconds(after));
          if(startup) return reply.header("X-OUF-Startup","waiting").build();
          return reply.body(busy(after,format).getBody());
        }
      }
      if(format.spatial() && code==422){
        try(var body=connection.getErrorStream()){
          if(body!=null){
            byte[] data=body.readNBytes(4097);
            if(data.length<=4096){
              var problem=json.readTree(data);
              String reason=problem.path("code").asText();
              if(reason.matches("ONB_SHP_[A-Z_]{1,60}")){
                var error=it.comune.trieste.ouf.onboarding.application.SpatialTables.failure(reason.substring(8));
                return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore())
                    .body(Map.of("code",reason,"detail",error.getMessage()));
              }
            }
          }
        }
      }
      if (format.excel() && code==422) {
        var refusal=excelRefusal(connection.getErrorStream());
        if (refusal!=null) return ResponseEntity.status(422).cacheControl(CacheControl.noStore()).body(refusal);
      }
      if (code != 201) {
        var reply=ResponseEntity.status(code >= 400 && code < 600 ? code : 502).cacheControl(CacheControl.noStore());
        if(it.comune.trieste.ouf.onboarding.application.RowRetry.temporary(code)) {
          var hint=connection.getHeaderField("Retry-After");
          ThsRetryAfter.apply(reply,ThsRetryAfter.seconds(hint));
        }
        return reply.build();
      }
      try (InputStream body = connection.getInputStream()) {
        byte[] bounded = body.readNBytes(4097);
        if (bounded.length > 4096) throw new IOException("Gateway upload result exceeded limit");
        var result = json.readTree(bounded);
        if (format.excel() && !ManagedFileContentInspector.CSV.equals(result.path("media_type").asText()))
          throw new IOException("Gateway upload result missing Excel derivation");
        if(format.spatial() && !ManagedFileContentInspector.GPKG.equals(result.path("media_type").asText()))
          throw new IOException("Gateway upload result missing GeoPackage");
        var id = result.path("asset_id").asText();
        if (!id.matches("[0-9a-f-]{36}")) throw new IOException("Gateway upload result missing asset ID");
        var committed=handoffs.registered(upload);
        if(committed==null || !UUID.fromString(id).equals(committed.get("asset_id")))
          throw new IOException("Gateway upload receipt unverified");
        var response=new java.util.LinkedHashMap<String,String>();
        response.put("assetId",id);
        response.put("status","STAGED");
        response.put("mediaType",format.excel()?ManagedFileContentInspector.CSV:
            format.spatial()?ManagedFileContentInspector.GPKG:format.mediaType());
        if(format.spatial() && result.path("spatialNotice").isTextual())
          response.put("spatialNotice",result.path("spatialNotice").textValue());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(response);
      }
    } catch(IOException failure) {
      if(!decided) {
        // A successful commit may already have won the race with a lost reply.
        try { handoffs.transition(upload,UploadState.UNKNOWN); }
        catch(DomainFailure conflict) { /* Reconcile through the authenticated session. */ }
      }
      throw failure;
    } finally {
      if(connection!=null) connection.disconnect();
    }
  }

  Map<String,String> excelRefusal(InputStream body) throws IOException {
    if (body==null) return null;
    try (body) {
      byte[] bytes=body.readNBytes(4097);
      if (bytes.length>4096) return null;
      var problem=json.readTree(bytes);
      if (problem==null) return null;
      String code=problem.path("code").asText();
      String detail=problem.path("detail").asText();
      if ("ONB_FILE_LIMIT_EXCEEDED".equals(code) && CsvLimits.refused(detail))
        return Map.of("code",code,"limit","csv.counts","detail",detail);
      for (var failure:ExcelTables.Failure.values())
        if (code.equals("ONB_EXCEL_"+failure.name())) return Map.of("code",code,"detail",failure.error().getMessage());
      return null;
    } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
      return null;
    }
  }

  boolean readerBusy(InputStream body) throws IOException {
    if (body==null) return false;
    try (body) {
      byte[] bytes=body.readNBytes(4097);
      return bytes.length<=4096 && java.util.Set.of("ONB_EXCEL_BUSY","ONB_SHP_BUSY").contains(json.readTree(bytes).path("code").asText());
    }
  }

  private static ResponseEntity<Map<String,String>> busy(String after,ManagedFileContentInspector.Format format) {
    var reason=ExcelTables.busy();
    return ThsRetryAfter.withDefault(ResponseEntity.status(reason.status()),ThsRetryAfter.seconds(after))
        .cacheControl(CacheControl.noStore())
        .body(Map.of("code",format.spatial()?"ONB_SHP_BUSY":reason.code(),"detail",
            format.spatial()?"Il lettore geografico è occupato. Riprova tra poco.":reason.getMessage()));
  }

  static byte[] verifiedBody(InputStream source, long declaredSize, ManagedFileContentInspector.Format format,
      ManagedFileContentInspector inspector) throws IOException {
    byte[] bytes = source.readNBytes(format.maxBytes() + 1);
    inspector.checkSize(format, bytes.length);
    if (bytes.length == 0 || declaredSize > 0 && declaredSize != bytes.length)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "UPLOAD_SIZE_MISMATCH");
    // The preview and the authoritative confirmation both open Excel exclusively in the child.
    if (!format.excel() && !ManagedFileContentInspector.ZIP.equals(format.mediaType())) inspector.verify(format, bytes);
    return bytes;
  }

  static ResponseEntity<byte[]> asset(String name, MediaType type, ManagedFileContentInspector inspector, ObjectMapper json) throws IOException {
    byte[] body = ThsAssets.read(name);
    if (type.equals(MediaType.TEXT_HTML)) {
      // Extensions and MIME values come exclusively from the closed format registry.
      var formats = new java.util.LinkedHashMap<>(inspector.formats());
      if (!formats.containsKey("csv")) formats.values().removeIf(ManagedFileContentInspector.Format::excel);
      if(!formats.containsKey("gpkg")) formats.remove("zip");
      boolean shape=formats.containsKey("zip");
      String html = new String(body, StandardCharsets.UTF_8)
          .replace("{{formats}}", json.writeValueAsString(formats))
          .replace("{{extensions}}", "." + String.join(",.", formats.keySet())+(shape?",.shp,.shx,.dbf,.prj,.cpg":""))
          .replace("{{shapeHint}}",shape?"<p>Shapefile: seleziona uno ZIP oppure insieme .shp, .shx, .dbf e .prj con lo stesso nome. Aggiungi .cpg se disponibile.</p>":"")
          .replace("{{labels}}", String.join(", ", formats.keySet()).toUpperCase(java.util.Locale.ROOT));
      body = html.getBytes(StandardCharsets.UTF_8);
    }
    return ResponseEntity.ok().contentType(type).cacheControl(CacheControl.noStore())
        .header("X-Content-Type-Options", "nosniff")
        .header("Referrer-Policy", "no-referrer")
        .header("X-Frame-Options", "DENY")
        .header("Content-Security-Policy", "default-src 'none'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
        .body(body);
  }
}
