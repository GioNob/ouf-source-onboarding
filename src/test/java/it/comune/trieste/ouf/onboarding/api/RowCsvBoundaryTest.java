package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

class RowCsvBoundaryTest {
  @org.junit.jupiter.api.Test void typedErrorsRemainSpecificAndPermanent() {
    for (String code:java.util.List.of("CSV_TYPED_NOT_NEGOTIATED","CSV_READER_PROOF_INVALID",
        "CSV_READER_PROOF_MISMATCH","CSV_READER_LIMIT","CSV_READER_BINDING_MISMATCH",
        "CSV_READER_LEADING_ZERO","CSV_IDENTITY_READER_FORBIDDEN")) {
      var response=api.invalid(new IllegalArgumentException(code));
      assertThat(response.getStatusCode().value()).isEqualTo(422);
      assertThat(response.getBody().toString()).contains(code,"AGENT").doesNotContain("retryable=true");
    }
  }
  final ObjectMapper json=new ObjectMapper();
  final RowCsvPractice csv=mock(RowCsvPractice.class);
  final RowModelService service=mock(RowModelService.class);
  final UUID profile=UUID.randomUUID();
  final String path="/api/internal/v2/onboarding/row-model/";
  final String query="profileId="+profile+"&profileVersion=1";
  final String issuer="https://issuer.invalid", pin=RowCsvPractice.PIN;
  final String preview="ouf.managed-source.preview";
  PermissionDelegationVerifier verifier;
  final byte[] peer={1,2,3};
  final String key="ab".repeat(32);
  RowModelApi api;

