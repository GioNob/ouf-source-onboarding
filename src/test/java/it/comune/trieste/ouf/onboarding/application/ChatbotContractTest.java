package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ChatFileBoundaryTest.*;
import static it.comune.trieste.ouf.onboarding.application.ManagedMcpObservation.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.managed.ShapefileReaderTest;
import it.comune.trieste.ouf.onboarding.api.ChatbotWire;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.Feedback;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChatbotContractTest {
  private static final Path CONTRACT=Path.of("src/test/resources/contract/chatbot");
  private static final UUID PRACTICE=id("practice"), RECEIPT=id("receipt");
  private static final String SOURCE="csv-"+PRACTICE, BATCH="a".repeat(64);
  private static final String NOW="2026-01-01T10:00:00Z", UNTIL="2026-01-01T10:15:00Z";
  private static final String PRIVATE="PERSONAL_COMMENT_918";
  private static final String CSV="Codice,Quantita,Data\n001,42,03/04/2026\n";
  private final Set<String> names=new TreeSet<>();
  private final CanonicalHash hashes=new CanonicalHash(JSON);
  private final ManagedPreviewPaging paging=new ManagedPreviewPaging(JSON,hashes,
      new DistinctValuesCursors(JSON,new byte[32],Clock.systemUTC(),Duration.ofMinutes(15)),786432);
  @TempDir Path temp;

  private static UUID id(String name) { return UUID.nameUUIDFromBytes(name.getBytes(UTF_8)); }

  // Explicit generation only. Normal test runs neither write nor accept additional examples.
  private JsonNode example(String name,Object actual) throws Exception {
    var tree=JSON.readTree(JSON.writeValueAsBytes(actual));
    safe(tree);
    for (String token:List.of(PRIVATE,"03/04/2026","rowCount","recordCount","nullCount","distinctCount",
        "validCount","invalidCount","observed","columnHash","chatNotice","agentNote","comment"))
      assertFalse(tree.toString().contains(token),name+" "+token);
    var file=CONTRACT.resolve(name+".json");
    assertTrue(names.add(file.getFileName().toString()));
    if (Boolean.getBoolean("chatbot.generate")) {
      Files.createDirectories(CONTRACT);
      Files.writeString(file,JSON.writerWithDefaultPrettyPrinter().writeValueAsString(JSON.readTree(canonical(tree)))
          .replace("\r\n","\n")+"\n",UTF_8);
    }
    assertEquals(JSON.readTree(Files.readString(file)),tree,name);
    return tree;
  }

  private record Table(SourceUnitProfiles units,SourceUnitProfiles.Unit unit,Map<String,Object> retained) {}

  private Table table(String csv) {
    var p=new ManagedFileProfiler().profile(csv.getBytes(UTF_8),"text/csv");
    Map<String,Object> file=JSON.convertValue(Map.of("format","CSV","version",1,"metadata",p.metadata(),
        "candidate_keys",p.candidateKeys(),"inferred_schema",p.columns()),new TypeReference<>(){});
    UUID asset=id("csv-asset"),profile=id("csv-profile");
    file.put("asset_id",asset);
    file.put("profile_id",profile);
    var units=new SourceUnitProfiles(file,hashes);
    var retained=new ManagedFileService(null,JSON,hashes,null,null,null,null,paging,null,null,null) {
      @Override public Map<String,Object> fileProfile(UUID a,UUID b) { return file; }
    }.preview(asset,profile);
    return new Table(units,units.find("table:0"),retained);
  }

  private ObjectNode observations(String csv) throws Exception {
    var table=table(csv);
    var units=table.units();
    var unit=table.unit();
    var responses=JSON.createObjectNode();
    responses.set("profile",JSON.valueToTree(preview(paging.chatProfile(table.retained(),null,"t","u",true),
        State.PROFILE_AVAILABLE,Reason.PROFILE_READY)));
    responses.set("inventory",JSON.valueToTree(CodelistChatProjection.page(paging.inventory(units.inventory("text/csv",0,64),0),true)));
    for (int i=0;i<unit.columns().size();i++) {
      var page=paging.unit(units.chatHeader(unit,"text/csv"),unit,Map.of(),"t","u",i,1,null);
      responses.set("unit"+i,JSON.valueToTree(CodelistChatProjection.page(page,true)));
      responses.set("columns"+i,JSON.valueToTree(paging.chatColumns(table.retained(),"t","u",null,i,1,true)));
    }
    var ref=new SourceUnitProfiles.Reference(id("csv-profile"),1,unit.ref(),responses.at("/unit0/schemaHash").asText());
    var retained=units.resolveChat(ref);
    assertSame(unit,units.verify(retained));
    assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,()->units.resolveChat(retained));
    var proofs=prove(JSON.valueToTree(retained.asMap()),csv);
    var source=proofs.source();
    responses.set("open",JSON.valueToTree(RowCsvPractice.opened(PRACTICE,source)));
    for (boolean typed:List.of(false,true)) {
      var p=typed?proofs:null;
      var compact=CodelistChatProjection.csvPin(pin(source,p),source,p,unit.evidence());
      for (int i=0;i<unit.columns().size();i++)
        assertEquals(i,compact.at("/keyDecisions/"+i+"/ordinal").asInt(-1));
      responses.set("pin"+typed,compact);
      responses.set("source"+typed,CodelistChatProjection.csvSource(source,p));
    }
    if (unit.columns().size()==3) {
      var proposal=typedBasis(proofs);
      var offers=typedOffers(proposal);
      RowCsvMeanings.validate(proposal,offers,proofs);
      responses.set("basis",proposal);
      responses.set("meaningOffers",offers);
      responses.put("basisHash",hash(proposal));
    }
    safe(responses);
    return responses;
  }

  @Test void equalPublicTypesHideCellsIncludingAllFingerprints() throws Exception {
    String empty="id,nota\n1,\n", filled="id,nota\n1,testo\n";
    assertNotEquals(hashes.of(table(empty).unit().structure()),hashes.of(table(filled).unit().structure()));
    var a=observations(empty);
    var b=observations(filled);
    for (boolean typed:List.of(false,true))
      assertNotEquals(a.withObject("/pin"+typed).remove("keyDecisions"),b.withObject("/pin"+typed).remove("keyDecisions"));
    assertEquals(a,b);
    assertEquals(observations(CSV),observations(CSV.replace("001,42,03/04/2026","007,89,04/05/2025")));
  }

  static ObjectNode typedBasis(RowCsvReaderProofs proofs) throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var pin=pin(proofs.source(),proofs);
    basis.set("source",CodelistChatProjection.source(proofs.source()));
    basis.set("catalog",pin.get("catalog"));
    basis.set("tenant",pin.get("tenant"));
    var header=proofs.source().at("/projection/header");
    int i=header.size()-1;
    var plan=basis.withObject("/plan");
    plan.withObject("/groups/0").putArray("key").add(header.get(0));
    plan.withObject("/leaves/0").set("field",header.get(0));
    var value=plan.withObject("/leaves/1");
    value.set("field",header.get(1));
    if (i==2) {
      plan.withArray("leaves").add(value.deepCopy().<ObjectNode>set("field",header.get(i)));
      value.withObject("/target").put("propertyIri","urn:fixture:quantita");
    }
    var leaf=plan.withObject("/leaves/"+i);
    leaf.put("reader","DATE_DMY_V1").putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-"+i).add("reader-"+i);
    var evidence=basis.withArray("evidence");
    ((ObjectNode)evidence.get(0)).remove("detail");
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",proofs.contract().id());
    evidence.addObject().put("id","assessment-"+i).put("kind","DECLARED").put("ref","urn:receipt").put("detail",hash(leaf));
    evidence.addObject().put("id","reader-"+i).put("kind","DECLARED").put("ref","http://www.w3.org/2001/XMLSchema#date");
    return basis;
  }

  static ObjectNode typedOffers(ObjectNode basis) {
    var offers=RowCsvMeaningsTest.offers(basis);
    int i=offers.get("columns").size()-1;
    var option=offers.withObject("/columns/"+i+"/options/0");
    for (var entry:basis.get("evidence")) if (!"file".equals(entry.get("id").asText()))
      option.withArray("evidence").add(entry.deepCopy());
    RowCsvMeaningsTest.sign(option);
    return offers;
  }

  private static final String DATES="sigla,titolo\nA,03/04/2026\nB,25/12/2026\n";
  private RowCsvReaderProofs dates() { return csvProofs(DATES); }

  @Test void typedMeaningOptionsRoundTrip() throws Exception {
    var proofs=dates();
    var basis=typedBasis(proofs);
    var offers=typedOffers(basis);
    var frozen=offers.deepCopy();
    RowCsvMeanings.validate(basis,offers,proofs);
    assertEquals(frozen,offers);
    var choices=RowCsvMeaningsTest.command(offers).get("columns");
    var selected=RowCsvMeanings.compose(basis,offers,choices,JSON.createObjectNode());
    assertEquals(basis,selected);
    RowCsvReaderBinding.restore(selected,proofs.source(),proofs);
    var draft=RowDraft.first(UUID.fromString(selected.get("analysisId").asText()),pin(proofs.source(),proofs),
        proofs.source(),selected,null);
    RowDraft.readers(draft,proofs);
    RowCsv.freeze(draft,DATES.getBytes(UTF_8),RowCsvChoices.NONE,null,true,proofs.rule());
    assertEquals(frozen,offers);
    for (int i=0;i<3;i++) {
      var forged=offers.deepCopy();
      var option=forged.withObject("/columns/1/options/0");
      var entry=option.withObject("/evidence/"+i);
      if (i==1) entry.remove("detail");
      else entry.put("detail",hash(basis));
      RowCsvMeaningsTest.sign(option);
      assertThrows(IllegalArgumentException.class,()->RowCsvMeanings.validate(basis,forged,proofs));
    }
  }

  @Test void keyDecisionsFollowTheTextIdentityOfThePlan() throws Exception {
    var reply=observations("sigla,titolo\nA,x\n A ,y\n  ,z\n");
    for (boolean typed:List.of(false,true))
      assertEquals("MISSING_AND_REPEATED",reply.at("/pin"+typed+"/keyDecisions/0/code").asText());
    var equivalent=observations("sigla,titolo\né,x\ne\u0301,y\n");
    assertEquals("REPEATED",equivalent.at("/pintrue/keyDecisions/0/code").asText());
    var source=dates().source();
    assertEquals("UNKNOWN",CodelistChatProjection.csvPin(pin(source,null),source,null,Map.of())
        .at("/keyDecisions/0/code").asText());
  }

  private CsvContinuation draft(JsonNode basis) {
    return CsvContinuation.of(PRACTICE,basis.required("source"),1,0,null,null,null);
  }

  private static String publicBasis(JsonNode model) {
    ObjectNode basis=model.deepCopy();
    basis.remove("result");
    basis.set("source",CodelistChatProjection.source(model.required("source")));
    RowCsvReaderBinding.references(basis);
    return hash(basis);
  }

  @Test void allMissingHasNoInventedQuestion() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var csv="sigla,titolo\n,x\n,x\n";
    basis.set("source",csvProofs(csv).source());
    var rows=RowCsv.freeze(basis,csv.getBytes(UTF_8),RowCsvChoices.NONE).rows();
    var error=RowCsvPractice.allHeld("https://ouf.example",draft(basis),basis,RowCsvRowOutcome.of(basis.get("plan"),rows));
    JsonNode reply=JSON.valueToTree(ChatbotWire.rejected(error));
    assertEquals("KEY_MISSING",reply.at("/rowOutcome/reasons/0").asText());
    assertTrue(reply.at("/rowOutcome/questions").isEmpty());
    assertEquals("[0]",reply.at("/rowOutcome/keyOrdinals").toString());
  }

  private JsonNode rejectedKey() throws Exception {
    String csv="sigla,titolo\nA,x\nA,y\n,z\n";
    var source=csvProofs(csv).source();
    var pin=CodelistChatProjection.csvPin(pin(source,null),source,null,table(csv).unit().evidence());
    assertEquals("MISSING_AND_REPEATED",pin.at("/keyDecisions/0/code").asText());
    assertEquals("COMPLETE_UNIQUE",pin.at("/keyDecisions/1/code").asText());
    example("csv-pin-keys",pin);
    var basis=new RowCsvAccessTest().basis;
    basis.set("source",source);
    var rows=RowCsv.freeze(basis,csv.getBytes(UTF_8),RowCsvChoices.NONE).rows();
    var error=RowCsvPractice.betterKey(draft(basis),basis,RowCsvRows.counts(basis.get("plan"),rows.outcome()),rows.better());
    JsonNode reply=JSON.valueToTree(ChatbotWire.rejected(error));
    assertEquals("[0]",reply.at("/rowOutcome/questions/0/ordinals").toString());
    assertEquals(1,reply.at("/rowOutcome/questions/0/alternativeOrdinal").asInt(-1));
    return reply;
  }

  private RowCsvReaderProofs csvProofs(String csv) {
    var t=table(csv);
    var ref=new SourceUnitProfiles.Reference(id("csv-profile"),1,"table:0",
        (String)t.units().chatHeader(t.unit(),"text/csv").get("schemaHash"));
    return prove(JSON.valueToTree(t.units().resolveChat(ref).asMap()),csv);
  }

  private JsonNode allHeld() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var csv="sigla,titolo\nA,x\nA,x\n";
    basis.set("source",csvProofs(csv).source());
    var rows=RowCsv.freeze(basis,csv.getBytes(UTF_8),RowCsvChoices.NONE).rows();
    var told=RowCsvRowOutcome.of(basis.get("plan"),rows);
    assertEquals("IDENTICAL_ROWS",told.at("/questions/0/code").asText());
    var url="https://ouf.example/trusted-human/onboarding/?practice="+PRACTICE;
    var error=RowCsvPractice.allHeld("https://ouf.example",draft(basis),basis,told);
    JsonNode reply=JSON.valueToTree(ChatbotWire.rejected(error));
    assertEquals("HUMAN_THS",reply.at("/next/actor").asText());
    assertEquals(url,reply.path("reviewUrl").asText());
    assertEquals("IDENTICAL_ROWS",reply.at("/rowOutcome/questions/0/code").asText());
    assertEquals("[0]",reply.at("/rowOutcome/questions/0/ordinals").toString());
    assertFalse(CodelistChatProjection.error(Map.of("code",RowCsvRows.ALL,"reviewUrl",url,"rowOutcome",told)).containsKey("reviewUrl"));
    return reply;
  }

  private static ObjectNode blockedModel() throws Exception {
    var model=new RowCsvAccessTest().vector.at("/rounds/0/callback/model").<ObjectNode>deepCopy();
    model.withObject("/result").put("status","BLOCKED");
    var rule=model.withObject("/result/rules/0");
    rule.put("status","FAIL").put("severity","ERROR").put("counterexample",CELL).remove("proof");
    rule.putArray("fields").add("titolo");
    return model;
  }

  @Test void failedRuleIdentifiesColumn() throws Exception {
    var model=blockedModel();
    var row=RowCsvPractice.rowStatus(BATCH,CsvContinuation.of(PRACTICE,model.get("source"),3,1,publicBasis(model),RECEIPT,null));
    RowCsvPractice.verifiedRow(row,model,hash(RowDraft.basis(model)),RECEIPT,null);
    safe(row);
    assertEquals(model.at("/result/rules/0/code"),row.at("/failedRules/0/code"));
    assertEquals("[1]",row.at("/failedRules/0/ordinals").toString());
    int failures=row.path("failedRules").size();
    model.withObject("/result").withArray("rules").addObject().put("code","QUARANTINE_RELATION").put("status","FAIL")
        .put("severity","WARNING").putArray("fields").add("titolo");
    CodelistChatProjection.failedRules(row,model);
    assertEquals(failures,row.path("failedRules").size());
  }

  private JsonNode visibleWithAnomalies() throws Exception {
    var mapping=parse(Files.readAllBytes(Path.of("src/test/resources/voc22/mapping.json")));
    var event=parse(Files.readAllBytes(Path.of("src/test/resources/voc22/outcome.json")));
    event.withObject("/measures/1/coverage").put("matched",4).put("matchedRows",21)
        .put("unmatched",1).put("unmatchedRows",3).put("ambiguous",1).put("ambiguousRows",3);
    event.withArray("anomalies").addObject().put("field","finitura").put("code","UNRESOLVED_CODE")
        .put("count",3).put("evidenceRef","restricted-proof");
    event.withArray("anomalies").addObject().put("field","denominazione").put("code","FORMAT")
        .put("count",1).put("evidenceRef","restricted-proof");
    // A separate THS review of an unverified field is outside pendingSummary.
    event.withArray("anomalies").addObject().put("field","denominazione").put("code","UNRESOLVED_CODE")
        .put("count",1).put("evidenceRef","restricted-proof");
    event.withArray("reviews").addObject().put("field","denominazione").put("reason","UNRESOLVED_CODE")
        .put("distinctRef","private").put("distinctHash",hash(mapping)).put("originalRef","private")
        .put("lineageId",id("review").toString()).put("action","THS_REVIEW");
    event.withObject("/pendingSummary").put("codes",1).put("occurrences",3);
    event.put("rows",25).withArray("excluded").addObject().put("reason","RULE").put("count",1);
    event.remove("outcomeHash");
    event.put("outcomeHash",hash(event));
    LotOutcome.validate(event,mapping);
    var columns=new ArrayList<String>();
    mapping.get("include").forEach(leaf->columns.add(leaf.required("field").asText()));
    var source=csvProofs(String.join(",",columns)+"\n"+String.join(",",Collections.nCopies(columns.size(),CELL))+"\n").source();
    var model=JSON.createObjectNode().put("revision",1);
    model.set("source",source);
    model.withObject("/plan").set("leaves",mapping.get("include"));
    var csv=CsvContinuation.of(PRACTICE,source,5,1,publicBasis(model),RECEIPT,"CONFIRMED");
    var out=csv.result("APPROVED");
    out.put("lockVersion",5);
    RowCsvExecution.describe(out,"VISIBLE",event.at("/lot/scope"),event,model);
    out.put("outcomeReceiptRef",id("lot-receipt"));
    CsvContinuation.anomalies(out,"https://ouf.example/trusted-human/onboarding/?challenge="+id("challenge"),false);
    CsvContinuation.finish(out,CsvPracticeState.PUBLISHED);
    JsonNode reply=JSON.valueToTree(ChatbotWire.workflow("review-read",CsvPracticeState.PUBLISHED.observe(out)));
    assertTrue(reply.at("/loadOutcome/hasUnreadable").asBoolean());
    assertTrue(reply.at("/loadOutcome/hasExcluded").asBoolean());
    assertTrue(reply.at("/loadOutcome/hasPending").asBoolean());
    assertEquals("[2]",reply.at("/loadOutcome/unreadableOrdinals").toString());
    assertEquals("[1]",reply.at("/loadOutcome/pendingOrdinals").toString());
    assertFalse(reply.toString().contains("restricted-proof"));
    CsvContinuation.anomalies(out,"",true);
    out.remove("reviewUrl");
    out.put("next",SourceApiConversation.done("CSV_VISIBLE","I dati sono consultabili.","SUCCEEDED"));
    CsvContinuation.finish(out,CsvPracticeState.PUBLISHED);
    var done=example("csv-visible-reviewed",ChatbotWire.workflow("review-read",CsvPracticeState.PUBLISHED.observe(out)));
    for (var field:List.of("practiceRef","revision","basisHash","receiptRef","outcomeReceiptRef","loadOutcome"))
      assertEquals(reply.required(field),done.required(field));
    return reply;
  }

  @Test void everyDeclaredCsvOutcomeCanContinueOrIsExplicitlyFinal() throws Exception {
    // All other csv-*.json files are outcomes. Adding an example cannot silently skip this test.
    var inputs=Set.of("csv-columns-0","csv-columns-2","csv-destinations","csv-job","csv-profile","csv-header-pending",
        "csv-unit-0","csv-unit-2","csv-units","csv-pin","csv-pin-keys","csv-pin-typed","csv-source","csv-source-typed",
        "csv-proposal-typed");
    try (var files=Files.newDirectoryStream(CONTRACT,"csv-*.json")) {
      for (Path path:files) {
        String name=path.getFileName().toString().replace(".json","");
        if (inputs.contains(name)) continue;
        var reply=JSON.readTree(Files.readString(path));
        assertTrue(reply.path("terminal").isBoolean(),name);
        var next=RowSchema.next(reply.required("next"));
        if (reply.path("terminal").booleanValue()) {
          assertFalse(reply.has("resume"),name);
          assertEquals("DONE",next.path("action").asText(),name);
          assertTrue(next.path("outcome").isTextual(),name);
          continue;
        }
        assertNotEquals("DONE",next.path("action").asText(),name);
        if (name.equals("csv-reconcile-unknown")) {
          assertEquals("UNKNOWN",reply.path("status").asText());
          assertEquals("CSV_COMMAND_UNKNOWN",next.path("reasonCode").asText());
          assertTrue(reply.path("requestHash").asText().matches("sha256:[0-9a-f]{64}"));
          assertEquals(0,reply.required("revision").asInt());
        }
        var resume=RowSchema.next(reply.required("resume"));
        assertEquals("CALL_TOOL",resume.path("action").asText(),name);
        assertEquals("source.onboarding.read",resume.path("tool").asText(),name);
        assertEquals(reply.required("sourceId"),resume.requiredAt("/arguments/sourceId"),name);
        assertEquals(reply.required("onboardingVersionId"),resume.requiredAt("/arguments/onboardingVersionId"),name);
        assertEquals(reply.required("practiceRef"),reply.get("onboardingVersionId"),name);
        UUID.fromString(reply.get("practiceRef").asText());
        assertTrue(reply.path("version").asInt()>0 && reply.path("revision").asInt(-1)>=0,name);
        assertTrue(reply.path("profileHash").asText().matches("sha256:[0-9a-f]{64}"),name);
        assertFalse(reply.path("challengeStatus").asText().isBlank(),name);
        if (reply.path("revision").asInt()>0) {
          assertTrue(reply.path("basisHash").asText().matches("sha256:[0-9a-f]{64}"),name);
          if (!"VERIFYING".equals(reply.path("state").asText())) UUID.fromString(reply.required("receiptRef").asText());
        }
        if (reply.has("verifiedReceiptRef")) assertEquals(reply.get("verifiedReceiptRef"),reply.get("receiptRef"),name);
        if (reply.has("model")) {
          assertEquals(reply.get("revision"),reply.at("/model/revision"),name);
          assertEquals(reply.get("basisHash"),reply.at("/model/result/binding/basisHash"),name);
        }
        switch (next.path("action").asText()) {
          case "POLL","CALL_TOOL" -> assertEquals(reply.get("practiceRef"),next.at("/arguments/onboardingVersionId"),name);
          case "WAIT_FOR_HUMAN" -> {
            assertEquals("CREATED",reply.path("challengeStatus").asText(),name);
            assertEquals(reply.get("practiceRef"),next.at("/arguments/practiceRef"),name);
            assertEquals(reply.required("reviewUrl"),next.at("/human/reviewUrl"),name);
          }
          case "BLOCKED" -> {
            if ("HUMAN_THS".equals(next.path("actor").asText()))
              assertTrue(reply.required("reviewUrl").asText().startsWith("https://ouf.example/trusted-human/onboarding/?"),name);
            else assertEquals("AGENT",next.path("actor").asText(),name);
          }
          default -> fail(name);
        }
      }
    }
  }

  @Test void everyPracticeStateDeclaresItsEndAndKeepsTheSameRevision() {
    var csv=CsvContinuation.of(PRACTICE,csvProofs(CSV).source(),5,1,hash(JSON.createObjectNode()),RECEIPT,"CONFIRMED");
    for (var state:CsvPracticeState.values()) {
      var out=csv.result(state.name());
      boolean closed=Set.of(CsvPracticeState.REJECTED,CsvPracticeState.REPLACED,CsvPracticeState.CURRENT,
          CsvPracticeState.REVOKED,CsvPracticeState.WITHDRAWN,CsvPracticeState.PUBLISHED).contains(state);
      if (closed) out.put("next",SourceApiConversation.done("CSV_CLOSED","Pratica conclusa.","SUCCEEDED"));
      CsvContinuation.finish(out,state);
      var wire=CodelistChatProjection.workflow(state.observe(out));
      assertEquals(closed,wire.required("terminal").booleanValue(),state.name());
      if (closed) assertFalse(wire.has("resume"));
      else assertEquals(PRACTICE.toString(),wire.at("/resume/arguments/onboardingVersionId").asText(),state.name());
    }
  }

  @Test void sameSchemaCannotSubstituteTheFile() {
    var source=csvProofs(CSV).source();
    RowCsvChecked.requireOriginal(source,CSV.getBytes(UTF_8));
    var failure=assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,
        ()->RowCsvChecked.requireOriginal(source,CSV.replace("42","57").getBytes(UTF_8)));
    assertEquals("CSV_FILE_CHANGED",failure.code());
    assertTrue(failure.getMessage().contains("file originale"));
    assertFalse(failure.getMessage().contains("57"));
    var reply=JSON.<JsonNode>valueToTree(ChatbotWire.rejected(failure));
    assertEquals("CSV_FILE_CHANGED",reply.path("code").asText());
    assertTrue(reply.at("/next/userMessage").asText().contains("file originale"));
    assertTrue(reply.path("terminal").asBoolean());
  }

  @Test void ownerResponses() throws Exception {
    var ref=file("CSV","text/csv",CSV.getBytes(UTF_8),true);
    file("XLSX",ManagedFileContentInspector.XLSX,workbookBytes(),false);
    file("ACCESS","application/x-msaccess",accessBytes(temp),true);
    file("shapefile","GEOPACKAGE","application/zip",ShapefileReaderTest.point(CELL,13.7654321,45.6123456),true);
    file("GEOPACKAGE",ManagedFileContentInspector.GPKG,geoBytes(temp),true);
    receipts();
    assertAll(()->csv(ref),
        ()->example("csv-key-alternative",rejectedKey()),
        ()->example("csv-quarantine-total",allHeld()),
        ()->example("csv-visible-anomalies",visibleWithAnomalies()),
        this::vocabulary,this::excel);
    try (var files=Files.list(CONTRACT)) {
      assertEquals(names,files.filter(p->p.toString().endsWith(".json"))
          .map(p->p.getFileName().toString()).collect(Collectors.toSet()));
    }
  }

  private JsonNode file(String format,String media,byte[] bytes,boolean confirmed) throws Exception {
    return file(format.toLowerCase(Locale.ROOT),format,media,bytes,confirmed);
  }

  private JsonNode file(String key,String format,String media,byte[] bytes,boolean confirmed) throws Exception {
    UUID asset=id(key+"-asset"), profile=id(key+"-profile");
    var p=new ManagedFileProfiler().profile(bytes,media);
    assertEquals(format,p.format());
    Map<String,Object> file=JSON.convertValue(Map.of("format",format,"version",1,"metadata",p.metadata(),
        "candidate_keys",p.candidateKeys(),"inferred_schema",p.columns(),"redacted_sample",List.of(CELL)),
        new TypeReference<>(){});
    file.put("asset_id",asset);
    file.put("profile_id",profile);
    var retained=new ManagedFileService(null,JSON,hashes,null,null,null,null,paging,null,null,null) {
      @Override public Map<String,Object> fileProfile(UUID a,UUID b) { return file; }
    }.preview(asset,profile);
    var first=paging.chatProfile(retained,null,"tenant","subject",confirmed);
    example(key+"-profile",preview(first,State.PROFILE_AVAILABLE,Reason.PROFILE_READY));
    var job=Map.<String,Object>of("status","SUCCEEDED","jobId",id(key+"-job"),"resultRef",profile);
    example(key+"-job",profile(paging.chatProfile(retained,job,"tenant","subject",confirmed)));
    if (!Set.of("CSV","XLSX","GEOPACKAGE").contains(format)) return null;
    var units=new SourceUnitProfiles(file,hashes);
    var inventory=paging.inventory(units.inventory(media,0,64),0);
    page(key+"-units",CodelistChatProjection.page(inventory,confirmed));
    var unit=units.find(JSON.valueToTree(inventory).at("/units/0/unitRef").asText());
    var header=units.chatHeader(unit,media);
    int end=unit.columns().size();
    for (int i=0;i<end;i+=2) {
      var part=paging.unit(units.chatHeader(unit,media),unit,Map.of(),"tenant","subject",i,2,null);
      page(key+"-unit-"+i,CodelistChatProjection.page(part,confirmed));
    }
    if (format.equals("CSV")) {
      for (int i=0;i<end;i+=2) {
        var part=paging.chatColumns(retained,"tenant","subject",null,i,2,true);
        assertEquals(first.get("schemaHash"),part.get("schemaHash"));
        assertTrue(paging.matchesSchema(retained,(String)part.get("schemaHash")));
        page(key+"-columns-"+i,part);
      }
      if ("csv".equals(key)) {
        var pending=paging.chatProfile(retained,null,"tenant","subject",false);
        example("csv-header-pending",headerStep(preview(pending,State.PROFILE_AVAILABLE,Reason.PROFILE_READY),headerWait(Instant.parse(NOW))));
      }
    }
    var ref=new SourceUnitProfiles.Reference(profile,1,unit.ref(),(String)header.get("schemaHash"));
    return JSON.valueToTree(units.resolveChat(ref).asMap());
  }

  private ManagedFileChatHandoff headerWait(Instant now) {
    var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
    org.mockito.Mockito.when(db.queryForObject(org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.eq(java.sql.Timestamp.class),org.mockito.ArgumentMatchers.any(UUID.class),
        org.mockito.ArgumentMatchers.any(UUID.class))).thenReturn(java.sql.Timestamp.from(Instant.parse(NOW)));
    return new ManagedFileChatHandoff(null,db,null,"https://ouf.example",900,86400,Clock.fixed(now,ZoneOffset.UTC));
  }

  @Test void firstRowNeverReachesChatBeforeTheDecision() throws Exception {
    var asset=id("attachment");
    var profile=id("attachment-profile");
    for (String first:List.of("Mario,Rossi","id,nome","a,b","campo_0,campo_1")) {
      var parsed=new ManagedFileProfiler().profile((first+"\nAnna,Bianchi\n").getBytes(UTF_8),"text/csv");
      Map<String,Object> file=JSON.convertValue(Map.of("format","CSV","version",1,"metadata",parsed.metadata(),
          "candidate_keys",parsed.candidateKeys(),"inferred_schema",parsed.columns(),"redacted_sample",parsed.sample()),
          new TypeReference<>(){});
      file.put("asset_id",asset);
      file.put("profile_id",profile);
      var retained=new ManagedFileService(null,JSON,hashes,null,null,null,null,paging,null,null,null) {
        @Override public Map<String,Object> fileProfile(UUID a,UUID b) { return file; }
      }.preview(asset,profile);
      var job=Map.<String,Object>of("status","SUCCEEDED","jobId",id("attachment-job"),"resultRef",profile);
      var units=new SourceUnitProfiles(file,hashes);
      var table=units.find("table:0");
      for (var body:List.of(profile(paging.chatProfile(retained,job,"t","u",false)),
          preview(paging.chatProfile(retained,null,"t","u",false),State.PROFILE_AVAILABLE,Reason.PROFILE_READY),
          preview(paging.chatColumns(retained,"t","u",null,0,1,false),State.PROFILE_COLUMNS,Reason.COLUMN_PAGE),
          preview(CodelistChatProjection.page(units.inventory("text/csv",0,1),false),State.PROFILE_COLUMNS,Reason.COLUMN_PAGE),
          preview(CodelistChatProjection.page(paging.unit(units.chatHeader(table,"text/csv"),table,Map.of(),"t","u",0,1,null),false),
              State.PROFILE_COLUMNS,Reason.COLUMN_PAGE))) {
        var wire=JSON.valueToTree(headerStep(body,headerWait(Instant.parse(NOW))));
        assertEquals(UNTIL,wire.at("/next/deadline").asText());
        assertEquals(UNTIL,wire.path("waitUntil").asText());
        assertEquals("HUMAN_THS",wire.path("actor").asText());
        assertEquals(wire.at("/next/human/reviewUrl"),wire.path("reviewUrl"));
        assertTrue(wire.path("userMessage").asText().startsWith("Tocca a te"));
        assertFalse(wire.has("unitSummary") || wire.has("columns") || wire.has("units"));
        assertEquals("ouf.wait",wire.at("/next/tool").asText());
        assertEquals(profile.toString(),wire.at("/next/arguments/profileId").asText());
        var expired=JSON.valueToTree(headerStep(body,headerWait(Instant.parse(UNTIL))));
        assertEquals("BLOCKED",expired.at("/next/action").asText());
        assertFalse(expired.at("/next").has("tool"));
        assertEquals(wire.path("reviewUrl"),expired.path("reviewUrl"));
        assertEquals(wire.path("waitUntil"),expired.path("waitUntil"));
        assertTrue(wire.path("headerConfirmationRequired").asBoolean());
        assertTrue(wire.findValues("name").isEmpty());
        assertFalse(wire.has("schemaHash"));
        for (String token:List.of("Mario","Rossi","Anna","Bianchi","fingerprint")) assertFalse(wire.toString().contains(token));
        assertEquals("HUMAN_THS",wire.at("/next/actor").asText());
        assertEquals("https://ouf.example/trusted-human/managed-files/?assetId="+asset+"&profileId="+profile,
            wire.at("/next/human/reviewUrl").asText());
      }
    }
  }

  private void page(String name,Map<String,Object> part) throws Exception {
    example(name,preview(part,State.PROFILE_COLUMNS,Reason.COLUMN_PAGE));
  }

  private void receipts() throws Exception {
    var handoff=id("handoff");
    example("picker",CodelistChatProjection.receipt(ManagedFileChatHandoff.issued("https://ouf.example",
        handoff,Instant.parse(NOW),Instant.parse(UNTIL))));
    example("picker-wait",handoff(Map.of("state","PENDING","status","PENDING","issuedAt",NOW,"waitUntil",UNTIL,"observationVersion","1")));
    example("picker-staged",handoff(Map.of("state","STAGED","status","STAGED","issuedAt",NOW,"waitUntil",UNTIL,
        "observationVersion","2","assetId",id("csv-asset"),"mediaType","text/csv")));
    var job=id("csv-job");
    example("profile-queued",profile(Map.of("status","QUEUED","jobId",job)));
    var status=new LinkedHashMap<String,Object>();
    status.put("jobId",job);
    status.put("resultRef",null);
    status.put("status","RETRY_WAIT");
    example("profile-wait",profile(status));
    status.put("status","FAILED");
    status.put("errorCode","ONB_FILE_LIMIT_EXCEEDED");
    status.put("diagnosticCategory","PROFILE_LIMIT_EXCEEDED");
    example("profile-failed",profile(status));
    var asset=Map.of("assetId",id("csv-asset"),"status","PROFILED","mediaType","text/csv","uploadedAt",NOW,
        "profileId",id("csv-profile"),"profileJob",Map.of("jobId",job,"status","SUCCEEDED"));
    example("assets",with(CodelistChatProjection.assets(Map.of("scope","VERIFIED_TENANT_OWNER",
        "historicalCoverage","UPLOAD_OR_REVIEW_RECEIPTS","hasMore",false,"items",List.of(asset))),
        State.ASSETS,Reason.ASSET_LIST,Action.READ_AGAIN));
    example("error",ChatbotWire.error(CELL));
    example("service-wait",ChatbotWire.waiting(CELL));
    example("csv-destinations",CodelistChatProjection.destinations(JSON.valueToTree(List.of(Map.of(
        "name",CELL,"visibleSince",NOW,"visibleRows",1,"destination",Map.of("mode","REPLACE","sourceId",SOURCE,
            "basePracticeRef",id("previous"),"basePublicationRef","urn:ouf:publication:1"))))));
    example("create",ChatbotWire.workflow("create",created(Map.of("sourceId",SOURCE,"onboardingVersionId",PRACTICE,
        "state","DRAFT","lockVersion",1,"executionProposalRequired",true,"missingSections",List.of("limits")))));
    var human=Map.<String,Object>of("sourceId",SOURCE,"onboardingVersionId",PRACTICE,"state","IN_REVIEW","lockVersion",2,
        "humanReviewPending",true,"reviewUrl","https://ouf.example/trusted-human/onboarding/?challenge="+id("challenge"),
        "challengeId",id("challenge"),"expiresAt",UNTIL);
    example("review-prepare",ChatbotWire.workflow("review-prepare",version(human,false)));
  }

  private static ObjectNode pin(ObjectNode source,RowCsvReaderProofs proofs) {
    var pin=RowCsvPractice.initialPin("tenant",PRACTICE,id("csv-asset"),source,proofs,NOW);
    pin.put("generation","urn:ouf:catalog:1");
    try { pin.set("catalog",new RowCsvAccessTest().basis.required("catalog")); }
    catch (Exception failure) { throw new AssertionError(failure); }
    if (proofs!=null) pin.putArray("extensions").add("ouf.codelist.v3");
    return RowCsvPractice.technicalPin(pin,true);
  }

  private static RowCsvReaderProofs prove(JsonNode unit,String csv) {
    return RowCsv.prove(SOURCE,unit,"1",",",csv.getBytes(UTF_8),RowCsvReaderProofs.V3,new RowCsvReaderProofs.PartialRule(950,10));
  }

  private void excel() throws Exception {
    byte[] bytes;
    try (var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var out=new java.io.ByteArrayOutputStream()) {
      var sheet=book.createSheet(SHEET);
      var heading=sheet.createRow(0);
      heading.createCell(0).setCellValue("Codice");
      heading.createCell(1).setCellValue("Nota");
      var row=sheet.createRow(1);
      row.createCell(0).setCellValue("001");
      row.createCell(1).setCellValue(CELL);
      book.write(out);
      bytes=out.toByteArray();
    }
    var reader=new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()
        .withProperty("ouf.onboarding.source-time-zone","Europe/Rome")
        .withProperty("ouf.onboarding.row-model.csv-reader-proofs-v1","true")).excel();
    var selection=reader.preview(bytes,"xlsx",0,1);
    var converted=reader.confirm(bytes,"xlsx",selection.choice());
    assertEquals(RowCsv.digest(converted.csv()),converted.origin().tableHash());
    assertEquals(converted.origin().columns().stream().map(ExcelTables.Column::name).toList(),
        new CsvFormatAdapter().previewHeader(converted.csv()));
    var ref=file("xlsx-confirmed","CSV","text/csv",converted.csv(),true);
    var separator=new ManagedFileProfiler().profile(converted.csv(),"text/csv").metadata().get("delimiter").toString();
    var source=RowCsv.source("csv-"+id("excel"),ref,"1",separator,converted.csv());
    example("xlsx-confirmed-source",CodelistChatProjection.csvSource(source,null));
  }

  private void vocabulary() throws Exception {
    var exchange=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v3/vectors.json")));
    var request=exchange.at("/VERIFY_ABSTAIN/request/body");
    var failure=assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.response(
        request.get("proposal"),request.get("evidence"),exchange.at("/VERIFY_ABSTAIN/response/body")));
    var abstain=example("csv-vocabulary-abstain",ChatbotWire.rejected(failure.forPractice(draft(exchange.at("/PROPOSE/request/body/Arguments/basis")))));
    assertEquals("CODELIST_ABSTAIN",abstain.path("code").asText());
    var model=exchange.at("/CHECK_I/request/body/evidence/model");
    var summary=CodelistEvidence.summary(exchange.at("/ARTIFACT_I_receipt/response/body/content"));
    var original=exchange.at("/PROPOSE/request/body/Arguments/basis").<ObjectNode>deepCopy();
    original.set("source",CodelistChatProjection.source(model.get("source")));
    RowCsvReaderBinding.references(original);
    assertEquals(model.path("revision"),original.path("revision"));
    var controlled=RowCsvPractice.rowStatus(BATCH,CsvContinuation.of(PRACTICE,model.get("source"),3,model.get("revision").asInt(),hash(original),RECEIPT,null));
    RowCsvPractice.verifiedRow(controlled,model,hash(original),RECEIPT,JSON.createArrayNode().add(summary));
    assertTrue(controlled.at("/codelistSummaries/0/schemeIri").isTextual());
    example("csv-row-vocabulary",controlled);
  }

  private void partialQuarantine() throws Exception {
    String csv="sigla,titolo\nA,x\nA,x\nB,z\n";
    var source=csvProofs(csv).source();
    var basis=new RowCsvAccessTest().basis;
    basis.set("source",source);
    var rows=RowCsv.freeze(basis,csv.getBytes(UTF_8),RowCsvChoices.NONE).rows();
    var out=CsvContinuation.of(PRACTICE,source,4,1,publicBasis(basis),RECEIPT,"CREATED").result("IN_REVIEW");
    out.put("lockVersion",4);
    out.put("challengeId",id("challenge"));
    out.put("challengeExpired",false);
    out.put("challengeRenewable",false);
    out.put("humanReviewPending",true);
    out.put("reviewUrl","https://ouf.example/trusted-human/onboarding/?challenge="+id("challenge"));
    out.put("expiresAt",UNTIL);
    out.put("next",SourceApiConversation.waitStep(Map.of("reviewUrl",out.get("reviewUrl"),"expiresAt",UNTIL,
        "practiceRef",PRACTICE.toString()),"APPROVE_OR_REJECT","SOURCE_REVIEW","Controlla la scheda."));
    out.put("rowOutcome",new RowCsvRowOutcome.Decision(basis,RowCsvRowOutcome.of(basis.get("plan"),rows),null));
    var reply=example("csv-quarantine-partial",ChatbotWire.workflow("review-read",CsvPracticeState.IN_REVIEW.observe(out)));
    assertEquals("PARTIAL",reply.at("/rowOutcome/status").asText());
    assertEquals("THS",reply.at("/rowOutcome/questions/0/answeredIn").asText());
  }

  private void meaningChange(ObjectNode original,ObjectNode offers,RowCsvReaderProofs proofs,ObjectNode alternative) throws Exception {
    var command=RowCsvMeaningsTest.command(offers);
    command.withObject("/columns/2").set("optionId",alternative.get("optionId"));
    var choices=RowCsvMeaningsTest.parseChoice(command).columns();
    var changed=RowCsvMeanings.compose(original,offers,choices,JSON.createObjectNode());
    assertEquals(2,changed.required("revision").intValue());
    var privateCopy=changed.deepCopy();
    RowCsvReaderBinding.restore(privateCopy,proofs.source(),proofs);
    RowDraft.readers(privateCopy,proofs);
    RowCsv.freeze(privateCopy,CSV.getBytes(UTF_8),RowCsvChoices.NONE,null,true,proofs.rule());
    var plan=new CsvMeaningHistory.Plan(offers,changed,1,JSON.createObjectNode());
    var csv=CsvContinuation.of(PRACTICE,proofs.source(),5,2,hash(changed),null,null);
    var out=csv.result("VERIFYING");
    out.put("lockVersion",5);
    out.put("next",csv.verification());
    out.put("meaningChange",CsvMeaningHistory.change(plan,2,original,choices,offers));
    out.put("meaningReview",new CsvMeaningHistory.Snapshot(CsvMeaningHistory.State.VERIFYING,choices).summary(offers));
    var reply=example("csv-meaning-change",ChatbotWire.workflow("review-read",CsvPracticeState.PREPARING.observe(out)));
    assertFalse(reply.at("/meaningChange").has("basis"));
    assertEquals(hash(original),reply.at("/meaningChange/originBasisHash").asText());
    assertEquals(hash(changed),reply.at("/meaningChange/basisHash").asText());
    assertEquals(alternative.get("optionId"),reply.at("/meaningChange/columns/2/optionId"));
  }

  private void csv(JsonNode unit) throws Exception {
    var proofs=prove(unit,CSV);
    var source=proofs.source();
    var stored=pin(source,proofs);
    var meta=table(CSV).unit().evidence();
    var compact=CodelistChatProjection.csvPin(stored,source,proofs,meta);
    var response=CodelistChatProjection.csvSource(source,proofs);
    example("csv-open",ChatbotWire.workflow("create",RowCsvPractice.opened(PRACTICE,source)));
    var draft=CsvContinuation.of(PRACTICE,source,1,0,null,null,null).result("PINNED");
    draft.put("lockVersion",1);
    draft.put("next",SourceApiNext.blocked("CSV_PROPOSAL_REQUIRED","AGENT",List.of(),"Prepara la proposta."));
    example("csv-read",ChatbotWire.workflow("review-read",CsvPracticeState.PREPARING.observe(draft)));
    example("csv-pin",CodelistChatProjection.csvPin(pin(source,null),source,null,meta));
    example("csv-source",CodelistChatProjection.csvSource(source,null));
    example("csv-pin-typed",compact);
    example("csv-source-typed",response);
    assertEquals(hash(response.get("readerProofs")),compact.at("/typedColumns/proofHash").asText());
    assertEquals(hash(response.get("source")),compact.path("profileHash").asText());
    assertEquals("IDENTITY",response.at("/readerProofs/columns/0/reader").asText());
    assertTrue(response.at("/readerProofs/columns/2/requiresConfirmation").asBoolean());
    var changed=prove(unit,CSV.replace("42","57"));
    assertNotEquals(proofs.marker(),changed.marker());
    assertEquals(response,CodelistChatProjection.csvSource(changed.source(),changed));
    assertEquals(compact,CodelistChatProjection.csvPin(pin(changed.source(),changed),changed.source(),changed,table(CSV.replace("42","57")).unit().evidence()));
    assertThrows(IllegalArgumentException.class,()->CodelistChatProjection.csvPin(stored,changed.source(),changed,meta));
    var inconsistent=source.deepCopy();
    ((ObjectNode)inconsistent.at("/observed/columns/Codice")).put("distinctCount",2);
    assertThrows(IllegalArgumentException.class,()->CodelistChatProjection.csvPin(pin(inconsistent,null),inconsistent,null,meta));
    var large=prove(unit,CSV.replace("42","2147483648"));
    assertTrue(CodelistChatProjection.csvSource(large.source(),large)
        .at("/readerProofs/columns/1/requiresBigInteger").asBoolean());
    var proposal=typedBasis(proofs);
    var offers=typedOffers(proposal);
    var other=offers.withObject("/columns/2/options/0").deepCopy().put("label","Altra data");
    other.withObject("/leaf/target").put("propertyIri","urn:fixture:dataAlternativa");
    offers.withArray("/columns/2/options").add(RowCsvMeaningsTest.sign(other));
    RowCsvMeanings.validate(proposal,offers,proofs);
    var args=JSON.createObjectNode().put("expectedVersion",1).put("expectedRevision",0).put("batchId",BATCH)
        .put("practiceRef",PRACTICE.toString()).put("commandKey",id("propose").toString());
    args.set("analysisId",proposal.required("analysisId"));
    args.set("basis",proposal);
    args.set("meaningOffers",offers);
    example("csv-proposal-typed",args);
    String basis=hash(proposal);
    var selected=proposal.deepCopy();
    RowCsvReaderBinding.restore(selected,source,proofs);
    var draftModel=RowDraft.first(UUID.fromString(args.path("analysisId").asText()),stored,source,selected,null);
    RowDraft.readers(draftModel,proofs);
    var frozen=RowCsv.freeze(draftModel,CSV.getBytes(UTF_8),RowCsvChoices.NONE,null,true,proofs.rule());
    var callback=new RowCsvSemanticFixture().attest(JSON.createObjectNode().set("basis",draftModel),false);
    var model=(ObjectNode)callback.get("model");
    RowModel.validate(model,callback.get("manifest"));
    var renewal=CsvContinuation.of(PRACTICE,source,4,1,basis,RECEIPT,"EXPIRED").result("IN_REVIEW");
    renewal.put("lockVersion",4);
    renewal.put("challengeExpired",true);
    renewal.put("challengeRenewable",true);
    renewal.put("humanReviewPending",false);
    renewal.put("expiresAt",UNTIL);
    renewal.put("next",RowCsvPractice.renewStep(PRACTICE,SOURCE,BATCH,SourceUnitProfiles.chatTable(source),4,id("expired")));
    example("csv-review-renew",ChatbotWire.workflow("review-read",CsvPracticeState.IN_REVIEW.observe(renewal)));
    var pending=CsvContinuation.of(PRACTICE,source,2,1,basis,null,null);
    var verified=CsvContinuation.of(PRACTICE,source,3,1,basis,RECEIPT,null);
    example("csv-propose",pending.result("VERIFYING"));
    var lookup=RowCsvPractice.reconciliation(RowIntent.original("PROPOSE",args).digest(),
        CsvContinuation.of(PRACTICE,source,1,0,null,null,null));
    example("csv-reconcile-unknown",lookup);
    example("csv-reconcile",RowCsvPractice.reconciled(lookup.get("requestHash").asText(),verified,3,"PASS"));
    var row=RowCsvPractice.rowStatus(BATCH,pending);
    example("csv-row-wait",row);
    row=RowCsvPractice.rowStatus(BATCH,verified);
    RowCsvPractice.verifiedRow(row,model,basis,RECEIPT,null);
    row.set("rowOutcome",new RowCsvRowOutcome.Decision(model,RowCsvRowOutcome.of(model.get("plan"),frozen.rows()),null).summary);
    example("csv-row-verified",row);
    var failed=model.deepCopy();
    failed.withObject("/result").put("status","BLOCKED");
    var rule=failed.withObject("/result/rules/0");
    rule.put("status","FAIL").put("severity","ERROR").put("counterexample",CELL).remove("proof");
    rule.putArray("fields").add("Quantita");
    RowModel.validate(failed,callback.get("manifest"));
    var blocked=RowCsvPractice.rowStatus(BATCH,verified);
    RowCsvPractice.verifiedRow(blocked,failed,basis,RECEIPT,null);
    example("csv-row-blocked",blocked);
    meaningChange(proposal,offers,proofs,other);
    partialQuarantine();
    var review=CsvContinuation.of(PRACTICE,source,5,1,basis,RECEIPT,"CANCELLED").result("CHANGES_REQUESTED");
    review.put("lockVersion",5);
    review.put("configurationHash",PRIVATE);
    review.put("changesRequested",true);
    review.put("next",SourceApiNext.blocked("CSV_PROPOSAL_REQUIRED","AGENT",List.of(),"Prepara la proposta."));
    var notes=List.of(new Feedback("FIELD","Quantita",null,"Numero di persone"),
        new Feedback("FIELD","Codice",PRIVATE),new Feedback("FIELD","Data","Numero di persone"));
    review.put("reviewFeedback",CodelistChatProjection.feedback(JSON.readTree(RowCsvPractice.notes(model,notes))));
    var result=example("csv-review-note",ChatbotWire.workflow("review-read",CsvPracticeState.CHANGES_REQUESTED.observe(review)));
    assertEquals("Numero di persone",result.at("/reviewFeedback/0/note").textValue());
    assertEquals("Quantita",result.at("/reviewFeedback/0/target").textValue());
    assertEquals(1,result.findValues("note").size());
    assertEquals(1,result.findValues("searchHint").size());
    assertThrows(IllegalArgumentException.class,()->RowCsvPractice.notes(model,List.of(new Feedback("FIELD","Codice",PRIVATE,"test"))));
  }
}
