package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.onboarding.application.SchemaSurveillanceService;
import it.comune.trieste.ouf.onboarding.application.SourceApiSchemaNotices;
import it.comune.trieste.ouf.authorization.OwnerAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import jakarta.servlet.http.HttpServletRequest;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/onboarding/v1/sources/{sourceId}/schema-surveillance")
public class SchemaSurveillanceApi {
  private final SchemaSurveillanceService service;private final TrustedActorResolver actors;
  @org.springframework.beans.factory.annotation.Autowired private SourceApiSchemaNotices sourceApi;
  @org.springframework.beans.factory.annotation.Autowired private ObjectMapper json;
  @org.springframework.beans.factory.annotation.Autowired private it.comune.trieste.ouf.onboarding.domain.CanonicalHash hashes;
  public SchemaSurveillanceApi(SchemaSurveillanceService service,TrustedActorResolver actors){this.service=service;this.actors=actors;}
  public record ReportRequest(String observedSchemaRef,String previousFingerprint,String observedFingerprint,String classification,Map<String,Object> detail){}
  @PostMapping ResponseEntity<Map<String,Object>> report(@PathVariable String sourceId,@RequestBody byte[] raw,HttpServletRequest request) {
    JsonNode payload;
    try {
      payload=json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
          DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
    } catch (java.io.IOException invalid) {
      throw malformed();
    }
    if (payload==null || !payload.isObject()) throw malformed();
    var keys=Collections.list(request.getHeaders("Idempotency-Key"));
    if(keys.size()>1 || !keys.isEmpty() && keys.getFirst().isBlank()) throw malformed();
    if (payload.has("incidentKey") || payload.has("state")) {
      var producer=ingestion(request,sourceId);
      if (raw.length>65536 || !payload.path("observedAt").isTextual()
          || payload.has("observationPolls") && (!payload.path("observationPolls").isIntegralNumber()
          || !payload.path("observationPolls").canConvertToLong())) throw malformed();
      SourceApiSchemaNotices.Signal signal=decode(payload,SourceApiSchemaNotices.Signal.class);
      return ResponseEntity.ok(deliver(request,sourceId,keys,raw,()->sourceApi.signal(producer.tenantId(),sourceId,signal)));
    }
    var body=decode(payload,ReportRequest.class);
    if (body==null || blank(body.observedSchemaRef()) || blank(body.observedFingerprint()) || blank(body.classification()))
      throw malformed();
    if (body.detail()!=null && body.detail().containsKey("incidentKey")) {
      var producer=ingestion(request,sourceId);
      return ResponseEntity.status(HttpStatus.CREATED).body(deliver(request,sourceId,keys,raw,
          ()->sourceApi.report(producer.tenantId(),sourceId,body.observedSchemaRef(),body.observedFingerprint(),body.detail())));
    }
    actors.actor(request);
    return ResponseEntity.status(HttpStatus.CREATED).body(deliver(request,sourceId,keys,raw,
        ()->service.report(sourceId,body.observedSchemaRef(),body.previousFingerprint(),body.observedFingerprint(),body.classification(),body.detail())));
  }
  private Map<String,Object> deliver(HttpServletRequest request,String source,List<String> keys,byte[] raw,
                                      java.util.function.Supplier<Map<String,Object>> effect) {
    if(keys.isEmpty()) return effect.get();
    var p=it.comune.trieste.ouf.authorization.ServletAuthorization.principal(request).context();
    var owner=p.actorType()==PrincipalContext.ActorType.SERVICE?p.servicePrincipalId():p.subjectId();
    String delivery=hashes.of(List.of(p.tenantId(),p.actorType().name(),owner,source,keys.getFirst()));
    return service.deliver(delivery,hashes.ofBytes(raw),effect);
  }
  private <T> T decode(JsonNode payload,Class<T> type) {
    try {
      return json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT).readValue(payload.traverse(json));
    } catch (java.io.IOException invalid) {
      throw malformed();
    }
  }
  private PrincipalContext ingestion(HttpServletRequest request,String sourceId) {
    var owner=OwnerAuthorization.bind(request);
    var producer=owner.principal();
    sourceApi.requireIngestion(producer);
    if (!producer.scopes().contains(SourceApiSchemaNotices.REPORT+":"+producer.tenantId()+":"+sourceId))
      throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_API_AUTHORIZATION_DENIED","Schema report grant required");
    if (!owner.decide(SourceApiSchemaNotices.REPORT,new ResourceContext("source",sourceId,producer.tenantId(),null,Map.of())).allowed())
      throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_API_AUTHORIZATION_DENIED","Schema report grant required");
    return producer;
  }
  private static DomainFailure malformed() {
    return new DomainFailure(HttpStatus.BAD_REQUEST,"ONB_SCHEMA_SURVEILLANCE_INVALID","Invalid schema report");
  }
  private static boolean blank(String value) { return value==null || value.isBlank(); }
  @GetMapping List<Map<String,Object>> issues(@PathVariable String sourceId,HttpServletRequest request){actors.actor(request);return service.issues(sourceId);}
  @PostMapping("/{issueId}/resolve") Map<String,Object> resolve(@PathVariable String sourceId,@PathVariable UUID issueId,HttpServletRequest request){var actor=actors.actor(request);if(!"HUMAN_USER".equals(actor.type()))throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(HttpStatus.FORBIDDEN,"ONB_HUMAN_RESOLUTION_REQUIRED","Schema issue resolution requires HUMAN_USER");return service.resolve(sourceId,issueId);}
}
