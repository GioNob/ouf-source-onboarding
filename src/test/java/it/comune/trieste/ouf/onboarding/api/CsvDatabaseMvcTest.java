package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.*;
import java.security.cert.X509Certificate;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.postgresql.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import org.springframework.dao.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

@SpringJUnitWebConfig
@TestPropertySource(properties={
    "ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true",
    "ouf.onboarding.row-control.enabled=true","ouf.authorization.analysis-mandate.enabled=true",
    "ouf.onboarding.row-model.ingestion-client=reader",
    "ouf.authorization.row-control.revocation-client=reader",
    "ouf.authorization.row-control.revocation-scope=test.revoke",
    "ouf.onboarding.row-model.workload-tenant=ente-esempio"})
class CsvDatabaseMvcTest {
  static final String ONB="/api/internal/v1/onboarding/", AUTH="/api/internal/v1/authorization/";
  static final String PUBLICATIONS="/api/onboarding/v1/runtime/publications/";
  static final String READ="ouf.onboarding.configuration.read";
  static final String PIN="ouf.onboarding.row-control.csv-gateway-cert-sha256";
  static final byte[] CSV={1,2,3}, M8={4,5,6};
  static final ObjectMapper JSON=new ObjectMapper();
  static final CanonicalHash HASH=new CanonicalHash(JSON);

  @Configuration
  @EnableWebMvc
  @ComponentScan(useDefaultFilters=false,includeFilters=@ComponentScan.Filter(
      type=FilterType.ASSIGNABLE_TYPE,classes=HandlerExceptionResolver.class))
  @Import({CsvBinding.class,ProblemHandler.class,RuntimePublicationApi.class,RowAuthorityApi.class,
      RowExchangeApi.class,RowModelApi.class,AnalysisMandateApi.class,AuthorizationAdminApi.class})
  static class Config {
    @Bean AuthorizationAdminService admin() {
      return new AuthorizationAdminService(null,new ObjectMapper().findAndRegisterModules(),null,null,null,null,null,null);
    }
    @Bean ObjectMapper json() { return JSON; }
    @Bean CanonicalHash hash() { return HASH; }
    @Bean ManagedFileStagingApi staging() { return new ManagedFileStagingApi(null,null,null,null); }
  }

