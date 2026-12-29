package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.api.ChatbotWire;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Cross-module fixtures. Only the inputs are invented. The public documents are the production projections. */
class CsvChatContractTest {
  private static final Path FILE=Path.of("src/test/resources/contracts/csv-chat-v1.json");
  private static final String CELL="SENTINELLA_PRIVATA_solo_lettere";
  private static final String NOW="2026-01-01T10:00:00Z";
  private static final String TYPED=RowCsvReaderProofs.V3;
  private static final String SOURCE="csv-"+id("source");
  private static final String SINGLE="Città\n"+CELL+"\n";
  private static final String MIXED="Quantità,Data,Scadenza,Inizio,Vuota,Codice\n"
      +"4294967319,03/04/2061,2061-07-24,28-04-2062,,00741\n";
  private static final List<String> FORBIDDEN=Stream.of(CELL,"4294967319","4294967403","49281","03/04/2061",
      "2061-07-24","28-04-2062","00741","X-A","X-B","Foglio privato")
      .flatMap(value->Stream.of(value,RowCsv.digest(value.getBytes(UTF_8)).substring(7),hash(TextNode.valueOf(value)).substring(7)))
      .toList();
  private final ArrayNode cases=JSON.createArrayNode();

  private static UUID id(String name) { return UUID.nameUUIDFromBytes(name.getBytes(UTF_8)); }

  private record Input(UUID practice,ObjectNode source,RowCsvReaderProofs proofs,ObjectNode pin,Map<String,Object> metadata) {}

  private Input input(String name,String csv,String contract) {
    var bytes=csv.getBytes(UTF_8);
    var profile=new ManagedFileProfiler().profile(bytes,"text/csv");
    var asset=id(name+"-asset");
    var practice=id(name+"-practice");
    Map<String,Object> file=JSON.convertValue(Map.of("format","CSV","version",1,"metadata",profile.metadata(),
        "candidate_keys",profile.candidateKeys(),"inferred_schema",profile.columns()),new TypeReference<>(){});
    file.put("asset_id",asset);
    file.put("profile_id",id(name+"-profile"));
    var units=new SourceUnitProfiles(file,new CanonicalHash(JSON));
    var unit=units.find("table:0");
    var ref=units.resolveChat(new SourceUnitProfiles.Reference(id(name+"-profile"),1,unit.ref(),
        (String)units.chatHeader(unit,"text/csv").get("schemaHash")));
    var delimiter=unit.evidence().get("delimiter").toString();
    var proofs=contract==null?null:RowCsv.prove(SOURCE,JSON.valueToTree(ref.asMap()),"1",delimiter,bytes,
        contract,TYPED.equals(contract)?new RowCsvReaderProofs.PartialRule(950,10):null);
    var source=proofs==null?RowCsv.source(SOURCE,JSON.valueToTree(ref.asMap()),"1",delimiter,bytes):proofs.source();
    var pin=RowCsvPractice.initialPin("tenant-test",practice,asset,source,proofs,NOW);
    if ("mixed".equals(name)) pin.putArray("extensions").add("ouf.codelist.v3");
    pin.put("generation","urn:ouf:test:g1").putObject("catalog").put("version","fixture-1")
        .put("publicationSetId",id("catalog").toString()).put("hash",hash(JSON.valueToTree("catalog")));
    Map<String,Object> metadata=Map.of("rows",unit.evidence().get("rows"),"textKeys",unit.evidence().get("textKeys"));
    return new Input(practice,source,proofs,RowCsvPractice.technicalPin(pin,true),metadata);
  }

  private void example(String route,String variant,JsonNode full,JsonNode expected) {
    safe(expected);
    privateHashes(full,expected.toString());
    var item=cases.addObject().put("route",route).put("variant",variant);
    item.set("full",full);
    item.set("expected",expected);
    if ("512-columns".equals(variant)) compact(item);
  }

