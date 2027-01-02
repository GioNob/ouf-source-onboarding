package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.JSON;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;

class RowCsvTermPlanTest {
  static ObjectNode values(int count) {
    var col=JSON.createObjectNode().put("distinct",count).put("ordinal",2);
    var values=col.putArray("values");
    for(int i=0;i<Math.min(50,count);i++) values.addArray().add("Riservato "+i).add(2);
    return col;
  }

  static ObjectNode input(int count) {
    var body=JSON.createObjectNode().put("contract","ouf.csv.term-plan.v1")
        .put("expectedVersion",0).put("requestId",UUID.randomUUID().toString());
    var columns=body.putArray("columns");
    for(int i:List.of(1,3)) columns.addObject().put("ordinal",i).put("kind","QUANTITY")
        .put("label",i==1?"Posti":"Spogliatoi").put("description","Numero disponibile")
        .put("datatype","http://www.w3.org/2001/XMLSchema#integer").putObject("unit").put("label","posti");
    var entries=columns.addObject().put("ordinal",2).put("kind","ENUM").put("label","Disciplina")
        .put("vocabularyLabel","Discipline sportive").putArray("entries");
    for(int i=0;i<count;i++) entries.addObject().put("sourceIndex",i).put("label","Voce "+i).put("notation","D"+i);
    return body;
  }

  static ObjectNode plan(ObjectNode body,ObjectNode column) {
    return RowCsvTermPlan.prepare(body,4,"urn:test:classe","urn:test:","ente","autorita",n->column);
  }


