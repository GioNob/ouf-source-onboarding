package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.*;

@ExtendWith(OutputCaptureExtension.class)
class CsvDiscoveryEligibilityTest {
  final ObjectNode fixture,model=JSON.createObjectNode(),warnings=JSON.createObjectNode();
  final ObjectNode leaf,manifest,choice=JSON.createObjectNode().put("ordinal",1);
  final UUID entry;
  CsvDiscoveryEligibilityTest() throws Exception {
    fixture=parse(getClass().getResourceAsStream("/discovery/external-v2.json").readAllBytes());
    entry=UUID.fromString(fixture.at("/confirm/lexiconEntryId").asText());
    manifest=manifest(entry,"c",true);
    model.put("revision",2);
    var projection=model.putObject("source").put("mode","CSV").putObject("projection")
        .put("encoding","UTF-8").put("delimiter",",").put("quote","\"");
    projection.putArray("header").add("id").add("c");
    leaf=model.putObject("plan").putArray("leaves").addObject().put("field","c").put("action","EXCLUDE")
        .put("policyRef",RowV2.CSV_POLICY).put("dataAccessLabel","RESTRICTED").put("accessReason",RowV2.RESTRICTED_REASON);
  }

  static ObjectNode manifest(UUID id,String heading,boolean automatic) {
    var doc=JSON.createObjectNode();
    var term=doc.putArray("entries").addObject().put("id",id.toString());
    term.putArray("meaningTerms").add("colore");
    term.putArray("classTerms").add("oggetto");
    term.putObject("searchForms").putArray("colore").add("color");
    term.withObject("/searchForms").putArray("oggetto").add("oggetto");
    var rule=doc.putArray("rules").addObject().put("heading",heading).put("kind","DECIMAL");
    rule.putArray("entries").add(id.toString());
    if(automatic) rule.put("automatic",id.toString());
    return doc;
  }

  byte[] file(String data,int count) {
    var bytes=("id,"+leaf.path("field").asText()+"\n"+data).getBytes(StandardCharsets.UTF_8);
    model.withObject("/source/observed").put("rowCount",count).put("fileHash",RowCsv.digest(bytes));
    return bytes;
  }

