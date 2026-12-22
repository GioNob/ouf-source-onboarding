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

  @Test void preliminaryRequestsUseBodyKeyOnlyForFirstLot() throws Exception {
    for (String name:List.of("FIRST_LOT","VERIFY","VERIFY_PAGE","VERIFY_FINAL")) {
      var body=body(name,"request");
      var q=vectors.get(name).get("request");
      var request=RowSemantic.request(new java.net.URI("https","gateway",q.get("path").asText(),null),"test",body,
          name.equals("FIRST_LOT")?"ingestion":"semantic",true);
      assertEquals(q.at("/headers/Idempotency-Key").textValue(),request.headers().firstValue("Idempotency-Key").orElse(null));
    }
    var empty=HttpHeaders.of(Map.of(),(k,v)->true);
    var delayed=HttpHeaders.of(Map.of("Retry-After",List.of("73")),(k,v)->true);
    for (int status:List.of(202,429,503)) {
      var failure=assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.firstLotStatus(status,delayed));
      assertTrue(failure.transientFailure());
      assertEquals(Duration.ofSeconds(73),failure.retryAfter());
    }
    for (int status:List.of(202,204,400,403,409,422,500))
      assertFalse(assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.firstLotStatus(status,empty)).transientFailure());
    RowSemantic.firstLotStatus(200,empty);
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
        expected.get("collection").asText(),expected.get("fieldsSha256").asText(),until);
    var checkpoint=mock(CodelistCheckpoint.class);
    when(checkpoint.reserve(any(),any(),eq(profile),eq(api.batch()),eq(until))).thenAnswer(call->{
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

  @Test void csvCheckRecomputesBothBindingsAndPreflight() {
    var check=body("CHECK_I","request");
    var expected=body("PREFLIGHT","request");
    assertEquals(check,body("CHECK_U","request"));
    RowModel.validate(check.at("/evidence/model"),check.at("/evidence/manifest"));
    RowSchema.csvBundle(check.required("mapping"),false);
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
    assertEquals(basis.get("source"),CodelistChatProjection.source(model.get("source")));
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
    var answer=body("VERIFY_FINAL","response");
    when(gateway.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
      ObjectNode actual=call.getArgument(1);
      assertEquals(7,actual.size());
      assertEquals(hash(actual.get("evidence")),answer.at("/receipt/evidenceHash").textValue());
      assertEquals(pin.at("/unitProfileRef/profileId"),actual.get("profileId"));
      return answer;
    });
    Runnable run=()->CodelistPractice.verify(basis,UUID.fromString(pin.get("practiceRef").asText()),1,pin.get("generation"),
        columns,"2026-03-01",gateway,()->{});
    var candidate=(ObjectNode)answer.required("candidate");
    var original=candidate.put("ruleHash",hash(columns));
    assertThrows(IllegalArgumentException.class,run::run);
    original.set("ruleHash",answer.at("/receipt/ruleHash"));
    run.run();
    assertEquals(candidate,basis.at("/plan/leaves/1/codelist"));
  }
}
