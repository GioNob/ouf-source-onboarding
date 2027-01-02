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

  private static String generated() {
    return UUID.randomUUID().toString().replace("-","").substring(0,12).replaceAll("[0-9]","z");
  }

  private void heading(String name) {
    model.withArray("/source/projection/header").set(1,JSON.getNodeFactory().textNode(name));
    leaf.put("field",name);
  }

  static String turtle(String word) {
    return """
        @prefix o: <http://www.w3.org/2002/07/owl#> .
        @prefix r: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix x: <urn:%s:> .
        x:a a o:DatatypeProperty ; r:label "%s"@en, "%sb"@it ; r:comment "%s"@it .
        x:b r:label "%sc"@it ; a o:Class .
        x:c a o:ObjectProperty ; r:label "%sd"@it, "%se"@it .
        x:d r:label "%s"@it .
        x:e a o:Class ; r:label "%s"@fr .
        # x:f a o:Class ; r:label "%s"@it .
        """.formatted(UUID.randomUUID(),word,word,word+"m",word,word,word,word+"n",word+"o",word+"p");
  }

  @Test void onlyPublishedLabelsCanBeConfirmedAndRankIsBounded() {
    String word=generated(), name=word+"z";
    heading(name);
    String catalog=turtle(word);
    var lex=CsvDiscoveryLexicon.published("2026-12-01",hash(JSON.valueToTree(catalog)),catalog,null);
    assertEquals(5,lex.entries().size());
    var columns=JSON.createArrayNode();
    columns.addObject().put("title",name).put("ordinal",1).put("use","VALUE");
    var choices=lex.choices(columns,warnings);
    var ids=choices.at("/columns/0/lexiconEntryIds");
    assertEquals(3,ids.size());
    assertFalse(choices.toString().contains(name));
    assertEquals(choices,CsvDiscoveryLexicon.published(lex.version(),hash(JSON.valueToTree(catalog)),catalog,null)
        .choices(columns,warnings));
    var changed=CsvDiscoveryLexicon.published(lex.version(),hash(model),catalog,null);
    assertNotEquals(lex.digest(),changed.digest());
    assertTrue(Collections.disjoint(lex.entries().keySet(),changed.entries().keySet()));
    var bytes=file("x,4\ny,"+generated()+"\n",2);
    assertEquals("NEEDS_MEANING",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,null,word,
        ()->bytes).state().name());
    var id=UUID.fromString(ids.get(0).asText());
    var confirmed=CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,id,null,()->bytes);
    assertEquals("HUMAN_CONFIRMED_LEXICON_TERM",confirmed.field());
    assertEquals(List.of(word),confirmed.entry().meaning());
    var hidden=lex.entries().keySet().stream().filter(k->!choices.path("entries").has(k.toString())).findFirst().orElseThrow();
    assertThrows(SecurityException.class,()->CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,hidden,null,()->bytes));
    var collision=file(word+",4\n",1);
    assertEquals("UNSAFE_MEANING_TERMS",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,id,null,
        ()->collision).reason());
    heading(word+"c");
    assertEquals(List.of(word+"c"),lex.entries().get(lex.candidates(word+"c").getFirst()).meaning());
  }

  @Test void noSimilarityOrMixedRiskDoesNotWaitAndRulesWin() {
    String word=generated();
    var lex=CsvDiscoveryLexicon.published("2026-12-01",hash(model),turtle(word),null);
    heading(word);
    var mixed=file("x,42\ny,"+generated()+"@"+generated()+".invalid\n",2);
    assertEquals("PERSONAL_DATA_RISK",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,null,null,
        ()->mixed).reason());
    var restricted=JSON.createObjectNode();
    restricted.putArray("entries");
    restricted.putArray("rules").addObject().put("heading",word).put("kind","RESTRICTED").putArray("entries");
    var overlay=CsvDiscoveryLexicon.published(lex.version(),hash(model),turtle(word),
        CsvDiscoveryLexicon.parse(lex.version(),restricted));
    assertEquals("COLUMN_RESTRICTED",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,overlay,null,null,
        ()->fail()).reason());
    heading("q".repeat(12));
    var bytes=file("x,42\n",1);
    var result=CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,null,null,()->bytes);
    assertEquals("LOCAL_ONLY",result.response().path("state").asText());
    assertEquals("DISCOVERY_NOT_AUTHORIZED",result.reason());
    var columns=JSON.createArrayNode();
    columns.addObject().put("title",leaf.get("field").asText()).put("ordinal",1).put("use","VALUE");
    var local=JSON.createObjectNode();
    assertTrue(lex.choices(columns,warnings,local).path("columns").isEmpty());
    assertTrue(local.path("1").asText().contains("catalogo"));
    assertFalse(local.toString().contains(leaf.get("field").asText()));
  }

  @Test void sharedRowCatalogNeedsTheVerifiedRegistryLabels() throws Exception {
    var catalog=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/ouf.row-model.v2/catalogo.json")));
    var graph=catalog.required("turtle").asText();
    assertTrue(CsvPublishedLabels.read(graph).isEmpty());
    var lex=CsvDiscoveryLexicon.published("2026-12-01",hash(catalog),graph,null);
    var bytes=file("x,42\n",1);
    assertEquals("WAIT_CLASSIFICATION",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,
        null,null,()->bytes).response().path("state").asText());
  }

  @Test void registryFallbackAndSpoofedPredicates() {
    var word=generated();
    var graph=turtle(word).replace("http://www.w3.org/2000/01/rdf-schema#","urn:"+UUID.randomUUID()+":");
    assertTrue(CsvPublishedLabels.read(graph).isEmpty());
    heading(word);
    var bytes=file("x,42\n",1);
    var before=CsvDiscoveryLexicon.published("2026-12-01",hash(model),graph,null);
    assertEquals("WAIT_CLASSIFICATION",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,before,
        null,null,()->bytes).response().path("state").asText());
    var lex=CsvDiscoveryLexicon.published("2026-12-01",hash(model),graph,null,Set.of(word));
    assertEquals("WAIT_HUMAN",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,lex,
        null,null,()->bytes).response().path("state").asText());
    var empty=CsvDiscoveryLexicon.published("2026-12-01",hash(model),graph,null,Set.of());
    assertEquals("LOCAL_ONLY",CsvDiscoveryEligibility.classify(model,1,"VALUE",warnings,null,empty,
        null,null,()->bytes).response().path("state").asText());
    assertEquals(List.of(word),lex.entries().get(lex.candidates(word).getFirst()).meaning());
    assertTrue(CsvPublishedLabels.read("# "+word+"\n").isEmpty());
  }

  @Test void authorityIsClosedAndDisabledByDefault() {
    var request=fixture.withObject("/verify").retain("operationId","classificationGeneration","evidenceHash")
        .put("tenantId",generated()).put("contract","MeaningAuthorityV1");
    var query=MeaningMetadata.Authority.parseRequest(request);
    assertEquals(request.deepCopy().put("state","CURRENT").without("tenantId"),query.response("CURRENT"));
    for(var bad:List.of(request.deepCopy().put("ordinal",1),request.deepCopy().put("tenantId"," "),
        request.deepCopy().put("classificationGeneration",0),request.deepCopy().put("evidenceHash","x"),
        request.deepCopy().put("contract","MeaningEvidenceV2"),request.deepCopy().put("operationId","0-0-0-0-0")))
      assertThrows(IllegalArgumentException.class,()->MeaningMetadata.Authority.parseRequest(bad));
    var disabled=new MeaningMetadata(null,null);
    assertThrows(SecurityException.class,()->disabled.current(null,request));
    var card=fixture.deepCopy().putObject("card").put("termVerification","COMPLETE");
    card.putObject("meaningReview");
    var before=canonical(card);
    disabled.discoveryChoices(null,UUID.randomUUID(),card);
    assertEquals(before,canonical(card));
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
