package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.CertificateSettings;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/onboarding/certificate-settings")
@ConditionalOnProperty(name={"ouf.onboarding.certificate-settings.enabled","ouf.authorization.ths.enabled"},havingValue="true")
public class CertificateSettingsThsApi {
  private final CertificateSettings settings;
  private final TrustedActorResolver actors;
  private final ObjectReader reader;

  CertificateSettingsThsApi(CertificateSettings settings,TrustedActorResolver actors,ObjectMapper json) {
    this.settings=settings;
    this.actors=actors;
    reader=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
  }

  private PrincipalContext manager(HttpServletRequest request) {
    try {
      var person=SourceApiThs.principal(request);
      actors.requireHuman(request,CertificateSettings.MANAGE);
      return person;
    } catch (SecurityException absent) {
      throw new DomainFailure(HttpStatus.FORBIDDEN,"THS_SESSION_REQUIRED","THS_SESSION_REQUIRED");
    }
  }

  @GetMapping("/") ResponseEntity<byte[]> html(HttpServletRequest request) throws IOException {
    manager(request);
    return ResolutionThsApi.asset("certificate-settings.html",MediaType.TEXT_HTML);
  }

  @GetMapping("/settings.js") ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    manager(request);
    return ResolutionThsApi.asset("certificate-settings.js",MediaType.valueOf("text/javascript"));
  }

  @GetMapping("/settings.css") ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    manager(request);
    return ResolutionThsApi.asset("file-expiry.css",MediaType.valueOf("text/css"));
  }

  @GetMapping("/api/settings") ResponseEntity<?> page(HttpServletRequest request) {
    var actor=manager(request);
    var csrf=SourceApiThs.csrf(request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("page",settings.page(actor.tenantId()),
        "csrfHeader",csrf.getHeaderName(),"csrfToken",csrf.getToken()));
  }

  @PostMapping("/api/preview") ResponseEntity<?> preview(@RequestBody byte[] body,HttpServletRequest request) {
    manager(request);
    settings.validate(parse(body));
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/api/settings") ResponseEntity<?> change(@RequestBody byte[] body,HttpServletRequest request) {
    var actor=manager(request);
    var command=parse(body);
    UUID key;
    try {
      if (command.size()!=4 || !command.has("settings") || !command.path("expectedVersion").isInt()
          || command.get("expectedVersion").intValue()<0 || !command.path("confirmed").isBoolean()
          || !command.get("confirmed").booleanValue() || !command.path("commandKey").isTextual())
        throw new IllegalArgumentException();
      key=UUID.fromString(command.get("commandKey").textValue());
    } catch (IllegalArgumentException invalid) { throw badRequest(); }
    settings.change(actor,key,command.get("expectedVersion").intValue(),command.get("settings"));
    return ResponseEntity.noContent().build();
  }

  private JsonNode parse(byte[] body) {
    if (body.length>66000) throw badRequest();
    try { return reader.readValue(body); }
    catch (IOException invalid) { throw badRequest(); }
  }

  private static DomainFailure badRequest() {
    return new DomainFailure(HttpStatus.BAD_REQUEST,"ONB_CERTIFICATE_INVALID","Richiesta non valida.");
  }
}

@RestController
@ConditionalOnProperty(name={"ouf.onboarding.certificate-settings.enabled","ouf.iam.enabled"},havingValue="true")
class CertificateSettingsInternalApi {
  private final CertificateSettings settings;
  private final TrustedActorResolver actors;

  CertificateSettingsInternalApi(CertificateSettings settings,TrustedActorResolver actors) {
    this.settings=settings;
    this.actors=actors;
  }

  @GetMapping("/internal/certificate-settings/v1") ResponseEntity<?> read(HttpServletRequest request) {
    actors.requireService(request,CertificateSettings.READ);
    var principal=ServletAuthorization.principal(request).context();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
        .body(settings.download(principal.tenantId()).toString());
  }
}
