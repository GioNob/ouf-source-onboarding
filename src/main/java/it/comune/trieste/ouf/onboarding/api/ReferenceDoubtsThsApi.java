package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Value;
import static it.comune.trieste.ouf.onboarding.api.ReferenceThsApi.*;

@RestController
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.authorization.ths.enabled",
    "ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
@RequestMapping("/trusted-human/reference-doubts")
class ReferenceDoubtsThsApi {
  private final OAuth2AuthorizedClientService clients;
  private final ReferenceDoubts doubts;
  private final URI owner;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  ReferenceDoubtsThsApi(OAuth2AuthorizedClientService clients,JdbcClient db,@Value("${ouf.workflow.ths.gateway-base-url}") String gateway) {
    this.clients=clients;
    this.doubts=new ReferenceDoubts(db);
    owner=WorkflowThsApi.gatewayOrigin(gateway).resolve("/api/udp/v1/governance/references/doubts/");
  }

  @GetMapping("/") ResponseEntity<byte[]> html(HttpServletRequest request) throws IOException {
    WorkflowThsApi.token(request,clients);
    return ResolutionThsApi.asset("reference-doubts.html",MediaType.TEXT_HTML);
  }

  @GetMapping("/review.js") ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    WorkflowThsApi.token(request,clients);
    return ResolutionThsApi.asset("reference-doubts.js",MediaType.valueOf("text/javascript"));
  }

  @GetMapping("/review.css") ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    WorkflowThsApi.token(request,clients);
    return ResolutionThsApi.asset("codelist-doubts.css",MediaType.valueOf("text/css"));
  }

  @GetMapping("/api/page") ResponseEntity<?> page(HttpServletRequest request) {
    var query=JsonNodeFactory.instance.objectNode().put("contract","ReferenceDoubtsV1");
    var params=request.getParameterMap();
    if(!params.isEmpty()) {
      if(!params.keySet().equals(Set.of("listId","page")) || params.values().stream().anyMatch(a->a.length!=1)
          || !request.getParameter("page").matches("[1-9][0-9]{0,5}|1000000")) throw new IllegalArgumentException();
      query.put("listId",CsvHuman.id(request.getParameter("listId")).toString()).put("page",Integer.parseInt(request.getParameter("page")));
    }
    return call(request,query,false);
  }

  @PostMapping(value="/api/decide",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> decide(HttpServletRequest request) {
    return call(request,ReferenceDoubts.read(body(request)),true);
  }

  @ExceptionHandler(RuntimeException.class)
  ResponseEntity<?> error(RuntimeException failure) { return failed(failure); }

  // UDP verifies object permissions and the scoped override. Never synthesize an override in O.
  private ResponseEntity<?> call(HttpServletRequest request,ObjectNode data,boolean write) {
    var token=WorkflowThsApi.token(request,clients);
    var actor=SourceApiThs.principal(request);
    if(actor.actorType()!=it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null
        || !actor.scopes().containsAll(Set.of("reference.doubt.read","urban.object.read","urban.relationship.read"))
        || write && !actor.scopes().contains("reference.doubt.decide")) throw new SecurityException();
    var seen=write?doubts.shown(actor,data):null;
    var post=HttpRequest.newBuilder(owner.resolve(write?"decide":"read")).timeout(OwnerWindow.udpRead())
        .header("Content-Type","application/json").header("Accept","application/json")
        .header("Authorization","Bearer "+token).POST(HttpRequest.BodyPublishers.ofString(data.toString())).build();
    try {
      var bytes=new ByteArrayOutputStream();
      var reply=http.send(post,info->HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk->chunk.ifPresent(part->{
        if(info.statusCode()!=200 && info.statusCode()!=202) return;
        if(part.length>(1<<20)-bytes.size()) throw new IllegalStateException();
        bytes.writeBytes(part);
      })));
      int status=reply.statusCode();
      if(RowRetry.temporary(status)) return waiting(status==429?429:503,RowRetry.hint(reply.headers().allValues("Retry-After"),Instant.now()));
      if(status!=200 && !(write && status==202)) return switch(status) {
        case 401,403 -> reject(status,"REFERENCE_AUTHORITY");
        case 404 -> reject(404,"REFERENCE_GROUP_NOT_FOUND");
        case 409 -> reject(409,write?"REFERENCE_GROUP_CHANGED":"REFERENCE_CURSOR_STALE");
        case 410 -> reject(410,"REFERENCE_LIST_EXPIRED");
        case 422 -> reject(422,"REFERENCE_CHOICE_INVALID");
        default -> reject(400,"REFERENCE_ARGUMENTS");
      };
      var result=ReferenceDoubts.read(bytes.toByteArray());
      if(write) {
        doubts.receipt(actor,seen,data,result,status);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
      }
      doubts.remember(actor,data,result);
      var csrf=SourceApiThs.csrf(request);
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-CSRF-Header",csrf.getHeaderName())
          .header("X-CSRF-Token",csrf.getToken()).body(result);
    } catch(InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return waiting(503,5);
    } catch(IOException unavailable) { return waiting(503,5); }
  }
}
