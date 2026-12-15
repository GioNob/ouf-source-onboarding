package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRegistry;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateSettings;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.postgresql.util.*;
import org.springframework.dao.*;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

class RowCsvBoundaryTest {
  final ObjectMapper json=new ObjectMapper();
  final RowCsvPractice csv=mock(RowCsvPractice.class);
  final RowModelService service=mock(RowModelService.class);
  final UUID profile=UUID.randomUUID();
  final String path="/api/internal/v2/onboarding/row-model/";
  final String query="profileId="+profile+"&profileVersion=1";
  final String issuer="https://issuer.invalid", pin=RowCsvPractice.PIN;
  final byte[] peer={1,2,3};
  final String key="ab".repeat(32);
  RowModelApi api;

  @BeforeEach void setup() throws Exception {
    Path fixture=Files.createTempFile(Path.of("target"),"receipt-",".fixture");
    try {
      Files.writeString(fixture,key);
      api=new RowModelApi(new PermissionDelegationVerifier(json,fixture.toString(),issuer,"gateway","mcp"),service);
    } finally { Files.deleteIfExists(fixture); }
    ReflectionTestUtils.setField(api,"csv",csv);
    ReflectionTestUtils.setField(api,"gatewayCert",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(peer)));
    ReflectionTestUtils.setField(api,"mcp","mcp");
    when(csv.pin(any(),any(),eq(profile),eq(1))).thenReturn(json.createObjectNode());
    when(csv.source(any(),any(),eq(profile),eq(1))).thenReturn(json.createObjectNode());
  }
  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  MockHttpServletRequest request(String route,String client,String scope,String claim,byte[] certificate) throws Exception {
    var jwt=Jwt.withTokenValue("fixture").header("alg","RS256").issuer(issuer).audience(List.of("gateway"))
        .subject("worker").expiresAt(Instant.now().plusSeconds(120)).claim("acr","1").claim("tenant_id","tenant")
        .claim("ouf_actor_type","SERVICE").claim("scope",scope).claim("client_id",client);
    if (claim!=null) jwt.claim("source_id",claim);
    var auth=new IamSecurityConfiguration().trustedJwtAuthenticationConverter("gateway","ouf_actor_type").convert(jwt.build());
    SecurityContextHolder.getContext().setAuthentication(auth);
    var r=new MockHttpServletRequest(route.equals("attest")?"POST":"GET",path+route);
    r.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,auth.getPrincipal());
    var cert=mock(X509Certificate.class);
    when(cert.getEncoded()).thenReturn(certificate);
    r.setSecure(true);
    r.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert});
    if (route.equals("attest")) {
      var body=json.createObjectNode().put("analysisId",UUID.randomUUID().toString()).put("practiceRef",UUID.randomUUID().toString())
          .put("generation","g").put("expectedVersion",1);
      body.putObject("manifest");
      body.putObject("model").put("contract","ouf.row-model.v2").putObject("source").put("mode","SCHEMA").put("sourceId","a");
      r.setContent(json.writeValueAsBytes(body));
    } else {
      r.setQueryString(query);
      r.addParameter("profileId",profile.toString());
      r.addParameter("profileVersion","1");
    }
    return r;
  }

  String proof(String target) throws Exception {
    var now=Instant.now().getEpochSecond();
    var receipt=new PermissionDelegationVerifier.Receipt(1,"source-api-owner","GET",target,
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest()),pin,now,now+30,
        issuer,"gateway","mcp","owner","tenant","1","",pin,null);
    var encoder=Base64.getUrlEncoder().withoutPadding();
    var body=encoder.encodeToString(json.writeValueAsBytes(receipt));
    var mac=Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key.getBytes(),"HmacSHA256"));
    return body+"."+encoder.encodeToString(mac.doFinal(("ouf-source-api-owner-v1."+body).getBytes()));
  }

  @Test void noClaimOnlyForCsv() throws Exception {
    assertThat(api.pin(request("pin","semantic",pin,null,peer)).getStatusCode().value()).isEqualTo(200);
  }

  @Test void apiStillRequiresClaimBeforeDispatch() {
    for (String claim:new String[]{null,"b"})
      assertThatThrownBy(()->api.attest(request("attest","semantic",RowModelService.ATTEST,claim,peer)))
          .isInstanceOf(SecurityException.class);
    verifyNoInteractions(service);
  }

  @Test void rejectsWrongPeerExtraScopeAndSourceClaim() {
    assertThatThrownBy(()->api.pin(request("pin","semantic",pin,null,new byte[]{9}))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->api.pin(request("pin","semantic",pin+" extra",null,peer))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->api.pin(request("pin","semantic",pin,"a",peer))).isInstanceOf(SecurityException.class);
    verifyNoInteractions(csv);
  }

  @Test void foreignOrDuplicateOutcomeKeyCannotReachStorage() throws Exception {
    var exchange=mock(RowExchange.class);
    var endpoint=new RowExchangeApi(exchange);
    var binding=new CsvBinding();
    ReflectionTestUtils.setField(binding,"tenant","tenant");
    ReflectionTestUtils.setField(binding,"peer","sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(peer)));
    ReflectionTestUtils.setField(endpoint,"binding",binding);
    when(exchange.csvExecution("tenant","fixture")).thenReturn(true);
    String hash="sha256:"+"a".repeat(64);
    var event=json.createObjectNode().put("outcomeHash",hash);
    event.putObject("lot").putObject("scope").put("tenant","tenant").put("sourceId","fixture");
    for(String key:List.of("","sha256:"+"b".repeat(64),hash)) {
      var req=request("attest","reader","ouf.onboarding.lot-outcome.write",null,peer);
      req.addHeader(CsvBinding.HEADER,"OWNER");
      req.setQueryString(null);
      req.setContent(json.writeValueAsBytes(event));
      if(!key.isEmpty()) req.addHeader("Idempotency-Key",key);
      if(key.equals(hash)) req.addHeader("Idempotency-Key",key);
      assertThatThrownBy(()->endpoint.receive(req)).isInstanceOf(IllegalArgumentException.class);
    }
    verify(exchange,never()).receive(any(),any());
    var valid=request("attest","reader","ouf.onboarding.lot-outcome.write",null,peer);
    valid.addHeader(CsvBinding.HEADER,"OWNER");
    valid.setContent(json.writeValueAsBytes(event));
    valid.addHeader("Idempotency-Key",hash);
    endpoint.receive(valid);
    verify(exchange).receive(any(),eq(event));
  }

  @Test void rejectedVocabularyIsExplainedToTheHuman() {
    var body=api.invalid(new IllegalArgumentException("Il vocabolario non è ancora verificato. Mantieni il valore originale della colonna.")).getBody();
    org.assertj.core.api.Assertions.assertThat(String.valueOf(body)).contains("vocabolario");
  }

  @Test void ownerReceiptBindsMethodPathAndBothSelectors() throws Exception {
    for (String route:List.of("pin","source")) {
      var r=request(route,"mcp",pin,null,peer);
      r.addHeader(SourceApiMcpApi.HEADER,proof(path+route+"?"+query));
      assertThat((route.equals("pin")?api.pin(r):api.source(r)).getStatusCode().value()).isEqualTo(200);
    }
    for (String target:List.of("pin?"+query,"source?"+query+"0","source?"+query.replace(profile.toString(),UUID.randomUUID().toString()))) {
      var r=request("source","mcp",pin,null,peer);
      r.addHeader(SourceApiMcpApi.HEADER,proof(path+target));
      assertThatThrownBy(()->api.source(r)).isInstanceOf(SecurityException.class);
    }
    assertThatThrownBy(()->api.source(request("source","mcp",pin,null,peer))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->api.source(request("source","semantic",pin,null,peer))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->api.pin(request("pin","mcp",pin,null,peer))).isInstanceOf(SecurityException.class);
  }

  CsvBinding gateway() throws Exception {
    var binding=new CsvBinding();
    ReflectionTestUtils.setField(binding,"tenant","tenant");
    ReflectionTestUtils.setField(binding,"peer","sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(peer)));
    return binding;
  }

  @Test void ownerRequiresSingleHeaderAndCannotChangeTheBranch() throws Exception {
    var binding=gateway();
    var scope=CsvExecutionAccess.RUN;
    for(String claim:new String[]{null,"","  ","source"}) {
      var req=request("run","udp",scope,claim,peer);
      if("source".equals(claim)) assertThat(binding.source(req,scope)).isEqualTo(claim);
      else assertThatThrownBy(()->binding.source(req,scope)).isInstanceOf(SecurityException.class);
      req.addHeader(CsvBinding.HEADER,"OWNER");
      if(claim==null) assertThat(binding.source(req,scope)).isNull();
      else assertThatThrownBy(()->binding.source(req,scope)).isInstanceOf(SecurityException.class);
      req.addHeader("x-ouf-source-binding","OWNER");
      assertThatThrownBy(()->binding.source(req,scope)).isInstanceOf(SecurityException.class);
    }
    var wrong=request("run","udp",scope,null,new byte[]{9});
    wrong.addHeader(CsvBinding.HEADER,"OWNER");
    assertThatThrownBy(()->binding.source(wrong,scope)).isInstanceOf(SecurityException.class);
  }

  @Test void confirmationDoesNotDiscloseFailuresAndNeverTakesAKey() throws Exception {
    var owner=mock(CsvExecutionAccess.class);
    var endpoint=new RowAuthorityApi(null,null);
    ReflectionTestUtils.setField(endpoint,"access",owner);
    ReflectionTestUtils.setField(endpoint,"binding",gateway());
    var req=request("run","udp",CsvExecutionAccess.RUN,null,peer);
    req.setMethod("POST");
    req.setQueryString(null);
    req.removeAllParameters();
    req.setContentType("application/json");
    req.addHeader(CsvBinding.HEADER,"OWNER");
    req.setContent(new byte[4097]);
    assertThat(endpoint.run(req).getStatusCode().value()).isEqualTo(403);
    req.addHeader("Idempotency-Key","invalid");
    req.setContent(new byte[]{123,125});
    assertThat(endpoint.run(req).getStatusCode().value()).isEqualTo(403);
    verifyNoInteractions(owner);
    req.removeHeader("Idempotency-Key");
    when(owner.run(any(),any())).thenThrow(new SecurityException("private"))
        .thenThrow(new TransactionTimedOutException("private"))
        .thenThrow(new org.springframework.transaction.CannotCreateTransactionException("private",
            new java.sql.SQLTransientConnectionException("private")))
        .thenThrow(new org.springframework.transaction.CannotCreateTransactionException("private",
            new java.sql.SQLNonTransientConnectionException("private")))
        .thenThrow(new org.springframework.transaction.CannotCreateTransactionException("private"))
        .thenThrow(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
            org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"CSV_PENDING","private",
            Map.of("retryAfter",5,"retryable",true)));
    for(int expected:List.of(403,503,503,500,500,503)) {
      req.setContent(new byte[]{123,125});
      var result=endpoint.run(req);
      assertThat(result.getStatusCode().value()).isEqualTo(expected);
      assertThat(result.getBody()).isNull();
      assertThat(result.getHeaders().getCacheControl()).contains("no-store");
      if(expected==503) assertThat(result.getHeaders().getFirst("Retry-After")).isEqualTo("5");
    }
  }

  @Test void authenticatedOwnerUsesTheSameDatabaseRuleForEveryRoute() throws Exception {
    var req=request("run","udp",CsvExecutionAccess.RUN,null,peer);
    req.addHeader(CsvBinding.HEADER,"OWNER");
    gateway().csv(req,CsvExecutionAccess.RUN);
    var handler=new ProblemHandler();
    var timeout=new org.springframework.transaction.CannotCreateTransactionException("private",
        new org.springframework.jdbc.CannotGetJdbcConnectionException("private",new java.sql.SQLTimeoutException()));
    var response=handler.database(timeout,req);
    assertThat(response.getStatusCode().value()).isEqualTo(503);
    assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("5");
    assertThat(response.getBody()).isNull();
    assertThat(handler.database(new org.springframework.dao.DataIntegrityViolationException("private"),req)
        .getStatusCode().value()).isEqualTo(500);
  }

  // Hikari copies SQLSTATE and links the same driver exception on both edges.
  static RuntimeException pool(SQLException driver) {
    var timeout=new SQLTransientConnectionException("private",driver.getSQLState(),driver);
    timeout.setNextException(driver);
    return new CannotCreateTransactionException("private",timeout);
  }

  static PSQLException cancellation(String primary) {
    return new PSQLException(new ServerErrorMessage(
        "SERROR\0C57014\0M"+primary+"\0Dprivate statement timeout\0\0"));
  }

  static Stream<Arguments> databaseFailures() {
    var cases=Stream.<Arguments>builder();
    var timeout=new TransactionTimedOutException("private");
    cases.add(Arguments.of("transaction",timeout,503));
    cases.add(Arguments.of("nested transaction",new CannotCreateTransactionException("private",timeout),503));
    cases.add(Arguments.of("generic wrapper",new RuntimeException("private",timeout),503));
    cases.add(Arguments.of("unproven resource failure",new TransientDataAccessResourceException("private"),500));
    cases.add(Arguments.of("transaction with SQL cause",new TransactionTimedOutException("private",new SQLException()),503));
    cases.add(Arguments.of("pool exhausted",new CannotCreateTransactionException("private",
        new SQLTransientConnectionException("private")),503));
    for(var state:List.of("57P01","57P02","57P03","40001","40P01","55P03","53000","53100","53200","53300","53400","HYT00","HYT01")) {
      var batch=new BatchUpdateException();
      batch.setNextException(new SQLException("private",state));
      cases.add(Arguments.of(state,new DataAccessResourceFailureException("private",batch),503));
    }
    for(var cause:List.of(new SocketTimeoutException(),new ConnectException(),new SocketException("Connection reset")))
      cases.add(Arguments.of(cause.getClass().getSimpleName(),pool(new PSQLException("private",
          PSQLState.CONNECTION_FAILURE,cause)),503));
    var connect=GT.tr("Connection attempt timed out.");
    for(var template:List.of("Connection attempt timed out.","This connection has been closed.",
        "Connection has been closed.","PGStream is closed")) {
      var state=template.equals("Connection attempt timed out.")?PSQLState.CONNECTION_UNABLE_TO_CONNECT:
          PSQLState.CONNECTION_DOES_NOT_EXIST;
      for(var message:List.of(template,GT.tr(template))) {
        cases.add(Arguments.of(message,pool(new PSQLException(message,state)),503));
        cases.add(Arguments.of("extra "+message,pool(new PSQLException(message+" private",state)),500));
      }
    }
    cases.add(Arguments.of("wrong driver",pool(new SQLException(connect,"08001")),500));
    cases.add(Arguments.of("wrong state",pool(new PSQLException(connect,PSQLState.CONNECTION_FAILURE)),500));
    cases.add(Arguments.of("server text",pool(new PSQLException(new ServerErrorMessage("SFATAL\0C08001\0M"+connect+"\0\0"))),500));
    var statement=cancellation("canceling statement due to statement timeout");
    cases.add(Arguments.of("statement timeout",new QueryTimeoutException("private",statement),503));
    cases.add(Arguments.of("copied timeout",pool(statement),503));
    for(var reason:List.of("canceling statement due to user request","private"))
      cases.add(Arguments.of(reason,new QueryTimeoutException("private",cancellation(reason)),500));
    for(var state:List.of("08000","08001","08003","08004","08006","08007","08S01","08P01","ZZ999","25006","40003"))
      cases.add(Arguments.of(state,pool(new SQLException("private",state)),500));
    for(var state:List.of("22001","23505","28P01","28000","3D000","3F000","42501","42P01","0A000","XX001","F0000")) {
      var batch=new SQLException("private","53300");
      batch.setNextException(new SQLException("private",state));
      cases.add(Arguments.of(state,pool(batch),500));
    }
    for(var driver:List.of(
        new PSQLException(GT.tr("The hostname {0} could not be verified by hostnameverifier {1}.",
            "private","PgjdbcHostnameVerifier"),PSQLState.CONNECTION_FAILURE),
        new PSQLException(GT.tr("Invalid sslmode value: {0}","private"),PSQLState.CONNECTION_UNABLE_TO_CONNECT),
        new PSQLException(GT.tr("The server requested SCRAM-based authentication, but no password was provided."),
            PSQLState.CONNECTION_REJECTED),
        new PSQLException(GT.tr("The server requested SCRAM-based authentication, but the password is an empty string."),
            PSQLState.CONNECTION_REJECTED))) {
      cases.add(Arguments.of(driver.getMessage(),new CannotCreateTransactionException("private",driver),500));
      cases.add(Arguments.of("pool "+driver.getMessage(),pool(driver),500));
      cases.add(Arguments.of("deadline "+driver.getMessage(),new TransactionTimedOutException("private",pool(driver)),500));
    }
    cases.add(Arguments.of("TLS",pool(new PSQLException("private",PSQLState.CONNECTION_FAILURE,
        new javax.net.ssl.SSLHandshakeException("private"))),500));
    cases.add(Arguments.of("integrity",new DataIntegrityViolationException("private",timeout),500));
    var cycle=new SQLException("private","53300");
    cycle.setNextException(new SQLException(cycle));
    cases.add(Arguments.of("cycle",pool(cycle),500));
    var deep=new SQLException("private","53300");
    for(int i=0;i<20;i++) deep.setNextException(new SQLException());
    cases.add(Arguments.of("depth",pool(deep),500));
    return cases.build();
  }

  @ParameterizedTest(name="{0}")
  @MethodSource("databaseFailures")
  void databaseRuleAtEveryBoundary(String name,RuntimeException failure,int expected) throws Exception {
    var owner=mock(CsvExecutionAccess.class);
    var endpoint=new RowAuthorityApi(null,null);
    ReflectionTestUtils.setField(endpoint,"access",owner);
    ReflectionTestUtils.setField(endpoint,"binding",gateway());
    var req=request("attest","udp",CsvExecutionAccess.RUN,null,peer);
    req.addHeader(CsvBinding.HEADER,"OWNER");
    req.setContentType("application/json");
    req.setContent("{}".getBytes());
    when(owner.run(any(),any())).thenThrow(failure);
    var confirmation=endpoint.run(req);
    var other=new ProblemHandler().database(failure,req);

    var settings=mock(AnalysisMandateSettings.class);
    var registry=mock(AnalysisMandateRegistry.class);
    var hashes=new CanonicalHash(json);
    when(settings.gatewayCertSha256()).thenReturn(hashes.ofBytes(peer).substring(7));
    when(registry.read(any())).thenThrow(failure);
    req.setContent("{\"mandateRef\":\"fixture\",\"generation\":1}".getBytes());
    var mandate=new AnalysisMandateApi(settings,registry,json,hashes).execute("read",req);
    Assertions.assertAll(
        ()->assertThat(RowCsvPractice.retryDelay(failure)).isEqualTo(expected==503?Duration.ZERO:null),
        ()->assertDatabaseResponse(confirmation,expected,null),
        ()->assertDatabaseResponse(other,expected,null),
        ()->assertDatabaseResponse(mandate,expected,Map.of("code",expected==503?"REGISTRY_UNAVAILABLE":"REGISTRY_FAILURE")));
  }

  static void assertDatabaseResponse(ResponseEntity<?> response,int expected,Object body) {
    assertThat(response.getStatusCode().value()).isEqualTo(expected);
    assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo(expected==503?"5":null);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(response.getHeaders().toString()).doesNotContain("private");
    assertThat((Object)response.getBody()).isEqualTo(body);
  }

  @Test void historicalDatabaseHandlerWithoutOwnerIsUnchanged() {
    var req=new MockHttpServletRequest();
    req.addHeader(CsvBinding.HEADER,"OWNER");
    var handler=new ProblemHandler();
    var timeout=new TransactionTimedOutException("private");
    assertThatThrownBy(()->handler.database(timeout,req)).isSameAs(timeout);
    var response=handler.database(new DataIntegrityViolationException("private"),req);
    assertThat(response.getStatusCode().value()).isEqualTo(503);
    assertThat(response.getHeaders().getFirst("Retry-After")).isNull();
    assertThat(response.getBody().toString()).contains("ONB_PERSISTENCE_FAILURE").doesNotContain("private");
  }

  @Test void nestedDatabaseSecurityFailureCannotBecomeAnOwnerDenial() throws Exception {
    var owner=mock(CsvExecutionAccess.class);
    var endpoint=new RowAuthorityApi(null,null);
    ReflectionTestUtils.setField(endpoint,"access",owner);
    ReflectionTestUtils.setField(endpoint,"binding",gateway());
    var req=request("decision","udp","ouf.onboarding.ingestion-decision.read",null,peer);
    req.setRequestURI("/api/internal/v1/onboarding/ingestion-decision");
    req.removeAllParameters();
    req.setQueryString("scopeHash="+"a".repeat(64));
    req.setContent(new byte[0]);
    req.addHeader(CsvBinding.HEADER,"OWNER");
    when(owner.decision(any(),any(),any())).thenThrow(new CannotCreateTransactionException("private",
        new SecurityException("private")));
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(endpoint)
        .setControllerAdvice(new ProblemHandler()).build();
    var response=mvc.perform(context->req).andReturn().getResponse();
    verify(owner).decision(any(),any(),any());
    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(response.getHeader("Retry-After")).isNull();
    assertThat(response.getContentAsString()).isEmpty();
  }

  @Test void fileRejectsForeignProofBeforeStorageAndChecksAgainBeforeReturningBytes() throws Exception {
    var store=mock(ManagedFileStagingStore.class);
    var access=mock(CsvExecutionAccess.class);
    var endpoint=new ManagedFileStagingApi(store,null,null,null);
    ReflectionTestUtils.setField(endpoint,"access",access);
    ReflectionTestUtils.setField(endpoint,"binding",gateway());
    var req=request("content","ingestion","ouf.internal.object-storage.read",null,peer);
    req.addHeader(CsvBinding.HEADER,"OWNER");
    req.removeAllParameters();
    req.addParameter("ref","B");
    req.setQueryString("ref=B");
    when(access.file(any(),eq("B"))).thenThrow(new SecurityException());
    assertThat(endpoint.read("B",req).getStatusCode().value()).isEqualTo(403);
    verifyNoInteractions(store);
    req.setParameter("ref","A");
    req.setQueryString("ref=A");
    byte[] bytes={1,2};
    when(store.get("A")).thenReturn(bytes);
    var digest="sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    when(access.file(any(),eq("A"))).thenReturn(digest,digest,digest).thenThrow(new SecurityException());
    assertThat(endpoint.read("A",req).getBody()).isEqualTo(bytes);
    assertThat(endpoint.read("A",req).getStatusCode().value()).isEqualTo(403);
    verify(store,times(2)).get("A");
  }
}
