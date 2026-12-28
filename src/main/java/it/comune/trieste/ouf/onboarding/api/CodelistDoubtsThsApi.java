package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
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
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.web.bind.annotation.*;

/** HUMAN page over the doubts owned by UDP. Values pass through and are never stored or logged here. */
@RestController
@RequestMapping("/trusted-human/codelist-doubts")
@ConditionalOnProperty(name={"ouf.onboarding.codelist-doubts.enabled","ouf.authorization.ths.enabled"},havingValue="true")
public class CodelistDoubtsThsApi {
  private static final String CONTRACT="ouf.codelist-doubts.v1";
  private static final int PAGE_SIZE=50, MAX_PAGE=1000000, MAX_REPLY=4*1024*1024, MAX_COMMAND=128*1024;
  private static final Set<String> STATES=Set.of("OPEN","DECIDED");
  private final OAuth2AuthorizedClientService clients;
  private final ObjectMapper json;
  private final ManagedFileService files;
  private final URI owner;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  CodelistDoubtsThsApi(OAuth2AuthorizedClientService clients,ObjectMapper json,ManagedFileService files,
      @Value("${ouf.workflow.ths.gateway-base-url}") String gateway) {
    this.clients=clients;
    this.json=json;
    this.files=files;
    owner=WorkflowThsApi.gatewayOrigin(gateway).resolve("/api/udp/v1/governance/codelist/doubts/");
  }

