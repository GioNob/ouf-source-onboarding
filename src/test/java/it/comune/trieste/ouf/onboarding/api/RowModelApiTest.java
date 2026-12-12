package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RowModelApiTest {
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
}
