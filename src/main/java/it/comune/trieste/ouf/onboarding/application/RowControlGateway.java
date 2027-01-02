package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.CsvExecutionRule;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.security.oauth2.jwt.*;

/** Private outbound only. May drain withdrawals even after admission has closed. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowControlGateway implements RowDelivery.Channel, CsvExecutionRule.Clients, Configured.Owner {
  record Key(String tenant,String source,String producer,String recipient,String operation) {}
  static final String QUARANTINE="QUARANTINE";

  QuarantineReminders.Summary quarantines(String tenant,String source,boolean udp,ObjectNode query) {
    var target=udp?"UDP":"INGESTION_RUNTIME";
    var route=resolve(new Key(tenant,source,"ONBOARDING",target,QUARANTINE));
    require(route.template,"ROW_ROUTE");
    var scope=udp?query.required("scope"):query;
    require(source.equals(scope.path("sourceId").textValue()) && (!udp || tenant.equals(scope.path("tenant").textValue())),"ROW_ROUTE");
    if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("ROW_PROOF_TX");
    return recovery.fetch(tenant,SourceApiRecovery.REMINDER+target,recoveryResource(QUARANTINE,source),()->{
      try {
        var reply=send(route,route.post,null,query,4096,65536,()->true);
        return QuarantineReminders.summary(source,udp,reply);
      } catch(RowDelivery.Transient wait) { throw unavailable(wait); }
      catch(SourceApiFetchPort.Failure classified) { throw classified; }
      catch(SecurityException denied) { throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null); }
      catch(RuntimeException invalid) { throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null); }
    });
  }

  /**
   * Asks UDP whether it keeps the original of a run. The practice may have ended long ago, so the question needs an
   * ordinary permission and not the approval of a load. For the same reason its route is optional and is not
   * part of the binding of the loads: adding it never stops one that is running.
   */
  static final String CUSTODY="CUSTODY";
  static final String VISIBILITY="VISIBILITY";
  static final String OPEN_DATA="OPEN_DATA";
  /** The comparison of a new version with what is published. Optional like CUSTODY: it comes before any approval. */
  static final String VERSION="CSV_VERSION";
  static final String REFERENCES="REFERENCES", PREVIEW="REFERENCE_PREVIEW", DEFINITION="REFERENCE_DEFINITION";
  private static final Set<String> REFERENCE_ROUTES=Set.of(REFERENCES,PREVIEW,DEFINITION);
  @Value("${ouf.onboarding.row-model.references-enabled:false}") private boolean references;

  ObjectNode reference(String tenant,String source,String operation,ObjectNode body,boolean lookup,
      java.util.function.BooleanSupplier valid,java.util.function.BiFunction<byte[],String,String> delegation) {
    require(references && REFERENCE_ROUTES.contains(operation) && (!lookup || REFERENCES.equals(operation))
        && (delegation!=null)==(!lookup && !DEFINITION.equals(operation)),"ROW_ROUTE");
    if(PREVIEW.equals(operation)) {
      ReferenceBindingV1.keysRequest(body);
      require(tenant.equals(body.at("/binding/tenant").textValue()) && source.equals(body.at("/binding/sourceId").textValue()),"ROW_ROUTE");
    } else if(DEFINITION.equals(operation)) {
      if(body.has("contract")) ReferenceBindingV1.candidatesRequest(body);
      else CsvHuman.fields(body,"definitionId","version");
    } else if(lookup) CsvHuman.fields(body,"tenant","sourceId","eventId","bodyHash");
    else CsvHuman.fields(body,"eventId","action","binding","previewHash","decisionRef");
    var route=resolve(new Key(tenant,source,"ONBOARDING",DEFINITION.equals(operation)?"SEMANTIC":"UDP",operation));
    require(route.template,"ROW_ROUTE");
    return send(route,lookup?route.lookup:route.post,null,body,lookup?4096:1<<20,1<<20,valid,delegation);
  }

  static final String DOUBTS="/api/udp/v1/governance/references/doubts/";

  /** The doubts of a person use the private origin and the certificate of the rules. The bearer stays the person's. */
  <T> HttpResponse<T> doubts(String tenant,boolean write,HttpRequest.Builder request,HttpResponse.BodyHandler<T> body)
      throws IOException,InterruptedException {
    var route=routes().get(new Key(tenant,"$CSV","ONBOARDING","UDP",REFERENCES));
    if(!references || route==null) throw new SecurityException();
    return route.http.send(request.uri(route.post.resolve(DOUBTS+(write?"decide":"read"))).build(),body);
  }

  /** The answer of UDP, also when it closes the comparison. A refusal keeps the code of the contract. */
  ObjectNode version(String tenant,String source,String operation,ObjectNode body) {
    if("differences".equals(operation)) throw new SecurityException();
    var route=resolve(new Key(tenant,source,"ONBOARDING","UDP",VERSION));
    return send(route,URI.create(route.post+"/"+operation),null,body,"start".equals(operation)?MAX_BYTES:CsvComparison.PAGE,
        MAX_BYTES,()->true);
  }

  ObjectNode differences(com.fasterxml.jackson.databind.JsonNode start,ObjectNode body,
                         java.util.function.BiFunction<byte[],String,String> delegation) {
    var route=resolve(new Key(start.required("tenant").asText(),start.required("sourceId").asText(),"ONBOARDING","UDP",VERSION));
    var url=URI.create(route.post+"/differences");
    require(CsvHumanDelegation.PATH.equals(url.getRawPath()),"ROW_ROUTE");
    return send(route,url,null,body,CsvComparison.PAGE,CsvComparison.PAGE,()->true,Objects.requireNonNull(delegation));
  }

  ObjectNode openData(ObjectNode body,boolean lookup,java.util.function.BooleanSupplier valid) {
    var route=resolve(new Key(body.required("tenant").textValue(),body.required("sourceId").textValue(),
        "ONBOARDING","UDP",OPEN_DATA));
    return send(route,lookup?route.lookup:route.post,body.required("eventId").textValue(),body,
        lookup?4096:VisibilityWire.LIMIT,VisibilityWire.LIMIT,valid);
  }
  @Value("${ouf.onboarding.row-model.visibility-enabled:false}") private boolean visibilityEnabled;
  @Value("${ouf.onboarding.row-model.permits-not-before:1970-01-01T00:00:00Z}") private String permitsNotBefore="1970-01-01T00:00:00Z";

  ObjectNode visibility(ObjectNode body,boolean lookup,java.util.function.BooleanSupplier valid) {
    var route=resolve(new Key(body.required("tenant").textValue(),body.required("sourceId").textValue(),
        "ONBOARDING","UDP",VISIBILITY));
    return send(route,lookup?route.lookup:route.post,body.required("eventId").textValue(),body,
        lookup?4096:VisibilityWire.LIMIT,VisibilityWire.LIMIT,valid);
  }
  private static final String CUSTODY_PATH="/api/internal/v1/lake/original-custody",CUSTODY_SCOPE="ouf.udp.original-custody.read";
  static Key csvKey(Key k) { return new Key(k.tenant,"$CSV",k.producer,k.recipient,k.operation); }
  record Route(URI post,URI exchange,URI lookup,Path credential,String fingerprint,HttpClient http,Key key,String client,String scope,boolean template) {
    Route(URI post,URI exchange,URI lookup,Path credential,String fingerprint,HttpClient http,Key key,String client,String scope) {
      this(post,exchange,lookup,credential,fingerprint,http,key,client,scope,"$CSV".equals(key.source));
    }

    /** The exchange host admits negotiated messages only. The same practice may hold no vocabulary at all. */
    URI target(ObjectNode payload) {
      return exchange!=null && (payload.has("extensions") || CodelistProfiles.profile(payload.get("mapping"))!=null)
          ?exchange:post;
    }
  }
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<AuthorizationPolicyRegistry> policies;
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<RowCsvPractice> practices;

  @Override public String client(String tenant,String producer) {
    String value=installed.get().clients.get(List.of(tenant,producer));
    if(value==null) throw new SecurityException();
    return value;
  }

  private void authorize(Route route,Jwt jwt) {
    var actor=jwt==null
        ?new PrincipalContext(route.client,route.key.tenant,PrincipalContext.ActorType.SERVICE,
            route.client,route.fingerprint,issuer,audience,Set.of(route.scope))
        :it.comune.trieste.ouf.onboarding.api.IamSecurityConfiguration.verifiedPrincipal(jwt,audience,"ouf_actor_type");
    if(CUSTODY.equals(route.key.operation)) policies.getObject().requireUdpRead(actor,route.key.source,route.scope);
    else policies.getObject().requireExecution(actor,route.key.source,route.scope);
  }

  void requirePreparation(String tenant,String source) {
    var route=resolve(new Key(tenant,source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT"));
    if(!route.template) throw new SecurityException();
    authorize(route,null);
  }
  private final JdbcClient database;
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<org.springframework.transaction.support.TransactionTemplate> transactions;

  private boolean csv(Key key) {
    return database.sql("""
        select exists(select from ouf_onboarding.csv_practice where tenant_id=:t and source_id=:s)
        """).param("t",key.tenant).param("s",key.source).query(Boolean.class).single();
  }

  private Route resolve(Key key) {
    if("$CSV".equals(key.source)) throw new SecurityException();
    if (!csv(key)) return Objects.requireNonNull(routes().get(key));
    var route=routes().get(csvKey(key));
    if(route==null) throw new SecurityException();
    return new Route(route.post,route.exchange,route.lookup,route.credential,route.fingerprint,
        route.http,key,route.client,route.scope,true);
  }

  PreflightRoute csvProfile(String tenant,String source) {
    var practice=practices.getIfAvailable();
    if(practice==null) throw new SecurityException();
    try { practice.requireApproved(tenant,source); }
    catch(DomainFailure stale) { throw new SecurityException(); }
    return rehearsalProfile(tenant,source);
  }

  private static boolean load(Key k) {
    return "$CSV".equals(k.source) && !REFERENCE_ROUTES.contains(k.operation) && !Set.of(CUSTODY,VISIBILITY,OPEN_DATA,VERSION,QUARANTINE).contains(k.operation);
  }

  // Local sizing and configuration binding only. Dispatch always rechecks approval in begin().
  PreflightRoute rehearsalProfile(String tenant,String source) {
    var key=new Key(tenant,source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT");
    require(csv(key) && installed.get().profiles.containsKey(csvKey(key)),"ROW_ROUTE");
    for(String to:List.of("INGESTION_RUNTIME","UDP")) {
      for(String op:List.of("CHECK","PUBLISH","WITHDRAW","MAPPING_READ"))
        require(routes().containsKey(csvKey(new Key(tenant,source,"MAPPING_READ".equals(op)?"AUTHORIZATION":"ONBOARDING",to,op))),"ROW_ROUTE");
    }
    for(String role:List.of("ONBOARDING","AUTHORIZATION"))
      for(String op:List.of("INSTALLED","HEAD"))
        require(routes().containsKey(csvKey(new Key(tenant,source,role,"UDP",op))),"ROW_ROUTE");
    require(routes().containsKey(csvKey(new Key(tenant,source,"ONBOARDING","UDP","INSTALL"))),"ROW_ROUTE");
    var pins=routes().values().stream().filter(r->tenant.equals(r.key.tenant) && load(r.key))
        .map(Route::fingerprint).sorted().toList();
    var active=database.sql("""
        select jsonb_build_array(bundle_id,version,extract(epoch from activated_at))::text
          from ouf_authorization.active_policy_bundle where singleton_key
        """).query(String.class).single();
    // The policy is not part of the binding: every step authorizes its own call against the active one.
    return new PreflightRoute(installed.get().profiles.get(csvKey(key)),hash(JSON.valueToTree(pins)),
        hash(JSON.valueToTree(List.of(active,pins))));
  }

  static void preflightAck(ObjectNode facts,ObjectNode reply) {
    require(reply.size()==1 && hash(facts).equals(reply.path("preflightHash").textValue()),"CSV_PREFLIGHT");
  }

  ObjectNode csvCall(String tenant,String source,String role,String to,String op,ObjectNode body,
                     java.util.function.BooleanSupplier valid) {
    var k=new Key(tenant,source,role,to,op);
    require(csv(k),"ROW_ROUTE");
    var r=resolve(k);
    boolean check="CHECK".equals(op),p="PREFLIGHT".equals(op);
    try {
      var reply=send(r,r.target(body),p?hash(body):null,body,check?fileBytes(body):p?65536:4096,4096,valid);
      if(p) preflightAck(body,reply);
      return reply;
    } catch(RowDelivery.Transient e) {
      throw unavailable(e);
    } catch(SecurityException denied) {
      throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null);
    } catch(IllegalArgumentException | IllegalStateException | JwtException unverified) {
      // Token, TLS or an unusable reply. It says nothing about the content of the request.
      // Only our own codes are written: another message could repeat a token or a header.
      String code=String.valueOf(unverified.getMessage());
      LOG.warn("ROW_CALL_UNVERIFIED to={} operation={} cause={} code={}",to,op,unverified.getClass().getSimpleName(),
          code.matches("[A-Z][A-Z0-9_]{2,60}")?code:"-");
      throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null);
    }
  }

  private CompletableFuture<HttpResponse<InputStream>> begin(Route route,HttpRequest request,
        java.util.function.BooleanSupplier valid,Jwt jwt,ObjectNode payload,Installed snapshot) {
    // The digest of a large candidate is ready before the locks.
    String digest=digest(route.key,payload);
    // Start the HTTP request while the same policy and source rows as revocation are fenced.
    // The response future is awaited only after transaction commit.
    return transactions.getObject().execute(status->{
      if(database.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
          .query(String.class).optional().isEmpty()) throw new RowDelivery.Transient(0);
      database.sql("select source_id from ouf_onboarding.source where source_id=:s for share")
          .param("s",route.key.source).query(String.class).single();
      authorize(route,jwt);
      boolean removal="WITHDRAW".equals(route.key.operation) ||
          "MAPPING_READ".equals(route.key.operation) && payload.path("allowed").isBoolean() && !payload.path("allowed").booleanValue();
      if(!removal && load(csvKey(route.key)) && !request.uri().equals(route.lookup) && !lockRenewal(database,route.key,payload)) {
        var binding=csvProfile(route.key.tenant,route.key.source).binding();
        lockDispatch(database,practices.getObject(),route.key,binding,payload,digest);
      }
      verifyToken(jwt,route,issuer,audience);
      if(!installed.current(snapshot)) throw new RowDelivery.Transient(0);
      if(!valid.getAsBoolean()) throw new SecurityException();
      return route.http.sendAsync(request,HttpResponse.BodyHandlers.ofInputStream());
    });
  }

  /**
   * The next decision on data already promoted. The day authorized for the load and the routes it was bound to
   * are over: what counts is the installed publication, still active, and the permission of this call.
   */
  static boolean lockRenewal(JdbcClient database,Key key,ObjectNode payload) {
    if(!Set.of("PUBLISH","MAPPING_READ").contains(key.operation)) return false;
    var event=UUID.fromString(payload.required("eventId").asText());
    if(!database.sql("select renewal from ouf_onboarding.row_control_event where event_id=:e").param("e",event)
        .query(Boolean.class).optional().orElse(false)) return false;
    database.sql("""
        select x.practice_id from ouf_onboarding.csv_execution x
        join ouf_onboarding.published_configuration p on p.publication_id=x.publication_id and p.active
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id and v.state='ACTIVE'
        join ouf_onboarding.row_mapping_bundle b on b.publication_id=x.publication_id
        join ouf_onboarding.row_control_event e on e.bundle_ref=b.bundle_ref and e.event_id=:e and e.operation=:op
        where x.phase='VISIBLE' and x.incident is null and b.tenant_id=:t and b.source_id=:s and b.bundle_ref=:ref
          and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where tenant_id=:t and source_id=:s)
          and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s and closes)
          and not exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=:s and not allowed)
        for share of x
        """).param("e",event).param("op",key.operation).param("t",key.tenant).param("s",key.source)
        .param("ref",payload.required("bundleRef").asText()).query(UUID.class).optional().orElseThrow(SecurityException::new);
    return true;
  }

  static void lockDispatch(JdbcClient database,RowCsvPractice csv,Key key,String binding,ObjectNode payload,String digest) {
    // Same order as receipt registration: the practice version before its execution.
    // A source with one practice has no doubt. With more versions the message says which one it belongs to.
    var practice=database.sql("""
        select p.practice_id from ouf_onboarding.csv_practice p left join ouf_onboarding.csv_execution x using(practice_id)
        where p.tenant_id=:t and p.source_id=:s and (x.facts::jsonb#>>'{scope,bundleRef}'=:ref
          or not exists(select from ouf_onboarding.csv_practice o where o.source_id=p.source_id and o.practice_id<>p.practice_id))
        """).param("t",key.tenant).param("s",key.source).param("ref",publication(payload))
        .query(UUID.class).optional().orElseThrow(SecurityException::new);
    csv.approved(key.tenant,practice,key.source,true);
    String frozen=database.sql("""
        select x.facts from ouf_onboarding.csv_execution x
        join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.source s on s.source_id=p.source_id and s.status<>'DISABLED'
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id
        where p.tenant_id=:t and p.source_id=:s and x.practice_id=:p and x.incident is null and coalesce(x.routes_binding,:b)=:b
          and v.state in ('DRAFT','ACTIVE')
          and (x.phase<>'BLOCKED' or (x.receipt_id is not null and :closing))
          and (x.reissue is not null and :technical and (x.facts::jsonb->>'expiresAt')::timestamptz>clock_timestamp()
            or x.phase='PROMOTING' and :head
            or (x.pair is null or coalesce(x.technical::jsonb->>'expiresAt',x.pair::jsonb->'grant'->>'expiresAt')::timestamptz>clock_timestamp())
              and (x.facts::jsonb->>'expiresAt')::timestamptz>clock_timestamp())
          and ouf_onboarding.row_withdrawal_head(:t,:s)=0
          and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s and closes)
          and not exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=:s and not allowed)
        for share of x
        """).param("t",key.tenant).param("s",key.source).param("p",practice).param("b",binding)
        .param("closing",Set.of("INSTALLED","HEAD").contains(key.operation))
        // After the receipt, reading the result stays possible beyond the authorized day.
        .param("technical",Set.of("PREFLIGHT","CHECK","PUBLISH","MAPPING_READ","INSTALLED","HEAD").contains(key.operation))
        .param("head","HEAD".equals(key.operation))
        .query(String.class).optional().orElseThrow(SecurityException::new);
    var facts=parse(frozen.getBytes(StandardCharsets.UTF_8));
    checkPayload(key,payload,facts,digest);
  }

  private static String publication(ObjectNode payload) {
    for(String place:List.of("/bundleRef","/scope/bundleRef","/mapping/scope/bundleRef","/candidate/mapping/scope/bundleRef"))
      if(payload.at(place).isTextual()) return payload.at(place).textValue();
    return "";
  }

  /** The digest of the candidate in the payload, for the operations that carry one. */
  static String digest(Key key,ObjectNode payload) {
    return switch(key.operation) {
      case "CHECK" -> hash(payload);
      case "INSTALL" -> bareHash(payload.required("candidate"));
      default -> null;
    };
  }

  static void checkPayload(Key key,ObjectNode payload,ObjectNode facts,String digest) {
    var scope=facts.required("scope");
    require(key.tenant.equals(scope.path("tenant").textValue()) && key.source.equals(scope.path("sourceId").textValue()),
        "CSV_BINDING");
    if (CodelistProfiles.joint(facts)) {
      var selected=CodelistProfiles.selected(facts);
      if ("INSTALLED".equals(key.operation))
        CodelistProfiles.requireVersion(payload,selected);
      if ("INSTALL".equals(key.operation)) {
        require(!payload.has("extensions"),"ROW_COMPATIBILITY");
        CodelistProfiles.requireVersion(payload.at("/candidate/publication"),selected);
        CodelistProfiles.checkCandidate(payload.required("candidate"),true);
      }
      if ("CHECK".equals(key.operation)) {
        CodelistProfiles.requireVersion(payload.path("publication"),selected);
        CodelistProfiles.checkCandidate(payload,false);
      }
    }
    switch(key.operation) {
      case "PREFLIGHT" -> require(facts.equals(payload),"CSV_PREFLIGHT");
      case "CHECK" -> require(facts.required("candidateHash").textValue().equals(digest),"CSV_CHECK");
      case "HEAD" -> require(scope.equals(payload.get("scope")),"CSV_HEAD");
      case "INSTALL","INSTALLED","PUBLISH","MAPPING_READ" -> {
        for(String name:List.of("tenant","sourceId","bundleRef")) require(scope.required(name).equals(payload.get(name)),"CSV_BINDING");
        if("INSTALLED".equals(key.operation)) require(facts.required("candidateHash").equals(payload.get("candidateHash")),"CSV_BINDING");
        if("INSTALL".equals(key.operation)) require(facts.get("candidateHash").textValue().equals(digest)
            && payload.required("asset").equals(payload.at("/candidate/asset")),"CSV_BINDING");
      }
      default -> throw new SecurityException();
    }
  }

  // CSV and Semantic share the same Onboarding client and its single key entry.
  HttpClient workloadHttp(String tenant,String client,Jwt jwt,HttpClient fallback) {
    var snapshot=installed.get();
    var key=new Key(tenant,"$CSV","ONBOARDING","INGESTION_RUNTIME","PREFLIGHT");
    var route=snapshot.routes.get(key);
    if(route==null) {
      if(jwt!=null && jwt.hasClaim("cnf")) throw new SecurityException();
      return fallback;
    }
    if(!route.client.equals(client)) throw new SecurityException();
    if(jwt!=null) verifyLocal(snapshot,route,key,jwt);
    return route.http;
  }

  private void verifyLocal(Installed snapshot,Route route,Key key,Jwt jwt) {
    if(!installed.current(snapshot) || retired!=null && snapshot.routes.get(key).http!=route.http)
      throw new RowDelivery.Transient(0);
    var cert=snapshot.certificates.get(key);
    if(cert==null) {
      if(jwt.hasClaim("cnf")) throw new SecurityException();
      return;
    }
    try { verifyCertificate(jwt,cert); }
    catch(SecurityException mismatch) {
      // Only a token bound to the predecessor is evidence of a rotation in progress.
      var old=snapshot.predecessors.get(key);
      if(old==null || !(jwt.getClaims().get("cnf") instanceof Map<?,?> proof)
          || !old.equals(proof.get("x5t#S256"))) throw mismatch;
      throw new RowDelivery.Transient(0);
    }
  }

  private static String thumbprint(X509Certificate certificate) {
    try {
      var digest=java.security.MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    } catch(java.security.GeneralSecurityException invalid) { throw new SecurityException(); }
  }

  static void verifyCertificate(Jwt jwt,X509Certificate certificate) {
    try {
      certificate.checkValidity();
      // RFC 8705 binds the actual leaf, even when the service identity is unchanged.
      if(jwt.getClaims().containsKey("cnf")) {
        if(!(jwt.getClaims().get("cnf") instanceof Map<?,?> proof) || !thumbprint(certificate).equals(proof.get("x5t#S256")))
          throw new SecurityException();
      }
    } catch(java.security.GeneralSecurityException invalid) { throw new SecurityException(); }
  }

  // Spring defaults to the servlet caller. Outbound calls check cnf against their own TLS key entry.
  static JwtDecoder outboundDecoder(java.security.interfaces.RSAPublicKey rsa) {
    var decoder=NimbusJwtDecoder.withPublicKey(rsa).build();
    decoder.setJwtValidator(new org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator<>(
        JwtTypeValidator.jwt(),new JwtTimestampValidator()));
    return decoder;
  }

  private record Verifier(String pem,JwtDecoder decoder) {}
  private final Path issuerKey;
  private volatile Verifier verifier;

  // Read at every call, never at startup: a rotated issuer key needs no restart, and a missing one is a wait.
  private JwtDecoder decoder() {
    try {
      var pem=Files.readString(issuerKey,StandardCharsets.US_ASCII);
      var current=verifier;
      if(current!=null && current.pem.equals(pem)) return current.decoder;
      var spec=new java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(
          pem.replace("-----BEGIN PUBLIC KEY-----","").replace("-----END PUBLIC KEY-----","").replaceAll("\\s","")));
      var rsa=(java.security.interfaces.RSAPublicKey)java.security.KeyFactory.getInstance("RSA").generatePublic(spec);
      current=new Verifier(pem,outboundDecoder(rsa));
      verifier=current;
      return current.decoder;
    } catch(IOException unavailable) {
      throw new RowDelivery.Transient(0);
    } catch(java.security.GeneralSecurityException | IllegalArgumentException invalid) {
      throw new IllegalStateException("ROW_IDENTITY");
    }
  }

  private final String issuer,audience;
  /** The routes of the installation with their identities: all of them, or none. */
  private record Installed(Map<Key,Route> routes,Map<Key,RowPeriodicGrant.Profile> profiles,
      Map<Key,X509Certificate> certificates,Map<List<String>,String> clients,Map<Key,String> predecessors) {}
  private final Configured<Installed> installed;
  private final Set<String> watched=new HashSet<>();
  private volatile Installed retired;

  private void reload() {
    synchronized(installed) {
      var old=installed.invalidate();
      if(old!=null) {
        retired=old;
        old.routes.values().stream().map(Route::http).distinct().forEach(HttpClient::shutdown);
      }
    }
  }

  private Map<Key,Route> routes() { return installed.get().routes; }
  @Override public List<Configured<?>> configured() { return List.of(installed); }
  private final RowDelivery delivery,lots;
  @org.springframework.beans.factory.annotation.Autowired(required=false) private RowLotCommands.Owner owner;
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<RowPeriodicPreflight> periodic;
  @org.springframework.beans.factory.annotation.Autowired private SourceApiRecovery recovery;
  private final Set<String> busy=ConcurrentHashMap.newKeySet();
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowControlGateway.class);

  RowControlGateway(JdbcClient db,SslBundles ssl,String issuer,String audience,String publicKeyFile,String file) {
    this(db,ssl,issuer,audience,publicKeyFile,file,false);
  }

  @org.springframework.beans.factory.annotation.Autowired
  RowControlGateway(JdbcClient db,SslBundles ssl,
      @Value("${ouf.onboarding.row-control.issuer}") String issuer,
      @Value("${ouf.onboarding.row-control.audience}") String audience,
      @Value("${ouf.onboarding.row-control.issuer-public-key}") String publicKeyFile,
      @Value("${ouf.onboarding.row-control.routes-file}") String file,
      @Value("${ouf.onboarding.open-data.enabled:false}") boolean openData) {
    this.database=db;
    this.issuer=issuer;
    this.audience=audience;
    require(!issuer.isBlank() && !audience.isBlank(),"ROW_IDENTITY");
    issuerKey=Path.of(publicKeyFile);
    delivery=new RowDelivery(db);
    lots=new RowDelivery(db,true);
    installed=Configured.once("ROW_CHANNEL",()->install(ssl,Path.of(file),openData));
  }

  private static void need(boolean valid,String message) {
    if(!valid) throw new Configured.Invalid(message);
  }

  private Installed install(SslBundles ssl,Path file,boolean openData) {
    var routes=new HashMap<Key,Route>();
    var profiles=new HashMap<Key,RowPeriodicGrant.Profile>();
    var certificates=new HashMap<Key,X509Certificate>();
    var csvClients=new HashMap<List<String>,String>();
    var profile=parse(Configured.bytes(file,MAX_BYTES));
    need(profile.size()==1 && profile.path("routes").isArray() && !profile.path("routes").isEmpty(),
        "OUF_ONB_ROW_CONTROL_ROUTES_FILE richiede un oggetto con il solo elenco routes non vuoto");
    var owners=new HashMap<String,String>();
    var clients=new HashMap<String,HttpClient>();
    var keysSeen=new HashSet<String>();
    var identities=new HashSet<String>();
    var csvBundles=new HashMap<List<String>,String>();
    int index=0;
    for (var item:profile.get("routes")) {
      index++;
      try {
        require(item.isObject(),"ROW_ROUTE");
        if(!references && REFERENCE_ROUTES.contains(item.path("operation").asText())) continue;
        if(!openData && OPEN_DATA.equals(item.path("operation").asText())) continue;
        for (String field:List.of("tenant","sourceId","producer","recipient","operation","url","clientId",
            "sslBundle","tokenFile","scope"))
          require(item.path(field).isTextual() && !item.path(field).asText().isBlank(),"ROW_ROUTE");
        String producer=item.get("producer").asText(),recipient=item.get("recipient").asText();
        String operation=item.get("operation").asText(),bundle=item.get("sslBundle").asText();
        Key key=new Key(item.get("tenant").asText(),item.get("sourceId").asText(),producer,recipient,operation);
        Path filePath=Path.of(item.get("tokenFile").asText());
        var token=location(filePath);
        if("$CSV".equals(key.source)) {
          require(!Files.isDirectory(token) && filePath.isAbsolute(),"tokenFile deve indicare un file assoluto per scope");
          require(!Set.of("DECISION","DISTINCT").contains(operation),"operazione non autorizzata per CSV");
          var role=List.of(key.tenant,producer);
          String workload=item.get("clientId").textValue();
          require(workload.equals(csvClients.computeIfAbsent(role,k->workload))
              && bundle.equals(csvBundles.computeIfAbsent(role,k->bundle)),"clientId e sslBundle devono essere unici per titolare");
        } else require(!key.source.startsWith("$") && !CUSTODY.equals(operation),"sourceId deve essere $CSV o una fonte API");
        var post=endpoint(item.get("url").asText());
        boolean preflight="PREFLIGHT".equals(operation);
        boolean direct=preflight || Set.of("CHECK","DISTINCT","INSTALLED","HEAD",CUSTODY,VERSION,QUARANTINE,DEFINITION,PREVIEW).contains(operation);
        var lookup=direct?null:endpoint(item.required("lookupUrl").asText());
        boolean negotiable=item.has("exchangeUrl");
        require(!negotiable || preflight || "CHECK".equals(operation),"ROW_ROUTE");
        var exchange=negotiable?endpoint(item.get("exchangeUrl").asText()):null;
        boolean csvPreflight=preflight && "$CSV".equals(key.source);
        require(!csvPreflight || !item.has("policyUntil"),"Il PREFLIGHT CSV usa i permessi correnti");
        require(item.size()==(csvPreflight?12:preflight?13:direct?10:11)+(negotiable?1:0) && (!direct || !item.has("lookupUrl")),"ROW_ROUTE");
        if (preflight) {
          String fetch=RowPeriodicGrant.text(item,"fetchScope");
          require(fetch.matches("\\S+"),"ROW_ROUTE");
          if("$CSV".equals(key.source)) require(RowCsvGrant.CONTENT.equals(fetch),"fetchScope CSV non valido");
          profiles.put(key,new RowPeriodicGrant.Profile(item.get("clientId").textValue(),
              RowPeriodicGrant.digest(item,"gatewayCertificateSha256"),fetch,csvPreflight?null:RowPeriodicGrant.instant(item,"policyUntil")));
        }
        validate(key,post,lookup,item.get("scope").asText());
        if (negotiable) validate(key,exchange,null,item.get("scope").asText());
        for (var identity:List.of("tls:"+bundle,"token:"+token,"client:"+item.get("clientId").asText()))
          {
            String binding="$CSV".equals(key.source) && !identity.startsWith("token:")?"csv:"+producer:operation;
            String previous=owners.putIfAbsent(identity,binding);
            require(previous==null || binding.startsWith("csv:") && binding.equals(previous),"ROW_IDENTITY");
          }
        var fingerprint=item.deepCopy();
        ((ObjectNode)fingerprint).put("issuer",issuer).put("audience",audience);
        if(!watched.contains(bundle)) {
          ssl.addBundleUpdateHandler(bundle,updated->reload());
          watched.add(bundle);
        }
        var tls=ssl.getBundle(bundle);
        {
          boolean template="$CSV".equals(key.source);
          require(tls.getStores().getKeyStore()!=null && tls.getStores().getTrustStore()!=null,"ROW_TLS");
          try {
            var store=tls.getStores().getKeyStore();
            int keys=0;
            for (String alias:Collections.list(store.aliases())) if (store.isKeyEntry(alias)) {
              var chain=Arrays.stream(store.getCertificateChain(alias)).map(X509Certificate.class::cast)
                  .toArray(X509Certificate[]::new);
              var certificate=chain[0];
              var trust=Arrays.stream(tls.getManagers().getTrustManagers()).filter(javax.net.ssl.X509TrustManager.class::isInstance)
                  .map(javax.net.ssl.X509TrustManager.class::cast).findFirst().orElseThrow();
              trust.checkClientTrusted(chain,certificate.getPublicKey().getAlgorithm());
              String identity=TlsIdentity.of(certificate);
              String publicKey=Base64.getEncoder().encodeToString(certificate.getPublicKey().getEncoded());
              require(keysSeen.add(publicKey) || template && clients.containsKey(bundle),"ROW_IDENTITY");
              require(identities.add(identity) || template && clients.containsKey(bundle),"ROW_IDENTITY");
              // Keep key separation above, but never bind a saved route to the rotating key.
              ((ObjectNode)fingerprint).put("publicKey",identity);
              certificates.put(key,certificate);
              if (template || Set.of("PREFLIGHT","INSTALLED","HEAD").contains(operation)) {
                ((ObjectNode)fingerprint).put("certificateSha256",identity);
              }
              keys++;
            }
            require(keys==1,"ROW_TLS");
          } catch (java.security.GeneralSecurityException invalid) { throw new IllegalStateException("ROW_TLS"); }
        }
        var http=clients.computeIfAbsent(bundle,name->{
          return HttpClient.newBuilder().sslContext(tls.createSslContext()).followRedirects(HttpClient.Redirect.NEVER)
              .connectTimeout(Duration.ofSeconds(4)).build();
        });
        require(routes.putIfAbsent(key,new Route(post,exchange,lookup,filePath,hash(fingerprint),http,key,
            item.get("clientId").asText(),item.get("scope").asText()))==null,"ROW_ROUTE");
      } catch(RuntimeException bad) {
        if(Configured.missing(bad)) throw bad;
        throw new Configured.Invalid("OUF_ONB_ROW_CONTROL_ROUTES_FILE, voce "+index+
            " non valida. Verificare campi, rotta, scope, file del token e identità TLS distinte.");
      }
    }
    for(var role:csvClients.keySet()) {
      long count=routes.keySet().stream().filter(k->load(k) && role.getFirst().equals(k.tenant)).count();
      need(count==14,"OUF_ONB_ROW_CONTROL_ROUTES_FILE richiede 14 rotte $CSV per ente, oltre a quella facoltativa CUSTODY");
    }
    var predecessors=new HashMap<Key,String>();
    if(retired!=null) {
      require(retired.routes.keySet().equals(routes.keySet()),"ROW_IDENTITY");
      // A separate trust-store update must not erase the evidence of a pending token rotation.
      predecessors.putAll(retired.predecessors);
      for(var key:routes.keySet()) {
        require(retired.routes.get(key).fingerprint.equals(routes.get(key).fingerprint),"ROW_IDENTITY");
        var old=retired.certificates.get(key);
        if(!old.equals(certificates.get(key))) predecessors.put(key,thumbprint(old));
      }
    }
    return new Installed(routes,profiles,certificates,csvClients,predecessors);
  }

  // The identity provider writes the token, perhaps after this service has started, and replaces it at any moment.
  private static Path location(Path token) {
    try { return token.toRealPath(); }
    catch(IOException absent) { return token.toAbsolutePath().normalize(); }
  }

  static void validate(Key key,URI post,URI lookup,String scope) {
    if(REFERENCE_ROUTES.contains(key.operation)) {
      boolean semantic=DEFINITION.equals(key.operation),preview=PREVIEW.equals(key.operation);
      var path=semantic?"/api/internal/v1/semantic/reference-definitions/read":
          "/api/internal/v1/udp/row-model/onboarding/references"+(preview?"/preview":"");
      require("$CSV".equals(key.source) && "ONBOARDING".equals(key.producer)
          && (semantic?"SEMANTIC":"UDP").equals(key.recipient) && path.equals(post.getRawPath())
          && post.getRawQuery()==null && post.getRawFragment()==null && post.getRawUserInfo()==null
          && Objects.equals(lookup,semantic || preview?null:URI.create(post+"/lookup"))
          && (semantic?"ouf.semantic.reference-definition.read":"ouf.udp.onboarding.references."+(preview?"preview":"write")).equals(scope),"ROW_ROUTE");
      return;
    }
    require(Set.of("INGESTION_RUNTIME","UDP").contains(key.recipient),"ROW_ROUTE");
    String to="UDP".equals(key.recipient)?"udp":"ingestion";
    String from=Set.of("MAPPING_READ","DECISION").contains(key.operation)?"AUTHORIZATION":"ONBOARDING";
    if (Set.of("INSTALLED","HEAD").contains(key.operation)) {
      require(to.equals("udp") && lookup==null && Set.of("ONBOARDING","AUTHORIZATION").contains(key.producer),"ROW_ROUTE");
      from=key.producer;
    } else require(from.equals(key.producer),"ROW_ROUTE");
    String base="/api/internal/v1/"+to+"/";
    String actor=from.toLowerCase(Locale.ROOT);
    String expected;
    switch (key.operation) {
      case "PREFLIGHT" -> {
        require(to.equals("ingestion") && lookup==null,"ROW_ROUTE");
        base+="lot-preflights";
        expected="ouf.ingestion.lot-preflight.write";
      }
      case "INSTALLED","HEAD" -> {
        base+=("HEAD".equals(key.operation)?"lot-head/":"mapping-compatibility/installed/")+from;
        expected="ouf.udp.lot."+actor+"."+key.operation.toLowerCase(Locale.ROOT)+".read";
      }
      case "CHECK","DISTINCT" -> {
        boolean check="CHECK".equals(key.operation);
        require(lookup==null && (check || to.equals("ingestion")),"ROW_ROUTE");
        base+=check?"mapping-compatibility":"lot-distinct/resolve";
        expected=check?(to.equals("udp")?RowGateway.CHECK_U:RowGateway.CHECK_I):RowGateway.DISTINCT;
      }
      case OPEN_DATA -> {
        require("$CSV".equals(key.source) && to.equals("udp") && lookup!=null,"ROW_ROUTE");
        base+="row-model/onboarding/open-data";
        expected="ouf.udp.onboarding.open-data.write";
      }
      case VISIBILITY -> {
        require("$CSV".equals(key.source) && to.equals("udp") && lookup!=null,"ROW_ROUTE");
        base+="row-model/onboarding/visibility";
        expected="ouf.udp.onboarding.visibility.write";
      }
      case QUARANTINE -> {
        require("$CSV".equals(key.source) && lookup==null,"ROW_ROUTE");
        base+=to.equals("udp")?"lot-quarantine/ONBOARDING":"operations/quarantines";
        expected=to.equals("udp")?"ouf.udp.lot.onboarding.quarantine.read":"ouf.ingestion.onboarding.quarantines.read";
      }
      case VERSION -> {
        require("$CSV".equals(key.source) && to.equals("udp") && lookup==null,"ROW_ROUTE");
        base+="csv-version";
        expected=RowGateway.CHECK_U;
      }
      case CUSTODY -> {
        require(to.equals("udp") && lookup==null,"ROW_ROUTE");
        base=CUSTODY_PATH;
        expected=CUSTODY_SCOPE;
      }
      case "INSTALL","DECISION" -> {
        require(to.equals("udp") && lookup!=null,"ROW_ROUTE");
        String kind=key.operation.toLowerCase(Locale.ROOT);
        base+="lot-control/"+from+"/"+kind;
        expected="ouf.udp.lot."+actor+"."+kind;
      }
      case "PUBLISH","MAPPING_READ","WITHDRAW" -> {
        require(lookup!=null,"ROW_ROUTE");
        String kind="WITHDRAW".equals(key.operation)?"withdrawals":"decisions";
        base+="row-model/"+actor+"/"+kind;
        expected="ouf."+to+"."+actor+"."+kind+".write";
      }
      default -> throw new IllegalArgumentException("ROW_ROUTE");
    }
    require(expected.equals(scope) && base.equals(post.getRawPath()) && post.getRawQuery()==null
        && post.getRawFragment()==null && post.getRawUserInfo()==null
        && (lookup==null || lookup.equals(URI.create(post+"/lookup"))),"ROW_ROUTE");
  }

  void requireRoutes(String tenant,String source) {
    require(routes().containsKey(new Key(tenant,source,"ONBOARDING","UDP","INSTALL")),"ROW_ROUTE");
    for (String recipient:List.of("INGESTION_RUNTIME","UDP")) {
      for (String operation:List.of("WITHDRAW","PUBLISH","MAPPING_READ","CHECK")) {
        String owner="MAPPING_READ".equals(operation)?"AUTHORIZATION":"ONBOARDING";
        require(routes().containsKey(new Key(tenant,source,owner,recipient,operation)),"ROW_ROUTE");
      }
    }
  }

  /** {@code previous} also covers the active policy. Only a rolled back version reads it. */
  record PreflightRoute(RowPeriodicGrant.Profile profile,String binding,String previous) {
    PreflightRoute(RowPeriodicGrant.Profile profile,String binding) { this(profile,binding,binding); }
    boolean accepts(Object pinned) { return pinned==null || pinned.equals(binding); }
  }

  PreflightRoute preflightRoute(String tenant,String source) {
    var key=new Key(tenant,source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT");
    var profile=installed.get().profiles.get(key);
    if (profile==null || profile.policyUntil()==null || !profile.policyUntil().isAfter(java.time.Instant.now())) throw new SecurityException();
    var pins=JSON.createArrayNode();
    for (String producer:List.of("ONBOARDING","AUTHORIZATION")) pins.add(periodicBinding(tenant,source,producer));
    routes().values().stream().filter(r->tenant.equals(r.key.tenant) && source.equals(r.key.source))
        .map(Route::fingerprint).sorted().forEach(pins::add);
    return new PreflightRoute(profile,hash(pins));
  }

  void deliverPreflight(String tenant,String source,ObjectNode facts,java.util.function.BooleanSupplier valid) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("ROW_PREFLIGHT_TX");
    var route=Objects.requireNonNull(routes().get(new Key(tenant,source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT")));
    var digest=hash(facts);
    recovery.fetch(tenant,"row-periodic:ONBOARDING","PREFLIGHT:"+facts.required("candidateHash").asText(),()->{
      try {
        var ack=send(route,route.target(facts),digest,facts,65536,4096,valid);
        require(ack.size()==1 && digest.equals(ack.path("preflightHash").textValue()),"ROW_PREFLIGHT_ACK");
        return digest;
      } catch (RowDelivery.Transient e) {
        throw unavailable(e);
      } catch (SourceApiFetchPort.Failure classified) {
        throw classified;
      } catch (SecurityException denied) {
        throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null);
      } catch (RuntimeException invalid) { throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null); }
    });
  }

  String periodicBinding(String tenant,String source,String producer) {
    requireRoutes(tenant,source);
    var pins=JSON.createArrayNode();
    for (String op:List.of("INSTALLED","HEAD")) {
      var route=routes().get(new Key(tenant,source,producer,"UDP",op));
      require(route!=null,"ROW_ROUTE");
      pins.add(route.fingerprint);
    }
    return hash(pins);
  }

  static String recoveryBinding(String producer) { return "row-periodic:"+producer; }
  static String recoveryResource(String operation,String source) { return operation+":"+hash(JSON.valueToTree(source)); }

  record Probe(ObjectNode response,long generation) {}

  Probe periodicRead(String tenant,String source,String producer,String operation,ObjectNode query,
      LongSupplier beginProbe,Consumer<SourceApiFetchPort.Failure> onRejected) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("ROW_PROOF_TX");
    require(Set.of("INSTALLED","HEAD").contains(operation),"ROW_ROUTE");
    var scope="HEAD".equals(operation)?query.path("scope"):query;
    require(tenant.equals(scope.path("tenant").textValue()) && source.equals(scope.path("sourceId").textValue()),"ROW_ROUTE");
    try {
      return recovery.fetch(tenant,recoveryBinding(producer),recoveryResource(operation,source),()->{
        long generation=beginProbe.getAsLong();
        try { return new Probe(periodicExchange(tenant,source,producer,operation,query),generation); }
        catch (RowDelivery.Transient e) {
          throw unavailable(e);
        } catch (SourceApiFetchPort.Failure classified) {
          // Commit the immutable veto before finish can remove the lease. A failure to persist
          // must escape without settling it. A replayed recovery error is not a new U response.
          if ("SOURCE_ADMISSION_DENIED".equals(classified.code())) onRejected.accept(classified);
          throw classified;
        } catch (RuntimeException invalid) { throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null); }
      });
    } catch (SourceApiFetchPort.Failure failure) {
      // Only a fresh HEAD conflict that survived recovery settlement can release the attempt.
      if ("HEAD_CONFLICT".equals(failure.reason())) onRejected.accept(failure);
      throw periodicFailure(failure);
    }
  }

  ObjectNode periodicExchange(String tenant,String source,String producer,String operation,ObjectNode query) {
    var route=Objects.requireNonNull(routes().get(new Key(tenant,source,producer,"UDP",operation)));
    return send(route,route.post,null,query,4096,4096,()->true);
  }

  private static SourceApiFetchPort.Failure unavailable(RowDelivery.Transient e) {
    return new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofSeconds(e.retryAfter),null,null,null,e.status);
  }

  static void checkAvailability(int status,List<String> hints) {
    var outage=RowRetry.unavailable(status,hints);
    if(outage!=null) throw outage;
  }

  // Classify before settlement so transient statuses keep the existing finite budget.
  static void periodicError(int status,List<String> retryAfter) {
    periodicError(status,retryAfter,false);
  }

  static void periodicError(int status,List<String> retryAfter,boolean confirmedHead) {
    if (RowRetry.temporary(status))
      throw new SourceApiFetchPort.Failure(status==429?"SOURCE_RATE_LIMITED":"SOURCE_UNAVAILABLE",
          Duration.ofSeconds(RowRetry.hint(retryAfter)),null,null,null,status);
    switch (status) {
      case 400 -> throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
      case 403 -> throw new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null,
          confirmedHead?"HEAD_DENIED":null,null,null);
      case 409 -> throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null,
          confirmedHead?"HEAD_CONFLICT":null,null,null);
      case 413 -> throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_TOO_LARGE",null);
      default -> throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null,null,null,null,status);
    }
  }

  static DomainFailure periodicFailure(SourceApiFetchPort.Failure failure) {
    return switch (failure.code()) {
      case "SOURCE_REQUEST_INVALID" -> new DomainFailure(HttpStatus.BAD_REQUEST,"ROW_REQUEST_INVALID","Richiesta non valida");
      case "SOURCE_REQUEST_REJECTED" -> new DomainFailure(HttpStatus.CONFLICT,"ROW_HEAD_CONFLICT","Prova in conflitto");
      case "SOURCE_RESPONSE_TOO_LARGE" -> new DomainFailure(HttpStatus.valueOf(413),"ROW_SIZE","Limite superato");
      default -> throw failure;
    };
  }

  private static URI endpoint(String url) {
    var uri=URI.create(url);
    require("https".equals(uri.getScheme()) && uri.getHost()!=null && uri.getRawQuery()==null
        && uri.getFragment()==null && uri.getUserInfo()==null && uri.normalize().equals(uri),"ROW_ROUTE");
    return uri;
  }

  @Scheduled(fixedDelayString="${ouf.onboarding.row-control.poll-ms:1000}")
  void poll() {
    // Without its routes nothing leaves: a delivery must not use up its attempts while a file is missing.
    if(installed.state()!=Configured.State.READY) return;
    delivery.visibility(visibilityEnabled,java.time.Instant.parse(permitsNotBefore));
    for (String recipient:List.of("INGESTION_RUNTIME","UDP")) {
      if (busy.add(recipient)) Thread.startVirtualThread(()->{
        // One at a time, for at most 50: ten thousand renewals must not keep the installations waiting.
        try {
          for (int n=0;n<50 && delivery.step(recipient,this);n++);
          if ("UDP".equals(recipient)) lots.step(recipient,this);
        }
        catch (RuntimeException unavailable) { LOG.warn("ROW_DELIVERY_UNAVAILABLE recipient={}",recipient); }
        finally { busy.remove(recipient); }
      });
    }
  }

  private Route route(ObjectNode body,String recipient) {
    var key=new Key(body.required("tenant").asText(),body.required("sourceId").asText(),
        body.has("disposition")?"AUTHORIZATION":body.path("producer").asText("ONBOARDING"),recipient,
        body.has("candidate")?"INSTALL":body.has("disposition")?"DECISION":body.path("operation").asText("WITHDRAW"));
    return resolve(key);
  }

  @Override public boolean authorized(ObjectNode body) {
    if (body.has("disposition")) return owner!=null && RowLotCommands.approved(owner,body).isAfter(java.time.Instant.now());
    if (body.has("candidate")) {
      var candidate=body.required("candidate");
      RowGateway.verify(candidate.at("/evidence/attestations"),candidate.required("mapping"));
      if ("SCHEMA".equals(candidate.at("/mapping/source/mode").textValue())) {
        return periodic.getObject().currentInstall(body) && (owner==null || owner.current(body.deepCopy()));
      }
      if (candidate.has("asset") && csv(new Key(body.get("tenant").asText(),body.get("sourceId").asText(),"ONBOARDING","UDP","INSTALL")))
        return database.sql("""
            select exists(select from ouf_onboarding.csv_execution where publication_id in
              (select publication_id from ouf_onboarding.row_mapping_bundle where bundle_ref=:r)
              and incident is null and facts::jsonb->>'candidateHash'=:digest)
            """).param("r",body.get("bundleRef").asText()).param("digest",bareHash(candidate)).query(Boolean.class).single();
      return owner!=null && owner.current(body.deepCopy());
    }
    return true;
  }

  private static String bareHash(com.fasterxml.jackson.databind.JsonNode archive) {
    ObjectNode check=JSON.createObjectNode(),evidence=JSON.createObjectNode();
    evidence.setAll((ObjectNode)archive.required("evidence"));
    evidence.remove("attestations");
    check.setAll((ObjectNode)archive);
    check.set("evidence",evidence);
    return hash(check);
  }

  static String readKey(String operation,ObjectNode body) {
    return switch (operation) {
      case "CHECK","DISTINCT" -> null;
      default -> throw new IllegalArgumentException("ROW_ROUTE");
    };
  }

  ObjectNode check(String tenant,String source,String recipient,String operation,ObjectNode body) {
    return check(tenant,source,recipient,operation,body,()->true);
  }

  ObjectNode check(String tenant,String source,String recipient,String operation,ObjectNode body,
                   java.util.function.BooleanSupplier valid) {
    require(Set.of("CHECK","DISTINCT").contains(operation),"ROW_ROUTE");
    var key=new Key(tenant,source,"ONBOARDING",recipient,operation);
    var route=resolve(key);
    boolean schema="CHECK".equals(operation) && "SCHEMA".equals(body.at("/mapping/source/mode").asText());
    return recovery.fetch(tenant,(schema?"row-periodic:":"row-model:")+recipient,operation+":"+hash(JSON.valueToTree(source)),()->{
      try { return send(route,route.target(body),readKey(operation,body),body,fileBytes(body),MAX_BYTES,valid); }
      catch (RowDelivery.Transient e) {
        throw unavailable(e);
      } catch (SourceApiFetchPort.Failure classified) {
        throw classified;
      } catch (RuntimeException invalid) { throw new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null); }
    });
  }

  @Override public String fingerprint(ObjectNode body,String recipient) { return route(body,recipient).fingerprint; }

  @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
    require(reconcile,"ROW_FENCE");
    var route=route(body,recipient);
    String id=body.required("eventId").asText();
    var payload=JSON.createObjectNode().put("eventId",id).put("bodyHash",hash(body))
        .put("tenant",body.required("tenant").asText()).put("sourceId",body.required("sourceId").asText());
    return send(route,route.lookup,id,payload,4096,4096,()->currentRoute(route,body));
  }

  private boolean currentRoute(Route route,ObjectNode body) {
    return route.template || !body.path("allowed").asBoolean()
        || periodic.getObject().currentRoute(route.key.tenant,route.key.source,body.required("bundleRef").asText());
  }

  @Override public ObjectNode dispatch(ObjectNode body,String recipient,java.util.function.BooleanSupplier valid) {
    var route=route(body,recipient);
    return send(route,route.post,body.required("eventId").asText(),body,body.has("candidate")?fileBytes(body):65536,4096,
        ()->valid.getAsBoolean() && currentRoute(route,body));
  }

  private static boolean carriesRows(ObjectNode payload) {
    return payload.at("/asset/rowHashes").isArray() || payload.at("/candidate/asset/rowHashes").isArray();
  }

  private static SourceApiFetchPort.Failure tooLarge() {
    return new SourceApiFetchPort.Failure("SOURCE_RESPONSE_TOO_LARGE",null,null,null,null,413);
  }

  private ObjectNode send(Route route,URI url,String id,ObjectNode payload,int requestLimit,int responseLimit,
                          java.util.function.BooleanSupplier valid) {
    return send(route,url,id,payload,requestLimit,responseLimit,valid,null);
  }

  private ObjectNode send(Route route,URI url,String id,ObjectNode payload,int requestLimit,int responseLimit,
                          java.util.function.BooleanSupplier valid,java.util.function.BiFunction<byte[],String,String> delegation) {
    var bytesOut=(delegation==null?canonical(payload):payload.toString()).getBytes(StandardCharsets.UTF_8);
    if (bytesOut.length>requestLimit && carriesRows(payload)) throw tooLarge();
    if (id==null && bytesOut.length>requestLimit) periodicError(413,List.of());
    require(bytesOut.length<=requestLimit,"ROW_SIZE");
    try {
      String token;
      try (var stream=Files.newInputStream(route.credential)) {
        byte[] raw=stream.readNBytes(16385);
        token=new String(raw,StandardCharsets.US_ASCII).strip();
        require(raw.length<=16384 && token.matches("[A-Za-z0-9._~+/-]+=*"),"ROW_CREDENTIAL");
      } catch(IOException unavailable) { throw new RowDelivery.Transient(0); } // Nothing has been sent.
      Jwt jwt;
      try { jwt=decoder().decode(token); }
      catch(JwtValidationException invalid) {
        // An expired workload token can be replaced during an IAM outage. Never retry bad signatures or identity drift.
        if(RowRetry.expired(invalid))
          throw new RowDelivery.Transient(0);
        throw invalid;
      }
      verifyToken(jwt,route,issuer,audience);
      boolean readInstallation=route.template && installationRead(route.key);
      var builder=HttpRequest.newBuilder(url)
          .header("Accept",readInstallation?"application/json, application/problem+json":"application/json")
          .header("Content-Type","application/json")
          .header("Authorization","Bearer "+token);
      if(delegation!=null) builder.header("X-OUF-Onboarding-Delegation",delegation.apply(bytesOut,route.client));
      if (id!=null) builder.header("Idempotency-Key",id);
      boolean dynamic=route.template;
      var key=dynamic?csvKey(route.key):route.key;
      var snapshot=installed.get();
      var cert=snapshot.certificates.get(key);
      verifyLocal(snapshot,route,key,jwt);
      boolean periodic=!dynamic && cert!=null && ("$CSV".equals(key.source)
          || Set.of("PREFLIGHT","INSTALLED","HEAD").contains(key.operation));
      if (periodic) builder.header("Cache-Control","no-store");
      // Gateway waits 35 s on CSV exchanges (30 s on original custody).
      var timeout=CsvResponseTime.limit(Duration.ofSeconds(CUSTODY.equals(route.key.operation)?35:40));
      var request=builder.timeout(timeout).POST(HttpRequest.BodyPublishers.ofByteArray(bytesOut)).build();
      if (!valid.getAsBoolean()) throw new SecurityException();
      long deadline=System.nanoTime()+timeout.toNanos();
      HttpResponse<InputStream> response;
      if(dynamic) {
        var pending=begin(route,request,valid,jwt,payload,snapshot);
        try { response=pending.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS); }
        finally { if(!pending.isDone()) pending.cancel(true); }
      } else response=route.http.send(request,HttpResponse.BodyHandlers.ofInputStream());
      try (var in=response.body()) {
        require(response.sslSession().map(s->s.getLocalCertificates()).filter(c->c.length>0).isPresent(),"ROW_TLS");
        if (cert!=null) require(response.sslSession().orElseThrow().getLocalCertificates()[0]
            .equals(cert),"ROW_TLS");
        int status=response.statusCode();
        var retry=response.headers().allValues("Retry-After");
        boolean noStore=periodic && response.headers().allValues("Cache-Control").stream()
            .flatMap(v->Arrays.stream(v.split(","))).anyMatch(v->"no-store".equalsIgnoreCase(v.strip()));
        if(REFERENCE_ROUTES.contains(route.key.operation) && status!=200) {
          if(RowRetry.temporary(status) || status==202) throw new RowDelivery.Transient(RowRetry.hint(retry),status);
          if(status==401) throw new SecurityException();
          var problem=smallProblem(in);
          if(status==403 && (problem==null || !"REFERENCE_TARGET_DENIED".equals(problem.path("code").textValue())))
            throw new SecurityException();
          throw referenceFailure(status,problem);
        }
        if(delegation!=null) {
          if(status==401 || status==403) throw new SecurityException();
          if(status==202) throw new CsvComparisons.Wait("CSV_PAGE_PENDING",Duration.ofSeconds(RowRetry.hint(retry)));
          if(status==413) throw new IllegalArgumentException("UDP_LOT_TOO_LARGE");
        }
        if (VERSION.equals(route.key.operation) && status!=200) return versionReply(status,retry,in);
        if(dynamic) checkCsvResponse(key,payload,status,retry,response.headers().allValues("Content-Type"),in);
        if (status==422 && Set.of(VISIBILITY,OPEN_DATA).contains(route.key.operation))
          throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
        // Only a document that grows with the file: the same refusal of a small request is a defect of a service.
        if (status==413 && carriesRows(payload)) throw tooLarge();
        // The owner has read the candidate and rejects its content.
        if (status==422 && "CHECK".equals(route.key.operation))
          throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
        // A 403 always vetoes the proof. Only a compliant HEAD can release a reservation.
        if ("PREFLIGHT".equals(route.key.operation) && status==429) periodicError(status,retry);
        if (id==null && status!=200) periodicError(status,retry,noStore && "HEAD".equals(route.key.operation));
        checkAvailability(status,retry);
        if ("INSTALL".equals(route.key.operation) && "SCHEMA".equals(payload.at("/candidate/mapping/source/mode").textValue())
            && Set.of(410,413,422).contains(status)) throw new RowRetry.Definitive("ROW_INSTALL_REFUSED");
        if (periodic) require(noStore,"ROW_RESPONSE");
        if (status==403) throw new SecurityException();
        if (status==400 || status==409) refused(status,in,retry);
        require(status==200,"ROW_RESPONSE");
        var read=CompletableFuture.supplyAsync(()->{
          try { return in.readNBytes(responseLimit+1); } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        var bytes=read.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
        if (delegation!=null && bytes.length>responseLimit) throw new IllegalArgumentException("UDP_LOT_TOO_LARGE");
        if (id==null && bytes.length>responseLimit) periodicError(413,List.of());
        require(bytes.length<=responseLimit,"ROW_RESPONSE");
        return parse(bytes);
      }
    } catch (ConnectException | HttpTimeoutException | TimeoutException timeout) {
      throw new RowDelivery.Transient(0);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new RowDelivery.Transient(0);
    } catch (IOException | ExecutionException invalid) {
      if(REFERENCE_ROUTES.contains(route.key.operation)) {
        if(RowRetry.interruptedTransport(invalid)) throw new RowDelivery.Transient(0,503);
        throw new IllegalArgumentException("REFERENCE_EVENT_CONFLICT");
      }
      if(VERSION.equals(route.key.operation)) throw new RowDelivery.Transient(0);
      // The peer may have committed before a disconnect. Only a lookup can settle that attempt.
      if (RowRetry.interruptedTransport(invalid)) throw new RowDelivery.Transient(0);
      for (Throwable cause=invalid;cause!=null;cause=cause.getCause()) {
        if (cause instanceof javax.net.ssl.SSLHandshakeException) throw new RowDelivery.Transient(0);
        if (cause instanceof javax.net.ssl.SSLException) break;
        if (cause instanceof IOException && cause.getCause()==null && (id==null || Set.of(VISIBILITY,OPEN_DATA).contains(route.key.operation)))
          throw new RowDelivery.Transient(0);
      }
      throw new IllegalStateException("ROW_UNVERIFIED");
    }
  }

  /**
   * The status first: an outage may carry any body. Then the code of the contract, the only thing that closes a
   * comparison: any other answer is a disagreement between services, which nobody can correct in the file.
   */
  static ObjectNode versionReply(int status,List<String> retry,InputStream in) throws InterruptedException {
    checkAvailability(status,retry);
    ObjectNode told;
    try {
      var raw=CompletableFuture.supplyAsync(()->{
        try { return in.readNBytes(MAX_BYTES+1); }
        catch(IOException e) { throw new UncheckedIOException(e); }
      }).get(8,TimeUnit.SECONDS);
      told=raw.length>MAX_BYTES?JSON.createObjectNode():parse(raw);
    } catch(ExecutionException | TimeoutException | RuntimeException unreadable) { throw new RowDelivery.Transient(0,503); }
    String code=told.path("code").asText("");
    if(!CsvComparisons.REFUSALS.contains(code)) throw new RowDelivery.Transient(0,503);
    if(told.path("state").isTextual()) return told; // The final state of the comparison: 409 or 410.
    throw new DomainFailure(HttpStatus.valueOf(status),code,told.path("instruction").asText(code));
  }

  static final String INSTALL_HELD="LOT_INSTALL_HELD";
  static final Set<String> INSTALL_REASONS=Set.of("REVOKED","CONFLICT","UDP_LOT_INVALID",
      "UDP_LOT_DATA_REJECTED","UDP_PINNED_PROFILE_INVALID","UDP_LOT_CONTENT_CHANGED","UDP_LOT_VETO",
      "UDP_LOT_REVOKED","UDP_LOT_SUPERSEDED","UDP_LOT_CONSENT_EXPIRED","UDP_LOT_CONFLICT",
      "UDP_RESOLUTION_PROFILE_UNSUPPORTED","UDP_GOVERNED_IDENTITY_PROFILE_INVALID","UDP_IDENTITY_DATATYPE_COMPARATOR_INVALID",
      "UDP_SEMANTIC_REFERENCE_MISMATCH","UDP_SEMANTIC_REFERENCE_TOO_LARGE","UDP_CSV_BITEMPORAL_PROPERTIES_REQUIRED");

  private static boolean installationRead(Key key) {
    return "ONBOARDING".equals(key.producer) && "UDP".equals(key.recipient)
        && Set.of("INSTALLED","HEAD").contains(key.operation);
  }

  static RowRetry.Definitive installRefusal(Key key,List<String> types,InputStream body)
      throws InterruptedException,ExecutionException,TimeoutException {
    return installRefusal(key,types,smallProblem(body));
  }

  private static RowRetry.Definitive installRefusal(Key key,List<String> types,ObjectNode problem) {
    if(!installationRead(key) || types.size()!=1
        || !"application/problem+json".equalsIgnoreCase(types.getFirst().split(";",2)[0].strip())) return null;
    if(problem==null || !INSTALL_HELD.equals(problem.path("code").textValue())) return null;
    if(problem.size()==1) return new RowRetry.Definitive(INSTALL_HELD);
    String reason=problem.path("reason").textValue();
    return problem.size()==2 && reason!=null && INSTALL_REASONS.contains(reason)
        ?new RowRetry.Definitive(INSTALL_HELD+":"+reason):null;
  }

  static IllegalArgumentException referenceFailure(int status,ObjectNode problem) {
    String code=problem==null?"":problem.path("code").asText("");
    int expected=switch(code) {
      case "REFERENCE_TARGET_DENIED" -> 403;
      case "REFERENCE_GROUP_NOT_FOUND" -> 404;
      case "REFERENCE_CURSOR_STALE","REFERENCE_VERSION_CONFLICT","REFERENCE_EVENT_CONFLICT",
           "REFERENCE_GROUP_CHANGED","IDEMPOTENCY_CONFLICT" -> 409;
      case "REFERENCE_PREVIEW_EXPIRED","REFERENCE_LIST_EXPIRED" -> 410;
      case "REFERENCE_PREVIEW_CHANGED" -> 412;
      case "REFERENCE_CHOICE_INVALID","REFERENCE_COMPONENT_INVALID","REFERENCE_DEFINITION_INVALID",
           "REFERENCE_PRECISION_REQUIRED","REFERENCE_UNSTABLE_IDENTITY","REFERENCE_PROFILE_INVALID" -> 422;
      default -> -1;
    };
    return new IllegalArgumentException(expected==status?code:status==413?"ROW_SIZE":"REFERENCE_ARGUMENTS");
  }

  private static ObjectNode smallProblem(InputStream body) throws InterruptedException,ExecutionException,TimeoutException {
    var read=CompletableFuture.supplyAsync(()->{
      try { return body.readNBytes(4097); }
      catch(IOException e) { throw new UncheckedIOException(e); }
    });
    try {
      var raw=read.get(8,TimeUnit.SECONDS);
      if(raw.length>0 && raw.length<=4096) return parse(raw);
    } catch(RuntimeException unreadable) {
      // An incomplete answer proves no specific refusal.
    }
    return null;
  }

  static void checkCsvResponse(Key key,ObjectNode payload,int status,List<String> retry,List<String> types,InputStream body)
      throws InterruptedException {
    if(status>=400 && status<500 && !RowRetry.temporary(status)
        && Set.of("PREFLIGHT","CHECK","INSTALLED","HEAD").contains(key.operation))
      throw csvRefusal(key,status,retry,types,body);
    if(CodelistProfiles.joint(payload) || CodelistProfiles.joint(payload.get("publication"))
        || CodelistProfiles.joint(payload.at("/candidate/publication"))) {
      if(status==422 && "INSTALL".equals(key.operation)) throw csvRefusal(key,status,retry,types,body);
      if(status==410 || status==422) throw new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null);
      if(Set.of(401,403,404).contains(status) || RowRetry.temporary(status))
        throw new RowDelivery.Transient(RowRetry.hint(retry),status);
    }
  }

  static RuntimeException csvRefusal(Key key,int status,List<String> retry,List<String> types,InputStream body)
      throws InterruptedException {
    ObjectNode problem;
    try {
      problem=Set.of(400,409,422).contains(status)?smallProblem(body):null;
    } catch(ExecutionException | TimeoutException interrupted) {
      LOG.warn("CSV_REFUSAL operation={} service={} status={} code=UNREADABLE",key.operation,key.recipient,status);
      return new RowDelivery.Transient(RowRetry.hint(retry));
    }
    var held=status==409?installRefusal(key,types,problem):null;
    String code=null;
    if(problem!=null && !INSTALL_HELD.equals(problem.path("code").asText())) {
      for(String field:List.of("reason","reasonCode","code")) {
        String value=problem.path(field).asText("");
        if(RowRetry.content(value) || RowCsvExecution.LIMITS.containsKey(value)
            || RowRetry.disabled(value) || "CSV_BASE_CHANGED".equals(value)) {
          code=value;
          break;
        }
      }
    }
    LOG.warn("CSV_REFUSAL operation={} service={} status={} code={}",key.operation,key.recipient,status,
        held!=null?held.getMessage():code==null?"UNKNOWN":code);
    if(held!=null) return held;
    if(status==409 && Set.of("UDP","INGESTION_RUNTIME").contains(key.recipient)
        && "CHECK".equals(key.operation) && "CSV_BASE_CHANGED".equals(code))
      return new RowRetry.Definitive(RowCsvExecution.BASE_CHANGED);
    if(status==413 && installationRead(key))
      return new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",Duration.ofSeconds(RowRetry.hint(retry)),
          key.operation,null,null,status);
    if(code!=null && RowCsvExecution.LIMITS.containsKey(code) && "INGESTION_RUNTIME".equals(key.recipient))
      return new RowRetry.Definitive(code);
    String kind=switch(status) {
      case 401,403 -> "SOURCE_ADMISSION_DENIED";
      case 409 -> "SOURCE_REQUEST_REJECTED";
      case 413 -> "SOURCE_RESPONSE_TOO_LARGE";
      case 400,422 -> RowRetry.disabled(code)?"SOURCE_RESPONSE_INVALID":"SOURCE_REQUEST_INVALID";
      default -> "SOURCE_RESPONSE_INVALID";
    };
    return new SourceApiFetchPort.Failure(kind,Duration.ofSeconds(RowRetry.hint(retry)),code,null,null,status);
  }

  static void refused(int status,InputStream body) throws InterruptedException {
    refused(status,body,List.of());
  }

  private static void refused(int status,InputStream body,List<String> retry) throws InterruptedException {
    if(status==409) {
      ObjectNode problem;
      try {
        problem=smallProblem(body);
      } catch(ExecutionException | TimeoutException incomplete) {
        throw new RowDelivery.Transient(RowRetry.hint(retry));
      }
      if(problem==null) throw new RowDelivery.Transient(RowRetry.hint(retry));
      // UDP recorded nothing: the decision arrived too early or too late.
      if("UDP_AUTHORITY_NOT_CURRENT".equals(problem.path("code").textValue()))
        throw new RowDelivery.Transient(RowRetry.hint(retry),425);
    }
    periodicError(status,retry);
  }

  static void verifyToken(Jwt jwt,Route route,String issuer,String audience) {
    var claims=jwt.getClaims();
    require(issuer.equals(jwt.getClaimAsString("iss")) && jwt.getAudience().contains(audience)
        && jwt.getExpiresAt()!=null
        && (jwt.getNotBefore()==null || !jwt.getNotBefore().isAfter(java.time.Instant.now()))
        && "SERVICE".equals(claims.get("ouf_actor_type")) && route.key.tenant.equals(claims.get("tenant_id"))
        && (route.template?!claims.containsKey("source_id"):route.key.source.equals(claims.get("source_id"))) && route.scope.equals(claims.get("scope"))
        && route.client.equals(claims.getOrDefault("azp",claims.get("client_id")))
        && route.client.equals(claims.getOrDefault("client_id",claims.get("azp"))),"ROW_IDENTITY");
    // The decoder allows a minute more. An expired token is replaced by IAM: for every operation it is a wait.
    if(!jwt.getExpiresAt().isAfter(java.time.Instant.now())) throw new RowDelivery.Transient(0);
  }
}
