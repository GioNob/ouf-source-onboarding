package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import org.junit.jupiter.api.Test;

class CodelistV3Test {
  private static final Path ROOT=Path.of("contracts/ouf.codelist.v3");

  @Test void contract() throws Exception {
    var service=new CodelistV3();
    var index=parse(Files.readAllBytes(ROOT.resolve("index.json")));
    try (var files=Files.list(ROOT.resolve("vectors"))) {
      for (var file:files.sorted().toList()) {
        var vector=parse(Files.readAllBytes(file));
        var resolver=service.verify(index.get("manifest"),index.get("pages"),vector.get("published"),
            vector.get("receipt"),vector.get("evidence"));
        for (var c:vector.get("cases")) {
          var actual=resolver.resolve(c.get("input"));
          RowSchema.CodesV3.V3.part("value",actual);
          assertEquals(c.get("expected"),actual,file.getFileName()+" "+c.get("id"));
        }
        for (var negative:vector.get("reject")) {
          var changed=vector.deepCopy();
          String path=negative.get("path").asText();
          int cut=path.lastIndexOf('/');
          ((ObjectNode)changed.at(path.substring(0,cut))).set(path.substring(cut+1),negative.get("set"));
          var ex=assertThrows(IllegalArgumentException.class,()->service.verify(index.get("manifest"),index.get("pages"),
              changed.get("published"),changed.get("receipt"),changed.get("evidence")));
          assertEquals(negative.get("error").asText(),ex.getMessage().startsWith("$")?"SCHEMA":ex.getMessage());
        }
      }
    }
  }

  /** Written by Semantic: cells beyond the search limits beside ordinary ones, with every expected value. */
  @Test void longCellsHaveTheSameOutcomeAsInTheOtherModules() throws Exception {
    var sample=parse(Files.readAllBytes(Path.of("src/test/resources/codelist-v3-long-cells.json")));
    var resolver=new CodelistV3().verify(sample.get("manifest"),sample.get("pages"),sample.get("published"),
        sample.get("receipt"),sample.get("evidence"));
    for (var c:sample.get("cases")) assertEquals(canonical(c.get("expected")),canonical(resolver.resolve(c.get("input"))));
  }

  /** The evidence cannot carry these originals: the column goes on and no part of them ever matches. */
  @Test void originalsBeyondTheContractStayInTheSampleWithoutMatching() throws Exception {
    var sample=parse(Files.readAllBytes(Path.of("src/test/resources/codelist-v3-long-cells.json")));
    var rule=sample.at("/published/rule");
    var proposal=CodelistCsvV2Test.proposal(rule).put("contract","ouf.codelist.proposal.v3");
    while (proposal.withArray("fields").size()>1) proposal.withArray("fields").remove(1);
    String field=rule.get("field").asText(),blank=" ".repeat(5000);
    var columns=JSON.createObjectNode();
    var cells=columns.putArray(field).add("rosso").add("blu");
    for (String cell:java.util.List.of("rosso"+blank,blank+"rosso","rosso"+blank+"blu"+blank,"rosso"+"-".repeat(4100),
        "rosso ".repeat(1000),"w".repeat(4097),"\u00bd".repeat(4097),"\ud835\udc00".repeat(4097),"CODICE1"+"\u0301".repeat(4097),"rosso"+blank))
      cells.add(cell);
    ObjectNode context=sample.at("/evidence/context").deepCopy();
    var evidence=CodelistCsvV2.collect(context,proposal,columns,cells.size());
    var resolver=new CodelistV3().verify(sample.get("manifest"),sample.get("pages"),sample.get("published"),
        sample.get("receipt"),sample.get("evidence"));
    int rows=0,matched=0;
    for (var o:evidence.get("observations")) {
      var value=resolver.resolve(o.get("input"));
      assertNotEquals("FIELD_MISSING",value.get("reason").asText());
      rows+=o.get("frequency").asInt();
      if ("POSITIVE".equals(value.get("class").asText())) matched+=o.get("frequency").asInt();
    }
    assertEquals(cells.size(),rows);
    assertEquals(2,matched);
  }

