package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;

class RowCsvMeaningsTest {
  private static CsvMeaningHistory.Plan plan(ObjectNode offers,ObjectNode basis) {
    var refs=JSON.createObjectNode().put(offers.get("rowClassRef").asText(),"CLASS:1");
    for(var col:offers.get("columns")) for(var option:col.get("options"))
      for(var id:CsvMeaningCatalog.references(option)) refs.put(id,"PROPERTY:1");
    return new CsvMeaningHistory.Plan(offers,basis,1,refs);
  }

  private static void publish(ObjectNode review,CsvMeaningHistory.Plan current,CsvMeaningHistory.Plan previous,
                              JsonNode choices,List<Integer> open) {
    RowCsvMeanings.published(review,current,previous.basis(),previous,choices,open);
  }

  @Test void changedRevisionCannotSuggestPublicAccess() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var old=plan(offers(basis),basis);
    var now=plan(offers(basis),basis);
    var id=old.offers().at("/columns/1/options/0/leaf/target/propertyIri").asText();
    now.references().put(id,"PROPERTY:2");
    var review=RowCsvMeanings.review(basis,now.offers(),JSON.createArrayNode(),false,JSON.createObjectNode());
    publish(review,now,old,command(old.offers()).get("columns"),List.of(1));
    assertThat(review.at("/columns/1").has("published")).isFalse();
    assertThat(review.at("/columns/1/wasPublic").asBoolean()).isTrue();
    assertThat(review.at("/columns/0").has("published")).isTrue();
    old.references().remove(id);
    now.references().remove(id);
    var missing=RowCsvMeanings.review(basis,now.offers(),JSON.createArrayNode(),false,JSON.createObjectNode());
    publish(missing,now,old,command(old.offers()).get("columns"),List.of(1));
    assertThat(missing.at("/columns/1").has("published")).isFalse();
    assertThat(missing.at("/columns/1").has("previousLabel")).isTrue();
  }

  @Test void reopeningFollowsThePropertyEvenUnderAnotherHeading() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var old=plan(offers(basis),basis);
    var review=RowCsvMeanings.review(basis,old.offers(),JSON.createArrayNode(),false,JSON.createObjectNode());
    review.withObject("/columns/1").put("title","Altro");
    publish(review,old,old,command(old.offers()).get("columns"),List.of());
    assertThat(review.at("/columns/1/options/0/requiresReopening").asBoolean()).isTrue();
    assertThat(review.at("/columns/1").has("published")).isFalse();
  }
  @Test void identicalSelectionsIgnoreReceiptsButRespectEveryColumnDecision() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var old=offers(basis);
    var choices=command(old).get("columns");
    var now=old.deepCopy();
    now.withObject("/columns/1/options/0").put("optionId",hash(choices));
    var selected=command(now).get("columns");
    var previous=plan(old,basis);
    var current=plan(now,basis);
    assertThat(RowCsvMeanings.sameSelection(previous,choices,List.of(),current,selected)).isTrue();
    assertThat(RowCsvMeanings.sameSelection(previous,choices,List.of(1),current,selected)).isFalse();
    for (var section:List.of("/plan/leaves/1/target","/plan/groups/0","/plan/leaves/1")) {
      var changed=basis.deepCopy();
      var part=changed.withObject(section);
      if (section.endsWith("target")) part.put("propertyIri","urn:test:other");
      else if (section.endsWith("0")) part.putArray("key");
      else part.put("valueMapRef","urn:test:other");
      assertThat(RowCsvMeanings.sameSelection(previous,choices,List.of(),current.revision(changed),selected)).isFalse();
    }
    now.withObject("/columns/1/options/0").put("label","Nuovo nome");
    assertThat(RowCsvMeanings.sameSelection(previous,choices,List.of(),current,selected)).isFalse();
  }

  @Test void publishedChoicesRequireSameHeaderPathAndReaderAndCurrentVisibility() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var old=offers(basis);
    var choices=command(old).get("columns");
    ((ObjectNode)choices.get(1)).put("open",true).put("checked",true);
    var now=old.deepCopy();
    var review=RowCsvMeanings.review(basis,now,JSON.createArrayNode(),false,JSON.createObjectNode());
    publish(review,plan(now,basis),plan(old,basis),choices,List.of());
    assertThat(review.at("/columns/0/published/action").asText()).isEqualTo("KEEP");
    assertThat(review.requiredAt("/columns/1/published/open").booleanValue()).isFalse();
    assertThat(review.at("/columns/1/published").has("checked")).isFalse();
    publish(review,plan(now,basis),plan(old,basis),choices,List.of(1));
    assertThat(review.requiredAt("/columns/1/published/open").booleanValue()).isTrue();
    var linked=old.deepCopy();
    linked.withArray("/columns/1/options").removeAll().add(addPath(option(basis.at("/plan/leaves/1")),basis));
    var different=RowCsvMeanings.review(basis,linked,JSON.createArrayNode(),false,JSON.createObjectNode());
    publish(different,plan(linked,basis),plan(old,basis),choices,List.of(1));
    assertThat(different.at("/columns/1/previousLabel").asText()).isEqualTo("A");
    now.withObject("/columns/1/options/0/leaf").put("reader","BOOLEAN_IT_V1");
    var changed=RowCsvMeanings.review(basis,now,JSON.createArrayNode(),false,JSON.createObjectNode());
    changed.withObject("/columns/0").put("title","Nuova");
    publish(changed,plan(now,basis),plan(old,basis),choices,List.of(1));
    assertThat(changed.at("/columns/0").has("published")).isFalse();
    assertThat(changed.at("/columns/1/previousLabel").asText()).isEqualTo("A");
    assertThat(changed.at("/columns/1").has("published")).isFalse();
    assertThat(changed.at("/columns/1/wasPublic").asBoolean()).isTrue();
  }
  @Test void missingRecordPropertyIsNotAConflictBetweenColumns() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var reason="CSV_RECORD_PROPERTY_REQUIRED";
    assertThat(RowCsvMeanings.rejected(basis,basis,reason).properties())
        .containsEntry("conflicts",List.of(List.of())).containsEntry("conflictReasons",List.of(reason));
    var offers=offers(basis);
    offers.withArray("/columns/1/options").add(addPath(option(basis.at("/plan/leaves/1")),basis));
    var review=RowCsvMeanings.review(basis,offers,JSON.createArrayNode(),false,JSON.createObjectNode());
    assertThat(review.at("/columns/1/options/0/describesRecord").asBoolean()).isTrue();
    assertThat(review.at("/columns/1/options/1/describesRecord").asBoolean()).isFalse();
  }

  @Test void noKeyCanBeConfirmedWhenItsOnlyOptionDisappeared() throws Exception {
    var offers=offers(new RowCsvAccessTest().basis);
    var choices=command(offers).get("columns");
    var current=offers.deepCopy();
    current.withArray("/columns/0/options").removeAll();
    assertThat(RowCsvMeanings.carry(current,choices,offers).size()).isOne();
    assertThatThrownBy(()->RowCsvMeanings.compose(new RowCsvAccessTest().basis,current,choices,JSON.createObjectNode()))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->{
          assertThat(e.code()).isEqualTo(RowCsvMeanings.SELECTION);
          assertThat(e.properties()).containsEntry("conflicts",List.of(List.of(0)));
        });
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"unchanged","link","missing","vocabulary","outage","wrongRelease"})
  void onlyAnActiveRevisionCanPreserveAnAlternative(String change) throws Exception {
    var fixture=new RowCsvAccessTest();
    var basis=fixture.basis;
    var offers=offers(basis);
    var path=addPath(option(basis.at("/plan/leaves/1")),basis);
    var vocabulary=option(basis.at("/plan/leaves/1"));
    vocabulary.withObject("/leaf/codelist/target").put("schemeIri","urn:scheme");
    offers.withArray("/columns/1/options").add(path).add(sign(vocabulary));
    var chosen=command(offers).withArray("columns");
    ((ObjectNode)chosen.get(1)).set("optionId",path.get("optionId"));
    var release=new RowSemantic.Release(basis.get("catalog"),fixture.vector.at("/pin/generation"));
    var next=new RowSemantic.Release(release.catalog().<ObjectNode>deepCopy().put("publicationSetId",UUID.randomUUID().toString()),
        JSON.getNodeFactory().textNode("next"));
    var known=RowModel.index(fixture.vector.at("/terms/terms"),"semanticId");
    for (var id:List.of("urn:link","urn:scheme"))
      known.put(id,JSON.createObjectNode().put("semanticId",id).put("semanticVersion","1")
          .put("artifactType",id.endsWith("link")?"RELATIONSHIP":"VOCABULARY").put("revisionId",UUID.randomUUID().toString()));
    java.util.function.Function<ObjectNode,ObjectNode> resolve=request->{
      var reply=request.deepCopy();
      var terms=reply.putArray("terms");
      for (var id:request.get("terms")) {
        var term=known.get(id.asText()).<ObjectNode>deepCopy();
        term.set("publicationSetId",request.at("/catalog/publicationSetId"));
        if (next.generation().equals(request.get("generation"))) {
          if ("outage".equals(change)) throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
          if ("wrongRelease".equals(change)) reply.set("generation",release.generation());
          if ("missing".equals(change) && id.asText().equals("urn:link"))
            return JSON.createObjectNode().put("code",RowSemantic.TERM_NOT_IN_RELEASE);
          if ("link".equals(change) && id.asText().equals("urn:link") ||
              "vocabulary".equals(change) && id.asText().equals("urn:scheme")) term.put("revisionId",UUID.randomUUID().toString());
        }
        terms.add(term);
      }
      return reply;
    };
    var before=CsvMeaningCatalog.capture(offers,release,resolve);
    var original=offers.deepCopy();
    if (Set.of("outage","wrongRelease").contains(change)) {
      assertThatThrownBy(()->CsvMeaningCatalog.refresh(offers,before,next,resolve))
          .isInstanceOf("outage".equals(change)?SourceApiFetchPort.Failure.class:IllegalArgumentException.class);
      assertThat(offers).isEqualTo(original);
      return;
    }
    var updated=CsvMeaningCatalog.refresh(offers,before,next,resolve);
    boolean lost=Set.of("link","missing").contains(change);
    assertThat(updated.at("/columns/1/options").size()).isEqualTo("unchanged".equals(change)?3:2);
    assertThat(RowCsvMeanings.carry(updated,chosen,offers).size()).isEqualTo(lost?1:2);
    var model=RowCsvMeanings.compose(basis,offers,chosen,JSON.createObjectNode());
    var revised=RowCsvMeanings.provisional(model,updated,3);
    assertThat(revised.at("/plan/nodes").size()).isEqualTo(lost?0:1);
    assertThat(revised.at("/plan/leaves/1/action").asText()).isEqualTo(lost?"EXCLUDE":"INCLUDE");
    assertThat(offers).isEqualTo(original);
    assertThat(RowCsvMeanings.compose(revised,updated,command(updated).get("columns"),JSON.createObjectNode())
        .at("/plan/leaves/1")).isEqualTo(basis.at("/plan/leaves/1"));
  }

  static ObjectNode option(JsonNode leaf) {
    var part=JSON.createObjectNode();
    part.set("leaf",leaf.deepCopy());
    part.putArray("nodes");
    part.putArray("evidence");
    var id=hash(part);
    part.put("optionId",id).put("label","A").put("definition","B");
    part.putArray("path");
    part.putArray("reasons");
    return part;
  }

  static ObjectNode offers(ObjectNode basis) {
    var result=JSON.createObjectNode().put("contract","ouf.csv-meaning-offers.v1").put("ruleVersion","1")
        .put("publicationSetId",basis.at("/catalog/publicationSetId").asText())
        .put("rowClassRef",basis.at("/plan/roots/record").asText());
    var columns=result.putArray("columns");
    for (var leaf:basis.at("/plan/leaves")) {
      int i=columns.size();
      columns.addObject().put("ordinal",i).put("use",
          StreamSupport.stream(basis.at("/plan/groups/0/key").spliterator(),false).anyMatch(leaf.get("field")::equals)?"KEY":"VALUE").put("state","READY")
          .put("complete",true).putArray("options").add(option(leaf));
    }
    return result;
  }

  static ObjectNode command(ObjectNode offers) {
    var body=JSON.createObjectNode().put("contract","ouf.csv-meaning-selection.v1")
        .put("configurationHash",hash(offers)).put("expectedVersion",1)
        .put("commandKey",UUID.randomUUID().toString()).put("complete",true);
    var columns=body.putArray("columns");
    for (var col:offers.path("columns")) {
      var choice=columns.addObject().put("ordinal",col.path("ordinal").intValue()).put("open",false).put("checked",false);
      if ("KEY".equals(col.path("use").asText())) choice.put("action","KEEP");
      else choice.put("action","SELECT").set("optionId",col.at("/options/0/optionId"));
    }
    return body;
  }

  @Test void explicitConfirmationDoesNotCreateRevision() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    RowCsvMeanings.validate(basis,offers);
    assertThat(RowCsvMeanings.compose(basis,offers,command(offers).get("columns"),JSON.createObjectNode())).isEqualTo(basis);
  }

  static ObjectNode addPath(ObjectNode part,JsonNode base) {
    var linked=(ObjectNode)base.deepCopy();
    RowCsvAccessTest.link(linked);
    var node=linked.withObject("/plan/nodes/0");
    var step=node.at("/path/0");
    var path=JSON.createArrayNode();
    path.addArray().add(step.get("propertyIri")).add(step.get("classIri"));
    var id="n-"+hash(path).substring(7,31);
    part.withArray("nodes").add(node.put("id",id));
    part.withObject("/leaf/target").put("node",id);
    return sign(part);
  }

  static ObjectNode sign(ObjectNode part) {
    return part.put("optionId",hash(part.deepCopy().retain("leaf","nodes","evidence")));
  }

  static RowCsvMeanings.Command parseChoice(ObjectNode body) {
    return RowCsvMeanings.parseCommand(canonical(body).getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"direct","path","shared","integer","date","vocabulary","exclude","open"})
  void composeSelectedParts(String example) throws Exception {
    var basis=new RowCsvAccessTest().basis;
    if ("shared".equals(example)) {
      var third=basis.withObject("/plan/leaves/1").deepCopy().put("field","third");
      third.withObject("/target").put("propertyIri","urn:property:third");
      basis.withArray("/plan/leaves").add(third);
      basis.withArray("/source/projection/header").add("third");
    }
    var offers=offers(basis);
    var part=option(basis.at("/plan/leaves/1"));
    var leaf=part.withObject("/leaf");
    leaf.withObject("/target").put("propertyIri","urn:property:other");
    RowCsvReaderProofs owner=null;
    switch (example) {
      case "path","shared" -> {
        addPath(part,basis);
        if ("shared".equals(example)) addPath(offers.withObject("/columns/2/options/0"),basis);
      }
      case "integer","date" -> {
        boolean integer="integer".equals(example);
        var csv="sigla,titolo\nA,"+(integer?"42":"2026-01-02")+"\n";
        owner=RowCsv.prove("fixture",basis.at("/source/unitProfileRef"),"1",",",
            csv.getBytes(java.nio.charset.StandardCharsets.UTF_8),RowCsvReaderProofs.V1);
        basis.set("source",CodelistChatProjection.source(owner.source()));
        RowCsvReaderBinding.references(basis);
        leaf.put("reader",integer?"INTEGER_V1":"DATE_ISO_V1");
        leaf.putArray("evidenceRefs").add("file").add(RowCsvReaderBinding.MARKER).add("assessment-1").add("reader-1");
        var proofs=part.withArray("evidence");
        for (String id:List.of(RowCsvReaderBinding.MARKER,"assessment-1","reader-1"))
          proofs.addObject().put("kind","DECLARED").put("id",id).put("detail",hash(leaf)).put("ref",switch(id) {
            case RowCsvReaderBinding.MARKER -> RowCsvReaderProofs.V1;
            case "reader-1" -> "http://www.w3.org/2001/XMLSchema#"+(integer?"integer":"date");
            default -> "urn:assessment";
          });
        RowCsvReaderBinding.references(part);
      }
      case "vocabulary" -> {
        var proposal=CodelistCsvV2Test.proposal(CodelistCsvV2Test.vector("11-observed").at("/published/rule"));
        proposal.put("contract",CodelistCsvV2.PROPOSAL3).set("field",leaf.get("field"));
        proposal.withObject("/fields/0").set("field",leaf.get("field"));
        for (var key:List.of("node","propertyIri")) proposal.withObject("/target").set(key,leaf.path("target").get(key));
        leaf.put("reader","VALUE_MAP_V2").set("codelist",proposal);
        leaf.withObject("/target").put("role","CONCEPT");
      }
    }
    offers.withArray("/columns/1/options").add(sign(part));
    if ("shared".equals(example)) {
      var third=offers.withArray("/columns/2/options");
      third.insert(0,option(basis.at("/plan/leaves/2")));
    }
    var input=command(offers);
    var choice=input.withObject("/columns/1");
    choice.set("optionId",part.get("optionId"));
    if ("exclude".equals(example)) choice.put("action","EXCLUDE").remove("optionId");
    if ("open".equals(example)) choice.put("open",true);
    if ("shared".equals(example)) input.withObject("/columns/2").set("optionId",offers.at("/columns/2/options/1/optionId"));
    var before=hash(basis);
    var original=hash(offers);
    RowCsvMeanings.validate(basis,offers,owner);
    var choices=parseChoice(input).columns();
    var next=RowCsvMeanings.compose(basis,offers,choices,JSON.createObjectNode());
    assertThat(hash(basis)).isEqualTo(before);
    assertThat(hash(offers)).isEqualTo(original);
    assertThat(next.path("revision").intValue()).isEqualTo(2);
    assertThat(next.at("/plan/leaves/0")).isEqualTo(basis.at("/plan/leaves/0"));
    assertThat(next.at("/plan/groups")).isEqualTo(basis.at("/plan/groups"));
    assertThat(next.at("/plan/nodes").size()).isEqualTo(part.get("nodes").size());
    if ("exclude".equals(example)) {
      assertThat(next.at("/plan/leaves/1/action").textValue()).isEqualTo("EXCLUDE");
      RowSchema.csvPlan(next,false);
    } else if ("open".equals(example)) {
      assertThat(next.at("/plan/leaves/1/dataAccessLabel").textValue()).isEqualTo("OPEN");
      var warning=JSON.createObjectNode().put(leaf.get("field").asText(),"!");
      assertThatThrownBy(()->RowCsvMeanings.compose(basis,offers,choices,warning)).hasMessage(RowCsvAccess.PERSONAL);
      ((ObjectNode)choices.get(1)).put("checked",true);
      assertThat(RowCsvMeanings.compose(basis,offers,choices,warning)).isEqualTo(next);
    } else assertThat(next.at("/plan/leaves/1")).isEqualTo(leaf);
    for (var proof:part.get("evidence")) assertThat(next.get("evidence")).contains(proof);
  }

  @Test void noPreselectionAndNoPlanFragmentsOnCard() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    var empty=JSON.createArrayNode();
    var review=RowCsvMeanings.review(basis,offers,empty,false,JSON.createObjectNode());
    assertThat(review.at("/columns/1/choice").isNull()).isTrue();
    assertThat(review.path("confirmed").asInt()).isZero();
    assertThat(review.path("settled").asBoolean()).isFalse();
    for (var key:List.of("leaf","nodes","evidence")) assertThat(review.findValues(key)).isEmpty();
    var updated=offers.deepCopy();
    updated.withObject("/columns/1/options/0/leaf").put("reason","Altro significato.");
    sign(updated.withObject("/columns/1/options/0"));
    assertThat(RowCsvMeanings.carry(updated,command(offers).get("columns"),offers).size()).isOne();
  }

  @Test void theCardSaysWhichLinksLeadToAnotherRow() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    var part=addPath(offers.withObject("/columns/1/options/0"),basis);
    for (boolean row:List.of(false,true)) {
      if (row) part.withObject("/nodes/0/path/0").put("recordGroup","all");
      var review=RowCsvMeanings.review(basis,offers,JSON.createArrayNode(),false,JSON.createObjectNode());
      RowCsvMeanings.places(review,offers);
      var step=JSON.createObjectNode().put("propertyIri","urn:link");
      step.putArray("key");
      if (row) step.put("recordGroup","all");
      assertThat(review.at("/nodes/0/path")).isEqualTo(JSON.createArrayNode().add(step));
    }
  }

  @Test void onlyTheProposalAlreadyComparedCarriesItsCounts() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var field=basis.at("/plan/leaves/1/field").asText();
    basis.withObject("/plan/leaves/1/codelist/target").put("node","record").put("schemeIri","urn:a");
    var offers=offers(basis);
    var options=offers.withArray("/columns/1/options");
    for (var target:List.of(List.of("other","urn:a"),List.of("record","urn:b"))) {
      var part=options.get(0).<ObjectNode>deepCopy();
      part.withObject("/leaf/codelist/target").put("node",target.get(0)).put("schemeIri",target.get(1));
      options.add(sign(part));
    }
    var summaries=JSON.createArrayNode();
    var summary=summaries.addObject().put("field",field).put("route","internal");
    for (var key:List.of("rows","distinct")) summary.putObject(key).put("total",3).put("positive",2);
    var verified=basis.deepCopy();
    verified.withObject("/plan/leaves/1").putObject("codelist").put("contract","ouf.codelist.rule.v3");
    var none=JSON.createArrayNode();
    var view=RowCsvMeanings.review(verified,offers,none,false,JSON.createObjectNode(),Map.of(),basis,summaries);
    assertThat(view.at("/columns/0/options/0").has("counts")).isFalse();
    for (int i:List.of(0,1))
      assertThat(view.at("/columns/1/options/"+i+"/counts")).isEqualTo(summary.deepCopy().retain("rows","distinct"));
    assertThat(view.at("/columns/1/options/2/counts").isNull()).isTrue();
    var waiting=RowCsvMeanings.review(verified,offers,none,false,JSON.createObjectNode(),Map.of(),basis,none);
    assertThat(waiting.at("/columns/1/options/0/counts").isNull()).isTrue();
  }

  // A new check of a column issues a new receipt. The person has already chosen that meaning.
  @Test void aChoiceSurvivesANewReceiptButNotAnotherMeaning() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var before=offers(basis);
    for (int i:List.of(0,1)) receipt(before,i,"first");
    var after=before.deepCopy();
    for (int i:List.of(0,1)) receipt(after,i,"second");
    var kept=RowCsvMeanings.carry(after,command(before).get("columns"),before);
    assertThat(kept).isEqualTo(command(after).get("columns"));
    assertThat(kept).isNotEqualTo(command(before).get("columns"));
    var option=(ObjectNode)after.at("/columns/1/options/0");
    option.withObject("/leaf/target").put("propertyIri","urn:other");
    sign(option);
    assertThat(RowCsvMeanings.carry(after,command(before).get("columns"),before)).hasSize(1);
  }

  private static void receipt(ObjectNode offers,int column,String ref) {
    var option=(ObjectNode)offers.at("/columns/"+column+"/options/0");
    option.putArray("evidence").addObject().put("id","assessment-"+column).put("kind","DECLARED").put("ref",ref).put("detail",ref);
    sign(option);
  }

  @Test void allCollidingOrdinalsAndMissingColumnsAreReturned() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    for (int i=2;i<4;i++) offers.withArray("columns").add(offers.withObject("/columns/1").deepCopy().put("ordinal",i));
    var columns=command(offers).withArray("columns");
    var warnings=JSON.createObjectNode();
    for (int i=2;i<4;i++) basis.withArray("/source/projection/header").add("other-"+i);
    assertThat(RowCsvMeanings.review(basis,offers,columns,false,warnings).get("conflicts")).isEqualTo(JSON.valueToTree(List.of(List.of(1,2,3))));
    columns.remove(0);
    assertThatThrownBy(()->RowCsvMeanings.compose(basis,offers,columns,warnings))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->{
          assertThat(e.code()).isEqualTo("CSV_MEANING_CONFLICT");
          assertThat(e.properties()).containsEntry("conflicts",List.of(List.of(1,2,3))).containsEntry("missing",Set.of(0));
        });
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"pin","row","duplicate","missing","order","size","policy","key","extra","label","chain"})
  void rejectsInvalidOffersBeforeSelection(String invalid) throws Exception {
    var base=new RowCsvAccessTest().basis;
    var offers=offers(base);
    var part=offers.withObject("/columns/1/options/0");
    switch (invalid) {
      case "pin" -> offers.put("publicationSetId",UUID.randomUUID().toString());
      case "row" -> offers.put("rowClassRef","urn:other");
      case "duplicate" -> offers.withArray("/columns/1/options").add(part.deepCopy());
      case "missing" -> offers.withArray("columns").remove(1);
      case "order" -> offers.withObject("/columns/0").put("ordinal",1);
      case "size" -> offers.put("ruleVersion","x".repeat(1048576));
      case "policy" -> {
        part.withObject("/leaf").put("dataAccessLabel","OPEN");
        sign(part);
      }
      case "key" -> offers.withObject("/columns/0").put("use","VALUE");
      case "extra" -> part.put("extra",true);
      case "label" -> part.put("label","x".repeat(91));
      case "chain" -> {
        var other=addPath(part.deepCopy(),base);
        other.withObject("/nodes/0").put("id","n-"+"a".repeat(24));
        offers.withArray("/columns/1/options").add(sign(other));
      }
    }
    assertThatThrownBy(()->RowCsvMeanings.validate(base,offers)).isInstanceOf(IllegalArgumentException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"dependency","reading","access","reader","condition","personal"})
  void everyColumnOfAnImpossibleCombinationIsNamed(String combination) throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var third=basis.withObject("/plan/leaves/1").deepCopy().put("field","third");
    var same=basis.at("/plan/leaves/1/target/propertyIri").asText();
    third.withObject("/target").put("propertyIri",Set.of("access","reader").contains(combination)?same:"urn:property:third");
    if (Set.of("dependency","reading").contains(combination)) third.putArray("dependsOn").add("titolo");
    if ("reader".equals(combination)) third.put("reader","TEXT_NFC_TRIM_V1");
    basis.withArray("/plan/leaves").add(third);
    basis.withArray("/source/projection/header").add("third");
    if ("condition".equals(combination)) basis.withArray("/plan/groups/0/when").addObject().put("field","titolo");
    var offers=offers(basis);
    if (Set.of("access","reader").contains(combination)) addPath(offers.withObject("/columns/2/options/0"),basis);
    var input=command(offers);
    var warnings=JSON.createObjectNode();
    switch (combination) {
      case "dependency","condition" -> input.withObject("/columns/1").put("action","EXCLUDE").remove("optionId");
      case "reading" -> input.withObject("/columns/2").put("open",true);
      case "access","personal" -> input.withObject("/columns/1").put("open",true);
    }
    if ("personal".equals(combination)) warnings.put("titolo","!");
    var choices=input.withArray("columns");
    List<List<Integer>> expected=Set.of("condition","personal").contains(combination)?List.of(List.of(1)):List.of(List.of(1,2));
    var reason=List.of(switch (combination) {
      case "dependency" -> "DEPENDENCY"; case "reading" -> "ACCESS_TOGETHER"; case "access" -> "ACCESS";
      case "reader" -> "RULE"; case "condition" -> "CONDITION"; default -> "PERSONAL"; });
    var before=hash(basis);
    assertThatThrownBy(()->RowCsvMeanings.compose(basis,offers,choices,warnings))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->{
          assertThat(e.status().value()).isEqualTo(422);
          assertThat(e.properties()).containsEntry("conflicts",expected).containsEntry("conflictReasons",reason);
        });
    if ("personal".equals(combination)) return;
    var saved=CsvMeaningHistory.saved(5,basis,offers,choices,warnings);
    assertThat(saved).containsEntry("conflicts",expected).containsEntry("conflictReasons",reason);
    var review=RowCsvMeanings.review(basis,offers,choices,false,warnings);
    assertThat(review.get("conflicts")).isEqualTo(JSON.valueToTree(expected));
    assertThat(review.get("conflictReasons")).isEqualTo(JSON.valueToTree(reason));
    assertThat(hash(basis)).isEqualTo(before);
    // A column not decided yet is no conflict.
    choices.remove(1);
    assertThat((List<?>)CsvMeaningHistory.saved(5,basis,offers,choices,warnings).get("conflicts")).isEmpty();
  }

  @Test void missingChoiceAndKeyExclusionCannotSettle() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    var columns=command(offers).withArray("columns");
    columns.remove(1);
    assertThatThrownBy(()->RowCsvMeanings.compose(basis,offers,columns,JSON.createObjectNode()))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->
            assertThat(e.properties()).containsEntry("missing",Set.of(1)));
    ((ObjectNode)columns.get(0)).put("action","EXCLUDE");
    assertThatThrownBy(()->RowCsvMeanings.compose(basis,offers,columns,JSON.createObjectNode())).hasMessage(RowCsvMeanings.SELECTION);
  }

  @Test void closedCommandsAndVerifiedContentIdentifiers() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    var cmd=command(offers);
    for (var invalid:List.of(cmd.deepCopy().put("extra",false),cmd.deepCopy().put("complete",1),
        cmd.deepCopy().put("expectedVersion",0))) assertThatThrownBy(()->parseChoice(invalid)).hasMessage(RowCsvMeanings.SELECTION);
    cmd.withObject("/columns/1").put("ordinal",0);
    assertThatThrownBy(()->parseChoice(cmd)).hasMessage(RowCsvMeanings.SELECTION);
    assertThatThrownBy(()->RowCsvMeanings.parseCommand(new byte[262145])).hasMessage(RowCsvMeanings.SELECTION);
    var part=addPath(option(basis.at("/plan/leaves/1")),basis);
    offers.withArray("/columns/1/options").add(part);
    var other=part.deepCopy();
    other.withObject("/nodes/0").put("reason","Other");
    offers.withArray("/columns/1/options").add(sign(other));
    assertThatThrownBy(()->RowCsvMeanings.validate(basis,offers)).hasMessage(RowCsvMeanings.INVALID);
    offers.withArray("/columns/1/options").remove(2);
    part.withObject("/leaf").put("reason","Other");
    assertThatThrownBy(()->RowCsvMeanings.validate(basis,offers)).hasMessage(RowCsvMeanings.INVALID);
  }
}
