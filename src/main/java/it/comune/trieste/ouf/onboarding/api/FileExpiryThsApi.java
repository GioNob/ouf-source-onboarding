package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.UploadedFileExpiry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** HUMAN page for the term of the uploaded files that nobody approves. Whoever lacks the permission sees no figure at all. */
@RestController
@RequestMapping("/trusted-human/managed-files/expiry")
@ConditionalOnProperty(name="ouf.authorization.ths.enabled",havingValue="true")
public class FileExpiryThsApi {
  private final UploadedFileExpiry expiry;
  private final TrustedActorResolver actors;
  private final ObjectMapper json;

  FileExpiryThsApi(UploadedFileExpiry expiry,TrustedActorResolver actors,ObjectMapper json) {
    this.expiry=expiry;
    this.actors=actors;
    this.json=json;
  }

  @GetMapping("/") ResponseEntity<byte[]> html(HttpServletRequest request) throws IOException {
    return asset(request,"file-expiry.html",MediaType.TEXT_HTML);
  }
  @GetMapping("/expiry.js") ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    return asset(request,"file-expiry.js",MediaType.valueOf("text/javascript"));
  }
  @GetMapping("/expiry.css") ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    return asset(request,"file-expiry.css",MediaType.valueOf("text/css"));
  }
  private ResponseEntity<byte[]> asset(HttpServletRequest request,String name,MediaType type) throws IOException {
    session(request);
    return ResolutionThsApi.asset(name,type);
  }

  @GetMapping("/api/term") ResponseEntity<?> term(HttpServletRequest request) {
    var person=manager(request);
    var csrf=SourceApiThs.csrf(request);
    return answer(Map.of("term",expiry.settings(person.tenantId()),"csrfHeader",csrf.getHeaderName(),"csrfToken",csrf.getToken()));
  }

  @GetMapping("/api/preview") ResponseEntity<?> preview(@RequestParam int days,HttpServletRequest request) {
    return answer(expiry.preview(manager(request).tenantId(),days));
  }

  // CsrfFilter has already admitted the write.
  @PostMapping("/api/term") ResponseEntity<?> change(@RequestBody byte[] body,HttpServletRequest request) {
    var person=manager(request);
    JsonNode command;
    UUID key;
    try {
      command=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(body);
      if (body.length>1024 || command==null || command.size()!=4 || !command.path("days").isInt() || !command.path("expectedVersion").isInt()
          || !command.path("confirmed").isBoolean() || !command.get("confirmed").booleanValue() || !command.path("commandKey").isTextual())
        throw new IllegalArgumentException();
      key=UUID.fromString(command.get("commandKey").textValue());
    } catch (IOException | IllegalArgumentException invalid) {
      throw new DomainFailure(HttpStatus.BAD_REQUEST,"ONB_FILE_TERM_INVALID","Richiesta non valida.");
    }
    return answer(Map.of("term",expiry.change(person.tenantId(),person.subjectId(),person.issuer(),person.authenticationContextRef(),
        key,command.get("expectedVersion").intValue(),command.get("days").intValue())));
  }

  private PrincipalContext manager(HttpServletRequest request) {
    var person=session(request);
    actors.requireHuman(request,UploadedFileExpiry.MANAGE);
    return person;
  }

  private static PrincipalContext session(HttpServletRequest request) {
    try { return SourceApiThs.principal(request); }
    catch (SecurityException absent) { throw new DomainFailure(HttpStatus.FORBIDDEN,"THS_SESSION_REQUIRED","THS_SESSION_REQUIRED"); }
  }

  private static ResponseEntity<?> answer(Object body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
