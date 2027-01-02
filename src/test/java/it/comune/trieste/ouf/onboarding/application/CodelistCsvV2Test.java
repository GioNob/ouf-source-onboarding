package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistCsvV2Test {
  @Test void receiptCountsMustFitObservedFrequencies() throws Exception {
    var v=vector("11-observed");
    var p=proposal(v.at("/published/rule"));
    var e=v.withObject("/evidence");
    var sample=e.withObject("/observations/0");
    var items=e.putArray("observations");
    for (int n:List.of(7,2,5,3)) {
      var item=sample.deepCopy().put("frequency",n);
      item.withObject("/input/0").put("original","v"+n);
      items.add(item);
    }
    var r=v.withObject("/receipt").put("status","INCOMPATIBLE").put("evidenceHash",hash(e));
    var rows=r.withObject("/rows").put("total",17).put("matched",0).put("unmatched",17);
    var distinct=r.withObject("/distinct").put("total",4).put("matched",0).put("unmatched",4);
    for (String key:List.of("ambiguous","conflicting","outOfPeriod")) {
      distinct.put(key,2);
      for (int n:List.of(5,12)) {
        rows.put(key,n);
        CodelistCsvV2.validate(p,e,r,null);
      }
      for (int n:List.of(4,13)) {
        rows.put(key,n);
        assertEquals("CODELIST_COVERAGE",assertThrows(IllegalArgumentException.class,
            ()->CodelistCsvV2.validate(p,e,r,null)).getMessage());
      }
      rows.put(key,0);
      distinct.put(key,0);
    }
  }

  static ObjectNode vector(String name) throws Exception {
    return parse(Files.readAllBytes(Path.of("contracts","ouf.codelist.v2","vectors",name+".json")));
  }

  static ObjectNode proposal(JsonNode rule) {
    var p=JSON.createObjectNode().put("contract","ouf.codelist.proposal.v2");
    for (String k:List.of("field","target","validity")) p.set(k,rule.required(k).deepCopy());
    var policy=p.putObject("labelPolicy");
    policy.putArray("languages").add("it").addNull();
    policy.putArray("kinds").add("PREF").add("ALT");
    var fields=p.putArray("fields");
    for (var route:rule.required("routes")) {
      var field=fields.addObject();
      field.set("field",route.required("field"));
      field.set("placeholders",route.required("placeholders").deepCopy());
    }
    p.set("ignoreEmpty",rule.at("/combination/ignoreEmpty").deepCopy());
    return p;
  }

  @Test void technicalPinOmitsPrivateClockAndAttestsOnlyProposalAndEvidence() throws Exception {
    var v=vector("11-observed");
    var stored=JSON.createObjectNode().put("sourceCurrent",true).put("observedDate","2024-06-01").put("confirmedDateField","day");
    stored.putArray("extensions").add("ouf.codelist.v2");
    var expected=JSON.createObjectNode();
    expected.putArray("extensions").add("ouf.codelist.v2");
    expected.putArray("classifications");
    assertEquals(expected,RowCsvPractice.technicalPin(stored,false));
    assertEquals(4,stored.size());
    var p=proposal(v.at("/published/rule"));
    var binding=JSON.createObjectNode().put("evidenceHash",hash(v.get("evidence")));
    binding.set("proposal",p);
    assertEquals(hash(binding),CodelistCheckpoint.attestation(p,hash(v.get("evidence"))));
  }

  @Test void grantDecisionHasExactlyTheLegacyFields() {
    var now=java.time.Instant.now();
    var grant=JSON.createObjectNode().put("expiresAt",now.minusSeconds(1).toString());
    grant.putArray("extensions").add("ouf.codelist.v2");
    var head=grant.putObject("events").putArray("ONBOARDING").addObject().put("revoked",false)
        .put("sequence",1).put("version","v").put("effectiveAt",now.minusSeconds(10).toString());
    head.putObject("scope");
    var expected=JSON.createObjectNode().put("producer","ONBOARDING").put("recipient","INGESTION_RUNTIME")
        .put("grantHash",hash(grant)).put("allowed",true).put("expiresAt",grant.get("expiresAt").asText());
    for (String key:List.of("sequence","version","scope","effectiveAt")) expected.set(key,head.get(key));
    assertEquals(expected,RowIngestionDecision.response(grant,"ONBOARDING",true));
    var until=now.plusSeconds(60);
    assertEquals(expected.put("effectiveAt",now.toString()).put("expiresAt",until.toString()).put("consentExpiresAt",until.toString()),
        RowIngestionDecision.renewed(grant,"ONBOARDING",until,until,now));
  }

  @Test void jointTransientStatusesKeepPressureAndOnlyExplicitRefusalsEndTheRequest() {
    var headers=java.net.http.HttpHeaders.of(Map.of("Retry-After",List.of("7200")),(k,v)->true);
    for (int code:List.of(401,403,404,408,425,429,500,502,503,504,599)) {
      var failure=assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.jointStatus(code,headers));
      if(code==401 || code==403) assertEquals("ACCESS",RowRetry.reason(failure));
      assertTrue(failure.transientFailure());
      assertFalse(RowRetry.definitive(failure));
      assertEquals(7200,failure.retryAfter().toSeconds());
    }
    // Even a value outside the integer range saturates at 31 days.
    var absurd=java.net.http.HttpHeaders.of(Map.of("Retry-After",List.of("99999999999999999999")),(k,v)->true);
    assertEquals(2678400,assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.jointStatus(503,absurd)).retryAfter().toSeconds());
    for (int code:List.of(400,409,410,422))
      assertTrue(RowRetry.definitive(assertThrows(SourceApiFetchPort.Failure.class,()->RowSemantic.jointStatus(code,headers))));
  }

  @Test void jointCatalogHasNoStageAndReadinessRequiresLegacyEcho() throws Exception {
    assertEquals("{\"extensions\":[\"ouf.codelist.v2\"]}",canonical(RowSemantic.jointCatalogRequest()));
    var recovery=mock(SourceApiRecovery.class);
    var client=mock(java.net.http.HttpClient.class);
    var gateway=new RowSemantic(recovery,"catalog","assess","","test");
    var url="https://semantic.invalid/verify";
    for (var entry:Map.<String,Object>of("joint",true,"v2",true,"codes",false,"codelistUrl",url,"http",client).entrySet())
      org.springframework.test.util.ReflectionTestUtils.setField(gateway,entry.getKey(),entry.getValue());
    var answer=mock(java.net.http.HttpResponse.class);
    var ssl=mock(javax.net.ssl.SSLSession.class);
    when(ssl.getLocalCertificates()).thenReturn(new java.security.cert.Certificate[1]);
    when(answer.sslSession()).thenReturn(Optional.of(ssl));
    when(answer.statusCode()).thenReturn(204);
    var scope=hash(JSON.createArrayNode().add("test").add("resource"));
    when(answer.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of(
        "OUF-Ready-Scope",List.of(scope),"OUF-Ready-Cause",List.of("SOURCE_UNAVAILABLE"),
        "OUF-Ready-Epoch",List.of("3"),"OUF-Ready-Profile",List.of("ouf.codelist.v1")),(k,v)->true));
    when(client.send(any(),any())).thenAnswer(call->{
      var request=call.getArgument(0,java.net.http.HttpRequest.class);
      assertEquals(url,request.uri().toString());
      assertEquals("HEAD",request.method());
      assertEquals(Map.of("OUF-Ready-Scope",List.of(scope),"OUF-Ready-Cause",List.of("SOURCE_UNAVAILABLE"),
          "Cache-Control",List.of("no-cache")),request.headers().map());
      return answer;
    });
    gateway.checkCodelistDependencies();
    var callback=org.mockito.ArgumentCaptor.forClass(SourceApiRecovery.Readiness.class);
    verify(recovery).probe(eq("test"),startsWith("codelist-v2:"),callback.capture());
    assertEquals(3,callback.getValue().check("resource","SOURCE_UNAVAILABLE"));
  }

  @Test void closedProposalAndEveryRouteMustDescendFromOfferedFields() throws Exception {
    var rule=vector("08-intersection").withObject("/published/rule");
    var p=proposal(rule);
    for (var route:rule.get("routes")) if (route.has("labelPolicy")) p.set("labelPolicy",route.get("labelPolicy"));
    CodelistCsvV2.descendant(p,rule);
    var extra=p.deepCopy();
    extra.putArray("routes");
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.descendant(extra,rule));
    var other=p.deepCopy();
    other.withObject("/target").put("rangeIri","urn:fixture:other");
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.descendant(other,rule));
    var bad=rule.deepCopy();
    bad.withObject("/routes/1").putArray("placeholders").add("-");
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.descendant(p,bad));
    var hidden=rule.deepCopy();
    hidden.withObject("/routes/1").put("field","other");
    hidden.putArray("dependsOn").add("other");
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.descendant(p,hidden));
    var changed=rule.deepCopy();
    changed.withObject("/routes/0").put("criterion","LABEL").putObject("labelPolicy");
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.descendant(p,changed));
    var optional=rule.deepCopy();
    optional.withObject("/combination").putArray("ignoreEmpty").add(rule.at("/routes/1/field"));
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.descendant(p,optional));
    var dated=vector("10-time").withObject("/published/rule");
    dated.remove("identityPolicy");
    var datedProposal=proposal(dated);
    CodelistCsvV2.descendant(datedProposal,dated);
    dated.putArray("dependsOn");
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.descendant(datedProposal,dated));
  }

  @Test void negativeReceiptMustBelongToAbstentionAndCannotLeakDetails() throws Exception {
    var v=vector("11-observed");
    var p=proposal(v.at("/published/rule"));
    var receipt=v.withObject("/receipt").put("status","INCOMPATIBLE");
    for (String k:List.of("rows","distinct")) receipt.withObject("/"+k).put("matched",0).put("unmatched",1);
    var reply=JSON.createObjectNode();
    reply.putArray("extensions").add("ouf.codelist.v2");
    reply.set("receipt",receipt);
    var summary=CodelistCsvV2.summary(receipt).put("status","ABSTAINED").put("reason","INCOMPATIBLE");
    reply.set("summary",summary.deepCopy().put("explanation","private"));
    var abstention=assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.response(p,v.get("evidence"),reply));
    assertEquals(summary,abstention.summary);
    reply.withObject("/summary").put("reason","PRIVATE");
    assertEquals("CODELIST_ABSTENTION",assertThrows(CodelistPractice.Abstention.class,
        ()->CodelistCsvV2.response(p,v.get("evidence"),reply)).summary.get("reason").asText());
    reply.withObject("/summary").remove("reason");
    assertEquals("CODELIST_ABSTENTION",assertThrows(IllegalArgumentException.class,
        ()->CodelistCsvV2.response(p,v.get("evidence"),reply)).getMessage());
    reply.set("published",v.get("published"));
    assertEquals("CODELIST_ABSTENTION",assertThrows(IllegalArgumentException.class,
        ()->CodelistCsvV2.response(p,v.get("evidence"),reply)).getMessage());
  }

  // The exchange contract closes the summary: the chatbot can read it only with every member present.
  @Test void everySummaryCarriesTheClosedExchangeShape() throws Exception {
    var v=vector("11-observed");
    var positive=CodelistCsvV2.summary(v.get("receipt"));
    var pending=CodelistCsvV2.pending(proposal(v.at("/published/rule")),"LIMIT").summary;
    var members=new java.util.TreeSet<>(List.of("contract","field","distinct","rows","route","meaning","explanation","status"));
    var names=new java.util.TreeSet<String>();
    positive.fieldNames().forEachRemaining(names::add);
    assertEquals(members,names);
    names.clear();
    members.add("reason");
    pending.fieldNames().forEachRemaining(names::add);
    assertEquals(members,names);
    for (var s:List.of(positive,pending)) for (String key:List.of("rows","distinct")) assertEquals(7,s.get(key).size());
  }

  @Test void publishedRuleSurvivesReviewAndCannotBeReplacedByIdentity() throws Exception {
    var published=vector("11-observed").withObject("/published");
    var basis=JSON.createObjectNode();
    var leaf=basis.putObject("plan").putArray("leaves").addObject();
    leaf.set("codelist",published);
    assertTrue(CodelistPractice.present(basis));
    published.withObject("/rule").putObject("identityPolicy");
    assertThrows(IllegalArgumentException.class,()->CodelistPractice.present(basis));
  }

  @Test void callbackRequiresThePracticeVersion() throws Exception {
    var basis=JSON.createObjectNode();
    basis.putObject("plan").putArray("leaves").addObject().set("codelist",vector("11-observed").get("published"));
    var body=JSON.createObjectNode();
    body.putArray("extensions").add(CodelistProfiles.V2);
    RowModelService.checkCallbackNegotiation(body,basis,true,null,null);
    for (String other:List.of(CodelistPractice.PROFILE,CodelistProfiles.V2)) {
      body.putArray("extensions").add(other);
      if (other.equals(CodelistProfiles.V2)) body.withArray("extensions").add(other);
      assertThrows(IllegalArgumentException.class,()->RowModelService.checkCallbackNegotiation(body,basis,true,null,null));
    }
  }

  @Test void summaryCarriesOnlyCountsAndProse() throws Exception {
    var r=vector("08-intersection").withObject("/receipt");
    var summary=CodelistEvidence.summary(r);
    assertEquals(8,summary.size());
    assertTrue(summary.get("rows").equals(r.get("rows")));
    var receiptHash=hash(r);
    summary.withObject("/rows").put("total",0);
    assertEquals(receiptHash,hash(r));
    r.withObject("/rows").put("conflicting",r.at("/rows/unmatched").intValue()+1);
    assertThrows(IllegalArgumentException.class,()->CodelistEvidence.summary(r));
  }
  @Test void jointTuplesAreExactAndDatesNeverFallBack() throws Exception {
    var rule=vector("08-intersection").withObject("/published/rule");
    String first=rule.at("/routes/0/field").asText(),second=rule.at("/routes/1/field").asText();
    var columns=JSON.createObjectNode();
    columns.putArray(first).add(" 00").add(" 00").add(" 00").add(" 00").addNull();
    columns.putArray(second).add("x").add("y").add("x").add("x").add("x");
    columns.putArray("day").add("2001-02-03").add("2001-02-03").add("2001-02-03").addNull().add("?");
    rule.withArray("dependsOn").add("day");
    rule.set("validity",vector("10-time").withObject("/published/rule/validity").put("field","day"));
    var proposal=proposal(rule);
    var context=vector("11-observed").withObject("/evidence/context");
    var e=CodelistCsvV2.collect(context,proposal,columns,5);
    assertEquals(4,e.path("observations").size());
    assertEquals(2,e.at("/observations/0/frequency").intValue());
    assertTrue(e.at("/observations/0/input/0/original").equals(columns.at("/"+first+"/0")));
    assertTrue(e.at("/observations/2/input/2/original").isNull());
    assertTrue(e.at("/observations/3/input/2/original").equals(columns.at("/day/4")));
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.collect(context,proposal,columns,4));
    columns.withArray(first).set(4,JSON.getNodeFactory().textNode("a".repeat(4097)));
    var blocked=assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.collect(context,proposal,columns,5));
    assertEquals("ORIGINAL_LIMIT",blocked.summary.path("reason").textValue());
    assertFalse(canonical(blocked.summary).contains("aaa"));
  }

  @Test void evidenceAndDateLimitsNameOnlyTheAffectedField() throws Exception {
    var v=vector("11-observed");
    var p=proposal(v.at("/published/rule"));
    var columns=JSON.createObjectNode();
    String field=p.get("field").asText();
    var values=columns.putArray(field);
    String prefix="x".repeat(4090);
    for(int i=0;i<4100;i++) values.add(prefix+i);
    var limit=assertThrows(CodelistPractice.Abstention.class,
        ()->CodelistCsvV2.collect(v.withObject("/evidence/context"),p,columns,4100));
    assertEquals("EVIDENCE_LIMIT",limit.summary.path("reason").asText());
    assertEquals(Set.of(field),limit.fields());
    var validity=JSON.createObjectNode().put("field",field);
    var dates=assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.date(JSON.createObjectNode(),
        validity,Map.of(field,JSON.createObjectNode().put("action","INCLUDE")),columns));
    assertEquals("DATE_NOT_RECOGNIZED",dates.summary.path("reason").asText());
  }

  @Test void pinRequiresAuthorityForObservationAndField() throws Exception {
    var args=JSON.createObjectNode().put("sourceCurrent",true);
    args.putArray("extensions").add(CodelistProfiles.V2);
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.selection(args,false));
    var pin=CodelistCsvV2.selection(args,true);
    var observed=vector("11-observed").withObject("/published/rule/validity");
    pin.set("observedDate",observed.get("observedDate"));
    var leaves=new HashMap<String,JsonNode>();
    var columns=JSON.createObjectNode();
    CodelistCsvV2.date(pin,observed,leaves,columns);
    pin.put("sourceCurrent",false);
    assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.date(pin,observed,leaves,columns));
    var field=vector("10-time").withObject("/published/rule/validity").put("field","day");
    columns.putArray("day").add("2000-02-29").addNull();
    assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.date(pin,field,leaves,columns));
    pin.put("confirmedDateField","day");
    leaves.put("day",JSON.createObjectNode().put("action","INCLUDE").put("reader","DATE_ISO_V1"));
    CodelistCsvV2.date(pin,field,leaves,columns);
    pin.put("sourceCurrent",true);
    assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.date(pin,observed,leaves,columns));
  }

  @Test void openingWithoutChoiceTakesTheDateFromEachProposal() throws Exception {
    var pin=CodelistCsvV2.selection(CodelistProfiles.V2);
    CodelistProfiles.requireVersion(pin,CodelistProfiles.V2);
    var observed=vector("11-observed").withObject("/published/rule/validity");
    pin.set("observedDate",observed.get("observedDate"));
    var leaves=new HashMap<String,JsonNode>();
    var columns=JSON.createObjectNode();
    CodelistCsvV2.date(pin,observed,leaves,columns);
    observed.put("observedDate","1999-01-01");
    assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.date(pin,observed,leaves,columns));
    var fixed=JSON.createObjectNode().put("clock","FIXED_DATE").put("date","2026-12-23");
    CodelistCsvV2.date(pin,fixed,leaves,columns);
    var field=vector("10-time").withObject("/published/rule/validity").put("field","day");
    columns.putArray("day").add("2000-02-29").addNull();
    assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.date(pin,field,leaves,columns));
    leaves.put("day",JSON.createObjectNode().put("action","INCLUDE").put("reader","DATE_ISO_V1"));
    CodelistCsvV2.date(pin,field,leaves,columns);
  }

  @Test void immutableVerificationAndProfileOnBothReaders() throws Exception {
    var v=vector("11-observed");
    var c=v.withObject("/published");
    var p=proposal(c.get("rule"));
    var e=v.withObject("/evidence");
    CodelistCsvV2.validate(p,e,v.required("receipt"),c);
    var r=v.withObject("/receipt");
    r.put("evidenceHash",hash(p));
    c.withObject("/verification").put("receiptHash",hash(r));
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.validate(p,e,r,c));
    var mapping=JSON.createObjectNode();
    mapping.putArray("include").addObject().set("codelist",c);
    var facts=JSON.createObjectNode();
    CodelistProfiles.attach(facts,mapping);
    var proofs=JSON.createArrayNode();
    for (int i=0;i<2;i++) proofs.addObject().put("attestationRef",UUID.randomUUID().toString())
        .putArray("extensions").add(CodelistProfiles.V2);
    facts.put("candidateHash",hash(c)).putObject("scope").put("sourceId","s").put("tenant","t").put("bundleRef","b");
    var query=RowCsvGrant.installedQuery(facts,proofs);
    assertEquals(CodelistProfiles.V2,query.at("/extensions/0").textValue());
    ((ObjectNode)proofs.get(0)).putArray("extensions").add(CodelistPractice.PROFILE);
    assertThrows(IllegalArgumentException.class,()->RowCsvGrant.installedQuery(facts,proofs));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void frozenFileThroughSemanticPublicationInstallationAndGrant(boolean third) throws Exception {
    var profile=third?CodelistProfiles.V3:CodelistProfiles.V2;
    var fixture=new RowCsvSemanticFixture();
    var basis=fixture.real;
    var source=basis.get("source");
    var names=new ArrayList<String>();
    source.at("/projection/header").forEach(n->names.add(n.asText()));
    var sep=source.at("/projection/delimiter").asText();
    var raw=(String.join(sep,names)+"\n"+String.join(sep,"1","A","X")+"\n"+String.join(sep,"2","B","Y")+"\n")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var frozen=RowCsv.source(source.get("sourceId").asText(),source.get("unitProfileRef"),source.get("schemaVersion").asText(),sep,raw);
    basis.set("source",frozen);
    ((ObjectNode)basis.at("/evidence/0")).set("detail",frozen.at("/observed/fileHash"));
    var leaf=(ObjectNode)basis.at("/plan/leaves/1");
    var v=third?parse(Files.readAllBytes(Path.of("contracts/ouf.codelist.v3/vectors/11-observed.json"))):vector("11-observed");
    var published=v.withObject("/published");
    var rule=published.withObject("/rule");
    for (String key:List.of("propertyIri","node")) rule.withObject("/target").set(key,leaf.at("/target/"+key));
    rule.set("field",leaf.get("field"));
    ((ObjectNode)rule.at("/routes/0")).set("field",leaf.get("field"));
    rule.set("publicationSetId",basis.at("/catalog/publicationSetId"));
    rule.set("valueMapRef",leaf.get("valueMapRef"));
    published.put("ruleHash",hash(rule));
    var pin=JSON.createObjectNode().put("sourceCurrent",true).put("version",1)
        .put("practiceRef",UUID.randomUUID().toString()).put("profileHash",hash(frozen));
    pin.putArray("extensions").add(profile);
    pin.set("observedDate",rule.at("/validity/observedDate"));
    pin.set("sourceId",source.get("sourceId"));
    pin.set("generation",rule.get("generation"));
    for (String k:List.of("tenant","catalog")) pin.set(k,basis.get(k));
    leaf.remove("valueMapRef");
    leaf.set("dependsOn",rule.get("dependsOn"));
    var original=proposal(rule);
    if (third) original.put("contract",CodelistCsvV2.PROPOSAL3);
    original.withObject("/target").put("schemeIri","urn:fixture:proposed");
    original.withArray("fields").addObject().put("field",names.get(2)).putArray("placeholders").add("-");
    original.withArray("ignoreEmpty").add(names.get(2));
    leaf.set("codelist",original);
    var saved=CodelistCsvV2.proposals(basis);
    ((ObjectNode)basis.get("plan")).putArray("valueMaps");
    var semantic=mock(RowSemantic.class);
    when(third?semantic.thirdEnabled():semantic.jointEnabled()).thenReturn(true);
    when(semantic.checkpoint(any(),any(),eq(false),any())).thenReturn(mock(CodelistCheckpoint.class));
    when(semantic.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      CodelistProfiles.requireVersion(request,profile);
      assertEquals(7,request.size());
      assertEquals(profile,request.path("contract").asText());
      assertEquals(original,request.required("proposal"));
      for (String k:List.of("profileId","profileVersion")) assertEquals(frozen.at("/unitProfileRef/"+k),request.required(k));
      assertEquals(source.get("sourceId"),request.required("sourceId"));
      var e=request.required("evidence");
      CodelistCsvV2.schema(original).part("evidence",e);
      assertEquals(2,e.get("observations").size());
      var receipt=v.withObject("/receipt");
      receipt.setAll((ObjectNode)e.get("context"));
      receipt.set("field",leaf.get("field"));
      receipt.put("evidenceHash",hash(e)).put("ruleHash",hash(rule));
      for (String k:List.of("rows","distinct")) receipt.withObject("/"+k).put(third?"positive":"matched",2).put("total",2);
      published.withObject("/verification").put("receiptHash",hash(receipt));
      var reply=JSON.createObjectNode();
      reply.set("extensions",request.get("extensions"));
      reply.set("summary",CodelistCsvV2.summary(receipt));
      reply.set("receipt",receipt);
      reply.set("published",published);
      return reply;
    });
    when(semantic.terms(anyString(),any())).thenAnswer(call->{
      var request=call.getArgument(1,ObjectNode.class);
      var expected=JSON.createObjectNode();
      expected.set("catalog",pin.get("catalog"));
      expected.set("generation",pin.get("generation"));
      expected.putArray("terms").add(rule.at("/target/schemeIri"));
      assertEquals(expected,request);
      var term=expected.putArray("terms").addObject().put("artifactType","VOCABULARY").put("semanticVersion","1");
      term.set("semanticId",rule.at("/target/schemeIri"));
      for (String key:List.of("publicationSetId","revisionId")) term.set(key,rule.get(key));
      return expected;
    });
    var columns=RowCsvFiles.columns(basis,raw);
    var mixed=basis.deepCopy();
    ((ObjectNode)mixed.at("/plan/leaves/2")).putObject("codelist").put("contract",CodelistPractice.PROPOSAL);
    assertThrows(IllegalArgumentException.class,()->CodelistPractice.verifyCsv(mixed,pin,columns,semantic,()->{},null));
    assertEquals(0,mockingDetails(semantic).getInvocations().stream()
        .filter(call->call.getMethod().getName().equals("codelistCsv")).count());
    var abstain=mock(RowSemantic.class);
    when(third?abstain.thirdEnabled():abstain.jointEnabled()).thenReturn(true);
    var checkpoint=mock(CodelistCheckpoint.class);
    when(abstain.checkpoint(any(),any(),eq(false),any())).thenReturn(checkpoint);
    var noRule=JSON.createObjectNode();
    noRule.putArray("extensions").add(profile);
    var summary=noRule.putObject("summary").put("contract",third?"ouf.codelist.summary.v3":"ouf.codelist.summary.v2").put("status","ABSTAINED")
        .put("reason","AMBIGUOUS_SCHEME").put("field",leaf.get("field").asText());
    var inconsistent=noRule.deepCopy();
    var badReceipt=v.withObject("/receipt").deepCopy();
    badReceipt.withObject("/rows").put(third?"positive":"matched",0);
    inconsistent.set("receipt",badReceipt);
    when(abstain.codelistCsv(anyString(),any(),any())).thenReturn(inconsistent,noRule);
    var uncovered=basis.deepCopy();
    assertTrue(CodelistPractice.verifyCsv(uncovered,pin,columns,abstain,()->{},null).isEmpty());
    assertFalse(uncovered.at("/plan/leaves/1").has("codelist"));
    assertEquals("IDENTITY",uncovered.at("/plan/leaves/1/reader").asText());
    verify(checkpoint).advance(any(),anyString(),anyInt(),eq("ABSTAINED"));
    clearInvocations(checkpoint);
    var refusal=assertThrows(CodelistPractice.Abstention.class,
        ()->CodelistPractice.verifyCsv(basis.deepCopy(),pin,columns,abstain,()->{},null));
    assertEquals("ABSTAINED",refusal.summary.path("status").asText());
    assertEquals("AMBIGUOUS_SCHEME",refusal.summary.path("reason").asText());
    assertEquals(0,refusal.summary.at("/rows/total").intValue());
    assertTrue(refusal.summary.path("explanation").isTextual());
    verify(checkpoint).advance(any(),anyString(),eq(0),eq("ABSTAINED"));
    if (!third) {
      var pair=basis.deepCopy();
      var extra=leaf.deepCopy().put("field",names.getFirst());
      extra.withObject("/codelist").put("field",names.getFirst());
      extra.withObject("/codelist/fields/0").put("field",names.getFirst());
      pair.withArray("/plan/leaves").set(0,extra);
      var input=columns.deepCopy();
      ((ObjectNode)input).putArray(names.getFirst()).add("x".repeat(4097)).add("2");
      assertEquals(1,CodelistPractice.verifyCsv(pair,pin,input,semantic,()->{},null).size());
      assertFalse(extra.has("codelist"));
      assertTrue(CodelistPractice.verified(pair.at("/plan/leaves/1")));
    }
    var receipts=CodelistPractice.verifyCsv(basis,pin,columns,semantic,()->{},null);
    assertEquals(1,receipts.size());
    var unpinned=rule.deepCopy();
    unpinned.put("revisionId",UUID.randomUUID().toString());
    assertThrows(IllegalArgumentException.class,()->CodelistCsvV2.admitted(pin,unpinned,semantic,()->{}));
    RowSchema.csvPlan(basis,false);
    var cmd=JSON.createObjectNode();
    cmd.set("basis",basis);
    var model=(ObjectNode)fixture.attest(cmd,true).get("model");
    var now=java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    var until=now.plusSeconds(600);
    var terms=fixture.configuration(model,pin);
    var approval=new RowCsvCompiler.Approval(UUID.fromString(pin.get("practiceRef").asText()),UUID.randomUUID(),
        UUID.randomUUID(),hash(model),3,model,fixture.manifest,terms,rule.get("generation").asText(),"fixture",now,"test","policy");
    var check=RowCsvCompiler.compile(new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(JSON)),approval,raw);
    var mapping=check.get("mapping");
    ObjectNode expectedModel=published.deepCopy();
    expectedModel.set("evidenceRef",receipts.get(0).get("evidenceRef"));
    assertTrue(expectedModel.equals(check.at("/evidence/model/plan/leaves/1/codelist")));
    var expectedBundle=published.deepCopy();
    var approved=check.at("/mapping/model/approval").<ObjectNode>deepCopy();
    approved.put("decisionId",approval.decision().toString()).put("decision","APPROVE").put("delegateAdditiveUpdates",false);
    expectedBundle.set("approval",approved);
    assertTrue(expectedBundle.equals(check.at("/mapping/include/1/codelist")));
    assertThrows(IllegalArgumentException.class,()->RowSchema.CodesV2.MODEL.descriptor(published));
    assertThrows(IllegalArgumentException.class,()->RowSchema.CodesV2.BUNDLE.descriptor(published));
    assertThrows(IllegalArgumentException.class,()->RowSchema.CodesV2.BUNDLE.descriptor(
        expectedBundle.deepCopy().set("evidenceRef",expectedModel.required("evidenceRef"))));
    var facts=RowCsvGrant.preflight(check,new RowPeriodicGrant.Profile("worker",hash(pin),RowCsvGrant.CONTENT,until),now);
    var worker=new RowCsvExecution(null,null,Optional.empty(),null,null,null,null,null,null);
    org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"verifyPreflight",check,facts);
    var ack=JSON.createObjectNode().put("preflightHash",hash(facts));
    RowControlGateway.preflightAck(facts,ack);
    ack.putArray("extensions").add(profile);
    assertThrows(IllegalArgumentException.class,()->RowControlGateway.preflightAck(facts,ack));
    var archive=check.deepCopy();
    var proofs=archive.withObject("/evidence").putArray("attestations");
    for (String name:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=proofs.addObject().put("consumer",name).put("compatible",true).put("expiresAt",until.toString())
          .put("attestationRef","UDP".equals(name)?UUID.randomUUID().toString():"ingestion:"+hash(check).substring(7));
      CodelistProfiles.attach(proof,mapping);
      for (String k:List.of("configurationHash","configRevision","bundleHash")) proof.set(k,mapping.get(k));
    }
    var install=RowLotCommands.install(UUID.randomUUID(),archive,check.get("asset"));
    assertFalse(install.has("extensions"));
    var query=RowCsvGrant.installedQuery(facts,proofs);
    RowPeriodicGrant.verifyJob(query.deepCopy().put("state","INSTALLED"),facts,proofs.at("/1/attestationRef"),profile);
    var request=JSON.createObjectNode().put("publicationId",UUID.randomUUID().toString());
    var lot=request.putObject("lot").put("partitionKey","part-0").put("sequenceNo",1).putNull("baseVisibleHash")
        .put("lotId",UUID.randomUUID().toString()).put("ingestionRunId",UUID.randomUUID().toString());
    lot.set("revision",model.get("revision"));
    for (String k:List.of("scope","bundleHash")) lot.set(k,facts.get(k));
    request.put("commandHash",hash(RowPeriodicGrant.command(lot)));
    var base=RowCsvGrant.headQuery(lot).put("sequenceNo",0);
    for (String k:List.of("lotId","ingestionRunId","visibleHash","outcomeHash")) base.putNull(k);
    request.set("base",base);
    var events=JSON.createObjectNode();
    for (String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      var event=events.putArray(owner).addObject().put("revoked",false).put("sequence",1)
          .put("effectiveAt",now.toString()).put("version",approval.practice().toString());
      event.set("eventId",request.get("publicationId"));
      event.set("scope",facts.get("scope"));
      for (String k:List.of("tenant","sourceId")) event.set(k,facts.get("scope").get(k));
    }
    installedRereadWaits(check,facts,request,proofs,query);
    var pair=RowCsvGrant.pair(facts,request,check,proofs,events,until,now);
    RowCsvGrant.verifyOriginal(pair,facts,request,check,events);
    for (var message:List.of(check.get("publication"),check.get("evidence"),facts,query,pair.get("grant")))
      CodelistProfiles.requireVersion(message,profile);
    pair.withObject("/grant").putArray("extensions").add(CodelistPractice.PROFILE);
    assertThrows(IllegalArgumentException.class,()->RowCsvGrant.verifyOriginal(pair,facts,request,check,events));
    ((ObjectNode)proofs.get(0)).remove("extensions");
    assertThrows(IllegalArgumentException.class,()->RowLotCommands.install(UUID.randomUUID(),archive,check.get("asset")));
    // A confirmed rename starts from the verified model: the lists go back to what the person chose, then pass again.
    var renamed=RowDraft.successor(basis);
    assertEquals("CODELIST_VERSION_UNSUPPORTED",assertThrows(IllegalArgumentException.class,
        ()->CodelistPractice.verifyCsv(renamed.deepCopy(),pin,columns,semantic,()->{},null)).getMessage());
    var chosen=CodelistPractice.unverified(renamed,saved);
    assertEquals(chosen,CodelistPractice.unverified(chosen,saved));
    var again=chosen.deepCopy();
    assertEquals(1,CodelistPractice.verifyCsv(again,pin,columns,semantic,()->{},null).size());
    assertNotEquals(hash(renamed),hash(again));
    assertEquals(hash(chosen),hash(CodelistPractice.unverified(again,saved)));
    CodelistPractice.reset(basis,saved);
    assertEquals(original,leaf.get("codelist"));
  }

  private static void installedRereadWaits(ObjectNode check,ObjectNode facts,ObjectNode request,JsonNode proofs,ObjectNode query) {
    var tenant=facts.at("/scope/tenant").asText();
    var source=facts.at("/scope/sourceId").asText();
    var db=mock(org.springframework.jdbc.core.simple.JdbcClient.class);
    var stmt=mock(org.springframework.jdbc.core.simple.JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(stmt);
    var acknowledged=mock(org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec.class);
    when(stmt.query(String.class)).thenReturn(acknowledged);
    when(acknowledged.optional()).thenReturn(Optional.of("ACK"));
    var inactive=mock(org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec.class);
    when(stmt.query(Boolean.class)).thenReturn(inactive);
    when(inactive.single()).thenReturn(false);
    var channel=mock(RowControlGateway.class);
    when(channel.csvProfile(tenant,source)).thenReturn(new RowControlGateway.PreflightRoute(null,"binding"));
    when(channel.csvCall(eq(tenant),eq(source),eq("ONBOARDING"),eq("UDP"),eq("INSTALLED"),eq(query),any()))
        .thenReturn(query.deepCopy().put("state","INCOMPLETE"));
    var worker=new RowCsvExecution(db,null,Optional.of(channel),null,null,null,null,null,null);
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"tenant",tenant);
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"practice",mock(RowCsvPractice.class));
    var row=Map.<String,Object>of("practice_id",UUID.randomUUID(),"phase","INSTALLED","routes_binding","binding",
        "facts",canonical(facts),"candidate",canonical(check),"proofs",canonical(JSON.createObjectNode().set("items",proofs)));
    var wait=assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,()->
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"observeAll",source,row,request,List.of("ONBOARDING"),null,null));
    assertEquals("CSV_PENDING",wait.code());
    verify(channel).csvCall(eq(tenant),eq(source),eq("ONBOARDING"),eq("UDP"),eq("INSTALLED"),eq(query),any());
    verify(stmt,never()).update();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void noSamplingAtDistinctLimitAndVersionedAckOnResume(boolean third) throws Exception {
    var profile=third?CodelistProfiles.V3:CodelistProfiles.V2;
    var v=third?parse(Files.readAllBytes(Path.of("contracts/ouf.codelist.v3/vectors/11-observed.json"))):vector("11-observed");
    var rule=v.at("/published/rule");
    var p=proposal(rule);
    if (third) p.put("contract",CodelistCsvV2.PROPOSAL3);
    var context=v.withObject("/evidence/context");
    var columns=JSON.createObjectNode();
    var values=columns.putArray(rule.get("field").asText());
    for (int i=0;i<8193;i++) values.add(Integer.toString(i));
    var rejected=assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.collect(context,p,columns,8193));
    assertEquals("DISTINCT_LIMIT",rejected.summary.path("reason").textValue());
    values.remove(8192);
    var e=CodelistCsvV2.collect(context,p,columns,8192);
    var request=JSON.createObjectNode().put("contract",profile)
        .put("profileId",UUID.randomUUID().toString()).put("profileVersion",1);
    request.set("sourceId",context.required("sourceId"));
    request.set("proposal",p);
    request.putArray("extensions").add(profile);
    var last=request.deepCopy().put("observationCount",8192).put("evidenceHash",hash(e));
    last.set("context",context);
    var cp=mock(CodelistCheckpoint.class);
    when(cp.offset()).thenReturn(7680,7680,8192);
    var semantic=mock(RowSemantic.class);
    when(semantic.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
      ObjectNode page=call.getArgument(1);
      CodelistProfiles.requireVersion(page,profile);
      assertTrue(context.equals(page.get("context")));
      assertEquals(7680,page.get("offset").intValue());
      var expected=last.deepCopy().put("offset",7680);
      var slice=expected.putArray("observations");
      for(int i=7680;i<8192;i++) slice.add(e.required("observations").get(i));
      expected.put("pageHash",hash(expected));
      assertTrue(expected.equals(page));
      var ack=JSON.createObjectNode().put("nextOffset",8192);
      ack.set("extensions",page.required("extensions"));
      ack.set("pageHash",page.get("pageHash"));
      return ack;
    });
    String digest=hash(e);
    var wrong=mock(RowSemantic.class);
    var ack=JSON.createObjectNode().put("nextOffset",8192);
    ack.putArray("extensions").add(CodelistPractice.PROFILE);
    when(wrong.codelistCsv(anyString(),any(),any())).thenReturn(ack);
    var paused=mock(CodelistCheckpoint.class);
    when(paused.offset()).thenReturn(7680);
    assertThrows(IllegalArgumentException.class,()->CodelistEvidence.transfer("test",request.deepCopy(),e,digest,paused,wrong,()->{}));
    assertTrue(mockingDetails(paused).getInvocations().stream()
        .noneMatch(call->call.getMethod().getName().equals("advance")));
    var revoked=mock(CodelistCheckpoint.class);
    when(revoked.offset()).thenReturn(7680);
    assertThrows(SecurityException.class,()->CodelistEvidence.transfer("test",request.deepCopy(),e,digest,revoked,semantic,
        ()->{throw new SecurityException();}));
    verify(revoked,never()).advance(any(),anyString(),anyInt(),anyString());
    CodelistEvidence.transfer("test",request,e,digest,cp,semantic,()->{});
    verify(cp).advance(same(e),eq(digest),eq(8192),eq("VERIFYING"));
    assertTrue(last.equals(request));
    CodelistProfiles.requireVersion(request,profile);
  }
}
