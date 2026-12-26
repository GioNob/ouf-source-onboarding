package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.application.SourceApiService;
import it.comune.trieste.ouf.onboarding.application.SourceApiNext;
import it.comune.trieste.ouf.onboarding.application.SourceApiConversation;
import it.comune.trieste.ouf.onboarding.application.SourceApiCadence;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.HttpStatus;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Owner routes of {@code source.api.collections.read}, {@code source.api.prepare} and {@code source.api.read}
 * (ouf.source-api.v1 §3, §7). Each call carries a Gateway-minted delegated HUMAN receipt bound to path, capability
 * and body; the owner re-checks tenant, subject and resource rights before exposing anything.
 */
@RestController
@RequestMapping({"/api/internal/v1/onboarding/source-api", "/source.api"})
public class SourceApiMcpApi {
  static final String HEADER = "X-OUF-Source-Api-Receipt";
  static final String COLLECTIONS = "ouf.source.api.collections.read", PREPARE = "ouf.source.api.prepare", READ = "ouf.source.api.read";
  private final PermissionDelegationVerifier receipts;
  private final SourceApiService service;
  private final ManagedOnboardingReviewService reviews;
  private final ObjectMapper json;
  private final AuthorizationPolicyRegistry policy;
  @org.springframework.beans.factory.annotation.Autowired private SourceApiConversation conversation;
  @org.springframework.beans.factory.annotation.Autowired private SourceApiCadence cadence;
  @org.springframework.beans.factory.annotation.Autowired private it.comune.trieste.ouf.onboarding.application.SourceApiSchemaNotices notices;

  public SourceApiMcpApi(PermissionDelegationVerifier receipts, SourceApiService service, ObjectMapper json,
      AuthorizationPolicyRegistry policy, ManagedOnboardingReviewService reviews) {
    this.reviews=reviews;
    this.policy = policy;
    this.receipts = receipts; this.service = service;
    this.json = json.copy().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  private record Call(PrincipalContext principal, JsonNode arguments, String correlation) {
    String tenant() { return principal.tenantId(); }
    String subject() { return principal.subjectId(); }
  }

  private boolean permitted(Call call, String capability, String type, String id) {
    var principal = call.principal();
    if (principal.actorType() != PrincipalContext.ActorType.HUMAN
        || !principal.scopes().contains(capability) || id == null || id.isBlank()) return false;
    var resource = new ResourceContext(type, id, call.tenant(), null, Map.of());
    try {
      return policy.authorizeActive(principal,resource,capability,PREPARE.equals(capability) ? "COMMAND" : "READ",Instant.now()).allowed();
    } catch(IllegalStateException noActivePolicy) {
      return false;
    }
  }

  private void authorize(Call call, String capability, String type, String id) {
    if (!permitted(call, capability, type, id)) throw new DomainFailure(
        HttpStatus.FORBIDDEN,"ONB_API_AUTHORIZATION_DENIED","Accesso alla risorsa negato");
  }

  private Call verify(byte[] raw, HttpServletRequest request, String capability) {
    var delegated = receipts.verifySourceApi(request.getHeader(HEADER), request.getRequestURI(), capability, raw);
    try {
      JsonNode envelope = json.readTree(raw);
      JsonNode args = envelope.required("Arguments");
      if (!args.isObject()) throw new IllegalArgumentException("Invalid source API arguments");
      String correlation = envelope.path("CorrelationID").isTextual() ? envelope.get("CorrelationID").textValue() : null;
      if (correlation != null && !correlation.matches("[A-Za-z0-9_.:-]{1,128}")) correlation = null;
      request.setAttribute("sourceApiArguments",args);
      request.setAttribute("sourceApiPrincipal",delegated.principal());
      request.setAttribute("sourceApiCapability",capability);
      return new Call(delegated.principal(), args, correlation);
    } catch (IOException | RuntimeException invalid) {
      throw new IllegalArgumentException("Invalid source API arguments");
    }
  }

  private static void only(JsonNode args, Set<String> allowed) {
    for (var names = args.fieldNames(); names.hasNext();) if (!allowed.contains(names.next())) throw new IllegalArgumentException("Invalid source API arguments");
  }

  private static int integer(JsonNode args, String key, int fallback) {
    if (!args.has(key)) return fallback;
    if (!args.get(key).isIntegralNumber() || !args.get(key).canConvertToInt()) throw new IllegalArgumentException("Invalid page bounds");
    return args.get(key).intValue();
  }

  private static String text(JsonNode args, String key) {
    if (!args.has(key)) return null;
    if (!args.get(key).isTextual()) throw new IllegalArgumentException("Invalid source API arguments");
    return args.get(key).textValue();
  }

  private static UUID uuid(JsonNode args, String key) {
    var value = text(args, key);
    return value == null ? null : SourceApiService.commandKey(value);
  }

  private static long version(JsonNode args) {
    var value = args.path("expectedVersion");
    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0
        || value.longValue() > 9007199254740991L) throw new IllegalArgumentException("Invalid expectedVersion");
    return value.longValue();
  }

