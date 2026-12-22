package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.SourceApiThs.*;
import it.comune.trieste.ouf.onboarding.application.RowModelArchive.Scope;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(RowModelService.THS+"{practice}/{analysis}")
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.authorization.ths.enabled"}, havingValue="true")
public class RowModelThs {
  private final RowModelService service;
  RowModelThs(RowModelService service) { this.service = service; }

  @GetMapping
  ResponseEntity<String> review(HttpServletRequest request, @PathVariable UUID practice, @PathVariable UUID analysis) {
    var e = service.card(principal(request),new Scope(practice,analysis));
    var card = e.material();
    var body = new StringBuilder("<p>Fonte ").append(esc(e.sourceId())).append(" · Revisione ")
        .append(card.get("revision").intValue()).append(" · ").append(esc(e.state())).append("</p>");
    if (card.has("feedback")) body.append("<p>").append(esc(card.get("feedback").asText())).append("</p>");
    if (card.has("proposal")) body.append("<h2>Proposta</h2><p>")
        .append(esc(card.at("/proposal/reason").asText())).append("</p><pre>")
        .append(esc(card.get("proposal").toPrettyString())).append("</pre>");
    int choice=card.at("/proposal/index").asInt(-1);
    if (choice>=0) {
      body.append("<h3>Rettifica da decidere</h3><ul>");
      for (var leaf : card.at("/model/plan/leaves")) {
        var alternative=leaf.path("alternatives").path(choice);
        if (alternative.isMissingNode()) continue;
        body.append("<li>").append(esc(leaf.get("field").asText())).append(" · ")
            .append(esc(leaf.at("/target/propertyIri").asText())).append(" → ")
            .append(esc(alternative.at("/target/propertyIri").asText())).append("</li>");
      }
      body.append("</ul><p>Chiedi modifiche applicherà questa lettura e richiederà una nuova verifica.</p>");
    }
    if (card.has("candidate")) body.append("<h2>Revisione candidata alla conferma</h2><pre>")
        .append(esc(card.get("candidate").toPrettyString())).append("</pre>");
    if (card.has("policy")) body.append("<h2>Politiche della fonte e catalogo</h2><pre>")
        .append(esc(card.get("policy").toPrettyString())).append(" · ")
        .append(esc(card.path("generation").asText())).append("</pre>");
    if (!card.has("model") || "PROJECTED".equals(e.state()) || "CHANGES_REQUESTED".equals(e.state())) return page("Schema in attesa di verifica",body.toString());
    body.append("<p>La conferma lascia il piano in attesa del lotto. Nessuna acquisizione verrà avviata.</p>")
        .append("<h2>Campi e accesso</h2><ul>");
    for (var l : card.at("/model/plan/leaves")) {
      body.append("<li>").append(esc(l.get("field").asText())).append(" · ").append(esc(l.get("action").asText()))
          .append(" · ").append(esc(l.get("dataAccessLabel").asText())).append(" — ")
          .append(esc(l.get("accessReason").asText())).append("</li>");
    }
    body.append("</ul><h2>Verifiche rinviate al lotto</h2><ul>");
    for (var r : card.at("/model/result/rules")) if (r.has("obligation"))
      body.append("<li>").append(esc(r.get("owner").asText())).append(" · ").append(esc(r.get("obligation").asText())).append("</li>");
    body.append("</ul><details><summary>Piano, prove e parametri di estrazione</summary><pre>")
        .append(esc(card.get("model").toPrettyString())).append("\n").append(esc(card.get("extraction").toPrettyString()))
        .append("</pre></details><p>Impronta ").append(e.configurationHash()).append("</p>");
    boolean pending = "VERIFICATO_SU_SCHEMA".equals(e.state());
    if (pending && !service.expires(e).isAfter(java.time.Instant.now()))
      return page("Scheda scaduta",body.append("<p>È necessaria una nuova verifica.</p>").toString());
    if (pending || "ATTESA_LOTTO".equals(e.state())) {
      var token = csrf(request);
      body.append("<form method=\"post\">").append(hidden(token.getParameterName(),token.getToken()))
          .append(hidden("expectedVersion",e.version())).append(hidden("configurationHash",e.configurationHash()))
          .append("<label>Motivo delle modifiche <textarea name=\"feedback\" maxlength=\"1024\"></textarea></label>")
          .append("<button name=\"action\" value=\"changes\">Chiedi modifiche</button>");
      if (pending && card.has("candidate")) body.append("<p>Scadenza ").append(service.expires(e))
          .append("</p><button name=\"action\" value=\"confirm\">Conferma schema</button>");
      body.append("</form>");
    }
    return page("Revisione del piano su schema",body.toString());
  }

  @PostMapping(consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE)
  ResponseEntity<Void> decide(HttpServletRequest request, @PathVariable UUID practice, @PathVariable UUID analysis,
      @RequestParam int expectedVersion, @RequestParam String configurationHash, @RequestParam String action,
      @RequestParam(defaultValue="") String feedback) {
    csrf(request);
    service.decide(principal(request),new Scope(practice,analysis),expectedVersion,configurationHash,action,feedback);
    return ResponseEntity.status(HttpStatus.SEE_OTHER).cacheControl(CacheControl.noStore())
        .location(java.net.URI.create(RowModelService.THS+practice+"/"+analysis)).build();
  }

  @ExceptionHandler({SecurityException.class,IllegalArgumentException.class,DomainFailure.class})
  ResponseEntity<?> failed(RuntimeException e) {
    int status = e instanceof DomainFailure d ? d.status().value() : e instanceof SecurityException ? 403 : 400;
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body("Operazione non consentita. Riapri la scheda.");
  }
}
