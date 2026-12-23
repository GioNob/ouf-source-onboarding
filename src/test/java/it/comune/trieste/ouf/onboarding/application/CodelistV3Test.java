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
    for (int code:new int[]{408,425,429,500,502,503,504}) {
      var error=assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.thirdStatus(code,headers));
      assertTrue(error.transientFailure());
      assertEquals(java.time.Duration.ofHours(2),RowCsvPractice.retryDelay(error));
      assertFalse(RowRetry.definitive(error));
    }
    for (int code:new int[]{401,403,409,410,422,599})
      assertFalse(assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.thirdStatus(code,headers)).transientFailure());
  }

  @Test void restartUsesTheSameDeadlineAndCannotReopenExhaustedWork() {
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
      service.probe("tenant","csv-assessment-v3",(key,cause,catalog)->fail("exhausted"));
      return org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"reserve",row);
    };
    assertEquals(3600L,restart.apply(3600).failure().properties().get("retryAfter"));
    assertNull(restart.apply(7201).failure());
    assertEquals("ONB_API_FETCH_PAUSED",restart.apply(86401).failure().code());
    row.put("attempts",128);
    assertEquals("ONB_API_FETCH_PAUSED",restart.apply(7300).failure().code());
    row.put("paused",true);
    assertEquals("ONB_API_FETCH_PAUSED",restart.apply(90000).failure().code());
    verify(db,times(1)).sql(contains("attempts=attempts+1"));
    verify(db,never()).sql(contains("generation=generation+1"));
  }

  @Test void inconsistentCountsCannotReachReview() throws Exception {
    var receipt=parse(Files.readAllBytes(ROOT.resolve("vectors/04-label.json"))).withObject("/receipt");
    var summary=CodelistEvidence.summary(receipt);
    assertTrue(summary.at("/rows/doubt").asInt()>0);
    assertTrue(summary.at("/rows/negative").asInt()>0);
    assertTrue(summary.at("/rows/positive").asInt()>0);
    assertFalse(summary.has("originals"));
    receipt.withObject("/rows").put("doubt",0);
    assertThrows(IllegalArgumentException.class,()->CodelistEvidence.summary(receipt));
  }
}