  @BeforeEach void setup(@org.junit.jupiter.api.io.TempDir Path directory) throws Exception {
    var fixture=Files.writeString(directory.resolve("fixture"),key);
    verifier=new PermissionDelegationVerifier(json,fixture.toString(),issuer,"gateway","mcp");
    api=new RowModelApi(verifier,service);
    ReflectionTestUtils.setField(api,"csv",csv);
    ReflectionTestUtils.setField(api,"gatewayCert",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(peer)));
    ReflectionTestUtils.setField(api,"mcp","mcp");
    when(csv.pin(any(),any(),eq(profile),eq(1))).thenReturn(json.createObjectNode());
    when(csv.source(any(),any(),eq(profile),eq(1))).thenReturn(json.createObjectNode());
  }
  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  @Test void authenticatedProbeKeepsRefusalAndUnavailableSeparate() throws Exception {
    var source=mock(CodelistSource.class);
    ReflectionTestUtils.setField(api,"preliminary",source);
    var terminal=json.createObjectNode().put("contract","ouf.codelist.probe-mandate-terminal.v1").put("status","REVOKED");
    when(source.answer(any(),any(),eq(true))).thenReturn(terminal).thenThrow(new SecurityException())
        .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"));
    for (int status:List.of(200,403,503)) {
      var req=request("codelist/probe","reader",CodelistSource.PROBE,"src1",peer);
      req.setMethod("POST");
      req.removeAllParameters();
      req.setQueryString(null);
      req.setContent(json.writeValueAsBytes(Map.of("request",Map.of("sourceId","src1"))));
      var response=api.probe(req);
      assertThat(response.getStatusCode().value()).isEqualTo(status);
      assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
      if (status==200) assertThat(json.readTree((byte[])response.getBody())).isEqualTo(terminal);
      else assertThat(response.getBody()).isNull();
    }
  }

  @Test void typedPinBindsEverySelectorToTheDelegation() throws Exception {
    var practice=UUID.randomUUID();
    var analysis=UUID.randomUUID();
    String extra="&practiceRef="+practice+"&batchId="+"a".repeat(64)+"&analysisId="+analysis+"&expectedRevision=17";
    var req=request("pin","mcp",pin,null,peer);
    req.setQueryString(query+extra);
    for (String item:extra.substring(1).split("&")) {
      var pair=item.split("=");
      req.addParameter(pair[0],pair[1]);
    }
    req.addHeader(SourceApiMcpApi.HEADER,proof(path+"pin?"+query+extra));
    assertThatThrownBy(()->api.pin(req)).isInstanceOf(SecurityException.class);
    ReflectionTestUtils.setField(api,"readerProofs",true);
    var expected=json.createObjectNode().put("practiceRef",practice.toString()).put("batchId","a".repeat(64))
        .put("analysisId",analysis.toString()).put("expectedRevision",17);
    when(csv.pin(any(),any(),eq(profile),eq(1),eq(expected))).thenReturn(json.createObjectNode());
    assertThat(api.pin(req).getStatusCode().value()).isEqualTo(200);
    verify(csv).pin(any(),any(),eq(profile),eq(1),eq(expected));
    req.setParameter("expectedRevision","18");
    req.setQueryString(query+extra.substring(0,extra.length()-2)+"18");
    assertThatThrownBy(()->api.pin(req)).isInstanceOf(SecurityException.class);
  }

  @Test void readinessRequiresAuthenticatedBodylessHeadAndExactCause() throws Exception {
    var probes=new RowCsvReadinessApi(api,csv);
    String scope="sha256:"+"a".repeat(64);
    for (var entry:Map.of("pin","PIN","csv-evidence","EVIDENCE","attest","ATTEST").entrySet()) {
      String capability=switch(entry.getKey()) {
        case "pin" -> pin;
        case "attest" -> RowModelService.ATTEST;
        default -> RowCsvPractice.EVIDENCE;
      };
      var req=request(entry.getKey(),"semantic",capability,null,peer);
      req.setMethod("HEAD");
      req.setContent(new byte[0]);
      req.setQueryString(null);
      req.removeAllParameters();
      req.addHeader("OUF-Ready-Scope",scope);
      req.addHeader("OUF-Ready-Cause",entry.getValue());
      when(csv.readerEpoch(any(),eq(scope),eq(capability))).thenAnswer(call->{
        call.<java.util.function.Supplier<PrincipalContext>>getArgument(0).get();
        return 71L;
      });
      var reply=probes.probe(req);
      assertThat(reply.getStatusCode().value()).isEqualTo(204);
      assertThat(reply.getBody()).isNull();
      assertThat(reply.getHeaders().getFirst("OUF-Ready-Epoch")).isEqualTo("71");
      assertThat(reply.getHeaders().getFirst("OUF-Ready-Profile")).isEqualTo("ouf.csv-reader-proofs.v1");
      assertThat(reply.getHeaders().getFirst("OUF-Ready-Scope")).isEqualTo(scope);
      assertThat(reply.getHeaders().getFirst("OUF-Ready-Cause")).isEqualTo(entry.getValue());
      req.setSecure(false);
      assertThat(probes.probe(req).getStatusCode().value()).isEqualTo(403);
      req.setSecure(true);
      doThrow(new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",java.time.Duration.ofHours(2)))
          .when(csv).readerEpoch(any(),eq(scope),eq(capability));
      var limited=probes.probe(req);
      assertThat(limited.getStatusCode().value()).isEqualTo(429);
      assertThat(limited.getHeaders().getFirst("Retry-After")).isEqualTo("7200");
      req.addHeader("OUF-Ready-Cause","OTHER");
      assertThat(probes.probe(req).getStatusCode().value()).isEqualTo(400);
    }
  }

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
    return proof(target,"GET",pin,preview);
  }

  String proof(String target,String method,String capability,String scope) throws Exception {
    return proof(target,method,capability,scope,"source-api-owner","ouf-source-api-owner-v1.");
  }

  String proof(String target,String method,String capability,String scope,String purpose,String domain) throws Exception {
    var now=Instant.now().getEpochSecond();
    var receipt=new PermissionDelegationVerifier.Receipt(1,purpose,method,target,
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest()),capability,now,now+30,
        issuer,"gateway","mcp","owner","tenant","1","",scope,null);
    return signed(receipt,domain);
  }

  private String signed(PermissionDelegationVerifier.Receipt receipt,String domain) throws Exception {
    var encoder=Base64.getUrlEncoder().withoutPadding();
    var body=encoder.encodeToString(json.writeValueAsBytes(receipt));
    var mac=Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key.getBytes(),"HmacSHA256"));
    return body+"."+encoder.encodeToString(mac.doFinal((domain+body).getBytes()));
  }

  private MockHttpServletRequest metadataRequest(byte[] raw,String tenant,long expiry,byte[] certificate) throws Exception {
    var req=request("meaning-metadata/verify","gateway",MeaningMetadata.VERIFY,null,certificate);
    req.setMethod("POST");
    req.setQueryString(null);
    req.removeAllParameters();
    req.setContent(raw);
    var receipt=new PermissionDelegationVerifier.Receipt(1,"source-api-owner","POST",req.getRequestURI(),
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)),MeaningMetadata.VERIFY,expiry-30,expiry,
        issuer,"gateway","mcp","owner",tenant,"1","",ManagedOnboardingReviewService.READ+" "+preview,null);
    req.addHeader(SourceApiMcpApi.HEADER,signed(receipt,"ouf-source-api-owner-v1."));
    return req;
  }

  @Test void metadataIsReauthorizedOnEachReadAndItsServiceScopeIsSeparate() throws Exception {
    var document=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(
        getClass().getResourceAsStream("/d245/d-meaning-metadata.json"));
    var query=document.deepCopy().retain("practiceRef","revision","ordinal","evidenceHash");
    var raw=json.writeValueAsBytes(query);
    long now=Instant.now().getEpochSecond();
    assertThat(api.verifyMeaning(metadataRequest(raw,"tenant",now+30,peer)).getStatusCode().value()).isEqualTo(404);
    var metadata=mock(MeaningMetadata.class);
    ReflectionTestUtils.setField(api,"metadata",metadata);
    assertThat(api.verifyMeaning(metadataRequest(raw,"tenant",now,peer)).getStatusCode().value()).isEqualTo(403);
    assertThat(api.verifyMeaning(metadataRequest(raw,"other",now+30,peer)).getStatusCode().value()).isEqualTo(403);
    assertThat(api.verifyMeaning(metadataRequest(raw,"tenant",now+30,new byte[]{4})).getStatusCode().value()).isEqualTo(403);
    var altered=metadataRequest(raw,"tenant",now+30,peer);
    altered.setContent(json.writeValueAsBytes(query.deepCopy().put("ordinal",2)));
    assertThat(api.verifyMeaning(altered).getStatusCode().value()).isEqualTo(403);
    verifyNoInteractions(metadata);
    when(metadata.read(any(),eq(query),eq(true))).thenReturn(document).thenThrow(new SecurityException());
    var response=api.verifyMeaning(metadataRequest(raw,"tenant",now+30,peer));
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(json.readTree((byte[])response.getBody())).isEqualTo(document);
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    var denied=api.verifyMeaning(metadataRequest(raw,"tenant",now+30,peer));
    assertThat(denied.getStatusCode().value()).isEqualTo(403);
    assertThat(json.readTree((byte[])denied.getBody()).path("code").asText()).isEqualTo("MEANING_ORIGIN_DENIED");
  }

  @Test void discoveryV2UsesExistingDelegatedAndIndependentChannels() throws Exception {
    var fixture=json.readTree(getClass().getResourceAsStream("/discovery/external-v2.json"));
    var metadata=mock(MeaningMetadata.class);
    ReflectionTestUtils.setField(api,"metadata",metadata);
    var allowed=(com.fasterxml.jackson.databind.node.ObjectNode)fixture.get("metadata");
    when(metadata.read(any(),eq(fixture.get("verify")),eq(true))).thenReturn(allowed);
    var raw=json.writeValueAsBytes(fixture.get("verify"));
    var response=api.verifyMeaning(metadataRequest(raw,"tenant",Instant.now().getEpochSecond()+30,peer));
    assertThat(json.readTree((byte[])response.getBody())).isEqualTo(allowed);
    var read=ManagedOnboardingReviewService.READ;
    var envelope=json.createObjectNode().put("CapabilityID",read).put("GatewayBindingRef","capability://"+read);
    envelope.set("Arguments",fixture.get("read"));
    var bytes=json.writeValueAsBytes(envelope);
    var req=new MockHttpServletRequest("POST",RowModelApi.PATH+"/read");
    req.setContent(bytes);
    long now=Instant.now().getEpochSecond();
    var receipt=new PermissionDelegationVerifier.Receipt(1,"source-api-owner","POST",req.getRequestURI(),
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),read,now,now+30,
        issuer,"gateway","mcp","owner","tenant","1","",read+" "+preview,null);
    req.addHeader(SourceApiMcpApi.HEADER,signed(receipt,"ouf-source-api-owner-v1."));
    when(metadata.read(any(),eq(fixture.get("read")),eq(false))).thenReturn(allowed);
    var result=api.read(req);
    assertThat(json.readTree((byte[])result.getBody())).isEqualTo(allowed);
    assertThat(result.getHeaders().getCacheControl()).isEqualTo("no-store");
    var ths=new CsvDiscoveryMeaningThsApi(metadata);
    var noSession=ths.confirm(fixture.at("/confirm/challengeId").asText(),
        json.writeValueAsBytes(fixture.get("confirm")),new MockHttpServletRequest());
    assertThat(noSession.getStatusCode().value()).isEqualTo(403);
    verify(metadata,never()).confirm(any(),any(),any());
  }

  @Test void authorityRouteIsAbsentUntilV2IsEnabled() {
    var runner=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withBean(RowModelApi.class,()->api)
        .withUserConfiguration(RowModelApi.AuthorityChannel.class)
        .withPropertyValues("ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true",
            "ouf.onboarding.row-model.meaning-metadata-enabled=true");
    runner.run(context->assertThat(context).doesNotHaveBean(RowModelApi.AuthorityChannel.class));
    runner.withPropertyValues("ouf.onboarding.row-model.discovery-v2-enabled=true")
        .run(context->assertThat(context).hasSingleBean(RowModelApi.AuthorityChannel.class));
  }

  @Test void currentUsesGatewayServiceAndBindsPathScopeBodyAndTenant() throws Exception {
    var metadata=mock(MeaningMetadata.class);
    ReflectionTestUtils.setField(api,"metadata",metadata);
    var body=json.createObjectNode().put("contract","MeaningAuthorityV1").put("tenantId","tenant")
        .put("operationId",UUID.randomUUID().toString()).put("classificationGeneration",3)
        .put("evidenceHash","sha256:"+"a".repeat(64));
    var reply=body.deepCopy().put("state","CURRENT").<com.fasterxml.jackson.databind.node.ObjectNode>without("tenantId");
    when(metadata.current(any(),eq(body))).thenReturn(reply)
        .thenThrow(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
            org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT","hidden",
            Map.of("retryAfter",75,"retryable",true)));
    var raw=json.writeValueAsBytes(body);
    assertThat(api.currentMeaning(currentRequest(raw,peer,MeaningMetadata.VERIFY)).getStatusCode().value()).isEqualTo(404);
    when(metadata.discoveryEnabled()).thenReturn(true);
    assertThat(api.currentMeaning(currentRequest(raw,new byte[]{9},MeaningMetadata.VERIFY)).getStatusCode().value()).isEqualTo(403);
    assertThat(api.currentMeaning(currentRequest(raw,peer,pin)).getStatusCode().value()).isEqualTo(403);
    var altered=currentRequest(raw,peer,MeaningMetadata.VERIFY);
    altered.setQueryString("ordinal=0");
    assertThat(api.currentMeaning(altered).getStatusCode().value()).isEqualTo(403);
    var invalid=("{\"tenantId\":\"tenant\","+body.toString().substring(1)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(api.currentMeaning(currentRequest(invalid,peer,MeaningMetadata.VERIFY)).getStatusCode().value()).isEqualTo(400);
    verify(metadata,never()).current(any(),any());
    var response=api.currentMeaning(currentRequest(raw,peer,MeaningMetadata.VERIFY));
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(((byte[])response.getBody()).length).isLessThanOrEqualTo(1024);
    assertThat(json.readTree((byte[])response.getBody())).isEqualTo(reply);
    var wait=api.currentMeaning(currentRequest(raw,peer,MeaningMetadata.VERIFY));
    assertThat(wait.getStatusCode().value()).isEqualTo(503);
    assertThat(wait.getHeaders().getFirst("Retry-After")).isEqualTo("75");
    for(int status:List.of(408,425,429,500,502,503,504)) {
      doThrow(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
          org.springframework.http.HttpStatus.valueOf(status),"TEMPORARY","hidden"))
          .when(metadata).current(any(),eq(body));
      var delayed=api.currentMeaning(currentRequest(raw,peer,MeaningMetadata.VERIFY));
      assertThat(delayed.getStatusCode().value()).isEqualTo(503);
      assertThat(delayed.getHeaders().getFirst("Retry-After")).isEqualTo("5");
      assertThat(json.readTree((byte[])delayed.getBody()).path("retryable").asBoolean()).isTrue();
    }
  }

  private MockHttpServletRequest currentRequest(byte[] body,byte[] certificate,String scope) throws Exception {
    var r=request("meaning-metadata/current","gateway",scope,null,certificate);
    r.setMethod("POST");
    r.removeAllParameters();
    r.setQueryString(null);
    r.setContent(body);
    ReflectionTestUtils.setField(verifier,"semantic","semantic");
    var now=java.time.Instant.now().getEpochSecond();
    var receipt=new PermissionDelegationVerifier.Receipt(1,"source-api-owner","POST",r.getRequestURI(),
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)),
        "ouf.onboarding.meaning-metadata.current",now,now+30,issuer,"gateway","semantic","service","tenant",
        null,"",RowCsvPractice.EVIDENCE,json.readTree(body).get("operationId").asText());
    var signed=json.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(receipt);
    signed.remove("acr");
    r.addHeader(SourceApiMcpApi.HEADER,RowModelApiTest.sign(json,signed,key));
    return r;
  }

  @Test void temporaryMetadataFailuresReturnClosedWaitAndNoData() throws Exception {
    var errors=new ArrayList<RuntimeException>();
    errors.add(new org.springframework.transaction.TransactionTimedOutException("private"));
    errors.add(new RuntimeException(new javax.net.ssl.SSLException("private")));
    errors.add(new RuntimeException(new java.net.SocketTimeoutException("private")));
    for(var status:List.of(408,425,429,500,502,503,504))
      errors.add(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
          org.springframework.http.HttpStatus.valueOf(status),"MEANING_ORIGIN_DENIED","private",Map.of("retryAfter",75)));
    for(var error:errors) {
      var reply=RowModelApi.meaningError(error);
      assertThat(reply.getStatusCode().value()).isEqualTo(503);
      var body=json.readTree((byte[])reply.getBody());
      assertThat(body.size()).isEqualTo(3);
      assertThat(body.path("status").asText()).isEqualTo("WAITING");
      assertThat(body.path("code").asText()).isEqualTo("MEANING_VERIFICATION_UNAVAILABLE");
      assertThat(reply.getHeaders().getFirst("Retry-After")).isEqualTo(body.get("retryAfterSeconds").asText());
      assertThat(body.get("retryAfterSeconds").asInt()).isEqualTo(error instanceof
          it.comune.trieste.ouf.onboarding.domain.DomainFailure?75:5);
    }
  }

  @Test void accessIsPrivateAndReturnsOnlyTheCommandReceipt() throws Exception {
    var review=mock(ManagedOnboardingReviewService.class);
    var actors=mock(TrustedActorResolver.class);
    var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
    var handler=new ManagedOnboardingHumanApi(review,actors,null,new ReviewTermsReader(mapper,""),mapper);
    var request=new MockHttpServletRequest();
    var principal=mock(TrustedPrincipal.class);
    var actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(RowModelService.REVIEW));
    when(principal.context()).thenReturn(actor);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,principal);
    request.addHeader(RowCsvAccess.CHECKED,"1");
    var body=json.writeValueAsBytes(Map.of("configurationHash","sha256:"+"a".repeat(64),"expectedVersion",4,
        "commandKey",UUID.randomUUID(),"openOrdinals",List.of(1)));
    var command=RowCsvAccess.parseCommand(body,"1");
    var challenge=UUID.randomUUID();
    var verifying=Map.<String,Object>of("state","VERIFYING","revision",2,"version",5);
    var done=Map.<String,Object>of("state","IN_REVIEW","revision",2,"version",7,"challengeId",UUID.randomUUID(),
        "configurationHash","sha256:"+"b".repeat(64));
    when(review.humanAccess(actor,challenge,command)).thenReturn(verifying).thenReturn(done)
        .thenThrow(new org.springframework.transaction.TransactionTimedOutException("timeout"))
        .thenThrow(new org.springframework.dao.DataIntegrityViolationException("integrity"))
        .thenThrow(new SecurityException());
    var pending=handler.access(challenge,body,request);
    assertThat(pending.getStatusCode().value()).isEqualTo(202);
    assertThat(pending.getBody()).isEqualTo(verifying);
    var accepted=handler.access(challenge,body,request);
    assertThat(accepted.getStatusCode().value()).isEqualTo(200);
    assertThat(accepted.getBody()).isEqualTo(done);
    var wait=handler.access(challenge,body,request);
    assertThat(wait.getStatusCode().value()).isEqualTo(503);
    assertThat(wait.getHeaders().getFirst("Retry-After")).isEqualTo("5");
    assertThat(handler.access(challenge,body,request).getStatusCode().value()).isEqualTo(500);
    assertThat(handler.access(challenge,body,request).getBody()).isEqualTo(Map.of("code","ROW_DENIED"));
    verify(actors,times(5)).requireHuman(request,RowModelService.REVIEW);
  }

  @Test void meaningsPreserveHumanAuthorityStatusAndConflictPositions() throws Exception {
    var review=mock(ManagedOnboardingReviewService.class);
    var actors=mock(TrustedActorResolver.class);
    var handler=new ManagedOnboardingHumanApi(review,actors,null,new ReviewTermsReader(json,""),json);
    var request=new MockHttpServletRequest();
    var principal=mock(TrustedPrincipal.class);
    var actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(RowModelService.REVIEW));
    when(principal.context()).thenReturn(actor);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,principal);
    var body=json.writeValueAsBytes(Map.of("contract","ouf.csv-meaning-selection.v1","configurationHash","sha256:"+"a".repeat(64),
        "expectedVersion",4,"commandKey",UUID.randomUUID(),"complete",false,
        "columns",List.of(Map.of("ordinal",0,"action","KEEP","open",false,"checked",false))));
    var challenge=UUID.randomUUID();
    var command=RowCsvMeanings.parseCommand(body);
    var positions=List.of(List.of(1,2,3));
    when(review.humanMeanings(actor,challenge,command)).thenReturn(Map.of("state","SAVED","version",5))
        .thenReturn(Map.of("state","VERIFYING","revision",2,"version",6))
        .thenThrow(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
            org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,"CSV_MEANING_CONFLICT","invalid",Map.of("conflicts",positions,"conflictReasons",List.of("DEPENDENCY"),"other","hidden")))
        .thenThrow(new SecurityException());
    assertThat(handler.meanings(challenge,body,request).getStatusCode().value()).isEqualTo(200);
    assertThat(handler.meanings(challenge,body,request).getStatusCode().value()).isEqualTo(202);
    var refused=handler.meanings(challenge,body,request);
    assertThat(refused.getStatusCode().value()).isEqualTo(422);
    assertThat(refused.getBody()).isEqualTo(Map.of("code","CSV_MEANING_CONFLICT","conflicts",positions,"conflictReasons",List.of("DEPENDENCY")));
    assertThat(handler.meanings(challenge,body,request).getStatusCode().value()).isEqualTo(403);
    verify(actors,times(4)).requireHuman(request,RowModelService.REVIEW);
    verify(review,never()).humanAccess(any(),any(),any());
  }

  @Test void meaningControllerResponsesDriveTheActualPage() throws Exception {
    var service=mock(ManagedOnboardingReviewService.class);
    var controller=new ManagedOnboardingHumanApi(service,mock(TrustedActorResolver.class),null,null,json);
    var request=new MockHttpServletRequest();
    var principal=mock(TrustedPrincipal.class);
    when(principal.context()).thenReturn(new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,
        null,"acr","issuer","audience",Set.of(RowModelService.REVIEW)));
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,principal);
    var first=UUID.fromString("11111111-1111-4111-8111-111111111111");
    var next=UUID.fromString("22222222-2222-4222-8222-222222222222");
    var config="sha256:"+"a".repeat(64);
    var draft=json.createObjectNode().put("contract","ouf.csv-meaning-selection.v1").put("configurationHash",config)
        .put("expectedVersion",4).put("commandKey",UUID.randomUUID().toString()).put("complete",false);
    draft.putArray("columns").addObject().put("ordinal",0).put("action","KEEP").put("open",false).put("checked",false);
    var replies=json.createObjectNode();
    when(service.humanMeanings(any(),eq(first),any()))
        .thenReturn(Map.of("state","SAVED","version",5,"confirmed",1,"total",2,"conflicts",List.of()))
        .thenReturn(Map.of("state","VERIFYING","revision",2,"version",5))
        .thenReturn(Map.of("state","IN_REVIEW","revision",1,"version",5,"challengeId",first,"configurationHash",config))
        .thenThrow(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
            "CSV_MEANING_CONFLICT","invalid",Map.of("conflicts",List.of(List.of(0,1)),"missing",List.of())))
        .thenThrow(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
            "CSV_MEANING_INCOMPLETE","invalid",Map.of("conflicts",List.of(),"missing",Set.of(1))))
        .thenThrow(new SecurityException());
    for (var key:List.of("saved","verifying","confirmed","conflict","missing","denied")) {
      draft.put("commandKey",UUID.randomUUID().toString()).put("complete",!"saved".equals(key));
      var response=controller.meanings(first,json.writeValueAsBytes(draft),request);
      replies.putObject(key).put("status",response.getStatusCode().value()).set("body",json.valueToTree(response.getBody()));
    }
    var replacement=WorkflowThsApi.staleCard(json.createObjectNode().put("replacementChallengeId",next.toString()),
        new org.springframework.security.web.csrf.DefaultCsrfToken("X-CSRF","csrf","fixture"));
    var stopped=WorkflowThsApi.staleCard(json.createObjectNode().put("state","STALE").put("message","Motivo").put("detail","x"),
        new org.springframework.security.web.csrf.DefaultCsrfToken("X-CSRF","csrf","fixture"));
    assertThat(json.<com.fasterxml.jackson.databind.JsonNode>valueToTree(stopped.getBody()))
        .isEqualTo(json.createObjectNode().put("code","THS_REVIEW_STALE_CARD").put("csrfHeader","X-CSRF").put("csrfToken","fixture").put("state","STALE").put("message","Motivo"));
    var closed=json.createObjectNode();
    closed.putObject("closed").put("reason","REPLACED").put("at","2026-12-24T03:24:00Z").put("actor","x");
    var superseded=json.<com.fasterxml.jackson.databind.JsonNode>valueToTree(WorkflowThsApi.staleCard(closed,
        new org.springframework.security.web.csrf.DefaultCsrfToken("X-CSRF","csrf","fixture")).getBody());
    assertThat(superseded.get("closed")).isEqualTo(json.createObjectNode().put("reason","REPLACED").put("at","2026-12-24T03:24:00Z"));
    closed.putObject("closed").put("reason","<b>").put("at","ieri");
    assertThat(json.<com.fasterxml.jackson.databind.JsonNode>valueToTree(WorkflowThsApi.staleCard(closed,
        new org.springframework.security.web.csrf.DefaultCsrfToken("X-CSRF","csrf","fixture")).getBody()).has("closed")).isFalse();
    replies.putObject("replacement").put("status",replacement.getStatusCode().value()).set("body",json.valueToTree(replacement.getBody()));
    var builder=new ProcessBuilder("node","--test","--test-name-pattern=Java controller","tests/browser/csv-execution.test.cjs")
        .redirectErrorStream(true);
    builder.environment().put("CSV_CONTROLLER_RESPONSES",json.writeValueAsString(replies));
    var node=builder.start();
    var report=new String(node.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
    assertThat(node.waitFor()).as(report).isZero();
    assertThat(report).contains("Java controller");
  }

  @Test void noClaimOnlyForCsv() throws Exception {
    assertThat(api.pin(request("pin","semantic",pin,null,peer)).getStatusCode().value()).isEqualTo(200);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"pin","source"})
  void previewIsForTheHumanOnly(String route) throws Exception {
    String target=path+route+"?"+query;
    for (var invalid:List.of(proof(target,"GET",pin,pin),proof(target,"GET",preview,preview),
        proof(target,"POST",pin,preview),proof(target,"GET",pin,preview+".other"))) {
      assertThatThrownBy(()->verifier.verifyCsvGet(invalid,target)).isInstanceOf(SecurityException.class);
    }
    var wrongService=request(route,"mcp",preview,null,peer);
    wrongService.addHeader(SourceApiMcpApi.HEADER,proof(target));
    assertThatThrownBy(()->{if(route.equals("pin")) api.pin(wrongService); else api.source(wrongService);})
        .isInstanceOf(SecurityException.class);
    verifyNoInteractions(csv);
    assertThat(verifier.verifyCsvGet(proof(target),target).scopes()).containsExactly(preview);
  }

  @Test void otherGetStillRequiresPinScope() throws Exception {
    String other=path+"pin-history?"+query;
    assertThatThrownBy(()->verifier.verifyCsvGet(proof(other),other)).isInstanceOf(SecurityException.class);
    assertThat(verifier.verifyCsvGet(proof(other,"GET",pin,pin),other).scopes()).containsExactly(pin);
  }

  @Test void alternativeSpellingCannotChangeTheScopeOfTheSelectedOperation() throws Exception {
    for (String route:List.of("pin","source")) {
      var r=request(route,"mcp",pin,null,peer);
      r.setRequestURI(path+(route.equals("pin")?"%70in":"%73ource"));
      r.addHeader(SourceApiMcpApi.HEADER,proof(r.getRequestURI()+"?"+query,"GET",pin,pin));
      assertThatThrownBy(()->{if(route.equals("pin")) api.pin(r); else api.source(r);})
          .isInstanceOf(SecurityException.class);
    }
    verifyNoInteractions(csv);
  }

  @FunctionalInterface interface ReadReceipt {
    PermissionDelegationVerifier.Delegated verify(String proof,String path,String capability,byte[] body);
  }

  @Test void otherReadsStillRequireTheirOwnScope() throws Exception {
    String base="/api/internal/v1/onboarding/";
    for(String route:List.of("read","reconcile"))
      for(String capability:List.of(RowModelService.READ,ManagedOnboardingReviewService.READ))
        checkRead(verifier::verifySourceApi,"source-api",path+route,capability);
    for(String api:List.of(base+"source-api/","/source.api/")) {
      checkRead(verifier::verifySourceApi,"source-api",api+"read",SourceApiMcpApi.READ);
      checkRead(verifier::verifySourceApi,"source-api",api+"collections",SourceApiMcpApi.COLLECTIONS);
      checkRead(verifier::verifySourceApi,"source-api",api+"notices/read",SourceApiSchemaNotices.NOTICE_READ);
    }
    checkRead(verifier::verifySourceRevision,"source-revision",base+"source-revision-mcp/read",SourceRevisionService.READ);
    String files=base+"managed-file-mcp/";
    checkRead(verifier::verifyManagedFile,"managed-file",files+"review-read",ManagedOnboardingReviewService.READ);
    checkRead(verifier::verifyManagedFile,"managed-file",files+"handoff","ouf.managed-source.file.upload");
    checkRead(verifier::verifyManagedFile,"managed-file",files+"preview",preview);
    String permissions="/api/internal/v1/authorization/permissions/";
    checkRead(verifier::verify,"authorization",permissions+"read","authorization.permissions.read");
    checkRead(verifier::verify,"authorization",permissions+"status","authorization.proposal.read");
  }

  void checkRead(ReadReceipt read,String family,String target,String capability) throws Exception {
    String purpose=family.equals("authorization")?"authorization-proposal-owner":family+"-owner";
    String domain="ouf-"+family+"-owner-v1.";
    String valid=proof(target,"POST",capability,capability,purpose,domain);
    assertThat(read.verify(valid,target,capability,new byte[0]).principal().scopes()).containsExactly(capability);
    String wrong=proof(target,"POST",capability,capability.equals(preview)?pin:preview,purpose,domain);
    assertThatThrownBy(()->read.verify(wrong,target,capability,new byte[0])).as(target).isInstanceOf(SecurityException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"false,false","true,false","false,true","true,true"})
  void bothCsvRoutesForwardTheWholeSemanticCommand(boolean codes,boolean readers) throws Exception {
    var messages=new RowCsvSemanticFixture().messages(codes,readers);
    var scope=messages.scope();
    var page=messages.page();
    var body=messages.attest();
    int version=page.get("expectedVersion").intValue();
    when(csv.contains(scope.practiceRef())).thenReturn(true);
    var request=request("csv-evidence","semantic",RowCsvPractice.EVIDENCE,null,peer);
    request.setMethod("POST");
    request.setQueryString(null);
    request.removeAllParameters();
    request.setContent(json.writeValueAsBytes(page));
    when(csv.evidence(any(),eq(scope),eq(version),eq(page),eq(0),eq(100))).thenReturn(json.createObjectNode());
    assertThat(api.evidence(request).getStatusCode().value()).isEqualTo(200);
    var callback=request("attest","semantic",RowModelService.ATTEST,null,peer);
    callback.setContent(json.writeValueAsBytes(body));
    var receipt=new RowModelArchive.Event(version+1,UUID.randomUUID(),Instant.now(),"digest",
        json.createObjectNode().put("state","PASS"),"semantic","acr");
    when(csv.attest(any(),eq(scope),eq(version),eq(body))).thenReturn(receipt);
    assertThat(api.attest(callback).getBody()).isEqualTo(RowModelApi.receipt(receipt));
    if (codes) {
      body.putArray("extensions").add("ouf.codelist.v2");
      var joint=request("attest","semantic",RowModelService.ATTEST,null,peer);
      joint.setContent(json.writeValueAsBytes(body));
      when(csv.attest(any(),eq(scope),eq(version),eq(body))).thenReturn(receipt);
      assertThat(api.attest(joint).getBody()).isEqualTo(RowModelApi.receipt(receipt));
    }
    request.setContent(json.writeValueAsBytes(page.put("extra",true)));
    callback.setContent(json.writeValueAsBytes(body.put("extra",true)));
    assertThatThrownBy(()->api.evidence(request)).hasMessage("ROW_ARGUMENTS");
    assertThatThrownBy(()->api.attest(callback)).hasMessage("ROW_ARGUMENTS");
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

  @Test void onlyDefinitiveKeyErrorsInviteCorrection() {
    for(var code:java.util.List.of("CSV_LOCAL_KEY_INVALID","CSV_LOCAL_KEY_USAGE","CSV_RECORD_PROPERTY_REQUIRED")) {
      var reply=api.invalid(new RowCsvPractice.InvalidPlan(code));
      assertThat(reply.getStatusCode().value()).isEqualTo(422);
      assertThat(String.valueOf(reply.getBody())).contains("code="+code,"next=","AGENT");
      assertThat(String.valueOf(api.invalid(new IllegalArgumentException(code)).getBody())).doesNotContain("AGENT");
    }
  }

  @Test void theCountsOfTheRowsTravelNextToTheSentence() {
    var rows=json.createObjectNode().put("rows",4);
    rows.putArray("questions");
    var plan=new RowCsvPractice.InvalidPlan("KEY_INCOMPLETE","Rispondi.",rows);
    assertThat(plan.instruction()).contains("Rispondi.");
    var body=(java.util.Map<?,?>)api.invalid(plan).getBody();
    assertThat(body.get("rowOutcome")).isEqualTo(rows);
    assertThat(body.keySet()).hasSize(3);
    assertThat(String.valueOf(body.get("next"))).contains("Rispondi.");
    assertThat(((java.util.Map<?,?>)api.invalid(new RowCsvPractice.InvalidPlan("KEY_INCOMPLETE")).getBody()).get("rowOutcome")).isNull();
    for (boolean question:new boolean[]{false,true}) {
      if (question) rows.withArray("questions").addObject();
      body=(java.util.Map<?,?>)api.failure(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
          "CSV_ALL_ROWS_QUARANTINED","x",java.util.Map.of("reviewUrl","https://example.invalid/","rowOutcome",rows))).getBody();
      assertThat(body.get("rowOutcome")).isEqualTo(rows);
      assertThat(body.get("reviewUrl")).isEqualTo("https://example.invalid/");
      assertThat(String.valueOf(body.get("next")).contains("una domanda")).isEqualTo(question);
    }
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
