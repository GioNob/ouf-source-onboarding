package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.OwnerAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.application.SourceApiCadence;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** Only the authorized Ingestion producer may advance the practice after definitive handoff. */
@RestController
@RequestMapping("/api/internal/v1/onboarding/source-api/run-receipts")
public class SourceApiRunApi {
  public static final String REPORT = "ouf.source.api.run-receipt.report";
  private final SourceApiCadence cadence;
  @Value("${ouf.onboarding.row-control.periodic-gateway-sha256:}") private String peer="";
  @org.springframework.beans.factory.annotation.Autowired
  private it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry policies;

  SourceApiRunApi(SourceApiCadence cadence) { this.cadence = cadence; }

  @PostMapping(value="/{sourceId}",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> report(@PathVariable String sourceId,HttpServletRequest request) throws IOException {
    var owner = OwnerAuthorization.bind(request);
    var principal = owner.principal();
    if (principal.actorType() != PrincipalContext.ActorType.SERVICE) throw new SecurityException("ONB_INGESTION_SERVICE_REQUIRED");
    owner.require(REPORT, new ResourceContext("source", sourceId, principal.tenantId(), null, Map.of()));
    byte[] raw=request.getInputStream().readNBytes(65537);
    if (raw.length>65536) return ResponseEntity.status(413).cacheControl(CacheControl.noStore()).build();
    var body=RowModelService.request(raw);
    var receipt=new SourceApiCadence.RunReceipt(id(body,"publicationId"),body.path("publicationRef").textValue(),
        id(body,"receiptId"),id(body,"runId"),body.path("confirmedCheckpointRef").textValue(),
        body.path("positionConfirmed").booleanValue(),body.path("udpHandoffConfirmed").booleanValue());
    var result=cadence.observeRun(principal.tenantId(),sourceId,receipt,()->{
      RowAuthorityApi.verifyService(request,principal,REPORT,peer);
      policies.requirePeriodicReader(principal,sourceId,it.comune.trieste.ouf.onboarding.authorization.MappingReader.INGESTION_RUNTIME);
      if (!sourceId.equals(RowAuthorityApi.source())) throw new SecurityException();
      RowAuthorityApi.write(request,raw);
      if (body.size()!=7 || !body.path("confirmedCheckpointRef").isTextual()
          || !body.path("positionConfirmed").isBoolean() || !body.path("udpHandoffConfirmed").isBoolean())
        throw new IllegalArgumentException();
    });
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
  }

  private static UUID id(com.fasterxml.jackson.databind.JsonNode body,String field) {
    String text=body.path(field).asText("");
    var id=UUID.fromString(text);
    if (!id.toString().equals(text) || id.equals(new UUID(0,0))) throw new IllegalArgumentException();
    return id;
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Void> invalid() { return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build(); }
  @ExceptionHandler(SecurityException.class)
  ResponseEntity<Void> denied() { return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build(); }
  @ExceptionHandler(DomainFailure.class)
  ResponseEntity<Void> failure(DomainFailure failure) {
    return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore()).build();
  }
}
