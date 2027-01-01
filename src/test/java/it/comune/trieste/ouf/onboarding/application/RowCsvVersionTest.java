package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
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

  @Test void promotionCanLookUpAnExpiredComparison() throws Exception {
    var x=example("01-new");
    var key=CsvComparisons.Key.of(x.get("start"));
    var now=java.time.Instant.parse(x.at("/opened/expiresAt").asText()).plusSeconds(1);
    var log=JSON.createObjectNode().put("state","READY").put("op","lookup").put("expiresAt",x.at("/opened/expiresAt").asText());
    log.set("result",x.get("result"));
    var job=new CsvComparisonProtocol((ObjectNode)x.get("start"),null,log);
    var entry=new CsvComparisonStore.Entry(key,job,1,null,null,null);
    var tx=new org.springframework.transaction.support.TransactionTemplate(mock(org.springframework.transaction.PlatformTransactionManager.class));
    var comparisons=new CsvComparisons(null,tx,(a,b,c)->null,(a,b)->{},()->now);
    var store=spy(new CsvComparisonStore(null,tx));
    doReturn(true).when(store).exists(key);
    doReturn(entry).when(store).read(eq(key),anyBoolean());
    doNothing().when(store).write(entry,now,null,null);
    org.springframework.test.util.ReflectionTestUtils.setField(comparisons,"store",store);
    new CsvVersions(comparisons,null).promoted(key.practice(),key.revision());
    verify(store).write(entry,now,null,null);
    assertTrue(job.expired(now));
  }

  @Test void contractBytesFromFilesAndPreviousDecisions() throws Exception {
    CsvIdentityPlan.Base prior=null;
    for(String name:List.of("01-new","02-corrected","03-kept","04-linked","05-renamed")) {
      var x=example(name);
      var model=x.at("/review/model");
      var changes=x.at("/start/identityPlan/correspondences");
      var plan=prior==null?initial(model):inherit(prior,model,changes,(b,c)->changes.get(0).equals(c));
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
    var inherited=inherit(prior,model,JSON.createArrayNode(),(b,c)->false);
    same(prior.start().get("identityPlan"),inherited);
    var draft=CsvIdentityPlan.draft(prior,model.get("source"),x.at("/inheritance/effective"),
        leaf->!leaf.path("field").asText().equals("note"));
    assertEquals(Set.of("note"),draft.recheck());
    assertEquals("title",draft.leaves().get(0).get("field").asText());
    assertTrue(draft.open().get("links").isEmpty());
    assertFalse(draft.leaves().get(0).has("evidenceRefs"));
  }

  static ObjectNode inherit(CsvIdentityPlan.Base base,JsonNode model,JsonNode changes,
                            java.util.function.BiPredicate<CsvIdentityPlan.Base,JsonNode> proof) {
    return CsvIdentityPlan.inherit(base,model,changes,proof,new CsvIdentityPlan.Source(null,UUID::randomUUID,(n,i)->true));
  }

  @Test void changingComponentIsNeverARename() throws Exception {
    var x=example("01-new");
    var prior=base(x);
    var changes=JSON.createArrayNode();
    changes.addObject().put("kind","COMPONENT");
    assertEquals("CSV_KEY_CHANGE",assertThrows(DomainFailure.class,()->
        inherit(prior,prior.model(),changes,(b,c)->true)).code());
  }

  @Test void noSilentReplacementOrChangeOfRole() throws Exception {
    var b=base(example("04-linked"));
    var x=example("05-renamed");
    var model=x.at("/review/model");
    var changes=x.at("/start/identityPlan/correspondences");
    var denied=assertThrows(DomainFailure.class,()->inherit(b,model,changes,(base,c)->false));
    assertEquals("CSV_RENAME",denied.code());
    assertEquals("Conferma quale colonna ha cambiato nome",denied.getMessage());
    assertEquals("CSV_RENAME",assertThrows(DomainFailure.class,()->inherit(b,model,
        JSON.createArrayNode(),(base,c)->true)).code());
    // Another way to reach the same column is another link: the previous one waits for its return.
    ObjectNode turned=model.deepCopy();
    ((ObjectNode)turned.at("/plan/nodes/0/path/0")).put("direction","INVERSE");
    var plan=inherit(b,turned,changes,(base,c)->true);
    assertNotEquals(b.start().at("/identityPlan/nodes/0/roleRef"),plan.at("/nodes/0/roleRef"));
    assertEquals(b.start().at("/identityPlan/nodes"),plan.at("/retired/nodes"));
    ((ObjectNode)model.at("/plan/nodes/0/path/0")).put("identityScope","urn:test").putArray("key").add("note");
    var refused=assertThrows(DomainFailure.class,()->inherit(b,model,changes,(base,c)->true));
    assertEquals("CSV_KEY_CHANGE",refused.code());
    assertTrue(refused.getMessage().startsWith("La chiave era assente, ora è «note». Ripristina la chiave di prima."));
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

  @Test void transportKey() throws Exception {
    var data=rows(split(false,"IDENTITY"),"é".repeat(550000)+";A;a\n2;A;b\n",RowCsvChoices.NONE);
    CsvComparison.groups(data,(n,g)->{});
    assertEquals(1,data.counts.get("represented").intValue());
    assertTrue(data.item(0).get("identity").isNull());
  }

  @Test void aDestinationIsNeverDropped() {
    var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.class,org.mockito.Mockito.RETURNS_DEEP_STUBS);
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("author","tenant",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        java.util.Set.of(ManagedOnboardingReviewService.PREPARE,ManagedOnboardingReviewService.READ));
    var entries=new java.util.ArrayList<ObjectNode>();
    for(int count:new int[]{10001,42}) {
      var entry=JSON.createObjectNode().put("visibleRows",count);
      entry.putObject("destination").put("sourceId","s"+count);
      entries.add(entry);
    }
    var rows=new ArrayList<CsvVersionDestinations.Entry>();
    for(var entry:entries) rows.add(new CsvVersionDestinations.Entry(entry.at("/destination/sourceId").asText(),entry));
    var legacy=JSON.createObjectNode().put("name","Scuole").put("reasonCode","CSV_BEFORE_VERSIONS");
    rows.add(new CsvVersionDestinations.Entry("legacy",legacy));
    rows.add(new CsvVersionDestinations.Entry("denied",legacy.deepCopy().put("name","Parchi")));
    org.mockito.Mockito.when(db.sql(org.mockito.ArgumentMatchers.anyString()).param("after","").param("limit",Integer.MAX_VALUE).param("t",actor.tenantId())
        .param("i",actor.issuer()).param("u",actor.subjectId())
        .query(org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<CsvVersionDestinations.Entry>>any()).list()).thenReturn(rows);
    var service=org.mockito.Mockito.spy(new CsvVersionDestinations(db,null));
    org.mockito.Mockito.doReturn(true).when(service).allowed(org.mockito.ArgumentMatchers.eq(actor),org.mockito.ArgumentMatchers.anyString());
    org.mockito.Mockito.doReturn(false).when(service).allowed(actor,"denied");
    assertEquals(JSON.createArrayNode().addAll(entries).add(legacy),service.list(actor));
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

  @Test void conflictAcrossDifferentFieldNamesAndReaders() throws Exception {
    var model=split(false,"IDENTITY");
    ((ObjectNode)model.at("/plan/groups/1")).putArray("key").add("note");
    var leaf=(ObjectNode)model.at("/plan/leaves/2");
    ((ObjectNode)leaf.get("target")).put("node","record").put("role","IDENTITY");
    String body="7;A;a\n8;B;7\n";
    for(String reader:List.of("IDENTITY","TEXT_NFC_TRIM_V1")) {
      leaf.put("reader",reader);
      assertEquals(2,rows(model,body,RowCsvChoices.NONE).counts.path("heldRows").asInt());
    }
    // The text 7 and the number 7 are two things.
    leaf.put("reader","INTEGER_V1");
    assertEquals(0,rows(model,body,RowCsvChoices.NONE).counts.path("heldRows").asInt());
  }

  static JsonNode identity(String reader,String cell) throws Exception {
    return rows(split(false,reader),cell+";A;a\n",RowCsvChoices.NONE).item(0).at("/identity/parts/0");
  }

  @Test void theTypeOfAValueIdentifiesNotItsFormat() throws Exception {
    for(var same:List.of(
        List.of("DATE","2026-02-01","DATE_ISO_V1","2026-02-01","DATE_DMY_V1","01/02/2026","DATE_DMY_DASH_V1","01-02-2026"),
        List.of("INSTANT","2026-02-01T09:00:00Z","DATETIME_LOCAL_ROME_V1","2026-02-01 10:00",
            "DATETIME_ISO_OFFSET_V1","2026-02-01T10:00:00+01:00"),
        List.of("NUMBER","1234.5","DECIMAL_DOT_V1","01234.50","DECIMAL_COMMA_V1","1234,5",
            "DECIMAL_GROUP_DOT_COMMA_V1","1.234,5","DECIMAL_GROUP_COMMA_DOT_V1","1,234.5"),
        List.of("NUMBER","7","INTEGER_V1","007","INTEGER_GROUP_DOT_V1","7","DECIMAL_COMMA_V1","7,0"),
        List.of("TEXT","007","IDENTITY","007","TEXT_NFC_TRIM_V1"," 007\u0085"),
        List.of("TEXT","\u00e8","IDENTITY","e\u0300","TEXT_NFC_TRIM_V1","\u00e8")))
      for(int i=2;i<same.size();i+=2)
        assertEquals(JSON.createObjectNode().put("type",same.get(0)).put("value",same.get(1)),
            identity(same.get(i),same.get(i+1)),same.get(i));
    var all=RowModel.strings(RowJson.parseFile(Files.readString(Path.of("contracts","ouf.row-model.v2",
        "ouf.row-model.v2.schema.json"))).at("/$defs/reader/enum"));
    assertEquals(18,all.size());
    for(String reader:all) assertEquals(Set.of("GEOJSON_V1","WKT_V1").contains(reader),RowKeyPart.type(reader)==null,reader);
  }

  static ObjectNode outcome(CsvComparison one) {
    var outcome=JSON.createObjectNode().put("status","COMPLETE");
    var lot=outcome.putObject("lot").put("partitionKey","part-0").put("sequenceNo",1);
    lot.set("revision",one.start.get("revision"));
    var scope=lot.putObject("scope").put("typeCode","CSV_TEST").put("bundleRef","publication-1");
    for(String k:List.of("tenant","sourceId")) scope.set(k,one.start.get(k));
    return outcome.put("outcomeHash",hash(outcome));
  }
  static CsvIdentityPlan.Base base(ObjectNode model,CsvComparison one) {
    return new CsvIdentityPlan.Base(model,one.start,outcome(one),UUID.randomUUID().toString(),UUID.randomUUID().toString());
  }

  @Test void anotherFormatIsTheSameKeyAnotherTypeIsNot() throws Exception {
    var none=JSON.createArrayNode();
    var before=split(false,"DATE_DMY_V1");
    var one=comparison(before,"01/02/2026;A;a\n02/02/2026;B;b\n",null,none);
    var base=base(before,one);
    var two=comparison(split(false,"DATE_ISO_V1"),"2026-02-01;A;a\n2026-02-02;B;b\n",base,none);
    assertEquals(one.start.get("identityPlan"),two.start.get("identityPlan"));
    for(int i=0;i<2;i++) assertEquals(one.rows.item(i).get("identity"),two.rows.item(i).get("identity"));
    var refused=assertThrows(DomainFailure.class,()->
        comparison(split(false,"DATETIME_LOCAL_ROME_V1"),"2026-02-01 00:00;A;a\n",base,none));
    assertEquals("CSV_KEY_CHANGE",refused.code());
    assertEquals("La colonna «code» fa parte della chiave: prima era letta come data, ora come data con ora. "
        +"Riporta il tipo di prima. Se hai un altro elenco, crealo come elenco distinto",refused.getMessage());
    // Nor through a group with a new name.
    var renamed=split(false,"IDENTITY");
    for(var g:renamed.at("/plan/groups")) ((ObjectNode)g).put("id",g.get("id").asText()+"2");
    assertTrue(assertThrows(DomainFailure.class,()->comparison(renamed,"2026-02-01;A;a\n",base,none))
        .getMessage().contains("ora come testo"));
  }

  static ObjectNode only(String kept) throws Exception {
    var model=split(false,"IDENTITY");
    var groups=(ArrayNode)model.at("/plan/groups");
    for(int i=groups.size()-1;i>=0;i--) if(!groups.get(i).get("id").asText().equals(kept)) groups.remove(i);
    return model;
  }

  @Test void groupsAndLinksComeAndGo() throws Exception {
    var none=JSON.createArrayNode();
    var before=only("all");
    var one=comparison(before,"1;A;a\n2;B;b\n",null,none);
    var first=one.start.get("identityPlan");
    // A row that moves to the new group is the same object.
    var grown=split(false,"IDENTITY");
    var two=comparison(grown,"1;A;a\n2;B;b\n",base(before,one),none);
    assertEquals("other",two.rows.item(1).get("group").asText());
    assertEquals(one.rows.item(1).get("identity"),two.rows.item(1).get("identity"));
    var wide=two.start.get("identityPlan");
    assertEquals(first.at("/groups/0"),wide.at("/groups/0"));
    assertEquals(first.get("nodes"),wide.get("nodes"));
    assertNotEquals(first.at("/groups/0/key/0/componentRef"),wide.at("/groups/1/key/0/componentRef"));
    // The first group and the link leave the model, and come back with their references.
    var less=only("other");
    ((ArrayNode)less.at("/plan/nodes")).removeAll();
    ((ObjectNode)less.at("/plan/leaves/2/target")).put("node","record");
    var three=comparison(less,"1;A;a\n2;B;b\n",base(grown,two),none);
    var left=three.start.get("identityPlan");
    assertEquals(List.of(wide.at("/groups/0")),List.copyOf(((ArrayNode)left.at("/retired/groups")).findParents("group")));
    assertEquals(wide.get("nodes"),left.at("/retired/nodes"));
    assertTrue(three.rows.item(1).get("nodes").isEmpty());
    var four=comparison(split(false,"IDENTITY"),"1;A;a\n2;B;b\n",base(less,three),none);
    assertEquals(wide,four.start.get("identityPlan"));
  }

  @Test void aNewGroupCannotTakeItsKeyFromAnotherColumn() throws Exception {
    var none=JSON.createArrayNode();
    var before=only("all");
    var base=base(before,comparison(before,"1;A;a\n2;B;b\n",null,none));
    var model=split(false,"IDENTITY");
    ((ObjectNode)model.at("/plan/groups/1")).putArray("key").add("note");
    var leaf=(ObjectNode)model.at("/plan/leaves/2");
    ((ObjectNode)leaf.get("target")).put("node","record").put("role","IDENTITY");
    ((ArrayNode)model.at("/plan/nodes")).removeAll();
    var refused=assertThrows(DomainFailure.class,()->comparison(model.deepCopy(),"3;A;a\n4;B;1\n",base,none));
    assertEquals("CSV_KEY_CHANGE",refused.code());
    assertTrue(refused.getMessage().startsWith("Il gruppo «other» riconosce le righe con altre colonne"),refused.getMessage());
    // Another type cannot be mistaken for the first one.
    leaf.put("reader","INTEGER_V1");
    assertEquals(2,comparison(model,"3;A;a\n4;B;1\n",base,none).rows.counts.get("represented").asInt());
    // At least one key goes on.
    ((ArrayNode)model.at("/plan/groups")).remove(0);
    assertEquals("CSV_KEY_CHANGE",assertThrows(DomainFailure.class,()->
        comparison(model,"3;A;5\n4;B;1\n",base,none)).code());
  }

  /** The next version of the same list, as published. */
  static CsvIdentityPlan.Base next(CsvIdentityPlan.Base base,ObjectNode model,String body) throws Exception {
    return base(model,comparison(model,body,base,JSON.createArrayNode()));
  }

  static ObjectNode linked(String key,String reader) throws Exception {
    var model=only("all");
    ((ObjectNode)model.at("/plan/nodes/0/path/0")).put("identityScope","LOT").put("optionalKey",true).putArray("key").add(key);
    ((ObjectNode)model.at("/plan/leaves/2")).put("reader",reader);
    return model;
  }
  static ObjectNode unlinked() throws Exception {
    var model=only("all");
    ((ArrayNode)model.at("/plan/nodes")).removeAll();
    ((ObjectNode)model.at("/plan/leaves/2/target")).put("node","record");
    return model;
  }

  static String keyChange(CsvIdentityPlan.Base base,ObjectNode model,JsonNode changes) {
    var refused=assertThrows(DomainFailure.class,()->inherit(base,model,changes,(b,c)->true));
    assertEquals("CSV_KEY_CHANGE",refused.code());
    return refused.getMessage();
  }

  @Test void anAbsentVersionDoesNotHideAnotherKey() throws Exception {
    var none=JSON.createArrayNode();
    String body="1;A;7\n2;B;8\n";
    var both=split(false,"IDENTITY");
    ((ObjectNode)both.at("/plan/groups/1")).putArray("key").add("note");
    ((ObjectNode)both.at("/plan/leaves/2")).put("reader","INTEGER_V1").putObject("target").setAll(
        (ObjectNode)both.at("/plan/leaves/0/target"));
    ((ObjectNode)both.at("/plan/leaves/2/target")).put("propertyIri","urn:test:number");
    ((ArrayNode)both.at("/plan/nodes")).removeAll();
    var one=base(both,comparison(both,body,null,none));
    var two=next(one,unlinked(),body);
    var three=both.deepCopy();
    assertEquals(one.start().at("/identityPlan/groups"),inherit(two,three,none,(b,c)->true).get("groups"));
    ((ObjectNode)three.at("/plan/leaves/2")).put("reader","IDENTITY");
    for(String name:List.of("other","renamed")) {
      ((ObjectNode)three.at("/plan/groups/1")).put("id",name);
      assertTrue(keyChange(two,three,none).startsWith("La colonna «note» fa parte della chiave: prima era letta come numero, ora come testo."));
    }
    // The same for a linked object.
    var link=linked("note","IDENTITY");
    one=base(link,comparison(link,body,null,none));
    two=next(one,unlinked(),body);
    assertEquals(one.start().at("/identityPlan/nodes"),inherit(two,link,none,(b,c)->true).get("nodes"));
    assertTrue(keyChange(two,linked("note","INTEGER_V1"),none).startsWith("La colonna «note»"));
    assertTrue(keyChange(two,linked("title","IDENTITY"),none).startsWith("La chiave era «note», ora è «title»."));
    assertTrue(keyChange(two,only("all"),none).startsWith("La chiave era «note», ora è assente."));
  }

  /** Ingestion refuses a plan where one column has two types, whatever entries read it. */
  @Test void aColumnKeepsItsTypeInEveryKey() throws Exception {
    var none=JSON.createArrayNode();
    String body="1;A;7\n2;B;8\n";
    var number=linked("note","INTEGER_V1");
    var one=base(number,comparison(number,body,null,none));
    var two=next(one,unlinked(),body);
    var moved=linked("note","IDENTITY");
    ((ObjectNode)moved.at("/plan/nodes/0/path/0")).put("propertyIri","urn:test:another-link");
    String said="La colonna «note» fa parte della chiave: prima era letta come numero, ora come testo. Riporta il tipo di prima.";
    for(var known:List.of(one,two)) assertTrue(keyChange(known,moved,none).startsWith(said));
    // Also when the column passes from a linked object to a group.
    var both=split(false,"IDENTITY");
    ((ObjectNode)both.at("/plan/groups/1")).putArray("key").add("code").add("note");
    ((ObjectNode)both.at("/plan/leaves/2")).putObject("target").setAll((ObjectNode)both.at("/plan/leaves/0/target"));
    ((ObjectNode)both.at("/plan/leaves/2/target")).put("propertyIri","urn:test:number");
    ((ArrayNode)both.at("/plan/nodes")).removeAll();
    assertTrue(keyChange(two,both,none).startsWith(said));
    // With its own type the column may move.
    var same=linked("note","INTEGER_V1");
    ((ObjectNode)same.at("/plan/nodes/0/path/0")).put("propertyIri","urn:test:another-link");
    assertEquals(one.start().at("/identityPlan/nodes"),inherit(two,same,none,(b,c)->true).at("/retired/nodes"));
  }

  @Test void theNameOfARetiredKeyDoesNotPassToAnotherColumn() throws Exception {
    var none=JSON.createArrayNode();
    String body="1;A;7\n2;B;8\n";
    var link=linked("note","IDENTITY");
    var two=next(base(link,comparison(link,body,null,none)),unlinked(),body);
    var renamed=(ObjectNode)JSON.readTree(unlinked().toString().replace("\"title\"","\"label\"").replace("\"note\"","\"title\"")
        .replace("\"label\"","\"note\""));
    var changes=JSON.createArrayNode();
    changes.addObject().put("kind","RENAME").put("from","title").put("to","note").put("decisionRef",UUID.randomUUID().toString());
    changes.addObject().put("kind","RENAME").put("from","note").put("to","title").put("decisionRef",UUID.randomUUID().toString());
    // An exchange of names is clear: each key follows its own column.
    assertEquals("title",inherit(two,renamed,changes,(b,c)->true).at("/retired/nodes/0/key/0/field").asText());
    // The column of the retired key leaves the file. Its name cannot come back on another column.
    var one=base(link,comparison(link,body,null,none));
    var without=columns(unlinked(),"title","other");
    var later=base(without,CsvComparison.freeze(create(without,one),without,whole(without,"code;title;other\n"+body),
        RowCsvChoices.NONE,inherit(one,without,none,(b,c)->true),one,UUID.randomUUID(),"CSV_TEST","part-0",false));
    changes.remove(1);
    assertTrue(keyChange(later,columns(unlinked(),"note","other"),changes)
        .startsWith("Il nome «note» apparteneva a un’altra colonna della chiave"));
  }

  private static ObjectNode columns(ObjectNode model,String second,String third) {
    int i=0;
    for(String name:List.of("code",second,third)) {
      ((ObjectNode)model.at("/plan/leaves/"+i)).put("field",name);
      ((ArrayNode)model.at("/source/projection/header")).set(i++,name);
    }
    return model;
  }

  @Test void theNumberOfLinkedObjectsIsProvedForEachVersion() throws Exception {
    var none=JSON.createArrayNode();
    String body="1;A;7\n2;B;8\n";
    var model=only("all");
    var one=base(model,comparison(model,body,null,none));
    var two=next(one,unlinked(),body);
    for(var base:List.of(one,two)) {
      var plan=CsvIdentityPlan.inherit(base,model,none,(b,c)->true,new CsvIdentityPlan.Source(null,UUID::randomUUID,(n,i)->false));
      assertEquals(one.start().at("/identityPlan/nodes/0/roleRef"),plan.at("/nodes/0/roleRef"));
      assertFalse(plan.at("/nodes/0/singlePerParent").asBoolean());
      var held=new CsvVersionRows(model,RowCsv.freeze(model,file(model,body),RowCsvChoices.NONE),plan,base.start().get("identityPlan"));
      assertEquals("!NODE_IDENTITY_AMBIGUOUS",held.item(0).get("group").asText());
      // The same revision keeps its first answer.
      assertEquals(plan,CsvIdentityPlan.inherit(base,model,none,(b,c)->true,
          new CsvIdentityPlan.Source(plan,UUID::randomUUID,(n,i)->true)));
    }
  }

  @Test void aNewCompositeKeyMustProveItself() throws Exception {
    var none=JSON.createArrayNode();
    var before=only("all");
    var base=base(before,comparison(before,"1;A;a\n2;B;b\n",null,none));
    var model=split(false,"IDENTITY");
    ((ObjectNode)model.at("/plan/groups/1")).putArray("key").add("title").add("code");
    ((ObjectNode)model.at("/plan/leaves/1/target")).put("role","IDENTITY");
    var refused=assertThrows(IllegalArgumentException.class,()->comparison(model.deepCopy(),"1;A;a\n2;B;b\n",base,none));
    assertEquals(RowCsvRows.REDUNDANT,refused.getMessage());
  }

  @Test void anInheritedKeyNeedsNoNewProof() throws Exception {
    var none=JSON.createArrayNode();
    var before=split(true,"IDENTITY");
    var first=split(true,"IDENTITY");
    var one=comparison(first,"1;A;a\n1;B;b\n2;A;c\n",null,none);
    var base=base(first,one);
    // In this file the code alone would be enough. The list keeps the key that it was published with.
    var two=comparison(before,"1;A;a\n2;B;b\n",base,none);
    assertEquals(one.start.get("identityPlan"),two.start.get("identityPlan"));
    assertEquals(2,two.rows.counts.get("represented").asInt());
    assertThrows(IllegalArgumentException.class,()->comparison(split(true,"IDENTITY"),"1;A;a\n2;B;b\n",null,none));
  }

  static byte[] file(ObjectNode model,String body) { return whole(model,"code;title;note\n"+body); }

  static byte[] whole(ObjectNode model,String text) {
    var file=text.getBytes(UTF_8);
    var src=model.get("source");
    model.set("source",RowCsv.source(src.get("sourceId").asText(),src.get("unitProfileRef"),"projection-1",";",file));
    ((ObjectNode)model.get("result")).put("status","PASS").set("binding",RowModel.binding(model));
    return file;
  }

  static ObjectNode create(JsonNode model,CsvIdentityPlan.Base base) throws Exception {
    var create=(ObjectNode)example("01-new").get("create");
    var src=model.get("source");
    create.set("unitProfileRef",src.get("unitProfileRef"));
    if(base!=null) create.putObject("destination").put("mode","REPLACE").put("sourceId",src.get("sourceId").asText())
        .put("basePracticeRef",base.start().get("practiceRef").asText())
        .put("basePublicationRef",base.outcome().at("/lot/scope/bundleRef").asText());
    return create;
  }

  static CsvComparison comparison(ObjectNode model,String body,CsvIdentityPlan.Base base,JsonNode changes) throws Exception {
    var file=file(model,body);
    var plan=base==null?CsvIdentityPlan.first(model,UUID::randomUUID):inherit(base,model,changes,(b,c)->true);
    return CsvComparison.freeze(create(model,base),model,file,RowCsvChoices.NONE,plan,base,UUID.randomUUID(),"CSV_TEST","part-0",false);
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
    assertEquals(99_000,large.counts.get("represented").asInt());
    assertEquals(100_000,large.counts.get("rows").asInt());
    var manifest=CsvComparison.groups(large,(n,g)->assertTrue(size(g)<=1048576));
    assertEquals(100,manifest.count());
    long heap=java.lang.management.ManagementFactory.getMemoryPoolMXBeans().stream()
        .filter(p->p.getType()==java.lang.management.MemoryType.HEAP).mapToLong(p->p.getPeakUsage().getUsed()).sum();
    System.out.printf("CSV 100000 rows, %d ms, sum of heap pool peaks %d bytes%n",(System.nanoTime()-begin)/1000000,heap);
  }
}
