package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.application.ManagedActivationCoordinator;
import it.comune.trieste.ouf.onboarding.application.RowCsvAccess;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import org.springframework.http.ResponseEntity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

/** Direct HUMAN owner API. The MCP receipt paths never reach these actions. */
@RestController
@RequestMapping("/api/trusted-human/v1/approval-challenges")
public class ManagedOnboardingHumanApi {
  private final ManagedOnboardingReviewService service;
  private final TrustedActorResolver actors;
  private final ManagedActivationCoordinator activation;
  public ManagedOnboardingHumanApi(ManagedOnboardingReviewService service,TrustedActorResolver actors,ManagedActivationCoordinator activation){this.service=service;this.actors=actors;this.activation=activation;}
  @GetMapping("/{id}/review") public ResponseEntity<?> card(@PathVariable UUID id,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    try {
      return ResponseEntity.ok(service.humanCard(ServletAuthorization.principal(request).context(),id));
    } catch (ManagedOnboardingReviewService.CsvCardFailure failure) {
      return reviewFailure(failure.getCause());
    }
  }
  @PostMapping("/{id}/review/resume") public Map<String,Object> resume(@PathVariable UUID id,
      @RequestBody ManagedOnboardingReviewService.Resume body,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    return service.resumeActivation(ServletAuthorization.principal(request).context(),id,body,actors.authenticationContextRef(request));
  }
  @PostMapping(value="/{id}/review/access",consumes="application/json")
  public ResponseEntity<?> access(@PathVariable UUID id,@RequestBody byte[] body,HttpServletRequest request) {
    try {
      actors.requireHuman(request,"ouf.onboarding.configuration.write");
      var command=RowCsvAccess.parseCommand(body,request.getHeader(RowCsvAccess.CHECKED));
      var result=service.humanAccess(ServletAuthorization.principal(request).context(),id,command);
      return ResponseEntity.status("VERIFYING".equals(result.get("state"))?202:200)
          .cacheControl(org.springframework.http.CacheControl.noStore()).body(result);
    } catch (RuntimeException failure) {
      if (failure instanceof SecurityException || failure instanceof it.comune.trieste.ouf.onboarding.domain.DomainFailure domain
          && domain.status().value()==403) return ResponseEntity.status(403).body(Map.of("code","ROW_DENIED"));
      return reviewFailure(failure);
    }
  }

  private static ResponseEntity<?> reviewFailure(RuntimeException failure) {
    var classified=RowCsvPractice.classify(failure);
    if (classified.retryDelay()!=null)
      return ResponseEntity.status(503).header("Retry-After",Long.toString(Math.max(5,classified.retryDelay().toSeconds())))
          .cacheControl(org.springframework.http.CacheControl.noStore()).build();
    if (classified.database()) return ResponseEntity.internalServerError().build();
    throw failure;
  }

  @PostMapping("/{id}/review/{action:confirm|reject|changes|activate}") public Map<String,Object> action(
      @PathVariable UUID id,@PathVariable String action,@RequestBody ManagedOnboardingReviewService.Decision body,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    if("activate".equals(action))return activation.activate(ServletAuthorization.principal(request).context(),id,body,actors.authenticationContextRef(request),request.getHeader("Authorization"));
    return service.humanAction(ServletAuthorization.principal(request).context(),id,action,body,actors.authenticationContextRef(request));
  }
  @PostMapping("/{id}/review/budget") public Map<String,Object> budget(@PathVariable UUID id,
      @RequestBody ManagedOnboardingReviewService.BudgetDecision body,HttpServletRequest request){
    actors.requireHuman(request,"ouf.onboarding.configuration.write");
    return service.grantReadinessBudget(ServletAuthorization.principal(request).context(),id,body);
  }
}

