package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Only configured Gateway routes. No endpoint or credential from a model or a caller. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
class RowSemantic {
  static final String READ = "ouf.semantic.row-model.read";
  static final String ASSESS = "ouf.semantic.row-model.assess";
  static final String TERM_NOT_IN_RELEASE = "SEM_TERM_NOT_IN_RELEASE";
  @Value("${ouf.onboarding.row-model.codelist-url:}")
  private String codelistUrl;
  @Value("${ouf.onboarding.row-model.codelist-v1-enabled:false}") private boolean codes;
  @Value("${ouf.onboarding.row-model.first-lot-url:}") private String firstLotUrl;
  @Value("${ouf.onboarding.row-model.first-lot-token-file:}") private String firstLotToken;

  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.jdbc.core.simple.JdbcClient checkpointDb;

  @Value("${ouf.onboarding.row-model.codelist-v2-enabled:false}") private boolean joint;
  @Value("${ouf.onboarding.row-model.codelist-v3-enabled:false}") private boolean third;
  boolean thirdEnabled() { return third && v2; }
  boolean jointEnabled() { return joint && v2; }
  boolean codesEnabled() { return codes && v2; }

  CodelistCheckpoint checkpoint(ObjectNode context,JsonNode proposal,boolean api,String observation) {
    return new CodelistCheckpoint(checkpointDb,context,proposal,api,observation);
  }

  private static String dependency(String owner,String url) {
    return "codelist-v1:"+owner+":"+hash(JSON.getNodeFactory().textNode(url));
  }

  private static String thirdDependency(String url) {
    return "codelist-v3:semantic:"+hash(JSON.getNodeFactory().textNode(url));
  }

  private static String jointDependency(String url) {
    return "codelist-v2:semantic:"+hash(JSON.getNodeFactory().textNode(url));
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
  void checkCodelistDependencies() {
    if (workloadTenant.isBlank()) return;
    if (jointEnabled() && !codelistUrl.isBlank())
      recovery.probe(workloadTenant,jointDependency(codelistUrl),(key,cause)->ready(codelistUrl,key,cause,CodelistPractice.PROFILE,true));
    if (!codesEnabled()) return;
    if (!firstLotUrl.isBlank()) recovery.probe(workloadTenant,dependency("ingestion",firstLotUrl),(key,cause)->ready(firstLotUrl,key,cause));
    if (!codelistUrl.isBlank()) recovery.probe(workloadTenant,dependency("semantic",codelistUrl),(key,cause)->ready(codelistUrl,key,cause));
  }

  @Value("${ouf.onboarding.row-model.csv-reader-proofs-v1:false}") private boolean typed;

  long readerReady(String key,boolean review,String cause) {
    if (!typed || !v2 || workloadTenant.isBlank()
        || !Set.of("CATALOG_UNAVAILABLE","SOURCE_UNAVAILABLE","SOURCE_RATE_LIMITED","SOURCE_OUTCOME_UNKNOWN").contains(cause)) return 0;
    boolean assessment=review && !"CATALOG_UNAVAILABLE".equals(cause);
    return ready(assessment?assessUrl:catalogUrl,key,
        cause,RowCsvReaderProofs.READY_PROFILE);
  }

  private long ready(String route,String key,String cause) {
    return ready(route,key,cause,CodelistPractice.PROFILE);
  }

  private long ready(String route,String key,String cause,String profile) {
    return ready(route,key,cause,profile,false);
  }

  private long ready(String route,String key,String cause,String profile,boolean jointProbe) {
    try {
      var uri=URI.create(route);
      if (!"https".equals(uri.getScheme()) || uri.getUserInfo()!=null || uri.getRawQuery()!=null || uri.getFragment()!=null) return 0;
      String scope=hash(JSON.createArrayNode().add(workloadTenant).add(key));
      var probe=HttpRequest.newBuilder(uri).timeout(CsvResponseTime.limit(route.equals(assessUrl)?ASSESSMENT:EXCHANGE))
          .header("OUF-Ready-Scope",scope).header("OUF-Ready-Cause",cause)
          .header("Cache-Control","no-cache").method("HEAD",HttpRequest.BodyPublishers.noBody()).build();
      var answer=workload(null).send(probe,HttpResponse.BodyHandlers.discarding());
      if (jointProbe && answer.statusCode()!=204) jointStatus(answer.statusCode(),answer.headers());
      if (RowRetry.temporary(answer.statusCode())) exchangeStatus(answer.statusCode(),answer.headers());
      if (answer.statusCode()==401 || answer.statusCode()==403)
        throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null);
      if (answer.statusCode()!=204 || answer.sslSession().map(s->s.getLocalCertificates())
          .filter(chain->chain.length>0).isEmpty()) return 0;
      return readyEpoch(answer.headers(),scope,cause,profile);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return 0;
    } catch (IOException | IllegalArgumentException unavailable) { return 0; }
  }

