package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.SourceApiThs.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.OpenData;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/published-data/api/open-data")
@ConditionalOnProperty(name={"ouf.onboarding.open-data.enabled","ouf.onboarding.published-data.enabled",
    "ouf.authorization.ths.enabled"},havingValue="true")
final class OpenDataThsApi {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(OpenDataThsApi.class);
  private final OpenData commands;
  private final RowCsvPractice csv;
  private final ReviewTermsReader terms;
  private final ObjectMapper json;
  private final URI preview;
  @Value("${ouf.onboarding.open-data.object-url-enabled:false}") private boolean objectUrl;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  OpenDataThsApi(OpenData commands,RowCsvPractice csv,ReviewTermsReader terms,ObjectMapper json,
      @Value("${ouf.workflow.ths.gateway-base-url}") String gateway) {
    this.commands=commands;
    this.csv=csv;
    this.terms=terms;
    this.json=json;
    preview=WorkflowThsApi.gatewayOrigin(gateway).resolve("/api/udp/v1/open-data/preview");
  }

  @GetMapping
  ResponseEntity<?> get(HttpServletRequest request) {
    var actor=principal(request);
    var id=request.getParameter("practice");
    boolean force="true".equals(request.getParameter("refresh"));
    if(id==null || !id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        || request.getParameterMap().size()!=(force?2:1) || request.getParameterValues("practice").length!=1
        || force && request.getParameterValues("refresh").length!=1) return error(400,"");
    var token=csrf(request);
    var practice=UUID.fromString(id);
    var auth=request.getAttribute(PermissionThsSecurity.PUBLISHED_TOKEN) instanceof OAuth2AccessToken access?access:null;
    var header=token.getHeaderName();
    var value=token.getToken();
    return OwnerWindow.csv(request).call(()->page(actor,practice,force,auth,header,value));
  }

  private ResponseEntity<?> page(PrincipalContext actor,UUID practice,boolean force,
                                 OAuth2AccessToken auth,String header,String value) {
    var page=commands.page(actor,practice,force);
    var wait=new ThsRetryAfter();
    if(page.get("form") instanceof ObjectNode form && auth!=null) {
      try {
        var card=json.createObjectNode().put("csvPractice",true);
        var published=csv.published(actor,practice);
        card.set("configuration",published.configuration());
        terms.verify(card,"Bearer "+auth.getTokenValue(),wait);
        var labels=card.path("verifiedTerms");
        form.put("meaning",labels.path(form.get("root").asText()).path("labelIt").asText(""));
        for(var c:form.get("columns")) {
          var name=labels.path(c.get("iri").asText()).path("labelIt").asText("");
          var object=labels.path(c.path("subject").asText()).path("labelIt").asText("");
          if(name.isBlank()) name=c.get("field").asText();
          if(!"record".equals(c.get("node").asText()))
            name+=" · "+(object.isBlank()?"oggetto collegato":object);
          if(form.path("objectUrl").asBoolean() && c.path("open").asBoolean() && !c.path("personal").asBoolean()) {
            var path=new StringJoiner(" → ");
            for(var step:published.routes().getOrDefault(c.path("node").asText(),List.of())) {
              var label=labels.path(step).path("labelIt").asText();
              if(!label.isBlank()) path.add(label);
            }
            if(path.length()>0) ((ObjectNode)c).put("publicPath",path.toString());
          }
          var verified=labels.path(c.get("iri").asText());
          ((ObjectNode)c).put("label",name).put("termCaption",PublishedReviewTerms.caption(verified));
        }
      } catch(DomainFailure | org.springframework.web.server.ResponseStatusException | SecurityException unavailable) {
        // Optional Italian captions. Removal never depends on a second vocabulary read.
      }
    }
    return wait.apply(ResponseEntity.ok()).cacheControl(CacheControl.noStore())
        .body(page.put("csrfHeader",header).put("csrfToken",value));
  }

