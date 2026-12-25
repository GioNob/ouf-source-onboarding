package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RowModelContractTest {
  static final Path CONTRACT = Path.of("contracts","ouf.row-model.v1");
  static ObjectNode fixture(String name) throws IOException {
    return parse(Files.readAllBytes(CONTRACT.resolve(name+".json")));
  }
  static ObjectNode example(String name) throws IOException { return fixture("esempi/"+name); }

  @Test void aLongPathIsReadLikeAShortOne() {
    var node=JSON.createObjectNode().put("id","detail").put("parent","record").put("portion","").put("reason","x");
    node.putArray("evidenceRefs").add("e");
    node.putArray("path").addObject();
    for (String path:List.of("/"+"a".repeat(200_000),"/a~1b".repeat(50_000),"/".repeat(200_000))) {
      // The path is accepted: the only thing left to refuse is the empty step.
      assertThatThrownBy(()->RowSchema.V2.part("node",node.put("portion",path)))
          .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("$.path[0]");
      assertThatThrownBy(()->RowSchema.V2.part("node",node.put("portion",path+"~2")))
          .isInstanceOf(IllegalArgumentException.class).hasMessage("$.portion pattern");
    }
  }

  @Test void thePathGrammarOfTheContractIsUnchanged() throws IOException {
    var schema=parse(Files.readAllBytes(Path.of("contracts/ouf.row-model.v2/ouf.row-model.v2.schema.json")));
    String grammar=schema.at("/$defs/node/properties/portion/pattern").textValue();
    var published=java.util.regex.Pattern.compile(grammar);
    var used=RowSchema.compile(grammar);
    var texts=new ArrayList<>(List.of(""));
    for (int start=0,length=1;length<=6;length++) {
      int end=texts.size();
      for (int i=start;i<end;i++) for (char c:"/~02a\n".toCharArray()) texts.add(texts.get(i)+c);
      start=end;
    }
    assertThat(texts).hasSizeGreaterThan(50_000)
        .allMatch(text->published.matcher(text).find()==used.matcher(text).find());
  }

  @Test void allExamplesIncludingExactNegativeReasons() throws IOException {
    var manifest = fixture("catalogo");
    var reasons = example("motivi");
    int valid = 0, invalid = 0;
    try (var files = Files.list(CONTRACT.resolve("esempi"))) {
      for (Path f : files.toList()) {
        String name = f.getFileName().toString();
        if (name.equals("motivi.json")) continue;
        var model = parse(Files.readAllBytes(f));
        if (name.startsWith("no-")) {
          var reason = reasons.required(name);
          String message = reason.has("code") ? reason.get("code").asText()
              : reason.get("path").asText()+" "+reason.get("keyword").asText();
          assertThatThrownBy(() -> RowModel.validate(model,manifest)).as(name)
              .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
          invalid++;
        } else {
          RowModel.validate(model,manifest);
          assertThat(model).isEqualTo(fixture("casi-riferimento/"+name.replace(".json","")).get("model"));
          valid++;
        }
      }
    }
    assertThat(valid).isEqualTo(6);
    assertThat(invalid).isEqualTo(9);
  }

  @ParameterizedTest
  @ValueSource(strings={"array","array-errore","prima","rettifica","attesa","csv","csv-errore","esclusione"})
  void reproduceOwnerProjectionAndFrozenDecisions(String name) throws Exception {
    var vector = fixture("casi-riferimento/"+name);
    RowSchema.definition("referenceCase",vector);
    var model = vector.get("model");
    var expected = vector.get("expected");
    var input = vector.get("input");
    var source = model.get("source");
    if (input.has("api")) {
      var api = input.get("api");
      var raw = JSON.createObjectNode();
      raw.set("document",api.get("documento"));
      raw.set("operation",api.get("operazione"));
      raw.set("typeName",api.get("tipo"));
      raw.set("version",api.get("versione"));
      raw.set("key",api.get("chiave"));
      var actual = SourceApiSchemaV2.project(source.get("schemaVersion").asText(),raw);
      assertThat(actual.projection()).isEqualTo(source.get("projection"));
      assertThat(actual.schemaHash()).isEqualTo(source.get("schemaHash").asText());
      assertThat(actual.columns()).hasSize(expected.get("mapping").size());
      assertThat(source.has("observed")).isFalse();
      assertThat(expected.get("triples").size()).isZero();
    }
    RowModel.validate(model,fixture("catalogo"));
    if (model.get("plan").has("change")) RowModel.checkChange(model,example("prima"));
    var errors = JSON.createArrayNode();
    var deferred = JSON.createArrayNode();
    for (var rule : model.at("/result/rules")) {
      if (rule.has("counterexample")) errors.add(rule.get("counterexample"));
      if (rule.has("obligation")) deferred.add(rule.get("obligation"));
    }
    assertThat(errors).isEqualTo(expected.get("errors"));
    var obligations = JSON.createArrayNode();
    for (var item : expected.get("obligations")) obligations.add(item.get("controllo"));
    assertThat(deferred).isEqualTo(obligations);
    assertThat(model.at("/result/status")).isEqualTo(expected.has("export") ? expected.get("export") : expected.get("verification"));
    for (var leaf : model.at("/plan/leaves")) {
      var target = expected.get("mapping").required(leaf.get("field").asText());
      assertThat(leaf.get("dataAccessLabel")).isEqualTo(target.get("dataAccessLabel"));
      assertThat(leaf.get("verdict")).isEqualTo(target.get("verdetto"));
      assertThat(leaf.at("/target/propertyIri").textValue()).isEqualTo(target.get("iri").textValue());
      var path = new ArrayList<JsonNode>();
      String owner = leaf.at("/target/node").asText();
      while (true) {
        JsonNode node = null;
        for (var n : model.at("/plan/nodes")) if (n.get("id").asText().equals(owner)) node = n;
        if (node == null) break;
        for (int i=node.get("path").size()-1;i>=0;i--) path.addFirst(node.get("path").get(i));
        owner = node.get("parent").asText();
      }
      assertThat(path).hasSize(target.get("percorso").size());
      for (int i=0;i<path.size();i++) {
        var step = target.get("percorso").get(i);
        assertThat(path.get(i).get("classIri")).isEqualTo(step.get("classe"));
        assertThat(path.get(i).get("propertyIri")).isEqualTo(step.get("proprieta"));
        assertThat(path.get(i).get("direction").asText().equals("INVERSE")).isEqualTo(step.get("inverso").asBoolean());
      }
    }
  }

  @Test void frozenOneTwoThreeRequiresANewSemanticCandidateAndPreservesHistory() throws IOException {
    var manifest=fixture("catalogo");
    var first=example("prima");
    var second=example("rettifica");
    var third=example("attesa");
    var projected=RowReview.project(null,first.get("source"),JSON.createObjectNode());
    var verified=RowReview.submit(projected,first,manifest);
    assertThatThrownBy(() -> RowReview.decide(verified,"confirm","",UUID.randomUUID())).hasMessage("ROW_CANDIDATE_REQUIRED");
    assertThat(RowDraft.reading(first,0)).isEqualTo("sha256:67df39338d3d5888e67e3fee988ed3773d92a4d4c69fe6e5b51acb792c6cd3b5");
    verified.putObject("proposal").put("index",RowDraft.choice(first,RowDraft.reading(first,0)));
    var open=RowReview.decide(verified,"changes",second.at("/plan/change/answer").asText(),UUID.randomUUID());
    assertThat(open.at("/pending/plan/change/recheck")).isEqualTo(second.at("/plan/change/recheck"));
    assertThat(open.at("/pending/plan/change/previousBasisHash")).isEqualTo(first.at("/result/binding/basisHash"));
    assertThatThrownBy(() -> RowReview.decide(open,"confirm","",UUID.randomUUID())).hasMessage("ROW_NOT_PENDING");
    // Frozen evidence uses synthetic refs. Replay that exact historical basis for the contract comparison.
    open.set("pending",RowDraft.basis(second));
    var corrected=RowReview.submit(open,second,manifest);
    corrected.set("catalog",second.get("catalog"));
    corrected.putObject("proposal").put("index",-1).set("basisHash",second.at("/result/binding/basisHash"));
    corrected.set("pending",RowDraft.basis(third));
    assertThatThrownBy(() -> RowReview.submit(corrected,third,manifest)).hasMessage("THS_REQUIRED");
    var candidate=third.deepCopy();
    ((ObjectNode)candidate.get("result")).put("status","VERIFICATO_SU_SCHEMA").remove("approval");
    var card=RowReview.submit(corrected,candidate,manifest);
    assertThat(card.get("model")).isEqualTo(second);
    var waiting=RowReview.decide(card,"confirm","",UUID.randomUUID());
    assertThat(waiting.path("state").asText()).isEqualTo("ATTESA_LOTTO");
    assertThat(waiting.at("/model/revision").asInt()).isEqualTo(3);
    assertThat(waiting.at("/model/result/binding")).isEqualTo(third.at("/result/binding"));
    assertThat(waiting.at("/model/result/approval/basisHash")).isEqualTo(third.at("/result/approval/basisHash"))
        .isNotEqualTo(second.at("/result/binding/basisHash"));
    assertThat(waiting.at("/model/result/rules")).isEqualTo(second.at("/result/rules"));
    var reopened=RowReview.decide(waiting,"changes","Verificare il significato",UUID.randomUUID());
    assertThat(reopened.at("/model/result/approval").isMissingNode()).isTrue();
    assertThat(waiting.at("/model/result/approval").isObject()).isTrue();
    var invalid=RowReview.invalidate(waiting);
    assertThat(invalid.has("model")).isFalse();
    assertThatThrownBy(() -> RowReview.submit(invalid,first,manifest)).hasMessage("SOURCE_DRIFT");
  }

  @Test void missingObligationDependencyAndRestrictedBaselineAreBlocked() throws Exception {
    var manifest = fixture("catalogo");
    var model = example("prima");
    var initial = RowReview.project(null,model.get("source"),JSON.createObjectNode());
    var bad = model.deepCopy();
    ((com.fasterxml.jackson.databind.node.ArrayNode)bad.at("/result/rules")).remove(1);
    assertThatThrownBy(() -> RowReview.submit(initial,bad,manifest)).hasMessage("LOT_OBLIGATIONS");
    ((ObjectNode)model.at("/plan/leaves/0")).put("dataAccessLabel","PERSONAL");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    assertThatThrownBy(() -> RowReview.submit(initial,model,manifest)).hasMessage("ACCESS_POLICY_REQUIRED");
    var revised = example("rettifica");
    ((com.fasterxml.jackson.databind.node.ArrayNode)revised.at("/plan/change/recheck")).remove(1);
    assertThatThrownBy(() -> RowModel.checkChange(revised,example("prima"))).hasMessage("RECHECK_DEPENDENCIES");
  }

  @Test void canonicalVectorsAndWireRejections() {
    var v = parse("{\"z\":[1,true,null],\"è\":\"<&>\"}".getBytes(StandardCharsets.UTF_8));
    assertThat(hash(v)).isEqualTo("sha256:cb1027a6388d9102fac977f5c41bae20c0272c273b3b3c48bfb4c271a69e54fd");
    assertThat(canonical(JSON.createObjectNode().put("\ue000",1).put("😀","\n\u001f")))
        .isEqualTo("{\"😀\":\"\\n\\u001f\",\"\ue000\":1}");
    for (String invalid : List.of("{\"a\":1,\"a\":2}","{\"a\":1.0}","{\"a\":9007199254740992}",
        "{\"a\":\"\\ud800\"}","{\"\\udfff\":0}","{} {}"))
      assertThatThrownBy(() -> parse(invalid.getBytes(StandardCharsets.UTF_8))).isInstanceOf(IllegalArgumentException.class);
  }
}
