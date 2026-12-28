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

  @Test void ownerResponses() throws Exception {
    var ref=file("CSV","text/csv",CSV.getBytes(UTF_8),true);
    file("XLSX",ManagedFileContentInspector.XLSX,workbookBytes(),false);
    file("ACCESS","application/x-msaccess",accessBytes(temp),true);
    file("SHAPEFILE","application/zip",ShapefileReaderTest.point(CELL,13.7654321,45.6123456),true);
    file("GEOPACKAGE",ManagedFileContentInspector.GPKG,geoBytes(temp),true);
    receipts();
    csv(ref);
    try (var files=Files.list(CONTRACT)) {
      assertEquals(names,files.filter(p->p.toString().endsWith(".json"))
          .map(p->p.getFileName().toString()).collect(Collectors.toSet()));
    }
  }

  private JsonNode file(String format,String media,byte[] bytes,boolean confirmed) throws Exception {
    String key=format.toLowerCase(Locale.ROOT);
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
    var header=units.header(unit,media);
    int end=unit.columns().size();
    for (int i=0;i<end;i+=2) {
      var part=paging.unit(units.header(unit,media),unit,Map.of(),"tenant","subject",i,2,null);
      page(key+"-unit-"+i,CodelistChatProjection.page(part,confirmed));
    }
    if (format.equals("CSV")) {
      for (int i=0;i<end;i+=2) {
        var part=paging.chatColumns(retained,"tenant","subject",null,i,2,true);
        assertEquals(first.get("schemaHash"),part.get("schemaHash"));
        assertTrue(paging.matchesSchema(retained,(String)part.get("schemaHash")));
        page("csv-columns-"+i,part);
      }
      var pending=paging.chatProfile(retained,null,"tenant","subject",false);
      example("csv-header-pending",preview(pending,State.PROFILE_AVAILABLE,Reason.PROFILE_READY));
    }
    return JSON.valueToTree(new SourceUnitProfiles.Reference(profile,1,unit.ref(),(String)header.get("schemaHash")).asMap());
  }

  private void page(String name,Map<String,Object> part) throws Exception {
    example(name,preview(part,State.PROFILE_COLUMNS,Reason.COLUMN_PAGE));
  }

  private void receipts() throws Exception {
    var handoff=id("handoff");
    example("picker",CodelistChatProjection.receipt(Map.of("handoffId",handoff,"state","PENDING","issuedAt",NOW,
        "waitUntil",UNTIL,"observationVersion","1","pickerUrl","https://ouf.example/trusted-human/managed-files/?handoff="+handoff)));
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
    var pin=JSON.createObjectNode().put("tenant","tenant").put("sourceId",SOURCE).put("practiceRef",PRACTICE.toString())
        .put("assetId",id("csv-asset").toString()).put("profileHash",hash(source))
        .put("fileHash",source.at("/observed/fileHash").textValue()).put("version",1).put("state","ACTIVE")
        .put("eligibleFrom",NOW).put("generation","urn:ouf:catalog:1");
    pin.set("unitProfileRef",source.get("unitProfileRef"));
    pin.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
    pin.putObject("catalog").put("hash",hash(JSON.valueToTree("catalog"))).put("version","1")
        .put("publicationSetId",id("catalog").toString());
    if (proofs!=null) {
      pin.set("typedColumns",proofs.marker());
      pin.putArray("extensions").add("ouf.codelist.v3");
    }
    return RowCsvPractice.technicalPin(pin,true);
  }

  private static RowCsvReaderProofs prove(JsonNode unit,String csv) {
    return RowCsv.prove(SOURCE,unit,"1",",",csv.getBytes(UTF_8),RowCsvReaderProofs.V3,new RowCsvReaderProofs.PartialRule(950,10));
  }

  private void csv(JsonNode unit) throws Exception {
    var proofs=prove(unit,CSV);
    var source=proofs.source();
    var stored=pin(source,proofs);
    var compact=CodelistChatProjection.csvPin(stored,source,proofs);
    var response=CodelistChatProjection.csvSource(source,proofs);
    example("csv-open",ChatbotWire.workflow("create",RowCsvPractice.opened(PRACTICE,source)));
    var draft=new LinkedHashMap<String,Object>();
    RowCsvPractice.describeVersion(draft,PRACTICE,source,"DRAFT",1,0);
    draft.put("next",RowCsvPractice.recorded());
    example("csv-read",ChatbotWire.workflow("review-read",CsvPracticeState.PREPARING.observe(draft)));
    var renewal=new LinkedHashMap<String,Object>();
    RowCsvPractice.describeVersion(renewal,PRACTICE,source,"IN_REVIEW",4,1);
    renewal.put("challengeExpired",true);
    renewal.put("challengeRenewable",true);
    renewal.put("humanReviewPending",false);
    renewal.put("challengeStatus","EXPIRED");
    renewal.put("expiresAt",UNTIL);
    renewal.put("receiptRef",RECEIPT);
    renewal.put("next",RowCsvPractice.renewStep(PRACTICE,SOURCE,BATCH,SourceUnitProfiles.Reference.parse(unit),4,id("expired")));
    example("csv-pin",CodelistChatProjection.csvPin(pin(source,null),source,null));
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
    assertEquals(compact,CodelistChatProjection.csvPin(pin(changed.source(),changed),changed.source(),changed));
    assertThrows(IllegalArgumentException.class,()->CodelistChatProjection.csvPin(stored,changed.source(),changed));
    var inconsistent=source.deepCopy();
    ((ObjectNode)inconsistent.at("/observed/columns/Codice")).put("distinctCount",2);
    assertThrows(IllegalArgumentException.class,()->CodelistChatProjection.csvPin(pin(inconsistent,null),inconsistent,null));
    var large=prove(unit,CSV.replace("42","2147483648"));
    assertTrue(CodelistChatProjection.csvSource(large.source(),large)
        .at("/readerProofs/columns/1/requiresBigInteger").asBoolean());
    var model=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("analysisId",id("analysis").toString()).put("revision",1);
    model.set("source",response.get("source"));
    model.set("catalog",stored.get("catalog"));
    var leaves=model.putObject("plan").putArray("leaves");
    for (var field:source.at("/projection/header")) leaves.addObject().put("field",field.asText());
    ((ObjectNode)model.get("plan")).putArray("groups").addObject().put("id","record");
    String basis=hash(model);
    renewal.put("basisHash",basis);
    example("csv-review-renew",ChatbotWire.workflow("review-read",CsvPracticeState.IN_REVIEW.observe(renewal)));
    example("csv-propose",RowCsvPractice.commandResult(PRACTICE,2,"VERIFYING"));
    var lookup=RowCsvPractice.reconciliation(hash(JSON.valueToTree(List.of("PROPOSE",basis))));
    example("csv-reconcile-unknown",lookup);
    example("csv-reconcile",RowCsvPractice.reconciled(lookup,PRACTICE,3,"PASS"));
    model.set("source",source);
    model.putObject("result").put("status","PASS");
    var row=RowCsvPractice.rowStatus(BATCH,PRACTICE,2);
    example("csv-row-wait",row);
    row=RowCsvPractice.rowStatus(BATCH,PRACTICE,3);
    RowCsvPractice.verifiedRow(row,model,basis,RECEIPT,null);
    example("csv-row-verified",row);
    ((ObjectNode)model.get("result")).put("status","BLOCKED");
    var blocked=RowCsvPractice.rowStatus(BATCH,PRACTICE,3);
    RowCsvPractice.verifiedRow(blocked,model,basis,RECEIPT,null);
    example("csv-row-blocked",blocked);
    ((ObjectNode)model.get("result")).put("status","PASS");
    var summaries=JSON.createArrayNode();
    summaries.addObject().put("contract","ouf.codelist.summary.v3").put("field","Codice").put("status","VERIFIED")
        .put("distinct",1).put("sample",CELL);
    var controlled=RowCsvPractice.rowStatus(BATCH,PRACTICE,3);
    RowCsvPractice.verifiedRow(controlled,model,basis,RECEIPT,summaries);
    example("csv-row-vocabulary",controlled);
    var review=new LinkedHashMap<String,Object>();
    RowCsvPractice.describeVersion(review,PRACTICE,source,"CHANGES_REQUESTED",5,1);
    review.put("basisHash",basis);
    review.put("receiptRef",RECEIPT);
    review.put("configurationHash",PRIVATE);
    review.put("changesRequested",true);
    review.put("next",RowCsvPractice.recorded());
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