  // In the 512-column cases a repeat describes an array or a map indexed by c0..c511.
  // Check every element against the template before replacing the collection.
  private static void compact(ObjectNode object) {
    for (var entry:object.properties()) {
      var items=entry.getValue();
      if (items.size()==512) {
        boolean map=items.isObject();
        JsonNode pattern=(map?items.get("c0"):items.get(0)).deepCopy();
        var repeat=JSON.createObjectNode().put("repeat",512).put("kind",map?"map":"array");
        if (map) repeat.put("key","c$i");
        for (int i=0;i<512;i++) {
          var value=map?items.get("c"+i):items.get(i);
          if (pattern instanceof ObjectNode column) {
            if (column.has("ordinal")) column.put("ordinal",i);
            if (column.has("description")) column.put("description","c"+i);
          } else if (pattern.asText().startsWith("c")) pattern=TextNode.valueOf("c"+i);
          assertEquals(pattern,value,"column "+i);
        }
        if (pattern instanceof ObjectNode column) {
          if (column.has("ordinal")) column.put("ordinal","$i");
          if (column.has("description")) column.put("description","c$i");
        } else if (pattern.asText().startsWith("c")) pattern=TextNode.valueOf("c$i");
        repeat.set("item",pattern);
        entry.setValue(repeat);
      } else if (items instanceof ObjectNode child) compact(child);
    }
  }

  private static void safe(JsonNode node) {
    if (node.isObject()) for (var field:node.properties()) {
      String key=field.getKey();
      assertFalse(key.matches("(?i).*(count|length|sample|example|observed|frequency|value|size|minimum|maximum).*")
          && !"columnCount".equals(key),key);
      if (field.getValue().isNumber())
        assertTrue(Set.of("ordinal","columnCount","version","profileVersion","lockVersion","revision","pollAfterSeconds").contains(key),key);
      safe(field.getValue());
    }
    if (node.isArray()) node.forEach(CsvChatContractTest::safe);
    if (node.isTextual()) for (var token:FORBIDDEN) assertFalse(node.asText().contains(token));
  }

  private static void privateHashes(JsonNode node,String wire) {
    if (node.isObject()) for (var entry:node.properties()) {
      // A continuation already carries the public profileHash. Only the owner pin, proof and model bind the private one.
      if (Set.of("fileHash","columnHash","frequenciesHash","proofHash").contains(entry.getKey())
          || "profileHash".equals(entry.getKey()) && (node.has("fileHash") || node.has("planHash")))
        assertFalse(wire.contains(entry.getValue().asText().substring(7)),entry.getKey());
      privateHashes(entry.getValue(),wire);
    }
    if (node.isArray()) node.forEach(child->privateHashes(child,wire));
  }

