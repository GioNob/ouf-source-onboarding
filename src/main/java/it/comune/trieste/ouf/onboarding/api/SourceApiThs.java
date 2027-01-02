package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.ManagedActivationCoordinator;
import it.comune.trieste.ouf.onboarding.application.PageWindow;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.application.SourceApiCadence;
import it.comune.trieste.ouf.onboarding.application.SourceApiConversation;
import it.comune.trieste.ouf.onboarding.application.SourceApiSchema;
import it.comune.trieste.ouf.onboarding.application.SourceApiSchemaNotices;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;

@RestController
@RequestMapping("/trusted-human/onboarding/source-api")
@ConditionalOnProperty(name = "ouf.authorization.ths.enabled", havingValue = "true")
public class SourceApiThs {
  private static final String ROOT = "/trusted-human/onboarding/source-api";
  private static final String ACCESS_LABEL_OPTIONS = List.of("OPEN","ANONYMOUS","PERSONAL","SENSITIVE","RESTRICTED")
      .stream().map(label -> "<option" + (label.equals(SourceApiSchema.PROPOSED_ACCESS_LABEL) ? " selected" : "")
          + ">" + label + "</option>").collect(Collectors.joining());
  private final SourceApiConversation conversation;
  private final SourceApiCadence cadence;
  private final ManagedActivationCoordinator activation;
  private final OAuth2AuthorizedClientService clients;
  private final TrustedActorResolver actors;
  private final SourceApiSchemaNotices notices;

  SourceApiThs(SourceApiConversation conversation, SourceApiCadence cadence, ManagedActivationCoordinator activation,
      OAuth2AuthorizedClientService clients, TrustedActorResolver actors, SourceApiSchemaNotices notices) {
    this.conversation = conversation;
    this.cadence = cadence;
    this.activation = activation;
    this.clients = clients;
    this.actors = actors;
    this.notices = notices;
  }