  static long readyEpoch(HttpHeaders headers,String scope,String cause) {
    return readyEpoch(headers,scope,cause,CodelistPractice.PROFILE);
  }

  private static long readyEpoch(HttpHeaders headers,String scope,String cause,String profile) {
    if (!headers.allValues("OUF-Ready-Profile").equals(List.of(profile))
        || !headers.allValues("OUF-Ready-Scope").equals(List.of(scope))
        || !headers.allValues("OUF-Ready-Cause").equals(List.of(cause))
        || headers.allValues("OUF-Ready-Epoch").size()!=1) return 0;
    try { return Math.max(0,headers.firstValueAsLong("OUF-Ready-Epoch").orElse(0)); }
    catch (NumberFormatException invalid) { return 0; }
  }

  ObjectNode firstLot(String tenant,ObjectNode request) {
    if (!codesEnabled() || firstLotUrl.isBlank() || firstLotToken.isBlank()
        || firstLotToken.equals(assessmentCredential) || firstLotToken.equals(catalogCredential)
        || firstLotUrl.equals(assessUrl) || firstLotUrl.equals(codelistUrl)) throw new SecurityException();
    require(canonical(request).getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=65536,"ROW_SIZE");
    return post(tenant,"ouf.ingestion.codelist.first-lot",firstLotUrl,request,firstLotToken,"ingestion",true);
  }
  @Value("${ouf.onboarding.row-model.terms-url:}") private String termsUrl;
  @Value("${ouf.onboarding.row-model.discovery-proof-url:}") private String discoveryProofUrl;

  ObjectNode discoveryProof(String tenant,ObjectNode question) {
    if(!v2 || discoveryProofUrl.isBlank() || discoveryProofUrl.equals(termsUrl)
        || discoveryProofUrl.equals(catalogUrl) || discoveryProofUrl.equals(assessUrl)) throw new SecurityException();
    try {
      return post(tenant,READ,discoveryProofUrl,question,catalogCredential,"semantic",true,CsvResponseTime::check);
    } catch(SourceApiFetchPort.Failure failure) {
      throw proofFailure(failure);
    }
  }

  static RuntimeException proofFailure(SourceApiFetchPort.Failure failure) {
    if(failure.transientFailure()) return failure;
    if("SOURCE_ADMISSION_DENIED".equals(failure.code())) return new SecurityException();
    if(failure.httpStatus()==409 && ("ASSESS_RECEIPT_EXPIRED".equals(failure.reason())
        || "DISCOVERY_RELEASE_CHANGED".equals(failure.reason()) || "MEANING_METADATA_STALE".equals(failure.reason())))
      return SourceApiConversation.conflict(failure.reason());
    return CsvDiscoveryOffers.invalid();
  }
  @Value("${ouf.onboarding.row-model.v2-enabled:false}") private boolean v2;
  @Value("${ouf.onboarding.row-model.catalog-token-file:}") private String catalogCredential;
  @Value("${ouf.onboarding.row-model.assess-token-file:}") private String assessmentCredential="";
  @Value("${ouf.onboarding.row-model.assess-token-directory:}") private String assessmentDirectory;
  @Value("${ouf.onboarding.row-model.workload-client:}") private String workloadClient;
  @Value("${ouf.onboarding.row-model.gateway-audience:}") private String gatewayAudience;
  @Value("${ouf.onboarding.row-model.gateway-issuer:}") private String gatewayIssuer;
  @Value("${ouf.onboarding.row-model.issuer-public-key:}") private String publicKey;
  @org.springframework.beans.factory.annotation.Autowired
  private it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry grants;
  private final SourceApiRecovery recovery;
  private final String catalogUrl, assessUrl, tokenFile, workloadTenant;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowControlGateway channel;