  @PostMapping(value={"/prepare","/decide","/stop","/preview"},consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> post(HttpServletRequest request) throws IOException {
    var actor=principal(request);
    if(request.getQueryString()!=null) return error(400,"");
    var path=request.getRequestURI();
    String action=path.substring(path.lastIndexOf('/')+1);
    var bytes=request.getInputStream().readNBytes(262145);
    if(bytes.length>262144) return error(413,"");
    var token=request.getAttribute(PermissionThsSecurity.PUBLISHED_TOKEN) instanceof OAuth2AccessToken auth?auth:null;
    var window=OwnerWindow.csv(request);
    if(!action.equals("preview")) return window.call(()->ok(commands.post(actor,action,bytes,practice->{
      if(token==null)
        throw new SecurityException();
      var card=json.createObjectNode().put("csvPractice",true);
      card.set("configuration",csv.published(actor,practice).configuration());
      var wait=new ThsRetryAfter();
      if(!terms.verify(card,"Bearer "+token.getTokenValue(),wait)) {
        boolean unavailable=wait.delay()>0 || "UNAVAILABLE".equals(card.path("termVerification").asText());
        throw new DomainFailure(unavailable?HttpStatus.SERVICE_UNAVAILABLE:HttpStatus.CONFLICT,
            "OPEN_DATA_DRAFT_CHANGED","OPEN_DATA_DRAFT_CHANGED",Map.of("retryAfter",wait.delay()));
      }
      return card.required("verifiedTerms");
    },query->{
      if(token==null)
        throw new SecurityException();
      return fetch(query,token);
    })));
    if(token==null) return error(403,"");
    return window.call(()->ok(commands.preview(actor,bytes,query->fetch(query,token))));
  }

  private ObjectNode fetch(ObjectNode query,OAuth2AccessToken token) {
    try {
      var request=HttpRequest.newBuilder(preview).timeout(OwnerWindow.udpRead())
          .header("Content-Type","application/json").header("Accept","application/json")
          .header("Authorization","Bearer "+token.getTokenValue())
          .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(query))).build();
      var bytes=new ByteArrayOutputStream();
      var response=http.send(request,info->HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk->chunk.ifPresent(part->{
        if(bytes.size()+part.length>3*1024*1024) throw new IllegalStateException();
        bytes.writeBytes(part);
      })));
      if(response.statusCode()!=200) {
        int status=response.statusCode();
        if(objectUrl && (status==409 || status==412)) throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"OPEN_DATA_DRAFT_CHANGED","OPEN_DATA_DRAFT_CHANGED");
        String code=status==409?"OPEN_DATA_DRAFT_CHANGED":"OPEN_DATA_PREVIEW";
        throw new DomainFailure(Set.of(400,403,404,409,422,429).contains(status)?HttpStatus.valueOf(status):
            HttpStatus.SERVICE_UNAVAILABLE,code,code,
            Map.of("retryAfter",ThsRetryAfter.seconds(response)));
      }
      var reader=json.readerFor(ObjectNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
      if(!objectUrl) return reader.readValue(bytes.toByteArray());
      try {
        var text=java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray()));
        ObjectNode page=reader.readValue(text.toString());
        if(page!=null) return page;
      } catch(IOException invalid) {
        // A broken success response is not a transport outage. Never retain the parser message.
      }
      throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"OPEN_DATA_DRAFT_CHANGED","OPEN_DATA_DRAFT_CHANGED");
    } catch(IOException | InterruptedException unavailable) {
      if(unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"OPEN_DATA_PREVIEW","OPEN_DATA_PREVIEW");
    }
  }

  private static ResponseEntity<?> ok(Object data) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
  }
  private static ResponseEntity<?> error(int status,String code) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code));
  }
  @ExceptionHandler(DomainFailure.class) ResponseEntity<?> domain(DomainFailure f) { return ProblemHandler.waiting(ResponseEntity.status(f.status()),f)
      .cacheControl(CacheControl.noStore()).body(Map.of("code",f.code())); }
  @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<?> invalid(IllegalArgumentException failure) {
    // The person can only read that the request is not valid. Whoever assists them needs the check that refused it.
    LOG.warn("OPEN_DATA_REFUSED cause={}",RowRetry.trace(failure));
    return error(422,"OPEN_DATA_INVALID");
  }
  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied() { return error(403,"THS_ACCESS_DENIED"); }
}
