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
  @Test void checkingReturnsOnlyTheStaleCodeAndState() {
    var review=mock(ManagedOnboardingReviewService.class);
    var id=UUID.randomUUID();
    when(review.humanCard(any(),eq(id))).thenThrow(new DomainFailure(
        org.springframework.http.HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","private",
        Map.of("state","VERIFYING","card","obsolete")));
    var api=new ManagedOnboardingHumanApi(review,mock(TrustedActorResolver.class),null,null,new ObjectMapper());
    var reply=api.card(id,request("owner"));
    assertThat(reply.getStatusCode().value()).isEqualTo(412);
    assertThat(reply.getBody()).isEqualTo(Map.of("code","THS_REVIEW_STALE_CARD","state","VERIFYING"));
  }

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
    when(reader.titles(any(),any(),any())).thenReturn(mock(VocabularyTitles.class));
    when(reader.verify(any(),any(),any())).thenAnswer(call->{
      var shown=call.<ObjectNode>getArgument(0);
      if ("REGISTRY_UNAVAILABLE".equals(reason)) call.<ThsRetryAfter>getArgument(2).observe("3600");
      shown.put("termVerification","REGISTRY_UNAVAILABLE".equals(reason)?"UNAVAILABLE":"INCOMPLETE");
      shown.set("termVerificationIssues",mapper.valueToTree(issues));
      return false;
    });
    var api=new ManagedOnboardingHumanApi(review,mock(TrustedActorResolver.class),null,reader,mapper);
    var response=api.card(id,request("owner"));
    var shown=mapper.<JsonNode>valueToTree(response.getBody());
    if ("REGISTRY_UNAVAILABLE".equals(reason)) {
      assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("3600");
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

  /** The names of the official lists help the reader. They never take part in the verification or in the decision. */
  @Test void theCardNamesTheOfficialListsWithoutDependingOnThem() throws Exception {
    var review=mock(ManagedOnboardingReviewService.class);
    var id=UUID.randomUUID();
    var mapper=new ObjectMapper();
    var card=mapper.createObjectNode().put("challenge_id",id.toString()).put("configuration_hash","sha256:"+"a".repeat(64))
        .put("lockVersion",4).put("status","CREATED").put("csvPractice",true);
    var config=card.putObject("configuration");
    var mapping=config.putObject("semanticMapping");
    mapping.putArray("targetClasses").addObject().put("classIri","urn:fixture:Class");
    mapping.putArray("propertyMappings");
    var pin=config.putArray("semanticReferenceBindings").addObject().put("revisionId",UUID.randomUUID().toString())
        .put("semanticId","urn:fixture:Class").put("semanticVersion","1").put("publicationSetId","set");
    var required=pin.deepCopy().put("status","ACTIVE").put("artifactType","CLASS");
    required.putObject("label").put("it","Classe");

    var lists=new LinkedHashMap<String,String>();
    var published=new HashMap<String,ObjectNode>();
    var options=card.putObject("meaningReview").put("settled",true).putArray("columns").addObject().putArray("options");
    for (int i=0;i<70;i++) {
      var iri="urn:fixture:list:"+i;
      lists.put(iri,UUID.randomUUID().toString());
      options.addObject().put("vocabulary",iri);
      var term=mapper.createObjectNode().put("revisionId",lists.get(iri)).put("semanticId",iri).put("artifactType","VOCABULARY");
      term.putObject("label").put("it","Elenco "+i);
      published.put(lists.get(iri),term);
    }
    options.addObject().putNull("vocabulary");
    options.addObject().put("vocabulary","urn:fixture:value-map");
    lists.put("urn:fixture:not-offered",UUID.randomUUID().toString());
    card.set("vocabularyRevisions",mapper.valueToTree(lists));
    published.remove(lists.get("urn:fixture:list:1"));
    published.get(lists.get("urn:fixture:list:2")).put("artifactType","CLASS");
    published.get(lists.get("urn:fixture:list:3")).put("semanticId","urn:fixture:list:4");
    ((ObjectNode)published.get(lists.get("urn:fixture:list:5")).get("label")).put("it"," \u200b\n ");
    ((ObjectNode)published.get(lists.get("urn:fixture:list:6")).get("label")).remove("it");
    ((ObjectNode)published.get(lists.get("urn:fixture:list:7")).get("label")).put("it"," Elenco\n\u202edei  <b>generi</b> ");
    ((ObjectNode)published.get(lists.get("urn:fixture:list:8")).get("label")).put("it","\ud83c\udf33".repeat(300));

    when(review.humanCard(any(),any())).thenAnswer(call->mapper.convertValue(card,
        new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
    var asked=Collections.synchronizedList(new ArrayList<List<String>>());
    var failure=new java.util.concurrent.atomic.AtomicInteger();
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(task->{
      var thread=new Thread(task);
      thread.setDaemon(true);
      return thread;
    }));
    server.createContext("/api/trusted-human/v1/semantic-published-terms",exchange->{
      assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer fixture");
      var ids=List.of(exchange.getRequestURI().getQuery().substring("revisionIds=".length()).split(","));
      var found=new ArrayList<JsonNode>();
      boolean names=!ids.contains(pin.get("revisionId").asText());
      if (names) asked.add(ids);
      else found.add(required);
      for (var one:ids) if (published.containsKey(one)) found.add(published.get(one));
      var missing=ids.stream().filter(one->names && !published.containsKey(one)).toList();
      var bytes=mapper.writeValueAsBytes(Map.of("terms",found,"missing",missing));
      if (names && failure.get()==1) {
        // The answer begins and never ends.
        exchange.sendResponseHeaders(200,0);
        exchange.getResponseBody().write('{');
        exchange.getResponseBody().flush();
        return;
      }
      exchange.sendResponseHeaders(names && failure.get()!=0?failure.get():200,bytes.length);
      try(var out=exchange.getResponseBody()){out.write(bytes);}
    });
    server.start();
    try {
      var api=new ManagedOnboardingHumanApi(review,mock(TrustedActorResolver.class),null,
          new ReviewTermsReader(mapper,"http://127.0.0.1:"+server.getAddress().getPort()),mapper);
      var shown=mapper.<JsonNode>valueToTree(api.card(id,request("owner")).getBody());
      var titles=shown.at("/meaningReview/vocabularyTitles");
      assertThat(titles.path("urn:fixture:list:0").asText()).isEqualTo("Elenco 0");
      assertThat(titles.path("urn:fixture:list:69").asText()).isEqualTo("Elenco 69");
      for (int i:List.of(1,2,3,5,6)) assertThat(titles.has("urn:fixture:list:"+i)).as("list "+i).isFalse();
      assertThat(titles.path("urn:fixture:list:4").asText()).isEqualTo("Elenco 4");
      assertThat(titles.path("urn:fixture:list:7").asText()).isEqualTo("Elenco dei <b>generi</b>");
      assertThat(titles.path("urn:fixture:list:8").asText()).isEqualTo("\ud83c\udf33".repeat(200)+"…");
      assertThat(titles.size()).isEqualTo(65);
      assertThat(asked).extracting(List::size).containsExactly(64,6);
      assertThat(shown.has("vocabularyRevisions")).isFalse();
      assertThat(shown.path("termVerification").asText()).isEqualTo("COMPLETE");
      assertThat(shown.path("verifiedTerms").size()).isEqualTo(1);
      var proof=shown.path("termReviewFingerprint").asText();
      assertThat(proof).matches("sha256:[a-f0-9]{64}");

      for (int problem:List.of(503,403,1)) {
        failure.set(problem);
        long start=System.nanoTime();
        var plain=mapper.<JsonNode>valueToTree(api.card(id,request("owner")).getBody());
        assertThat(java.time.Duration.ofNanos(System.nanoTime()-start)).isLessThan(java.time.Duration.ofSeconds(4));
        assertThat(plain.at("/meaningReview/vocabularyTitles").size()).isZero();
        assertThat(plain.has("vocabularyRevisions")).isFalse();
        assertThat(plain.path("termVerification").asText()).isEqualTo("COMPLETE");
        assertThat(plain.path("termReviewFingerprint").asText()).isEqualTo(proof);
      }
      asked.clear();
      var decision=mapper.convertValue(Map.of("configurationHash",card.get("configuration_hash").asText(),"expectedVersion",4,
          "termReviewFingerprint",proof),ManagedOnboardingReviewService.Decision.class);
      api.action(id,"confirm",decision,request("owner"));
      verify(review).humanAction(any(),eq(id),eq("confirm"),eq(decision),any());
      assertThat(asked).isEmpty();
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
