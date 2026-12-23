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
  static ObjectNode vector(String name) throws Exception {
    return parse(Files.readAllBytes(Path.of("contracts","ouf.codelist.v2","vectors",name+".json")));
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

  @Test void summaryIsCountsOnly() throws Exception {
    var r=vector("08-intersection").withObject("/receipt");
    var summary=CodelistEvidence.summary(r);
    assertEquals(5,summary.size());
    assertTrue(summary.get("rows").equals(r.get("rows")));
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
    var proposal=CodelistCsvV2.proposal(rule);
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

  @Test void immutableVerificationAndProfileOnBothReaders() throws Exception {
    var v=vector("11-observed");
    var c=v.withObject("/published");
    var p=CodelistCsvV2.proposal(c.get("rule"));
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

  @Test void frozenFileThroughSemanticPublicationInstallationAndGrant() throws Exception {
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
    var v=vector("11-observed");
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
    pin.putArray("extensions").add(CodelistProfiles.V2);
    pin.set("observedDate",rule.at("/validity/observedDate"));
    pin.set("sourceId",source.get("sourceId"));
    pin.set("generation",rule.get("generation"));
    for (String k:List.of("tenant","catalog")) pin.set(k,basis.get(k));
    leaf.remove("valueMapRef");
    leaf.set("dependsOn",rule.get("dependsOn"));
    leaf.set("codelist",CodelistCsvV2.proposal(rule));
    ((ObjectNode)basis.get("plan")).putArray("valueMaps");
    var semantic=mock(RowSemantic.class);
    when(semantic.jointEnabled()).thenReturn(true);
    when(semantic.checkpoint(any(),any(),eq(false),any())).thenReturn(mock(CodelistCheckpoint.class));
    when(semantic.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      CodelistProfiles.requireVersion(request,CodelistProfiles.V2);
      assertFalse(request.has("identityPolicy"));
      var e=request.required("evidence");
      RowSchema.CodesV2.V2.part("evidence",e);
      assertEquals(2,e.get("observations").size());
      var receipt=v.withObject("/receipt");
      receipt.setAll((ObjectNode)e.get("context"));
      receipt.set("field",leaf.get("field"));
      receipt.put("evidenceHash",hash(e)).put("ruleHash",hash(rule));
      for (String k:List.of("rows","distinct")) receipt.withObject("/"+k).put("matched",2).put("total",2);
      published.withObject("/verification").put("receiptHash",hash(receipt));
      var reply=JSON.createObjectNode();
      reply.set("extensions",request.get("extensions"));
      reply.set("receipt",receipt);
      reply.set("published",published);
      return reply;
    });
    var columns=RowCsv.snapshot(basis,raw);
    var mixed=basis.deepCopy();
    ((ObjectNode)mixed.at("/plan/leaves/2")).putObject("codelist").put("contract",CodelistPractice.PROPOSAL);
    assertThrows(IllegalArgumentException.class,()->CodelistPractice.verifyCsv(mixed,pin,columns,semantic,()->{},null));
    assertEquals(0,mockingDetails(semantic).getInvocations().stream()
        .filter(call->call.getMethod().getName().equals("codelistCsv")).count());
    var receipts=CodelistPractice.verifyCsv(basis,pin,columns,semantic,()->{},null);
    assertEquals(1,receipts.size());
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
    assertTrue(published.equals(check.at("/mapping/include/1/codelist")));
    var facts=RowCsvGrant.preflight(check,new RowPeriodicGrant.Profile("worker",hash(pin),RowCsvGrant.CONTENT,until),now);
    var archive=check.deepCopy();
    var proofs=archive.withObject("/evidence").putArray("attestations");
    for (String name:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=proofs.addObject().put("consumer",name).put("compatible",true).put("expiresAt",until.toString())
          .put("attestationRef","UDP".equals(name)?UUID.randomUUID().toString():"ingestion:"+hash(check).substring(7));
      CodelistProfiles.attach(proof,mapping);
      for (String k:List.of("configurationHash","configRevision","bundleHash")) proof.set(k,mapping.get(k));
    }
    var install=RowLotCommands.install(UUID.randomUUID(),archive,check.get("asset"));
    var query=RowCsvGrant.installedQuery(facts,proofs);
    RowPeriodicGrant.verifyJob(query.deepCopy().put("state","INSTALLED"),facts,proofs.at("/1/attestationRef"),CodelistProfiles.V2);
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
    var pair=RowCsvGrant.pair(facts,request,check,proofs,events,until,now);
    RowCsvGrant.verifyOriginal(pair,facts,request,check,events);
    for (var message:List.of(check.get("publication"),check.get("evidence"),facts,install,query,pair.get("grant")))
      CodelistProfiles.requireVersion(message,CodelistProfiles.V2);
    pair.withObject("/grant").putArray("extensions").add(CodelistPractice.PROFILE);
    assertThrows(IllegalArgumentException.class,()->RowCsvGrant.verifyOriginal(pair,facts,request,check,events));
    ((ObjectNode)proofs.get(0)).remove("extensions");
    assertThrows(IllegalArgumentException.class,()->RowLotCommands.install(UUID.randomUUID(),archive,check.get("asset")));
    CodelistPractice.reset(basis);
    assertEquals(CodelistCsvV2.PROPOSAL,leaf.at("/codelist/contract").asText());
  }

  @Test void noSamplingAtDistinctLimitAndVersionedAckOnResume() throws Exception {
    var v=vector("11-observed");
    var rule=v.at("/published/rule");
    var p=CodelistCsvV2.proposal(rule);
    var context=v.withObject("/evidence/context");
    var columns=JSON.createObjectNode();
    var values=columns.putArray(rule.get("field").asText());
    for (int i=0;i<8193;i++) values.add(Integer.toString(i));
    var rejected=assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.collect(context,p,columns,8193));
    assertEquals("DISTINCT_LIMIT",rejected.summary.path("reason").textValue());
    values.remove(8192);
    var e=CodelistCsvV2.collect(context,p,columns,8192);
    var request=JSON.createObjectNode();
    request.putArray("extensions").add(CodelistProfiles.V2);
    var cp=mock(CodelistCheckpoint.class);
    when(cp.offset()).thenReturn(7680,7680,8192);
    var semantic=mock(RowSemantic.class);
    when(semantic.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
      ObjectNode page=call.getArgument(1);
      CodelistProfiles.requireVersion(page,CodelistProfiles.V2);
      assertTrue(context.equals(page.get("context")));
      assertEquals(7680,page.get("offset").intValue());
      assertEquals(512,page.get("observations").size());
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
    CodelistEvidence.transfer("test",request,e,digest,cp,semantic,()->{});
    verify(cp).advance(same(e),eq(digest),eq(8192),eq("VERIFYING"));
    assertFalse(request.has("observations"));
    CodelistProfiles.requireVersion(request,CodelistProfiles.V2);
  }
}