  private void exchange(String variant,Input in) {
    var proofs=in.proofs();
    var pin=CodelistChatProjection.csvPin(in.pin(),in.source(),proofs,in.metadata());
    var response=CodelistChatProjection.csvSource(in.source(),proofs);
    var source=proofs==null?response:response.required("source");
    assertEquals("PROFILE_VERIFIED",pin.required("verification").asText());
    assertEquals(source.at("/projection/header").size(),pin.required("columnCount").intValue());
    for (String key:List.of("tenant","sourceId","practiceRef","assetId","generation","catalog","version"))
      assertEquals(in.pin().required(key),pin.required(key));
    assertEquals(hash(source),pin.required("profileHash").asText());
    assertEquals(source.required("unitProfileRef"),pin.required("unitProfileRef"));
    var full=JSON.createObjectNode();
    full.set("pin",in.pin());
    full.set("metadata",JSON.valueToTree(in.metadata()));
    full.set("source",in.source());
    if (proofs!=null) {
      full.set("readerProofs",proofs.full());
      var readers=response.required("readerProofs");
      assertEquals(hash(readers),pin.at("/typedColumns/proofHash").asText());
      assertEquals(hash(source),readers.required("profileHash").asText());
      assertEquals(proofs.contract().id(),readers.required("contract").asText());
      assertEquals(readers.get("contract"),response.get("contract"));
      assertEquals(readers.get("contract"),pin.at("/typedColumns/contract"));
      for (int i=0;i<readers.required("columns").size();i++)
        assertEquals(i,readers.get("columns").get(i).required("ordinal").intValue());
      assertEquals(pin.required("columnCount").intValue(),readers.required("columns").size());
      privateHashes(proofs.transport(),pin.toString()+response);
      if ("partial".equals(variant)) assertTrue(readers.at("/columns/0/partial").booleanValue());
      if ("mixed".equals(variant)) example("READER_PROOFS",variant,proofs.full(),readers);
    }
    example("PIN_CHAT",variant,full.deepCopy(),pin);
    example("SOURCE_CHAT",variant,proofs==null?in.source():full.deepCopy().without(List.of("pin","metadata")),response);
    if ("mixed".equals(variant)) {
      var head=in.pin().deepCopy().put("practiceState","DRAFT");
      head.putArray("evidenceHashes");
      var responseForSemantic=RowCsvPractice.semanticPin(head.deepCopy(),in.source(),proofs,in.metadata());
      head.set("readerProofs",proofs.transport());
      var item=cases.addObject().put("route","PIN_SEMANTIC").put("variant",variant);
      item.set("full",full);
      var expected=item.putObject("expected");
      expected.set("pin",head);
      expected.set("csvPin",pin);
      expected.set("csvSource",response);
      assertEquals(expected,responseForSemantic);
    }
  }

  private void vocabulary() throws Exception {
    // Use the fictional exchange for the rule and the response of the external owner.
    var vectors=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v3/vectors.json")));
    var proposal=vectors.at("/PROPOSE/request/body/Arguments/basis/plan/leaves/1/codelist");
    var model=vectors.withObject("/CHECK_I/request/body/evidence/model");
    var raw="sigla;titolo\nAA;X-A\nBB;X-B\nCC;X-B\n".getBytes(UTF_8);
    var source=RowCsv.source("prisma-csv",model.at("/source/unitProfileRef"),"prisma-projection-1",";",raw);
    model.set("source",source);
    var columns=RowCsv.freeze(model,raw,RowCsvChoices.NONE).columns();
    var context=vectors.withObject("/ARTIFACT_I_evidence/response/body/content/context").put("profileHash",hash(source));
    var evidence=CodelistCsvV2.collect(context,proposal,columns,3);
    var receipt=vectors.withObject("/ARTIFACT_I_receipt/response/body/content")
        .put("profileHash",hash(source)).put("evidenceHash",hash(evidence)).put("status","VERIFIED_PARTIAL");
    receipt.withObject("/rows").put("total",3).put("positive",1).put("doubt",2);
    receipt.withObject("/distinct").put("positive",1).put("doubt",1);
    var rule=model.withObject("/plan/leaves/1/codelist");
    rule.withObject("/verification").put("receiptHash",hash(receipt));
    CodelistCsvV2.validate(proposal,evidence,receipt,rule.deepCopy().without("evidenceRef"));
    model.withObject("/evidence/0").set("detail",source.at("/observed/fileHash"));
    model.withObject("/result").remove("approval");
    model.withObject("/result").set("binding",RowModel.binding(model));
    var summaries=JSON.createArrayNode().add(CodelistEvidence.summary(receipt));
    var full=JSON.createObjectNode();
    full.set("codelistSummaries",summaries);
    full.set("leaves",model.at("/plan/leaves"));
    var compact=CodelistChatProjection.vocabularies(summaries,model);
    assertTrue(compact.at("/0/schemeIri").isTextual());
    example("CODELIST_SUMMARIES","doubt",full,compact);
    var original=vectors.withObject("/PROPOSE/request/body/Arguments/basis");
    original.set("source",CodelistChatProjection.source(source));
    RowCsvReaderBinding.references(original);
    rowRead("doubt",UUID.fromString(context.required("practiceRef").asText()),model,original,summaries);

    var legacy=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist.v1/vectors/10-partial-coverage/case.json")));
    var summary=CodelistEvidence.validate(legacy.required("evidence"),legacy.required("receipt"));
    var previous=Map.of("codelists",List.of(summary));
    example("CODELIST_SUMMARIES","legacy",JSON.valueToTree(previous),CodelistChatProjection.workflow(previous));

    var abstain=vectors.at("/VERIFY_ABSTAIN");
    var request=abstain.at("/request/body");
    var refusal=assertThrows(CodelistPractice.Abstention.class,()->CodelistCsvV2.response(
        request.required("proposal"),request.required("evidence"),abstain.at("/response/body")));
    var body=Map.of("code","CODELIST_ABSTAIN","codelists",refusal.all);
    example("CODELIST_ABSTAIN","incompatible",JSON.valueToTree(body),JSON.valueToTree(CodelistChatProjection.error(body)));
  }

