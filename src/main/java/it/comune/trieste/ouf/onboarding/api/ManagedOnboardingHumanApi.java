package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.application.ManagedActivationCoordinator;
import it.comune.trieste.ouf.onboarding.application.RowCsvAccess;
import it.comune.trieste.ouf.onboarding.application.RowCsvMeanings;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import it.comune.trieste.ouf.onboarding.application.RuntimePublicationEnvelope;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

/** Direct HUMAN owner API. The MCP receipt paths never reach these actions. */
@RestController
@RequestMapping("/api/trusted-human/v1/approval-challenges")
public class ManagedOnboardingHumanApi {
  private static final TypeReference<Map<String,Object>> JSON_OBJECT=new TypeReference<>() {};
  private final ManagedOnboardingReviewService service;
  private final TrustedActorResolver actors;
  private final ManagedActivationCoordinator activation;
  private final ReviewTermsReader terms;
  private final ObjectMapper json;
  private final CanonicalHash hashes;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private it.comune.trieste.ouf.onboarding.application.MeaningMetadata metadata;

  ManagedOnboardingHumanApi(ManagedOnboardingReviewService service,TrustedActorResolver actors,
      ManagedActivationCoordinator activation,ReviewTermsReader terms,ObjectMapper json) {
    this.service=service;
    this.actors=actors;
    this.activation=activation;
    this.terms=terms;
    this.json=json;
    this.hashes=new CanonicalHash(json);
  }
  @GetMapping("/{id}/review") public ResponseEntity<?> card(@PathVariable UUID id,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    try {
      var person=ServletAuthorization.principal(request).context();
      ObjectNode card=json.valueToTree(service.humanCard(person,id));
      var wait=new ThsRetryAfter();
      try (var titles=terms.titles(card,request.getHeader("Authorization"),wait)) {
        review(card,person,id,request,wait);
        titles.attachTo(card);
      }
      return wait.apply(ResponseEntity.ok()).cacheControl(CacheControl.noStore()).body(json.convertValue(card,JSON_OBJECT));
    } catch (ManagedOnboardingReviewService.CsvCardFailure failure) {
      if (failure.getCause() instanceof DomainFailure domain && checking(domain)) return verifying(domain);
      return reviewFailure(failure.getCause());
    } catch (DomainFailure failure) {
      if (checking(failure)) return verifying(failure);
      throw failure;
    }
  }

  private static boolean checking(DomainFailure domain) {
    return domain.status()==HttpStatus.PRECONDITION_FAILED && "THS_REVIEW_STALE_CARD".equals(domain.code())
        && "VERIFYING".equals(domain.properties().get("state"));
  }

  private static ResponseEntity<?> verifying(DomainFailure failure) {
    return ProblemHandler.waiting(ResponseEntity.status(412),failure).cacheControl(CacheControl.noStore())
        .body(Map.of("code","THS_REVIEW_STALE_CARD","state","VERIFYING"));
  }
  @PostMapping("/{id}/review/resume") public Map<String,Object> resume(@PathVariable UUID id,
      @RequestBody ManagedOnboardingReviewService.Resume body,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    return service.resumeActivation(ServletAuthorization.principal(request).context(),id,body,actors.authenticationContextRef(request));
  }
  @PostMapping(value="/{id}/meanings",consumes="application/json")
  public ResponseEntity<?> meanings(@PathVariable UUID id,@RequestBody byte[] body,HttpServletRequest request) {
    return selection(id,body,request,true);
  }

  @PostMapping(value="/{id}/review/access",consumes="application/json")
  public ResponseEntity<?> access(@PathVariable UUID id,@RequestBody byte[] body,HttpServletRequest request) {
    return selection(id,body,request,false);
  }