  private HttpClient workload(org.springframework.security.oauth2.jwt.Jwt jwt) {
    if(channel!=null) return channel.workloadHttp(workloadTenant,workloadClient,jwt,http);
    if(jwt!=null && jwt.hasClaim("cnf")) throw new SecurityException();
    return http;
  }

  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  RowSemantic(SourceApiRecovery recovery,
      @Value("${ouf.onboarding.row-model.catalog-url:}") String catalogUrl,
      @Value("${ouf.onboarding.row-model.assess-url:}") String assessUrl,
      @Value("${ouf.onboarding.row-model.token-file:}") String tokenFile,
      @Value("${ouf.onboarding.row-model.workload-tenant:}") String workloadTenant) {
    this.workloadTenant=workloadTenant;
    this.recovery = recovery;
    this.catalogUrl = catalogUrl;
    this.assessUrl = assessUrl;
    this.tokenFile = tokenFile;
  }

  record Release(JsonNode catalog, JsonNode generation) {
    Release {
      RowSchema.definition("catalog",catalog);
      require(generation.isIntegralNumber() && generation.longValue()>0
          || generation.isTextual() && !generation.asText().isBlank() && generation.asText().length()<=256,
          "ROW_GENERATION");
    }
    Release copy() { return new Release(catalog.deepCopy(),generation.deepCopy()); }
    boolean matches(ObjectNode material) {
      return catalog.equals(material.get("catalog")) && generation.equals(material.get("generation"));
    }
  }

  private static <T> SourceApiRecovery.Question<T> question(String url,ObjectNode body,java.util.function.UnaryOperator<T> copy) {
    return new SourceApiRecovery.Question<>(url+(body==null?"":"#"+hash(body)),copy);
  }

  Release catalog(String tenant) {
    return release(exchange(tenant,READ,catalogUrl,null));
  }

  // The queued assessment already has a durable budget covering both calls.
  Release readerCatalog(String tenant,boolean queued) {
    java.util.function.Supplier<Release> call=()->release(exchange(tenant,READ,catalogUrl,null,()->{}));
    return queued?call.get():recovery.fetch(tenant,SourceApiRecovery.CATALOG,READ,question(catalogUrl,null,Release::copy),call);
  }

  static ObjectNode jointCatalogRequest() {
    var request=JSON.createObjectNode();
    request.putArray("extensions").add(CodelistProfiles.V2);
    return request;
  }

  Release jointCatalog(String tenant,boolean typed,boolean queued) {
    require(jointEnabled(),"CODELIST_VERSION_UNSUPPORTED");
    return jointCatalog(tenant,typed,queued,CodelistProfiles.V2);
  }

  Release thirdCatalog(String tenant,boolean typed,boolean queued) {
    require(thirdEnabled(),"CODELIST_VERSION_UNSUPPORTED");
    return jointCatalog(tenant,typed,queued,CodelistProfiles.V3);
  }

  private Release jointCatalog(String tenant,boolean typed,boolean queued,String profile) {
    var request=JSON.createObjectNode();
    request.putArray("extensions").add(profile);
    java.util.function.Supplier<Release> call=()->{
      var response=exchange(tenant,READ,catalogUrl,request,typed || queued?()->{}:null);
      CodelistProfiles.requireVersion(response,profile);
      RowSchema.CodesV2.V2.part("iri",response.required("generation"));
      require(response.size()==3,"ROW_RELEASE");
      return new Release(response.required("catalog"),response.get("generation"));
    };
    if (typed && !queued && CodelistProfiles.V3.equals(profile))
      return recovery.fetch(tenant,thirdDependency(catalogUrl),READ,question(catalogUrl,request,Release::copy),call);
    return typed && !queued?recovery.fetch(tenant,SourceApiRecovery.CATALOG,READ,question(catalogUrl,request,Release::copy),call):call.get();
  }

  private Release release(ObjectNode response) {
    if (codesEnabled() || response.has("extensions")) CodelistPractice.requireProfile(response);
    if (codesEnabled()) require(response.path("generation").asText().matches(
        "^[A-Za-z][A-Za-z0-9+.-]*:[^\\s<>\"{}|\\\\^`]+$"),"ROW_GENERATION");
    if (v2) require(response.size()==(response.has("extensions")?3:2) && response.path("generation").isTextual(),"ROW_RELEASE");
    return new Release(response.path("catalog"),response.path("generation"));
  }

