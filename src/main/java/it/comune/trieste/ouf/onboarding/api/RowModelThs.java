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
        .append(esc(card.at("/proposal/reason").asText())).append("</p>");
    boolean v2="ouf.row-model.v2".equals(card.path("contract").asText());
    if (v2 && card.has("model")) {
      body.append("<h2>1. Che cosa rappresenta ogni riga?</h2><p>").append(esc(card.at("/model/plan/grain").asText()))
          .append("</p><h2>2. Quali campi e relazioni saranno pubblicati?</h2><ol>");
      for (var leaf:card.at("/model/plan/leaves")) {
        body.append("<li>").append(esc(leaf.path("field").asText())).append(" → ")
            .append(esc(leaf.at("/target/node").asText("escluso"))).append(" · ")
            .append(esc(leaf.at("/target/propertyIri").asText())).append(" — ").append(esc(leaf.path("reason").asText()));
        for (var alt:leaf.path("alternatives")) body.append("<p>Alternativa · ").append(esc(alt.path("fact").asText()))
            .append(" · Da chiarire · ").append(esc(alt.path("unknown").asText())).append("</p>");
        body.append("</li>");
      }
      body.append("</ol><h2>3. Confermi gli accessi e gli impegni sul lotto?</h2>");
    }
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
    if (card.has("candidate")) body.append("<h2>Revisione candidata alla conferma</h2>");
    for (var summary:card.path("codelists")) for (var leaf:card.at("/model/plan/leaves")) {
      if (!leaf.path("field").equals(summary.path("field"))) continue;
      var rule=leaf.at("/codelist/rule");
      var rows=summary.path("rows");
      var counts=summary.path("distinct");
      body.append("<h3>Vocabolario controllato · ").append(esc(leaf.path("field").asText())).append("</h3><p>")
          .append(esc(rule.at("/vocabulary/schemeIri").asText())).append(" · edizione ")
          .append(esc(rule.at("/vocabulary/edition").asText())).append(". Confronto per ")
          .append(esc(switch(rule.at("/match/criterion").asText()) {
            case "PAIR" -> "codice e descrizione del campo "+rule.at("/match/descriptionField").asText();
            case "NOTATION_LEVEL" -> "notazione al livello "+rule.at("/match/level").asText();
            case "LOCAL_MAP" -> "mappa locale governata";
            default -> "notazione";
          })).append(". ").append(esc(normalization(rule))).append(". Codici distinti riconosciuti ").append(counts.path("matched").asLong()).append(" su ")
          .append(counts.path("total").asLong()).append(". Righe valorizzate riconosciute ").append(rows.path("matched").asLong())
          .append(" su ").append(rows.path("total").asLong()-rows.path("missing").asLong())
          .append(" del primo lotto. Ambigui ").append(counts.path("ambiguous").asLong())
          .append(". In sospeso ").append(counts.path("unmatched").asLong())
          .append(". Gli originali restano riservati. Le altre informazioni saranno pubblicate. ")
          .append("Dopo un aggiornamento approvato i sospesi saranno verificati automaticamente.</p>");
    }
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
    body.append("</ul><p>Impronta ").append(e.configurationHash()).append("</p>");
    boolean pending = "VERIFICATO_SU_SCHEMA".equals(e.state());
    if (pending && !service.expires(e).isAfter(java.time.Instant.now()))
      return page("Scheda scaduta",body.append("<p>È necessaria una nuova verifica.</p>").toString());
    if (pending || "ATTESA_LOTTO".equals(e.state())) {
      var token = csrf(request);
      body.append("<form method=\"post\">").append(hidden(token.getParameterName(),token.getToken()))
          .append(hidden("expectedVersion",e.version())).append(hidden("configurationHash",e.configurationHash()));
      if (v2) {
        body.append("<fieldset><legend>Rettifica e nuova verifica</legend><label>Esito <select name=\"kind\">")
            .append("<option value=\"\">Scegli un esito</option><option>ATTESTED</option><option>ERROR</option><option>UNKNOWN</option>")
            .append("</select></label><label>Domanda <input name=\"question\"></label><label>Fonte <input name=\"source\"></label>");
        for (var leaf:card.at("/model/plan/leaves")) {
          var field=esc(leaf.get("field").asText());
          body.append("<label><input type=\"checkbox\" name=\"fields\" value=\"").append(field).append("\">").append(field).append("</label>");
        }
        body.append("</fieldset>");
      }
      body.append("<label>Motivo delle modifiche <textarea name=\"feedback\" maxlength=\"1024\" aria-describedby=\"chat-notice\"></textarea></label>")
          .append("<small id=\"chat-notice\">Il chatbot leggerà questa nota. Non scrivere nomi di persone o valori del file.</small>")
          .append("<button name=\"action\" value=\"changes\">Chiedi modifiche</button>");
      if (pending && card.has("candidate")) body.append("<p>Scadenza ").append(service.expires(e))
          .append("</p><button name=\"action\" value=\"confirm\">Conferma schema</button>");
      body.append("</form>");
    }
    return page("Revisione del piano su schema",body.toString());
  }

  private static String normalization(com.fasterxml.jackson.databind.JsonNode rule) {
    var n=rule.path("normalization");
    var steps=new java.util.ArrayList<String>();
    switch (n.path("spaces").asText()) {
      case "TRIM_ASCII" -> steps.add("elimina gli spazi esterni");
      case "COLLAPSE_ASCII" -> steps.add("riduci gli spazi multipli");
    }
    switch (n.path("case").asText()) {
      case "UPPER_ASCII" -> steps.add("converti in maiuscolo");
      case "LOWER_ASCII" -> steps.add("converti in minuscolo");
    }
    steps.add(switch (n.path("leadingZeros").asText()) {
      case "PAD_LEFT" -> "completa con zeri fino a "+n.path("width").asText()+" cifre";
      case "STRIP" -> "elimina gli zeri iniziali";
      default -> "conserva gli zeri iniziali";
    });
    var validity=rule.path("validity");
    return "Prima del confronto "+String.join(", ",steps)+". Data di riferimento "+
        validity.path("field").asText(validity.path("date").asText("giorno di osservazione"));
  }

  @PostMapping(consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE)
  ResponseEntity<Void> decide(HttpServletRequest request, @PathVariable UUID practice, @PathVariable UUID analysis,
      @RequestParam int expectedVersion, @RequestParam String configurationHash, @RequestParam String action,
      @RequestParam(defaultValue="") String feedback) {
    csrf(request);
    var input=new LinkedHashMap<String,Object>();
    for (String key:List.of("kind","source","question")) input.put(key,request.getParameter(key));
    input.put("fields",request.getParameterValues("fields"));
    service.decide(principal(request),new Scope(practice,analysis),expectedVersion,configurationHash,action,feedback,input);
    return ResponseEntity.status(HttpStatus.SEE_OTHER).cacheControl(CacheControl.noStore())
        .location(java.net.URI.create(RowModelService.THS+practice+"/"+analysis)).build();
  }

  @ExceptionHandler({SecurityException.class,IllegalArgumentException.class,DomainFailure.class})
  ResponseEntity<?> failed(RuntimeException e) {
    int status = e instanceof DomainFailure d ? d.status().value() : e instanceof SecurityException ? 403 : 400;
    var reply = ResponseEntity.status(status);
    if (e instanceof DomainFailure wait) ProblemHandler.waiting(reply,wait);
    return reply.cacheControl(CacheControl.noStore()).body("Operazione non consentita. Riapri la scheda.");
  }
}