  private void rowRead(String variant,UUID practice,ObjectNode model,ObjectNode original,ArrayNode summaries) {
    var receiptId=id(variant+"-receipt");
    var csv=CsvContinuation.of(practice,model.required("source"),3,model.get("revision").asInt(),hash(original),receiptId,null);
    var status=RowCsvPractice.rowStatus("a".repeat(64),csv);
    var starting=JSON.createObjectNode();
    starting.set("status",status.deepCopy());
    starting.set("model",model);
    starting.set("proposal",original);
    if (summaries!=null) starting.set("codelistSummaries",summaries);
    RowCsvPractice.verifiedRow(status,model,hash(original),receiptId,summaries);
    example("ROW_READ",variant,starting,status);
  }

  private void plainRow() throws Exception {
    var vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=vector.withObject("/rounds/0/callback/model");
    var source=model.required("source");
    var bytes=vector.required("csv").asText().getBytes(UTF_8);
    assertEquals(source,RowCsv.source(source.required("sourceId").asText(),source.required("unitProfileRef"),
        source.required("schemaVersion").asText(),source.at("/projection/delimiter").asText(),bytes));
    RowCsv.freeze(model,bytes,RowCsvChoices.NONE);
    var original=RowDraft.basis(model);
    original.set("source",CodelistChatProjection.source(source));
    RowCsvReaderBinding.references(original);
    rowRead("verified",id("verified"),model,original,null);
  }

  private void continuation(Input base) {
    var csv=CsvContinuation.of(base.practice(),base.source(),1,0,null,null,null);
    var state=csv.result("PINNED");
    state.put("lockVersion",1);
    state.put("next",SourceApiNext.blocked("CSV_PROPOSAL_REQUIRED","AGENT",List.of(),"Prepara la proposta."));
    var read=CsvPracticeState.PREPARING.observe(state);
    var resumed=JSON.createObjectNode();
    resumed.set("source",base.source());
    resumed.set("practice",JSON.valueToTree(read));
    example("source.onboarding.read","resume",resumed,JSON.valueToTree(ChatbotWire.workflow("review-read",read)));
    var destination=JSON.createObjectNode().put("mode","REPLACE").put("sourceId",SOURCE)
        .put("basePracticeRef",base.practice().toString()).put("basePublicationRef",id("publication").toString());
    var rows=JSON.createArrayNode();
    rows.addObject().put("visibleSince",NOW).put("name",CELL).put("visibleRows",1).set("destination",destination);
    example("DESTINATIONS","replace",rows,CodelistChatProjection.destinations(rows));
    var next=input("replacement",MIXED.replace("4294967319","4294967403"),TYPED);
    assertNotEquals(base.practice(),next.practice());
    assertEquals(destination.get("sourceId"),next.source().get("sourceId"));
    assertNotEquals(base.source().at("/observed/fileHash"),next.source().at("/observed/fileHash"));
    var opened=RowCsvPractice.opened(next.practice(),next.source());
    var full=JSON.createObjectNode();
    full.set("destination",destination);
    full.set("source",next.source());
    full.set("practice",JSON.valueToTree(opened));
    example("source.onboarding.create","replace",full,JSON.valueToTree(ChatbotWire.workflow("create",opened)));
    exchange("replacement",next);
  }