  CsvDiscoveryClassification classify(byte[] bytes,UUID confirmed) {
    var lexicon=CsvDiscoveryLexicon.parse("2026-12-01",manifest);
    return CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,choice.has("action")?choice:null,
        lexicon,confirmed,null,()->bytes);
  }

  ObjectNode result(String data) {
    return classify(file(data,1),null).response();
  }

  @Test void noPropertyNoOtherChoicesAndNoPublication() {
    var bytes=file("private,42\n",1);
    var before=model.deepCopy();
    var decision=classify(bytes,null);
    assertEquals("ALLOWED",decision.state().name());
    assertFalse(RowV2.openable(leaf));
    assertEquals(before,model);
    var expected=fixture.get("metadata");
    var out=CsvDiscoveryEvidence.document(expected,2,1,UUID.fromString(expected.get("operationId").asText()),3,decision);
    assertEquals(expected,out);
    assertEquals(hash(out.deepCopy().without("evidenceHash")),out.get("evidenceHash").asText());
    assertEquals(hash(fixture.get("schema")),out.at("/unitProfileRef/schemaHash").asText());
    assertEquals(hash(fixture.get("batchBasis")).substring(7),fixture.at("/read/batchId").asText());
    assertEquals(hash(fixture.get("configurationBasis")),fixture.at("/confirm/configurationHash").asText());
    var proof=MeaningMetadata.Query.parseRequest(fixture.get("verify"),true);
    assertEquals(out,proof.checked(out));
    for(var bad:List.of(out.deepCopy().put("classificationGeneration",4),out.deepCopy().put("operationId",entry.toString()),
        out.deepCopy().put("evidenceHash",hash(model)),fixture.withObject("/local")))
      assertThrows(DomainFailure.class,()->proof.checked(bad));
  }

  @Test void genericPropertyNeverSuppliesArbitraryWordsAndHumanOnlySelectsById() {
    leaf.put("action","INCLUDE").putObject("target").put("role","PROPERTY").put("propertyIri","urn:generic");
    var bytes=file("private,42\n",1);
    assertEquals(List.of("colore"),classify(bytes,null).entry().meaning());
    manifest.withObject("/rules/0").remove("automatic");
    assertEquals(fixture.get("human"),classify(bytes,null).response());
    assertEquals("HUMAN_CONFIRMED_LEXICON_TERM",classify(bytes,entry).field());
    assertThrows(SecurityException.class,()->classify(bytes,UUID.randomUUID()));
    var command=CsvDiscoveryEligibility.parseCommand(fixture.get("confirm").toString().getBytes(StandardCharsets.UTF_8));
    assertEquals(fixture.get("recorded"),command.recorded(3));
  }

  @Test void restrictedAndExcludedAreNotProvisional() {
    choice.put("action","EXCLUDE").put("open",false);
    assertEquals("HUMAN_EXCLUDED",result("private,2").path("reasonCode").asText());
    choice.put("action","SELECT");
    assertEquals(fixture.get("local"),result("private,2"));
    choice.remove("action");
    leaf.putObject("target").put("role","IDENTITY");
    assertEquals("TECHNICAL_OR_IDENTITY_COLUMN",result("private,2").path("reasonCode").asText());
  }

  @Test void checkedDoesNotOverrideSignalsAndPrivateDataNeverAppears(CapturedOutput logs) {
    choice.put("action","SELECT").put("open",true).put("checked",true);
    for(String value:List.of("private@example.invalid","Private Person","3311234567")) {
      var denied=result("x,"+value);
      assertEquals("PERSONAL_DATA_RISK",denied.path("reasonCode").asText());
      assertFalse(denied.toString().contains(value));
      assertFalse(logs.getAll().contains(value));
    }
    warnings.put("c","private");
    assertEquals("PERSONAL_DATA_RISK",result("x,42").path("reasonCode").asText());
  }

  @Test void noExtractionFromNamesOfficesOrInternalCodes() {
    for(String name:List.of("Nome private","Ufficio private","RIF_UFF_031","Mario Rossi","c private")) {
      model.withArray("/source/projection/header").set(1,JSON.getNodeFactory().textNode(name));
      leaf.put("field",name);
      var denied=result("x,42");
      assertFalse(denied.has("meaningTerms"));
      assertFalse(denied.toString().contains(name));
    }
  }

  @Test void fullFileIncludesOtherColumnsUnicodeStemsAndExpansions() {
    manifest.withArray("/entries/0/searchForms/colore").add("tinta");
    for(String word:List.of("COLOrÉ","ｃｏｌｏｒｅ","colore\u0301","co\u200blore","oggetto","Color","tìnta","x-colore")) {
      var decision=classify(file("private,1\n"+word+",2\n",2),null);
      assertEquals("UNSAFE_MEANING_TERMS",decision.response().path("reasonCode").asText(),word);
    }
    manifest.withObject("/entries/0/searchForms").remove("colore");
    assertThrows(IllegalArgumentException.class,()->result("private,1"));
  }

  @Test void interruptedIncompleteOrChangedFileCannotRelease() {
    assertEquals(fixture.get("pending"),classify(file("x,1\n",2),null).response());
    assertEquals(fixture.get("pending"),result("x,free"));
    assertEquals(fixture.get("pending"),result("x,"));
    var bytes=file("x,1\n",1);
    bytes[0]++;
    assertThrows(DomainFailure.class,()->classify(bytes,null));
    assertThrows(DomainFailure.class,()->new CsvResponseTime(java.time.Duration.ZERO).call(()->classify(bytes,null)));
    assertEquals("ALLOWED",classify(file("x,1\n",1),null).state().name());
  }

  @Test void prefixSavedBeforeTimeoutDoesNotAuthorizeTheUnseenTail() {
    var lexicon=CsvDiscoveryLexicon.parse("2026-12-01",manifest);
    var bytes=file("x,4\n".repeat(2048)+"colore,1\n",2049);
    var prefix=new java.util.concurrent.atomic.AtomicInteger();
    var progress=new CsvDiscoveryEligibility.Progress() {
      public int completed() { return prefix.get(); }
      public void save(int rows) {
        prefix.set(rows);
        new CsvResponseTime(java.time.Duration.ZERO).requireTime();
      }
    };
    assertThrows(DomainFailure.class,()->CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,
        lexicon,null,null,()->bytes,progress));
    assertEquals(2048,prefix.get());
    var resumed=CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lexicon,null,null,()->bytes,progress);
    assertEquals("UNSAFE_MEANING_TERMS",resumed.reason());
  }

  @Test void localChoicesAndVerifiedLabelsUseOnlyTheApprovedSubset() {
    manifest.withObject("/rules/0").remove("automatic");
    var lexicon=CsvDiscoveryLexicon.parse("2026-12-01",manifest);
    var bytes=file("a,1",1);
    var verified=CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lexicon,null,"colore",()->bytes);
    assertEquals("VERIFIED_PROPERTY_LABEL",verified.field());
    var columns=JSON.createArrayNode();
    var column=columns.addObject().put("title","c").put("ordinal",1).put("use","VALUE");
    assertEquals(entry.toString(),lexicon.choices(columns,warnings).at("/columns/0/lexiconEntryIds/0").asText());
    column.putObject("choice").put("open",false);
    assertTrue(lexicon.choices(columns,warnings).path("columns").isEmpty());
    assertEquals(fixture.get("human"),CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,
        lexicon,null,"private",()->bytes).response());
  }

  @Test void noHumanOverrideForRestrictedRulesAutomaticOnlyOrPersonalEntries() {
    var bytes=file("a,2",1);
    assertThrows(SecurityException.class,()->classify(bytes,entry));
    var restricted=manifest.withObject("/rules/0").put("kind","RESTRICTED");
    restricted.remove("automatic");
    restricted.putArray("entries");
    assertEquals(fixture.get("local"),classify(bytes,entry).response());
    var term=manifest.withObject("/entries/0");
    term.putArray("meaningTerms").add("Mario_Rossi");
    term.withObject("/searchForms").putArray("mario").add("mario");
    term.withObject("/searchForms").putArray("rossi").add("rossi");
    assertThrows(IllegalArgumentException.class,()->classify(bytes,null));
  }

  @Test void badOrOverlongEntriesFailClosed() {
    for(String term:List.of("x","one two","abc1","prova_ora_ancora_altro","a".repeat(33),"caffe\u0300")) {
      var doc=manifest.deepCopy();
      doc.withObject("/entries/0").putArray("meaningTerms").add(term);
      assertThrows(IllegalArgumentException.class,()->CsvDiscoveryLexicon.parse("2026-12-01",doc));
    }
    var item=manifest.withObject("/entries/0");
    item.putArray("meaningTerms").add("a".repeat(32));
    item.putArray("classTerms").add("b".repeat(17));
    item.withObject("/searchForms").putArray("a".repeat(32)).add("aa");
    item.withObject("/searchForms").putArray("b".repeat(17)).add("bb");
    assertThrows(IllegalArgumentException.class,()->CsvDiscoveryLexicon.parse("2026-12-01",manifest));
  }

  @Test void closedContracts() {
    for(String key:List.of("read","verify","confirm")) {
      var doc=fixture.withObject("/"+key);
      java.util.function.Consumer<byte[]> validate=raw->{
        if(key.equals("confirm")) CsvDiscoveryEligibility.parseCommand(raw);
        else MeaningMetadata.Query.parseRequest(parse(raw),key.equals("verify"));
      };
      validate.accept(doc.toString().getBytes(StandardCharsets.UTF_8));
      for(String bad:List.of(doc.deepCopy().put("text","private").toString(),doc.deepCopy().put("ordinal",-1).toString(),
          "{\"ordinal\":1,"+doc.toString().substring(1),doc+"{}"))
        assertThrows(IllegalArgumentException.class,()->validate.accept(bad.getBytes(StandardCharsets.UTF_8)));
      for(var p:doc.properties())
        assertThrows(IllegalArgumentException.class,()->validate.accept(doc.deepCopy().putNull(p.getKey()).toString()
            .getBytes(StandardCharsets.UTF_8)),p.getKey());
    }
  }
}