  @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
    p.add(PIN,()->HASH.ofBytes(CSV).substring(7));
    p.add("ouf.authorization.analysis-mandate.gateway-cert-sha256",()->HASH.ofBytes(M8).substring(7));
    p.add("ouf.onboarding.row-control.periodic-gateway-sha256",()->HASH.ofBytes(CSV));
    p.add("ouf.authorization.row-control.revocation-gateway-sha256",()->HASH.ofBytes(CSV));
  }

  @MockitoBean JdbcClient db;
  @MockitoBean RuntimePublicationEnvelope envelopes;
  @MockitoBean CsvExecutionAccess access;
  @MockitoBean it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff handoffs;
  @MockitoBean RowExchange exchange;
  @MockitoBean RowIngestionDecision decisions;
  @MockitoBean AuthorizationPolicyRegistry policies;
  // Its background refresh would call the registry while a test is stubbing it.
  @MockitoBean it.comune.trieste.ouf.onboarding.authorization.AuthorizationRuntimeSynchronizer synchronizer;
  @MockitoBean AnalysisMandateSettings settings;
  @MockitoBean AnalysisMandateRegistry registry;
  @MockitoBean PermissionDelegationVerifier verifier;
  @MockitoBean RowModelService service;
  @MockitoBean RowCsvPractice csv;
  @MockitoBean PermissionProposalService proposals;
  MockMvc mvc;

  @Test void installationWaitsForDatabaseAndRejectsMalformedRequests() throws Exception {
    String path="/api/trusted-human/v1/authorization/permission-proposals";
    var data=JSON.readTree(java.nio.file.Files.readString(java.nio.file.Path.of("openapi/authorization-admin-v1.yaml")))
        .path("paths").path(path).path("post").path("requestBody")
        .path("content").path("application/json").path("example");
    RequestPostProcessor human=request->{
      it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,"admin","HUMAN",Set.of("authorization.policy.admin"));
      TrustedWriteProof.markStatelessBearer(request);
      return request;
    };
    var outage=new DataAccessResourceFailureException("private",new SQLException("private","40001"));
    when(proposals.prepareInstallation(any(),any(),eq("one"))).thenThrow(outage);
    when(proposals.installationStatus(any(),any())).thenThrow(outage);
    for(var request:List.of(post(path).contentType("application/json").content(data.toString()).header("Idempotency-Key","one"),
                           get(path+"/"+UUID.randomUUID())))
      mvc.perform(request.with(human)).andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After","1"))
          .andExpect(header().string("X-OUF-Permission-Wait","database")).andExpect(content().string(""));
    for(String body:List.of("{}",data.toString()+"{}",data.toString().replace("INSTALL_CSV_POLICY","UPSERT"),
        data.toString().replaceFirst("Arguments","Arguments\":{},\"Arguments")))
      mvc.perform(post(path).with(human).contentType("application/json").content(body).header("Idempotency-Key","one"))
          .andExpect(status().isBadRequest());
    mvc.perform(post(path).with(human).contentType("application/json").content(data.toString())).andExpect(status().isBadRequest());
    verify(proposals).prepareInstallation(any(),argThat(change->change.entries().size()==11),eq("one"));
    verify(proposals).installationStatus(any(),any());
    verifyNoMoreInteractions(proposals);
  }

  @BeforeEach void setup(@Autowired WebApplicationContext context) {
    mvc=MockMvcBuilders.webAppContextSetup(context).build();
    when(settings.gatewayCertSha256()).thenReturn(HASH.ofBytes(M8).substring(7));
  }

  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  @Test void csvRequiresItsOwnPinEvenWithM8Configured() {
    var runner=new ApplicationContextRunner().withUserConfiguration(CsvBinding.class)
        .withPropertyValues("ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true",
            "ouf.authorization.analysis-mandate.gateway-cert-sha256="+"a".repeat(64));
    runner.run(c->assertThat(c).hasFailed().getFailure().hasStackTraceContaining(PIN));
    runner.withPropertyValues(PIN+"=invalid").run(c->assertThat(c).hasFailed().getFailure().hasStackTraceContaining(PIN));
    runner.withPropertyValues(PIN+"="+"b".repeat(64)).run(c->assertThat(c).hasNotFailed());
  }

  static RequestPostProcessor peer(byte[] der) throws Exception {
    var cert=mock(X509Certificate.class);
    when(cert.getEncoded()).thenReturn(der);
    return request->{
      request.setSecure(true);
      request.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert});
      return request;
    };
  }

  static RequestPostProcessor service(String scope,byte[] der) throws Exception {
    var jwt=Jwt.withTokenValue("fixture").header("alg","RS256").issuer("https://issuer.invalid")
        .audience(List.of("gateway")).subject("worker").expiresAt(Instant.now().plusSeconds(120))
        .claim("acr","1").claim("tenant_id","ente-esempio").claim("ouf_actor_type","SERVICE")
        .claim("scope",scope).claim("client_id","reader").build();
    var token=new IamSecurityConfiguration().trustedJwtAuthenticationConverter("gateway","ouf_actor_type").convert(jwt);
    var tls=peer(der);
    return request->{
      SecurityContextHolder.getContext().setAuthentication(token);
      request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,token.getPrincipal());
      return tls.postProcessRequest(request);
    };
  }

  static MockHttpServletRequestBuilder owner(MockHttpServletRequestBuilder request,String scope) throws Exception {
    return request.header(CsvBinding.HEADER,"OWNER").with(service(scope,CSV));
  }

  static MockHttpServletRequestBuilder run() throws Exception {
    return owner(post(ONB+"lot-runs/resolve").contentType("application/json").content("{}"),CsvExecutionAccess.RUN);
  }

  static MockHttpServletRequestBuilder bundle() throws Exception {
    return owner(get(ONB+"mapping-bundles/resolve?bundleRef=ref"),READ);
  }

  static MockHttpServletRequestBuilder mandate(byte[] der) throws Exception {
    return post(AnalysisMandateApi.PATH+"/read").contentType("application/json")
        .content("{\"mandateRef\":\"fixture\",\"generation\":1}").with(peer(der));
  }

  static ResultMatcher database(int expected) {
    return result->{
      var response=result.getResponse();
      assertThat(response.getStatus()).isEqualTo(expected);
      assertThat(response.getHeader("Retry-After")).isEqualTo(expected==503?"1":null);
      assertThat(response.getHeader("Cache-Control")).contains("no-store");
      assertThat(response.getContentAsString()).isEmpty();
    };
  }

  @Test void opaqueTenantReachesCsvGrantUnchanged() throws Exception {
    var vector=JSON.readTree(java.nio.file.Path.of("contracts/row-qualification/csv-execution.json").toFile());
    var body=(ObjectNode)vector.required("request");
    for (String part:List.of("base","lot"))
      ((ObjectNode)body.at("/"+part+"/scope")).put("tenant","ente-esempio");
    body.put("commandHash",HASH.of(Map.of("lot",body.get("lot"))));
    when(access.grant(any(),any())).thenReturn("prisma-csv");
    when(decisions.csvGrant(any(),any(),any())).thenThrow(jdbc("57P03",null));
    mvc.perform(owner(post(ONB+"lot-grants").contentType("application/json")
        .header("Idempotency-Key",HASH.of(body)).content(JSON.writeValueAsBytes(body)),
        "ouf.onboarding.lot-grant.request")).andExpect(database(503));
    verify(decisions).csvGrant(argThat(actor->"ente-esempio".equals(actor.tenantId())),eq("prisma-csv"),eq(body));
  }

  @Test void revocationClockWaitIsRetryableAndPreservesTheEvent() throws Exception {
    var event=Map.of("tenant","ente-esempio","sourceId","fixture","principal","user","grant","read",
        "revision",1,"effectiveAt",Instant.now().plusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString(),
        "eventId",UUID.randomUUID());
    doThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_REVOCATION_NOT_DUE","Attesa",
        Map.of("retryable",true,"retryAfter",5))).doNothing().when(policies).revokeMapping(any(),any(),eq(true));
    var body=JSON.writeValueAsBytes(event);
    mvc.perform(owner(post(AUTH+"row-revocations").contentType("application/json").content(body),"test.revoke"))
        .andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After","5"))
        .andExpect(header().string("X-OUF-Reason","ROW_REVOCATION_NOT_DUE"));
    mvc.perform(owner(post(AUTH+"row-revocations").contentType("application/json").content(body),"test.revoke"))
        .andExpect(status().isNoContent());
    verify(policies,times(2)).revokeMapping(any(),argThat(e->e.eventId().equals(event.get("eventId"))),eq(true));
  }

  @Test void revocationAndCandidatePreserveDatabaseDiagnosis() throws Exception {
    var event=Map.of("tenant","ente-esempio","sourceId","fixture","principal","user","grant","read",
        "revision",1,"effectiveAt","2026-01-01T00:00:00Z","eventId",UUID.randomUUID());
    doThrow(jdbc("28P01",new SecurityException())).when(policies).revokeMapping(any(),any(),eq(true));
    mvc.perform(owner(post(AUTH+"row-revocations").contentType("application/json")
        .content(JSON.writeValueAsBytes(event)),"test.revoke")).andExpect(database(500));
    when(access.candidate(any(),any())).thenThrow(new IllegalStateException(jdbc("57P03",null)));
    mvc.perform(owner(post(ONB+"lot-candidates/resolve").contentType("application/json").content("{}"),
        CsvExecutionAccess.CANDIDATE)).andExpect(database(503));
  }

  @Test void evidenceAndOutcomeKeepLocalValidationAndConflict() throws Exception {
    doThrow(jdbc("28P01",new ArithmeticException())).when(exchange).bind(any(),any(),isNull(),any());
    mvc.perform(owner(get(ONB+"mapping-evidence/resolve?bundleRef=ref"),"ouf.onboarding.mapping-evidence.read"))
        .andExpect(database(500));
    var event=JSON.createObjectNode().put("outcomeHash","sha256:"+"a".repeat(64));
    event.putObject("lot").putObject("scope").put("tenant","ente-esempio").put("sourceId","fixture");
    when(exchange.csvExecution("ente-esempio","fixture")).thenThrow(jdbc("57P03",null)).thenReturn(true);
    var request=owner(post(ONB+"lot-outcomes").contentType("application/json")
        .header("Idempotency-Key",event.get("outcomeHash").textValue()).content(JSON.writeValueAsBytes(event)),
        "ouf.onboarding.lot-outcome.write");
    mvc.perform(request).andExpect(database(503));
    verify(exchange,never()).receive(any(),any());

    var stored=new RowExchange.Receipt(UUID.randomUUID(),"sha256:"+"b".repeat(64),false);
    when(exchange.receive(any(),eq(event))).thenThrow(new RowExchange.RejectedOutcome(stored))
        .thenThrow(new IllegalArgumentException("private"));
    var conflict=mvc.perform(request).andExpect(status().isConflict()).andReturn().getResponse();
    assertThat(conflict.getHeader("Retry-After")).isNull();
    assertThat(conflict.getHeader("Cache-Control")).contains("no-store");
    assertThat(JSON.readTree(conflict.getContentAsByteArray())).isEqualTo(JSON.createObjectNode()
        .put("code","ONB_LOT_OUTCOME_CONFLICT").put("receiptRef",stored.receiptRef().toString())
        .put("outcomeHash",stored.outcomeHash()));
    mvc.perform(request).andExpect(status().is(422))
        .andExpect(content().string("{\"code\":\"OUTCOME_SCHEMA\"}"));
  }

  @Test void dataPlaneAndM8DoNotTrustEachOthersCertificate() throws Exception {
    String decision=AUTH+"ingestion-decision?scopeHash="+"a".repeat(64);
    String scope="ouf.authorization.ingestion-decision.read";
    when(access.decision(any(),any(),any())).thenThrow(new TransactionTimedOutException("private"));
    mvc.perform(get(decision).header(CsvBinding.HEADER,"OWNER").with(service(scope,M8))).andExpect(status().isForbidden());
    verifyNoInteractions(access);
    mvc.perform(owner(get(decision),scope)).andExpect(database(503));
    String path="/api/internal/v2/onboarding/row-model/pin?profileId="+UUID.randomUUID()+"&profileVersion=1";
    when(csv.pin(any(),any(),any(),eq(1))).thenReturn(JSON.createObjectNode());
    mvc.perform(get(path).with(service(RowCsvPractice.PIN,M8))).andExpect(status().isForbidden());
    mvc.perform(get(path).with(service(RowCsvPractice.PIN,CSV))).andExpect(status().isOk());
    mvc.perform(mandate(CSV)).andExpect(status().isForbidden());
    verifyNoInteractions(registry);
    mvc.perform(mandate(M8)).andExpect(status().isOk());
    verify(registry).read(any());
  }

  static RuntimeException jdbc(String state,Throwable cause) {
    return new CannotGetJdbcConnectionException("private",new SQLException("private",state,cause));
  }

  @ParameterizedTest @CsvSource({"28P01,500","57P03,503"})
  void firstPublicationQuery(String state,int expected) throws Exception {
    when(db.sql(anyString())).thenThrow(jdbc(state,null));
    mvc.perform(owner(get(PUBLICATIONS+"resolve?bundleRef=ref"),READ)).andExpect(database(expected));
    mvc.perform(owner(get(PUBLICATIONS+"source/active"),READ)).andExpect(database(expected));
  }

  @Test void ownerHeaderAloneCannotSelectCsv() throws Exception {
    var path=PUBLICATIONS+"resolve?bundleRef=ref";
    mvc.perform(get(path).header(CsvBinding.HEADER,"OWNER").with(service(READ,M8))).andExpect(status().isForbidden());
    mvc.perform(get(path).header(CsvBinding.HEADER,"OWNER","OWNER").with(service(READ,CSV))).andExpect(status().isForbidden());
    mvc.perform(owner(get(path),"wrong.scope")).andExpect(status().isForbidden());
    verifyNoInteractions(db);
  }

  @ParameterizedTest
  @CsvSource({PUBLICATIONS+"resolve,bundleRef,"+READ, ONB+"mapping-bundles/resolve,bundleRef,"+READ,
      ONB+"mapping-evidence/resolve,bundleRef,ouf.onboarding.mapping-evidence.read",
      ONB+"managed-files/content,ref,ouf.internal.object-storage.read"})
  void exactSelectorBeforeAnyLookup(String path,String name,String scope) throws Exception {
    Assertions.assertAll(Stream.of(get(path).param(name+"[]","ref"),get(path),get(path).param(name,""),
        get(path).param(name,"ref","ref"),get(path).param(name,"ref").param(name+"[]","ref"))
        .map(request->()->mvc.perform(owner(request,scope)).andExpect(status().isForbidden())));
    verifyNoInteractions(db,access,exchange);
  }

  static Stream<RuntimeException> nestedCauses() {
    return Stream.of(new IllegalArgumentException("private"),jdbc("57P03",null),
        new IllegalStateException("private",jdbc("28P01",null)));
  }

  @ParameterizedTest @MethodSource("nestedCauses")
  void genuineDenialsAlwaysWinOverTheirCauses(RuntimeException cause) throws Exception {
    var denied=new SecurityException("private",cause);
    when(access.file(any(),any())).thenThrow(denied);
    when(access.protectedFile(any())).thenThrow(denied);
    when(registry.read(any())).thenThrow(denied);
    when(access.run(any(),any())).thenThrow(denied);
    doThrow(denied).when(exchange).bind(any(),any(),isNull(),any());
    when(db.sql(anyString())).thenThrow(denied);
    ResultMatcher forbidden=result->{
      status().isForbidden().match(result);
      header().doesNotExist("Retry-After").match(result);
      assertThat(result.getResponse().getContentAsString()).doesNotContain("private");
    };
    Assertions.assertAll(
        ()->mvc.perform(owner(get(ONB+"managed-files/content?ref=file"),"ouf.internal.object-storage.read")).andExpect(forbidden),
        ()->mvc.perform(get(ONB+"managed-files/content?ref=file")).andExpect(forbidden),
        ()->mvc.perform(mandate(M8)).andExpect(forbidden),
        ()->mvc.perform(get(PUBLICATIONS+"resolve?bundleRef=ref")).andExpect(forbidden),
        ()->mvc.perform(owner(get(PUBLICATIONS+"source/active"),READ)).andExpect(forbidden),
        ()->mvc.perform(bundle()).andExpect(forbidden),
        ()->mvc.perform(run()).andExpect(forbidden));
  }

  @ParameterizedTest @ValueSource(strings={"pin","source"})
  void bothProfileSelectorsAreRequiredExactlyOnce(String route) throws Exception {
    String path="/api/internal/v2/onboarding/row-model/"+route;
    String id=UUID.randomUUID().toString();
    for (var request:List.of(get(path).param("profileId",id),get(path).param("profileVersion","1"),
        get(path).param("profileId",id,id).param("profileVersion","1"),
        get(path).param("profileId",id).param("profileVersion","1","1"))) {
      mvc.perform(request.with(service(RowCsvPractice.PIN,CSV))).andExpect(status().isForbidden());
    }
    verifyNoInteractions(csv,verifier);
  }

  @ParameterizedTest @MethodSource("nestedCauses")
  void aDeniedSourceIsLeftOutOfThePageWithoutExposingTheCause(RuntimeException cause) throws Exception {
    var feed=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var api=new RuntimePublicationApi(feed,new RuntimePublicationEnvelope(JSON,"tenant-a",2097152));
    org.springframework.test.util.ReflectionTestUtils.setField(api,"rowExchange",exchange);
    var http=MockMvcBuilders.standaloneSetup(api).setControllerAdvice(new ProblemHandler()).build();
    var other=Map.<String,Object>of("source_id","source-2","publication_id",UUID.randomUUID(),"bundle_version",1,
        "onboarding_version_id",UUID.randomUUID(),"checksum","sha256:fixture","source_status","REGISTERED","bundle","{}");
    when(feed.sql(contains("p.source_id>:after")).param("after","").param("limit",2).query().listOfRows())
        .thenReturn(List.of(Map.of("source_id","source","mapping_ref","ref"),other));
    when(exchange.resolve(any(),eq("ref"))).thenThrow(new SecurityException("private",cause));
    http.perform(get("/api/onboarding/v1/runtime/publications").param("limit","2").with(request->{
      it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,"runtime","SERVICE",Set.of(READ));
      return request;
    })).andExpect(status().isOk()).andExpect(result->{
      var body=JSON.readTree(result.getResponse().getContentAsByteArray());
      assertThat(body.path("items")).hasSize(1);
      assertThat(body.at("/items/0/sourceId").asText()).isEqualTo("source-2");
      assertThat(body.path("nextAfter").asText()).isEqualTo("source-2");
      assertThat(body.toString()).doesNotContain("private");
    });
    // The row model switched off, as after a restart: the same source is left out, not the page.
    org.springframework.test.util.ReflectionTestUtils.setField(api,"rowExchange",null);
    http.perform(get("/api/onboarding/v1/runtime/publications").param("limit","2").with(request->{
      it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,"runtime","SERVICE",Set.of(READ));
      return request;
    })).andExpect(status().isOk())
        .andExpect(result->assertThat(JSON.readTree(result.getResponse().getContentAsByteArray()).path("items")).hasSize(1));
  }

  @Test void exchangeHandlersCannotMaskJdbcOrChangeRealDenials() throws Exception {
    doThrow(jdbc("57P03",new SecurityException()),jdbc("57P03",new IllegalArgumentException()),
        new SecurityException(),new IllegalArgumentException()).when(exchange).bind(any(),any(),isNull(),any());
    mvc.perform(bundle()).andExpect(database(500));
    mvc.perform(bundle()).andExpect(database(500));
    mvc.perform(bundle()).andExpect(status().isForbidden());
    mvc.perform(bundle()).andExpect(status().isUnprocessableEntity());
  }

  @Test void authorityLocalHandlersKeepRealConflictsAndDenials() throws Exception {
    var conflict=new DomainFailure(HttpStatus.CONFLICT,"CSV_CONFLICT","private");
    when(access.decision(any(),any(),any())).thenThrow(new CannotCreateTransactionException("private",new SecurityException()),
        jdbc("28P01",conflict),conflict,new SecurityException());
    var path=ONB+"ingestion-decision?scopeHash="+"a".repeat(64);
    var scope="ouf.onboarding.ingestion-decision.read";
    mvc.perform(owner(get(path),scope)).andExpect(database(500));
    mvc.perform(owner(get(path),scope)).andExpect(database(500));
    mvc.perform(owner(get(path),scope)).andExpect(status().isConflict());
    mvc.perform(owner(get(path),scope)).andExpect(status().isForbidden());
  }

  @Test void storageReadClassifiesOuterException() throws Exception {
    when(access.file(any(),any())).thenThrow(new IllegalArgumentException("private",jdbc("57P03",null)));
    mvc.perform(owner(get(ONB+"managed-files/content?ref=file"),"ouf.internal.object-storage.read")).andExpect(database(500));
    verify(access,never()).protectedFile(any());
  }

  @Test void confirmationDoesNotDiscloseFailuresAndNeverTakesAKey() throws Exception {
    mvc.perform(run().content(new byte[4097])).andExpect(database(403));
    mvc.perform(run().header("Idempotency-Key","invalid")).andExpect(database(403));
    verifyNoInteractions(access);
    when(access.run(any(),any())).thenThrow(new SecurityException("private"),
        new CannotCreateTransactionException("private",new SQLNonTransientConnectionException("private")),
        new CannotCreateTransactionException("private"),
        new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_PENDING","private",Map.of("retryAfter",1,"retryable",true)));
    for(int expected:List.of(403,500,500,503)) mvc.perform(run()).andExpect(database(expected));
  }

  @Test void historicalDatabaseHandlerWithoutOwnerIsUnchanged() throws Exception {
    var failure=jdbc("28P01",null);
    when(db.sql(anyString())).thenThrow(failure,new IllegalStateException("private",failure),
        new CannotCreateTransactionException("private",failure),new TransactionTimedOutException("private"));
    String path=PUBLICATIONS+"resolve?bundleRef=ref";
    for(int i=0;i<3;i++) mvc.perform(get(path)).andExpect(status().isServiceUnavailable())
        .andExpect(header().doesNotExist("Retry-After")).andExpect(jsonPath("$.title").value("ONB_PERSISTENCE_FAILURE"))
        .andExpect(result->assertThat(result.getResponse().getContentAsString()).doesNotContain("private"));
    assertThatThrownBy(()->mvc.perform(get(path))).hasRootCauseInstanceOf(TransactionTimedOutException.class);
  }

  @ParameterizedTest(name="{0}") @MethodSource("databaseFailures")
  void databaseRuleAtEveryBoundary(String name,RuntimeException failure,int expected) throws Exception {
    when(access.run(any(),any())).thenThrow(failure);
    doThrow(failure).when(exchange).bind(any(),any(),isNull(),any());
    when(registry.read(any())).thenThrow(failure);
    Assertions.assertAll(
        ()->assertThat(RowCsvPractice.retryDelay(failure)).isEqualTo(expected==503?Duration.ZERO:null),
        ()->mvc.perform(run()).andExpect(database(expected)),
        ()->mvc.perform(bundle()).andExpect(database(expected)),
        ()->mvc.perform(mandate(M8)).andExpect(status().is(expected))
            .andExpect(jsonPath("$.code").value(expected==503?"REGISTRY_UNAVAILABLE":"REGISTRY_FAILURE"))
            .andExpect(header().string("Cache-Control","no-store"))
            .andExpect(expected==503?header().string("Retry-After","5"):header().doesNotExist("Retry-After")));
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
    cases.add(Arguments.of("08006 EOF",new DataAccessResourceFailureException("private",
        new PSQLException("private",PSQLState.CONNECTION_FAILURE,new java.io.EOFException())),503));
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
}