  @PostMapping("/notices/read")
  public Map<String,Object> notices(@RequestBody byte[] raw,HttpServletRequest request) {
    var call=verify(raw,request,it.comune.trieste.ouf.onboarding.application.SourceApiSchemaNotices.NOTICE_READ);
    only(call.arguments(),Set.of("state","limit","after"));
    return notices.page(call.principal(),text(call.arguments(),"state"),integer(call.arguments(),"limit",20),uuid(call.arguments(),"after"));
  }

  @PostMapping("/registration/prepare")
  public Map<String,Object> register(@RequestBody byte[] raw, HttpServletRequest request) {
    var call = verify(raw, request, SourceApiConversation.REGISTRATION);
    var args = call.arguments();
    SourceApiService.forbidRegistrationPlaintext(args);
    only(args, Set.of("endpoint", "commandKey"));
    return conversation.register(call.principal(), text(args, "endpoint"), SourceApiService.commandKey(text(args, "commandKey")));
  }

  @PostMapping("/collections/select")
  public Map<String,Object> select(@RequestBody byte[] raw, HttpServletRequest request) {
    var call = verify(raw, request, SourceApiConversation.SELECT);
    var args = call.arguments();
    SourceApiService.forbidPlaintextArguments(args);
    only(args, Set.of("practiceRef", "bindingRef", "collections", "expectedVersion", "commandKey"));
    var selected = new java.util.ArrayList<String>();
    var collections = args.path("collections");
    if (!collections.isArray() || collections.size() > 128) throw new IllegalArgumentException("Invalid selection");
    for (var entry : collections) {
      if (!entry.isTextual()) throw new IllegalArgumentException("Invalid selection");
      selected.add(entry.textValue());
    }
    return conversation.select(call.principal(), SourceApiService.commandKey(text(args, "practiceRef")), text(args, "bindingRef"),
        selected, version(args), SourceApiService.commandKey(text(args, "commandKey")), call.correlation());
  }

  @PostMapping("/cadence/set")
  public Map<String,Object> cadence(@RequestBody byte[] raw, HttpServletRequest request) {
    var call = verify(raw, request, SourceApiConversation.CADENCE);
    var args = call.arguments();
    SourceApiService.forbidPlaintextArguments(args);
    only(args, Set.of("practiceRef", "collection", "sourceId", "onboardingVersionId", "expectedVersion", "pollInterval", "commandKey"));
    return cadence.set(call.principal(), SourceApiService.commandKey(text(args, "practiceRef")), text(args, "collection"),
        text(args, "sourceId"), SourceApiService.commandKey(text(args, "onboardingVersionId")), version(args), text(args, "pollInterval"),
        SourceApiService.commandKey(text(args, "commandKey")), call.correlation());
  }

