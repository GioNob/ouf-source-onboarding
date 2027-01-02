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
      Map.of("B","Categoria"),"u","Attribuzione",Map.of(),false);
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

  @Test void openingAloneInvalidatesThePreviousPrepareRequest() {
    var journal=JSON.createObjectNode();
    journal.putObject("state").put("number",1).put("stateHash",hash(model)).putNull("draft");
    var current=JSON.createObjectNode().put("stateHash",hash(visible));
    var body=JSON.createObjectNode().put("baseNumber",1).put("baseHash",hash(model))
        .put("draftVersion",OpenDataWire.draftVersion(journal)).put("visibilityHash",hash(visible));
    OpenData.prepareBase(body,journal,current);
    current.put("stateHash",hash(visible.deepCopy().put("number",1)));
    var conflict=assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,
        ()->OpenData.prepareBase(body,journal,current));
    assertEquals(409,conflict.status().value());
    assertEquals("OPEN_DATA_DRAFT_CHANGED",conflict.code());
    body.set("visibilityHash",current.get("stateHash"));
    OpenData.prepareBase(body,journal,current);
  }

  OpenDataFamilies families() {
    return new OpenDataFamilies(model,SETTINGS,release,this::familyReply);
  }
  ObjectNode familyReply(ObjectNode q) {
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
  }
  OpenDataRule form() { return new OpenDataRule(new VisibilityPlan(model,empty),visible,families(),empty); }
  ObjectNode build() { return form().build(input,empty,empty); }
  @Test void aRestrictedColumnCanJoinTheFileOnlyAfterItsOpening() {
    model.withObject("/source").put("mode","CSV");
    model.withArray("/plan/groups").addObject().put("action","INCLUDE").putArray("key");
    model.withObject("/plan/nodes/0/path/0").putArray("key");
    for (var leaf:model.at("/plan/leaves"))
      ((ObjectNode)leaf).put("policyRef",RowV2.CSV_POLICY).put("dataAccessLabel","RESTRICTED");
    input.withArray("columns").add(key.deepCopy().put("iri","urn:reserved").put("header","extra"));
    rejects();
    var plan=new VisibilityPlan(model,empty);
    visible.set("open",plan.target(List.of("urn:item","urn:reserved")));
    assertEquals("extra",build().at("/columns/1/header").asText());
  }
  @Test void headerStaysInAnswersForTheSameColumnOnlyAndNeverGoesToUdp() {
    var column=key.deepCopy().put("iri","urn:cognome");
    input.putArray("columns").add(column.deepCopy().put("header","a"));
    rejects();
    var header=column.deepCopy().put("signal","HEADER");
    input.putArray("accepted").add(header.deepCopy().put("node","linked"));
    rejects();
    input.putArray("accepted").add(header);
    var rule=build();
    assertTrue(rule.required("accepted").isEmpty());
    var journal=JSON.createObjectNode();
    journal.set("input",input);
    journal.set("rule",rule);
    var saved=OpenDataRows.answers(journal);
    assertTrue(OpenDataRule.accepted(saved,column,"HEADER"));
    assertFalse(OpenDataRule.accepted(saved,key,"HEADER"));
    assertEquals(rule,form().build(saved,empty,empty));
  }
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
    assertEquals(JSON.createArrayNode().add("urn:a"),build().at("/person/rowCriteria/0/known"));
    input.putArray("out").add("urn:a").add("urn:b");
    rejects();
  }

  /** An installation without European categories writes no line for them: the properties cannot say "empty". */
  @Test void publicHeaderIsReservedOnlyInTheNewRepresentation() {
    assertFalse(JSON.valueToTree(SETTINGS).has("objectUrlEnabled"));
    var enabled=new OpenDataSettings(SETTINGS.personRoots(),SETTINGS.organizationRoots(),SETTINGS.addressRoots(),
        SETTINGS.publicBaseUrl()+"/opendata",SETTINGS.offices(),SETTINGS.themes(),SETTINGS.frequencies(),
        SETTINGS.hvdCategories(),"u",SETTINGS.license(),Map.of(),true);
    var group=model.withArray("/plan/groups").addObject().put("action","INCLUDE");
    group.putArray("key").add("reserved");
    var plan=new VisibilityPlan(model,null);
    var old=new OpenDataRule(plan,visible,families(),empty);
    var active=new OpenDataRule(plan,visible,new OpenDataFamilies(model,enabled,release,this::familyReply),empty);
    assertFalse(old.form.has("objectUrl"));
    assertTrue(active.form.path("objectUrl").asBoolean());
    input.withObject("/columns/0").put("header","object_url");
    old.build(input,empty,empty);
    var error=assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,()->active.build(input,empty,empty));
    assertEquals("OPEN_DATA_RESERVED_HEADER",error.code());
    input.withObject("/columns/0").put("header","test");
    active.build(input,empty,empty);
    group.putArray("key");
    var numbered=new OpenDataRule(plan,visible,new OpenDataFamilies(model,enabled,release,this::familyReply),empty);
    assertThrows(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,()->numbered.build(input,empty,empty));
  }

  @Test void categoriesAreOptional() {
    var settings=new OpenDataSettings(SETTINGS.personRoots(),SETTINGS.organizationRoots(),SETTINGS.addressRoots(),
        SETTINGS.publicBaseUrl(),SETTINGS.offices(),SETTINGS.themes(),SETTINGS.frequencies(),null,"u",SETTINGS.license(),null,false);
    assertEquals(Map.of(),settings.hvdCategories());
    assertThrows(RuntimeException.class,()->new OpenDataSettings(SETTINGS.personRoots(),SETTINGS.organizationRoots(),
        SETTINGS.addressRoots(),SETTINGS.publicBaseUrl(),SETTINGS.offices(),Map.of(),SETTINGS.frequencies(),null,"u",
        SETTINGS.license(),null,false));
  }

  @Test void prepareFromModelAndAnswersMatchesTheWholeContract() throws Exception {
    var example=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/row-qualification/open-data.json")))
        .requiredAt("/cases/0");
    var expected=example.required("body");
    var answers=expected.required("rule");
    var columns=answers.required("columns");
    var criterion=answers.requiredAt("/person/rowCriteria/0");
    var settings=new OpenDataSettings(SETTINGS.personRoots(),SETTINGS.organizationRoots(),SETTINGS.addressRoots(),
        SETTINGS.publicBaseUrl(),Map.of("dati","Ufficio"),Map.of("ECON","Tema"),SETTINGS.frequencies(),
        SETTINGS.hvdCategories(),"dati",SETTINGS.license(),Map.of(),false);
    roots.put("urn:place","urn:company");
    var leaves=((ObjectNode)model.get("plan")).putArray("leaves");
    var header=((ObjectNode)model.at("/source/projection")).putArray("header");
    ((ObjectNode)model.at("/plan/nodes/0")).set("id",columns.get(2).get("node"));
    var open=new TreeSet<String>();
    for(var column:columns) {
      String field="c"+header.size(),iri=column.get("iri").asText();
      header.add(field);
      open.add(iri);
      var leaf=leaves.addObject().put("action","INCLUDE").put("field",field).put("reader","IDENTITY");
      boolean controlled=iri.equals(criterion.get("iri").asText());
      if(controlled) leaf.put("reader","VALUE_MAP_V1").put("valueMapRef","map");
      leaf.putObject("target").put("node",column.get("node").asText()).put("propertyIri",iri)
          .put("role",controlled?"CONCEPT":"PROPERTY");
    }
    var entries=((ObjectNode)model.at("/plan/valueMaps/0/definition")).putArray("entries");
    for(String code:List.of("albergo","casa"))
      entries.addObject().put("code",code).put("concept","https://voc.example/tipologie/"+code);
    visible.set("open",VisibilityWire.open(open,List.of("urn:link")));
    for(String field:List.of("name","title","description","office","columns","accepted","rows")) input.set(field,answers.get(field));
    input.put("theme","ECON").put("answer","SOME_ROWS").put("reason",answers.at("/person/reason").asText());
    input.set("criterion",new OpenDataRule.Key(criterion).json());
    input.putArray("out").add("https://voc.example/tipologie/casa");
    var proof=JSON.createObjectNode();
    for(var row:input.get("rows")) proof.set(row.get("id").asText(),row.get("valueHash"));
    var families=new OpenDataFamilies(model,settings,release,this::familyReply);
    var signals=input.get("accepted");
    var rule=new OpenDataRule(new VisibilityPlan(model,empty),visible,families,signals).build(input,signals,proof);
    var event=OpenDataWire.event(VisibilityWire.uuid(expected.get("eventId")),expected.get("tenant").asText(),
        expected.get("sourceId").asText(),example.at("/ack/state"),1,"PREPARE",rule,null,
        VisibilityWire.uuid(expected.get("decisionRef")),java.time.Instant.parse(expected.get("effectiveAt").asText()));
    assertArrayEquals(OpenDataWireTest.bytes(expected),OpenDataWireTest.bytes(event));
    assertEquals(example.get("bodyHash").asText(),hash(event));
  }

  @Test void rowChoicesSufficeEvenWhenUdpStillCountsTheSignals() {
    var evidence=JSON.createObjectNode();
    var draft=JSON.createObjectNode().put("status","READY").put("rows",60).put("toDecide",0);
    var signals=draft.putArray("signals");
    signals.add(key.deepCopy().put("signal","NAME_SHAPE").put("rows",60));
    for(int i=0;i<60;i++) {
      String id=UUID.randomUUID().toString(), digest="sha256:"+"a".repeat(64);
      evidence.put(id,digest);
      input.withArray("rows").addObject().put("id",id).put("valueHash",digest).put("publish",true);
    }
    var rule=form().build(input,signals,evidence);
    assertTrue(rule.required("accepted").isEmpty());
    assertTrue(OpenDataRule.ready(rule,draft));
    draft.put("toDecide",1).put("rows",59);
    assertTrue(OpenDataRule.ready(rule,draft));
    draft.put("rows",0);
    assertFalse(OpenDataRule.ready(rule,draft));
  }

  @Test void onlyCompleteNonemptyDraftsCanBeApproved() {
    var rule=build();
    var draft=JSON.createObjectNode().put("status","READY").put("rows",1);
    assertFalse(OpenDataRule.ready(rule,draft));
    var signals=draft.putArray("signals");
    for(String code:List.of("TAX_CODE","NEW_VALUE")) signals.add(key.deepCopy().put("signal",code));
    assertTrue(OpenDataRule.ready(rule,draft));
    for(String status:List.of("COMPUTING","REFUSED"))
      assertFalse(OpenDataRule.ready(rule,draft.put("status",status)));
    draft.put("status","READY");
    for(int rows:List.of(0,-1)) assertFalse(OpenDataRule.ready(rule,draft.put("rows",rows)));
    draft.remove("rows");
    assertFalse(OpenDataRule.ready(rule,draft));
  }

  @Test void locationRequiredFormulaOptionalAndTaxCannotBeAccepted() {
    roots.put("urn:item","urn:address");
    rejects();
    input.withArray("accepted").add(key.deepCopy().put("signal","LOCATION"));
    var rule=build();
    var draft=JSON.createObjectNode().put("status","READY").put("rows",1);
    draft.putArray("signals").add(key.deepCopy().put("signal","FORMULA"));
    assertTrue(OpenDataRule.ready(rule,draft));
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
