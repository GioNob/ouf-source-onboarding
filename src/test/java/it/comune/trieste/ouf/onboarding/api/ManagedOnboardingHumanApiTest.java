package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TrustedPrincipal;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.InetSocketAddress;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

class ManagedOnboardingHumanApiTest {
  @ParameterizedTest
  @ValueSource(strings={"NOT_PUBLISHED","VERSION_MISMATCH","REGISTRY_UNAVAILABLE"})
  void incompleteCsvProjectionUpdatesTheOwnersReviewStatus(String reason) {
    var review=mock(ManagedOnboardingReviewService.class);
    var reader=mock(ReviewTermsReader.class);
    var id=UUID.randomUUID();
    var mapper=new ObjectMapper();
    var card=mapper.createObjectNode().put("challenge_id",id.toString()).put("csvPractice",true)
        .put("lockVersion",4).put("status","CREATED");
    card.putObject("configuration");
    when(review.humanCard(any(),eq(id))).thenReturn(mapper.convertValue(card,
        new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
    var issues=Map.of("urn:fixture:Class",reason);
    when(review.setCsvReviewTermWait(any(),eq(id),eq(4L),eq(issues)))
        .thenReturn(Map.of("humanReviewPending",false,"termVerificationWaiting",true));
    when(reader.verify(any(),any())).thenAnswer(call->{
      var shown=call.<ObjectNode>getArgument(0);
      shown.put("termVerification","REGISTRY_UNAVAILABLE".equals(reason)?"UNAVAILABLE":"INCOMPLETE");
      shown.set("termVerificationIssues",mapper.valueToTree(issues));
      return false;
    });
    var api=new ManagedOnboardingHumanApi(review,mock(TrustedActorResolver.class),null,reader,mapper);
    var shown=mapper.<JsonNode>valueToTree(api.card(id,request("owner")).getBody());
    if ("REGISTRY_UNAVAILABLE".equals(reason)) {
      verify(review).setCsvReviewTermWait(any(),eq(id),eq(4L),eq(issues));
      verify(review,never()).blockCsvReviewTerms(any(),any(),anyLong(),any());
      assertThat(shown.path("status").asText()).isEqualTo("CREATED");
      assertThat(shown.path("progress").path("humanReviewPending").isBoolean()).isTrue();
      assertThat(shown.path("progress").path("humanReviewPending").asBoolean()).isFalse();
    } else {
      verify(review).blockCsvReviewTerms(any(),eq(id),eq(4L),eq(issues));
      assertThat(shown.path("status").asText()).isEqualTo("INVALIDATED");
    }
  }

  @Test void ownerRequiresTheProofForTheSamePersonCardVersionAndCurrentDisplay() throws Exception {
    var review=mock(ManagedOnboardingReviewService.class);
    var id=UUID.randomUUID();
    var another=UUID.randomUUID();
    var mapper=new ObjectMapper();
    var card=mapper.createObjectNode().put("challenge_id",id.toString()).put("configuration_hash","sha256:"+"a".repeat(64))
        .put("lockVersion",4).put("status","CREATED");
    var revision=UUID.randomUUID().toString();
    var iri="urn:fixture:Class";
    var config=card.putObject("configuration");
    var mapping=config.putObject("semanticMapping");
    mapping.putArray("targetClasses").addObject().put("classIri",iri);
    mapping.putArray("propertyMappings");
    var pin=config.putArray("semanticReferenceBindings").addObject().put("revisionId",revision)
        .put("semanticId",iri).put("semanticVersion","1").put("publicationSetId","set");
    var term=pin.deepCopy().put("status","ACTIVE").put("artifactType","CLASS");
    term.putObject("label").put("it","Classe");
    when(review.humanCard(any(),any())).thenAnswer(call->{
      var current=card.deepCopy().put("challenge_id",call.getArgument(1).toString());
      return mapper.convertValue(current,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
    });
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/api/trusted-human/v1/semantic-published-terms",exchange->{
      var bytes=mapper.writeValueAsBytes(Map.of("terms",List.of(term),"missing",List.of()));
      exchange.sendResponseHeaders(200,bytes.length);
      try(var out=exchange.getResponseBody()){out.write(bytes);}
    });
    server.start();
    try {
      var terms=new ReviewTermsReader(mapper,"http://127.0.0.1:"+server.getAddress().getPort());
      var api=new ManagedOnboardingHumanApi(review,mock(TrustedActorResolver.class),null,terms,mapper);
      var owner=request("owner");
      String hash=card.path("configuration_hash").textValue();
      var noProof=new ManagedOnboardingReviewService.Decision(hash,4);
      assertThatThrownBy(()->api.action(id,"confirm",noProof,owner)).isInstanceOfSatisfying(DomainFailure.class,
          failure->assertThat(failure.code()).isEqualTo("THS_REVIEW_STALE_CARD"));
      var shown=mapper.<JsonNode>valueToTree(api.card(id,owner).getBody());
      var proof=shown.path("termReviewFingerprint").asText();
      assertThat(proof).matches("sha256:[a-f0-9]{64}");
      var decision=mapper.convertValue(Map.of("configurationHash",hash,"expectedVersion",4,"termReviewFingerprint",proof),
          ManagedOnboardingReviewService.Decision.class);
      assertThatThrownBy(()->api.action(id,"confirm",decision,request("other"))).isInstanceOf(DomainFailure.class);
      assertThatThrownBy(()->api.action(another,"confirm",decision,owner)).isInstanceOf(DomainFailure.class);
      card.put("lockVersion",5);
      assertThatThrownBy(()->api.action(id,"confirm",decision,owner)).isInstanceOf(DomainFailure.class);
      card.put("lockVersion",4);
      config.put("selection","changed");
      assertThatThrownBy(()->api.action(id,"confirm",decision,owner)).isInstanceOf(DomainFailure.class);
      config.remove("selection");
      ((ObjectNode)term.get("label")).put("it","Classe aggiornata");
      assertThatThrownBy(()->api.action(id,"confirm",decision,owner)).isInstanceOf(DomainFailure.class);
      verify(review,never()).humanAction(any(),any(),any(),any(),any());
      ((ObjectNode)term.get("label")).put("it","Classe");
      api.action(id,"confirm",decision,owner);
      verify(review).humanAction(any(),eq(id),eq("confirm"),eq(decision),any());
      ((ObjectNode)term.get("label")).remove("it");
      assertThatThrownBy(()->api.action(id,"confirm",noProof,owner)).isInstanceOfSatisfying(DomainFailure.class,failure->{
        assertThat(failure.code()).isEqualTo("THS_REVIEW_TERMS_UNVERIFIED");
        assertThat(failure.properties()).containsEntry("termVerificationIssues",Map.of(iri,"ITALIAN_LABEL_MISSING"));
      });
      card.put("csvPractice",true);
      shown=mapper.valueToTree(api.card(id,owner).getBody());
      assertThat(shown.path("termVerificationIssues").path(iri).asText()).isEqualTo("ITALIAN_LABEL_MISSING");
      assertThat(shown.has("termReviewFingerprint")).isFalse();
      verify(review).blockCsvReviewTerms(any(),eq(id),eq(4L),eq(Map.of(iri,"ITALIAN_LABEL_MISSING")));
    } finally { server.stop(0); }
  }

  private static MockHttpServletRequest request(String subject) {
    var request=new MockHttpServletRequest();
    request.addHeader("Authorization","Bearer fixture");
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(new PrincipalContext(
        subject,"tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of())));
    return request;
  }
}