  @Test void stagesAndFlags() throws Exception {
    for (var row:JSON.readTree(ROOT.resolve("negotiation.json").toFile())) {
      var message=row.get("message");
      Runnable check=()->CodelistProfiles.negotiate(CodelistProfiles.Stage.valueOf(message.get("stage").asText()),
          message,row.get("pinned").asText(),row.get("supportsV2").asBoolean(),row.get("supportsV3").asBoolean());
      if (row.get("expected").asText().equals("ACCEPT")) check.run();
      else assertEquals(row.get("expected").asText(),assertThrows(IllegalArgumentException.class,check::run).getMessage());
    }
    var message=JSON.createObjectNode().put("sourceCurrent",true);
    message.putArray("extensions").add(CodelistProfiles.V3);
    var semantic=new RowSemantic(null,"","","","test");
    for (String flag:new String[]{"v2","joint"})
      org.springframework.test.util.ReflectionTestUtils.setField(semantic,flag,true);
    assertFalse(CodelistProfiles.enabled(semantic,message));
    assertThrows(IllegalArgumentException.class,()->semantic.thirdCatalog("test",false,false));
    org.springframework.test.util.ReflectionTestUtils.setField(semantic,"third",true);
    assertTrue(CodelistProfiles.enabled(semantic,message));
    assertEquals(message,CodelistCsvV2.selection(message,true));
    message.withArray("extensions").add(CodelistProfiles.V2);
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.selection(message,true));
  }

  @Test void onlyTransientStatusesWaitAndRetryAfterIsRespected() {
    var headers=java.net.http.HttpHeaders.of(java.util.Map.of("Retry-After",java.util.List.of("7200")),(k,v)->true);
    var empty=java.net.http.HttpHeaders.of(java.util.Map.of(),(k,v)->true);
    assertEquals(java.time.Duration.ZERO,RowCsvPractice.retryDelay(
        assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.thirdStatus(429,empty))));
    for (int code:new int[]{404,408,425,429,500,502,503,504,599}) {
      var error=assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.thirdStatus(code,headers));
      assertTrue(error.transientFailure());
      assertEquals(java.time.Duration.ofHours(2),RowCsvPractice.retryDelay(error));
      assertFalse(RowRetry.definitive(error));
    }
    for (int code:new int[]{401,403}) {
      var error=assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.thirdStatus(code,headers));
      assertEquals("SOURCE_ADMISSION_DENIED",error.code());
      assertEquals(java.time.Duration.ofHours(2),RowCsvPractice.retryDelay(error));
      assertFalse(RowRetry.definitive(error));
    }
    for (int code:new int[]{400,409,410,422})
      assertTrue(RowRetry.definitive(assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.thirdStatus(code,headers))));
    // An unreadable or repeated hint is no hint, and an absurd one is a day. It cannot stop the service.
    for (var hint:java.util.List.of(java.util.List.of("soon"),java.util.List.of("5","6"),java.util.List.of("-3"),
        java.util.List.of("99999999999999999999"),java.util.List.of("31536000000"))) {
      var broken=java.net.http.HttpHeaders.of(java.util.Map.of("Retry-After",hint),(k,v)->true);
      var error=assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.thirdStatus(503,broken));
      assertTrue(error.transientFailure());
      assertEquals(java.time.Duration.ofDays(hint.getFirst().length()>10?1:0),RowCsvPractice.retryDelay(error));
    }
  }

  @Test void emptyTruncatedOrUnprotectedRepliesAreAnOutage() throws Exception {
    var gateway=new RowSemantic(null,"https://semantic.invalid/catalog","https://semantic.invalid/assess","","tenant");
    var client=mock(java.net.http.HttpClient.class);
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"http",client);
    var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://semantic.invalid/catalog"))
        .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build();
    for (String body:java.util.List.of("","{\"catalog\":")) {
      var answer=mock(java.net.http.HttpResponse.class);
      when(answer.statusCode()).thenReturn(200);
      when(answer.sslSession()).thenReturn(java.util.Optional.empty());
      when(answer.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(),(k,v)->true));
      when(answer.body()).thenReturn(new java.io.ByteArrayInputStream(body.getBytes()));
      doReturn(answer).when(client).send(any(),any());
      var error=assertThrows(SourceApiFetchPort.Failure.class,()->org.springframework.test.util.ReflectionTestUtils
          .invokeMethod(gateway,"send",request,false,false,true,true));
      assertTrue(error.transientFailure());
    }
    doThrow(new javax.net.ssl.SSLHandshakeException("reset")).when(client).send(any(),any());
    assertTrue(assertThrows(SourceApiFetchPort.Failure.class,()->org.springframework.test.util.ReflectionTestUtils
        .invokeMethod(gateway,"send",request,false,false,true,true)).transientFailure());
  }

  @Test void restartKeepsRetryAfterAndAutomaticallyReopensAfterThreshold() {
    var db=mock(org.springframework.jdbc.core.simple.JdbcClient.class);
    var statement=mock(org.springframework.jdbc.core.simple.JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    var clock=mock(org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec.class);
    when(statement.query(java.sql.Timestamp.class)).thenReturn(clock);
    var strings=mock(org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec.class);
    when(statement.query(String.class)).thenReturn(strings);
    when(strings.single()).thenReturn("csv-assessment-v3");
    var start=java.time.Instant.parse("2026-01-01T00:00:00Z");
    var row=new java.util.HashMap<String,Object>();
    row.put("binding_ref","csv-assessment-v3");
    row.put("generation",1L);
    row.put("incident_id",java.util.UUID.randomUUID());
    row.put("deadline",java.sql.Timestamp.from(start.plusSeconds(86400)));
    row.put("retry_at",java.sql.Timestamp.from(start.plusSeconds(7200)));
    row.put("maximum_attempts",128);
    row.put("attempts",1);
    row.put("paused",false);
    java.util.function.LongFunction<SourceApiRecovery.Lease> restart=seconds->{
      when(clock.single()).thenReturn(java.sql.Timestamp.from(start.plusSeconds(seconds)));
      var service=new SourceApiRecovery(db,null,null);
      service.probe("tenant","csv-assessment-v3",(key,cause)->fail("exhausted"));
      return org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"reserve",row);
    };
    assertEquals(3600L,restart.apply(3600).failure().properties().get("retryAfter"));
    assertNull(restart.apply(7201).failure());
    var next=new java.util.HashMap<>(row);
    next.put("generation",2L);
    next.put("attempts",0);
    next.put("deadline",java.sql.Timestamp.from(start.plusSeconds(180000)));
    var result=mock(org.springframework.jdbc.core.simple.JdbcClient.ResultQuerySpec.class);
    when(statement.query()).thenReturn(result);
    when(result.singleRow()).thenReturn(next);
    assertNull(restart.apply(86401).failure());
    row.put("attempts",128);
    assertNull(restart.apply(7300).failure());
    row.put("paused",true);
    row.put("last_code","SOURCE_RATE_LIMITED");
    row.put("retry_at",java.sql.Timestamp.from(start.plusSeconds(90000)));
    assertEquals(3000L,restart.apply(87000).failure().properties().get("retryAfter"));
    assertNull(restart.apply(90001).failure());
    verify(db,times(3)).sql(contains("generation=generation+1"));
    verify(db,times(2)).sql(contains("insert into ouf_onboarding.api_fetch_incident"));
  }

  @Test void exchangeSummary() throws Exception {
    var cases=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v3/vectors.json")));
    for (String name:java.util.List.of("VERIFY","VERIFY_MIXED","VERIFY_FINAL")) {
      var reply=cases.get(name).at("/response/body");
      assertEquals(reply.get("summary"),CodelistEvidence.summary(reply.get("receipt")));
    }
    var request=cases.at("/VERIFY_ABSTAIN/request/body");
    for (var body:java.util.List.of(cases.at("/VERIFY_ABSTAIN/response/body"),cases.at("/VERIFY_ABSTAIN/history/withReceipt"))) {
      ObjectNode reply=body.deepCopy();
      reply.withObject("/summary").put("explanation","PRIVATE").put("meaning","PRIVATE").put("route","PRIVATE");
      var refusal=assertThrows(CodelistPractice.Abstention.class,
          ()->CodelistCsvV2.response(request.get("proposal"),request.get("evidence"),reply));
      assertEquals(body.get("summary"),refusal.summary);
    }
    var pending=CodelistCsvV2.pending(request.get("proposal"),"LIMIT").summary;
    assertEquals("UNVERIFIED",pending.path("status").asText());
    assertEquals("LIMIT",pending.path("reason").asText());
    for (String key:java.util.List.of("rows","distinct")) assertEquals(5,pending.path(key).size());
  }

  @Test void inconsistentCountsCannotReachReview() throws Exception {
    var receipt=parse(Files.readAllBytes(ROOT.resolve("vectors/04-label.json"))).withObject("/receipt");
    var summary=CodelistEvidence.summary(receipt);
    assertTrue(summary.at("/rows/doubt").asInt()>0);
    assertTrue(summary.at("/rows/negative").asInt()>0);
    assertTrue(summary.at("/rows/positive").asInt()>0);
    assertFalse(summary.has("originals"));
    for (String k:java.util.List.of("route","meaning","explanation")) assertTrue(summary.path(k).isTextual());
    receipt.withObject("/rows").put("doubt",0);
    assertThrows(IllegalArgumentException.class,()->CodelistEvidence.summary(receipt));
  }
}
