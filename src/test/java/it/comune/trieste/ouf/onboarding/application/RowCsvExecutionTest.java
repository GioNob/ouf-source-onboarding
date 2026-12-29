package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

class RowCsvExecutionTest {
  @Test void installationWaitKeepsItsAdministrativeReason() {
    var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.class,org.mockito.Mockito.RETURNS_DEEP_STUBS);
    var worker=new RowCsvExecution(db,null,Optional.empty(),null,null,null,null,null,null);
    var facts=JSON.createObjectNode();
    facts.putObject("scope").put("bundleRef","ref");
    var query=db.sql(org.mockito.Mockito.anyString()).param("ref","ref").query(String.class);
    for (String reason:List.of("CONFIGURATION","ACCESS","PAUSED")) {
      org.mockito.Mockito.when(query.optional()).thenReturn(Optional.of(reason));
      var wait=catchThrowableOfType(RuntimeException.class,()->
          org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"acknowledged",facts));
      assertThat(RowRetry.reason(wait)).isEqualTo(reason.equals("PAUSED")?"PENDING":reason);
      assertThat(RowRetry.closes(wait)).isFalse();
    }
  }
  @Test void disabledCsvVersionCannotBlockInstallation() throws Exception {
    var key=new RowControlGateway.Key("t","s","ONBOARDING","UDP","INSTALL");
    for (String extension:List.of(CodelistProfiles.V2,CodelistProfiles.V3)) {
      var payload=JSON.createObjectNode();
      payload.putObject("candidate").putObject("publication").putArray("extensions").add(extension);
      var body=new java.io.ByteArrayInputStream(JSON.writeValueAsBytes(Map.of("code","CSV_VERSION_DISABLED")));
      var failure=catchThrowableOfType(RuntimeException.class,()->
          RowControlGateway.checkCsvResponse(key,payload,422,List.of("120"),List.of(),body));
      assertThat(RowRetry.definitive(failure)).isFalse();
      assertThat(RowRetry.reason(failure)).isEqualTo("CONFIGURATION");
      assertThat(RowCsvPractice.retryDelay(failure)).hasSeconds(120);
    }
  }
  @Test void bothOwnersCanReportAStaleComparison() throws Exception {
    var key=new RowControlGateway.Key("t","s","ONBOARDING","INGESTION_RUNTIME","CHECK");
    var failure=RowControlGateway.csvRefusal(key,409,List.of(),List.of(),
        new java.io.ByteArrayInputStream(JSON.writeValueAsBytes(Map.of("code","CSV_BASE_CHANGED"))));
    assertThat(failure).isInstanceOf(RowRetry.Definitive.class).hasMessage(RowCsvExecution.BASE_CHANGED);
  }

  @Test void unreadableAnswerDoesNotHideMissingPermission() throws Exception {
    for (boolean reverse:List.of(false,true)) {
      var unreadable=new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null);
      var denied=udp("CHECK",403,"UNKNOWN");
      var both=reverse?RowBothChecks.both(denied,unreadable):RowBothChecks.both(unreadable,denied);
      assertThat(RowRetry.reason(both)).isEqualTo("ACCESS");
      assertThat(RowCsvPractice.retryDelay(both)).hasSeconds(90);
    }
  }

  @Test void administrativeWaitReachesAFixedStepAndHonoursLongerHints() throws Exception {
    var late=java.time.Duration.ofHours(30);
    for(var failure:List.of(udp("HEAD",413,"UNKNOWN"),udp("CHECK",403,"UNKNOWN")))
      assertThat(RowRetry.executionDelay(128,failure,late)).isEqualTo(900);
    var denied=new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",java.time.Duration.ofHours(1));
    assertThat(RowRetry.executionDelay(129,denied,late)).isEqualTo(3600);
  }

  @Test void lotPermissionIsStillVisibleWhilePromoting() {
    var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.class,org.mockito.Mockito.RETURNS_DEEP_STUBS);
    var channel=org.mockito.Mockito.mock(RowControlGateway.class);
    var worker=new RowCsvExecution(db,null,Optional.of(channel),null,null,null,null,null,null);
    var id=UUID.randomUUID();
    var row=new HashMap<String,Object>();
    row.put("phase","PROMOTING");
    row.put("started_at",java.sql.Timestamp.from(java.time.Instant.now()));
    row.put("routes_binding","routes");
    row.put("receipt_id",UUID.randomUUID());
    var now=java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    var wait=JSON.createObjectNode().put("state","WAITING").put("reason","ACCESS")
        .put("since",now.minusSeconds(720).toString()).put("nextAttemptAt",now.toString());
    row.put("lot_notice",canonical(wait));
    org.mockito.Mockito.when(channel.csvProfile(null,"s")).thenReturn(new RowControlGateway.PreflightRoute(null,"routes",null));
    var query=db.sql(org.mockito.Mockito.anyString()).param("p",id);
    org.mockito.Mockito.when(query.query().listOfRows()).thenReturn(List.of(row));
    var closure=query.param("passing",RowCsvExecution.PASSING)
        .query(org.mockito.Mockito.any(org.springframework.jdbc.core.RowMapper.class));
    org.mockito.Mockito.doReturn(Optional.of(Optional.empty())).when(closure).optional();
    var out=new HashMap<String,Object>();
    out.put("sourceId","s");
    worker.progress(id,out);
    assertThat(out).containsEntry("state","OUTCOME_READY");
    assertThat(out.get("message").toString()).doesNotContain("permesso");
    String receipt=row.get("receipt_id").toString();
    row.put("lot_notice",canonical(wait.put("receiptId",receipt)));
    worker.progress(id,out);
    assertThat(out.get("message").toString()).contains("permesso","amministratore");
    assertThat(JSON.valueToTree(out).at("/next/action").asText()).isEqualTo("POLL");
    var stopped=JSON.createObjectNode().put("state","CLOSED").put("reason","INVALID");
    row.put("lot_notice",canonical(stopped));
    worker.progress(id,out);
    assertThat(out).containsEntry("state","OUTCOME_READY");
    row.put("lot_notice",canonical(stopped.put("receiptId",receipt)));
    worker.progress(id,out);
    assertThat(out).containsEntry("state","HELD");
    assertThat(out.get("message").toString()).doesNotContain("non è stato pubblicato nulla");
  }
  private static RuntimeException udp(String operation,int status,String code) throws Exception {
    return RowControlGateway.csvRefusal(new RowControlGateway.Key("t","s","ONBOARDING","UDP",operation),
        status,List.of("90"),List.of(),new java.io.ByteArrayInputStream(JSON.writeValueAsBytes(Map.of("code",code))));
  }

  @Test void finalReadsDoNotMeasureFileSize() throws Exception {
    for(String operation:List.of("INSTALLED","HEAD")) {
      var failure=udp(operation,413,"UNKNOWN");
      assertThat(RowRetry.closes(failure)).isFalse();
      assertThat(RowRetry.reason(failure)).isEqualTo("CONFIGURATION");
      assertThat(RowCsvPractice.retryDelay(failure)).hasSeconds(90);
    }
    assertThat(RowRetry.closes(udp("CHECK",413,"UNKNOWN"))).isTrue();
  }

  @Test void disabledVersionsKeepApproval() throws Exception {
    for(var failure:List.of(refusal("CODELIST_VERSION_UNSUPPORTED"),udp("CHECK",422,"CSV_VERSION_DISABLED"))) {
      assertThat(RowRetry.closes(failure)).isFalse();
      assertThat(RowRetry.reason(failure)).isEqualTo("CONFIGURATION");
    }
  }

  @Test void interruptedRefusalIsAnOutage() throws Exception {
    var key=new RowControlGateway.Key("t","s","ONBOARDING","UDP","CHECK");
    for(int status:List.of(422,400,409)) {
      var failure=RowControlGateway.csvRefusal(key,status,List.of("90"),List.of(),new java.io.InputStream() {
        public int read() throws java.io.IOException { throw new java.io.EOFException(); }
      });
      assertThat(RowRetry.closes(failure)).isFalse();
      assertThat(RowRetry.reason(failure)).isEqualTo("SERVICE");
      assertThat(RowCsvPractice.retryDelay(failure)).hasSeconds(90);
    }
  }

  @Test void permissionAndLongestDelaySurviveBothChecks() throws Exception {
    for(int delay:List.of(0,180)) for(boolean reverse:List.of(false,true)) {
      var service=new RowDelivery.Transient(delay,503);
      var access=RowControlGateway.csvRefusal(new RowControlGateway.Key("t","s","ONBOARDING","UDP","CHECK"),
          403,List.of(),List.of(),java.io.InputStream.nullInputStream());
      var both=reverse?RowBothChecks.both(access,service):RowBothChecks.both(service,access);
      assertThat(RowRetry.reason(both)).isEqualTo("ACCESS");
      assertThat(RowCsvPractice.retryDelay(both)).hasSeconds(delay);
    }
  }

  @Test void staleUdpComparisonRequiresNewApproval() throws Exception {
    var failure=udp("CHECK",409,"CSV_BASE_CHANGED");
    assertThat(RowRetry.closes(failure)).isTrue();
    assertThat(failure).hasMessage(RowCsvExecution.BASE_CHANGED);
    assertThat(RowCsvExecution.stopped(failure.getMessage(),false)).contains("rifai il confronto","approva");
  }

  @Test void onlyTheUdpInstallationProblemClosesTheTwoReads() throws Exception {
    String code="{\"code\":\"LOT_INSTALL_HELD\"";
    String valid=code+",\"reason\":\"UDP_LOT_INVALID\"}";
    for(String op:List.of("INSTALLED","HEAD")) {
      var key=new RowControlGateway.Key("tenant","source","ONBOARDING","UDP",op);
      var type=List.of("application/problem+json");
      for(String body:List.of(valid,code+"}")) {
        var held=RowControlGateway.installRefusal(key,type,new java.io.ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(held).isInstanceOf(RowRetry.Definitive.class).hasMessageStartingWith("LOT_INSTALL_HELD");
      }
      for(String body:List.of("{}",valid+"{}",valid+" ".repeat(4096),code+",\"extra\":1}",
          code+",\"reason\":null}",code+",\"reason\":\"UNKNOWN\"}",code+",\"code\":\"LOT_INSTALL_HELD\"}"))
        assertThat(RowControlGateway.installRefusal(key,type,new java.io.ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)))).isNull();
      assertThat(RowControlGateway.installRefusal(key,List.of("application/json"),
          new java.io.ByteArrayInputStream(valid.getBytes(java.nio.charset.StandardCharsets.UTF_8)))).isNull();
    }
  }

  @Test void administrativeWaitHasAThresholdAndNeverStopsPolling() {
    var since=java.time.Instant.EPOCH;
    for(String reason:List.of("ACCESS","CONFIGURATION","SERVICE")) {
      var clock=java.time.Clock.fixed(since.plusSeconds(600),java.time.ZoneOffset.UTC);
      var next=since.plusSeconds(620);
      assertThat(RowCsvExecution.waiting(reason,since,next,clock,601)).doesNotContain("amministratore");
      String message=RowCsvExecution.waiting(reason,since,next,clock,600);
      if(reason.equals("SERVICE")) assertThat(message).doesNotContain("amministratore");
      else assertThat(message).contains("amministratore","Non devi fare nulla","automaticamente");
    }
  }

  @Test void csvResponses() {
    for(int status:List.of(400,401,403,404,409,413,422,429,500,200)) {
      var failure=new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null,"UNKNOWN",null,null,status);
      assertThat(RowRetry.closes(failure)).as("HTTP %s",status).isEqualTo(status==413 || status==422);
      if(!RowRetry.closes(failure)) {
        String reason=switch(status) {
          case 401,403 -> "ACCESS";
          case 400,404,409 -> "CONFIGURATION";
          default -> "SERVICE";
        };
        assertThat(RowRetry.reason(failure)).isEqualTo(reason);
        if(!reason.equals("SERVICE"))
          assertThat(RowRetry.executionDelay(50,failure,java.time.Duration.ofHours(2))).isEqualTo(900);
      }
    }
    for(int status:List.of(400,409))
      assertThat(RowRetry.closes(new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null,"GROUP_MISSING",null,null,status))).isTrue();
  }

  @Test void onlyKnownContentConflictsCloseTheRun() throws Exception {
    var key=new RowControlGateway.Key("t","s","ONBOARDING","UDP","CHECK");
    for(String code:List.of("CSV_PROPERTY_DATATYPE_CONFLICT","GROUP_MISSING","UNKNOWN")) {
      var failure=RowControlGateway.csvRefusal(key,409,List.of(),List.of(),
          new java.io.ByteArrayInputStream(JSON.writeValueAsBytes(Map.of("code",code))));
      assertThat(RowRetry.closes(failure)).isEqualTo(!code.equals("UNKNOWN"));
      if(RowRetry.closes(failure))
        assertThat(RowBothChecks.both(new RowDelivery.Transient(0,503),failure)).isSameAs(failure);
    }
  }

  @Test void anAnsweredRequestIsNotSilence() {
    for(int status:List.of(401,403,404,429,503)) {
      var failure=new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null,null,null,null,status);
      assertThat(RowRetry.closes(failure)).isFalse();
      assertThat(RowRetry.reason(failure)).isEqualTo(switch(status) {
        case 401,403 -> "ACCESS";
        case 404 -> "CONFIGURATION";
        default -> "SERVICE";
      });
    }
  }

  @Test void onlyKnownInstallationReasonsReachThePractice() {
    for(String revoked:List.of("REVOKED","UDP_LOT_REVOKED"))
      assertThat(RowCsvExecution.installIncident("LOT_INSTALL_HELD:"+revoked)).isEqualTo("REVOKED");
    for(String reason:List.of("SUPERSEDED","CONSENT_EXPIRED"))
      assertThat(RowCsvExecution.installIncident("LOT_INSTALL_HELD:UDP_LOT_"+reason)).isEqualTo(reason);
    assertThat(RowCsvExecution.installIncident("LOT_INSTALL_HELD")).isEqualTo("LOT_INSTALL_HELD");
    assertThat(RowCsvExecution.installIncident("LOT_INSTALL_HELD:OTHER")).isNull();
    assertThat(RowCsvExecution.installIncident("ROW_HEAD_CONFLICT")).isNull();
  }

  @Test void onlyKnownIngestionLimitsStopTheRun() throws Exception {
    for(var entry:Map.of("ING_CODELIST_MEMORY_LIMIT","elenchi ufficiali",
        "ING_FILE_TOO_LARGE","dividi il file").entrySet()) {
      var failure=refusal(entry.getKey());
      assertThat(RowRetry.closes(failure)).isTrue();
      assertThat(failure.getMessage()).isEqualTo(entry.getKey());
      assertThat(CsvPracticeState.of("CHECKING",failure.getMessage(),true)).isEqualTo(CsvPracticeState.STOPPED);
      assertThat(RowCsvExecution.stopped(failure.getMessage(),false).toLowerCase(Locale.ROOT))
          .contains(entry.getValue(),"nulla","amministra ouf").doesNotContain("verifica");
    }
    var unknown=refusal("UNEXPECTED");
    assertThat(RowRetry.closes(unknown)).isTrue();
    assertThat(RowRetry.reason(unknown)).isEqualTo("CONFIGURATION");
    assertThat(RowRetry.closes(new RowDelivery.Transient(5,503))).isFalse();
  }

  private static RuntimeException refusal(String code) throws Exception {
    var bytes=JSON.writeValueAsBytes(Map.of("code",code));
    return RowControlGateway.csvRefusal(new RowControlGateway.Key("t","s","ONBOARDING","INGESTION_RUNTIME","CHECK"),
        422,List.of(),List.of(),new java.io.ByteArrayInputStream(bytes));
  }

  @Test void jointWaitNeverBecomesAVetoOnRereadOrRouteChange() throws Exception {
    var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.class);
    var stmt=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.StatementSpec.class,
        org.mockito.Mockito.RETURNS_SELF);
    org.mockito.Mockito.when(db.sql(org.mockito.Mockito.anyString())).thenReturn(stmt);
    var result=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.ResultQuerySpec.class);
    org.mockito.Mockito.when(stmt.query()).thenReturn(result);
    var facts=JSON.createObjectNode();
    facts.putArray("extensions").add(CodelistProfiles.V2);
    var row=Map.<String,Object>of("practice_id",UUID.randomUUID(),"publication_id",UUID.randomUUID(),
        "fence",UUID.randomUUID(),"source_id","s","phase","CHECKING","attempts",128,"failures",128,"facts",canonical(facts));
    org.mockito.Mockito.when(result.listOfRows()).thenReturn(List.of(row));
    var closed=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec.class);
    org.mockito.Mockito.doReturn(closed).when(stmt).query(org.mockito.Mockito.any(org.springframework.jdbc.core.RowMapper.class));
    org.mockito.Mockito.when(closed.optional()).thenReturn(Optional.of(Optional.empty()));
    var next=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec.class);
    org.mockito.Mockito.doReturn(next).when(stmt).query(java.sql.Timestamp.class);
    org.mockito.Mockito.when(next.optional()).thenReturn(Optional.of(java.sql.Timestamp.from(java.time.Instant.now())));
    var practice=org.mockito.Mockito.mock(RowCsvPractice.class);
    org.mockito.Mockito.doThrow(new IllegalArgumentException("CSV_ROUTES"),new IllegalArgumentException("CSV_CHECK"),
        new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null),
        // ouf wrote this request from approved content: only the services can agree on it again (D-155).
        new SourceApiFetchPort.Failure("SOURCE_REQUEST_INVALID",null),
        new RowRetry.Definitive("CSV_INCOMPATIBLE"),refusal("ING_FILE_TOO_LARGE"),refusal("ING_CODELIST_MEMORY_LIMIT"))
        .when(practice).approved("t",(UUID)row.get("practice_id"),"s",false);
    var worker=new RowCsvExecution(db,null,Optional.of(org.mockito.Mockito.mock(RowControlGateway.class)),null,null,null,
        org.mockito.Mockito.mock(it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry.class),null,null);
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"tenant","t");
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"practice",practice);
    for(int i=0;i<7;i++) worker.resume();
    org.mockito.Mockito.verify(stmt).param("closed","ING_FILE_TOO_LARGE",java.sql.Types.VARCHAR);
    org.mockito.Mockito.verify(stmt).param("closed","ING_CODELIST_MEMORY_LIMIT",java.sql.Types.VARCHAR);
    org.mockito.Mockito.verify(stmt,org.mockito.Mockito.times(3)).param("closed",null,java.sql.Types.VARCHAR);
    org.mockito.Mockito.verify(stmt,org.mockito.Mockito.times(2)).param("closed","CSV_INCOMPATIBLE",java.sql.Types.VARCHAR);
  }

  @Test void thsRequiresExplicitConsentIndependentOfChallenge() throws Exception {
    var now=java.time.Instant.parse("2026-01-15T10:00:00Z");
    var body=JSON.createObjectNode().put("configurationHash","hash").put("expectedVersion",1);
    var type=ManagedOnboardingReviewService.Decision.class;
    var absent=JSON.treeToValue(body,type);
    assertThatThrownBy(()->RowCsvPractice.consentLimit(absent.consentExpiresAt(),now))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
    var unlimited=JSON.treeToValue(body.putNull("consentExpiresAt"),type);
    assertThat(RowCsvPractice.consentLimit(unlimited.consentExpiresAt(),now)).isNull();
    var finite=JSON.treeToValue(body.put("consentExpiresAt",now.plusSeconds(60).toString()),type);
    assertThat(RowCsvPractice.consentLimit(finite.consentExpiresAt(),now).toInstant()).isEqualTo(now.plusSeconds(60));
    assertThatThrownBy(()->RowCsvPractice.consentLimit(finite.consentExpiresAt(),now.plusSeconds(60)))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
  }

  @Test void renewedOwnersKeepOriginalIdentityAndLimit() throws Exception {
    var grant=(ObjectNode)produce().at("/pair/grant");
    var now=java.time.Instant.parse(grant.required("expiresAt").asText()).plusSeconds(90000);
    var end=now.plusSeconds(3600);
    for(String role:List.of("ONBOARDING","AUTHORIZATION")) {
      var original=RowIngestionDecision.response(grant,role,true);
      assertThat(original.size()).isEqualTo(9);
      var free=RowIngestionDecision.renewed(grant,role,end,null,now);
      assertThat(free.required("consentExpiresAt").isNull()).isTrue();
      var limit=now.plusSeconds(10);
      var finite=RowIngestionDecision.renewed(grant,role,end,limit,now);
      for(String key:List.of("grantHash","sequence","version","scope"))
        assertThat(finite.required(key)).isEqualTo(original.required(key));
      assertThat(finite.required("consentExpiresAt").asText()).isEqualTo(limit.toString());
      assertThat(finite.required("expiresAt").asText()).isEqualTo(limit.toString());
      assertThat(RowIngestionDecision.renewed(grant,role,end,now,now).required("allowed").booleanValue()).isFalse();
    }
  }

  private static String id(int n) { return "10000000-0000-4000-8000-"+String.format(java.util.Locale.ROOT,"%012d",n); }
  private static ObjectNode produce() throws Exception { return produce(null); }

  private static ObjectNode produce(String label) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var pin=v.get("pin");
    var now=java.time.Instant.parse("2026-01-15T09:00:00Z");
    ObjectNode model=v.at("/rounds/1/callback/model").deepCopy();
    if(label!=null) {
      String source="csv-"+UUID.randomUUID();
      String raw="sigla;titolo\nM01;"+label+"\nM02;Ombra\n";
      v.put("csv",raw);
      ((ObjectNode)pin).put("practiceRef",UUID.randomUUID().toString()).put("sourceId",source);
      ((ObjectNode)pin.get("unitProfileRef")).put("profileId",UUID.randomUUID().toString());
      var projected=RowCsv.source(source,pin.get("unitProfileRef"),"prisma-projection-1",";",
          raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      model.set("source",projected);
      ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
      ((ObjectNode)pin).put("profileHash",hash(projected)).set("fileHash",projected.at("/observed/fileHash"));
    }
    var terms=new RowCsvTerms(model,pin).configuration((ObjectNode)v.get("terms"));
    var cfg=JSON.createObjectNode();
    cfg.set("batchId",v.at("/rounds/1/proposal/batchId"));
    cfg.set("receiptRef",v.at("/rounds/1/receipt/receiptRef"));
    cfg.set("model",model);
    cfg.set("pin",pin);
    cfg.set("configuration",terms);
    java.util.function.IntFunction<String> identifier=n->id(label==null?n:n+("Luna".equals(label)?200:400));
    var approved=new RowCsvCompiler.Approval(UUID.fromString(pin.get("practiceRef").asText()),UUID.fromString(identifier.apply(120)),
        UUID.fromString(identifier.apply(121)),hash(cfg),8,model,(ObjectNode)v.at("/rounds/1/callback/manifest"),terms,
        pin.get("generation").asText(),"staging://fixture/"+(label==null?"approved":label),now,"test","policy:fixture");
    var check=RowCsvCompiler.compile(new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(JSON)),
        approved,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var p=RowCsvGrant.preflight(check,new RowPeriodicGrant.Profile("client-o",hash(JSON.valueToTree("gateway")),
        RowCsvGrant.CONTENT,now.plusSeconds(3600)),now);
    var archive=check.deepCopy();
    var proofs=((ObjectNode)archive.get("evidence")).putArray("attestations");
    for(String name:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=proofs.addObject().put("consumer",name).put("compatible",true)
          .put("attestationRef",name.equals("UDP")?identifier.apply(122):"ingestion:"+hash(check).substring(7))
          .put("expiresAt",now.plusSeconds(3600).toString());
      for(String k:List.of("configurationHash","configRevision","bundleHash")) proof.set(k,check.get("mapping").get(k));
    }
    var out=JSON.createObjectNode();
    out.set("check",check);
    out.set("preflight",p);
    out.set("install",RowLotCommands.install(UUID.fromString(identifier.apply(123)),archive,check.get("asset")));
    var request=out.putObject("request").put("publicationId",identifier.apply(124));
    var lot=request.putObject("lot").put("revision",model.get("revision").asInt()).put("partitionKey","part-0")
        .put("lotId",identifier.apply(125)).put("ingestionRunId",identifier.apply(126)).put("sequenceNo",1).putNull("baseVisibleHash");
    for(String k:List.of("scope","bundleHash")) lot.set(k,p.get(k));
    request.put("commandHash",hash(RowPeriodicGrant.command(lot)));
    var base=RowCsvGrant.headQuery(lot).put("sequenceNo",0);
    for(String k:List.of("lotId","ingestionRunId","visibleHash","outcomeHash")) base.putNull(k);
    request.set("base",base);
    var history=new ArrayList<RowPeriodicControl.Event>();
    var ref=p.at("/scope/bundleRef").asText();
    for(String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      boolean o=owner.equals("ONBOARDING");
      var wire=JSON.createObjectNode().put("eventId",identifier.apply(o?124:127)).put("producer",owner)
          .put("version",approved.practice().toString()).put("operation",o?"PUBLISH":"MAPPING_READ")
          .put("scope",o?"PUBLISH:"+ref:canonical(JSON.createArrayNode().add("MAPPING_READ").add(ref).add("INGESTION_RUNTIME")))
          .put("sequence",1).put("authorityVersion",8).put("decisionRef",identifier.apply(o?121:128)).put("allowed",true)
          .put("configRevision",8).put("withdrawalHead",0).put("effectiveAt",now.toString()).put("freshUntil",now.plusSeconds(3600).toString());
      for(String k:List.of("tenant","sourceId","bundleRef")) wire.set(k,p.get("scope").get(k));
      history.add(new RowPeriodicControl.Event(wire,true));
      out.putObject(owner).set("event",wire);
    }
    var events=RowPeriodicControl.events(p,check.get("mapping"),
        new RowPeriodicControl.History(0L,false,List.of(history.getFirst()),List.of(history.getLast())),now);
    var pair=RowCsvGrant.pair(p,request,check,proofs,events,now.plusSeconds(3600),now);
    out.set("pair",pair);
    for(String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      var proof=(ObjectNode)out.get(owner);
      var query=RowCsvGrant.installedQuery(p,proofs);
      proof.set("installedQuery",query);
      proof.set("installed",query.deepCopy().put("state","INSTALLED"));
      proof.set("headQuery",RowCsvGrant.headQuery(lot));
      proof.set("head",base);
      proof.set("answer",RowIngestionDecision.response((ObjectNode)pair.get("grant"),owner,true));
    }
    return out;
  }

  @Test void confirmedLinkIsBoundToMappingAndDecision() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    RowCsvAccessTest.restrict(model);
    RowCsvAccessTest.link(model);
    for (var leaf:model.at("/plan/leaves"))
      ((ObjectNode)leaf).put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    ((ObjectNode)v.at("/terms/terms/3")).put("semanticId","urn:link").put("artifactType","RELATIONSHIP");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var raw=v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var before=compile(v,raw);
    assertThat(canonical(before)).doesNotContain("openLinksV1");
    var check=compile(v,raw,true);
    assertThat(check.at("/publication/dataAccessPolicies/2/label").asText()).isEqualTo("OPEN");
    assertThat(check.at("/evidence/thsApproval/openLinksV1").booleanValue()).isTrue();
    var mapping=(ObjectNode)check.get("mapping");
    assertThat(mapping.required("openLinksV1").booleanValue()).isTrue();
    assertThat(hash(mapping.deepCopy().without("bundleHash"))).isEqualTo(mapping.get("bundleHash").asText());
    var evidence=(ObjectNode)check.get("evidence");
    RowCsvLinks.verify(mapping,evidence);
    assertThatThrownBy(()->RowSchema.BUNDLE.verify(mapping)).isInstanceOf(IllegalArgumentException.class);
    RowCsvLinks.verify(before.get("mapping"),before.get("evidence"));
    assertThatThrownBy(()->RowCsvLinks.verify(before.get("mapping"),evidence)).hasMessage(RowCsvLinks.INVALID);
    assertThatThrownBy(()->RowCsvLinks.verify(mapping,before.get("evidence"))).hasMessage(RowCsvLinks.INVALID);
    var nonCsv=mapping.deepCopy();
    nonCsv.withObject("/source").put("mode","SCHEMA");
    assertThatThrownBy(()->RowSchema.csvBundle(nonCsv,false)).hasMessage(RowCsvLinks.INVALID);
    for (var bad:List.of(JSON.getNodeFactory().booleanNode(false),JSON.getNodeFactory().nullNode(),JSON.getNodeFactory().textNode("true"))) {
      var invalid=mapping.deepCopy();
      invalid.set("openLinksV1",bad);
      assertThatThrownBy(()->RowSchema.csvBundle(invalid,false)).hasMessage(RowCsvLinks.INVALID);
      var invalidProof=evidence.deepCopy();
      invalidProof.withObject("/thsApproval").set("openLinksV1",bad);
      assertThatThrownBy(()->RowCsvLinks.verify(mapping,invalidProof)).hasMessage(RowCsvLinks.INVALID);
    }
    for (var altered:List.of(mapping.deepCopy().put("openLinksV1",false),mapping.deepCopy().putNull("openLinksV1"),
        mapping.deepCopy().put("configRevision",9),mapping.deepCopy().put("configurationHash",hash(evidence)),
        mapping.deepCopy().put("onboardingVersionId",UUID.randomUUID().toString())))
      assertThatThrownBy(()->RowCsvLinks.verify(altered,evidence)).hasMessage(RowCsvLinks.INVALID);
    for (String part:List.of("thsApproval","nativeDecision")) {
      var altered=evidence.deepCopy();
      if ("thsApproval".equals(part)) altered.withObject("/thsApproval").remove("openLinksV1");
      else altered.withObject("/nativeDecision").put("configRevision",9);
      assertThatThrownBy(()->RowExchange.checkedCandidate(check.get("publication"),mapping,altered,hash(check),check.get("asset")))
          .isInstanceOf(IllegalArgumentException.class);
    }
    ((ObjectNode)check.at("/publication/dataAccessPolicies/2")).put("label","RESTRICTED");
    assertThatThrownBy(()->RowPublication.executionPins(check.get("publication"),mapping,evidence.get("manifest")))
        .hasMessage("ROW_EXECUTION_PINS");
  }

  @Test void compiledRelationIsRestrictedEvenForAnOpenProperty() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    RowCsvAccessTest.restrict(model);
    ((ObjectNode)model.at("/plan/leaves/1")).put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    ((ObjectNode)model.at("/plan/leaves/1/target")).put("node","detail");
    var node=((ObjectNode)model.get("plan")).withArray("nodes").addObject()
        .put("id","detail").put("parent","record").put("portion","").put("reason","Dettaglio");
    node.putArray("evidenceRefs").add("file");
    node.putArray("path").addObject().put("propertyIri","urn:link").put("direction","FORWARD")
        .put("classIri",model.at("/plan/roots/record").asText()).put("optionalKey",false).putArray("key");
    ((ObjectNode)v.at("/terms/terms/3")).put("semanticId","urn:link").put("artifactType","RELATIONSHIP");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var check=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var edge=(ObjectNode)check.at("/publication/dataAccessPolicies/2");
    assertThat(edge.path("scope").asText()).isEqualTo("RELATIONSHIP");
    assertThat(edge.path("target").asText()).isEqualTo("urn:link");
    assertThat(edge.path("label").asText()).isEqualTo("RESTRICTED");
    edge.put("label","OPEN");
    assertThatThrownBy(()->RowPublication.executionPins(check.get("publication"),check.get("mapping"),
        v.at("/rounds/1/callback/manifest"))).hasMessage("ROW_EXECUTION_PINS");
  }

  @Test void accessIsBoundToEachProperty() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    RowCsvAccessTest.restrict(model);
    ((ObjectNode)model.at("/plan/leaves/1")).put("dataAccessLabel","OPEN").put("accessReason","Apertura esplicita in THS.");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    ((com.fasterxml.jackson.databind.node.ArrayNode)v.at("/terms/terms")).remove(3);
    var candidate=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var publication=candidate.get("publication");
    var policies=publication.path("dataAccessPolicies");
    assertThat(policies.size()).isEqualTo(2);
    assertThat(policies.at("/0/label").asText()).isEqualTo("RESTRICTED");
    assertThat(policies.at("/1/label").asText()).isEqualTo("OPEN");
    var mapping=(ObjectNode)candidate.get("mapping");
    var manifest=v.at("/rounds/1/callback/manifest");
    var links=(com.fasterxml.jackson.databind.node.ArrayNode)policies;
    links.add(((ObjectNode)policies.get(0)).deepCopy());
    assertThatThrownBy(()->RowPublication.executionPins(publication,mapping,manifest)).hasMessage("ROW_EXECUTION_PINS");
    links.remove(2);
    RowPublication.executionPins(publication,mapping,manifest);
    ((ObjectNode)policies.get(0)).put("label","OPEN");
    ((ObjectNode)policies.get(1)).put("label","RESTRICTED");
    assertThatThrownBy(()->RowPublication.executionPins(publication,candidate.get("mapping"),v.at("/rounds/1/callback/manifest")))
        .hasMessage("ROW_EXECUTION_PINS");
  }

  private static ObjectNode compile(ObjectNode v,byte[] raw) {
    return compile(v,raw,false);
  }

  private static ObjectNode compile(ObjectNode v,byte[] raw,boolean links) {
    var pin=v.get("pin");
    ObjectNode model=(ObjectNode)v.at("/rounds/1/callback/model");
    var terms=new RowCsvTerms(model,pin).configuration((ObjectNode)v.get("terms"));
    var approval=new RowCsvCompiler.Approval(UUID.fromString(pin.get("practiceRef").asText()),UUID.fromString(id(120)),
        UUID.fromString(id(121)),hash(model),8,model,(ObjectNode)v.at("/rounds/1/callback/manifest"),terms,
        pin.get("generation").asText(),"staging://fixture/approved",java.time.Instant.now(),"test","policy:fixture",null,null,links,RowCsvChoices.NONE,null);
    return RowCsvCompiler.compile(new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(JSON)),
        approval,raw);
  }

  private static String datatype(String id) throws Exception {
    var contract=parse(Files.readAllBytes(Path.of("contracts/ouf-value-types-v1.json")));
    return RowModel.index(contract.required("baseTypes"),"id").get(id).required("datatype").textValue();
  }

  @Test void csvPublicationPins() throws Exception {
    var check=produce().get("check");
    var runtime=check.at("/publication/extractionProfile/runtime");
    var profile=runtime.at("/udp/materialization");
    assertThat(profile.path("bitemporalProperties")).isEqualTo(JSON.createArrayNode());
    assertThat(profile.get("policyRef")).isEqualTo(check.at("/mapping/authorityPolicyRef"));
    assertThat(profile.get("checkpointInterval").intValue()).isPositive();
    assertThat(check.at("/publication/extractionProfile/selection/unitProfileRef")).isEqualTo(check.at("/mapping/source/unitProfileRef"));
    assertThat(runtime.get("contentHash")).isEqualTo(check.at("/asset/fileHash"));
    assertThat(runtime.at("/execution/sourceSchemaRef")).isEqualTo(check.at("/mapping/source/sourceSchemaRef"));
    assertThat(runtime.at("/execution/semanticPublicationSetRef")).isEqualTo(check.at("/mapping/model/catalog/publicationSetId"));
    assertThat(runtime.at("/udp/resolution/canonicalKeyProperty")).isEqualTo(check.at("/mapping/include/0/target/propertyIri"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "IDENTITY,string,test", "TEXT_NFC_TRIM_V1,string,test", "INTEGER_V1,integer,007",
      "DECIMAL_DOT_V1,decimal,12.5", "DECIMAL_COMMA_V1,decimal,'12,5'", "DATE_ISO_V1,date,2024-02-29",
      "DATETIME_ISO_OFFSET_V1,datetime,2026-03-01T10:15:00+01:00",
      "DATE_DMY_V1,date,15/01/2026", "DATE_DMY_DASH_V1,date,15-01-2026",
      "DATETIME_LOCAL_ROME_V1,datetime,2026-01-15 10:15:00", "BOOLEAN_IT_V1,boolean,SI",
      "INTEGER_GROUP_DOT_V1,integer,1.234", "DECIMAL_GROUP_DOT_COMMA_V1,decimal,'1.234,50'",
      "DECIMAL_GROUP_COMMA_DOT_V1,decimal,'1,234.50'"
  })
  void publishedReader(String reader,String type,String value) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    var leaf=(ObjectNode)model.at("/plan/leaves/1");
    leaf.put("reader",reader);
    proposal(v).put("reader",reader);
    verifyProposal(v);
    var check=compilePlan(v,"sigla;titolo\nM01;"+value+"\n");
    var rule=check.at("/publication/extractionProfile/runtime/udp/materialization/properties/1");
    assertThat(rule.get("sourceField")).isEqualTo(leaf.at("/target/propertyIri"));
    assertThat(rule.get("propertyIri")).isEqualTo(rule.get("sourceField"));
    assertThat(rule.get("accessLabel")).isEqualTo(leaf.get("dataAccessLabel"));
    assertThat(rule.at("/authorityOrder/0")).isEqualTo(check.at("/mapping/scope/sourceId"));
    assertThat(check.at("/publication/semanticMapping/propertyMappings/1/transform")).isEqualTo(leaf.get("reader"));
    assertThat(check.at("/mapping/include/1/reader").textValue()).isEqualTo(reader);
    var contract=parse(Files.readAllBytes(Path.of("contracts/ouf-value-types-v1.json")));
    assertThat(RowModel.index(contract.get("readers"),"id").get(reader).get("output").textValue()).isEqualTo(type);
    assertThat(rule.get("datatype").textValue()).isEqualTo(datatype(type));
  }

  private static ObjectNode proposal(ObjectNode v) {
    return (ObjectNode)v.at("/rounds/0/proposal/basis/plan/leaves/1");
  }

  private static void verifyProposal(ObjectNode v) {
    var basis=v.at("/rounds/0/proposal/basis");
    RowDraft.first(UUID.fromString(basis.get("analysisId").asText()),v.get("pin"),basis.get("source"),basis,null);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(mode=org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE,
      names={"WKT_V1","GEOJSON_V1","VALUE_MAP_V1"})
  void conceptNeedsMapOrListAtProposalAndCompilation(ValueReader reader) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var leaf=proposal(v).put("reader",reader.name());
    ((ObjectNode)leaf.get("target")).put("role","CONCEPT");
    RowSchema.V2.part("leaf",leaf);
    assertThatThrownBy(()->verifyProposal(v)).hasMessage("CSV_CONCEPT_REQUIRES_MAP_OR_LIST");
    ((ObjectNode)v.at("/rounds/1/callback/model/plan/leaves/1")).setAll(leaf);
    assertThatThrownBy(()->compilePlan(v,"sigla;titolo\nM01;SI\n")).hasMessage("CSV_CONCEPT_REQUIRES_MAP_OR_LIST");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"WKT_V1","GEOJSON_V1","UNKNOWN_V1"})
  void unavailableReaderRejectedAtProposal(String reader) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    proposal(v).put("reader",reader);
    assertThatThrownBy(()->verifyProposal(v)).hasMessage("CSV_NATIVE_READER");
    ((ObjectNode)v.at("/rounds/1/callback/model/plan/leaves/1")).put("reader",reader);
    assertThatThrownBy(()->compilePlan(v,v.get("csv").asText())).hasMessage("CSV_NATIVE_READER");
  }

  private static ObjectNode compilePlan(ObjectNode v,String csv) {
    var raw=csv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    var source=model.get("source");
    model.set("source",RowCsv.source(source.get("sourceId").asText(),source.get("unitProfileRef"),
        source.get("schemaVersion").asText(),";",raw));
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var reply=new RowCsvTerms(model,v.get("pin")).request();
    var iris=reply.get("terms");
    var terms=reply.putArray("terms");
    for(var iri:iris) {
      String kind=switch(iri.asText()) {
        case "urn:fixture:prisma:Modulo","urn:ns:dcat:Dataset" -> "CLASS";
        case "urn:fixture:toni:mappa" -> "VALUE_MAP";
        case "urn:fixture:toni:blu","urn:fixture:toni:rosso" -> "CONCEPT";
        default -> "PROPERTY";
      };
      String revision=kind.equals("VALUE_MAP")?model.at("/plan/valueMaps/0/revisionId").textValue():id(200+terms.size());
      terms.addObject().put("semanticId",iri.asText()).put("semanticVersion","1.0.0").put("artifactType",kind)
          .put("revisionId",revision).set("publicationSetId",model.at("/catalog/publicationSetId"));
    }
    v.set("terms",reply);
    return compile(v,raw);
  }

  private static ObjectNode mapFixture(String reader) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var plan=(ObjectNode)v.at("/rounds/1/callback/model/plan");
    var map=v.at("/rounds/1/callback/manifest/valueMaps/0");
    plan.withArray("valueMaps").add(map);
    var leaf=(ObjectNode)plan.at("/leaves/1");
    leaf.put("reader",reader).set("valueMapRef",map.get("valueMapRef"));
    ((ObjectNode)leaf.get("target")).put("role","CONCEPT").put("propertyIri","urn:fixture:prisma:tono");
    if(reader.equals("VALUE_MAP_V2")) leaf.set("codelist",JSON.readTree("""
        {"station":"CODELIST","propertyIri":"urn:fixture:prisma:tono","rangeIri":"urn:fixture:prisma:Tono",
         "codelistRef":"urn:fixture:toni:toni","branch":"urn:fixture:toni:toni","level":"1","edition":"1",
         "period":"2026","criterion":"NOTATION","evidenceRef":"file","assessmentRef":"fixture","basis":"DISTINCT",
         "matched":2,"unmatched":0,"ambiguous":0,"unmatchedPolicy":"KEEP_RAW","sentinels":[],"rejected":[],
         "rows":{"matched":2,"unmatched":0,"ambiguous":0}}
        """));
    return v;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"R\u00a0","\u202fR"})
  void rejectsOuterUnicodeWhitespaceInCsvMapV1(String code) throws Exception {
    var v=mapFixture("VALUE_MAP_V1");
    var callback=v.at("/rounds/1/callback");
    var map=(ObjectNode)callback.at("/manifest/valueMaps/0");
    ((ObjectNode)map.at("/definition/entries/1")).put("code",code);
    map.put("definitionSha256",hash(map.get("definition")).substring(7));
    ((ObjectNode)callback.at("/model/catalog")).put("hash",hash(callback.get("manifest")));
    ((ObjectNode)v.get("pin")).set("catalog",callback.at("/model/catalog"));
    assertThatThrownBy(()->compilePlan(v,"sigla;titolo\nM01;B\nM02;R\n")).hasMessage("MAP_CODES");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"VALUE_MAP_V1,false","VALUE_MAP_V2,false","VALUE_MAP_V1,true","VALUE_MAP_V2,true"})
  void publishedMap(String reader,boolean controlled) throws Exception {
    var v=mapFixture(reader);
    if(controlled) {
      RowCsvAccessTest.restrict((ObjectNode)v.at("/rounds/0/proposal/basis"));
      RowCsvAccessTest.restrict((ObjectNode)v.at("/rounds/1/callback/model"));
    }
    var plan=(ObjectNode)v.at("/rounds/1/callback/model/plan");
    ((ObjectNode)v.at("/rounds/0/proposal/basis/plan")).set("valueMaps",plan.get("valueMaps").deepCopy());
    proposal(v).setAll((ObjectNode)plan.at("/leaves/1"));
    verifyProposal(v);
    var map=plan.at("/valueMaps/0");
    var leaf=(ObjectNode)plan.at("/leaves/1");
    String csv="sigla;titolo\nM01;B\nM02;R\n";
    var check=compilePlan(v,csv);
    var pub=check.get("publication");
    assertThat(check.at("/mapping/include/1/reader").textValue()).isEqualTo(reader);
    assertThat(pub.at("/semanticMapping/propertyMappings/1/transform").textValue()).isEqualTo(reader);
    assertThat(pub.at("/semanticMapping/propertyMappings/1/valueMapRef")).isEqualTo(map.get("valueMapRef"));
    if(controlled) {
      assertThat(check.at("/mapping/include/1/dataAccessLabel").asText()).isEqualTo("RESTRICTED");
      assertThat(pub.at("/dataAccessPolicies/1/label").asText()).isEqualTo("RESTRICTED");
      assertThat(pub.at("/extractionProfile/runtime/udp/materialization/properties/1/accessLabel").asText()).isEqualTo("RESTRICTED");
    }
    var bindings=RowModel.index(pub.get("semanticReferenceBindings"),"semanticId");
    assertThat(bindings).containsKeys("urn:fixture:toni:blu","urn:fixture:toni:rosso","urn:fixture:toni:mappa");
    map.properties().forEach(e->assertThat(bindings.get("urn:fixture:toni:mappa").get(e.getKey())).isEqualTo(e.getValue()));
    assertThat(pub.at("/extractionProfile/runtime/udp/materialization/properties/1/datatype").asText()).isEqualTo(datatype("concept"));
    var term=RowModel.index(v.at("/terms/terms"),"semanticId").get("urn:fixture:toni:mappa");
    ((ObjectNode)term).put("revisionId",id(999));
    assertThatThrownBy(()->compile(v,csv.getBytes(java.nio.charset.StandardCharsets.UTF_8))).hasMessage("MAP_PIN");
    if(reader.equals("VALUE_MAP_V2")) {
      ((ObjectNode)leaf.get("codelist")).put("criterion","PAIR").put("descriptionField","sigla");
      leaf.withArray("dependsOn").add("sigla");
      ((ObjectNode)plan.at("/leaves/0")).put("reader","TEXT_NFC_TRIM_V1");
      assertThatThrownBy(()->compilePlan(v,csv)).hasMessage("PAIR_FIELD");
    }
  }

  private static final String IDENTIFIER="http://purl.org/dc/terms/identifier";

  @Test void nativeListUsesScalarTypes() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var plan=(ObjectNode)v.at("/rounds/1/callback/model/plan");
    var list=(ObjectNode)plan.at("/leaves/1");
    ((ObjectNode)list.get("target")).put("role","CONCEPT").put("propertyIri",IDENTIFIER);
    list.putObject("nativeList").put("kind","LIST");
    var concept=list.deepCopy().put("field","voce");
    ((ObjectNode)concept.get("target")).put("propertyIri","urn:fixture:prisma:voce");
    concept.putObject("nativeList").put("kind","CONCEPT").put("listField","titolo");
    concept.putArray("dependsOn").add("titolo");
    plan.withArray("leaves").add(concept);
    var check=compilePlan(v,"sigla;titolo;voce\nM01;colori;blu\nM02;colori;rosso\n");
    assertThat(check.at("/mapping/include/1/target/propertyIri").asText()).isEqualTo(IDENTIFIER);
    assertThat(check.at("/mapping/include/1/reader").asText()).isEqualTo("IDENTITY");
    assertThat(check.at("/mapping/include/2/reader").asText()).isEqualTo("IDENTITY");
    assertThat(check.at("/publication/semanticReferenceBindings").findValuesAsText("semanticId"))
        .contains("urn:fixture:prisma:voce").doesNotContain(IDENTIFIER);
    var rules=check.at("/publication/extractionProfile/runtime/udp/materialization/properties");
    assertThat(rules.at("/1/propertyIri").asText()).isEqualTo(IDENTIFIER);
    assertThat(rules.at("/1/datatype").textValue()).isEqualTo(datatype("string"));
    assertThat(rules.at("/2/datatype").textValue()).isEqualTo(datatype("concept"));
  }

  @Test void onlyTheLocalListIdentifierIsBuiltIn() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var basis=v.at("/rounds/0/proposal/basis");
    var leaf=proposal(v);
    var target=(ObjectNode)leaf.get("target");
    target.put("propertyIri",IDENTIFIER);
    assertThat(RowModel.strings(new RowCsvTerms(basis,v.get("pin")).request().get("terms"))).contains(IDENTIFIER);
    target.put("role","CONCEPT");
    leaf.putObject("nativeList").put("kind","LIST");
    verifyProposal(v);
    assertThat(RowModel.strings(new RowCsvTerms(basis,v.get("pin")).request().get("terms"))).doesNotContain(IDENTIFIER);
    leaf.put("reader","WKT_V1");
    assertThatThrownBy(()->verifyProposal(v)).hasMessage("CSV_NATIVE_READER");
    leaf.put("reader","IDENTITY");
    for(String invalid:List.of("urn:ns:dcterms:identifier",IDENTIFIER+"/")) {
      target.put("propertyIri",invalid);
      assertThatThrownBy(()->verifyProposal(v)).hasMessage("LIST_TARGET");
    }
  }

  @Test void historicalListAliasIsBoundToFrozenExample() throws Exception {
    var dir=Path.of("contracts/ouf.row-model.v2");
    var model=parse(Files.readAllBytes(dir.resolve("esempi/liste.json")));
    var catalog=parse(Files.readAllBytes(dir.resolve("catalogo.json")));
    RowModel.validate(model,catalog);
    ((ObjectNode)model.at("/plan/leaves/1")).put("reason","Altra lista");
    var result=(ObjectNode)model.get("result");
    result.set("binding",RowModel.binding(model));
    ((ObjectNode)result.get("approval")).set("basisHash",result.at("/binding/basisHash"));
    assertThatThrownBy(()->RowModel.validate(model,catalog)).hasMessage("LIST_TARGET");
  }

  @Test void datasetRootHasItsOwnProjectionWhenUsed() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    ((ObjectNode)v.at("/rounds/1/callback/model/plan/leaves/1/target")).put("node","dataset");
    var check=compilePlan(v,"sigla;titolo\nM01;Serie\nM02;Serie\n");
    assertThat(check.at("/mapping/projections/1/node").textValue()).isEqualTo("dataset");
    assertThat(check.at("/mapping/projections/1/classIri")).isEqualTo(check.at("/mapping/roots/dataset"));
  }

  /** Five rows without a code, three of them equal: all are published, and nobody looks for the property that names them. */
  @Test void rowsWithoutACodeAreCompiledWithoutAKeyProperty() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    RowCsvAccessTest.restrict(model);
    ((ObjectNode)model.at("/plan/leaves/0/target")).put("role","PROPERTY");
    ((ObjectNode)model.at("/plan/groups/0")).putArray("key");
    var check=compilePlan(v,"sigla;titolo\nA;Uno\nA;Uno\nB;Due\nA;Uno\nC;Uno\n");
    assertThat(check.at("/asset/rowGroups")).isEqualTo(JSON.valueToTree(List.of("all","all","all","all","all")));
    var mapping=check.get("mapping");
    assertThat(mapping.at("/groups/0/key")).isEmpty();
    assertThat(mapping.at("/groups/0/scope").asText()).isEqualTo("LOT");
    var resolution=check.at("/publication/extractionProfile/runtime/udp/resolution");
    var fields=new ArrayList<String>();
    resolution.fieldNames().forEachRemaining(fields::add);
    assertThat(fields).containsExactlyInAnyOrder("strategyId","strategyVersion","policyRef","canonicalType");
    // Ingestion and UDP refuse a key property here, so the archive must not hold it either.
    var wrong=check.get("publication").deepCopy();
    ((ObjectNode)wrong.at("/extractionProfile/runtime/udp/resolution")).put("matchProperty","urn:x");
    RowPublication.executionPins(check.get("publication"),mapping,check.at("/evidence/manifest"));
    assertThatThrownBy(()->RowPublication.executionPins(wrong,mapping,check.at("/evidence/manifest"))).hasMessage("ROW_EXECUTION_PINS");
  }

  /** The object linked by its own key is one for the rows that agree. Rows that contradict each other stay out. */
  @Test void rowsWithoutACodeShareTheirLinkedObjects() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    RowCsvAccessTest.restrict(model);
    RowCsvAccessTest.link(model);
    ((ObjectNode)model.at("/plan/leaves/0/target")).put("role","PROPERTY");
    ((ObjectNode)model.at("/plan/groups/0")).putArray("key");
    ((ObjectNode)model.at("/plan/nodes/0/path/0")).putArray("key").add("titolo");
    ObjectNode note=model.at("/plan/leaves/1").deepCopy();
    ((ObjectNode)note.put("field","nota").get("target")).put("propertyIri","urn:nota");
    model.withArray("/plan/leaves").add(note);
    var check=compilePlan(v,"sigla;titolo;nota\nA;Uno;x\nA;Uno;x\nB;Due;y\nC;Tre;p\nD;Tre;q\n");
    assertThat(check.at("/asset/rowGroups")).isEqualTo(JSON.valueToTree(
        List.of("all","all","all","!KEY_REPEATED","!KEY_REPEATED")));
    var linked=java.util.stream.StreamSupport.stream(check.at("/mapping/projections").spliterator(),false)
        .filter(p->"detail".equals(p.path("node").asText())).toList();
    assertThat(linked).singleElement().satisfies(p->
        assertThat(p.get("resolutionStrategy").asText()).isEqualTo("CANONICAL_KEY"));
    assertThat(check.at("/publication/extractionProfile/runtime/udp/resolution").size()).isEqualTo(4);
  }

  @Test void groupKeyMustBelongToRecord() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    ((ObjectNode)v.at("/rounds/1/callback/model/plan/leaves/0/target")).put("node","dataset");
    assertThatThrownBy(()->compilePlan(v,"sigla;titolo\nM01;Serie\n")).hasMessage("RECORD_KEY");
  }

  private static ObjectNode recordGroupLinkFixture() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var plan=(ObjectNode)v.at("/rounds/1/callback/model/plan");
    ((ObjectNode)plan.at("/leaves/1/target")).put("node","related");
    var node=plan.withArray("nodes").addObject().put("id","related").put("parent","record").put("portion","")
        .put("reason","Modulo correlato");
    node.putArray("evidenceRefs").add("file");
    var edge=node.putArray("path").addObject().put("direction","FORWARD").put("propertyIri","urn:fixture:prisma:correlato")
        .put("identityScope","LOT").put("recordGroup","all").put("optionalKey",false);
    edge.set("classIri",plan.at("/roots/record"));
    edge.putArray("key").add("sigla");
    return v;
  }

  @Test void csvNodePortionMustBeEmptyEvenWhenItMatchesAHeader() throws Exception {
    var v=recordGroupLinkFixture();
    var plan=v.at("/rounds/1/callback/model/plan");
    ((ObjectNode)plan.at("/leaves/1")).put("field","/titolo");
    ((ObjectNode)plan.get("change")).putArray("recheck").add("sigla").add("/titolo");
    ((ObjectNode)v.at("/rounds/1/callback/model/result/rules/0")).putArray("fields").add("sigla").add("/titolo");
    String csv="sigla;/titolo\nM01;Serie\n";
    compilePlan(v,csv);
    ((ObjectNode)plan.at("/nodes/0")).put("portion","/titolo");
    assertThatThrownBy(()->compilePlan(v,csv)).hasMessage("NODE_PORTION");
  }

  @Test void recordGroupMayInheritTheVerifiedScope() throws Exception {
    var v=recordGroupLinkFixture();
    ((ObjectNode)v.at("/rounds/1/callback/model/plan/nodes/0/path/0")).remove("identityScope");
    compilePlan(v,"sigla;titolo\nM01;Serie\n");
  }

  @Test void originalGroupCellCanAlsoBePartOfTheRecordIdentity() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var plan=v.at("/rounds/1/callback/model/plan");
    ((ObjectNode)plan.at("/leaves/1/target")).put("role","IDENTITY");
    var group=(ObjectNode)plan.at("/groups/0");
    group.withArray("key").add("titolo");
    var second=group.deepCopy().put("id","second");
    second.withArray("when").addObject().put("field","titolo").putArray("in").add("B");
    ((ObjectNode)plan).withArray("groups").add(second);
    compilePlan(v,"sigla;titolo\n1;A\n2;A\n1;B\n2;B\n");
  }

  @Test void recordGroupLinkRequiresItsKey() throws Exception {
    var v=recordGroupLinkFixture();
    var edge=(ObjectNode)v.at("/rounds/1/callback/model/plan/nodes/0/path/0");
    edge.putArray("key").add("titolo");
    String csv="sigla;titolo\nM01;M02\nM02;M03\n";
    var check=compilePlan(v,csv);
    assertThat(check.at("/mapping/projections/1/onNoMatch").asText()).isEqualTo("QUARANTINE_RELATION");
    assertThat(check.at("/mapping/projections/1/resolutionStrategy").textValue()).isEqualTo("CANONICAL_KEY");
    assertThat(check.at("/publication/dataAccessPolicies/2/target")).isEqualTo(edge.get("propertyIri"));
    edge.put("optionalKey",true);
    compilePlan(v,csv);
  }

  private static ObjectNode constructor(ObjectNode leaf,String kind) {
    leaf.putArray("dependsOn").add("sigla");
    boolean point=kind.startsWith("POINT");
    var spec=leaf.putObject("constructor").put("constructorId",kind);
    var params=spec.putObject("params");
    if(!point) params.put("separator"," / ");
    var inputs=spec.putArray("inputs");
    inputs.addObject().put("role",point?"lat":"part").put("fieldName","titolo").put("reader",point?"DECIMAL_COMMA_V1":"TEXT_NFC_TRIM_V1");
    inputs.addObject().put("role",point?"lon":"part").put("fieldName","sigla").put("reader",point?"DECIMAL_DOT_V1":"IDENTITY");
    return spec;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"lat","lon"})
  void pointNeedsBothRolesAtProposal(String role) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var spec=constructor(proposal(v),"POINT_FROM_LAT_LON_V1");
    for(var input:spec.get("inputs")) ((ObjectNode)input).put("role",role);
    RowSchema.V2.part("leaf",proposal(v));
    assertThatThrownBy(()->verifyProposal(v)).hasMessage("CSV_POINT_REQUIRES_LAT_LON");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"TEXT_JOIN_V1,true","TEXT_JOIN_V1,false",
      "POINT_FROM_LAT_LON_V1,true","POINT_FROM_LAT_LON_V1,false"})
  void constructorNeedsDistinctDeclaredInputsAtProposal(String kind,boolean duplicate) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var leaf=proposal(v);
    var spec=constructor(leaf,kind);
    if(duplicate) ((ObjectNode)spec.at("/inputs/1")).put("fieldName","titolo");
    else leaf.putArray("dependsOn");
    RowSchema.V2.part("leaf",leaf);
    assertThatThrownBy(()->verifyProposal(v)).hasMessage("CSV_CONSTRUCTOR_INPUTS");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"TEXT_JOIN_V1","POINT_FROM_LAT_LON_V1"})
  void constructorInputsAndNativeTypes(String kind) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    var leaf=(ObjectNode)model.at("/plan/leaves/1");
    boolean point=kind.startsWith("POINT");
    var spec=constructor(leaf,kind);
    proposal(v).putArray("dependsOn").add("sigla");
    proposal(v).set("constructor",spec.deepCopy());
    verifyProposal(v);
    ((ObjectNode)proposal(v).at("/constructor/inputs/1")).put("reader","GEOJSON_V1");
    assertThatThrownBy(()->verifyProposal(v)).hasMessage("CSV_NATIVE_READER");
    String csv=point?"sigla;titolo\n13.8;45,6\n":v.get("csv").asText();
    var check=compilePlan(v,csv);
    assertThat(check.at("/mapping/include/1/constructor")).isEqualTo(spec);
    var udp=check.at("/publication/extractionProfile/runtime/udp");
    assertThat(udp.at("/materialization/properties/1/datatype").asText()).isEqualTo(datatype(point?"geometry":"string"));
    if(point) {
      assertThat(udp.at("/spatial/geometry/sourceField")).isEqualTo(leaf.at("/target/propertyIri"));
      assertThat(udp.at("/spatial/geometry/canonicalSrid").intValue()).isEqualTo(4326);
      assertThat(udp.at("/spatial/geometry/crsPolicy/sourceAxisOrder").asText()).isEqualTo("XY");
      RowCsvAccessTest.restrict(model);
      var restricted=compilePlan(v,csv);
      var geometry=(ObjectNode)restricted.at("/publication/extractionProfile/runtime/udp/spatial/geometry");
      assertThat(geometry.path("accessLabel").asText()).isEqualTo("RESTRICTED");
      geometry.put("accessLabel","OPEN");
      assertThatThrownBy(()->RowPublication.executionPins(restricted.get("publication"),restricted.get("mapping"),
          v.at("/rounds/1/callback/manifest"))).hasMessage("ROW_EXECUTION_PINS");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
  void metadataUsesTheFixedDatasetAndAnOrdinaryProperty(boolean controlled) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    if (controlled) RowCsvAccessTest.restrict(model);
    else ((ObjectNode)model.at("/plan/roots")).put("dataset",RowV2.DATASET);
    ((ObjectNode)model.at("/plan/leaves/1/target")).put("node","dataset").put("role","METADATA");
    ((com.fasterxml.jackson.databind.node.ArrayNode)v.at("/terms/terms")).remove(3);
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var check=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(check.at("/mapping/projections").size()).isEqualTo(2);
    var projections=RowModel.index(check.at("/mapping/projections"),"node");
    var type=check.at("/mapping/scope/typeCode").asText();
    assertThat(projections.get("record").path("typeCode").asText()).isEqualTo(type);
    assertThat(projections.get("dataset").path("typeCode").asText()).isEqualTo(type+(controlled?"_DATASET":"_1"));
    assertThat(projections.get("dataset").path("resolutionStrategy").asText()).isEqualTo("SOURCE");
    assertThat(check.at("/publication/semanticReferenceBindings").findValuesAsText("semanticId")).doesNotContain(RowV2.DATASET);
    assertThat(check.at("/mapping/include/1/dataAccessLabel").asText()).isEqualTo(controlled?"RESTRICTED":"OPEN");
  }

  @Test void installTooLargeEvenWhenCheckFits() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    var source=model.get("source");
    String sep=source.at("/projection/delimiter").asText();
    var csv=new StringBuilder("sigla"+sep+"titolo\n");
    for(int i=0;i<10000;i++) csv.append(i).append(sep).append("ok\n");
    var raw=csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    model.set("source",RowCsv.source(source.get("sourceId").asText(),source.get("unitProfileRef"),
        source.get("schemaVersion").asText(),sep,raw));
    ((ObjectNode)model.at("/plan/groups/0")).put("id","g".repeat(34));
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    assertThatThrownBy(()->compile(v,raw)).hasMessage("CSV_INSTALL_SIZE");
  }

  @Test void attestationBytesCountAtTheBoundaryAndCheckRemainsBare() throws Exception {
    var v=produce();
    var check=(ObjectNode)v.get("check");
    var install=(ObjectNode)v.get("install");
    var proofs=install.at("/candidate/evidence/attestations");
    ((ObjectNode)proofs.get(1)).put("expiresAt","2030-01-01T12:00:00.123456Z");
    ((ObjectNode)install.at("/candidate/publication")).put("padding","");
    int remaining=MAX_BYTES-canonical(install).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    var padding="è".repeat(remaining/2)+"x".repeat(remaining%2);
    var pub=(ObjectNode)check.get("publication");
    pub.put("padding",padding);
    RowCsvCompiler.measure(check);
    assertThat(check.get("evidence").has("attestations")).isFalse();
    pub.put("padding",padding+"x");
    assertThatThrownBy(()->RowCsvCompiler.measure(check)).hasMessage("CSV_INSTALL_SIZE");
    pub.put("padding","è".repeat(MAX_BYTES/2));
    assertThatThrownBy(()->RowCsvCompiler.measure(check)).hasMessage("CSV_CHECK_SIZE");
  }

  @Test void preflightAlsoHasToFitBeforeReview() throws Exception {
    var check=(ObjectNode)produce().get("check");
    var now=java.time.Instant.parse("2026-01-15T09:00:00Z");
    var tooLarge=new RowPeriodicGrant.Profile("c".repeat(65536),hash(check),RowCsvGrant.CONTENT,now.plusSeconds(60));
    assertThatThrownBy(()->RowCsvGrant.preflight(check,tooLarge,now)).hasMessage("CSV_PREFLIGHT_SIZE");
  }

  @Test void foreignOrPartialCommandsFail() throws Exception {
    ObjectNode request=produce().get("request").deepCopy();
    for(String k:List.of("base","lot","commandHash","publicationId")) {
      var broken=request.deepCopy();
      broken.remove(k);
      assertThatThrownBy(()->RowCsvGrant.validate(broken)).isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(()->RowCsvGrant.validate(request.deepCopy().put("other",1))).isInstanceOf(IllegalArgumentException.class);
    ((ObjectNode)request.get("base")).put("visibleHash",hash(request));
    assertThatThrownBy(()->RowCsvGrant.validate(request)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void actualPublicationAndBothOwners() throws Exception {
    var path=Path.of("contracts/row-qualification/csv-execution.json");
    var actual=canonical(produce());
    if(Boolean.getBoolean("writeCsvVector")) Files.writeString(path,actual+"\n");
    var v=parse(Files.readAllBytes(path));
    // The disabled options must preserve the complete historical wire document.
    assertThat(Files.readString(path).stripTrailing()).isEqualTo(actual);
    assertThat(v.at("/preflight").size()).isEqualTo(14);
    assertThat(hash(v.get("check"))).isEqualTo(v.at("/preflight/candidateHash").asText());
    assertThat(v.at("/check/asset").size()).isEqualTo(4);
    assertThat(v.at("/install/candidate/asset")).isEqualTo(v.at("/install/asset"));
    assertThat(v.at("/pair/grant").size()).isEqualTo(26);
    for(String owner:java.util.List.of("ONBOARDING","AUTHORIZATION")) {
      assertThat(v.at("/"+owner+"/answer/grantHash").asText()).isEqualTo(hash(v.at("/pair/grant")));
      assertThat(v.at("/"+owner+"/installed/state").asText()).isEqualTo("INSTALLED");
    }
  }

  @Test void noClaimsWithoutReceiptOrMatchingHead() {
    var out=new java.util.HashMap<String,Object>();
    RowCsvExecution.describe(out,"APPROVED",null,null);
    assertThat(out).containsKeys("message","next").doesNotContainKeys("represented","publicationRef","canonicalType");
    assertThatThrownBy(()->RowCsvExecution.describe(out,"VISIBLE",null,null)).isInstanceOf(RuntimeException.class);
  }

  @Test void onlyTheFormatWarningsAreUnreadableCells() {
    var outcome=JSON.createObjectNode().put("represented",300);
    for (String k:List.of("excluded","blocks","anomalies")) outcome.putArray(k);
    var out=new HashMap<String,Object>();
    var scope=JSON.createObjectNode().put("bundleRef","ref").put("typeCode","kind");
    outcome.withArray("anomalies").addObject().put("field","a").put("code","REQUIRED").put("count",7);
    RowCsvExecution.describe(out,"PROMOTING",scope,outcome);
    assertThat((String)out.get("message")).endsWith("anomalie 7, blocchi 0.");
    assertThat(out).doesNotContainKey("unreadableColumns");
    outcome.withArray("anomalies").addObject().put("field","a").put("code","FORMAT").put("count",3);
    outcome.withArray("anomalies").addObject().put("field","b").put("code","FORMAT").put("count",2);
    RowCsvExecution.describe(out,"PROMOTING",scope,outcome);
    assertThat((String)out.get("message")).endsWith("anomalie 12, blocchi 0, celle illeggibili lasciate vuote: 5.");
    assertThat(((Map<?,?>)out.get("next")).get("userMessage")).isEqualTo(out.get("message"));
    assertThat(out).containsEntry("anomalies",12L).containsEntry("unreadable",5L)
        .containsEntry("unreadableColumns",List.of(Map.of("name","a","count",3L),Map.of("name","b","count",2L)));
  }

  @Test void routesUseRoleAndOperationForNewCsvOnly() {
    var k=new RowControlGateway.Key("t","new","AUTHORIZATION","UDP","HEAD");
    assertThat(RowControlGateway.csvKey(k).source()).isEqualTo("$CSV");
    assertThat(RowControlGateway.csvKey(k).producer()).isEqualTo("AUTHORIZATION");
  }

  @Test void visibleRequiresExactPromotionAndReportedCounts() throws Exception {
    var v=produce();
    var lot=v.at("/request/lot");
    var outcome=JSON.createObjectNode().put("status","COMPLETE").put("represented",1).put("rows",2);
    outcome.set("lot",lot);
    outcome.putArray("excluded").addObject().put("reason","test").put("count",1);
    outcome.putArray("blocks");
    outcome.putArray("anomalies").addObject().put("count",2);
    outcome.put("outcomeHash",hash(outcome));
    var head=RowCsvGrant.headQuery(lot);
    for(String k:List.of("sequenceNo","lotId","ingestionRunId")) head.set(k,lot.get(k));
    head.set("outcomeHash",outcome.get("outcomeHash"));
    head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
    assertThat(RowCsvGrant.promoted(outcome,head)).isTrue();
    var request=(ObjectNode)v.get("request");
    var base=(ObjectNode)request.get("base");
    assertThat(RowCsvExecution.reconcileHead(request,true,null,null,List.of(base,head))).isEqualTo(head);
    assertThat(RowCsvExecution.reconcileHead(request,true,head,outcome,List.of(head))).isEqualTo(head);
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,false,null,null,List.of(head)))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,true,head,outcome,List.of(base)))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(503));
    var other=head.deepCopy().put("outcomeHash",hash(head));
    other.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(other.get("outcomeHash"))));
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,true,null,outcome,List.of(other)))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,true,head,null,List.of(other)))
        .isInstanceOf(SecurityException.class);
    assertThat(RowCsvGrant.promoted(outcome,head.deepCopy().put("lotId",id(133)))).isFalse();
    assertThatThrownBy(()->RowCsvGrant.promoted(outcome,head.deepCopy().put("visibleHash",hash(head))))
        .isInstanceOf(IllegalArgumentException.class);
    var out=new HashMap<String,Object>();
    RowCsvExecution.describe(out,"VISIBLE",lot.get("scope"),outcome);
    assertThat(out).containsEntry("represented",1L).containsEntry("excluded",1L).containsEntry("anomalies",2L)
        .containsEntry("blocks",0).containsEntry("publicationRef",lot.at("/scope/bundleRef").asText())
        .containsEntry("canonicalType",lot.at("/scope/typeCode").asText());
    assertThat(((Map<?,?>)out.get("next")).get("action")).isEqualTo("DONE");
  }

  @Test void mismatchedAssetsUninstalledJobsAndExpiredGrantsAreRejected() throws Exception {
    var v=produce();
    var archive=v.at("/install/candidate");
    ObjectNode swapped=archive.get("asset").deepCopy();
    swapped.putArray("rowGroups").add("missing");
    assertThatThrownBy(()->RowLotCommands.install(UUID.randomUUID(),(ObjectNode)archive,swapped))
        .hasMessage("CSV_HASH");
    var p=(ObjectNode)v.get("preflight");
    var proofs=archive.at("/evidence/attestations");
    var job=(ObjectNode)v.at("/ONBOARDING/installed");
    RowPeriodicGrant.verifyJob(job,p,proofs.at("/1/attestationRef"));
    assertThatThrownBy(()->RowPeriodicGrant.verifyJob(job.put("state","READY"),p,proofs.at("/1/attestationRef")))
        .isInstanceOf(IllegalArgumentException.class);
    var now=java.time.Instant.parse("2026-01-15T10:00:00Z");
    assertThatThrownBy(()->RowCsvGrant.pair(p,(ObjectNode)v.get("request"),(ObjectNode)v.get("check"),proofs,
        (ObjectNode)v.at("/pair/grant/events"),now,now)).hasMessage("CSV_GRANT_BINDING");
    var grant=(ObjectNode)v.at("/pair/grant");
    assertThat(RowIngestionDecision.response(grant,"AUTHORIZATION",false).path("allowed").booleanValue()).isFalse();
  }

  @Test void bothReadCapabilitiesAreRegisteredForTheCurrentPolicy() throws Exception {
    var catalogue=JSON.readTree(Files.readAllBytes(Path.of("catalogue/row-model-v2-capabilities.json")));
    for(String owner:List.of("onboarding","authorization")) {
      var scope="ouf."+owner+".ingestion-decision.read";
      assertThat(catalogue.findValuesAsText("capabilityId")).containsOnlyOnce(scope);
    }
  }

  // The owners authorize these against the active policy. The CSV rules do not grant
  // them: each workload keeps its own grant, which needs a registered capability.
  @Test void standingServiceCapabilitiesAreRegisteredForTheCurrentPolicy() throws Exception {
    var catalogue=JSON.readTree(Files.readAllBytes(Path.of("catalogue/row-model-v2-capabilities.json")));
    for(var expected:Map.of("ouf.udp.lot-outcome.write","COMMAND","ouf.udp.lot.ingestion.head.read","READ",
        RowSemantic.READ,"READ","ouf.semantic.codelist.artifact.read","READ").entrySet()) {
      var found=new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
      for(var entry:catalogue) if(expected.getKey().equals(entry.at("/descriptor/capabilityId").asText())) found.add(entry);
      assertThat(found).as(expected.getKey()).singleElement().satisfies(entry->{
        assertThat(entry.path("ownerRef").asText()).isEqualTo(expected.getKey().split("\\.")[1]);
        assertThat(entry.at("/descriptor/operation").asText()).isEqualTo(expected.getValue());
        assertThat(entry.at("/descriptor/requiredScope").asText()).isEqualTo(expected.getKey());
        assertThat(entry.at("/descriptor/allowedActors")).isEqualTo(JSON.createArrayNode().add("SERVICE"));
      });
    }
  }

  @Test void partialAndOpenPairsNeverGoOnTheWire() throws Exception {
    ObjectNode pair=produce().get("pair").deepCopy();
    assertThat(RowIngestionDecision.wire(pair)).isNotEmpty();
    for(String key:List.of("grant","command")) {
      var bad=pair.deepCopy();
      bad.remove(key);
      assertThatThrownBy(()->RowIngestionDecision.wire(bad)).isInstanceOf(IllegalArgumentException.class);
    }
    for(String pointer:List.of("","/grant","/command","/grant/fileProof","/grant/lot")) {
      var bad=pair.deepCopy();
      ((ObjectNode)bad.at(pointer)).put("extra",true);
      assertThatThrownBy(()->RowIngestionDecision.wire(bad)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void ownReadOfBothUdpDocumentsAndNoConsentOnHeadDrift() throws Exception {
    var vector=produce();
    var channel=org.mockito.Mockito.mock(RowControlGateway.class);
    var worker=new RowCsvExecution(null,null,Optional.of(channel),null,null,null,null,null,null);
    var p=vector.get("preflight");
    String tenant=p.at("/scope/tenant").asText(),source=p.at("/scope/sourceId").asText();
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"tenant",tenant);
    var calls=new ArrayList<String>();
    org.mockito.Mockito.when(channel.csvCall(org.mockito.Mockito.eq(tenant),org.mockito.Mockito.eq(source),
        org.mockito.Mockito.anyString(),org.mockito.Mockito.eq("UDP"),org.mockito.Mockito.anyString(),
        org.mockito.Mockito.any(),org.mockito.Mockito.any())).thenAnswer(call->{
      var role=call.getArgument(2,String.class);
      var op=call.getArgument(4,String.class);
      calls.add(role+"/"+op);
      String key=op.toLowerCase(Locale.ROOT);
      assertThat(call.getArgument(5,ObjectNode.class)).isEqualTo(vector.path(role).path(key+"Query"));
      return vector.path(role).get(key);
    });
    java.util.function.Consumer<String> observe=role->org.springframework.test.util.ReflectionTestUtils.invokeMethod(
        worker,"observe",role,source,p,vector.at("/install/candidate/evidence/attestations"),vector.get("request"));
    observe.accept("ONBOARDING");
    ((ObjectNode)vector.get("AUTHORIZATION")).set("head",((ObjectNode)vector.at("/request/base")).deepCopy().put("partitionKey","foreign"));
    assertThatThrownBy(()->observe.accept("AUTHORIZATION")).hasMessage("CSV_HEAD");
    assertThat(calls).containsExactly("ONBOARDING/INSTALLED","ONBOARDING/HEAD","AUTHORIZATION/INSTALLED","AUTHORIZATION/HEAD");
  }

  @Test void ownPromotionBeforeLocalReceiptCanBeReconciled() throws Exception {
    var v=produce();
    var channel=org.mockito.Mockito.mock(RowControlGateway.class);
    var worker=new RowCsvExecution(null,null,Optional.of(channel),null,null,null,null,null,null);
    var p=v.get("preflight");
    String tenant=p.at("/scope/tenant").asText(),source=p.at("/scope/sourceId").asText();
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"tenant",tenant);
    var lot=v.at("/request/lot");
    var head=RowCsvGrant.headQuery(lot);
    for(String k:List.of("sequenceNo","lotId","ingestionRunId")) head.set(k,lot.get(k));
    head.put("outcomeHash",hash(lot));
    head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
    org.mockito.Mockito.when(channel.csvCall(org.mockito.Mockito.eq(tenant),org.mockito.Mockito.eq(source),
        org.mockito.Mockito.anyString(),org.mockito.Mockito.eq("UDP"),org.mockito.Mockito.anyString(),
        org.mockito.Mockito.any(),org.mockito.Mockito.any())).thenAnswer(call->
          "HEAD".equals(call.getArgument(4))?head:v.at("/ONBOARDING/installed"));
    Runnable observe=()->org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"observe","ONBOARDING",
        source,p,v.at("/install/candidate/evidence/attestations"),v.get("request"));
    observe.run();
    head.put("ingestionRunId",id(999));
    assertThatThrownBy(observe::run).hasMessage("CSV_HEAD");
  }

  @Test void grantEndpointAndDurablePublicationWorker() throws Exception {
    assertThat(Class.forName("it.comune.trieste.ouf.onboarding.application.RowCsvExecution")).isNotNull();
    assertThat(Files.readString(Path.of("src/main/java/it/comune/trieste/ouf/onboarding/api/RowAuthorityApi.java")))
        .contains("onboarding/lot-grants");
  }

  @Test void twoUnregisteredCsvShareTheSamePreparationButNotTheirGrants() throws Exception {
    var first=produce("Luna");
    var second=produce("Sole");
    var keys=new HashSet<RowControlGateway.Key>();
    var files=new HashSet<String>();
    for(var v:List.of(first,second)) {
      var facts=(ObjectNode)v.get("preflight");
      var candidate=(ObjectNode)v.get("check");
      String source=facts.at("/scope/sourceId").asText();
      keys.add(RowControlGateway.csvKey(new RowControlGateway.Key(facts.at("/scope/tenant").asText(),
          source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT")));
      var ref=candidate.at("/publication/extractionProfile/runtime/stagingRef").asText();
      CsvExecutionAccess.verifyCandidate(candidate,facts,ref);
      assertThatThrownBy(()->CsvExecutionAccess.verifyCandidate(candidate,facts,ref+"other")).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->CsvExecutionAccess.verifyCandidate(candidate,facts.deepCopy().put("candidateHash",hash(facts)),ref))
          .isInstanceOf(SecurityException.class);
      files.add(v.at("/pair/grant/fileProof/fileHash").asText());
      var pair=(ObjectNode)v.get("pair");
      RowCsvGrant.validatePair(pair);
      assertThat(v.at("/ONBOARDING/answer/grantHash")).isEqualTo(v.at("/AUTHORIZATION/answer/grantHash"));
      var lot=pair.at("/command/lot");
      var outcome=JSON.createObjectNode().put("status","COMPLETE").put("represented",2).put("rows",2);
      outcome.set("lot",lot);
      for(String k:List.of("blocks","anomalies","excluded")) outcome.putArray(k);
      outcome.put("outcomeHash",hash(outcome));
      var head=RowCsvGrant.headQuery(lot);
      for(String k:List.of("sequenceNo","lotId","ingestionRunId")) head.set(k,lot.get(k));
      head.set("outcomeHash",outcome.get("outcomeHash"));
      head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
      assertThat(RowCsvGrant.promoted(outcome,head)).isTrue();
      var out=new HashMap<String,Object>();
      RowCsvExecution.describe(out,"VISIBLE",lot.get("scope"),outcome);
      assertThat(out).containsEntry("state","VISIBLE").containsEntry("represented",2L);
    }
    assertThat(keys).hasSize(1);
    assertThat(files).hasSize(2);
    assertThatThrownBy(()->CsvExecutionAccess.verifyCandidate((ObjectNode)first.get("check"),
        (ObjectNode)second.get("preflight"),"staging://fixture/Luna")).isInstanceOf(SecurityException.class);
  }
}