  @PostMapping("/collections") public Map<String,Object> collections(@RequestBody byte[] raw, HttpServletRequest request) {
    var call = verify(raw, request, COLLECTIONS);
    SourceApiService.forbidPlaintextArguments(call.arguments());
    only(call.arguments(), Set.of("bindingRef","limit","after","practiceRef"));
    authorize(call, COLLECTIONS, "binding", text(call.arguments(), "bindingRef"));
    if (call.arguments().has("practiceRef")) {
      var result = conversation.catalogue(call.principal(), uuid(call.arguments(), "practiceRef"),
          text(call.arguments(), "bindingRef"), integer(call.arguments(), "limit", 50), text(call.arguments(), "after"), call.correlation());
      if (!"ouf.source-api-collections.v1".equals(result.get("schema")))
        throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY, (String)result.get("reasonCode"), "È richiesta una decisione THS",
            Map.of("sourceAPI",result,"next",result.get("next")));
      return result;
    }
    var result = service.collections(call.tenant(), call.subject(), text(call.arguments(), "bindingRef"), integer(call.arguments(), "limit", 50),
        text(call.arguments(), "after"), call.correlation());
    authorize(verify(raw, request, COLLECTIONS), COLLECTIONS, "binding", text(call.arguments(), "bindingRef"));
    if (result.get("collections") instanceof java.util.List<?> entries) {
      for (var rawEntry : entries) {
        if (rawEntry instanceof Map<?,?> entry && entry.get("boundSourceId") instanceof String id
            && !permitted(call, READ, "source", id)) entry.remove("boundSourceId");
      }
    }
    return SourceApiNext.collections(result,source -> reviews.mayReadApiLatest(call.principal(),source));
  }

  @PostMapping("/prepare") public Map<String,Object> prepare(@RequestBody byte[] raw, HttpServletRequest request) {
    var call = verify(raw, request, PREPARE);
    SourceApiService.forbidPreparePlaintext(call.arguments());
    String source = text(call.arguments(),"sourceId");
    authorize(call, PREPARE, "source", source);
    Runnable check = () -> {
      try { authorize(verify(raw, request, PREPARE), PREPARE, "source", source); }
      catch (SecurityException invalid) {
        throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_SOURCE_API_RECEIPT_INVALID","Ricevuta non valida");
      }
    };
    if (call.arguments().has("practiceRef")) return conversation.prepare(call.principal(), uuid(call.arguments(), "practiceRef"), call.arguments(), call.correlation(), check);
    return SourceApiNext.registration(service.prepare(call.tenant(), call.subject(), call.arguments(), call.correlation(), check));
  }

  /** One of {@code {sourceId}}, {@code {commandKey}} or {@code {view:"UNIT",profileId,unitRef,offset?,limit?}}. */
  @PostMapping("/read") public Map<String,Object> read(@RequestBody byte[] raw, HttpServletRequest request) {
    var call = verify(raw, request, READ);
    var args = call.arguments();
    SourceApiService.forbidPlaintextArguments(args);
    if ("OPEN".equals(text(args, "view"))) {
      only(args, Set.of("view", "practiceRef", "after"));
      if (args.has("practiceRef") && args.has("after")) throw new IllegalArgumentException("Invalid practice selection");
      return conversation.open(call.principal(), uuid(args, "practiceRef"), uuid(args, "after"));
    }
    if (args.has("view")) {
      only(args, Set.of("view","profileId","unitRef","offset","limit","practiceRef"));
      if (!"UNIT".equals(text(args, "view")) || text(args, "profileId") == null || text(args, "unitRef") == null)
        throw new IllegalArgumentException("Invalid unit selection");
      UUID profile = UUID.fromString(text(args, "profileId"));
      if (!profile.toString().equals(text(args, "profileId"))) throw new IllegalArgumentException("Expected canonical UUID");
      authorize(call, READ, "source", service.sourceOfProfile(call.tenant(),call.subject(),profile));
      if (args.has("practiceRef")) conversation.requirePracticeUnit(call.principal(), uuid(args, "practiceRef"), profile);
      var unit = service.readUnit(call.tenant(), call.subject(), profile, text(args, "unitRef"),
          args.has("offset") ? integer(args, "offset", 0) : null, args.has("limit") ? integer(args, "limit", 0) : null);
      if (!args.has("practiceRef")) return unit;
      var scoped = new java.util.LinkedHashMap<>(SourceApiNext.conversationUnit(unit));
      scoped.put("practiceRef", text(args,"practiceRef"));
      return scoped;
    }
    if (args.size() == 1 && args.has("commandKey")) {
      var key=SourceApiService.commandKey(text(args,"commandKey"));
      if (conversation != null) {
        var replay = conversation.command(call.principal(), key);
        if (replay.isPresent()) return replay.get();
        var prepared = conversation.preparedCommand(call.principal(), key);
        if (prepared.isPresent()) return prepared.get();
      }
      authorize(call,READ,"source",service.sourceOfCommand(call.tenant(),call.subject(),key));
      var result=service.readCommand(call.tenant(),call.subject(),key);
      return SourceApiNext.registration(result);
    }
    if (args.size() == 1 && args.has("sourceId")) {
      authorize(call, READ, "source", text(args,"sourceId"));
      return SourceApiNext.registration(service.readSource(call.tenant(), call.subject(), text(args, "sourceId")));
    }
    throw new IllegalArgumentException("Invalid source API read");
  }

  @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<?> invalid() {
    return error(400, "ONB_API_ARGUMENTS_INVALID", Map.of());
  }

  @ExceptionHandler(DomainFailure.class)
  ResponseEntity<?> failed(DomainFailure failure,HttpServletRequest request) {
    var properties = new java.util.LinkedHashMap<>(failure.properties());
    if ("ONB_API_PLAINTEXT_FORBIDDEN".equals(failure.code())) {
      if (conversation != null && request.getAttribute("sourceApiPrincipal") instanceof PrincipalContext p
          && request.getAttribute("sourceApiArguments") instanceof JsonNode args) properties.putAll(conversation.plaintextRecovery(p, args));
      properties.putIfAbsent("next", SourceApiNext.blocked(failure.code(), "HUMAN_THS",
          java.util.List.of(SourceApiConversation.choice("source.api.read", Map.of("view", "OPEN"), failure.code(), "Riapri la pratica per accedere al modulo THS.")),
          "Inserisci la credenziale solo nel modulo THS. Non incollarla in chat."));
    }
    if (!properties.containsKey("next") && Boolean.TRUE.equals(properties.get("retryable")) && request.getAttribute("sourceApiArguments") instanceof JsonNode args
        && properties.get("retryAfter") instanceof Number delay && properties.containsKey("deadline")) {
      String capability = (String)request.getAttribute("sourceApiCapability");
      String tool = capability != null && capability.startsWith("ouf.source.api.") ? capability.substring(4) : SourceApiNext.COLLECTIONS;
      properties.put("next",SourceApiNext.poll(tool,args,failure.code(),properties.get("deadline"),delay.longValue()));
    }
    if ("ONB_CONFIGURATION_WAIT".equals(failure.code()))
      properties.put("next",SourceApiNext.step("POLL",failure.code(),failure.getMessage()));
    return error(failure.status().value(),failure.code(),properties);
  }

  private ResponseEntity<?> error(int status,String code,Map<String,Object> properties) {
    var body = new java.util.LinkedHashMap<>(properties);
    body.put("code",code);
    body.put("workflowState","ERROR");
    body.put("reasonCode",code);
    body.putIfAbsent("retryable",false);
    body.putIfAbsent("next",SourceApiNext.blocked(code,"OPERATOR",java.util.List.of(),"La richiesta richiede una verifica prima di proseguire."));
    var reply = ResponseEntity.status(status);
    if (Boolean.TRUE.equals(body.get("retryable")) && body.get("retryAfter") instanceof Number seconds)
      reply.header(org.springframework.http.HttpHeaders.RETRY_AFTER,Long.toString(seconds.longValue()));
    return reply.body(body);
  }

  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied() {
    return error(403,"ONB_SOURCE_API_RECEIPT_INVALID",Map.of());
  }
}