  private ResponseEntity<?> selection(UUID id,byte[] body,HttpServletRequest request,boolean meanings) {
    try {
      actors.requireHuman(request,"ouf.onboarding.configuration.write");
      Map<String,Object> result;
      if (meanings) {
        var command=RowCsvMeanings.parseCommand(body);
        result=service.humanMeanings(ServletAuthorization.principal(request).context(),id,command);
      } else {
        var command=RowCsvAccess.parseCommand(body,request.getHeader(RowCsvAccess.CHECKED));
        result=service.humanAccess(ServletAuthorization.principal(request).context(),id,command);
      }
      return ResponseEntity.status("VERIFYING".equals(result.get("state"))?202:200)
          .cacheControl(org.springframework.http.CacheControl.noStore()).body(result);
    } catch (RuntimeException failure) {
      if (failure instanceof SecurityException || failure instanceof it.comune.trieste.ouf.onboarding.domain.DomainFailure domain
          && domain.status().value()==403) return ResponseEntity.status(403).body(Map.of("code","ROW_DENIED"));
      if (meanings && failure instanceof DomainFailure domain) {
        var problem=new java.util.LinkedHashMap<String,Object>();
        problem.put("code",domain.code());
        for (String key:java.util.List.of("missing","conflicts","conflictReasons","replacementChallengeId","state"))
          if (domain.properties().containsKey(key)) problem.put(key,domain.properties().get(key));
        if (domain.status().is4xxClientError() && !it.comune.trieste.ouf.onboarding.application.RowRetry.temporary(domain.status().value()))
          return ProblemHandler.waiting(ResponseEntity.status(domain.status()),domain).cacheControl(CacheControl.noStore()).body(problem);
      }
      return reviewFailure(failure);
    }
  }

  private static ResponseEntity<?> reviewFailure(RuntimeException failure) {
    var classified=RowCsvPractice.classify(failure);
    var delay=ThsRetryAfter.csvDelay(failure);
    if (delay!=null)
      return ThsRetryAfter.withDefault(ResponseEntity.status(503),ThsRetryAfter.seconds(delay))
          .cacheControl(org.springframework.http.CacheControl.noStore()).build();
    if (classified.database()) return ResponseEntity.internalServerError().build();
    throw failure;
  }

  @PostMapping("/{id}/review/{action:confirm|reject|changes|activate}") public Map<String,Object> action(
      @PathVariable UUID id,@PathVariable String action,@RequestBody ManagedOnboardingReviewService.Decision body,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    var person=ServletAuthorization.principal(request).context();
    if (body.shownLinkOrdinals()!=null && !"confirm".equals(action))
      throw new DomainFailure(HttpStatus.BAD_REQUEST,"CSV_LINKS_INVALID","Scelta non valida per questa operazione.");
    if("activate".equals(action)) {
      var authentication=actors.authenticationContextRef(request);
      var bearer=request.getHeader("Authorization");
      var window=new it.comune.trieste.ouf.onboarding.application.CsvResponseTime(
          CorrelationFilter.start(request),java.time.Duration.ofSeconds(49));
      return window.call(()->activation.activate(person,id,body,authentication,bearer));
    }
    if ("confirm".equals(action)) {
      ObjectNode card;
      var wait=new ThsRetryAfter();
      try { card=review(json.valueToTree(service.humanCard(person,id)),person,id,request,wait); }
      catch (ManagedOnboardingReviewService.CsvCardFailure failure) { throw failure.getCause(); }
      if (card.has("meaningReview") && !card.at("/meaningReview/settled").asBoolean())
        throw new DomainFailure(HttpStatus.CONFLICT,"CSV_MEANING_REVIEW_REQUIRED","CSV_MEANING_REVIEW_REQUIRED");
      if (!Objects.equals(body.configurationHash(),card.path("configuration_hash").textValue())
          || !card.path("lockVersion").isIntegralNumber() || body.expectedVersion()!=card.path("lockVersion").longValue()
          || !Objects.equals(body.comparisonFingerprint(),card.path("comparisonFingerprint").textValue()))
        throw stale();
      var envelope=card.path("progress").path("publicationEnvelopeBlock");
      if (envelope.isObject())
        new RuntimePublicationEnvelope.Size(envelope.path("bytes").asInt(),envelope.path("limitBytes").asInt()).requireFits();
      if (!card.has("termVerification")) throw stale();
      if (!"COMPLETE".equals(card.path("termVerification").asText())) {
        var problem=new LinkedHashMap<String,Object>();
        problem.put("termVerification",card.path("termVerification").asText());
        problem.put("termVerificationIssues",json.convertValue(card.path("termVerificationIssues"),JSON_OBJECT));
        if(wait.delay()>0) problem.put("retryAfter",wait.delay());
        throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_TERMS_UNVERIFIED","THS_REVIEW_TERMS_UNVERIFIED",problem);
      }
      if (body.termReviewFingerprint()==null || !body.termReviewFingerprint().matches("sha256:[a-f0-9]{64}")
          || !body.termReviewFingerprint().equals(card.path("termReviewFingerprint").textValue())) throw stale();
    }
    return service.humanAction(person,id,action,body,actors.authenticationContextRef(request));
  }

