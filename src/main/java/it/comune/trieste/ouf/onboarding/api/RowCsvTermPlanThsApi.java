package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;

@RestController
@RequestMapping("/trusted-human/onboarding/api/{id}/term-plan")
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},
    havingValue="true")
final class RowCsvTermPlanThsApi {
  private final RowCsvTermPlans service;
  private final OAuth2AuthorizedClientService clients;
  private final ObjectMapper json;
  private final URI gateway;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  RowCsvTermPlanThsApi(RowCsvTermPlans service,OAuth2AuthorizedClientService clients,ObjectMapper json,
                      @Value("${ouf.workflow.ths.gateway-base-url:}") String origin) {
    this.service=service;
    this.clients=clients;
    this.json=json;
    gateway=origin.isBlank()?null:WorkflowThsApi.gatewayOrigin(origin);
  }

  @GetMapping ResponseEntity<?> get(@PathVariable UUID id,HttpServletRequest request) {
    return handle(id,"get",request,null);
  }

  @PostMapping(value={"","/advance","/decision"},consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> post(@PathVariable UUID id,HttpServletRequest request) throws IOException {
    var path=request.getRequestURI();
    var body=request.getInputStream().readNBytes(262145);
    if(body.length>262144) return error(413,"CSV_TERM_GROUP_LIMIT");
    return handle(id,path.endsWith("/advance")?"advance":path.endsWith("/decision")?"decision":"save",request,body);
  }

  private static ResponseEntity<?> error(int status,String code) {
    return RowCsvValuesThsApi.error(status,code);
  }

  RowCsvTermCommands.Gateway remote(HttpServletRequest request) {
    if(gateway==null) throw new IllegalArgumentException("CSV_TERM_CONFIGURATION");
    return new RowCsvTermGateway(http,json,gateway,"Bearer "+WorkflowThsApi.token(request,clients));
  }

  private ResponseEntity<?> handle(UUID id,String action,HttpServletRequest request,byte[] body) {
    if(request.getQueryString()!=null) return error(400,"CSV_TERM_INCOMPATIBLE");
    if(gateway==null) return error(409,"CSV_TERM_CONFIGURATION");
    try {
      var actor=SourceApiThs.principal(request);
      var remote=remote(request);
      var window=new CsvResponseTime(CorrelationFilter.start(request),Duration.ofSeconds(55));
      var result=window.call(()->service.handle(actor,id,action,body,remote));
      var response=ResponseEntity.ok().cacheControl(CacheControl.noStore());
      if(result.has("retryAt")) ThsRetryAfter.apply(response,
          ThsRetryAfter.seconds(Duration.between(Instant.now(),Instant.parse(result.get("retryAt").asText()))));
      return response.body(result);
    } catch(RowCsvTermCommands.Refusal refused) {
      if(refused.delay!=null) return ThsRetryAfter.apply(ResponseEntity.status(503),ThsRetryAfter.seconds(refused.delay))
          .cacheControl(CacheControl.noStore()).body(Map.of("code",refused.reason));
      return error("LOGIN_REQUIRED".equals(refused.reason)?401:"REVOKED".equals(refused.reason)?403:422,refused.reason);
    } catch(IllegalArgumentException invalid) {
      var code=Objects.toString(invalid.getMessage(),"");
      return switch(code) {
        case "CSV_TERM_PLAN_CHANGED","CSV_TERM_CONTEXT_CHANGED","IDEMPOTENCY_KEY_REUSE" -> error(409,code);
        case "CSV_TERM_VALUES_INCOMPLETE","CSV_TERM_GROUP_LIMIT","CSV_TERM_DUPLICATE" -> error(422,code);
        default -> error(422,"CSV_TERM_INCOMPATIBLE");
      };
    } catch(SecurityException denied) {
      return error(403,"REVOKED");
    } catch(RuntimeException failure) {
      return RowCsvValuesThsApi.refused(failure,"CSV_TERM");
    }
  }
}
