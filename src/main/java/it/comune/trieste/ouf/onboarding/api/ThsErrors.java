package it.comune.trieste.ouf.onboarding.api;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.http.ResponseEntity;

/** Scoped rendering for container/MVC errors, including missing THS routes. */
@Configuration(proxyBeanMethods=false)
class ThsErrors {
  @Bean FilterRegistrationBean<Filter> thsErrorPages() {
    Filter filter = (request, response, chain) -> {
      var r = (HttpServletRequest) request;
      var uri = (String) r.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
      var status = (Integer) r.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
      if (uri != null && uri.startsWith(r.getContextPath() + "/trusted-human/") &&
          status != null && isPage(r, uri)) {
        page((HttpServletResponse) response, status);
      } else {
        chain.doFilter(request, response);
      }
    };
    var bean = new FilterRegistrationBean<>(filter);
    bean.setDispatcherTypes(DispatcherType.ERROR);
    bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return bean;
  }

  static boolean isPage(HttpServletRequest r, String uri) {
    String accept = r.getHeader("Accept");
    String path = uri.substring(r.getContextPath().length());
    return path.startsWith("/trusted-human/") && "GET".equals(r.getMethod()) && !path.contains("/api/") && !path.endsWith("/api") &&
        !path.equals("/trusted-human/managed-files/session") && !path.endsWith(".js") && !path.endsWith(".css") &&
        (accept == null || accept.contains("text/html") || accept.contains("application/xhtml+xml") || accept.contains("*/*"));
  }

  static void respond(HttpServletRequest r, HttpServletResponse s, int status) throws IOException {
    if (isPage(r, r.getRequestURI())) {
      page(s, status);
      return;
    }
    String code = switch (status) {
      case 401 -> "THS_SESSION_EXPIRED";
      case 403 -> "THS_ACCESS_DENIED";
      default -> "THS_UNAVAILABLE";
    };
    s.setStatus(status);
    s.setHeader("Cache-Control", "no-store");
    s.setContentType("application/json");
    s.getWriter().write("{\"code\":\"" + code + "\"}");
  }

  static void page(HttpServletResponse response, int status) throws IOException {
    String hint=response.getHeader("Retry-After");
    int seconds=hint==null?0:it.comune.trieste.ouf.onboarding.application.RowRetry.hint(java.util.List.of(hint),java.time.Instant.now());
    var page = html(status,!"invalid".equals(response.getHeader("X-OUF-Startup")),seconds);
    response.setStatus(status);
    page.getHeaders().forEach((name, values) -> response.setHeader(name, values.getFirst()));
    response.setContentType("text/html;charset=UTF-8");
    response.getWriter().write(page.getBody());
  }

  static ResponseEntity<String> html(int status) {
    return html(status,true,0);
  }

  static ResponseEntity<String> html(int status,boolean retryable,int after) {
    boolean waiting=retryable && status!=501 && status!=505 && status!=511
        && it.comune.trieste.ouf.onboarding.application.RowRetry.temporary(status);
    String title = waiting ? "In attesa del servizio" : "Errore " + status;
    String guidance = waiting ? "Il servizio non è disponibile. Rileggo automaticamente solo questa pagina, a intervalli crescenti fino a cinque minuti. Non invio decisioni. Prima di confermare una decisione, verifica lo stato."
        : switch (status) {
      case 403 -> "Accesso negato. Verifica con l’amministratore che il tuo account possa esaminare questa richiesta.";
      case 404 -> "Pagina non trovata. Riapri il collegamento alla richiesta dalla conversazione OUF.";
      default -> "La richiesta non è disponibile. Riapri la scheda e verifica lo stato prima di confermare una decisione.";
    };
    var reply = ResponseEntity.status(status);
    String nonce=java.util.UUID.randomUUID().toString();
    String controls="";
    if(waiting) {
      try {
        controls="""
            <p id="delay" data-after="%d"></p><button id="again" type="button">Riprova subito</button>
            <script nonce="%s">%s</script>
            """.formatted(after,nonce,new String(ThsAssets.read("reload.js"),java.nio.charset.StandardCharsets.UTF_8));
      } catch(IOException missing) { throw new java.io.UncheckedIOException(missing); }
      if(after>0) reply.header("Retry-After",Integer.toString(after));
    }
    return reply.header("Content-Type", "text/html;charset=UTF-8")
        .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff")
        .header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'; script-src 'nonce-"+nonce+"'")
        .body("""
        <!doctype html><html lang="it"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>OUF · %s</title><main><h1>%s</h1><p>%s</p>%s</main></html>
        """.formatted(title, title, guidance, controls));
  }
}
