package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RowModelApiTest {
  @Test void currentChecksSignedServiceReceiptAndTransport(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var key="cd".repeat(32);
    var verifier=new PermissionDelegationVerifier(json,java.nio.file.Files.writeString(dir.resolve("key"),key).toString(),
        "issuer","audience","mcp");
    var api=spy(new RowModelApi(verifier,mock(RowModelService.class)));
    var metadata=mock(it.comune.trieste.ouf.onboarding.application.MeaningMetadata.class);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"metadata",metadata);
    when(metadata.discoveryEnabled()).thenReturn(true);
    var args=((com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(getClass().getResourceAsStream(
        "/discovery/external-v2.json")).get("verify")).retain("operationId","classificationGeneration","evidenceHash")
        .put("tenantId","t1").put("contract","MeaningAuthorityV1");
    var raw=json.writeValueAsBytes(args);
    var path=RowModelApi.PATH+"/meaning-metadata/current";
    var req=new MockHttpServletRequest("POST",path);
    var now=java.time.Instant.now().getEpochSecond();
    var proof=json.createObjectNode().put("v",1).put("purpose","source-api-owner").put("method","POST")
        .put("path",path).put("capability","ouf.onboarding.meaning-metadata.current").put("iat",now).put("exp",now+30)
        .put("issuer","issuer").put("audience","audience").put("workload","semantic").put("tenant","t1")
        .put("subject","service").put("roles","").put("scope","ouf.onboarding.row-model.evidence.read")
        .put("idempotencyKey",args.get("operationId").asText())
        .put("bodyHash",java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(raw)));
    var service=mock(it.comune.trieste.ouf.authorization.PrincipalContext.class);
    when(service.tenantId()).thenReturn("t1");
    when(metadata.current(service,args)).thenReturn(args.deepCopy().put("state","CURRENT").without("tenantId"));
    req.setContent(raw);
    req.addHeader(SourceApiMcpApi.HEADER,sign(json,proof,key));
    assertThat(api.currentMeaning(req).getStatusCode().value()).isEqualTo(403);
    doReturn(service).when(api).csvActor(req,"ouf.onboarding.meaning-metadata.verify");
    org.springframework.test.util.ReflectionTestUtils.setField(verifier,"semantic","semantic");
    req.setContent(raw);
    assertThat(api.currentMeaning(req).getStatusCode().value()).isEqualTo(200);
    req.addHeader("X-OUF-Other","x");
    assertThat(api.currentMeaning(req).getStatusCode().value()).isEqualTo(400);
    req.removeHeader("X-OUF-Other");
    req.addHeader(SourceApiMcpApi.HEADER,"duplicate");
    assertThat(api.currentMeaning(req).getStatusCode().value()).isEqualTo(400);
    for(String field:java.util.List.of("tenant","workload","roles","scope","idempotencyKey","capability","path","bodyHash","acr","signature","missing")) {
      req.removeHeader(SourceApiMcpApi.HEADER);
      if(!"missing".equals(field)) req.addHeader(SourceApiMcpApi.HEADER,"signature".equals(field)?"invalid":sign(json,proof.deepCopy().put(field,"other"),key));
      req.setContent(raw);
      assertThat(api.currentMeaning(req).getStatusCode().value()).as(field).isEqualTo(403);
    }
    verify(metadata).current(service,args);
  }

  static String sign(com.fasterxml.jackson.databind.ObjectMapper json,com.fasterxml.jackson.databind.JsonNode proof,String key) throws Exception {
    var encoder=java.util.Base64.getUrlEncoder().withoutPadding();
    var part=encoder.encodeToString(json.writeValueAsBytes(proof));
    var mac=javax.crypto.Mac.getInstance("HmacSHA256");
    mac.init(new javax.crypto.spec.SecretKeySpec(key.getBytes(java.nio.charset.StandardCharsets.US_ASCII),"HmacSHA256"));
    return part+"."+encoder.encodeToString(mac.doFinal(("ouf-source-api-owner-v1."+part).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
  }

  @Test void discoveryDeliveryHasItsOwnDelegatedRouteAndNeverSavesABasis() throws Exception {
    var receipts=mock(PermissionDelegationVerifier.class);
    var csv=mock(it.comune.trieste.ouf.onboarding.application.RowCsvPractice.class);
    var offers=mock(it.comune.trieste.ouf.onboarding.application.CsvDiscoveryOffers.class);
    var api=new RowModelApi(receipts,mock(RowModelService.class));
    org.springframework.test.util.ReflectionTestUtils.setField(api,"csv",csv);
    var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
    var f=mapper.readTree(getClass().getResourceAsStream("/discovery/offers-v2.json"));
    var cap=it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.PREPARE;
    var body=mapper.createObjectNode().put("CapabilityID",cap).put("GatewayBindingRef","capability://"+cap);
    body.set("Arguments",f.get("delivery"));
    var raw=mapper.writeValueAsBytes(body);
    var request=new MockHttpServletRequest("POST",RowModelApi.PATH+"/propose");
    request.addHeader(SourceApiMcpApi.HEADER,"proof");
    request.setContent(raw);
    assertThat(api.propose(request).getStatusCode().value()).isEqualTo(404);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"offers",offers);
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("reader","synthetic",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",java.util.Set.of(cap));
    when(receipts.verifySourceApi(eq("proof"),eq(request.getRequestURI()),eq(cap),eq(raw)))
        .thenReturn(new PermissionDelegationVerifier.Delegated(actor,"key"));
    when(offers.deliver(any(),eq((com.fasterxml.jackson.databind.node.ObjectNode)f.get("delivery"))))
        .thenReturn((com.fasterxml.jackson.databind.node.ObjectNode)f.get("recorded"));
    request.setContent(raw);
    var result=api.propose(request);
    assertThat(mapper.readTree((byte[])result.getBody())).isEqualTo(f.get("recorded"));
    assertThat(result.getHeaders().getCacheControl()).isEqualTo("no-store");
    verify(receipts).verifySourceApi(eq("proof"),eq(request.getRequestURI()),eq(cap),eq(raw));
    verifyNoInteractions(csv);
  }

  /** MCP sends the envelope of ManagedReviewDispatch, the Gateway signs it whole: the choice reads its Arguments only. */
  @Test void theProtectedChoiceReadsTheArgumentsOfTheSignedEnvelope() throws Exception {
    var receipts=mock(PermissionDelegationVerifier.class);
    var api=new RowModelApi(receipts,mock(RowModelService.class));
    var selection=mock(it.comune.trieste.ouf.onboarding.application.CsvDestinationSelection.class);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"csv",
        mock(it.comune.trieste.ouf.onboarding.application.RowCsvPractice.class));
    org.springframework.test.util.ReflectionTestUtils.setField(api,"selection",selection);
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var cap=it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.READ;
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("reader","synthetic",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",java.util.Set.of(cap));
    var opening=json.createObjectNode().put("analysisId","a".repeat(64)).put("selectionRevision",1)
        .put("commandKey",UUID.randomUUID().toString());
    var reading=json.createObjectNode().put("selectionRef",UUID.randomUUID().toString());
    for(var args:java.util.List.of(opening,reading)) {
      var body=json.createObjectNode().put("CapabilityID",cap).put("GatewayBindingRef","capability://"+cap)
          .put("OperationClass","READ").put("MaxResultBytes",65536);
      body.set("Arguments",args);
      var raw=json.writeValueAsBytes(body);
      var request=new MockHttpServletRequest("POST",RowModelApi.PATH+"/destination-selection");
      request.addHeader(SourceApiMcpApi.HEADER,"proof");
      request.setContent(raw);
      when(receipts.verifySourceApi(eq("proof"),eq(request.getRequestURI()),eq(cap),eq(raw)))
          .thenReturn(new PermissionDelegationVerifier.Delegated(actor,"key"));
      var answer=json.createObjectNode().put("state","PENDING");
      when(selection.selection(actor,json.writeValueAsBytes(args))).thenReturn(answer);
      var result=api.selection(request);
      assertThat(result.getStatusCode().value()).isEqualTo(200);
      assertThat(result.getBody()).isEqualTo(answer);
    }
    var bare=new MockHttpServletRequest("POST",RowModelApi.PATH+"/destination-selection");
    bare.addHeader(SourceApiMcpApi.HEADER,"proof");
    bare.setContent(json.writeValueAsBytes(reading));
    when(receipts.verifySourceApi(any(),any(),any(),any())).thenReturn(new PermissionDelegationVerifier.Delegated(actor,"key"));
    assertThat(api.selection(bare).getStatusCode().value()).isEqualTo(400);
  }

  @Test void supplementaryFailuresAreClosedAndNeverEchoOwnerText() throws Exception {
    for(String code:java.util.List.of("DISCOVERY_RELEASE_CHANGED","DISCOVERY_OFFER_INVALID","ASSESS_RECEIPT_EXPIRED","DISCOVERY_SELECTION_CONFLICT")) {
      var error=RowModelApi.discoveryError(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
          org.springframework.http.HttpStatus.CONFLICT,code,"private"),null,true);
      assertThat(error.getStatusCode().value()).isEqualTo(code.endsWith("INVALID")?422:409);
      var detail=new com.fasterxml.jackson.databind.ObjectMapper().readTree((byte[])error.getBody());
      assertThat(detail.path("code").asText()).isEqualTo(code);
      assertThat(detail.toString()).doesNotContain("private");
    }
  }

  @Test void discoveryErrorsHaveOnlySafeFieldsAndRespectTheDelay() throws Exception {
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var fixture=json.readTree(getClass().getResourceAsStream("/discovery/external-v2.json"));
    var unavailable=new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT","private",java.util.Map.of("retryAfter",60));
    var id=fixture.at("/verify/operationId").asText();
    var wait=RowModelApi.discoveryError(unavailable,id,false);
    assertThat(json.readTree((byte[])wait.getBody())).isEqualTo(fixture.get("waiting"));
    assertThat(wait.getHeaders().getFirst("Retry-After")).isEqualTo("60");
    var stale=RowModelApi.discoveryError(new IllegalStateException("private"),id,false);
    assertThat(json.readTree((byte[])stale.getBody())).isEqualTo(fixture.get("stale"));
    assertThat(stale.getHeaders().getCacheControl()).isEqualTo("no-store");
  }

  @Test void verificationRequiresGatewayEvenWithAWellFormedEvidence() throws Exception {
    var api=new RowModelApi(mock(PermissionDelegationVerifier.class),mock(RowModelService.class));
    org.springframework.test.util.ReflectionTestUtils.setField(api,"metadata",
        mock(it.comune.trieste.ouf.onboarding.application.MeaningMetadata.class));
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
    var evidence=new com.fasterxml.jackson.databind.ObjectMapper().readTree(
        getClass().getResourceAsStream("/d245/d-meaning-metadata.json"));
    ((com.fasterxml.jackson.databind.node.ObjectNode)evidence).retain("practiceRef","revision","ordinal","evidenceHash");
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post(RowModelApi.PATH+"/meaning-metadata/verify").contentType("application/json").content(evidence.toString()))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
  }

  @Test void previousThsBytesWhenObjectAddressesAreOff() throws Exception {
    var bytes=ThsAssets.openData("js",false);
    var digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    assertThat(digest).isIn("8085ba9e2578e4e2176370e5c444e0818e12fec5c77af105279d0567da411f69",
        "adf8e6aa6e836b1325092f900c2a840a200d9df6dfc066730c4df974f431a265");
    assertThat(ThsAssets.openData("js",true)).isEqualTo(ThsAssets.read("open-data.js")).isNotEqualTo(bytes);
  }

  @Test void disabledCodelistDoesNotReadMandatesOrProbes() throws Exception {
    var api=new RowModelApi(mock(PermissionDelegationVerifier.class),mock(RowModelService.class));
    var request=mock(jakarta.servlet.http.HttpServletRequest.class);
    assertThat(api.mandate(request).getStatusCode().value()).isEqualTo(404);
    assertThat(api.probe(request).getStatusCode().value()).isEqualTo(404);
    verifyNoInteractions(request);
  }

  @Test void mandateNeedsAnAuthenticatedSourceService() throws Exception {
    var api=new RowModelApi(mock(PermissionDelegationVerifier.class),mock(RowModelService.class));
    var source=mock(it.comune.trieste.ouf.onboarding.application.CodelistSource.class);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"preliminary",source);
    var request=new MockHttpServletRequest("POST",RowModelApi.PATH+"/codelist/mandate");
    request.setContent("{\"request\":{\"sourceId\":\"src1\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var reply=api.mandate(request);
    assertThat(reply.getStatusCode().value()).isEqualTo(403);
    assertThat(reply.getBody()).isNull();
    verifyNoInteractions(source);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints={401,403})
  void denialPreservesRetryAfter(int status) {
    var api=new RowModelApi(mock(PermissionDelegationVerifier.class),mock(RowModelService.class));
    var denied=new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
        org.springframework.http.HttpStatus.valueOf(status),"SOURCE_ADMISSION_DENIED","Accesso negato",
        java.util.Map.of("retryAfter",73L,"retryable",true,"reason","CATALOG_READ_DENIED"));
    var reply=api.failure(denied);
    assertThat(reply.getStatusCode().value()).isEqualTo(status);
    assertThat(reply.getHeaders().getFirst("Retry-After")).isEqualTo("73");
    assertThat(((java.util.Map<?,?>)reply.getBody()).get("reason")).isEqualTo("CATALOG_READ_DENIED");
  }

  /** The lists of the person who asks, or nothing at all while the choice is off. */
  @Test void theListsToUpdateAreThoseOfTheDelegatedPerson() throws Exception {
    var receipts=mock(PermissionDelegationVerifier.class);
    var csv=mock(it.comune.trieste.ouf.onboarding.application.RowCsvPractice.class);
    var api=new RowModelApi(receipts,mock(RowModelService.class));
    org.springframework.test.util.ReflectionTestUtils.setField(api,"csv",csv);
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var read=it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.READ;
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("reader","synthetic",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",java.util.Set.of(read));
    var body=json.createObjectNode().put("CapabilityID",read).put("GatewayBindingRef","capability://"+read);
    var args=body.putObject("Arguments");
    var request=new MockHttpServletRequest("POST",RowModelApi.PATH+"/destinations");
    request.setContent(json.writeValueAsBytes(body));
    request.addHeader(SourceApiMcpApi.HEADER,"delegation");
    when(receipts.verifySourceApi(eq("delegation"),eq(request.getRequestURI()),eq(read),any()))
        .thenReturn(new PermissionDelegationVerifier.Delegated(actor,"key"));
    when(csv.destinations(actor)).thenReturn(java.util.Optional.empty());
    assertThat(api.destinations(request).getStatusCode().value()).isEqualTo(404);
    var lists=json.createArrayNode();
    lists.addObject().put("name","Fontane");
    when(csv.destinations(actor)).thenReturn(java.util.Optional.of(lists));
    request.setContent(json.writeValueAsBytes(body));
    var reply=api.destinations(request);
    assertThat(json.readTree((byte[])reply.getBody())).isEqualTo(lists);
    assertThat(reply.getHeaders().getCacheControl()).contains("no-store");
    args.put("tenant","another");
    request.setContent(json.writeValueAsBytes(body));
    assertThatThrownBy(()->api.destinations(request)).isInstanceOf(IllegalArgumentException.class);
    doThrow(new SecurityException()).when(receipts).verifySourceApi(any(),any(),any(),any());
    args.remove("tenant");
    request.setContent(json.writeValueAsBytes(body));
    clearInvocations(csv);
    assertThatThrownBy(()->api.destinations(request)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(csv);
  }

  @Test void sourceSharesThePrivatePinBoundary() throws Exception {
    var api=new RowModelApi(mock(PermissionDelegationVerifier.class),mock(RowModelService.class));
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
    var get=org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .get("/api/internal/v2/onboarding/row-model/source")
        .param("profileId",UUID.randomUUID().toString()).param("profileVersion","1");
    mvc.perform(get).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
    org.springframework.test.util.ReflectionTestUtils.setField(api,"csv",
        mock(it.comune.trieste.ouf.onboarding.application.RowCsvPractice.class));
    mvc.perform(get.param("profileVersion","2"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"read","reconcile"})
  void csvDelegationIsCheckedBeforeLookingUpPractice(String route) throws Exception {
    var receipts=mock(PermissionDelegationVerifier.class);
    var service=mock(RowModelService.class);
    var csv=mock(it.comune.trieste.ouf.onboarding.application.RowCsvPractice.class);
    var api=new RowModelApi(receipts,service);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"csv",csv);
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var read=it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.READ;
    var body=json.createObjectNode().put("CapabilityID",read).put("GatewayBindingRef","capability://"+read);
    var args=body.putObject("Arguments").put("analysisId",UUID.randomUUID().toString()).put("batchId","b".repeat(64));
    if ("read".equals(route)) {
      args.put("practiceRef",UUID.randomUUID().toString()).put("view","ROW_MODEL").put("contract","ouf.row-model.v2");
      args.putObject("unitProfileRef").put("profileId",UUID.randomUUID().toString()).put("profileVersion",1)
          .put("unitRef","table:0").put("schemaHash","sha256:"+"c".repeat(64));
    } else args.put("operation","PROPOSE").put("commandKey",UUID.randomUUID().toString()).put("requestHash","sha256:"+"c".repeat(64));
    var request=new MockHttpServletRequest("POST","/api/internal/v2/onboarding/row-model/"+route);
    var raw=json.writeValueAsBytes(body);
    request.setContent(raw);
    request.addHeader(SourceApiMcpApi.HEADER,"delegation");
    when(receipts.verifySourceApi(eq("delegation"),eq(request.getRequestURI()),anyString(),eq(raw)))
        .thenThrow(new SecurityException());
    assertThatThrownBy(()->{if ("read".equals(route)) api.read(request); else api.reconcile(request);})
        .isInstanceOf(SecurityException.class);
    verify(receipts).verifySourceApi("delegation",request.getRequestURI(),read,raw);
    verifyNoInteractions(service,csv);

    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("reader","synthetic",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        java.util.Set.of(read));
    doReturn(new PermissionDelegationVerifier.Delegated(actor,"key")).when(receipts)
        .verifySourceApi("delegation",request.getRequestURI(),read,raw);
    request.setContent(raw);
    var reply=json.createObjectNode();
    if ("read".equals(route)) {
      var scope=new it.comune.trieste.ouf.onboarding.application.RowModelArchive.Scope(
          UUID.fromString(args.path("practiceRef").asText()),UUID.fromString(args.path("analysisId").asText()));
      reply.put("analysisId",args.get("batchId").asText()).put("state","VERIFYING")
          .put("practiceRef",scope.practiceRef().toString()).put("version",2);
      reply.putObject("next").put("contract","ouf.next-step.v1").put("action","DONE")
          .put("reasonCode","ROW_MODEL_RECORDED").put("userMessage","Verifica della tabella.").put("outcome","SUCCEEDED");
      when(csv.row(actor,scope,args)).thenReturn(reply);
    } else {
      reply.put("status","UNKNOWN").set("requestHash",args.get("requestHash"));
      when(csv.reconcile(actor,args)).thenReturn(reply);
    }
    var result="read".equals(route)?api.read(request):api.reconcile(request);
    assertThat(json.readTree((byte[])result.getBody())).isEqualTo(reply);
    verify(receipts,times(3)).verifySourceApi("delegation",request.getRequestURI(),read,raw);
    verifyNoInteractions(service);
    args.put("unknown",true);
    var forged=json.writeValueAsBytes(body);
    doReturn(new PermissionDelegationVerifier.Delegated(actor,"key")).when(receipts)
        .verifySourceApi("delegation",request.getRequestURI(),read,forged);
    request.setContent(forged);
    assertThatThrownBy(()->{if ("read".equals(route)) api.read(request); else api.reconcile(request);})
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test void gatewayReadCarriesBatchAndClosedReferenceWithABoundedBody() throws Exception {
    var service=mock(RowModelService.class);
    var receipts=mock(PermissionDelegationVerifier.class);
    var api=new RowModelApi(receipts,service);
    var scope=new it.comune.trieste.ouf.onboarding.application.RowModelArchive.Scope(UUID.randomUUID(),UUID.randomUUID());
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var body=json.createObjectNode();
    String batch="f".repeat(64);
    var args=body.putObject("Arguments").put("analysisId",scope.analysisId().toString()).put("batchId",batch)
        .put("practiceRef",scope.practiceRef().toString()).put("view","ROW_MODEL").put("contract","ouf.row-model.v1");
    args.putObject("unitProfileRef").put("unitRef","collection:0").put("profileVersion",1)
        .put("profileId",UUID.randomUUID().toString()).put("schemaHash","sha256:"+"a".repeat(64));
    var req=new MockHttpServletRequest("POST","/api/internal/v2/onboarding/row-model/read");
    req.addHeader(SourceApiMcpApi.HEADER,"delegation");
    byte[] raw=json.writeValueAsBytes(body);
    req.setContent(raw);
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("reader","synthetic",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        java.util.Set.of(RowModelService.READ));
    when(receipts.verifySourceApi("delegation",req.getRequestURI(),RowModelService.READ,raw))
        .thenReturn(new PermissionDelegationVerifier.Delegated(actor,"key"));
    when(service.row(actor,scope,args)).thenReturn(java.util.Map.of("analysisId",batch,"state","PROJECTED"));
    byte[] output=(byte[])api.read(req).getBody();
    assertThat(json.readTree(output).path("analysisId").asText()).isEqualTo(batch);
    verify(service).row(actor,scope,args);
    String exact="x".repeat(1024*1024-8); // {"x":""}
    when(service.row(actor,scope,args)).thenReturn(java.util.Map.of("x",exact));
    req.setContent(raw);
    assertThat((byte[])api.read(req).getBody()).hasSize(1048576);
    when(service.row(actor,scope,args)).thenReturn(java.util.Map.of("x",exact+"x"));
    req.setContent(raw);
    assertThatThrownBy(()->api.read(req))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,
            failure->assertThat(failure.status().value()).isEqualTo(413));
    assertThatThrownBy(() -> RowModelService.bounded(java.util.Map.of("oversize","x".repeat(1024*1024))))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
  }

  @Test void semanticReceiptHasExactlyTheFourSharedFields() {
    var material=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("state","VERIFICATO_SU_SCHEMA");
    var event=new it.comune.trieste.ouf.onboarding.application.RowModelArchive.Event(2,UUID.randomUUID(),
        java.time.Instant.now(),"digest",material,"service","context");
    var receipt=RowModelApi.receipt(event);
    assertThat(receipt).containsOnlyKeys("version","state","receiptRef","next")
        .containsEntry("version",2).containsEntry("state",event.state()).containsEntry("receiptRef",event.id());
  }

  @Test void headersAloneCannotAttestOrDecide() {
    var service = mock(RowModelService.class);
    var api = new RowModelApi(mock(PermissionDelegationVerifier.class),service);
    var ths = new RowModelThs(service);
    var request = new MockHttpServletRequest();
    request.addHeader("X-OUF-Actor","HUMAN");
    assertThatThrownBy(() -> api.attest(request)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.changed(request)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> ths.decide(request,UUID.randomUUID(),UUID.randomUUID(),1,"hash","confirm",""))
        .isInstanceOf(SecurityException.class).hasMessage("THS_CSRF_REQUIRED");
    request.setAttribute(org.springframework.security.web.csrf.CsrfToken.class.getName(),
        new org.springframework.security.web.csrf.DefaultCsrfToken("header","parameter","synthetic"));
    assertThatThrownBy(() -> ths.decide(request,UUID.randomUUID(),UUID.randomUUID(),1,"hash","confirm",""))
        .isInstanceOf(SecurityException.class).hasMessage("THS_SESSION_REQUIRED");
    verifyNoInteractions(service);
  }

  @Test void pinRejectsInjectedKeysDelegationsAndDuplicateHeaders() {
    for (String name:java.util.List.of("Idempotency-Key","X-OUF-Managed-File-Receipt","Authorization","Content-Type")) {
      var req=new MockHttpServletRequest("GET","/api/internal/v2/onboarding/row-model/pin");
      req.addHeader(name,"fixture");
      if ("Authorization".equals(name)) req.addHeader(name,"another");
      assertThatThrownBy(()->RowModelApi.privateHeaders(req)).hasMessage("ROW_HEADERS");
    }
  }

  @Test void disabledCsvCannotReachTheApiProposal() throws Exception {
    var service=mock(RowModelService.class);
    var receipts=mock(PermissionDelegationVerifier.class);
    var api=new RowModelApi(receipts,service);
    var req=new MockHttpServletRequest("POST","/api/internal/v2/onboarding/row-model/propose");
    when(receipts.verifySourceApi(isNull(),eq(req.getRequestURI()),eq(RowModelService.PREPARE),any()))
        .thenThrow(new SecurityException());
    req.setContent("{\"Arguments\":{\"basis\":{}}}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThatThrownBy(()->api.propose(req)).isInstanceOf(SecurityException.class);
    verify(receipts).verifySourceApi(isNull(),eq(req.getRequestURI()),eq(RowModelService.PREPARE),any());
    verifyNoInteractions(service);
  }

  @Test void gatewayProofBindsRawBodyAndV2RouteBeforeParsing() {
    var service = mock(RowModelService.class);
    var receipts = mock(PermissionDelegationVerifier.class);
    var api = new RowModelApi(receipts,service);
    var request = new MockHttpServletRequest("POST","/api/internal/v2/onboarding/row-model/read");
    byte[] body = {0};
    request.setContent(body);
    request.addHeader(SourceApiMcpApi.HEADER,"invalid");
    when(receipts.verifySourceApi("invalid",request.getRequestURI(),RowModelService.READ,body))
        .thenThrow(new SecurityException());
    assertThatThrownBy(() -> api.read(request)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(service);
  }

  @Test void targetStopUsesTheDelegatedCsvProposalChannel() throws Exception {
    var receipts=mock(PermissionDelegationVerifier.class);
    var csv=mock(it.comune.trieste.ouf.onboarding.application.RowCsvPractice.class);
    var api=new RowModelApi(receipts,mock(RowModelService.class));
    org.springframework.test.util.ReflectionTestUtils.setField(api,"csv",csv);
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var permission=it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.PREPARE;
    var actor=mock(it.comune.trieste.ouf.authorization.PrincipalContext.class);
    var body=json.createObjectNode().put("CapabilityID",permission).put("GatewayBindingRef","capability://"+permission);
    var args=body.putObject("Arguments").put("analysisId",UUID.randomUUID().toString())
        .put("practiceRef",UUID.randomUUID().toString()).put("batchId","b".repeat(64)).put("expectedVersion",7)
        .put("commandKey",UUID.randomUUID().toString()).put("originRevision",2).put("originBasisHash","a".repeat(64))
        .put("targetStop","INCOMPATIBLE");
    var req=new MockHttpServletRequest("POST",RowModelApi.PATH+"/propose");
    when(receipts.verifySourceApi(isNull(),eq(req.getRequestURI()),eq(permission),any()))
        .thenReturn(new PermissionDelegationVerifier.Delegated(actor,"key"));
    req.setContent(json.writeValueAsBytes(body));
    assertThat(api.propose(req).getStatusCode().value()).isEqualTo(200);
    verify(csv).propose(any(),any(),eq(7),eq(args));
    args.put("basis","mixed");
    req.setContent(json.writeValueAsBytes(body));
    assertThatThrownBy(()->api.propose(req)).isInstanceOf(IllegalArgumentException.class);
  }
}
