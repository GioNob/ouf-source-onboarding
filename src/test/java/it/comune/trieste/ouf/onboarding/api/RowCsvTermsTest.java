package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.application.RowCsvTerms;
import it.comune.trieste.ouf.onboarding.application.RowCsvSemanticFixture;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class RowCsvTermsTest {
  @Test void discoveryReadsOnlyVerifiedBilingualLabelsWithoutChangingTheReview() throws Exception {
    var model=vector.at("/rounds/0/callback/model");
    var selection=new RowCsvTerms(model,vector.get("pin"));
    var card=json.createObjectNode().put("csvPractice",true);
    card.set("configuration",selection.configuration(vector.withObject("/terms")));
    var registry=json.createObjectNode();
    registry.putArray("missing");
    var terms=registry.putArray("terms");
    var word=UUID.randomUUID().toString().substring(0,8).replaceAll("[0-9]","z");
    for(var binding:card.at("/configuration/semanticReferenceBindings")) {
      var term=binding.<ObjectNode>deepCopy().put("status","ACTIVE");
      term.putObject("label").put("it",word).put("en",word+"x").put("fr",word+"y");
      term.putObject("description").put("it",word+"z");
      terms.add(term);
    }
    var original=new PublishedReviewTerms(card);
    original.read(registry,original.batches().getFirst());
    assertThat(original.attachTo(card)).isTrue();
    var bytes=json.writeValueAsBytes(card);
    var labels=new TreeSet<String>();
    var enabled=new PublishedReviewTerms(card,labels);
    enabled.read(registry,enabled.batches().getFirst());
    assertThat(enabled.attachTo(card)).isTrue();
    assertThat(json.writeValueAsBytes(card)).isEqualTo(bytes);
    assertThat(labels).containsExactly(word,word+"x");
  }

  @Test void verifiedVocabularyDoesNotBlockTheThsCard() throws Exception {
    var fixture=new RowCsvSemanticFixture();
    var messages=fixture.messages(true,true);
    var model=(ObjectNode)messages.attest().get("model");
    var pin=json.createObjectNode().put("practiceRef",messages.scope().practiceRef().toString());
    pin.set("generation",messages.attest().get("generation"));
    pin.set("catalog",model.get("catalog"));
    var card=json.createObjectNode().put("csvPractice",true);
    card.set("rowModel",model);
    card.set("configuration",fixture.configuration(model,pin));
    var verifier=new PublishedReviewTerms(card);
    var registry=json.createObjectNode();
    registry.putArray("missing");
    var terms=registry.putArray("terms");
    for (var binding:card.at("/configuration/semanticReferenceBindings")) {
      var active=(ObjectNode)binding.deepCopy();
      active.put("status","ACTIVE").putObject("label").put("it","Termine");
      terms.add(active);
    }
    verifier.read(registry,verifier.batches().getFirst());
    assertThat(verifier.attachTo(card)).isTrue();
    assertThat(card.get("verifiedTerms").has(model.at("/plan/leaves/1/target/propertyIri").asText())).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"PROPERTY","RELATIONSHIP"})
  void intermediateKindSurvivesThsAndCannotReplaceTerminal(String kind) {
    var model=vector.at("/rounds/0/callback/model");
    var plan=(ObjectNode)model.get("plan");
    plan.withArray("nodes").addObject().putArray("path").addObject()
        .put("propertyIri","urn:link").set("classIri",plan.at("/roots/record"));
    var selection=new RowCsvTerms(model,vector.get("pin"));
    var reply=selection.request();
    var iris=reply.get("terms");
    var terms=reply.putArray("terms");
    for (var iri:iris) {
      var type=iri.asText().equals("urn:link")?kind:
          (iri.equals(plan.at("/roots/record"))||iri.equals(plan.at("/roots/dataset")))?"CLASS":"PROPERTY";
      terms.addObject().put("semanticId",iri.asText()).put("semanticVersion","1.0.0").put("artifactType",type)
          .put("revisionId",UUID.randomUUID().toString()).set("publicationSetId",vector.at("/pin/catalog/publicationSetId"));
    }
    var card=json.createObjectNode().put("csvPractice",true);
    card.set("rowModel",model);
    card.set("configuration",selection.configuration(reply));
    var registry=json.createObjectNode();
    registry.putArray("missing");
    var active=registry.putArray("terms");
    terms.forEach(ref->active.add(((ObjectNode)ref).deepCopy().put("status","ACTIVE")));
    active.forEach(ref->((ObjectNode)ref).putObject("label").put("it","Termine"));
    var property=(ObjectNode)active.findParents("semanticId").stream()
        .filter(term->"PROPERTY".equals(term.path("artifactType").asText())).findFirst().orElseThrow();
    property.put("datatype","http://www.w3.org/2001/XMLSchema#integer")
        .putObject("unit").put("label","metri").put("iri","urn:unita:m");
    var verifier=new PublishedReviewTerms(card);
    verifier.read(registry,verifier.batches().getFirst());
    assertThat(verifier.attachTo(card)).isTrue();
    assertThat(card.at("/verifiedTerms/urn:link/artifactType").asText()).isEqualTo(kind);
    var details=card.path("verifiedTerms").path(property.get("semanticId").asText());
    assertThat(details.path("datatype").textValue()).isEqualTo("http://www.w3.org/2001/XMLSchema#integer");
    assertThat(details.path("unit")).isEqualTo(json.createObjectNode().put("label","metri").put("iri","urn:unita:m"));
    assertThat(card.path("verifiedTerms").path(plan.at("/roots/record").asText()).has("unit")).isFalse();
    for (var term:active) if ("urn:link".equals(term.get("semanticId").asText()))
      ((ObjectNode)term).put("artifactType",kind.equals("PROPERTY")?"RELATIONSHIP":"PROPERTY");
    var changed=new PublishedReviewTerms(card);
    changed.read(registry,changed.batches().getFirst());
    assertThat(changed.attachTo(card)).isFalse();
    for (var term:terms) if (term.get("semanticId").equals(plan.at("/leaves/0/target/propertyIri")))
      ((ObjectNode)term).put("artifactType","RELATIONSHIP");
    assertThatThrownBy(()->selection.configuration(reply)).hasMessage("ROW_TERM");
  }
  private final ObjectMapper json=new ObjectMapper();
  private final ObjectNode vector;
  RowCsvTermsTest() throws Exception {
    vector=(ObjectNode)json.readTree(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
  }

  @Test void exactReleaseFeedsExistingHumanVerifier() {
    var pin=vector.get("pin");
    var model=vector.at("/rounds/0/callback/model");
    var selection=new RowCsvTerms(model,pin);
    var request=selection.request();
    var expected=json.createObjectNode();
    expected.set("catalog",pin.get("catalog"));
    expected.set("generation",pin.get("generation"));
    var kinds=new TreeMap<String,String>();
    model.at("/plan/roots").forEach(iri->kinds.put(iri.asText(),"CLASS"));
    model.at("/plan/leaves").forEach(l->kinds.put(l.at("/target/propertyIri").asText(),"PROPERTY"));
    expected.set("terms",json.valueToTree(kinds.keySet()));
    assertThat(request).isEqualTo(expected);
    var response=expected.deepCopy();
    var refs=response.putArray("terms");
    kinds.forEach((iri,kind)->refs.addObject().put("semanticId",iri).put("semanticVersion","1.0.0")
        .put("revisionId",UUID.randomUUID().toString()).put("artifactType",kind)
        .set("publicationSetId",pin.at("/catalog/publicationSetId")));
    var card=json.createObjectNode();
    card.set("configuration",selection.configuration(response));
    var verifier=new PublishedReviewTerms(card);
    assertThat(verifier.batches()).hasSize(1);
    assertThat(verifier.attachTo(card)).isFalse();
    var registry=json.createObjectNode();
    registry.putArray("missing");
    var active=registry.putArray("terms");
    refs.forEach(ref->active.add(((ObjectNode)ref).deepCopy().put("status","ACTIVE")));
    active.forEach(ref->((ObjectNode)ref).putObject("label").put("it","Termine verificato"));
    var property=java.util.stream.StreamSupport.stream(active.spliterator(),false).filter(t->"PROPERTY".equals(t.path("artifactType").asText())).findFirst().orElseThrow();
    ((ObjectNode)property).put("datatype","http://www.w3.org/2001/XMLSchema#integer").putObject("unit").put("label","posti");
    verifier.read(registry,verifier.batches().getFirst());
    assertThat(verifier.attachTo(card)).isTrue();
    var detail=card.get("verifiedTerms").get(property.get("semanticId").asText());
    assertThat(detail.at("/unit/label").asText()).isEqualTo("posti");
    assertThat(detail.get("revisionId")).isEqualTo(property.get("revisionId"));
    ((ObjectNode)property).put("vocabularyRef","urn:test:list");
    var incoherent=new PublishedReviewTerms(card);
    incoherent.read(registry,incoherent.batches().getFirst());
    assertThat(incoherent.attachTo(card)).isFalse();
    for (String field:List.of("publicationSetId","semanticId","revisionId","artifactType","extra")) {
      var wrong=response.deepCopy();
      ((ObjectNode)wrong.at("/terms/0")).put(field,"foreign");
      assertThatThrownBy(()->selection.configuration(wrong)).isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(()->selection.configuration(response.deepCopy().put("generation","other"))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->selection.configuration(response.deepCopy().put("extra",1))).isInstanceOf(IllegalArgumentException.class);
    refs.remove(0);
    assertThatThrownBy(()->selection.configuration(response)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void onlySelectedPathsAreResolvedAndRequestsAreBounded() {
    var model=vector.at("/rounds/0/callback/model");
    var plan=(ObjectNode)model.get("plan");
    var nodes=plan.withArray("nodes");
    var path=nodes.addObject().putArray("path");
    path.addObject().put("classIri","urn:class").put("propertyIri","urn:link");
    var leaf=(ObjectNode)plan.at("/leaves/0");
    leaf.withArray("alternatives").addObject().putObject("target").put("propertyIri","urn:alternative");
    var request=new RowCsvTerms(model,vector.get("pin")).request();
    assertThat(request.get("terms").toString()).contains("urn:class","urn:link").doesNotContain("urn:alternative");
    for (int i=request.get("terms").size();i<512;i++)
      path.addObject().put("classIri","urn:class").put("propertyIri","urn:property:"+i);
    assertThat(new RowCsvTerms(model,vector.get("pin")).request().get("terms").size()).isEqualTo(512);
    path.addObject().put("classIri","urn:class").put("propertyIri","urn:too-many");
    assertThatThrownBy(()->new RowCsvTerms(model,vector.get("pin"))).hasMessage("ROW_TERMS_LIMIT");
  }
}
