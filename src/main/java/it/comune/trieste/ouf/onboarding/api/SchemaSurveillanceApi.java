package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.SchemaSurveillanceService;
import it.comune.trieste.ouf.onboarding.application.SourceApiSchemaNotices;
import it.comune.trieste.ouf.authorization.OwnerAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/onboarding/v1/sources/{sourceId}/schema-surveillance")
public class SchemaSurveillanceApi {
  private final SchemaSurveillanceService service;private final TrustedActorResolver actors;
  @org.springframework.beans.factory.annotation.Autowired private SourceApiSchemaNotices sourceApi;
  public SchemaSurveillanceApi(SchemaSurveillanceService service,TrustedActorResolver actors){this.service=service;this.actors=actors;}
  public record ReportRequest(@NotBlank String observedSchemaRef,String previousFingerprint,@NotBlank String observedFingerprint,@NotBlank String classification,Map<String,Object> detail){}
  @PostMapping ResponseEntity<Map<String,Object>> report(@PathVariable String sourceId,@Valid @RequestBody ReportRequest body,HttpServletRequest request){
    if (body.detail()!=null && body.detail().containsKey("incidentKey")) {
      var owner=OwnerAuthorization.bind(request);
      var producer=owner.principal();
      if (producer.actorType()!=PrincipalContext.ActorType.SERVICE) throw new SecurityException("ONB_INGESTION_SERVICE_REQUIRED");
      owner.require(SourceApiSchemaNotices.REPORT,new ResourceContext("source",sourceId,producer.tenantId(),null,Map.of()));
      return ResponseEntity.status(HttpStatus.CREATED).body(sourceApi.report(producer.tenantId(),sourceId,body.observedSchemaRef(),body.observedFingerprint(),body.detail()));
    }
    actors.actor(request);
    return ResponseEntity.status(HttpStatus.CREATED).body(service.report(sourceId,body.observedSchemaRef(),body.previousFingerprint(),body.observedFingerprint(),body.classification(),body.detail()));
  }
  @GetMapping List<Map<String,Object>> issues(@PathVariable String sourceId,HttpServletRequest request){actors.actor(request);return service.issues(sourceId);}
  @PostMapping("/{issueId}/resolve") Map<String,Object> resolve(@PathVariable String sourceId,@PathVariable UUID issueId,HttpServletRequest request){var actor=actors.actor(request);if(!"HUMAN_USER".equals(actor.type()))throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(HttpStatus.FORBIDDEN,"ONB_HUMAN_RESOLUTION_REQUIRED","Schema issue resolution requires HUMAN_USER");return service.resolve(sourceId,issueId);}
}