  @GetMapping("/") ResponseEntity<byte[]> html(HttpServletRequest request) throws IOException {
    return asset(request,"codelist-doubts.html",MediaType.TEXT_HTML);
  }
  @GetMapping("/review.js") ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    return asset(request,"codelist-doubts.js",MediaType.valueOf("text/javascript"));
  }
  @GetMapping("/review.css") ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    return asset(request,"codelist-doubts.css",MediaType.valueOf("text/css"));
  }
  private ResponseEntity<byte[]> asset(HttpServletRequest request,String name,MediaType type) throws IOException {
    WorkflowThsApi.token(request,clients);
    return ResolutionThsApi.asset(name,type);
  }

  @GetMapping("/api/page") ResponseEntity<?> page(HttpServletRequest request) {
    String token=WorkflowThsApi.token(request,clients);
    var csrf=SourceApiThs.csrf(request);
    String tenant=SourceApiThs.principal(request).tenantId();
    String list=request.getParameter("list"),number=request.getParameter("page");
    boolean resume=list==null && number==null;
    if (!Set.of("list","page").containsAll(request.getParameterMap().keySet())
        || request.getParameterMap().values().stream().anyMatch(values->values.length!=1)
        || !resume && (!uuid(list) || number==null || !number.matches("[1-9][0-9]{0,6}") || Integer.parseInt(number)>MAX_PAGE))
      return error(400,"");
    var query=json.createObjectNode().put("contract",CONTRACT);
    if (!resume) query.put("listId",list).put("page",Integer.parseInt(number));
    return call("read",query,token,Set.of(403,404),data->{
      verify(data);
      require(resume || same(query,data));
      // UDP has just shown these sources to the person, with their values. The file name adds no access.
      var sources=new HashSet<String>();
      for (var item:data.get("items")) if (item.has("source")) sources.add(item.get("source").textValue());
      return Map.of("page",data,"files",files.fileNames(tenant,sources),"csrfHeader",csrf.getHeaderName(),"csrfToken",csrf.getToken());
    });
  }

  // CsrfFilter has already admitted the write. UDP decides whether each choice belongs to the frozen page.
  @PostMapping("/api/approve") ResponseEntity<?> approve(HttpServletRequest request) throws IOException {
    String token=WorkflowThsApi.token(request,clients);
    byte[] body=request.getInputStream().readNBytes(MAX_COMMAND+1);
    JsonNode command;
    try {
      require(body.length<=MAX_COMMAND);
      command=read(body);
      require(command.size()==5 && CONTRACT.equals(command.path("contract").textValue())
          && uuid(command.path("listId").textValue()) && uuid(command.path("commandKey").textValue())
          && number(command.path("page"),1,MAX_PAGE) && command.path("choices").isArray()
          && command.get("choices").size()<=PAGE_SIZE);
      var seen=new HashSet<String>();
      for (var choice:command.get("choices")) {
        var iri=choice.path("iri");
        require(choice.size()==2 && uuid(choice.path("doubtId").textValue()) && seen.add(choice.get("doubtId").textValue())
            && (iri.isNull() || iri.isTextual() && !iri.textValue().isBlank() && iri.textValue().length()<=2048));
      }
    } catch (IOException | IllegalArgumentException invalid) {
      return error(400,"");
    }
    int sent=command.get("choices").size();
    return call("approve",command,token,Set.of(403,404,409,422),data->{
      require(data.size()==5 && CONTRACT.equals(data.path("contract").textValue()) && same(command,data)
          && number(data.path("saved"),0,sent) && number(data.path("closedBefore"),0,sent)
          && data.get("saved").intValue()+data.get("closedBefore").intValue()==sent);
      return Map.of("saved",data.get("saved"),"closedBefore",data.get("closedBefore"));
    });
  }

  // Positions derive from the page number: a partial slice would show the person a different list.
  private static void verify(JsonNode data) {
    var items=data.path("items");
    require(data.size()==6 && CONTRACT.equals(data.path("contract").textValue()) && uuid(data.path("listId").textValue())
        && number(data.path("page"),1,MAX_PAGE) && number(data.path("values"),0,Long.MAX_VALUE)
        && number(data.path("arrivedLater"),0,Long.MAX_VALUE) && items.isArray());
    long before=(data.get("page").longValue()-1)*PAGE_SIZE,total=data.get("values").longValue();
    require(items.size()==Math.clamp(total-before,0,PAGE_SIZE) && (!items.isEmpty() || total==0));
    var seen=new HashSet<String>();
    for (var item:items) {
      require(uuid(item.path("doubtId").textValue()) && seen.add(item.get("doubtId").textValue()));
      // UDP has no value left to show for a doubt that is no longer current.
      if (item.size()==2 && "WITHDRAWN".equals(item.path("state").textValue())) continue;
      require(item.size()==10
          && STATES.contains(item.path("state").asText()) && item.path("source").isTextual() && item.path("column").isTextual()
          && item.path("value").isTextual() && item.path("reason").isTextual() && number(item.path("rows"),0,Long.MAX_VALUE)
          && item.path("complete").isBoolean() && item.path("context").isArray()
          && item.path("options").isArray() && !item.get("options").isEmpty() && item.get("options").size()<=5);
      for (var field:item.get("context"))
        require(field.size()==2 && field.path("column").isTextual() && nullableText(field.path("value")));
      for (var option:item.get("options"))
        require(option.size()==3 && option.path("iri").isTextual() && !option.get("iri").textValue().isBlank()
            && option.path("label").isTextual() && nullableText(option.path("detail")));
    }
  }

  private static boolean same(JsonNode sent,JsonNode data) {
    return sent.get("listId").equals(data.path("listId")) && number(data.path("page"),1,MAX_PAGE)
        && sent.get("page").intValue()==data.get("page").intValue();
  }
  private static boolean nullableText(JsonNode value) { return value.isNull() || value.isTextual(); }
  private static boolean number(JsonNode value,long least,long most) {
    return value.isIntegralNumber() && value.canConvertToLong() && value.longValue()>=least && value.longValue()<=most;
  }
  private static boolean uuid(String value) {
    return value!=null && value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
  }
  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("CODELIST_DOUBTS_INVALID");
  }

  private JsonNode read(byte[] body) throws IOException {
    JsonNode value=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(body);
    require(value!=null && value.isObject());
    return value;
  }

  private ResponseEntity<?> call(String operation,JsonNode body,String token,Set<Integer> definitive,
      java.util.function.Function<JsonNode,Object> project) {
    String after="";
    try {
      var bytes=new ByteArrayOutputStream();
      var post=HttpRequest.newBuilder(owner.resolve(operation)).timeout(Duration.ofSeconds(15))
          .header("Content-Type","application/json").header("Accept","application/json")
          .header("Authorization","Bearer "+token).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
      var response=http.send(post,info->HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk->chunk.ifPresent(part->{
        if (part.length>MAX_REPLY-bytes.size()) throw new IllegalStateException();
        bytes.writeBytes(part);
      })));
      if (definitive.contains(response.statusCode())) return error(response.statusCode(),"");
      after=response.headers().firstValue("Retry-After").orElse("");
      if (response.statusCode()!=200) return error(503,after);
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
          .body(project.apply(read(bytes.toByteArray())));
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return error(503,after);
    } catch (IOException | RuntimeException unavailable) {
      return error(503,after);
    }
  }

  private static ResponseEntity<?> error(int status,String retryAfter) {
    String code=switch (status) {
      case 400 -> "CODELIST_DOUBTS_INVALID";
      case 403 -> "THS_ACCESS_DENIED";
      case 404 -> "CODELIST_DOUBTS_LIST_NOT_FOUND";
      case 409, 422 -> "CODELIST_DOUBTS_REJECTED";
      default -> "THS_UNAVAILABLE";
    };
    var response=ResponseEntity.status(status).cacheControl(CacheControl.noStore());
    if (status==503) response.header("Retry-After",retryAfter.matches("[0-9]{1,5}")?retryAfter:"5");
    return response.body(Map.of("code",code));
  }
}
