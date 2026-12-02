package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.OwnerAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.application.SourceApiCadence;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/** Only the authorized Ingestion producer may advance the practice after definitive handoff. */
@RestController
@RequestMapping("/api/internal/v1/onboarding/source-api/run-receipts")
public class SourceApiRunApi {
  public static final String REPORT = "ouf.source.api.run-receipt.report";
  private final SourceApiCadence cadence;

  SourceApiRunApi(SourceApiCadence cadence) { this.cadence = cadence; }

  @PostMapping("/{sourceId}")
  Map<String,Object> report(@PathVariable String sourceId, @RequestBody SourceApiCadence.RunReceipt receipt, HttpServletRequest request) {
    var owner = OwnerAuthorization.bind(request);
    var principal = owner.principal();
    if (principal.actorType() != PrincipalContext.ActorType.SERVICE) throw new SecurityException("ONB_INGESTION_SERVICE_REQUIRED");
    owner.require(REPORT, new ResourceContext("source", sourceId, principal.tenantId(), null, Map.of()));
    return cadence.observeRun(principal.tenantId(), sourceId, receipt);
  }
}
