package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TrustedPrincipal;
import it.comune.trieste.ouf.onboarding.application.ReviewCardFixture;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.InetSocketAddress;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.*;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.csrf.*;
import org.springframework.web.server.ResponseStatusException;

class WorkflowThsApiTest {
  @Test void verifyingDoesNotForwardObsoleteCardOrOutcome() {
    var mapper=new ObjectMapper();
    var failure=mapper.createObjectNode().put("state","VERIFYING").put("card","obsolete")
        .put("replacementChallengeId",UUID.randomUUID().toString());
    var reply=WorkflowThsApi.staleCard(failure,new DefaultCsrfToken("X-CSRF","csrf","fixture"));
    assertThat(reply.getStatusCode().value()).isEqualTo(412);
    assertThat(reply.getBody()).isEqualTo(Map.of("code","THS_REVIEW_STALE_CARD","state","VERIFYING",
        "csrfHeader","X-CSRF","csrfToken","fixture"));
  }

  private static final String CORRELATION="10000000-0000-4000-8000-000000000123";

  private WorkflowThsApi adapter(ReviewCardFixture fixture,OAuth2AuthorizedClientService clients,
      AtomicReference<MockHttpServletResponse> received) throws Exception {
    var mapper=new ObjectMapper();
    var owner=new ManagedOnboardingHumanApi(fixture.review,mock(TrustedActorResolver.class),null,new ReviewTermsReader(mapper,""),mapper);
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(owner)
        .addFilters(new CorrelationFilter()).setControllerAdvice(new ProblemHandler()).build();
    var api=new WorkflowThsApi(clients,new ObjectMapper(),"https://gateway.invalid");
    var http=mock(HttpClient.class);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"http",http);
    // Pass the actual owner response through the adapter without a socket.
    when(http.send(any(),any())).thenAnswer(call->{
      var path=call.<HttpRequest>getArgument(0).uri().getPath();
      var get=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
          .header("X-Correlation-ID",CORRELATION)
          .requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(fixture.actor));
      var result=mvc.perform(get).andReturn().getResponse();
      received.set(result);
      var subscriber=call.<HttpResponse.BodyHandler<Void>>getArgument(1).apply(mock(HttpResponse.ResponseInfo.class));
      subscriber.onSubscribe(mock(java.util.concurrent.Flow.Subscription.class));
      subscriber.onNext(List.of(java.nio.ByteBuffer.wrap(result.getContentAsByteArray())));
      subscriber.onComplete();
      var headers=new HashMap<String,List<String>>();
      result.getHeaderNames().forEach(name->headers.put(name,result.getHeaders(name)));
      var reply=mock(HttpResponse.class);
      when(reply.statusCode()).thenReturn(result.getStatus());
      when(reply.headers()).thenReturn(HttpHeaders.of(headers,(name,value)->true));
      return reply;
    });
    return api;
  }

  @ParameterizedTest
  @CsvSource({"csv,temporary","historical,temporary","csv,permanent","historical,permanent"})
  void reviewCardFailure(String route,String kind) throws Exception {
    var fixture=new ReviewCardFixture();
    boolean csv=route.equals("csv"), temporary=kind.equals("temporary");
    var id=csv?fixture.csvId:fixture.historicalId;
    fixture.failBoth(temporary
        ?new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","waiting",Map.of("retryable",true))
        :new DataIntegrityViolationException("internal detail"));
    var received=new AtomicReference<MockHttpServletResponse>();
    var clients=mock(OAuth2AuthorizedClientService.class);
    var api=adapter(fixture,clients,received);
    try {
      var request=session(clients);
      if (csv && temporary) {
        var translated=api.card("onboarding",id,request);
        assertThat(translated.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(translated.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(translated.getBody()).isNull();
      } else {
        assertThatThrownBy(()->api.card("onboarding",id,request)).isInstanceOfSatisfying(ResponseStatusException.class,e->{
          assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
          assertThat(e.getReason()).isEqualTo("THS_WORKFLOW_OWNER_UNAVAILABLE");
        });
      }
      var owner=received.get();
      assertThat(owner.getHeader("X-Correlation-ID")).isEqualTo(CORRELATION);
      assertThat(owner.getHeader("Retry-After")).isEqualTo(csv && temporary?"5":null);
      if (csv) {
        assertThat(owner.getStatus()).isEqualTo(temporary?503:500);
        assertThat(owner.getContentAsByteArray()).isEmpty();
      } else {
        assertThat(owner.getStatus()).isEqualTo(503);
        assertThat(owner.getContentType()).isEqualTo("application/problem+json");
        // Wire bodies from the pre-128-b controller (2f7803c), including property order.
        String problem=temporary
            ?"""
             {"detail":"waiting","instance":"%s","status":503,"title":"ONB_API_SOURCE_UNAVAILABLE","type":"urn:ouf:onboarding:error:onb-api-source-unavailable","retryable":true,"code":"ONB_API_SOURCE_UNAVAILABLE","correlationId":"%s"}"""
            :"""
             {"detail":"The onboarding persistence operation failed","instance":"%s","status":503,"title":"ONB_PERSISTENCE_FAILURE","code":"ONB_PERSISTENCE_FAILURE","correlationId":"%s"}""";
        var path="/api/trusted-human/v1/approval-challenges/"+id+"/review";
        assertThat(owner.getContentAsByteArray()).isEqualTo(problem.formatted(path,CORRELATION).getBytes(StandardCharsets.UTF_8));
      }
    } finally { SecurityContextHolder.clearContext(); }
  }

  @Test void csvCardRecovery() throws Exception {
    var fixture=new ReviewCardFixture();
    var id=fixture.csvId;
    var clients=mock(OAuth2AuthorizedClientService.class);
    var api=adapter(fixture,clients,new AtomicReference<>());
    fixture.csvCard()
        .thenThrow(new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","private",
            Map.of("state","VERIFYING","card","obsolete")))
        .thenThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","waiting",
            Map.of("retryable",true,"retryAfter",180L)))
        .thenThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","waiting",
            Map.of("retryable",true)))
        .thenReturn(Map.of("challenge_id",id.toString(),"csvPractice",true))
        .thenThrow(new DomainFailure(HttpStatus.FORBIDDEN,"ROW_DENIED","denied"))
        .thenThrow(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_FETCH_PAUSED","paused",
            Map.of("retryable",false)));
    try {
      var request=session(clients);
      var checking=api.card("onboarding",id,request);
      assertThat(checking.getStatusCode().value()).isEqualTo(412);
      assertThat(checking.getBody()).isEqualTo(Map.of("code","THS_REVIEW_STALE_CARD","state","VERIFYING",
          "csrfHeader","X-CSRF-TOKEN","csrfToken","csrf-test"));
      for (String delay:List.of("180","5")) {
        var waiting=api.card("onboarding",id,request);
        assertThat(waiting.getStatusCode().value()).isEqualTo(503);
        assertThat(waiting.getHeaders().getFirst("Retry-After")).isEqualTo(delay);
      }
      var restored=api.card("onboarding",id,request);
      assertThat(restored.getStatusCode().value()).isEqualTo(200);
      assertThat(new ObjectMapper().valueToTree(restored.getBody()).at("/card/challenge_id").asText()).isEqualTo(id.toString());
      var denied=api.card("onboarding",id,request);
      assertThat(denied.getStatusCode().value()).isEqualTo(403);
      assertThat(denied.getHeaders().getFirst("Retry-After")).isNull();
      assertThatThrownBy(()->api.card("onboarding",id,request)).isInstanceOfSatisfying(
          ResponseStatusException.class,e->assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
    } finally { SecurityContextHolder.clearContext(); }
  }

  @Test void task51e06WideTermVerificationRequiresAllBatches(){
    var card=new ObjectMapper().createObjectNode();
    var configuration=card.putObject("configuration");
    var mapping=configuration.putObject("semanticMapping");
    var props=mapping.putArray("propertyMappings");
    var pins=configuration.putArray("semanticReferenceBindings");
    var terms=new LinkedHashMap<String,ObjectNode>();
    for(int i=0;i<1025;i++){
      String iri="urn:fixture:term:"+i,revision=UUID.randomUUID().toString();
      if(i==0)mapping.putArray("targetClasses").addObject().put("classIri",iri);
      else props.addObject().put("targetPropertyIri",iri);
      var pin=pins.addObject().put("semanticId",iri).put("semanticVersion","1")
          .put("revisionId",revision).put("publicationSetId","set");
      var term=pin.deepCopy().put("status","ACTIVE").put("artifactType",i==0?"CLASS":"PROPERTY");
      term.putObject("label").put("it","Termine "+i);
      terms.put(revision,term);
    }
    var lookup=new PublishedReviewTerms(card);
    var batches=lookup.batches();
    assertThat(batches).hasSize(17).allSatisfy(batch->assertThat(batch).hasSizeBetween(1,64));
    assertThat(batches.stream().flatMap(List::stream).toList()).containsExactlyElementsOf(terms.keySet());
    for(var batch:batches.subList(0,16)){
      // Even a response containing terms from a later batch can only verify the requested revisions.
      var registry=card.objectNode();registry.putArray("missing");registry.putArray("terms").addAll(terms.values());
      lookup.read(registry,batch);
    }
    assertThat(lookup.attachTo(card)).isFalse();
    assertThat(card.path("verifiedTerms").size()).isEqualTo(1024);
    var last=batches.getLast();var registry=card.objectNode();
    registry.putArray("missing");registry.putArray("terms").add(terms.get(last.getFirst()));
    lookup.read(registry,last);
    assertThat(lookup.attachTo(card)).isTrue();
  }

  @Test void ownerRoutingAndFrozenHashAreBoundWithoutExposingBearerOrRetryingDecision()throws Exception{
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    var posts=new AtomicInteger();var path=new AtomicReference<String>();var body=new AtomicReference<String>();
    var bearer=new AtomicReference<String>();var key=new AtomicReference<String>();
    String hash="a".repeat(64);UUID id=UUID.randomUUID();
    server.createContext("/api/trusted-human/v1/",exchange->{
      path.set(exchange.getRequestURI().getPath());bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
      key.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
      if("POST".equals(exchange.getRequestMethod())){posts.incrementAndGet();body.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));}
      String card="{\"challenge_id\":\""+id+"\",\"target_content_hash\":\""+hash+"\",\"status\":\"OPEN\"}";
      if(path.get().endsWith("/review"))card="{\"challenge_id\":\""+id+"\",\"configuration_hash\":\"sha256:"+hash+"\",\"lockVersion\":2,"
          +"\"termReviewFingerprint\":\"sha256:"+hash+"\","
          +"\"configuration\":{\"semanticReferenceBindings\":[],\"semanticMapping\":{\"targetClasses\":[],\"propertyMappings\":[]}}}";
      byte[] out=card.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,out.length);
      try(var stream=exchange.getResponseBody()){stream.write(out);}
    });server.start();
    try{
      var clients=mock(OAuth2AuthorizedClientService.class);var request=session(clients);
      var json=new ObjectMapper();var api=new WorkflowThsApi(clients,json,"http://127.0.0.1:"+server.getAddress().getPort());
      assertThat(api.card("semantic",id,request).getBody().toString()).contains("csrf-test",hash).doesNotContain("private-human-token");
      assertThat(bearer.get()).isEqualTo("Bearer private-human-token");assertThat(posts).hasValue(0);
      assertThatThrownBy(()->api.action("semantic",id,"decision",json.writeValueAsBytes(Map.of("decision","APPROVED","expectedContentHash","b".repeat(64))),request)).hasMessageContaining("THS_REVIEW_STALE_CARD");
      assertThat(posts).hasValue(0);
      api.action("semantic",id,"decision",json.writeValueAsBytes(Map.of("decision","APPROVED","expectedContentHash",hash)),request);
      assertThat(posts).hasValue(1);assertThat(path.get()).endsWith("/semantic-approval-challenges/"+id+"/decision");
      assertThat(json.readTree(body.get())).isEqualTo(json.readTree("{\"decision\":\"APPROVED\"}"));
      api.action("semantic",id,"publish",json.writeValueAsBytes(Map.of("approvalDecisionId",id.toString(),"contentHash",hash)),request);
      assertThat(key.get()).isEqualTo("ths-semantic-publish:"+id);assertThat(posts).hasValue(2);
      var onboardingCard=json.valueToTree(api.card("onboarding",id,request).getBody()).path("card");
      var termFingerprint=onboardingCard.path("termReviewFingerprint").asText();
      api.action("onboarding",id,"confirm",json.writeValueAsBytes(Map.of(
          "configurationHash","sha256:"+hash,"expectedVersion",2,"termReviewFingerprint",termFingerprint)),request);
      assertThat(path.get()).endsWith("/approval-challenges/"+id+"/review/confirm");assertThat(posts).hasValue(3);
      assertThat(json.readTree(body.get()).path("termReviewFingerprint").asText()).isEqualTo(termFingerprint);
      assertThatThrownBy(()->api.action("onboarding",id,"confirm",json.writeValueAsBytes(Map.of(
          "configurationHash","sha256:"+hash,"expectedVersion",2,"termReviewFingerprint",termFingerprint,"actor","HUMAN")),request))
          .hasMessageContaining("THS_REVIEW_INVALID");
      assertThat(posts).hasValue(3);
      api.action("onboarding",id,"resume",json.writeValueAsBytes(Map.of("configurationHash","sha256:"+hash,"expectedVersion",3,"expectedGeneration",1,"blockedCode","ONB_READINESS_DEPENDENCY_422")),request);
      assertThat(posts).hasValue(4);assertThat(path.get()).endsWith("/approval-challenges/"+id+"/review/resume");
      assertThat(json.readTree(body.get()).path("expectedGeneration").asLong()).isEqualTo(1);
      assertThatThrownBy(()->api.action("onboarding",id,"resume",json.writeValueAsBytes(Map.of("configurationHash","sha256:"+hash,"expectedVersion",3,"expectedGeneration",1,"blockedCode","ONB_READINESS_OUTCOME_UNCONFIRMED")),request)).hasMessageContaining("THS_REVIEW_INVALID");

      var budget=new LinkedHashMap<String,Object>();budget.put("configurationHash","sha256:"+hash);budget.put("expectedVersion",3);
      budget.put("expectedGeneration",4);budget.put("commandKey","fixture-budget-one");budget.put("reason","Dependency recovery verified");
      budget.put("maximumAttempts",3);budget.put("maximumElapsedSeconds",900);
      api.action("onboarding",id,"budget",json.writeValueAsBytes(budget),request);
      assertThat(path.get()).endsWith("/approval-challenges/"+id+"/review/budget");assertThat(posts).hasValue(5);
      assertThat(json.readTree(body.get())).isEqualTo(json.valueToTree(budget));
      budget.put("maximumAttempts",4);
      assertThatThrownBy(()->api.action("onboarding",id,"budget",json.writeValueAsBytes(budget),request)).hasMessageContaining("THS_REVIEW_INVALID");
      assertThat(posts).hasValue(5);
      var feedback=List.of(Map.of("section","FIELD","target","codice","comment","Verificare il tipo"));
      var changes=Map.of("configurationHash","sha256:"+hash,"expectedVersion",2,"reviewFeedback",feedback);
      api.action("onboarding",id,"changes",json.writeValueAsBytes(changes),request);
      assertThat(path.get()).endsWith("/review/changes");assertThat(posts).hasValue(6);
      assertThat(json.readTree(body.get())).isEqualTo(json.valueToTree(changes));
      assertThatThrownBy(()->api.action("onboarding",id,"confirm",json.writeValueAsBytes(changes),request)).hasMessageContaining("THS_REVIEW_INVALID");
      assertThat(posts).hasValue(6);
      var csv=json.createObjectNode().put("configurationHash","sha256:"+hash).put("expectedVersion",2)
          .put("termReviewFingerprint",termFingerprint).putNull("consentExpiresAt");
      for (String bad:List.of("null","true","1","{}","[-1]","[1024]","[1.5]","[\"1\"]","[null]","[1,1]","[2,1]"))
        assertThatThrownBy(()->api.action("onboarding",id,"confirm",
            json.writeValueAsBytes(csv.deepCopy().set("shownLinkOrdinals",json.readTree(bad))),request)).as(bad)
            .hasMessageContaining("CSV_LINKS_INVALID");
      assertThatThrownBy(()->api.action("onboarding",id,"confirm",json.writeValueAsBytes(csv.deepCopy().put("openLinksV1",true)),request))
          .hasMessageContaining("THS_REVIEW_INVALID");
      assertThatThrownBy(()->api.action("onboarding",id,"reject",json.writeValueAsBytes(Map.of(
          "configurationHash","sha256:"+hash,"expectedVersion",2,"shownLinkOrdinals",List.of(1))),request))
          .hasMessageContaining("CSV_LINKS_INVALID");
      // A table can have 1024 columns, all of them shown.
      csv.set("shownLinkOrdinals",json.valueToTree(java.util.stream.IntStream.range(0,1024).toArray()));
      api.action("onboarding",id,"confirm",json.writeValueAsBytes(csv),request);
      assertThat(json.readTree(body.get())).isEqualTo(csv);
      assertThat(posts).hasValue(7);
      request.removeAttribute("ouf.permissionThsSession");
      assertThatThrownBy(()->api.card("semantic",id,request)).hasMessageContaining("THS_SESSION_REQUIRED");
    }finally{SecurityContextHolder.clearContext();server.stop(0);}
  }

  @Test void legacySemanticPublishUsesOnlyThePublicationPermission() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var challenge = UUID.randomUUID();
    var requests = Collections.synchronizedList(new ArrayList<String>());
    var bearer = new AtomicReference<String>();
    var key = new AtomicReference<String>();
    var body = new AtomicReference<byte[]>();
    String path = "/api/trusted-human/v1/semantic-approval-challenges/" + challenge;
    server.createContext(path, exchange -> {
      requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
      if ("GET".equals(exchange.getRequestMethod())) {
        exchange.sendResponseHeaders(403, -1);
        exchange.close();
        return;
      }
      bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
      key.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
      body.set(exchange.getRequestBody().readAllBytes());
      byte[] reply = "{}".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, reply.length);
      try (var stream = exchange.getResponseBody()) { stream.write(reply); }
    });
    server.start();
    try {
      var clients = mock(OAuth2AuthorizedClientService.class);
      var request = session(clients);
      var json = new ObjectMapper();
      var api = new WorkflowThsApi(clients, json, "http://127.0.0.1:" + server.getAddress().getPort());
      byte[] command = json.writeValueAsBytes(Map.of("approvalDecisionId", UUID.randomUUID(), "contentHash", "a".repeat(64)));

      assertThat(api.card("semantic", challenge, request).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
      assertThat(api.action("semantic", challenge, "publish", command, request).getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(requests).containsExactly("GET " + path, "POST " + path + "/publish");
      assertThat(bearer.get()).isEqualTo("Bearer private-human-token");
      assertThat(key.get()).isEqualTo("ths-semantic-publish:" + challenge);
      assertThat(body.get()).isEqualTo(command);
    } finally {
      SecurityContextHolder.clearContext();
      server.stop(0);
    }
  }

  @Test void semanticCardPropagatesOwnerDenialForAnotherTenant() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var challenge = UUID.randomUUID();
    var bearer = new AtomicReference<String>();
    server.createContext("/api/trusted-human/v1/semantic-approval-challenges/" + challenge, exchange -> {
      bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
      exchange.sendResponseHeaders(403, -1);
      exchange.close();
    });
    server.start();
    try {
      var clients = mock(OAuth2AuthorizedClientService.class);
      var request = session(clients);
      var api = new WorkflowThsApi(clients, new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort());
      var response = api.card("semantic", challenge, request);
      assertThat(response.getStatusCode().value()).isEqualTo(403);
      assertThat(bearer.get()).isEqualTo("Bearer private-human-token");
    } finally {
      SecurityContextHolder.clearContext();
      server.stop(0);
    }
  }

  @Test void ownerReadsPinnedPublishedTermsWithHumanTokenAndDiagnosesUnverifiedTerms()throws Exception{
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    var json=new ObjectMapper();
    var id=UUID.randomUUID();var revision=UUID.randomUUID().toString();var set=UUID.randomUUID().toString();
    String iri="urn:fixture:Place",hash="sha256:"+"c".repeat(64);
    var pin=Map.of("semanticId",iri,"semanticVersion","2","revisionId",revision,"publicationSetId",set);
    var property=Map.of("semanticId","urn:fixture:name","semanticVersion","1","revisionId",UUID.randomUUID().toString(),"publicationSetId",set);
    var config=Map.of("semanticMapping",Map.of("targetClasses",List.of(Map.of("classIri",iri)),
        "propertyMappings",List.of(Map.of("targetPropertyIri",property.get("semanticId")))),
        "semanticReferenceBindings",List.of(pin,pin,property),"semanticReviewTerms",Map.of(iri,Map.of("labelIt","Falso")));
    ObjectNode card=json.valueToTree(Map.of("challenge_id",id,"configuration_hash",hash,"lockVersion",3,"configuration",config,
        "verifiedTerms",Map.of(iri,Map.of("labelIt","Falso")),"termVerification","COMPLETE"));
    ObjectNode active=json.valueToTree(pin);
    active.put("status","ACTIVE").put("artifactType","CLASS").put("authority_ref","Comune").put("license","CC BY");
    active.putObject("label").put("it","Luogo");active.putObject("description").put("it","Un luogo pubblico");
    ObjectNode activeProperty=json.valueToTree(property);
    activeProperty.put("status","ACTIVE").put("artifactType","PROPERTY").put("publisher","Registro");
    activeProperty.putObject("label").put("it","Nome");
    var registryBody=new AtomicReference<>(json.writeValueAsBytes(Map.of("terms",List.of(activeProperty,active),"missing",List.of())));
    var status=new AtomicInteger(200);
    var query=new AtomicReference<String>();var auth=new AtomicReference<String>();
    String prefix="/api/trusted-human/v1/";
    server.createContext(prefix+"semantic-published-terms",exchange->{
      query.set(exchange.getRequestURI().getRawQuery());auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
      var bytes=registryBody.get();exchange.sendResponseHeaders(status.get(),bytes.length);try(var out=exchange.getResponseBody()){out.write(bytes);}
    });
    server.start();
    try{
      var reader=new ReviewTermsReader(json,"http://127.0.0.1:"+server.getAddress().getPort());
      String authorization="Bearer private-human-token";
      var view=card.deepCopy();
      assertThat(reader.verify(view,authorization)).isTrue();
      assertThat(view.path("termVerification").textValue()).isEqualTo("COMPLETE");
      var verified=view.path("verifiedTerms").path(iri);
      assertThat(verified.path("labelIt").textValue()).isEqualTo("Luogo");
      assertThat(verified.path("descriptionIt").textValue()).isEqualTo("Un luogo pubblico");
      assertThat(verified.path("publisher").textValue()).isEqualTo("Comune");
      assertThat(view.path("verifiedTerms").path(property.get("semanticId")).path("labelIt").textValue()).isEqualTo("Nome");
      assertThat(query.get()).isEqualTo("revisionIds="+revision+","+property.get("revisionId"));
      assertThat(auth.get()).isEqualTo("Bearer private-human-token");
      status.set(503);
      assertThat(reader.verify(view,authorization)).isFalse();
      assertThat(view.path("termVerification").textValue()).isEqualTo("UNAVAILABLE");
      assertThat(view.path("verifiedTerms").size()).isZero();
      assertThat(view.path("termVerificationIssues").path(iri).asText()).isEqualTo("REGISTRY_UNAVAILABLE");
      status.set(200);
      registryBody.set(json.writeValueAsBytes(Map.of("terms",List.of(activeProperty),"missing",List.of(revision))));
      assertThat(reader.verify(view,authorization)).isFalse();
      assertThat(view.path("termVerification").textValue()).isEqualTo("INCOMPLETE");
      assertThat(view.path("verifiedTerms").size()).isEqualTo(1);
      assertThat(view.path("verifiedTerms").has(iri)).isFalse();
      assertThat(view.path("termVerificationIssues").path(iri).asText()).isEqualTo("NOT_PUBLISHED");
      for (var issue:Map.of("VERSION_MISMATCH",active.deepCopy().put("semanticVersion","3"),
          "ITALIAN_LABEL_MISSING",active.deepCopy().set("label",json.createObjectNode().put("en","Fixture"))).entrySet()) {
        registryBody.set(json.writeValueAsBytes(Map.of("terms",List.of(activeProperty,issue.getValue()),"missing",List.of())));
        assertThat(reader.verify(view,authorization)).isFalse();
        assertThat(view.path("termVerificationIssues").path(iri).asText()).isEqualTo(issue.getKey());
      }
      for(var bad:List.of(Map.of("terms",List.of(),"missing",List.of(revision)),
          Map.of("terms",List.of(active),"missing",List.of(revision)),
          Map.of("terms",List.of(active.deepCopy().put("revisionId",UUID.randomUUID().toString())),"missing",List.of()),
          Map.of("terms",List.of(active.deepCopy().put("artifactType","PROPERTY")),"missing",List.of()),
          Map.of("terms",List.of(active.deepCopy().put("semanticId","urn:wrong")),"missing",List.of()),
          Map.of("terms",List.of(active.deepCopy().put("status","DRAFT")),"missing",List.of()))){
        registryBody.set(json.writeValueAsBytes(bad));
        assertThat(reader.verify(view,authorization)).isFalse();
        assertThat(view.path("termVerification").textValue()).isEqualTo("INCOMPLETE");
        assertThat(view.path("verifiedTerms").size()).isZero();
      }
      // Publication sets are cumulative: the same immutable revision in a newer set stays verified.
      registryBody.set(json.writeValueAsBytes(Map.of("terms",List.of(activeProperty,active.deepCopy().put("publicationSetId","newer-set")),"missing",List.of())));
      assertThat(reader.verify(view,authorization)).isTrue();
      assertThat(view.path("verifiedTerms").has(iri)).isTrue();
    }finally{server.stop(0);SecurityContextHolder.clearContext();}
  }
  @Test void gatewayOriginCannotBeSuppliedByTheBrowser(){
    assertThatThrownBy(()->new WorkflowThsApi(mock(OAuth2AuthorizedClientService.class),new ObjectMapper(),"http://elsewhere.example")).hasMessage("THS_WORKFLOW_GATEWAY_INVALID");
    assertThatThrownBy(()->new WorkflowThsApi(mock(OAuth2AuthorizedClientService.class),new ObjectMapper(),"https://gateway.example/arbitrary")).hasMessage("THS_WORKFLOW_GATEWAY_INVALID");
  }
  @Test void d084_36_valueMapCardCanCrossLegacyLimitAndBeApprovedWithTheSameHash()throws Exception{
    var json=new ObjectMapper();
    UUID id=UUID.randomUUID();
    String hash="a".repeat(64);
    var entries=new ArrayList<Map<String,String>>();
    var projection=new ArrayList<Map<String,String>>();
    for(int i=1000;i<3000;i++){
      String code="x".repeat(124)+i,concept="urn:test:"+"c".repeat(114)+i;
      entries.add(Map.of("code",code,"concept",concept));
      projection.add(Map.of("code",code,"concept",concept,"conceptLabel","Concetto "+i));
    }
    var definition=Map.of("targetVocabulary","urn:test:vocabulary@"+id,"entries",entries);
    var review=Map.of("name","Mappa di prova","targetVocabulary",Map.of("label","Vocabolario",
        "semanticId","urn:test:vocabulary","publicationSetId",id),"entryCount",2000,"entries",projection);
    var body=json.createObjectNode().put("challenge_id",id.toString()).put("artifact_type","VALUE_MAP")
        .put("target_content_hash",hash).put("status","OPEN");
    body.set("definition_json",json.valueToTree(definition));
    body.set("valueMapReview",json.valueToTree(review));
    var payload=new AtomicReference<>(json.writeValueAsBytes(body));
    assertThat(payload.get().length).isGreaterThan(1_048_576);
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    var posts=new AtomicInteger();
    server.createContext("/api/trusted-human/v1/",exchange->{
      var bytes=payload.get();
      if("POST".equals(exchange.getRequestMethod())){
        posts.incrementAndGet();
        exchange.getRequestBody().readAllBytes();
        bytes="{}".getBytes(StandardCharsets.UTF_8);
      }
      exchange.sendResponseHeaders(200,0); // Also exercise the byte bound without Content-Length.
      try(var stream=exchange.getResponseBody()){stream.write(bytes);}
    });
    server.start();
    try{
      var clients=mock(OAuth2AuthorizedClientService.class);var request=session(clients);
      var api=new WorkflowThsApi(clients,json,"http://127.0.0.1:"+server.getAddress().getPort());
      var card=json.valueToTree(api.card("semantic",id,request).getBody()).path("card");
      assertThat(card.path("valueMapReview").path("entries").size()).isEqualTo(2000);
      api.action("semantic",id,"decision",json.writeValueAsBytes(Map.of("decision","APPROVED","expectedContentHash",hash)),request);
      assertThat(posts).hasValue(1);
      payload.set(json.writeValueAsBytes(body.deepCopy().put("artifact_type","DATATYPE")));
      assertThatThrownBy(()->api.card("semantic",id,request)).hasMessageContaining("THS_OWNER_RESPONSE_TOO_LARGE");
      payload.set(new byte[8*1_048_576+1]);
      assertThatThrownBy(()->api.card("semantic",id,request)).hasMessageContaining("THS_OWNER_RESPONSE_TOO_LARGE");
      assertThat(posts).hasValue(1);
    }finally{SecurityContextHolder.clearContext();server.stop(0);}
  }
  @Test void semanticBatchChecksFreshCardAndForwardsOneUnmodifiedDecision()throws Exception{
    var json=new ObjectMapper();
    UUID id=UUID.randomUUID();
    String hash="a".repeat(64);
    var card=json.createObjectNode().put("kind","REVIEW_BATCH").put("challenge_id",id.toString())
        .put("target_content_hash",hash).put("status","OPEN").put("itemCount",3);
    var items=card.putArray("items");
    var decision=json.createObjectNode().put("expectedContentHash",hash);
    var choices=decision.putArray("items");
    var revisions=List.of("21111111-1111-4111-8111-111111111111","22222222-2222-4222-8222-222222222222","23333333-3333-4333-8333-333333333333");
    for(int i=0;i<revisions.size();i++){
      items.addObject().put("position",i+1).put("revision_id",revisions.get(i));
      var choice=choices.addObject().put("position",i+1).put("revisionId",revisions.get(i))
          .put("decision",i==2?"CHANGES_REQUESTED":"APPROVED");
      if(i==2)choice.put("comment","Usa un tipo con anche l'altitudine.");
    }
    var published=new AtomicReference<byte[]>();
    var posts=new AtomicInteger();
    var payload=new AtomicReference<>(json.writeValueAsBytes(card));
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/api/trusted-human/v1/semantic-approval-challenges/"+id,exchange->{
      byte[] reply=payload.get();
      int status=200;
      if("POST".equals(exchange.getRequestMethod())){
        byte[] submitted=exchange.getRequestBody().readAllBytes();
        if(exchange.getRequestURI().getPath().endsWith("/publish")){
          status=409;
          reply="{\"code\":\"SEM_REVIEW_BATCH_DECISION_REQUIRED\"}".getBytes(StandardCharsets.UTF_8);
        }else{
          posts.incrementAndGet();
          published.set(submitted);
          reply="{}".getBytes(StandardCharsets.UTF_8);
        }
      }
      exchange.sendResponseHeaders(status,reply.length);
      try(var stream=exchange.getResponseBody()){stream.write(reply);}
    });
    server.start();
    try{
      var clients=mock(OAuth2AuthorizedClientService.class);
      var request=session(clients);
      var api=new WorkflowThsApi(clients,json,"http://127.0.0.1:"+server.getAddress().getPort());
      String pretty=json.writerWithDefaultPrettyPrinter().writeValueAsString(decision);
      // JSON whitespace makes a byte-preserving round trip observable, even at the inclusive limit.
      byte[] exact=(pretty+" ".repeat(60*1024-pretty.getBytes(StandardCharsets.UTF_8).length)).getBytes(StandardCharsets.UTF_8);
      api.action("semantic",id,"decision",exact,request);
      assertThat(published.get()).isEqualTo(exact);
      assertThat(posts).hasValue(1);
      var invalidBodies=List.of("[]","{}", "{\"items\":[]}","{\"items\":{},\"expectedContentHash\":\""+hash+"\"}",
          "{\"items\":[],\"expectedContentHash\":\""+hash+"\"}",new String(exact,StandardCharsets.UTF_8)+" ");
      for(String bad:invalidBodies){
        assertThatThrownBy(()->api.action("semantic",id,"decision",bad.getBytes(StandardCharsets.UTF_8),request))
            .isInstanceOfSatisfying(ResponseStatusException.class,error->{
              assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
              assertThat(error.getReason()).isEqualTo("THS_REVIEW_INVALID");
            });
      }
      byte[] publish=json.writeValueAsBytes(Map.of("approvalDecisionId",id,"contentHash",hash));
      var denied=api.action("semantic",id,"publish",publish,request);
      assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
      assertThat(denied.getBody()).contains("SEM_REVIEW_BATCH_DECISION_REQUIRED");
      payload.set(json.writeValueAsBytes(card.put("target_content_hash","b".repeat(64))));
      assertThatThrownBy(()->api.action("semantic",id,"decision",exact,request))
          .isInstanceOfSatisfying(ResponseStatusException.class,error->{
            assertThat(error.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
            assertThat(error.getReason()).isEqualTo("THS_REVIEW_STALE_CARD");
          });
      var definition="x".repeat(1_048_576);
      ((ObjectNode)items.get(0)).putObject("definition_json").put("text",definition);
      payload.set(json.writeValueAsBytes(card));
      assertThat(payload.get().length).isBetween(1_048_577,8*1_048_576);
      assertThat(json.valueToTree(api.card("semantic",id,request).getBody()).path("card")).isEqualTo(card);
      payload.set(json.writeValueAsBytes(Map.of("challenge_id",id,"target_content_hash",hash)));
      assertThatThrownBy(()->api.action("semantic",id,"decision",exact,request))
          .isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
      assertThat(posts).hasValue(1);
    }finally{server.stop(0);SecurityContextHolder.clearContext();}
  }

  @Test void discoveryIsBundledOnlyOnTheEnabledOnboardingSurface() throws Exception {
    var clients=mock(OAuth2AuthorizedClientService.class);
    var api=new WorkflowThsApi(clients,new ObjectMapper(),"https://gateway.invalid");
    var request=session(clients);
    try {
      request.setRequestURI("/trusted-human/onboarding/review.js");
      var plain=api.script(request).getBody();
      assertThat(new String(plain,java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("CsvDiscovery","discovery-decision");
      request.setRequestURI("/trusted-human/onboarding/review.css");
      var css=api.css(request).getBody();
      org.springframework.test.util.ReflectionTestUtils.setField(api,"discovery",mock(CsvDiscoveryThsApi.class));
      request.setRequestURI("/trusted-human/onboarding/review.js");
      assertThat(new String(api.script(request).getBody(),java.nio.charset.StandardCharsets.UTF_8))
          .contains("CsvDiscovery.mount","ouf.csv.discovery-decision.v1","ouf.csv.discovery-meaning.v1","?after=");
      request.setRequestURI("/trusted-human/onboarding/review.css");
      assertThat(new String(api.css(request).getBody(),java.nio.charset.StandardCharsets.UTF_8)).contains(".discovery-offer");
      request.setRequestURI("/trusted-human/semantic/review.js");
      assertThat(api.script(request).getBody()).isEqualTo(plain);
      request.setRequestURI("/trusted-human/semantic/review.css");
      assertThat(api.css(request).getBody()).isEqualTo(css);
    } finally { SecurityContextHolder.clearContext(); }
  }

  @Test void reviewScriptKeepsLegacyBytesUnlessThirdProfileIsEnabled() throws Exception {
    var clients=mock(OAuth2AuthorizedClientService.class);
    var api=new WorkflowThsApi(clients,new ObjectMapper(),"https://gateway.invalid");
    var request=session(clients);
    try {
      var charset=java.nio.charset.StandardCharsets.UTF_8;
      byte[] current=ThsAssets.read("workflow-review.js");
      String previous=new String(current,charset).replace(
          "I dubbi restano da decidere e non bloccano il caricamento. Gli originali restano riservati.",
          "I dubbi richiedono una verifica della persona. L’acquisizione continua e gli originali restano riservati.");
      assertThat(previous).contains("L’acquisizione continua");
      assertThat(java.util.Arrays.equals(previous.getBytes(charset),api.script(request).getBody())).isTrue();
      org.springframework.test.util.ReflectionTestUtils.setField(api,"thirdEnabled",true);
      assertThat(java.util.Arrays.equals(current,api.script(request).getBody())).isTrue();
    } finally { SecurityContextHolder.clearContext(); }
  }

  private MockHttpServletRequest session(OAuth2AuthorizedClientService clients){
    var registration=ClientRegistration.withRegistrationId("ouf-ths").clientId("test").authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri("http://localhost/callback").authorizationUri("http://localhost/auth").tokenUri("http://localhost/token").build();
    var access=new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,"private-human-token",Instant.now().minusSeconds(1),Instant.now().plusSeconds(60));
    when(clients.loadAuthorizedClient("ouf-ths","test-human")).thenReturn(new OAuth2AuthorizedClient(registration,"test-human",access));
    var principal=new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_USER")),Map.of("sub","test-human"),"sub");
    SecurityContextHolder.getContext().setAuthentication(new OAuth2AuthenticationToken(principal,principal.getAuthorities(),"ouf-ths"));
    var request=new MockHttpServletRequest();request.setAttribute("ouf.permissionThsSession",Boolean.TRUE);
    request.setAttribute(CsrfToken.class.getName(),new DefaultCsrfToken("X-CSRF-TOKEN","_csrf","csrf-test"));return request;
  }
}

