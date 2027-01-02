package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;

class RowCsvHumanTest {
  static ObjectNode sample(String name) throws Exception {
    try(var in=RowCsvHumanTest.class.getResourceAsStream("/b-"+name+".json")) {
      return parse(in.readAllBytes());
    }
  }

  @Test void onlySelectorsOrLegacyReasonReachChat() throws Exception {
    var legacy=sample("destination-legacy");
    var replace=sample("destination-replace");
    CsvComparison.SCHEMA.part("destination",sample("destination-new"));
    CsvComparison.SCHEMA.part("destination",replace);
    var rows=JSON.createArrayNode().add(legacy.deepCopy().put("name","private"));
    rows.addObject().put("name","private").put("visibleRows",12).put("visibleSince","2026-12-30T09:00:00Z")
        .set("destination",replace);
    var out=CodelistChatProjection.destinations(rows);
    assertEquals(legacy,out.get(0));
    assertEquals(replace,out.at("/1/destination"));
    assertFalse(out.toString().contains("private"));
  }

  @Test void installedOperations() throws Exception {
    for(var type:List.of("RowCsvVersionThsApi","RowModelApi")) {
      var api=Class.forName("it.comune.trieste.ouf.onboarding.api."+type);
      var paths=new HashSet<String>();
      for(var m:api.getDeclaredMethods()) {
        var route=m.getAnnotation(org.springframework.web.bind.annotation.PostMapping.class);
        if(route!=null) paths.addAll(List.of(route.value()));
      }
      if(type.equals("RowModelApi")) assertTrue(paths.contains("/destination-selection"));
      else {
        for(var op:List.of("lookup","renew","differences","rename"))
          assertTrue(paths.contains("/{practiceRef}/csv-version/"+op),op);
        assertTrue(paths.contains("/destinations/{selectionRef}/choose"));
      }
    }
  }