  private ObjectNode review(ObjectNode card,PrincipalContext person,UUID id,HttpServletRequest request,ThsRetryAfter wait) {
    if (!card.path("configuration").isObject()) return card;
    boolean discovery=metadata!=null && metadata.discoveryEnabled() && card.has("meaningReview");
    var labels=new TreeSet<String>();
    boolean complete=discovery?terms.verify(card,request.getHeader("Authorization"),wait,labels)
        :terms.verify(card,request.getHeader("Authorization"),wait);
    String status=card.path("status").asText();
    if (!id.toString().equals(card.path("challenge_id").asText())) return card;
    if (card.path("csvPractice").asBoolean() && Set.of("CREATED","EXPIRED").contains(status)) {
      long version=card.path("lockVersion").longValue();
      if (complete) {
        if (card.at("/progress/termVerificationWaiting").asBoolean())
          card.set("progress",json.valueToTree(service.setCsvReviewTermWait(person,id,version,null)));
      } else {
        var issues=new LinkedHashMap<String,String>();
        var definitive=new LinkedHashMap<String,String>();
        card.path("termVerificationIssues").properties().forEach(issue->{
          var reason=issue.getValue().asText();
          issues.put(issue.getKey(),reason);
          if (PublishedReviewTerms.definitive(reason)) definitive.put(issue.getKey(),reason);
        });
        if (definitive.isEmpty()) {
          card.set("progress",json.valueToTree(service.setCsvReviewTermWait(person,id,version,issues)));
        } else {
          card.set("progress",json.valueToTree(service.blockCsvReviewTerms(person,id,version,definitive)));
          card.put("status","INVALIDATED");
          card.put("onboardingState","STALE");
        }
      }
    }
    if (complete && "CREATED".equals(status)) {
      if(metadata!=null && card.path("csvPractice").asBoolean()) {
        if(discovery) metadata.remember(person,id,card,labels);
        else metadata.remember(person,id,card);
        metadata.discoveryChoices(person,id,card);
      }
      var contents=json.createObjectNode().put("tenant",person.tenantId()).put("issuer",person.issuer())
          .put("subject",person.subjectId()).put("challenge",id.toString());
      for (String field:List.of("configuration_hash","lockVersion","configuration","rowModel","comparisonFingerprint","verifiedTerms"))
        if (card.has(field)) contents.set(field,card.get(field));
      card.put("termReviewFingerprint",hashes.of(json.convertValue(contents,JSON_OBJECT)));
    }
    return card;
  }

  private static DomainFailure stale() {
    return new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD");
  }
  @PostMapping("/{id}/review/budget") public Map<String,Object> budget(@PathVariable UUID id,
      @RequestBody ManagedOnboardingReviewService.BudgetDecision body,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    return service.grantReadinessBudget(ServletAuthorization.principal(request).context(),id,body);
  }
}