  ObjectNode assess(String tenant, ObjectNode request) {
    // Assessment itself is not evidence. Only the authenticated callback can change the archive.
    return exchange(tenant,ASSESS,assessUrl,request);
  }

  ObjectNode assessCsv(String tenant,ObjectNode request,Runnable beforeDispatch) {
    if (!v2) throw new SecurityException();
    return exchange(tenant,ASSESS,assessUrl,request,Objects.requireNonNull(beforeDispatch));
  }

  ObjectNode terms(String tenant,ObjectNode request) {
    if (!v2 || termsUrl.isBlank() || termsUrl.equals(catalogUrl) || termsUrl.equals(assessUrl)
        || termsUrl.equals(codelistUrl)) throw unavailable();
    return exchange(tenant,READ,termsUrl,request);
  }

  ObjectNode families(String tenant,ObjectNode request,boolean queued) {
    if(!v2 || !termsUrl.endsWith("/api/internal/v1/semantic/row-model/terms")) throw new SecurityException();
    return exchange(tenant,READ,termsUrl.substring(0,termsUrl.lastIndexOf('/')+1)+"families",request,queued?()->{}:null);
  }

  ObjectNode codelistCsv(String tenant,ObjectNode request,Runnable beforeDispatch) {
    if (CodelistProfiles.joint(request)) {
      require(CodelistProfiles.enabled(this,request),"CODELIST_VERSION_UNSUPPORTED");
      CodelistProfiles.requireVersion(request,CodelistProfiles.version(request));
    }
    if (!v2 || codelistUrl.isBlank() || codelistUrl.equals(assessUrl) || codelistUrl.equals(catalogUrl))
      throw unavailable();
    return exchange(tenant,ASSESS,codelistUrl,request,Objects.requireNonNull(beforeDispatch));
  }

  ObjectNode codelist(String tenant,ObjectNode request) {
    if (codelistUrl.isBlank() || codelistUrl.equals(assessUrl) || codelistUrl.equals(catalogUrl)) throw unavailable();
    return exchange(tenant,ASSESS,codelistUrl,request);
  }

  private ObjectNode exchange(String tenant,String capability,String url,ObjectNode body) {
    return exchange(tenant,capability,url,body,null);
  }

  private ObjectNode exchange(String tenant,String capability,String url,ObjectNode body,Runnable beforeDispatch) {
    String credential=tokenFile;
    if (v2) {
      if (READ.equals(capability)) credential=catalogCredential;
      else if (beforeDispatch!=null) {
        if (assessmentCredential.isBlank() || assessmentCredential.equals(catalogCredential)) throw new SecurityException();
        credential=assessmentCredential;
      } else {
        var source=source(body);
        if (assessmentDirectory.isBlank() || !source.isTextual()) throw unavailable();
        // Atomic rotation by the workload identity provider. No caller path components.
        credential=Path.of(assessmentDirectory).resolve(hash(source).substring(7)).toString();
      }
    }
    return post(tenant,capability,url,body,credential,"semantic",v2,beforeDispatch);
  }

  private static JsonNode source(ObjectNode body) {
    return body.has("sourceId")?body.get("sourceId"):body.at("/basis/source/sourceId");
  }