  @Test void retryAfterAndOneNoticeAcrossRestarts() {
    var p=plan(input(2),values(2));
    var start=java.time.Instant.EPOCH;
    RowCsvTermPlan.beginAttempt(p,start);
    RowCsvTermPlan.pause(p,start,java.time.Duration.ofHours(2));
    assertEquals(start.plusSeconds(7200).toString(),p.path("retryAt").asText());
    for(int i=1;i<128;i++) {
      var now=start.plusSeconds(7200L+i);
      RowCsvTermPlan.beginAttempt(p,now);
      RowCsvTermPlan.pause(p,now,java.time.Duration.ZERO);
      assertEquals(i==127,p.path("alertOpen").asBoolean());
      p=RowJson.parse(RowJson.canonical(p).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    var later=start.plus(java.time.Duration.ofHours(48));
    RowCsvTermPlan.beginAttempt(p,later);
    RowCsvTermPlan.pause(p,later,java.time.Duration.ZERO);
    assertEquals(129,p.get("attempt").asInt());
    assertEquals("WAITING",p.path("reason").asText());
    assertEquals(later.plusSeconds(900).toString(),p.path("retryAt").asText());
    RowCsvTermPlan.clearWait(p);
    assertFalse(p.has("alertOpen"));
    var slow=plan(input(2),values(2));
    RowCsvTermPlan.beginAttempt(slow,start);
    RowCsvTermPlan.pause(slow,later,java.time.Duration.ZERO);
    assertTrue(slow.path("alertOpen").asBoolean());
    assertEquals(later.plusSeconds(900).toString(),slow.path("retryAt").asText());
  }

  @Test void noAutomaticTransitionFromEditingOrClosed() {
    var p=plan(input(2),values(2));
    assertThrows(IllegalArgumentException.class,()->RowCsvTermPlan.move(p,RowCsvTermPlan.State.PUBLISHING));
    RowCsvTermPlan.move(p,RowCsvTermPlan.State.CANCELLED);
    assertThrows(IllegalArgumentException.class,()->RowCsvTermPlan.move(p,RowCsvTermPlan.State.PREPARING));
  }

  @Test void classOrFileChangePreventsReusingTheAuthority() {
    var p=plan(input(2),values(2));
    var challenge=UUID.randomUUID();
    p.put("challenge",challenge.toString()).put("practiceVersion",1).put("originRevision",2)
        .put("originBasisHash","a".repeat(64)).put("binding","original");
    for(String changed:List.of("other-file","other-class")) {
      var current=new RowCsvPractice.TermContext(UUID.randomUUID(),challenge,1,2,"urn:test:classe","a".repeat(64),
          changed,JSON.createArrayNode(),true);
      assertThrows(IllegalArgumentException.class,()->RowCsvTermPlans.matches(p,current));
    }
  }

  @Test void duplicateAfterNormalizationAndUnknownAttributes() {
    var body=input(2);
    body.withObject("/columns/2/entries/1").put("label"," VOCE  0");
    assertThrows(IllegalArgumentException.class,()->plan(body,values(2)));
    var typed=input(2);
    typed.withObject("/columns/0").put("datatype","decimal");
    assertThrows(IllegalArgumentException.class,()->plan(typed,values(2)));
  }

  @Test void openRuleOnlyCopiesVerifiedMetadata() {
    var model=JSON.createObjectNode();
    String set=UUID.randomUUID().toString();
    model.putObject("catalog").put("publicationSetId",set);
    var leaves=model.putObject("plan").putArray("leaves");
    var rule=JSON.createObjectNode();
    var terms=JSON.createObjectNode();
    for(String iri:List.of("urn:test:count","urn:test:list")) {
      boolean count=iri.endsWith("count");
      var leaf=leaves.addObject().put("action","INCLUDE").put("reader",count?"INTEGER_V1":"VALUE_MAP_V2");
      leaf.putObject("target").put("propertyIri",iri).put("node","record").put("role",count?"PROPERTY":"CONCEPT");
      rule.withArray("columns").addObject().put("node","record").put("iri",iri).put("header",count?"posti":"sport");
      var term=terms.putObject(iri).put("artifactType","PROPERTY").put("semanticVersion","1.0.0")
          .put("revisionId",UUID.randomUUID().toString()).put("publicationSetId",set).put("private","omitted");
      term.put("labelIt",count?"Posti per spettatori":"Disciplina");
      if(count) term.put("datatype",RowCsvTermPlan.INTEGER).putObject("unit").put("label","posti");
      else {
        leaf.withObject("/codelist/rule/target").put("schemeIri","urn:test:scheme");
        term.put("vocabularyRef","urn:test:scheme");
      }
    }
    OpenDataRule.bindTerms(rule,model,terms);
    assertEquals("Posti per spettatori",rule.at("/columns/0/term/label").asText());
    assertEquals("Disciplina",rule.at("/columns/1/term/label").asText());
    assertEquals("posti",rule.at("/columns/0/term/unit/label").asText());
    assertEquals("urn:test:scheme",rule.at("/columns/1/term/vocabularyRef").asText());
    assertFalse(rule.toString().contains("private"));
    var list=terms.withObject("/urn:test:list");
    // National properties declare neither the list nor the unit.
    list.remove("vocabularyRef");
    var plain=(com.fasterxml.jackson.databind.node.ObjectNode)terms.get("urn:test:count");
    var unit=plain.remove("unit");
    var national=rule.deepCopy();
    national.get("columns").forEach(c->((com.fasterxml.jackson.databind.node.ObjectNode)c).remove("term"));
    OpenDataRule.bindTerms(national,model,terms);
    assertFalse(national.at("/columns/0").has("term"));
    assertEquals("urn:test:scheme",national.at("/columns/1/term/vocabularyRef").asText());
    list.put("vocabularyRef","urn:test:other");
    assertThrows(IllegalArgumentException.class,()->OpenDataRule.bindTerms(rule,model,terms));
    list.put("vocabularyRef","urn:test:scheme");
    plain.set("unit",unit);
    for(String invalid:List.of("", "x".repeat(201),"a\nb")) {
      list.put("labelIt",invalid);
      assertThrows(IllegalArgumentException.class,()->OpenDataRule.bindTerms(rule,model,terms));
    }
    list.put("labelIt","Disciplina");
    terms.withObject("/urn:test:list").put("publicationSetId",UUID.randomUUID().toString());
    assertThrows(IllegalArgumentException.class,()->OpenDataRule.bindTerms(rule,model,terms));
  }

  @Test void sixDefinitionsAndNoRawValues() {
    var p=plan(input(2),values(2));
    assertEquals(6,p.path("items").size());
    assertFalse(p.toString().contains("Riservato"));
    assertTrue(p.at("/items/0/create/definition/unit").isObject());
    assertEquals(p.at("/items/2/create/semanticId"),p.at("/items/5/create/definition/vocabularyRef"));
    assertFalse(p.at("/items/5/create/definition").has("datatype"));
  }

  @Test void completeOnly() {
    assertEquals(54,plan(input(50),values(50)).path("items").size());
    assertThrows(IllegalArgumentException.class,()->plan(input(50),values(51)));
    var shortNames=values(2);

    ((com.fasterxml.jackson.databind.node.ArrayNode)shortNames.at("/values/1")).add(201);
    assertThrows(IllegalArgumentException.class,()->plan(input(2),shortNames));
    for(String field:List.of("label","notation","sourceIndex")) {
      var body=input(2);
      ((ObjectNode)body.at("/columns/2/entries/1")).set(field,body.at("/columns/2/entries/0/"+field));
      assertThrows(IllegalArgumentException.class,()->plan(body,values(2)));
    }
    assertThrows(IllegalArgumentException.class,()->plan(input(2).put("namespace","urn:wrong:"),values(2)));
  }
}