  @GetMapping("/notices")
  ResponseEntity<String> notices(HttpServletRequest request) {
    var actor=principal(request);
    String after=request.getParameter("after");
    if (after!=null && (request.getParameterValues("after").length!=1 ||
        !after.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))) return ResponseEntity.badRequest().build();
    var rows=after==null?notices.visible(actor,21):notices.visible(actor,21,UUID.fromString(after));
    var window=PageWindow.of(rows,20);
    String returnPage = PermissionThsSecurity.takeReturnPage(request);
    String resume = returnPage == null || returnPage.equals(request.getRequestURI()) ? ""
        : "<p><a href=\"" + esc(returnPage) + "\">Continua alla pagina richiesta</a></p>";
    if (rows.isEmpty() && after!=null) return page("Avvisi sulle fonti API",
        "<p>Nessun altro avviso accessibile. <a href=\""+ROOT+"/notices\">Torna all’inizio</a></p>"+resume);
    if (rows.isEmpty()) return page("Avvisi sulle fonti API", "<p>Nessun avviso aperto per le fonti accessibili.</p>" + resume);
    var body = new StringBuilder("<ul>");
    for (var row : window.items()) {
      body.append("<li><strong>").append(esc(row.get("collection"))).append("</strong> ")
          .append(esc(row.get("sourceName"))).append("<p>Bloccata dal ").append(esc(row.get("since")))
          .append("</p><p>Posizione congelata ").append(esc(row.get("previousCheckpointRef"))).append("</p>");
      if (row.get("positionExpiresAt") != null)
        body.append("<p>Scadenza della posizione ").append(esc(row.get("positionExpiresAt"))).append("</p>");
      if (row.get("schemaDifference") instanceof Map<?,?> diff) {
        body.append("<p>Schema osservato ").append(esc(diff.get("observedSchemaVersion"))).append("</p><p>Campi aggiunti ")
            .append(esc(diff.get("addedFields"))).append("</p><p>Campi modificati ").append(esc(diff.get("changedFields")))
            .append("</p><p>Campi rimossi ").append(esc(diff.get("removedFields"))).append("</p>");
      }
      if ("REVISE_ONBOARDING".equals(row.get("nextAction"))) {
        var csrf=csrf(request);
        body.append("<form method=\"post\" action=\"").append(ROOT).append("/notices/").append(row.get("noticeId"))
            .append("/review\">").append(hidden(csrf.getParameterName(),csrf.getToken()));
        if (notices.provenancePublicationEnabled()) body.append("""
            <fieldset><legend>Colonne di provenienza della riga (facoltative)</legend>
            <label>Nome colonna URL <input name="sourceUrlField" maxlength="256"></label>
            <label>Accesso proposto per la colonna URL <select name="sourceUrlAccessLabel">%s</select></label>
            <label>Nome colonna data di consultazione <input name="consultedOnField" maxlength="256"></label>
            <label>Accesso proposto per la colonna data di consultazione <select name="consultedOnAccessLabel">%s</select></label>
            </fieldset>
            """.formatted(ACCESS_LABEL_OPTIONS,ACCESS_LABEL_OPTIONS));
        body.append("<button>Rivedi onboarding</button></form>");
      } else body.append("<p>Posizione persa. Apri il recupero governato.</p>");
      body.append("</li>");
    }
    body.append("</ul>");
    if (window.more()) body.append("<p>Ci sono altri avvisi. <a href=\"").append(ROOT)
        .append("/notices?after=").append(esc(window.items().getLast().get("noticeId"))).append("\">Pagina successiva</a></p>");
    if (after!=null) body.append("<a href=\"").append(ROOT).append("/notices\">Torna all’inizio</a>");
    return page("Avvisi sulle fonti API", body.append(resume).toString());
  }

  @PostMapping("/notices/{id}/review")
  ResponseEntity<Void> prepareNoticeReview(@PathVariable UUID id,
      @RequestParam(defaultValue="") String sourceUrlField,@RequestParam(defaultValue="") String consultedOnField,
      @RequestParam(defaultValue="") String sourceUrlAccessLabel,@RequestParam(defaultValue="") String consultedOnAccessLabel,
      HttpServletRequest request) {
    var rules=new java.util.ArrayList<it.comune.trieste.ouf.onboarding.application.SourceApiSchemaComparison.Provenance>();
    if (!sourceUrlField.isBlank()) rules.add(new it.comune.trieste.ouf.onboarding.application.SourceApiSchemaComparison.Provenance(
        sourceUrlField,"SOURCE_URL","ROW",sourceUrlAccessLabel));
    if (!consultedOnField.isBlank()) rules.add(new it.comune.trieste.ouf.onboarding.application.SourceApiSchemaComparison.Provenance(
        consultedOnField,"CONSULTED_ON","ROW",consultedOnAccessLabel));
    var review=notices.prepareVisible(principal(request),id,CorrelationFilter.get(request),rules);
    return redirect(ROOT+"/review/"+review);
  }

  @GetMapping("/credential/{id}")
  ResponseEntity<String> credential(@PathVariable UUID id, HttpServletRequest request) {
    var card = conversation.credentialCard(principal(request), id);
    String prefix = ROOT + "/api/credential/" + id;
    var csrf = csrf(request);
    String body;
    if ("BINDING_AVAILABLE".equals(card.get("state"))) body = "<p>Credenziale registrata. Puoi riprendere la pratica.</p>";
    else if ("CUSTODY_PENDING".equals(card.get("state"))) {
      body = """
          <p>Verifica l’esito del deposito prima di proseguire.</p>
          <form action="%s/reconcile" method="post">%s<button>Verifica il deposito</button></form>
          """.formatted(prefix, hidden(csrf.getParameterName(), csrf.getToken()));
    } else if (!Instant.parse((String)card.get("expiresAt")).isAfter(Instant.now())) {
      body = "<p>Il modulo è scaduto. Riapri la pratica.</p>";
    } else {
      body = """
          <p>Inserisci la credenziale solo qui. Non incollarla in chat.</p>
          <form action="%s" method="post" data-csrf-header="%s" data-csrf-token="%s" id="source-credential">
            <label for="credential">Credenziale</label>
            <input id="credential" type="password" autocomplete="off" required maxlength="8192">
            <button type="submit">Salva credenziale</button>
            <p id="source-credential-feedback" role="status"></p>
          </form><script src="%s/form.js" defer></script>
          """.formatted(prefix, esc(csrf.getHeaderName()), esc(csrf.getToken()), ROOT);
    }
    return page("Credenziale della fonte", body);
  }

  @GetMapping("/credential")
  ResponseEntity<String> credentialEntry(HttpServletRequest request) {
    var state = conversation.open(principal(request), null, null);
    if (state.get("reviewUrl") instanceof String url) {
      var path = java.net.URI.create(url).getPath();
      if (path.startsWith(ROOT + "/credential/"))
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create(path)).cacheControl(CacheControl.noStore()).build();
    }
    return page("Credenziale della fonte", "<p>Apri o seleziona la pratica dalla conversazione OUF, poi usa il modulo associato.</p>");
  }

  @GetMapping("/form.js")
  ResponseEntity<byte[]> javascript(HttpServletRequest request) throws IOException {
    principal(request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.valueOf("text/javascript"))
        .header("X-Content-Type-Options","nosniff").body(ThsAssets.read("source-api-credential.js"));
  }

  @PostMapping(value = "/api/credential/{id}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  ResponseEntity<Void> store(@PathVariable UUID id, HttpServletRequest request) throws IOException {
    var p = principal(request);
    conversation.credentialCard(p, id);
    byte[] value = request.getInputStream().readNBytes(8193);
    try {
      if (value.length == 0 || value.length > 8192) throw invalid();
      for (byte b : value) if (b < 33 || b > 126) throw invalid();
      conversation.storeCredential(p, id, value);
      return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    } finally {
      Arrays.fill(value, (byte)0);
    }
  }

  @PostMapping("/api/credential/{id}/reconcile")
  ResponseEntity<Void> reconcile(@PathVariable UUID id, HttpServletRequest request) {
    conversation.reconcileCredential(principal(request), id);
    return redirect(ROOT + "/credential/" + id);
  }

  @GetMapping("/time-zero/{id}")
  ResponseEntity<String> timeZero(@PathVariable UUID id, HttpServletRequest request) {
    var card = cadence.card(principal(request), id);
    var csrf = csrf(request);
    var prefix = ROOT + "/api/time-zero/" + id;
    String summary = "<p>Collezione <strong>" + esc(card.get("collection")) + "</strong></p><p>Cadenza "
        + esc(card.get("pollInterval")) + "</p>";
    if (card.get("installMessage") instanceof String message)
      return page(Boolean.TRUE.equals(card.get("installStopped")) ? "Modello non attivato" : "Modello in attesa",
          summary + "<p>" + esc(message) + "</p>");
    if (Boolean.TRUE.equals(card.get("published"))) return page("Prima acquisizione confermata", summary);
    if ("DEFERRED".equals(card.get("decision"))) return page("Prima acquisizione rinviata", summary);
    if (!Boolean.TRUE.equals(card.get("publicationEnabled")))
      return page("Prima acquisizione in attesa", summary + "<p>La conferma sarà disponibile dopo l’aggiornamento del feed.</p>");
    if (!card.containsKey("decision") && !Instant.parse((String)card.get("expiresAt")).isAfter(Instant.now()))
      return page("Conferma scaduta", summary + "<p>La prima acquisizione resta in attesa.</p>");
    String fields = hidden(csrf.getParameterName(), csrf.getToken()) + hidden("publicationRef", card.get("publicationRef"));
    String defer = card.containsKey("decision") ? "" : "<button name=\"decision\" value=\"defer\">Rinvia</button>";
    return page("Avviare ora la prima acquisizione?", summary + """
        <form action="%s" method="post">%s
          <button name="decision" value="confirm">%s</button>%s
        </form>
        """.formatted(prefix, fields, card.containsKey("decision") ? "Riprendi l’avvio" : "Avvia", defer));
  }

  @GetMapping("/review/{id}")
  ResponseEntity<Void> review(@PathVariable UUID id, HttpServletRequest request) {
    principal(request);
    return redirect("/trusted-human/onboarding/?challenge=" + id);
  }

  @PostMapping("/api/time-zero/{id}")
  ResponseEntity<Void> decide(@PathVariable UUID id, @RequestParam String publicationRef, @RequestParam String decision,
      HttpServletRequest request) {
    var p = principal(request);
    if (!"confirm".equals(decision) && !"defer".equals(decision)) throw invalid();
    var context = actors.authenticationContextRef(request);
    var login = (OAuth2AuthenticationToken)SecurityContextHolder.getContext().getAuthentication();
    var session = clients.loadAuthorizedClient(login.getAuthorizedClientRegistrationId(), login.getName());
    if (context == null || context.isBlank() || session == null) throw new SecurityException("THS_SESSION_EXPIRED");
    var receipt = cadence.decide(p, id, publicationRef, "confirm".equals(decision));
    if (receipt.activate()) activation.activate(p, receipt.challenge(),
        new ManagedOnboardingReviewService.Decision(receipt.hash(), receipt.lockVersion()), context,
        "Bearer " + session.getAccessToken().getTokenValue());
    return redirect(ROOT + "/time-zero/" + id);
  }

  static PrincipalContext principal(HttpServletRequest request) {
    if (!Boolean.TRUE.equals(request.getAttribute("ouf.permissionThsSession"))
        || !(SecurityContextHolder.getContext().getAuthentication() instanceof OAuth2AuthenticationToken))
      throw new SecurityException("THS_SESSION_REQUIRED");
    var p = ServletAuthorization.principal(request).context();
    if (p.actorType() != PrincipalContext.ActorType.HUMAN) throw new SecurityException("THS_SESSION_REQUIRED");
    return p;
  }

  static CsrfToken csrf(HttpServletRequest request) {
    if (request.getAttribute(CsrfToken.class.getName()) instanceof CsrfToken token) return token;
    throw new SecurityException("THS_CSRF_REQUIRED");
  }

  static String esc(Object value) { return HtmlUtils.htmlEscape(String.valueOf(value)); }
  static String hidden(String name, Object value) {
    return "<input type=\"hidden\" name=\"" + esc(name) + "\" value=\"" + esc(value) + "\">";
  }

  static ResponseEntity<String> page(String title, String body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
        .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff")
        .header("Content-Security-Policy", "default-src 'none'; script-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
        .body("""
            <!doctype html><html lang="it"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>%s</title><main><h1>%s</h1>%s</main></html>
            """.formatted(title, title, body));
  }

  private static ResponseEntity<Void> redirect(String path) {
    return ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create(path)).cacheControl(CacheControl.noStore()).build();
  }

  @ExceptionHandler(DomainFailure.class) ResponseEntity<?> domain(DomainFailure failure) {
    return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore()).body(Map.of("code", failure.code()));
  }

  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied() {
    return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).body(Map.of("code", "THS_ACCESS_DENIED"));
  }

  @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<?> malformed() {
    return domain(invalid());
  }

  private static DomainFailure invalid() {
    return new DomainFailure(HttpStatus.BAD_REQUEST, "ONB_API_THS_INPUT_INVALID", "Input non valido");
  }
}
