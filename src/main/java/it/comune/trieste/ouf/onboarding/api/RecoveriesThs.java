package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.DatabaseFailure;
import it.comune.trieste.ouf.onboarding.application.QuarantineReminders;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate;
import it.comune.trieste.ouf.onboarding.authorization.MandateRecovery;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(RecoveriesThs.PATH)
@ConditionalOnProperty(name="ouf.workflow.ths.gateway-base-url")
class RecoveriesThs {
  static final String PATH="/trusted-human/onboarding/recoveries";
  private static final String QUARANTINE="/api/trusted-human/v1/ingestion/quarantine";
  private static final String DISCOVERY="/api/semantic/v1/operations/discovery";
  private static final String JOBS=RecoveryGateway.JOBS;
  private static final String READ="ingestion.quarantine.read", RETRY="ouf.ingestion.quarantine.retry";
  private static final String INSPECT="ouf.semantic.discovery.operations.read", RESUME="ouf.semantic.discovery.operations.resume";
  private static final String MATERIALIZE="udp.materialization.retry";
  private final ObjectReader reader;
  private final RecoveryGateway gateway;
  private final Optional<MandateRecovery> mandates;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private QuarantineReminders reminders;
  @org.springframework.beans.factory.annotation.Value("${ouf.workflow.ths.mandate-owner-path:}")
  private String ownerPath="";

  RecoveriesThs(ObjectMapper mapper, RecoveryGateway gateway, Optional<MandateRecovery> mandates) {
    reader=mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    this.gateway=gateway;
    this.mandates=mandates;
  }

  @GetMapping("/") ResponseEntity<byte[]> page(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    return WorkflowThsApi.asset("recoveries.html",MediaType.parseMediaType("text/html;charset=UTF-8"));
  }

