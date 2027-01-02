package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;

class ReferenceDiscoveryTest {
  static ObjectNode fixture(String name) {
    try { return parse(Files.readAllBytes(Path.of("src/test/resources/contracts/reference-discovery",name+".json"))); }
    catch(java.io.IOException missing) { throw new AssertionError(missing); }
  }

  @Test void vectorsAndLocalExamples() {
    fixture("hashes").fields().forEachRemaining(e->assertEquals(e.getValue().asText(),hash(fixture(e.getKey()))));
    ReferenceBindingV1.keysRequest(fixture("ReferenceKeysV1"));
    ReferenceBindingV1.candidatesRequest(fixture("ReferenceCandidatesV1"));
    assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.candidatesRequest(
        fixture("ReferenceCandidatesV1").put("sourceId","private")));
    assertEquals(fixture("lookup"),ReferenceDelivery.lookup(fixture("install")));
    assertTrue(ReferenceDelivery.accepted(fixture("install"),fixture("receipt"),true));
    var samples=JSON.createArrayNode();
    samples.addObject().put("row",0).putArray("values").add("T17; T23; ??");
    var spec=fixture("ReferenceLocalPreviewV1");
    var result=ReferenceBindingV1.examples(spec,samples,fixture("definition").at("/profiles/0"));
    assertEquals(fixture("ReferenceLocalPreviewResultV1").get("examples"),result);
    assertEquals(hash(fixture("probe")),fixture("decision").get("previewHash").asText());
    assertEquals(hash(fixture("definition")),fixture("ReferenceCandidatesPageV1").at("/items/0/definitionHash").asText());
    ((ObjectNode)samples.get(0)).putArray("values").add("x;".repeat(1024));
    var invalid=ReferenceBindingV1.examples(spec,samples,fixture("definition").at("/profiles/0"));
    assertEquals(1,invalid.at("/0/citations").size());
    assertEquals("INVALID",invalid.at("/0/citations/0/effect").asText());
  }

  static ObjectNode model() {
    var m=JSON.createObjectNode();
    var h=m.putObject("source").putObject("projection").putArray("header");
    var plan=m.putObject("plan");
    plan.putObject("roots").set("record",fixture("ReferenceCandidatesV1").get("recordType"));
    var leaves=plan.putArray("leaves");
    for(int i=0;i<20;i++) {
      h.add("secret"+i);
      var l=leaves.addObject().put("field","secret"+i).put("action","INCLUDE").put("reader","IDENTITY");
      l.putArray("dependsOn");
      l.putObject("target").put("node","record").put("role","PROPERTY").put("propertyIri","urn:test:"+i);
    }
    return m;
  }

  @Test void twentyColumnsZeroOneThreeTwoDestinationsAndCompound() {
    var m=model();
    var keys=fixture("ReferenceKeysPageV1");
    var page=fixture("ReferenceCandidatesPageV1");
    var candidates=page.withArray("items");
    var first=(ObjectNode)candidates.get(0);
    var key=(ObjectNode)keys.at("/items/0");
    var columns=ReferenceDiscovery.columns(m);
    assertEquals(20,columns.size());
    assertTrue(ReferenceDiscovery.match(columns,key,page).isEmpty());
    first.putArray("from").add("urn:test:3");
    assertEquals(1,ReferenceDiscovery.match(columns,key,page).size());
    for(int i:List.of(5,14)) candidates.add(change(first,i));
    assertEquals(3,ReferenceDiscovery.match(columns,key,page).size());
    candidates.remove(2);
    candidates.remove(1);
    var other=key.deepCopy().put("sourceId","csv-"+UUID.randomUUID());
    assertEquals(2,List.of(key,other).stream().mapToInt(k->ReferenceDiscovery.match(columns,k,page).size()).sum());
    first.withArray("from").add("urn:test:8");
    first.withArray("to").add("urn:test:other");
    key.withArray("components").addObject().put("property","urn:test:other").put("kind","TEXT");
    var found=ReferenceDiscovery.match(columns,key,page);
    assertEquals(1,found.size());
    assertEquals(List.of(3,8),found.getFirst().ordinals());
    ((ObjectNode)key.at("/components/1")).put("kind","INTEGER");
    assertTrue(ReferenceDiscovery.match(columns,key,page).isEmpty());
    ((ObjectNode)m.at("/plan/leaves/3/target")).put("role","IDENTITY");
    assertEquals(19,ReferenceDiscovery.columns(m).size());
    first.put("unapproved",true);
    assertThrows(IllegalArgumentException.class,()->ReferenceDiscovery.match(columns,key,page));
  }

  private static ObjectNode change(ObjectNode first,int i) {
    var out=first.deepCopy();
    out.putArray("from").add("urn:test:"+i);
    return out;
  }

  @Test void exclusionFollowsOnlyTheVerifiedColumnAcrossReplacement() {
    var before=model();
    var after=before.deepCopy();
    ((ArrayNode)after.at("/source/projection/header")).set(3,TextNode.valueOf("renamed"));
    ((ObjectNode)after.at("/plan/leaves/3")).put("field","renamed");
    var binding=fixture("ReferenceKeysV1").withObject("/binding");
    var spec=binding.putObject("spec");
    spec.putArray("components").addObject().put("ordinal",3).put("from","urn:test:3");
    var prior=new ReferenceReview.Head(UUID.randomUUID(),UUID.randomUUID(),0,"NOT_A_REFERENCE",binding,"",
        ReferenceReview.columnHash(before,binding),"",null,false,"");
    var changes=JSON.createArrayNode();
    assertFalse(ReferenceReview.sameColumns(before,after,binding,binding,changes));
    changes.addObject().put("kind","RENAME").put("from","secret3").put("to","renamed")
        .put("decisionRef",UUID.randomUUID().toString());
    assertTrue(ReferenceReview.sameColumns(before,after,binding,binding,changes));
    assertEquals(prior.model(),ReferenceReview.columnHash(after,binding));
    ((ObjectNode)after.at("/plan/leaves/3")).put("reader","INTEGER_V1");
    assertNotEquals(prior.model(),ReferenceReview.columnHash(after,binding));
  }

  @Test void newDefinitionRequiresExactRevisionAndReconcilesLostDecision() {
    var remote=new RowCsvTermCommandsTest.Semantic();
    var p=RowCsvTermPlan.reference(fixture("proposable"),"https://v.invalid/definitions/","municipality","semantic-office");
    for(int i=0;i<5;i++) p=RowCsvTermCommandsTest.advance(p,remote);
    var row=(ObjectNode)remote.card.at("/items/0");
    var d=fixture("definition").put("revisionId",row.path("revision_id").asText())
        .put("definitionId",p.at("/items/0/artifactId").asText());
    row.set("definition_json",d);
    var current=p;
    d.put("maxIn",2);
    assertThrows(IllegalArgumentException.class,()->RowCsvTermCommands.card(current,remote.card,false,Instant.now()));
    d.putNull("maxIn");
    p=RowCsvTermCommandsTest.advance(p,remote);
    assertEquals("READY",p.path("state").asText());
    RowCsvTermCommands.decide(p,RowCsvTermCommandsTest.decision("APPROVED"));
    remote.lost="decision";
    p=RowCsvTermCommandsTest.advance(p,remote);
    assertTrue(p.has("sent"));
    p=RowCsvTermCommandsTest.advance(p,remote);
    assertTrue(p.has("decisionProof"));
    assertEquals(1,remote.decisions);
    assertEquals(1,remote.drafts.size());
  }
  @Test void terminalPropertyAndVerifiedDependency() {
    var m=model();
    var plan=m.withObject("/plan");
    var node=plan.putArray("nodes").addObject().put("id","n-1").put("parent","record");
    var edge=node.putArray("path").addObject().put("propertyIri","urn:test:relation").put("classIri","urn:test:target");
    edge.putArray("key").add("secret0");
    var leaf=(ObjectNode)plan.at("/leaves/3");
    leaf.withObject("/target").put("node","n-1");
    leaf.withArray("dependsOn").add("secret0");
    var eligible=ReferenceDiscovery.columns(m);
    assertFalse(eligible.containsKey("urn:test:3"));
    assertFalse(eligible.containsKey("urn:test:0"));
    assertTrue(eligible.containsKey("urn:test:4"));
    var page=fixture("ReferenceCandidatesPageV1");
    var c=(ObjectNode)page.at("/items/0");
    c.put("evidence","APPROVED_PATH").putArray("from").add("urn:test:3");
    var key=fixture("ReferenceKeysPageV1").at("/items/0");
    assertTrue(ReferenceDiscovery.match(eligible,key,page).isEmpty());
    c.put("evidence","PROPERTY_IDENTITY").putArray("from").add("urn:test:4");
    assertEquals(1,ReferenceDiscovery.match(eligible,key,page).size());
  }

  @Test void normalizedChainsAndTypedCitations() {
    var def=fixture("definition");
    var profile=(ObjectNode)def.at("/profiles/0");
    profile.putArray("modes").add("normalizzato");
    var aliases=profile.withArray("aliases");
    aliases.addObject().put("component",0).put("from","à").put("to","b");
    aliases.addObject().put("component",0).put("from","b").put("to","c");
    ReferenceBindingV1.profile(def,"p1",1);
    var samples=JSON.createArrayNode();
    samples.addObject().put("row",0).putArray("values").add(" A-;  é / 1; ?? ");
    var selector=fixture("ReferenceLocalPreviewV1");
    var result=ReferenceBindingV1.examples(selector,samples,profile);
    assertEquals("B",result.at("/0/citations/0/parts/0").asText());
    assertEquals("E1",result.at("/0/citations/1/parts/0").asText());
    assertEquals("IGNORED",result.at("/0/citations/2/effect").asText());
    aliases.addObject().put("component",0).put("from","C").put("to","A");
    assertThrows(IllegalArgumentException.class,()->ReferenceBindingV1.profile(def,"p1",1));
    aliases.removeAll();
    profile.putArray("modes").add("nome");
    ((ObjectNode)samples.get(0)).putArray("values").add("z-é a");
    assertEquals("A E Z",ReferenceBindingV1.examples(selector,samples,profile).at("/0/citations/0/parts/0").asText());
    profile.putArray("modes").add("identico");
    ((ObjectNode)samples.get(0)).putArray("values").add("01,50;?;01,50");
    var citations=ReferenceBindingV1.examples(selector,samples,profile,List.of("DECIMAL_COMMA_V1")).at("/0/citations");
    assertEquals("1.5",citations.at("/0/parts/0").asText());
    assertEquals("INVALID",citations.at("/1/effect").asText());
    assertEquals("IGNORED",citations.at("/2/effect").asText());
  }
  @Test void readerConversionsAndBadDatesStayLocal() {
    var profile=(ObjectNode)fixture("definition").at("/profiles/0");
    var selector=fixture("ReferenceLocalPreviewV1");
    var samples=JSON.createArrayNode();
    var values=samples.addObject().put("row",0).putArray("values");
    for(var example:List.of(
        List.of("INTEGER_GROUP_DOT_V1","01.234","1234"),
        List.of("DATE_DMY_V1","29/02/2024","2024-02-29"),
        List.of("DATETIME_ISO_OFFSET_V1","2024-01-01T10:00+01:00","2024-01-01T09:00:00Z"),
        List.of("BOOLEAN_IT_V1","Sì","true"),
        List.of("IDENTITY"," A ","A"))) {
      values.removeAll().add(example.get(1));
      var citation=ReferenceBindingV1.examples(selector,samples,profile,List.of(example.getFirst())).at("/0/citations/0");
      assertEquals("LOOKUP",citation.get("effect").asText());
      assertEquals(example.get(2),citation.at("/parts/0").asText());
      assertEquals(example.get(1),values.get(0).asText());
    }
    values.removeAll().add("29/02/2023");
    assertEquals("INVALID",ReferenceBindingV1.examples(selector,samples,profile,List.of("DATE_DMY_V1"))
        .at("/0/citations/0/effect").asText());
  }
}