  @Test void allCommandsAreClosedAndTyped() throws Exception {
    var renewal=sample("renew");
    var key=renewal.get("decisionRef").textValue();
    var lookup=JSON.createObjectNode().put("revision",1);
    var differences=sample("differences-request");
    differences.remove("comparisonRef");
    differences.put("revision",1);
    var rename=lookup.deepCopy().put("configurationHash",hash(JSON.createObjectNode())).put("commandKey",key);
    rename.putArray("pairs").addObject().put("fromOrdinal",0).put("toOrdinal",1);
    var selection=JSON.createObjectNode().put("analysisId","a".repeat(64)).put("selectionRevision",1).put("commandKey",key);
    var choose=JSON.createObjectNode().put("expectedVersion",1).put("commandKey",key).put("mode","NEW").putNull("optionId");
    var commands=Map.of("selection",selection,"choose",choose,"lookup",lookup,"rename",rename,"differences",differences,"renew",renewal);
    for(var entry:commands.entrySet()) {
      var op=entry.getKey();
      var body=entry.getValue();
      assertEquals(body,CsvHuman.selector(op,JSON.writeValueAsBytes(body)));
      bad(op,body.deepCopy().put("actor","HUMAN"));
      for(var pair:body.properties()) {
        String k=pair.getKey();
        var missing=body.deepCopy();
        missing.remove(k);
        bad(op,missing);
        if(!pair.getValue().isNull()) bad(op,body.deepCopy().putNull(k));
        if(pair.getValue().isNumber()) {
          bad(op,body.deepCopy().put(k,"1"));
          bad(op,body.deepCopy().put(k,1.0));
          bad(op,body.deepCopy().put(k,-1));
          bad(op,body.deepCopy().put(k,Long.MAX_VALUE));
        }
        var duplicate=body.toString().replaceFirst("\\{","{\\\""+k+"\\\":null,");
        assertThrows(IllegalArgumentException.class,()->CsvHuman.selector(op,duplicate.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      }
    }
    bad("selection",selection.put("analysisId","A".repeat(64)));
    bad("selection",JSON.createObjectNode().put("selectionRef","0-0-0-0-0"));
    bad("choose",choose.deepCopy().put("mode","REPLACE"));
    bad("choose",choose.put("optionId",key));
    bad("renew",renewal.deepCopy().put("reason","test"));
    bad("renew",renewal.deepCopy().put("attempts",129));
    bad("renew",renewal.deepCopy().put("seconds",86401));
    bad("renew",renewal.deepCopy().put("decisionRef",new UUID(0,0).toString()));
    bad("differences",differences.deepCopy().put("limit",101));
    bad("differences",differences.deepCopy().put("comparisonHash","sha256:0"));
    bad("rename",rename.deepCopy().put("configurationHash","x"));
    rename.withArray("pairs").addObject().put("fromOrdinal",1).put("toOrdinal",0);
    var fields=parseFile("{\"source\":{\"projection\":{\"header\":[\"campo_a\",\"campo_b\"]}}}");
    var changes=CsvVersionAuthority.changes(fields,fields,rename.get("pairs"),UUID.fromString(key));
    assertEquals("campo_a",changes.at("/0/from").asText());
    assertEquals("campo_a",changes.at("/1/to").asText());
    rename.withArray("pairs").addObject().put("fromOrdinal",2).put("toOrdinal",1);
    bad("rename",rename);
    rename.putArray("pairs").addObject().put("fromOrdinal",512).put("toOrdinal",0);
    bad("rename",rename);
    rename.putArray("pairs");
    bad("rename",rename);
  }

  private static void bad(String op,ObjectNode body) {
    assertThrows(IllegalArgumentException.class,()->CsvHuman.selector(op,JSON.writeValueAsBytes(body)));
  }

  @Test void signedPageIsBoundToHumanAndWireBytes(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    var file=dir.resolve("key");
    byte[] key=new byte[32];
    new java.security.SecureRandom().nextBytes(key);
    java.nio.file.Files.writeString(file,HexFormat.of().formatHex(key));
    var signer=new CsvHumanDelegation(file.toString(),"api-test");
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("person-test","t1",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,null,"human-test","https://iam.invalid","api-test",
        Set.of(RowModelService.REVIEW,ManagedOnboardingReviewService.READ,ManagedOnboardingReviewService.PREPARE,"urban.object.read"),
        new it.comune.trieste.ouf.authorization.PrincipalContext.IdentityClaims(Set.of("reviewer"),"human-test",Set.of(),null));
    var human=new CsvHuman.Reviewer(actor,"ths-test",java.time.Instant.now().plusSeconds(20));
    var start=sample("destination-replace").put("tenant","t1").put("revision",1);
    start.set("practiceRef",start.remove("basePracticeRef"));
    var query=sample("differences-request");
    var bytes=JSON.writeValueAsBytes(query);
    var parts=signer.sign(human,start,query,bytes,"onboarding-test").split("\\.");
    assertEquals(2,parts.length);
    var mac=javax.crypto.Mac.getInstance("HmacSHA256");
    mac.init(new javax.crypto.spec.SecretKeySpec(java.nio.file.Files.readAllBytes(file),"HmacSHA256"));
    assertArrayEquals(mac.doFinal(("ouf-onboarding-human-delegation-v1."+parts[0]).getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
        Base64.getUrlDecoder().decode(parts[1]));
    var proof=parse(Base64.getUrlDecoder().decode(parts[0]));
    assertEquals(Set.of("v","purpose","method","path","bodyHash","capability","iat","exp","issuer","audience",
        "workload","subject","tenant","client","acr","roles","scope","requestHash","correlationId","binding"),
        proof.properties().stream().map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
    assertEquals("onboarding-human-delegation",proof.path("purpose").textValue());
    assertEquals("api-test",proof.path("audience").textValue());
    assertEquals("6ef937aae2ff6546d4703ca2aa896289b7a0f3abe847e847ffb87930d289f2e7",proof.path("bodyHash").textValue());
    assertEquals(hash(query).substring(7),proof.path("requestHash").textValue());
    assertEquals(5,proof.path("binding").size());
    assertEquals(query.get("comparisonHash"),proof.at("/binding/comparisonHash"));
    assertEquals(human.expiresAt().getEpochSecond(),proof.path("exp").asLong());
    assertThrows(SecurityException.class,()->signer.sign(new CsvHuman.Reviewer(actor,"ths-test",java.time.Instant.now()),start,query,bytes,"service"));
    assertThrows(SecurityException.class,()->signer.sign(human,start.put("tenant","other"),query,bytes,"service"));
  }

  @Test void renewalRequiresSpentBudgetLiveComparisonAndNoLease() {
    var now=java.time.Instant.now();
    var log=JSON.createObjectNode().put("state","WAITING").put("expiresAt",now.plusSeconds(5).toString());
    CsvComparisons.budget(log,1,0);
    var b=log.withObject("/budget").put("alertOpen",true);
    var job=new CsvComparisonProtocol(null,null,log);
    var free=new CsvComparisonStore.Entry(null,job,8,null,null,now);
    assertFalse(CsvComparisons.renewable(free,now));
    b.put("attempts",128);
    assertTrue(CsvComparisons.renewable(free,now));
    assertFalse(CsvComparisons.renewable(new CsvComparisonStore.Entry(null,job,8,UUID.randomUUID(),now.plusSeconds(1),now),now));
    assertFalse(CsvComparisons.renewable(free,now.plusSeconds(5)));
    b.remove("alertOpen");
    assertFalse(CsvComparisons.renewable(free,now));
    log.put("state","EXHAUSTED");
    assertTrue(CsvComparisons.renewable(free,now));
  }

  @Test void pageInPreparationRetainsTheRetryFloor() {
    var pending=new CsvComparisons.Wait("CSV_PAGE_PENDING",java.time.Duration.ofSeconds(75));
    assertEquals(75,CsvHuman.retry(pending));
    assertEquals("CSV_PAGE_PENDING",CsvComparisons.classified(pending).getMessage());
  }

  @Test void commonPage() throws Exception {
    var query=sample("differences-request");
    assertEquals("sha256:ee2421ced90fa3e52f915034b996d8a184c1814735ec4da3164534a3ee2ecf90",hash(query));
    assertEquals("6ef937aae2ff6546d4703ca2aa896289b7a0f3abe847e847ffb87930d289f2e7",
        HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(query))));
    var result=query.deepCopy();
    result.putObject("counts").put("rows",1).put("represented",1).put("kept",1).put("ceased",0);
    var raw=sample("differences-page");
    CsvComparison.verifyPage(query,raw,result);
    var page=CsvHuman.page(1,raw);
    assertEquals(2,page.at("/items/0/previousOrdinal").asInt());
    assertEquals(1,page.at("/items/0/previousSequenceNo").asInt());
    assertEquals(5,page.at("/items/0").size());
    assertFalse(page.toString().contains("00000000-"));
    assertThrows(IllegalArgumentException.class,()->CsvComparison.verifyPage(query,raw.deepCopy().putNull("nextOffset"),result));
    assertThrows(IllegalArgumentException.class,()->CsvComparison.verifyPage(query,raw.deepCopy().put("offset",1),result));
  }
}
