package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.SourceApiThs.*;
import com.fasterxml.jackson.databind.JsonNode;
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
  @org.springframework.beans.factory.annotation.Autowired private CsvBinding binding;
  private final RowExchange exchange;
  RowExchangeApi(RowExchange exchange) { this.exchange=exchange; }

  @GetMapping(value="/api/internal/v1/onboarding/mapping-bundles/resolve",produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> resolve(HttpServletRequest request,@RequestParam(required=false) String bundleRef) {
    bind(request,bundleRef,"ouf.onboarding.configuration.read");
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(exchange.resolve(ServletAuthorization.principal(request).context(),bundleRef));
  }

  @GetMapping(value="/api/internal/v1/onboarding/mapping-evidence/resolve",produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> evidence(HttpServletRequest request,@RequestParam(required=false) String bundleRef) {
    bind(request,bundleRef,"ouf.onboarding.mapping-evidence.read");
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(exchange.evidence(ServletAuthorization.principal(request).context(),bundleRef));
  }

  private void bind(HttpServletRequest request,String ref,String cap) {
    String claim=binding.source(request,cap);
    if(!CsvBinding.singleParameter(request,"bundleRef",ref)
        || claim==null && request.getHeader("Idempotency-Key")!=null) throw new SecurityException();
    exchange.bind(ServletAuthorization.principal(request).context(),ref,claim,cap);
  }

  @PostMapping(value="/api/internal/v1/onboarding/lot-outcomes",consumes=MediaType.APPLICATION_JSON_VALUE,
      produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> receive(HttpServletRequest request) throws IOException {
    var actor=ServletAuthorization.principal(request).context();
    var event=RowModelService.request(request.getInputStream().readNBytes(2*1024*1024+1));
    var keys=java.util.Collections.list(request.getHeaders("Idempotency-Key"));
    var source=event.at("/lot/scope/sourceId").asText();
    var claim=binding.source(request,"ouf.onboarding.lot-outcome.write");
    if((claim==null)!=exchange.csvExecution(actor.tenantId(),source) || claim!=null && !claim.equals(source))
      throw new SecurityException();
    if(claim==null) {
      if(keys.size()!=1 || !keys.getFirst().equals(event.path("outcomeHash").textValue()) || request.getQueryString()!=null)
        throw new IllegalArgumentException("ROW_IDEMPOTENCY");
      if(!actor.tenantId().equals(event.at("/lot/scope/tenant").textValue()) || !actor.scopes().equals(java.util.Set.of("ouf.onboarding.lot-outcome.write")))
        throw new SecurityException();
    } else if(!keys.isEmpty() && (keys.size()!=1 || !keys.getFirst().equals(event.path("outcomeHash").textValue()))) {
      return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).build();
    }
    var receipt=exchange.receive(actor,event);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
  }

  @GetMapping("/trusted-human/onboarding/row-model/{analysisId}/lots/{lotId}")
  ResponseEntity<String> report(HttpServletRequest request,@PathVariable UUID analysisId,@PathVariable UUID lotId) {
    var report=exchange.report(principal(request),analysisId,lotId);
    return page("Rapporto del lotto","<h2>Esito di Ingestion · "+esc(report.path("status").asText())+"</h2>"
        +(report.path("conflict").asBoolean()?"<p>Consegne discordanti. È necessario un riesame.</p>":"")
        +heldRows(report)
        +"<p>La visibilità è decisa da UDP e non è attestata da questo rapporto.</p>"
        +(report.path("assessmentUnavailable").asBoolean() || report.path("reviews").size()>report.path("proposals").size()?"<p>Valutazione dei distinti incompleta. Occorre la prova autorizzata.</p>":"")
        +"<p>Le misure si riferiscono alla revisione indicata. I codici irrisolti richiedono un riesame umano. "
        +"Nessuna mappa è stata aggiornata automaticamente.</p><pre>"+esc(report.toPrettyString())+"</pre>");
  }

  private static String heldRows(JsonNode report) {
    var counts=report.path("heldRows");
    long rows=counts.path("rows").asLong();
    if (rows==0) return "";
    long withoutId=counts.path("withoutId").asLong();
    String message=rows==1
        ? "1 riga è in quarantena perché contiene errori. Se quell’oggetto era già pubblicato e nessuno lo ha ritirato, resta visibile la sua ultima versione valida. Quando la fonte la manderà corretta entrerà da sola."
        : rows+" righe sono in quarantena perché contengono errori. Se quegli oggetti erano già pubblicati e nessuno li ha ritirati, resta visibile la loro ultima versione valida. Quando la fonte le manderà corrette entreranno da sole.";
    if (withoutId==1) message+=" Di 1 riga non si capisce a quale oggetto si riferisce.";
    if (withoutId>1) message+=" Di "+withoutId+" righe non si capisce a quali oggetti si riferiscono.";
    if (withoutId>0 || !counts.path("complete").asBoolean())
      message+=" Per prudenza restano visibili anche gli oggetti pubblicati che oggi non sono arrivati, "
          +"salvo quelli esclusi da una regola, ritirati o cancellati: alcuni potrebbero non esistere più.";
    return "<p>"+("COMPLETE".equals(report.path("status").asText())?"Aggiornamento concluso. ":"")+message+"</p>";
  }

  @ExceptionHandler(SecurityException.class)
  ResponseEntity<Void> denied() { return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build(); }
  @ExceptionHandler({IllegalArgumentException.class,ArithmeticException.class})
  ResponseEntity<?> invalid(RuntimeException failure,HttpServletRequest request) {
    var response=ResponseEntity.status(422).cacheControl(CacheControl.noStore());
    if(!"POST".equals(request.getMethod())) return response.build();
    if(failure instanceof RowExchange.RejectedOutcome conflict && conflict.registered()!=null)
      return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).body(java.util.Map.of(
          "code",conflict.getMessage(),"receiptRef",conflict.registered().receiptRef(),"outcomeHash",conflict.registered().outcomeHash()));
    String code=failure instanceof RowExchange.RejectedOutcome ? failure.getMessage()
        : "ROW_IDEMPOTENCY".equals(failure.getMessage()) ? "ROW_IDEMPOTENCY" : "OUTCOME_SCHEMA";
    return response.body(java.util.Map.of("code",code));
  }
}
