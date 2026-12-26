package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RowCsvVersionTest {
  static ObjectNode example(String name) throws Exception {
    return parse(Files.readAllBytes(Path.of("contracts","ouf.csv-version.v1",name+".json")));
  }

  static CsvIdentityPlan.Base base(JsonNode x) {
    return new CsvIdentityPlan.Base(x.at("/review/model"),x.get("start"),x.get("outcome"),
        x.get("generationRef").asText(),x.at("/candidate/evidence/thsApproval/decisionId").asText());
  }

  static ObjectNode initial(JsonNode model) {
    var numbers=new ArrayDeque<>(List.of(2,5,3));
    return CsvIdentityPlan.first(model,()->UUID.fromString("10000000-0000-4000-8000-%012d".formatted(numbers.remove())));
  }

  static CsvComparison prepare(JsonNode x,JsonNode model,JsonNode plan,CsvIdentityPlan.Base base,byte[] file) {
    return CsvComparison.freeze(x.get("create"),model,file,RowCsvChoices.NONE,plan,base,
        UUID.fromString(x.at("/start/practiceRef").asText()),x.at("/start/typeCode").asText(),
        x.at("/start/partitionKey").asText(),false);
  }

  private static void same(JsonNode expected,JsonNode actual) {
    assertTrue(Arrays.equals(canonical(expected).getBytes(UTF_8),canonical(actual).getBytes(UTF_8)));
  }

  @Test void contractBytesFromFilesAndPreviousDecisions() throws Exception {
    CsvIdentityPlan.Base prior=null;
    for(String name:List.of("01-new","02-corrected","03-kept","04-linked","05-renamed")) {
      var x=example(name);
      var model=x.at("/review/model");
      var changes=x.at("/start/identityPlan/correspondences");
      var plan=prior==null?initial(model):CsvIdentityPlan.inherit(prior,model,changes,(b,c)->changes.get(0).equals(c));
      var comparison=prepare(x,model,plan,prior,x.at("/input/csv").asText().getBytes(UTF_8));
      same(x.get("start"),comparison.start);
      String ref=x.at("/opened/comparisonRef").asText();
      var emitted=new AtomicInteger();
      var manifest=comparison.groups((n,g)->same(x.get("groups").get(emitted.getAndIncrement()),CsvComparison.withRef(g,ref)));
      assertEquals(x.get("groups").size(),emitted.get());
      same(x.get("finish"),manifest.finish(ref));
      var protocol=new CsvComparisonProtocol(comparison.start,manifest,JSON.createObjectNode().put("op","start"));
      var now=java.time.Instant.parse(x.at("/opened/openedAt").asText());
      same(x.get("start"),protocol.request(null));
      same(x.at("/opened/received"),protocol.accept(x.get("opened"),now));
      protocol.log.put("op","group").put("number",1);
      protocol.reconcile();
      same(x.get("resume"),protocol.request(null));
      same(x.at("/progress/received"),protocol.accept(x.get("progress"),now));
      protocol.log.put("op","finish");
      same(x.get("finish"),protocol.request(null));
      protocol.reconcile();
      same(x.get("lookup"),protocol.request(null));
      assertNull(protocol.accept(x.get("result"),now));
      same(x.get("result"),protocol.log.get("result"));
      CsvComparison.verifyResult(comparison.start,manifest,x.get("result"));
      int offset=0;
      for(var page:x.get("pages")) {
        var query=CsvComparison.differences(x.get("result"),offset,2);
        if(offset==0) same(x.get("differences"),query);
        CsvComparison.verifyPage(query,page,x.get("result"));
        offset=page.path("nextOffset").asInt(-1);
      }
      assertEquals(-1,offset);
      prior=base(x);
    }
  }

  @Test void identicalReplacementReturnsTheCurrentPublication() throws Exception {
    var x=example("01-new");
    var previous=base(x);
    var create=(ObjectNode)x.get("create").deepCopy();
    create.put("assetId",UUID.randomUUID().toString()).put("commandKey",UUID.randomUUID().toString());
    create.putObject("destination").put("mode","REPLACE")
        .put("sourceId",previous.start().get("sourceId").asText())
        .put("basePracticeRef",previous.start().get("practiceRef").asText())
        .put("basePublicationRef",x.at("/receipt/publicationRef").asText());
    var next=CsvComparison.freeze(create,previous.model(),x.at("/input/csv").asText().getBytes(UTF_8),
        RowCsvChoices.NONE,previous.start().get("identityPlan"),previous,UUID.randomUUID(),
        previous.start().get("typeCode").asText(),previous.start().get("partitionKey").asText(),false);
    var review=x.get("review");
    var current=next.unchanged(previous,x.get("create"),review,create,review).orElseThrow();
    assertEquals("CURRENT",current.path("state").asText());
    assertEquals(x.at("/receipt/publicationRef"),current.get("publicationRef"));
    ObjectNode edited=review.deepCopy();
    edited.withObject("/open").putArray("columns");
    assertTrue(next.unchanged(previous,x.get("create"),review,create,edited).isEmpty());
  }

  @Test void pageCannotExposeIdentityAndResultsCannotDrift() throws Exception {
    var x=example("01-new");
    var comparison=prepare(x,x.at("/review/model"),initial(x.at("/review/model")),null,x.at("/input/csv").asText().getBytes(UTF_8));
    var manifest=comparison.groups((n,g)->{});
    var result=x.get("result");
    ((ObjectNode)x.at("/pages/0/items/0")).put("keyHash",hash(result));
    assertThrows(IllegalArgumentException.class,()->CsvComparison.verifyPage(x.get("differences"),x.at("/pages/0"),result));
    ((ObjectNode)result).put("effectsHash",hash(x.get("start")));
    assertThrows(IllegalArgumentException.class,()->CsvComparison.verifyResult(comparison.start,manifest,result));
    var job=new CsvComparisonProtocol(comparison.start,manifest,JSON.createObjectNode().put("op","start"));
    job.accept(x.get("opened"),java.time.Instant.parse(x.at("/opened/expiresAt").asText()));
    assertEquals("EXPIRED",job.log.path("state").asText());
  }

  @Test void reorderAndRecheckOnlyUnusableMeanings() throws Exception {
    var x=example("01-new");
    var prior=base(x);
    var model=(ObjectNode)prior.model().deepCopy();
    var leaves=(ArrayNode)model.at("/plan/leaves");
    ((ArrayNode)model.at("/source/projection/header")).removeAll().add("title").add("note").add("code");
    leaves.add(leaves.remove(0));
    var inherited=CsvIdentityPlan.inherit(prior,model,JSON.createArrayNode(),(b,c)->false);
    same(prior.start().get("identityPlan"),inherited);
    var draft=CsvIdentityPlan.draft(prior,model.get("source"),x.at("/inheritance/effective"),
        leaf->!leaf.path("field").asText().equals("note"));
    assertEquals(Set.of("note"),draft.recheck());
    assertEquals("title",draft.leaves().get(0).get("field").asText());
    assertTrue(draft.open().get("links").isEmpty());
    assertFalse(draft.leaves().get(0).has("evidenceRefs"));
  }

  @Test void changingReaderOrComponentIsNeverARename() throws Exception {
    var x=example("01-new");
    var prior=base(x);
    var changes=JSON.createArrayNode();
    changes.addObject().put("kind","COMPONENT");
    assertEquals("CSV_KEY_CHANGE",assertThrows(DomainFailure.class,()->
        CsvIdentityPlan.inherit(prior,prior.model(),changes,(b,c)->true)).code());
    ObjectNode next=prior.model().deepCopy();
    ((ObjectNode)next.at("/plan/leaves/0")).put("reader","TEXT_NFC_TRIM_V1");
    assertEquals("CSV_KEY_CHANGE",assertThrows(DomainFailure.class,()->
        CsvIdentityPlan.inherit(prior,next,JSON.createArrayNode(),(b,c)->true)).code());
  }

  @Test void noSilentReplacementOrChangeOfRole() throws Exception {
    var b=base(example("04-linked"));
    var x=example("05-renamed");
    var model=x.at("/review/model");
    var changes=x.at("/start/identityPlan/correspondences");
    var denied=assertThrows(DomainFailure.class,()->CsvIdentityPlan.inherit(b,model,changes,(base,c)->false));
    assertEquals("CSV_RENAME",denied.code());
    assertEquals("Conferma quale colonna ha cambiato nome",denied.getMessage());
    assertEquals("CSV_RENAME",assertThrows(DomainFailure.class,()->CsvIdentityPlan.inherit(b,model,
        JSON.createArrayNode(),(base,c)->true)).code());
    ((ObjectNode)model.at("/plan/nodes/0/path/0")).put("direction","INVERSE");
    var refused=assertThrows(DomainFailure.class,()->CsvIdentityPlan.inherit(b,model,changes,(base,c)->true));
    assertEquals("CSV_KEY_CHANGE",refused.code());
    assertEquals("Ripristina la chiave e i ruoli precedenti. Se hai un altro elenco, crealo come elenco distinto",refused.getMessage());
  }

  @Test void sameFileAndSameIntentIgnoreTransportIdsOnly() throws Exception {
    var x=example("01-new");
    var create=(ObjectNode)x.get("create");
    var start=x.get("start");
    var review=x.get("review");
    String intent=CsvComparison.intent(create,start,review);
    create.put("assetId",UUID.randomUUID().toString()).put("commandKey",UUID.randomUUID().toString());
    assertEquals(intent,CsvComparison.intent(create,start,review));
    ((ObjectNode)review.path("open")).putArray("columns");
    assertNotEquals(intent,CsvComparison.intent(create,start,review));
  }

  // Same populations as Semantic RowModelV2Test. The condition always sees the original cell.
  static ObjectNode split(boolean composite,String reader) throws Exception {
    var model=(ObjectNode)example("01-new").at("/review/model");
    var groups=(ArrayNode)model.at("/plan/groups");
    var a=(ObjectNode)groups.get(0);
    if(composite) a.putArray("key").add("title").add("code");
    var b=a.deepCopy().put("id","other").put("classIri","urn:test:other");
    b.putArray("when").addObject().put("field","title").putArray("in").add("B");
    groups.add(b);
    var leaf=(ObjectNode)model.at("/plan/leaves/0");
    leaf.put("reader",reader);
    ((ObjectNode)leaf.get("target")).put("role","IDENTITY").put("propertyIri","urn:test:code");
    if(composite) ((ObjectNode)model.at("/plan/leaves/1/target")).put("role","IDENTITY");
    return model;
  }

  static CsvVersionRows rows(ObjectNode model,String body,RowCsvChoices choices) {
    var file=("code;title;note\n"+body).getBytes(UTF_8);
    var src=model.get("source");
    model.set("source",RowCsv.source(src.get("sourceId").asText(),src.get("unitProfileRef"),"projection-1",";",file));
    return new CsvVersionRows(model,RowCsv.freeze(model,file,choices),CsvIdentityPlan.first(model,UUID::randomUUID));
  }

  @Test void discriminatorAndCanonicalValues() throws Exception {
    String data="1;A;a\n2;A;b\n1;B;c\n2;B;d\n";
    var none=RowCsvChoices.NONE;
    var all=rows(split(false,"IDENTITY"),data,none);
    assertEquals(4,all.counts.path("heldRows").asInt());
    var distinct=rows(split(true,"IDENTITY"),data,none);
    assertEquals(4,distinct.counts.path("represented").asInt());
    assertTrue(distinct.minimal);
    assertFalse(rows(split(true,"IDENTITY"),"1;A;a\n2;A;b\n3;B;c\n4;B;d\n",none).minimal);
    assertTrue(rows(split(true,"IDENTITY"),"1;A;a\n2;A;b\n3;B;c\n ;B;d\n",none).minimal);
    String two="7;A;a\n07;B;b\n;B;c\n";
    var numeric=rows(split(false,"INTEGER_V1"),two,none);
    assertEquals("!KEY_REPEATED",numeric.item(0).get("group").asText());
    assertEquals(numeric.item(0).get("identity"),numeric.item(1).get("identity"));
    assertTrue(numeric.item(2).get("identity").isNull());
    assertEquals(2,rows(split(false,"IDENTITY"),two,none).counts.get("represented").asInt());
    var choices=new RowCsvChoices(new TreeSet<>(),Set.of(List.of("code")));
    assertEquals("!IDENTICAL_COPY",rows(split(false,"IDENTITY"),"1;A;a\n1;A;a\n",choices).item(1).get("group").asText());
    assertEquals(4,rows(split(false,"IDENTITY"),data,choices).counts.get("heldRows").asInt());
  }

  @Test void noGuessForAmbiguousLiveOccurrence() throws Exception {
    var x=example("01-new");
    var model=x.at("/review/model");
    var frozen=RowCsv.freeze(model,x.at("/input/csv").asText().getBytes(UTF_8),RowCsvChoices.NONE);
    var plan=CsvIdentityPlan.first(model,UUID::randomUUID,(node,step)->false);
    var rows=new CsvVersionRows(model,frozen,plan);
    assertEquals("!NODE_IDENTITY_AMBIGUOUS",rows.item(0).get("group").asText());
    assertTrue(rows.item(0).hasNonNull("identity"));
    assertTrue(rows.item(0).get("nodes").isEmpty());
    assertEquals("!KEY_MISSING",rows.item(3).get("group").asText());
  }

  @Test void conflictAcrossDifferentFieldNamesAndReaderTags() throws Exception {
    var model=split(false,"IDENTITY");
    ((ObjectNode)model.at("/plan/groups/1")).putArray("key").add("note");
    var leaf=(ObjectNode)model.at("/plan/leaves/2");
    ((ObjectNode)leaf.get("target")).put("node","record").put("role","IDENTITY");
    String body="7;A;a\n8;B;7\n";
    assertEquals(2,rows(model,body,RowCsvChoices.NONE).counts.path("heldRows").asInt());
    leaf.put("reader","TEXT_NFC_TRIM_V1");
    assertEquals(0,rows(model,body,RowCsvChoices.NONE).counts.path("heldRows").asInt());
  }

  @Test void anInheritedKeyNeedsNoNewProof() throws Exception {
    var none=JSON.createArrayNode();
    var before=split(true,"IDENTITY");
    var first=split(true,"IDENTITY");
    var one=comparison(first,"1;A;a\n1;B;b\n2;A;c\n",null,none);
    var outcome=JSON.createObjectNode().put("status","COMPLETE");
    var lot=outcome.putObject("lot").put("partitionKey","part-0").put("sequenceNo",1);
    lot.set("revision",one.start.get("revision"));
    var scope=lot.putObject("scope").put("typeCode","CSV_TEST").put("bundleRef","publication-1");
    for(String k:List.of("tenant","sourceId")) scope.set(k,one.start.get(k));
    outcome.put("outcomeHash",hash(outcome));
    var base=new CsvIdentityPlan.Base(first,one.start,outcome,UUID.randomUUID().toString(),UUID.randomUUID().toString());
    // In this file the code alone would be enough. The list keeps the key that it was published with.
    var two=comparison(before,"1;A;a\n2;B;b\n",base,none);
    assertEquals(one.start.get("identityPlan"),two.start.get("identityPlan"));
    assertEquals(2,two.rows.counts.get("represented").asInt());
    assertThrows(IllegalArgumentException.class,()->comparison(split(true,"IDENTITY"),"1;A;a\n2;B;b\n",null,none));
  }

  private static CsvComparison comparison(ObjectNode model,String body,CsvIdentityPlan.Base base,JsonNode changes) throws Exception {
    var file=("code;title;note\n"+body).getBytes(UTF_8);
    var src=model.get("source");
    model.set("source",RowCsv.source(src.get("sourceId").asText(),src.get("unitProfileRef"),"projection-1",";",file));
    ((ObjectNode)model.get("result")).put("status","PASS").set("binding",RowModel.binding(model));
    var create=(ObjectNode)example("01-new").get("create");
    create.set("unitProfileRef",src.get("unitProfileRef"));
    if(base!=null) create.putObject("destination").put("mode","REPLACE").put("sourceId",src.get("sourceId").asText())
        .put("basePracticeRef",base.start().get("practiceRef").asText())
        .put("basePublicationRef",base.outcome().at("/lot/scope/bundleRef").asText());
    var plan=base==null?CsvIdentityPlan.first(model,UUID::randomUUID):CsvIdentityPlan.inherit(base,model,changes,(b,c)->true);
    return CsvComparison.freeze(create,model,file,RowCsvChoices.NONE,plan,base,UUID.randomUUID(),"CSV_TEST","part-0",false);
  }

  @Test void invalidConversionsCannotBecomeTextIdentities() throws Exception {
    var bad=rows(split(false,"INTEGER_V1"),"x;A;a\nx;B;b\n",RowCsvChoices.NONE);
    assertEquals("!KEY_MISSING",bad.item(0).path("group").asText());
    assertTrue(bad.item(1).get("identity").isNull());
  }

  @Test void fiveHundredCrossGroupPairs() throws Exception {
    var data=new StringBuilder();
    for(int i=0;i<100_000;i++) data.append(i<99_500?i:99_999-i).append(i<50_000?";A;a\n":";B;b\n");
    long begin=System.nanoTime();
    var large=rows(split(false,"IDENTITY"),data.toString(),RowCsvChoices.NONE);
    assertEquals(1000,large.counts.get("heldRows").asInt());
    var manifest=CsvComparison.groups(large,(n,g)->assertTrue(size(g)<=1048576));
    assertEquals(100,manifest.count());
    long heap=java.lang.management.ManagementFactory.getMemoryPoolMXBeans().stream()
        .filter(p->p.getType()==java.lang.management.MemoryType.HEAP).mapToLong(p->p.getPeakUsage().getUsed()).sum();
    System.out.printf("CSV 100000 rows, %d ms, sum of heap pool peaks %d bytes%n",(System.nanoTime()-begin)/1000000,heap);
  }
}
