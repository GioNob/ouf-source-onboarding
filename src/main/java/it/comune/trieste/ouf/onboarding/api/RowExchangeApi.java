package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.SourceApiThs.*;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.RowExchange;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
class RowExchangeApi {
  private final RowExchange exchange;
  RowExchangeApi(RowExchange exchange) { this.exchange=exchange; }

  @GetMapping(value="/api/internal/v1/onboarding/mapping-bundles/resolve",produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> resolve(HttpServletRequest request,@RequestParam String bundleRef) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(exchange.resolve(ServletAuthorization.principal(request).context(),bundleRef));
  }

  @GetMapping(value="/api/internal/v1/onboarding/mapping-evidence/resolve",produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> evidence(HttpServletRequest request,@RequestParam String bundleRef) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(exchange.evidence(ServletAuthorization.principal(request).context(),bundleRef));
  }

  @PostMapping(value="/api/internal/v1/onboarding/lot-outcomes",consumes=MediaType.APPLICATION_JSON_VALUE,
      produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> receive(HttpServletRequest request) throws IOException {
    var actor=ServletAuthorization.principal(request).context();
    var event=RowModelService.request(request.getInputStream().readNBytes(2*1024*1024+1));
    var keys=java.util.Collections.list(request.getHeaders("Idempotency-Key"));
    var source=event.at("/lot/scope/sourceId").asText();
    if(exchange.csvExecution(actor.tenantId(),source)) {
      if(keys.size()!=1 || !keys.getFirst().equals(event.path("outcomeHash").textValue()) || request.getQueryString()!=null)
        throw new IllegalArgumentException("ROW_IDEMPOTENCY");
      if(!RowAuthorityApi.source().equals(source) || !actor.scopes().equals(java.util.Set.of("ouf.onboarding.lot-outcome.write")))
        throw new SecurityException();
    }
    var receipt=exchange.receive(actor,event);
    if (receipt==null) return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).build();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
  }

  @GetMapping("/trusted-human/onboarding/row-model/{analysisId}/lots/{lotId}")
  ResponseEntity<String> report(HttpServletRequest request,@PathVariable UUID analysisId,@PathVariable UUID lotId) {
    var report=exchange.report(principal(request),analysisId,lotId);
    return page("Rapporto del lotto","<h2>Esito di Ingestion · "+esc(report.path("status").asText())+"</h2>"
        +(report.path("conflict").asBoolean()?"<p>Consegne discordanti. È necessario un riesame.</p>":"")
        +"<p>La visibilità è decisa da UDP e non è attestata da questo rapporto.</p>"
        +(report.path("assessmentUnavailable").asBoolean() || report.path("reviews").size()>report.path("proposals").size()?"<p>Valutazione dei distinti incompleta. Occorre la prova autorizzata.</p>":"")
        +"<p>Le misure si riferiscono alla revisione indicata. I codici irrisolti richiedono un riesame umano. "
        +"Nessuna mappa è stata aggiornata automaticamente.</p><pre>"+esc(report.toPrettyString())+"</pre>");
  }

  @ExceptionHandler(SecurityException.class)
  ResponseEntity<Void> denied() { return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build(); }
  @ExceptionHandler({IllegalArgumentException.class,ArithmeticException.class})
  ResponseEntity<Void> invalid() { return ResponseEntity.status(422).cacheControl(CacheControl.noStore()).build(); }
}