  @GetMapping("/recoveries.js") ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    return WorkflowThsApi.asset("recoveries.js",MediaType.valueOf("text/javascript"));
  }

  @GetMapping("/recoveries.css") ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    return WorkflowThsApi.asset("recoveries.css",MediaType.valueOf("text/css"));
  }

  private static String token(HttpServletRequest request, PrincipalContext actor, String... required) {
    if (!actor.scopes().containsAll(List.of(required)) ||
        !(request.getAttribute(PermissionThsSecurity.RECOVERY_TOKEN) instanceof OAuth2AccessToken token))
      throw new SecurityException();
    return token.getTokenValue();
  }

  private static ResponseEntity<Map<String,Object>> page(HttpServletRequest request, List<?> items, boolean truncated, boolean canWrite) {
    return page(request,items,truncated,canWrite,null);
  }

  private static ResponseEntity<Map<String,Object>> page(HttpServletRequest request,List<?> items,boolean truncated,boolean canWrite,String cursor) {
    var csrf=SourceApiThs.csrf(request);
    var result=new LinkedHashMap<String,Object>(Map.of(
        "items",items,"truncated",truncated,"canWrite",canWrite,
        "csrfHeader",csrf.getHeaderName(),"csrfToken",csrf.getToken()));
    if(cursor!=null) result.put("nextCursor",cursor);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
  }

  @GetMapping("/api/reminders")
  ResponseEntity<?> reminders(HttpServletRequest request) {
    var actor=SourceApiThs.principal(request);
    if (reminders==null) throw new SecurityException();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reminders.page(actor));
  }

  @GetMapping("/api/{kind:quarantine|discovery|materialization|mandates}")
  ResponseEntity<?> list(@PathVariable String kind, HttpServletRequest request) {
    var actor=SourceApiThs.principal(request);
    var items=new ArrayList<Map<String,?>>();
    switch (kind) {
      case "quarantine" -> {
        var rows=gateway.get(token(request,actor,READ),QUARANTINE).path("items");
        if (!rows.isArray()) throw invalidOwner();
        for (var row:rows) {
          if (!"OPEN".equals(row.path("lifecycle_state").textValue())) continue;
          var item=new LinkedHashMap<String,Object>();
          item.put("id",ownerId(row,"quarantine_id"));
          item.put("version",observed(row,"lifecycle_version"));
          item.put("reason",reason(row.path("reason_code").asText(),"La riga non ha superato i controlli di acquisizione."));
          if (row.hasNonNull("run_id")) item.put("runId",ownerId(row,"run_id"));
          items.add(item);
        }
        // Ingestion defaults to 50, without a total or cursor.
        return page(request,items,rows.size()>=50,actor.scopes().contains(RETRY));
      }
      case "discovery" -> {
        var snapshot=gateway.get(token(request,actor,INSPECT),DISCOVERY);
        var rows=snapshot.path("dependencies");
        if (!rows.isArray() || !snapshot.path("truncated").isBoolean()) throw invalidOwner();
        for (var row:rows) {
          var incident=row.path("openIncident");
          if (!incident.path("operatorRecoveryAllowed").booleanValue()
              || !row.path("retryHoldIndefinite").isBoolean() || row.path("retryHoldIndefinite").booleanValue()
              || !Set.of("BLOCKED","PAUSED_EXHAUSTED").contains(row.path("state").asText())) continue;
          var item=new LinkedHashMap<String,Object>();
          item.put("id",ownerId(incident,"incidentId"));
          item.put("generation",observed(row,"generation"));
          item.put("reason",reason(incident.path("code").asText(),"La ricerca è ferma e richiede una verifica."));
          String provider=row.path("providerId").asText();
          if (provider.matches("[A-Z][A-Z0-9_]{0,63}")) item.put("provider",provider);
          if (row.hasNonNull("cumulativeAttempts")) item.put("attempts",observed(row,"cumulativeAttempts"));
          items.add(item);
        }
        return page(request,items,snapshot.path("truncated").booleanValue(),actor.scopes().contains(RESUME));
      }
      case "materialization" -> {
        String access=token(request,actor,MATERIALIZE);
        String cursor=request.getParameter("cursor");
        require(cursor==null || validCursor(cursor));
        String query="?limit=20"+(cursor==null?"":"&cursor="+java.net.URLEncoder.encode(cursor,java.nio.charset.StandardCharsets.UTF_8));
        var result=gateway.get(access,JOBS+query);
        var rows=result.path("items");
        if(!rows.isArray() || rows.size()>20) throw invalidOwner();
        for(var row:rows) {
          var item=materialization(row);
          if(item!=null) items.add(item);
        }
        var next=result.path("nextCursor");
        if(!next.isNull() && (!next.isTextual() || !validCursor(next.textValue()))) throw invalidOwner();
        var partial=result.path("partial");
        if (!partial.isMissingNode() && !partial.isBoolean()) throw invalidOwner();
        // UDP lists only what this person may recover: an empty list grants nothing.
        return page(request,items,partial.booleanValue(),!items.isEmpty(),next.textValue());
      }
      case "mandates" -> {
        var view=mandates.orElseThrow(SecurityException::new).list(actor,token(request,actor));
        var response=page(request,view.items(),view.truncated(),view.canWrite());
        if (!view.canWrite() && ownerPath.matches("(/[A-Za-z0-9_-]+)+/?")) {
          response.getBody().put("ownerPath",ownerPath);
        }
        return response;
      }
      default -> throw new IllegalArgumentException();
    }
  }

  @GetMapping("/api/materialization/{id}")
  ResponseEntity<?> job(@PathVariable UUID id, HttpServletRequest request) {
    var actor=SourceApiThs.principal(request);
    var job=gateway.get(token(request,actor,MATERIALIZE),JOBS+"/"+id);
    if (!id.equals(ownerId(job,"jobId"))) throw invalidOwner();
    var item=materialization(job);
    return page(request,item==null?List.of():List.of(item),false,item!=null);
  }

  private static boolean validCursor(String cursor) {
    return !cursor.isBlank() && cursor.length()<=4096 && cursor.chars().noneMatch(Character::isISOControl);
  }

  private static Map<String,Object> materialization(JsonNode job) {
    if (!"QUARANTINED".equals(job.path("state").textValue()) || !job.path("retryEligible").booleanValue()
        || !job.path("contractReady").booleanValue()) return null;
    String hash=job.path("snapshotHash").asText();
    if (!hash.matches("sha256:[a-f0-9]{64}")) throw invalidOwner();
    var item=new LinkedHashMap<String,Object>();
    item.put("id",ownerId(job,"jobId"));
    item.put("version",observed(job,"stateVersion"));
    item.put("snapshotHash",hash);
    item.put("reason",reason(job.path("safeFailureCode").asText(),"UDP ha fermato la creazione dei dati per un controllo sui riferimenti."));
    for (String key:List.of("ingestionRunId","sourceId")) {
      if (job.path(key).asText().matches("[A-Za-z0-9._:-]{1,128}"))
        item.put(key.equals("sourceId") ? key : "runId",job.path(key).asText());
    }
    return item;
  }

  // The owner checks the original version atomically. Never substitute a newer one on a stale command.
  @PostMapping(value="/api/{kind:quarantine|discovery|materialization|mandates}/{id}",consumes="application/json")
  ResponseEntity<?> decide(@PathVariable String kind, @PathVariable UUID id, @RequestBody byte[] body,
                           HttpServletRequest request) {
    var actor=SourceApiThs.principal(request);
    JsonNode command;
    if (body.length>8192) throw new IllegalArgumentException();
    try { command=reader.readValue(body); }
    catch (IOException invalid) { throw new IllegalArgumentException(); }
    if (!command.isObject()) throw new IllegalArgumentException();
    switch (kind) {
      case "quarantine" -> {
        require(command.size()==1);
        var result=gateway.post(token(request,actor,READ,RETRY),QUARANTINE+"/"+id+"/retry",
            Map.of("expectedVersion",number(command,"expectedVersion")));
        if (result!=null) throw invalidOwner();
      }
      case "discovery" -> {
        require(command.size()==2);
        long generation=number(command,"expectedGeneration");
        var result=gateway.post(token(request,actor,INSPECT,RESUME),DISCOVERY+"/incidents/"+id+":resume",
            Map.of("expectedGeneration",generation,"reason",motivation(command,512)));
        if (result==null || !id.equals(ownerId(result,"incidentId")) ||
            generation!=observed(result,"expectedGeneration")) throw invalidOwner();
        ownerId(result,"sessionId");
      }
      case "materialization" -> {
        String hash=command.path("expectedSnapshotHash").asText(), operation=command.path("operationId").asText();
        require(command.size()==4 && hash.matches("sha256:[a-f0-9]{64}") && UUID.fromString(operation).toString().equals(operation));
        long version=number(command,"expectedVersion");
        var result=gateway.post(token(request,actor,MATERIALIZE),JOBS+"/"+id+"/retry",
            Map.of("expectedVersion",version,"expectedSnapshotHash",hash,
                "operationId",operation,"reason",motivation(command,2000)));
        if (result==null || !id.equals(ownerId(result,"jobId")) || !operation.equals(result.path("operationId").textValue())
            || observed(result,"acceptedVersion")!=version+1) throw invalidOwner();
      }
      case "mandates" -> {
        require(command.size()==2);
        mandates.orElseThrow(SecurityException::new).revoke(actor,token(request,actor),id,
            number(command,"generation"),number(command,"expectedVersion"));
      }
      default -> throw new IllegalArgumentException();
    }
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  private static void require(boolean valid) { if (!valid) throw new IllegalArgumentException(); }
  private static long number(JsonNode node,String key) {
    var value=node.path(key);
    require(value.isIntegralNumber() && value.canConvertToLong() && value.longValue()>=0
        && value.longValue()<=IngestionRunRecoveryThs.MAX_CONTROL_VERSION);
    return value.longValue();
  }

  private static String motivation(JsonNode command,int limit) {
    String value=command.path("reason").textValue();
    require(value!=null && !value.isBlank() && value.length()<=limit && value.chars().noneMatch(Character::isISOControl));
    return value.strip();
  }

  private static RecoveryGateway.Failure invalidOwner() { return new RecoveryGateway.Failure(424,0); }
  private static long observed(JsonNode row,String key) {
    try { return number(row,key); } catch (IllegalArgumentException invalid) { throw invalidOwner(); }
  }
  private static UUID ownerId(JsonNode row,String key) {
    String value=row.path(key).asText();
    if (!value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw invalidOwner();
    return UUID.fromString(value);
  }

  private static String reason(String code,String fallback) {
    return switch (code) {
      case "ING_PROVENANCE_MAPPING_INVALID" -> "Non è stato possibile attribuire la riga alla sorgente corretta.";
      case "ING_OBSERVED_AT_MISSING","ING_OBSERVED_AT_INVALID" -> "La data di osservazione manca o non è valida.";
      case "ING_EVENT_CONFLICT" -> "La riga è in conflitto con un evento già ricevuto.";
      case "ING_SCHEMA_INCOMPATIBLE" -> "La struttura della riga è incompatibile con quella prevista.";
      case "PROVIDER_TIMEOUT","PROVIDER_HTTP_408","PROVIDER_HTTP_504" -> "Il servizio di ricerca non ha risposto in tempo.";
      case "PROVIDER_HTTP_429" -> "Il servizio di ricerca ha ricevuto troppe richieste.";
      case "PROVIDER_REQUEST_REJECTED","PROVIDER_HTTP_400" -> "Il servizio ha rifiutato la richiesta di ricerca.";
      case "GATEWAY_AUTH_CONFIGURATION_INVALID" -> "Controlla la configurazione di accesso del Gateway.";
      case "SCHEMA_GOV_SPARQL_RESULT_INVALID","PROVIDER_RESULT_UNPROVEN" -> "Non è stato possibile verificare il risultato della ricerca.";
      case "PROVIDER_UNAVAILABLE","PROVIDER_HTTP_503","PROVIDER_HTTP_502","PROVIDER_HTTP_500" ->
          "Il servizio di ricerca non era disponibile.";
      case "UDP_REFERENCE_INTEGRITY_CATALOG_INVALID" -> "Il catalogo dei riferimenti non era valido.";
      case "UDP_REFERENCE_INTEGRITY_CONTRACT_INVALID" -> "Le regole per verificare i riferimenti non erano valide.";
      case "UDP_REFERENCE_INTEGRITY_MISSING" -> "Mancavano i riferimenti necessari per creare i dati.";
      case "UDP_SEMANTIC_REFERENCE_MISMATCH","UDP_SEMANTIC_REFERENCE_UNRESOLVABLE","UDP_SEMANTIC_REFERENCE_TOO_LARGE" ->
          "UDP non ha potuto verificare il riferimento semantico.";
      default -> fallback;
    };
  }

  @ExceptionHandler(RuntimeException.class)
  ResponseEntity<?> failure(RuntimeException error) {
    int status=424, after=0;
    if (error instanceof RecoveryGateway.Failure owner) { status=owner.status; after=owner.after; }
    else if (error instanceof SecurityException) status=403;
    else if (error instanceof IllegalArgumentException) status=400;
    else if (error instanceof AnalysisMandate.Failure mandate) {
      status=mandate.error.status;
      after=ThsRetryAfter.seconds(mandate.retryAfter);
    }
    else if (DatabaseFailure.classify(error)==DatabaseFailure.TEMPORARY) status=503;
    var reply=ThsRetryAfter.apply(ResponseEntity.status(status).cacheControl(CacheControl.noStore()),after);
    if (error instanceof RecoveryGateway.CatalogUnavailable)
      return reply.body(Map.of("code",RecoveryGateway.CatalogUnavailable.CODE));
    return reply.build();
  }
}
