package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.SourceApiRecovery;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/onboarding/v1/source-api/recovery")
public class SourceApiRecoveryApi {
  private final SourceApiRecovery recovery;
  public SourceApiRecoveryApi(SourceApiRecovery recovery) { this.recovery=recovery; }

  @PostMapping("/{incidentId}/budget")
  public Map<String,Object> budget(@PathVariable UUID incidentId,@RequestBody SourceApiRecovery.Budget decision,HttpServletRequest request) {
    TrustedWriteProof.require(request);
    return recovery.renew(ServletAuthorization.principal(request).context(),incidentId,decision);
  }
}
