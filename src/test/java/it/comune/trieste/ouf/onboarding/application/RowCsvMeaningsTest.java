package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;

class RowCsvMeaningsTest {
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
      columns.addObject().put("ordinal",i).put("use",i==0?"KEY":"VALUE").put("state","READY")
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
    switch (example) {
      case "path","shared" -> {
        addPath(part,basis);
        if ("shared".equals(example)) addPath(offers.withObject("/columns/2/options/0"),basis);
      }
      case "integer","date" -> {
        boolean integer="integer".equals(example);
        leaf.put("reader",integer?RowCsvReaderProofs.INTEGER:RowCsvReaderProofs.DATE);
        leaf.putArray("evidenceRefs").add("file").add(RowCsvReaderBinding.MARKER).add("assessment-1").add("reader-1");
        var proofs=part.withArray("evidence");
        for (String id:List.of(RowCsvReaderBinding.MARKER,"assessment-1","reader-1"))
          proofs.addObject().put("kind","DECLARED").put("id",id).put("detail",hash(leaf)).put("ref",switch(id) {
            case RowCsvReaderBinding.MARKER -> RowCsvReaderProofs.CONTRACT;
            case "reader-1" -> "http://www.w3.org/2001/XMLSchema#"+(integer?"integer":"date");
            default -> "urn:assessment";
          });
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
    RowCsvMeanings.validate(basis,offers);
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
    updated.withObject("/columns/1/options/0").put("optionId",hash(empty));
    assertThat(RowCsvMeanings.carry(updated,command(offers).get("columns"),offers).size()).isOne();
  }

  @Test void allCollidingOrdinalsAndMissingColumnsAreReturned() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    for (int i=2;i<4;i++) offers.withArray("columns").add(offers.withObject("/columns/1").deepCopy().put("ordinal",i));
    var columns=command(offers).withArray("columns");
    var warnings=JSON.createObjectNode();
    assertThat(RowCsvMeanings.conflicts(offers,columns,warnings)).isEqualTo(List.of(List.of(1,2,3)));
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

  @Test void missingChoiceAndKeyExclusionCannotSettle() throws Exception {
    var basis=new RowCsvAccessTest().basis;
    var offers=offers(basis);
    var columns=command(offers).withArray("columns");
    columns.remove(1);
    assertThatThrownBy(()->RowCsvMeanings.compose(basis,offers,columns,JSON.createObjectNode()))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->
            assertThat(e.properties()).containsEntry("missing",Set.of(1)));
    ((ObjectNode)columns.get(0)).put("action","EXCLUDE");
    assertThatThrownBy(()->RowCsvMeanings.conflicts(offers,columns,JSON.createObjectNode())).hasMessage(RowCsvMeanings.SELECTION);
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
