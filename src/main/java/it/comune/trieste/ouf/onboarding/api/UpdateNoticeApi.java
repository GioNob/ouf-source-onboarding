package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/v1/onboarding/updates")
@ConditionalOnProperty(name="UPDATE_NOTICE_STORE_ENABLED",havingValue="true")
public class UpdateNoticeApi {
  private final UpdateNoticeService store;
  private final UpdateReviewService reviews;
  private final UpdateReleaseService releases;
  private final PermissionDelegationVerifier verifier;
  private final ObjectMapper json;
  public UpdateNoticeApi(UpdateNoticeService store,UpdateReviewService reviews,UpdateReleaseService releases,
                         PermissionDelegationVerifier verifier,ObjectMapper mapper) {
    this.store=store;
    this.reviews=reviews;
    this.releases=releases;
    this.verifier=verifier;
    this.json=mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
  }
  record Page(Integer limit,String cursor) {}
  record Read(String noticeId) {}
  record Publication(String commandKey,JsonNode notice,Boolean overdue) {}

  private JsonNode body(byte[] raw) {
    if (raw.length<=65536) {
      try {
        var node=json.readTree(raw);
        if (node!=null && node.isObject()) return node;
      } catch (java.io.IOException ignored) { }
    }
    throw new IllegalArgumentException("UPDATE_BODY_INVALID");
  }

  @PostMapping("/{method:list|read|review-prepare}")
  public ResponseEntity<?> delegated(HttpServletRequest request,@PathVariable String method,@RequestBody byte[] raw) {
    var caller=verifier.verifyManagedFile(request.getHeader("X-OUF-Managed-File-Receipt"),
        request.getRequestURI(),"ouf.updates.read",raw);
    var actor=caller.principal();
    if (actor.scopes().contains("ouf.updates.confirm")) throw new SecurityException("UPDATE_DELEGATION_DENIED");
    var args=body(raw).path("Arguments");
    if (!args.isObject()) throw new IllegalArgumentException("UPDATE_ARGUMENTS_INVALID");
    Object response=switch(method) {
      case "list" -> {
        var page=json.convertValue(args,Page.class);
        yield store.list(actor,page.limit()==null?20:page.limit(),page.cursor()==null?"0":page.cursor());
      }
      case "read" -> store.read(actor,json.convertValue(args,Read.class).noticeId());
      case "review-prepare" -> {
        var command=json.convertValue(args,UpdateReviewService.Prepare.class);
        if (command.commandKey()==null || !command.commandKey().equals(caller.idempotencyKey()))
          throw new SecurityException("UPDATE_COMMAND_MISMATCH");
        yield reviews.prepare(actor,command);
      }
      default -> throw new SecurityException("UPDATE_METHOD_DENIED");
    };
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
  }

  @PostMapping("/notices")
  public Object publish(HttpServletRequest request,@RequestBody byte[] raw) {
    var actor=ServletAuthorization.principal(request).context();
    var message=json.convertValue(body(raw),Publication.class);
    if (message.notice()==null || message.commandKey()==null || !message.commandKey().matches("[a-f0-9]{64}"))
      throw new IllegalArgumentException("UPDATE_PUBLICATION_INVALID");
    return store.publishOnce(actor,message.commandKey(),message.notice());
  }

  @GetMapping("/release/outbox")
  public ResponseEntity<?> pending(HttpServletRequest request) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(releases.outbox(ServletAuthorization.principal(request).context()));
  }
  @PostMapping("/release/{operation:reserve|unobserved|run|authorize|consume|receipt}")
  public ResponseEntity<?> release(HttpServletRequest request,@PathVariable String operation,@RequestBody byte[] raw) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(releases.execute(ServletAuthorization.principal(request).context(),operation,body(raw)));
  }

  @ExceptionHandler({DomainFailure.class,SecurityException.class,IllegalArgumentException.class,
      org.springframework.dao.DataAccessException.class})
  ResponseEntity<?> error(RuntimeException ex) {
    var status=ex instanceof DomainFailure d?d.status():ex instanceof SecurityException?HttpStatus.FORBIDDEN:
        ex instanceof IllegalArgumentException?HttpStatus.BAD_REQUEST:HttpStatus.SERVICE_UNAVAILABLE;
    String code=ex instanceof DomainFailure d?d.code():"UPDATE_"+status.name();
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code,
        "next",SourceApiNext.blocked(code,"OPERATOR",List.of(),"Verifica i permessi e lo stato del registro.")));
  }
}