  private void excel() throws Exception {
    try (var book=new XSSFWorkbook();var bytes=new ByteArrayOutputStream()) {
      var sheet=book.createSheet("Foglio privato");
      var header=sheet.createRow(0);
      header.createCell(0).setCellValue("Città");
      header.createCell(1).setCellValue("Quantità");
      var row=sheet.createRow(1);
      row.createCell(0).setCellValue(CELL);
      row.createCell(1).setCellValue("4294967319");
      book.write(bytes);
      var reader=new ManagedFileContentInspector(new MockEnvironment()
          .withProperty("ouf.onboarding.source-time-zone","Europe/Rome")
          .withProperty("ouf.onboarding.row-model.csv-reader-proofs-v1","true")).excel();
      var raw=bytes.toByteArray();
      var csv=reader.confirm(raw,"xlsx",reader.preview(raw,"xlsx",0,1).choice()).csv();
      exchange("xlsx-confirmed",input("xlsx",new String(csv,UTF_8),null));
    }
  }

  @Test void contract() throws Exception {
    exchange("one-cell",input("single",SINGLE,null));
    var mixed=input("mixed",MIXED,TYPED);
    exchange("mixed",mixed);
    exchange("dates-v2",input("dates","Data,Nota\n03/04/2061,"+CELL+"\n",RowCsvReaderProofs.V2));
    exchange("partial",input("partial","Quantità,Vuota\n"+"49281,\n".repeat(19)+CELL+",\n",TYPED));
    plainRow();
    vocabulary();
    continuation(mixed);
    excel();
    var header=IntStream.range(0,512).mapToObj(i->"c"+i).collect(Collectors.joining(","));
    exchange("512-columns",input("wide",header+"\n"+"49281,".repeat(511)+"49281\n",RowCsvReaderProofs.V1));
    var actual=JSON.createObjectNode().put("schemaVersion",1);
    actual.set("cases",cases);
    var normalized=JSON.readTree(canonical(actual));
    if (Boolean.getBoolean("csv.chat.generate"))
      Files.writeString(FILE,normalized.toPrettyString().replace("\r\n","\n")+"\n",UTF_8);
    assertTrue(Files.exists(FILE),"Missing "+FILE);
    var expected=JSON.readTree(Files.readString(FILE));
    assertEquals(expected.required("schemaVersion"),normalized.required("schemaVersion"));
    assertEquals(expected.required("cases").size(),cases.size());
    for (int i=0;i<cases.size();i++) assertEquals(expected.get("cases").get(i),normalized.get("cases").get(i),
        cases.get(i).get("route")+" "+cases.get(i).get("variant"));
  }

  @Test void changingValuesLengthsAndRowCountsLeavesTheSamePublicDocuments() {
    var first=input("single",SINGLE,TYPED);
    for (var csv:List.of("Città\nAltro\n","Città\nBreve\nAltra\n")) {
      var second=input("single",csv,TYPED);
      assertNotEquals(first.proofs().marker(),second.proofs().marker());
      assertEquals(CodelistChatProjection.csvSource(first.source(),first.proofs()),
          CodelistChatProjection.csvSource(second.source(),second.proofs()));
      assertEquals(CodelistChatProjection.csvPin(first.pin(),first.source(),first.proofs(),first.metadata()),
          CodelistChatProjection.csvPin(second.pin(),second.source(),second.proofs(),second.metadata()));
    }
  }
}
