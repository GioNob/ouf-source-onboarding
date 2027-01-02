package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpHeaders;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistExchangeTest {
  private final ObjectNode vectors=parse(Files.readAllBytes(Path.of("contracts","ouf.codelist-exchange.v1","vectors.json")));
  CodelistExchangeTest() throws Exception {}

  private ObjectNode body(String name,String direction) {
    return vectors.required(name).required(direction).required("body").deepCopy();
  }

  @Test void correctionOfAnyFieldCanRefreshFirstLotProofWithoutChangingItsRule() {
    var model=body("CHECK_I","request").withObject("/evidence/model");
    for (var leaf:model.at("/plan/leaves")) {
      var input=JSON.createObjectNode().put("kind","UNKNOWN").put("source","THS").put("question","Verificare il campo?");
      input.putArray("fields").add(leaf.get("field"));
      var revision=RowDraft.correct(model,-1,"Richiedo una verifica",UUID.randomUUID(),input);
      var code=revision.withObject("/plan/leaves/1/codelist");
      code.put("evidenceRef","urn:ouf:test:new");
      code.withObject("/verification").put("receiptHash",hash(revision));
      RowModel.checkChange(revision,model);
      code.withObject("/rule").set("ruleVersion",revision.required("revision"));
      code.put("ruleHash",hash(code.get("rule")));
      RowModel.checkChange(revision,model);
      code.withObject("/rule").put("branchIri","urn:test:other-branch");
      assertThrows(IllegalArgumentException.class,()->RowModel.checkChange(revision,model));
    }
  }

  @Test void thsCorrectionChecksHumanAndOriginalDelegationOnEveryRead() {
    var model=body("CHECK_I","request").withObject("/evidence/model");
    var pin=body("PIN_CSV","response");
    var tenant=model.get("tenant").asText();
    var scope=new RowModelArchive.Scope(UUID.randomUUID(),UUID.randomUUID());
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("reviewer",tenant,
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(RowModelService.REVIEW));
    var rule=pin.deepCopy().put("contract",RowV2.CONTRACT).put("pinVersion",1);
    var material=rule.deepCopy().put("state","VERIFICATO_SU_SCHEMA").put("lotEpoch","test")
        .put("ruleHash",hash(rule)).put("profileHash",hash(model.get("source"))).put("batchId","b".repeat(64));
    material.set("source",model.get("source"));
    material.set("model",model);
    var event=new RowModelArchive.Event(3,UUID.randomUUID(),Instant.now(),"",material,"author","acr");
    var conversation=mock(SourceApiConversation.class);
    var archive=mock(RowModelArchive.class);
    var semantic=mock(RowSemantic.class);
    var drafts=mock(RowDraft.class);
    var service=spy(new RowModelService(conversation,null,archive,null,semantic,drafts,true,Duration.ofMinutes(15),"verifier"));
    service.v2Enabled=true;
    doReturn(event).when(service).card(actor,scope);
    when(archive.read(tenant,scope,null)).thenReturn(event);
    when(conversation.current(scope.practiceRef())).thenReturn(Optional.of(Map.of(
        "profile_id",event.profileId(),"source_id",event.sourceId())));
    when(semantic.codesEnabled()).thenReturn(true);
    when(semantic.catalog(tenant)).thenReturn(new RowSemantic.Release(pin.get("catalog"),pin.get("generation")));
    when(drafts.profile(eq(tenant),any(),any())).thenReturn(rule);
    // Exercise the real decision callback at the boundary of the first-lot reader.
    try (var review=mockStatic(RowReview.class);var codes=mockStatic(CodelistPractice.class,call->{
      if (!call.getMethod().getName().equals("verify")) return call.callRealMethod();
      var authorize=call.getArgument(7,Runnable.class);
      authorize.run();
      authorize.run();
      throw new IllegalStateException("before transport");
    })) {
      var pending=material.deepCopy();
      pending.set("pending",RowDraft.basis(model));
      review.when(()->RowReview.decide(any(),anyString(),anyString(),any(),any())).thenReturn(pending);
      var failure=assertThrows(IllegalStateException.class,()->service.decide(actor,scope,3,event.configurationHash(),
          "changes","Verificare il vocabolario",Map.of("fields",List.of("titolo"))));
      assertEquals("before transport",failure.getMessage());
      verify(archive,never()).mandate(eq(actor),anyString(),any());
      verify(archive,atLeast(2)).requireDelegation(tenant,scope);
      verify(conversation,atLeast(2)).require(actor,RowModelService.REVIEW,"source",event.sourceId(),"COMMAND");
    }
  }

  @Test void unknownReadOutcomeCanBeProbed() {
    // Only the local reservation can establish this cause.
    String unknown="SOURCE_OUTCOME_UNKNOWN";
    assertFalse(new SourceApiFetchPort.Failure(unknown,null).transientFailure());
    var headers=HttpHeaders.of(Map.of("OUF-Ready-Profile",List.of(CodelistPractice.PROFILE),
        "OUF-Ready-Scope",List.of("verify"),"OUF-Ready-Cause",List.of(unknown),
        "OUF-Ready-Epoch",List.of("2")),(k,v)->true);
    assertEquals(2,RowSemantic.readyEpoch(headers,"verify",unknown));
    assertEquals(0,RowSemantic.readyEpoch(headers,"verify","SOURCE_UNAVAILABLE"));
  }

  @Test void verifyPreservesPressureAndRetryAfter() throws Exception {
    var gateway=new RowSemantic(null,"catalog","assess","","t");
    var client=mock(java.net.http.HttpClient.class);
    var uri=java.net.URI.create("https://semantic.invalid/verify");
    var q=java.net.http.HttpRequest.newBuilder(uri).build();
    var answer=mock(java.net.http.HttpResponse.class);
    when(client.send(eq(q),any())).thenReturn(answer);
    when(answer.body()).thenReturn(java.io.InputStream.nullInputStream());
    when(answer.statusCode()).thenReturn(429);
    when(answer.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of("172800")),(k,v)->true));
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"http",client);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"codes",true);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"v2",true);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"codelistUrl",uri.toString());
    var failure=assertThrows(SourceApiFetchPort.Failure.class,()->
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(gateway,"send",q,false,false));
    assertEquals("SOURCE_RATE_LIMITED",failure.code());
    assertEquals(Duration.ofDays(2),failure.retryAfter());
  }

  @Test void preliminaryRequestsUseBodyKeyOnlyForFirstLot() throws Exception {
    for (String name:List.of("FIRST_LOT","VERIFY","VERIFY_PAGE","VERIFY_FINAL")) {
      var body=body(name,"request");
      var q=vectors.get(name).get("request");
      var request=RowSemantic.request(new java.net.URI("https","gateway",q.get("path").asText(),null),"test",body,
          name.equals("FIRST_LOT")?"ingestion":"semantic",true,name.equals("FIRST_LOT")?"ouf.ingestion.codelist.first-lot":RowSemantic.ASSESS);
      assertEquals(q.at("/headers/Idempotency-Key").textValue(),request.headers().firstValue("Idempotency-Key").orElse(null));
    }
    var empty=HttpHeaders.of(Map.of(),(k,v)->true);
    var delayed=HttpHeaders.of(Map.of("Retry-After",List.of("73")),(k,v)->true);
    for (int status:List.of(202,401,403,429,500,503)) {
      var failure=assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.exchangeStatus(status,delayed));
      assertEquals(status==429?"SOURCE_RATE_LIMITED":"SOURCE_UNAVAILABLE",failure.code());
      assertTrue(failure.transientFailure());
      assertEquals(Duration.ofSeconds(73),failure.retryAfter());
    }
    for (int status:List.of(202,204,400,409,422))
      assertFalse(assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.exchangeStatus(status,empty)).transientFailure());
    RowSemantic.exchangeStatus(200,empty);
  }

  @Test void flatFirstLotBindsEachFieldToTheSameSnapshot() {
    var expected=body("FIRST_LOT","request");
    var pin=body("PIN_API","response");
    var profile=pin.deepCopy();
    profile.remove(List.of("evidenceHashes","practiceState"));
    var context=body("FIRST_LOT","response").withObject("/evidence");
    context.remove(List.of("observations","evidenceRef","lotRef","inputHash","basis","epoch"));
    String epoch=expected.get("epoch").asText();
    var proposal=expected.get("proposal");
    String operation=hash(JSON.createArrayNode().add(context).add(proposal).add(epoch));
    var until=Instant.now().plusSeconds(120);
    expected.put("expiresAt",until.toString());
    var api=new CodelistFirstLot.Authority("a".repeat(64),profile,pin.get("catalog"),pin.get("generation"),
        expected.get("collection").asText(),expected.get("fieldsSha256").asText(),until,java.util.UUID.randomUUID(),1);
    var checkpoint=mock(CodelistCheckpoint.class);
    when(checkpoint.reserve(any(),any(),eq(api))).thenAnswer(call->{
      assertEquals(profile,call.getArgument(1,ObjectNode.class));
      return call.getArgument(0,ObjectNode.class).put("operationId",operation).put("expiresAt",until.toString());
    });
    var gateway=mock(RowSemantic.class);
    when(gateway.firstLot(eq("t1"),any())).thenAnswer(call->{
      assertEquals(expected,call.getArgument(1,ObjectNode.class));
      return body("FIRST_LOT","response").put("requestHash",hash(expected));
    });
    var evidence=CodelistFirstLot.read(gateway,context,proposal,expected,epoch,checkpoint,api);
    assertEquals(body("VERIFY","request").get("evidence"),evidence);
  }

  @Test void installedV1PreflightIsStillValidWithAdmissionDisabled() {
    var worker=new RowCsvExecution(null,null,Optional.empty(),null,null,null,null,null,null);
    var check=body("CHECK_I","request");
    var facts=body("PREFLIGHT","request");
    org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"verifyPreflight",check,facts);
  }

  @Test void aNewCsvAfterDay90AndDay365HasItsOwnFinitePreflight() {
    var template=body("PREFLIGHT","request");
    var profile=new RowPeriodicGrant.Profile(template.get("onboardingClient").asText(),
        template.get("gatewayCertificateSha256").asText(),RowCsvGrant.CONTENT,null);
    var start=Instant.parse("2026-01-01T00:00:00Z");
    for(int days:new int[]{91,366}) {
      var now=start.plusSeconds(86400L*days);
      var p=RowCsvGrant.preflight(body("CHECK_I","request"),profile,now);
      assertEquals(now.plusSeconds(86400).toString(),p.path("expiresAt").asText());
      assertEquals(p.get("expiresAt"),p.get("attestationExpiresAt"));
      var shortProfile=new RowPeriodicGrant.Profile(profile.onboardingClient(),profile.gatewayCertificateSha256(),
          profile.fetchScope(),now.plusSeconds(45));
      assertEquals(now.plusSeconds(45).toString(),
          RowCsvGrant.preflight(body("CHECK_I","request"),shortProfile,now).path("expiresAt").asText());
    }
  }

  @Test void csvCheckRecomputesBothBindingsAndPreflight() {
    var check=body("CHECK_I","request");
    var expected=body("PREFLIGHT","request");
    assertEquals(check,body("CHECK_U","request"));
    RowModel.validate(check.at("/evidence/model"),check.at("/evidence/manifest"));
    RowSchema.csvBundle(check.required("mapping"),false);
    ObjectNode extended=check.required("mapping").deepCopy();
    extended.put("openLinksV1",true);
    assertThrows(IllegalArgumentException.class,()->RowSchema.Codes.BUNDLE.verify(extended));
    var fullHash=hash(extended);
    RowSchema.csvBundle(extended,false);
    assertEquals(fullHash,hash(extended));
    assertThrows(IllegalArgumentException.class,()->RowSchema.csvBundle(extended.put("unexpected",true),false));
    var profile=new RowPeriodicGrant.Profile(expected.get("onboardingClient").asText(),
        expected.get("gatewayCertificateSha256").asText(),RowCsvGrant.CONTENT,Instant.parse(expected.get("expiresAt").asText()));
    assertEquals(expected,RowCsvGrant.preflight(check,profile,profile.policyUntil().minusSeconds(60)));
    assertEquals(hash(expected),body("PREFLIGHT","response").get("preflightHash").asText());
    var proofs=JSON.createArrayNode().add(body("CHECK_I","response")).add(body("CHECK_U","response"));
    for (var proof:proofs) ((ObjectNode)proof).put("expiresAt",Instant.now().plusSeconds(120).toString());
    RowGateway.verify(proofs,check.get("mapping"));
    ((ObjectNode)proofs.get(0)).remove("extensions");
    assertThrows(IllegalArgumentException.class,()->RowGateway.verify(proofs,check.get("mapping")));
  }

  @Test void csvEvidenceAndBoundSummaryRoundTrip() {
    var basis=body("PROPOSE","request").at("/Arguments/basis");
    assertEquals(hash(basis),body("SUMMARY","response").get("basisHash").asText());
    var model=body("CHECK_I","request").at("/evidence/model");
    ObjectNode legacy=basis.get("source").deepCopy();
    assertEquals(model.at("/source/observed/rowCount"),legacy.at("/observed/rowCount"));
    ObjectNode counts=model.at("/source/observed/columns").deepCopy();
    counts.forEach(column->((ObjectNode)column).remove("frequenciesHash"));
    assertEquals(counts,legacy.at("/observed/columns"));
    legacy.remove("observed");
    legacy.at("/projection/columns").forEach(column->((ObjectNode)column).remove("nullable"));
    legacy.put("schemaHash","sha256:38197c4bfbd72e0384e2e45a1f7e272421bd0b8946cde4d19f6de6fb1647c9ee");
    legacy.withObject("/unitProfileRef").put("schemaHash","sha256:50e545c516cb65099a6a1a3572bfb53989b72c3847444c2f1565c325af929663");
    assertEquals(legacy,CodelistChatProjection.source(model.get("source")));
    var reply=body("VERIFY_FINAL","response");
    var request=body("VERIFY_FINAL","request");
    var page=body("VERIFY_PAGE","request");
    ObjectNode evidence=request.get("context").deepCopy();
    evidence.set("observations",page.get("observations"));
    assertEquals(hash(evidence),request.required("evidenceHash").asText());
    assertEquals(CodelistCheckpoint.attestation(request.get("proposal"),hash(evidence)),
        body("PIN_CSV","response").at("/evidenceHashes/0").asText());
    assertEquals(reply.get("candidate"),CodelistPractice.candidate(request.get("proposal"),evidence,
        reply.get("receipt"),reply.at("/candidate/rule")));
    assertEquals(body("SUMMARY","response").at("/codelistSummaries/0"),CodelistEvidence.summary(reply.get("receipt")));
    assertFalse(body("SUMMARY","response").has("model"));
  }

  @Test void abstentionDisclosesOnlyTheKnownFieldAndCounts() {
    var evidence=body("VERIFY_ABSTAIN","request").get("evidence");
    var reply=body("VERIFY_ABSTAIN","response");
    var summary=reply.withObject("/summary");
    assertEquals(summary,CodelistEvidence.coverage(evidence,summary));
    summary.put("original","forbidden");
    assertThrows(IllegalArgumentException.class,()->CodelistEvidence.coverage(evidence,summary));
    summary.remove("original");
    summary.withObject("/rows").put("total",42);
    assertThrows(IllegalArgumentException.class,()->CodelistEvidence.coverage(evidence,summary));
  }

  @Test void csvCorrectionUsesTheFirstExecutableBasis() {
    var pin=body("PIN_CSV","response");
    var model=body("CHECK_I","request").withObject("/evidence/model");
    ObjectNode first=vectors.at("/PROPOSE/history/firstProposal/basis").deepCopy();
    first.set("source",model.required("source"));
    var id=UUID.fromString(first.get("analysisId").asText());
    var prior=RowDraft.first(id,pin,model.get("source"),first,null);
    var corrected=RowDraft.basis(model);
    assertEquals(corrected,RowDraft.first(id,pin,model.get("source"),corrected,prior));
  }

  @Test void invalidSecondFieldStopsBeforeTheFirstCheckpoint() {
    var gateway=mock(RowSemantic.class);
    when(gateway.codesEnabled()).thenReturn(true);
    var pin=body("PIN_CSV","response");
    var basis=body("PROPOSE","request").withObject("/Arguments/basis");
    basis.set("source",body("CHECK_I","request").at("/evidence/model/source"));
    var leaves=(com.fasterxml.jackson.databind.node.ArrayNode)basis.at("/plan/leaves");
    var invalid=(ObjectNode)leaves.remove(0);
    invalid.set("codelist",leaves.get(0).get("codelist"));
    leaves.add(invalid);
    var failure=assertThrows(IllegalArgumentException.class,()->CodelistPractice.verifyCsv(basis,
        UUID.fromString(pin.get("practiceRef").asText()),1,pin.get("generation"),
        JSON.createObjectNode(),"2026-03-01",gateway,()->{},null));
    assertEquals("CODELIST_PIN",failure.getMessage());
    verify(gateway,never()).checkpoint(any(),any(),anyBoolean(),any());
  }

  @Test void verifyCsvUsesSevenFieldsAndAcceptsOnlyBoundResults() {
    var gateway=mock(RowSemantic.class);
    when(gateway.codesEnabled()).thenReturn(true);
    when(gateway.checkpoint(any(),any(),eq(false),any())).thenReturn(mock(CodelistCheckpoint.class));
    var input=body("PROPOSE","request").at("/Arguments/basis");
    var pin=body("PIN_CSV","response");
    ObjectNode basis=input.deepCopy();
    basis.set("source",body("CHECK_I","request").at("/evidence/model/source"));
    var columns=JSON.createObjectNode();
    columns.putArray("titolo").add("X-A").add("X-B");
    var expected=body("VERIFY_FINAL","request");
    var evidence=(ObjectNode)expected.remove("context");
    evidence.set("observations",body("VERIFY_PAGE","request").required("observations"));
    expected.remove(List.of("evidenceHash","observationCount"));
    expected.set("evidence",evidence);
    var answer=body("VERIFY_FINAL","response");
    when(gateway.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
      ObjectNode actual=call.getArgument(1);
      assertEquals(7,actual.size());
      assertEquals(canonical(expected),canonical(actual));
      assertEquals(hash(actual.get("evidence")),answer.at("/receipt/evidenceHash").textValue());
      assertEquals(pin.at("/unitProfileRef/profileId"),actual.get("profileId"));
      return answer;
    });
    Runnable run=()->CodelistPractice.verifyCsv(basis,UUID.fromString(pin.get("practiceRef").asText()),1,pin.get("generation"),
        columns,"2026-03-01",gateway,()->{},null);
    var candidate=(ObjectNode)answer.required("candidate");
    var original=candidate.put("ruleHash",hash(columns));
    assertThrows(IllegalArgumentException.class,run::run);
    original.set("ruleHash",answer.at("/receipt/ruleHash"));
    run.run();
    assertEquals(candidate,basis.at("/plan/leaves/1/codelist"));
  }

  @Test void pageAndFinalKeepTheExactSelectorsAndEvidenceDigest() {
    for (String suffix:List.of("","_MIXED")) {
      var request=body("VERIFY_FINAL"+suffix,"request");
      var page=body("VERIFY_PAGE"+suffix,"request");
      ObjectNode evidence=request.get("context").deepCopy();
      evidence.set("observations",page.required("observations"));
      var inline=request.deepCopy();
      inline.remove(List.of("context","observationCount","evidenceHash"));
      inline.set("evidence",evidence);
      if (!suffix.isEmpty()) assertEquals(body("VERIFY_MIXED","request"),inline);
      var checkpoint=mock(CodelistCheckpoint.class);
      when(checkpoint.offset()).thenReturn(0,0,page.get("observations").size());
      var semantic=mock(RowSemantic.class);
      when(semantic.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
        assertEquals(canonical(page),canonical(call.getArgument(1,ObjectNode.class)));
        return body("VERIFY_PAGE"+suffix,"response");
      });
      CodelistEvidence.transfer(evidence.get("tenant").asText(),inline,evidence,hash(evidence),checkpoint,semantic,()->{});
      assertEquals(canonical(request),canonical(inline));
      verify(checkpoint).advance(evidence,hash(evidence),page.get("observations").size(),"VERIFYING");
    }
  }
}
