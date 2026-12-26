package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;

class OpenDataRuleTest {
  static final OpenDataSettings SETTINGS=new OpenDataSettings(Set.of("urn:person"),Set.of("urn:company"),Set.of("urn:address"),
      "https://public.example",Map.of("u","Ufficio"),Map.of("A","Tema"),Map.of("IRREG","Irregolare"),
      Map.of("B","Categoria"),"u","Attribuzione",Map.of());
  final ObjectNode model=JSON.createObjectNode(), input=JSON.createObjectNode();
  final ObjectNode empty=JSON.createObjectNode();
  final RowSemantic.Release release;
  final Map<String,String> roots=new HashMap<>();
  final ObjectNode visible=JSON.createObjectNode();
  final ObjectNode key=JSON.createObjectNode().put("node","record").put("iri","urn:item");

  OpenDataRuleTest() throws Exception {
    var catalog=new RowCsvSemanticFixture().real.required("catalog");
    release=new RowSemantic.Release(catalog,JSON.getNodeFactory().textNode("urn:release"));
    var plan=model.putObject("plan");
    plan.putObject("roots").put("record","urn:place");
    plan.putArray("nodes").addObject().put("id","linked").put("parent","record").putArray("path")
        .addObject().put("propertyIri","urn:link").put("classIri","urn:holder");
    var header=model.putObject("source").putObject("projection").putArray("header");
    var leaves=plan.putArray("leaves");
    for(String field:List.of("item","cognome","other","type","reserved")) {
      header.add(field);
      var leaf=leaves.addObject().put("action","INCLUDE").put("field",field).put("reader","IDENTITY");
      leaf.putObject("target").put("node",field.equals("other")?"linked":"record").put("propertyIri","urn:"+field)
          .put("role",field.equals("type")?"CONCEPT":"PROPERTY");
      if(field.equals("type")) leaf.put("reader","VALUE_MAP_V1").put("valueMapRef","map");
    }
    var entries=plan.putArray("valueMaps").addObject().put("valueMapRef","map").putObject("definition").putArray("entries");
    for(String id:List.of("a","b")) entries.addObject().put("code",id).put("concept","urn:"+id);
    visible.set("open",VisibilityWire.open(List.of("urn:item","urn:cognome","urn:other","urn:type"),List.of("urn:link")));
    input.put("name","test").put("title","Titolo").put("description","Descrizione").put("frequency","IRREG")
        .put("theme","A").put("office","u").put("hvd","NO").put("territorial","UNKNOWN")
        .put("answer","THINGS").put("reason","Solo luoghi");
    input.putArray("columns").add(key.deepCopy().put("header","a"));
    input.putArray("accepted");
    input.putArray("rows");
  }

  OpenDataFamilies families() {
    return new OpenDataFamilies(model,SETTINGS,release,q->{
      assertTrue(VisibilityWire.iris(q.required("terms")).contains("urn:holder"));
      assertEquals(SETTINGS.roots(),VisibilityWire.iris(q.required("roots")));
      var reply=JSON.createObjectNode();
      reply.set("catalog",q.get("catalog"));
      reply.set("generation",q.get("generation"));
      var list=reply.putArray("families");
      for(var id:q.get("terms")) {
        var matches=list.addObject().put("iri",id.asText()).putArray("roots");
        if(roots.containsKey(id.asText())) matches.add(roots.get(id.asText()));
      }
      return reply;
    });
  }
  OpenDataRule form() { return new OpenDataRule(new VisibilityPlan(model,empty),visible,families(),empty); }
  ObjectNode build() { return form().build(input,empty,empty); }
  void rejects() { assertThrows(IllegalArgumentException.class,this::build); }

  @Test void completeProofRequiredIncludingLinkedClass() {
    assertFalse(families().unsafe(build()));
    assertThrows(IllegalArgumentException.class,()->new OpenDataFamilies(model,SETTINGS,release,q->empty));
    roots.put("urn:holder","urn:person");
    assertTrue(form().form.at("/columns/2/personal").asBoolean());
    input.putArray("columns").addObject().put("node","linked").put("iri","urn:other").put("header","b");
    rejects();
    roots.clear();
    var before=build();
    roots.put("urn:other","urn:person");
    assertTrue(families().unsafe(before));
    rejects();
    roots.clear();
    roots.put("urn:place","urn:person");
    assertTrue(families().person);
    rejects();
    ((ObjectNode)model.at("/plan/roots")).put("record","urn:person");
    rejects();
  }

  @Test void noDefaultAnswerOrReasonOrHiddenColumn() {
    input.remove("answer");
    rejects();
    for(String answer:List.of("UNKNOWN","PERSON","SOME_ROWS")) {
      input.put("answer",answer);
      rejects();
    }
    input.put("answer","THINGS").put("reason"," ");
    rejects();
    input.put("reason","Motivo");
    for(String id:List.of("urn:reserved","urn:cognome",OpenDataRule.LOCAL)) {
      ((ObjectNode)input.at("/columns/0")).put("iri",id);
      rejects();
    }
  }

  @Test void organizationRequiresRealListAndNonemptyExclusion() {
    roots.put("urn:place","urn:company");
    rejects();
    input.put("answer","SOME_ROWS").putObject("criterion").put("node","record").put("iri","urn:type");
    input.putArray("out").add("urn:not-official");
    rejects();
    input.putArray("out").add("urn:b");
    assertEquals(2,build().at("/person/rowCriteria/0/known").size());
  }

  @Test void locationAndFormulaCannotBeSkippedAndTaxCannotBeAccepted() {
    roots.put("urn:item","urn:address");
    rejects();
    input.withArray("accepted").add(key.deepCopy().put("signal","LOCATION"));
    var rule=build();
    var draft=JSON.createObjectNode().put("status","READY");
    draft.putArray("signals").add(key.deepCopy().put("signal","FORMULA"));
    assertFalse(OpenDataRule.ready(rule,draft));
    input.withArray("accepted").add(key.deepCopy().put("signal","FORMULA"));
    var approved=form().build(input,draft.get("signals"),empty);
    assertTrue(OpenDataRule.ready(approved,draft));
    input.putArray("accepted").add(key.deepCopy().put("signal","TAX_CODE"));
    assertThrows(IllegalArgumentException.class,()->form().build(input,draft.get("signals"),empty));
  }

  @Test void reservedSignalDoesNotExpandColumnsAndRowsNeedPreviewEvidence() {
    var signal=key.deepCopy().put("iri",OpenDataRule.LOCAL).put("signal","PHONE");
    var signals=JSON.createArrayNode().add(signal);
    input.withArray("accepted").add(signal);
    var rule=form().build(input,signals,empty);
    assertEquals(1,rule.get("columns").size());
    assertEquals("urn:item",rule.at("/columns/0/iri").asText());
    input.withArray("rows").addObject().put("id",UUID.randomUUID().toString()).put("valueHash","sha256:"+"a".repeat(64)).put("publish",true);
    assertThrows(IllegalArgumentException.class,()->form().build(input,signals,empty));
  }
}