  private org.springframework.security.oauth2.jwt.Jwt verify(String token,String tenant,String scope,String expectedSource) {
    if (gatewayIssuer.isBlank() || gatewayAudience.isBlank() || publicKey.isBlank() || workloadClient.isBlank())
      throw unavailable();
    try {
      var pem=Files.readString(Path.of(publicKey),java.nio.charset.StandardCharsets.US_ASCII)
          .replace("-----BEGIN PUBLIC KEY-----","").replace("-----END PUBLIC KEY-----","").replaceAll("\\s","");
      var key=java.security.KeyFactory.getInstance("RSA").generatePublic(
          new java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(pem)));
      var jwt=RowControlGateway.outboundDecoder(
          (java.security.interfaces.RSAPublicKey)key).decode(token);
      if (READ.equals(scope) && expectedSource==null) checkReader(jwt,gatewayIssuer,gatewayAudience,workloadClient,tenant,scope);
      else if (!matches(jwt,gatewayIssuer,gatewayAudience,workloadClient,tenant,scope,expectedSource))
        throw new SecurityException();
      return jwt;
    } catch (org.springframework.security.oauth2.jwt.JwtValidationException invalid) {
      if(READ.equals(scope) && RowRetry.expired(invalid)) throw readerUnavailable();
      throw new SecurityException();
    } catch (NoSuchFileException absent) {
      if(READ.equals(scope)) throw readerUnavailable();
      throw new SecurityException();
    } catch (RowDelivery.Transient outage) {
      throw outage;
    } catch (IOException|java.security.GeneralSecurityException|RuntimeException invalid) {
      throw new SecurityException();
    }
  }

  static boolean matches(org.springframework.security.oauth2.jwt.Jwt jwt,String issuer,String audience,String client,
                         String tenant,String scope,String source) {
    return identity(jwt,issuer,audience,client,tenant,scope,source) && jwt.getExpiresAt().isAfter(Instant.now());
  }

  static RowDelivery.Transient readerUnavailable() { return new RowDelivery.Transient(0); }

  static void checkReader(org.springframework.security.oauth2.jwt.Jwt jwt,String issuer,String audience,String client,
                          String tenant,String scope) {
    if(!identity(jwt,issuer,audience,client,tenant,scope,null)) throw new SecurityException();
    if(!jwt.getExpiresAt().isAfter(Instant.now())) throw readerUnavailable();
  }

  private static boolean identity(org.springframework.security.oauth2.jwt.Jwt jwt,String issuer,String audience,String client,
                                  String tenant,String scope,String source) {
    var claims=jwt.getClaims();
    return issuer.equals(jwt.getClaimAsString("iss")) && jwt.getAudience().contains(audience)
        && jwt.getExpiresAt()!=null
        && (jwt.getNotBefore()==null || !jwt.getNotBefore().isAfter(Instant.now()))
        && "SERVICE".equals(claims.get("ouf_actor_type")) && tenant.equals(claims.get("tenant_id"))
        && scope.equals(claims.get("scope")) && (source==null?!claims.containsKey("source_id"):source.equals(claims.get("source_id")))
        && client.equals(claims.getOrDefault("azp",claims.get("client_id")))
        && client.equals(claims.getOrDefault("client_id",claims.get("azp")));
  }

  private static final Duration ASSESSMENT=Duration.ofSeconds(55);
  private static final Duration EXCHANGE=Duration.ofSeconds(40);

  static HttpRequest request(URI destination,String token,ObjectNode body,String owner,boolean mtls,String capability) {
    // Use the negotiated operation, independent of file size or optional fields.
    var timeout=ASSESS.equals(capability)?ASSESSMENT:EXCHANGE;
    var builder=HttpRequest.newBuilder(destination).timeout(CsvResponseTime.limit(timeout))
        .header("Accept","application/json").header("Authorization","Bearer "+token);
    if (body==null) return builder.POST(HttpRequest.BodyPublishers.noBody()).build();
    if (!mtls || !"semantic".equals(owner)) builder.header("Idempotency-Key",hash(body));
    return builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(canonical(body))).build();
  }

  ObjectNode post(String tenant,String capability,String url,ObjectNode body,String credential,String owner,boolean mtls) {
    return post(tenant,capability,url,body,credential,owner,mtls,null);
  }

  private ObjectNode post(String tenant,String capability,String url,ObjectNode body,String credential,String owner,
                          boolean mtls,Runnable beforeDispatch) {
    if (body!=null) require(canonical(body).getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=MAX_BYTES,"ROW_SIZE");
    if (workloadTenant.isBlank() || !workloadTenant.equals(tenant)) throw new SecurityException();
    var destination = URI.create(url);
    if (!"https".equals(destination.getScheme()) || destination.getHost()==null || destination.getUserInfo()!=null
        || destination.getRawQuery()!=null || destination.getFragment()!=null || credential.isBlank()
        || "semantic".equals(owner) && catalogUrl.equals(assessUrl)) throw unavailable();
    // The local identity provider rotates one file per scope atomically. Read anew on every attempt.
    String token;
    try (var stream = Files.newInputStream(Path.of(credential))) {
      byte[] bytes = stream.readNBytes(16385);
      if (bytes.length>16384) throw unavailable();
      token = new String(bytes,java.nio.charset.StandardCharsets.US_ASCII).strip();
      if (!token.matches("[A-Za-z0-9._~+/-]+=*")) throw unavailable();
    } catch (NoSuchFileException absent) {
      if (mtls && READ.equals(capability) && beforeDispatch!=null) throw readerUnavailable();
      throw unavailable();
    } catch (IOException e) { throw unavailable(); }
    org.springframework.security.oauth2.jwt.Jwt jwt=null;
    if (mtls && "ouf.ingestion.codelist.first-lot".equals(capability))
      jwt=verify(token,tenant,capability,source(body).asText());
    if (mtls && "semantic".equals(owner)) {
      try {
        jwt=verify(token,tenant,capability,beforeDispatch!=null || READ.equals(capability)?null:source(body).textValue());
      } catch(RowDelivery.Transient outage) {
        if(beforeDispatch==null) throw unavailable();
        throw outage;
      }
      if (beforeDispatch!=null && !READ.equals(capability)) {
        var actor=it.comune.trieste.ouf.onboarding.api.IamSecurityConfiguration.verifiedPrincipal(
            jwt,gatewayAudience,"ouf_actor_type");
        grants.requireCsv(actor,source(body).textValue(),capability);
      }
    }
    HttpClient transport;
    try { transport=mtls?workload(jwt):http; }
    catch(RowDelivery.Transient wait) {
      if(beforeDispatch==null) throw unavailable();
      throw wait;
    }
    var request=request(destination,token,body,owner,mtls,capability);
    if (beforeDispatch!=null && (url.equals(assessUrl) || url.equals(catalogUrl) || url.equals(discoveryProofUrl))) {
      // The persisted CSV attempt already owns the budget and Retry-After.
      beforeDispatch.run();
      return send(transport,request,mtls,false,CodelistProfiles.joint(body),CodelistProfiles.third(body));
    }
    try {
      boolean families="semantic".equals(owner) && READ.equals(capability) && body!=null && body.has("roots")
          && url.endsWith("/row-model/families");
      if(families && beforeDispatch!=null) return send(transport,request,mtls,true,false,false);
      boolean terms=families || "semantic".equals(owner) && READ.equals(capability) && url.equals(termsUrl);
      String resource=families?capability+"/families":terms?capability+"/terms":url.equals(codelistUrl)?capability+"/codelist":capability;
      if (body!=null && mtls && !terms && !url.equals(catalogUrl)) {
        // Keep the incident on the dependency and source across job IDs and retries.
        var source=body.path("sourceId");
        if (source.isMissingNode()) source=body.at("/basis/source/sourceId");
        if (source.isMissingNode()) source=body.at("/mapping/scope/sourceId");
        if (source.isMissingNode()) source=body.at("/lot/scope/sourceId");
        require(source.isTextual(),"ROW_SCOPE");
        resource+=":"+hash(source);
      }
      if (beforeDispatch!=null) beforeDispatch.run();
      boolean preliminary=body!=null && body.has("extensions") && (url.equals(codelistUrl) || url.equals(firstLotUrl));
      String binding=preliminary?(CodelistProfiles.joint(body)?jointDependency(url):dependency(owner,url)):"row-model:"+owner;
      if (CodelistProfiles.third(body)) binding=thirdDependency(url);
      // Catalog and terms depend on the request alone. A verification always reaches its owner.
      boolean plain="semantic".equals(owner) && READ.equals(capability) && (terms || url.equals(catalogUrl));
      return recovery.fetch(tenant,binding,resource,plain?question(url,body,ObjectNode::deepCopy):null,
          () -> send(transport,request,mtls,terms,CodelistProfiles.joint(body),CodelistProfiles.third(body)));
    } catch (SourceApiFetchPort.Failure failure) {
      if(beforeDispatch!=null && url.endsWith("/row-model/families")) throw failure;
      if ((codesEnabled() || jointEnabled() || thirdEnabled()) && body!=null && body.has("extensions") && (url.equals(firstLotUrl) || url.equals(codelistUrl))
          && !failure.transientFailure()) {
        var rejected=SourceApiService.failure(HttpStatus.CONFLICT,"CODELIST_EXCHANGE_REJECTED",false);
        rejected.initCause(failure);
        throw rejected;
      }
      throw translated(failure,capability);
    }
  }

  static RuntimeException translated(SourceApiFetchPort.Failure failure,String capability) {
    if (!"SOURCE_ADMISSION_DENIED".equals(failure.code())) {
      var error=unavailable();
      if (RowRetry.definitive(failure) || failure.httpStatus()!=0) error.initCause(failure);
      return error;
    }
    var status=failure.httpStatus()==401?HttpStatus.UNAUTHORIZED:HttpStatus.FORBIDDEN;
    var details=new HashMap<String,Object>();
    details.put("reason",failure.reason()!=null && failure.reason().matches("[A-Z][A-Z0-9_]{1,63}")
        ?failure.reason():status==HttpStatus.UNAUTHORIZED?"AUTHENTICATION_REQUIRED":"PERMISSION_DENIED");
    details.put("capability",capability);
    details.put("retryable",true);
    if(failure.retryAfter()!=null) details.put("retryAfter",failure.retryAfter().toSeconds());
    var denied=new it.comune.trieste.ouf.onboarding.domain.DomainFailure(status,failure.code(),
        "Accesso negato per "+capability,details);
    denied.initCause(failure);
    return denied;
  }

  static void exchangeStatus(int status,HttpHeaders headers) {
    if (status==200) return;
    // The end of the mandate has its own proof. A route that denies the technical call may be rotating its permissions.
    if (status==401 || status==403)
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofSeconds(RowRetry.hint(headers.allValues("Retry-After"))),
          null,null,null,status);
    if (status!=202 && !RowRetry.temporary(status))
      throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null);
    var values=headers.allValues("Retry-After");
    if (status!=202) throw serviceFailure(status,values);
    if (values.size()>1 || status==202 && values.isEmpty()
        || !values.isEmpty() && !values.getFirst().matches("[1-9][0-9]*")) throw invalid();
    throw new SourceApiFetchPort.Failure(status==429?"SOURCE_RATE_LIMITED":"SOURCE_UNAVAILABLE",
        Duration.ofSeconds(RowRetry.hint(values)));
  }

  static void jointStatus(int status,HttpHeaders headers) {
    if (status==200) return;
    if (Set.of(400,409,410,422).contains(status))
      throw new SourceApiFetchPort.Failure(status==409?"SOURCE_REQUEST_REJECTED":"SOURCE_REQUEST_INVALID",null);
    var delay=Duration.ofSeconds(RowRetry.hint(headers.allValues("Retry-After")));
    if(status==401 || status==403)
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",delay,null,null,null,status);
    throw new SourceApiFetchPort.Failure(status==429?"SOURCE_RATE_LIMITED":"SOURCE_UNAVAILABLE",delay);
  }

  private ObjectNode send(HttpRequest request,boolean mtls,boolean terms) {
    return send(request,mtls,terms,false);
  }

  private ObjectNode send(HttpRequest request,boolean mtls,boolean terms,boolean jointRequest) {
    return send(request,mtls,terms,jointRequest,false);
  }

  static void thirdStatus(int status,HttpHeaders headers) {
    var delay=status==200?Duration.ZERO:Duration.ofSeconds(RowRetry.hint(headers.allValues("Retry-After")));
    if (status==401 || status==403) throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",delay);
    jointStatus(status,HttpHeaders.of(Map.of("Retry-After",List.of(Long.toString(delay.toSeconds()))),(k,v)->true));
  }

  static SourceApiFetchPort.Failure serviceFailure(int status,List<String> hints) {
    var outage=RowRetry.unavailable(status,hints);
    return outage==null?null:new SourceApiFetchPort.Failure(status==429?"SOURCE_RATE_LIMITED":"SOURCE_UNAVAILABLE",
        Duration.ofSeconds(outage.retryAfter),null,null,null,status);
  }

  private ObjectNode send(HttpRequest request,boolean mtls,boolean terms,boolean jointRequest,boolean thirdRequest) {
    return send(http,request,mtls,terms,jointRequest,thirdRequest);
  }

  private ObjectNode send(HttpClient transport,HttpRequest request,boolean mtls,boolean terms,boolean jointRequest,boolean thirdRequest) {
    long started=System.nanoTime();
    var configured=request.timeout().orElse(EXCHANGE);
    var timeout=CsvResponseTime.limit(configured);
    if(timeout.compareTo(configured)<0) request=HttpRequest.newBuilder(request,(name,value)->true).timeout(timeout).build();
    var expired=new java.util.concurrent.atomic.AtomicBoolean();
    try {
      var response = transport.send(request,HttpResponse.BodyHandlers.ofInputStream());
      try (var in = response.body()) {
        // ofInputStream completes on headers. Charge the body to the same deadline.
        long remaining=timeout.toNanos()-(System.nanoTime()-started);
        var timer=java.util.concurrent.CompletableFuture.runAsync(()->{
          expired.set(true);
          try { in.close(); } catch(IOException ignored) {}
        },java.util.concurrent.CompletableFuture.delayedExecutor(
            Math.max(remaining,0L),java.util.concurrent.TimeUnit.NANOSECONDS));
        try {
          if (mtls && response.sslSession().map(session->session.getLocalCertificates())
              .filter(chain->chain.length>0).isEmpty()) throw invalid();
          int status = response.statusCode();
          // The code of the owner, when there is one. RowRefusal decides which codes a person can correct.
          if (Set.of(400,409,413,422).contains(status) && !(terms && status==422))
            throw new SourceApiFetchPort.Failure(status==409?"SOURCE_REQUEST_REJECTED":"SOURCE_REQUEST_INVALID",
                asked(response),refusalCode(status,in),null,null,status);
          if(status>=400 && status<500 && status!=401 && status!=403 && status!=422 && !RowRetry.temporary(status))
            throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",asked(response),null,null,null,status);
          boolean preliminary=codesEnabled() && request.uri().toString().equals(firstLotUrl);
          if (thirdRequest) thirdStatus(status,response.headers());
          else if (jointRequest) jointStatus(status,response.headers());
          else if (preliminary || (codesEnabled() || jointEnabled() || thirdEnabled()) && request.uri().toString().equals(codelistUrl)) {
            if (!preliminary && status==202) throw invalid();
            exchangeStatus(status,response.headers());
          }
          else if (RowRetry.temporary(status)) exchangeStatus(status,response.headers());
          // Semantic names the next check when it knows it. None of these codes proves that a person has refused.
          if (status==401 || status==403) throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",asked(response),
              denialReason(in),null,null,status);
          boolean missingTerm=terms && status==422;
          if (!missingTerm) {
            if (mtls && status!=200 || status<200 || status>=300) throw invalid();
          }
          byte[] bytes = in.readNBytes(MAX_BYTES+1);
          if (expired.get() || System.nanoTime()-started>=timeout.toNanos()) throw new HttpTimeoutException("ROW_TIMEOUT");
          if (jointRequest && bytes.length==0) throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
          var reply=bytes.length==0 && request.method().equals("POST") ? JSON.createObjectNode() : parse(bytes);
          if (missingTerm) {
            if (!TERM_NOT_IN_RELEASE.equals(reply.path("code").textValue()))
              throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",asked(response),null,null,null,status);
            return JSON.createObjectNode().put("code",TERM_NOT_IN_RELEASE);
          }
          return reply;
        } finally { timer.cancel(false); }
      }
    } catch (ConnectException | HttpTimeoutException | javax.net.ssl.SSLHandshakeException transientFailure) {
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
    } catch (IOException | IllegalArgumentException malformed) {
      if (expired.get() || jointRequest) throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
      throw invalid();
    }
  }

  private static String refusalCode(int status,java.io.InputStream in) {
    return status==413?"ROW_SIZE":denialReason(in);
  }

  // Only a symbolic error code crosses the boundary. An empty, stalled or malformed
  // error body cannot turn the HTTP denial into an availability error.
  private static String denialReason(java.io.InputStream in) {
    var timer=java.util.concurrent.CompletableFuture.runAsync(()->{
      try { in.close(); } catch(IOException ignored) {}
    },java.util.concurrent.CompletableFuture.delayedExecutor(2,java.util.concurrent.TimeUnit.SECONDS));
    try {
      byte[] bytes=in.readNBytes(4097);
      if(bytes.length==0 || bytes.length>4096) return null;
      var error=parse(bytes);
      for(String key:List.of("reason","reasonCode","code")) {
        String code=error.path(key).asText("");
        if(code.matches("[A-Z][A-Z0-9_]{1,63}")) return code;
      }
    } catch(IOException | IllegalArgumentException ignored) {
      // The status and Retry-After are still authoritative.
    } finally { timer.cancel(false); }
    return null;
  }

  static Duration asked(HttpResponse<?> response) {
    int seconds=RowRetry.hint(response.headers().allValues("Retry-After"));
    return seconds>0?Duration.ofSeconds(seconds):null;
  }

  private static SourceApiFetchPort.Failure invalid() {
    return new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null);
  }

  private static RuntimeException unavailable() {
    return SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",false);
  }
}
