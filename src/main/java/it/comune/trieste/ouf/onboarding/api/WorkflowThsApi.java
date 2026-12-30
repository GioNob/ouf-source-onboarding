package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import it.comune.trieste.ouf.onboarding.application.RowCsvAccess;
import it.comune.trieste.ouf.onboarding.application.RowCsvMeanings;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Browser adapter only: domain decisions still traverse Gateway to their original owner. */
@RestController
@RequestMapping("/trusted-human/{flow:onboarding|semantic}")
@ConditionalOnProperty(name="ouf.workflow.ths.gateway-base-url")
public class WorkflowThsApi {
  @Value("${ouf.onboarding.row-model.codelist-v3-enabled:false}") private boolean thirdEnabled;
  private static final int OWNER_RESPONSE_CHARS=1_048_576;
  private static final int EXPANDED_CARD_BYTES=8*1_048_576;
  private static final int BATCH_DECISION_BYTES=60*1024;
  private static final Duration OWNER_TIMEOUT=Duration.ofSeconds(15);
  private static final String SEMANTIC_CHALLENGES="/api/trusted-human/v1/semantic-approval-challenges/";
  record OwnerResponse(int statusCode,String body,String retryAfter) {}
  private final OAuth2AuthorizedClientService clients;
  private final ObjectMapper json;
  private final URI gateway;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();
  public WorkflowThsApi(OAuth2AuthorizedClientService clients,ObjectMapper json,
      @Value("${ouf.workflow.ths.gateway-base-url}") String baseUrl){
    this.clients=clients;this.json=json;gateway=gatewayOrigin(baseUrl);
  }
  static URI gatewayOrigin(String baseUrl) {
    var gateway=URI.create(baseUrl);
    if(gateway.getHost()==null||gateway.getRawUserInfo()!=null||gateway.getRawQuery()!=null||gateway.getRawFragment()!=null
        ||!(gateway.getPath().isEmpty()||"/".equals(gateway.getPath()))
        ||!("https".equals(gateway.getScheme())||"http".equals(gateway.getScheme())&&Set.of("localhost","127.0.0.1").contains(gateway.getHost())))
      throw new IllegalArgumentException("THS_WORKFLOW_GATEWAY_INVALID");
    return gateway;
  }
  private URI owner(String flow,UUID id,String suffix){
    String path=switch(flow){case "onboarding"->"/api/trusted-human/v1/approval-challenges/"+id+("/meanings".equals(suffix)?"":"/review");
      case "semantic"->SEMANTIC_CHALLENGES+id;
      default->throw new IllegalArgumentException("THS_WORKFLOW_INVALID");};
    return URI.create(gateway.toString().replaceAll("/+$","")+path+suffix);
  }
  @Value("${ouf.onboarding.row-model.csv-version-enabled:false}") private boolean versions;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private it.comune.trieste.ouf.onboarding.application.ReferenceReview references;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private it.comune.trieste.ouf.onboarding.application.RowCsvPractice csv;

  @GetMapping("/") public ResponseEntity<byte[]> page(HttpServletRequest request)throws IOException {
    token(request);
    var html=asset("workflow-review.html",MediaType.TEXT_HTML);
    String view=request.getParameter("view");
    if(!versions || csv==null || view==null || !Set.of("destinations","csv-version","rename").contains(view)
        || !request.getRequestURI().endsWith("/onboarding/")) return html;
    var person=SourceApiThs.principal(request);
    var csrf=SourceApiThs.csrf(request);
    var context=json.createObjectNode().put("csrfHeader",csrf.getHeaderName()).put("csrfToken",csrf.getToken());
    if("rename".equals(view)) {
      var id=it.comune.trieste.ouf.onboarding.application.CsvHuman.id(request.getParameter("practice"));
      context.set("rename",csv.renameView(person,id,Integer.parseInt(request.getParameter("revision"))));
    }
    String meta="<meta name=\"csv-review\" content=\""+SourceApiThs.esc(context.toString())+"\">";
    String page=new String(html.getBody(),StandardCharsets.UTF_8).replace("</head>",meta+"</head>");
    return new ResponseEntity<>(page.getBytes(StandardCharsets.UTF_8),html.getHeaders(),html.getStatusCode());
  }

  @GetMapping("/review.js")
  public ResponseEntity<byte[]> script(HttpServletRequest request)throws IOException {
    token(request);
    var script=asset("workflow-review.js",MediaType.valueOf("text/javascript"),
        versions && request.getRequestURI().endsWith("/onboarding/review.js"),
        references!=null && request.getRequestURI().endsWith("/onboarding/review.js"));
    if (thirdEnabled) return script;
    // The shared page is also served by installations with the legacy profile.
    var legacy=new String(script.getBody(),StandardCharsets.UTF_8).replace(
        "I dubbi restano da decidere e non bloccano il caricamento. Gli originali restano riservati.",
        "I dubbi richiedono una verifica della persona. L’acquisizione continua e gli originali restano riservati.");
    return new ResponseEntity<>(legacy.getBytes(StandardCharsets.UTF_8),script.getHeaders(),script.getStatusCode());
  }
  @GetMapping("/review.css") public ResponseEntity<byte[]> css(HttpServletRequest request)throws IOException{token(request);return asset("workflow-review.css",MediaType.valueOf("text/css"));}
  @GetMapping("/api/{id}") public ResponseEntity<?> card(@PathVariable String flow,@PathVariable UUID id,HttpServletRequest request)throws Exception{
    String access=token(request);var response=send(HttpRequest.newBuilder(owner(flow,id,"")).GET(),access);
    // An accepted access command invalidates the old challenge. Supply a fresh
    // session CSRF token for reconciliation without exposing the obsolete card.
    if ("onboarding".equals(flow) && response.statusCode()==412) {
      var failure=json.readTree(response.body());
      var csrf=(CsrfToken)request.getAttribute(CsrfToken.class.getName());
      if ("THS_REVIEW_STALE_CARD".equals(failure.path("code").asText(failure.path("detail").asText()))
          && (csrf!=null || "VERIFYING".equals(failure.path("state").textValue())))
        return staleCard(failure,csrf,response.retryAfter());
    }
    if(response.statusCode()!=200)return upstream(response);
    CsrfToken csrf=(CsrfToken)request.getAttribute(CsrfToken.class.getName());
    if(csrf==null)throw new ResponseStatusException(HttpStatus.FORBIDDEN,"THS_CSRF_REQUIRED");
    var card=json.readTree(response.body());
    if("onboarding".equals(flow)){
      if(!(card instanceof ObjectNode)||!id.toString().equals(card.path("challenge_id").textValue()))
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"THS_REVIEW_INVALID");
    }
    if(references!=null && "onboarding".equals(flow) && card.path("csvPractice").asBoolean()
        && "CREATED".equals(card.path("status").asText())) {
      try {
        var defaults=references.defaults(SourceApiThs.principal(request),UUID.fromString(card.path("onboarding_version_id").asText()));
        ((ObjectNode)card).set("referenceBindings",json.valueToTree(defaults));
      } catch(RuntimeException unavailable) {
        // Leave the rest of the review available. The separate section offers a fresh read.
      }
    }
    return ThsRetryAfter.apply(ResponseEntity.ok(),ThsRetryAfter.seconds(response.retryAfter())).cacheControl(CacheControl.noStore()).body(Map.of("card",card,"csrfHeader",csrf.getHeaderName(),"csrfToken",csrf.getToken()));
  }

  static ResponseEntity<?> staleCard(JsonNode failure,CsrfToken csrf) {
    return staleCard(failure,csrf,"");
  }

  private static ResponseEntity<?> staleCard(JsonNode failure,CsrfToken csrf,String retryAfter) {
    var response=ResponseEntity.status(412).cacheControl(CacheControl.noStore());
    ThsRetryAfter.apply(response,ThsRetryAfter.seconds(retryAfter));
    var reply=new LinkedHashMap<String,Object>();
    reply.put("code","THS_REVIEW_STALE_CARD");
    if (csrf!=null) {
      reply.put("csrfHeader",csrf.getHeaderName());
      reply.put("csrfToken",csrf.getToken());
    }
    if ("VERIFYING".equals(failure.path("state").textValue())) {
      reply.put("state","VERIFYING");
      return response.body(reply);
    }
    var replacement=failure.path("replacementChallengeId").asText();
    if (replacement.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) reply.put("replacementChallengeId",replacement);
    var message=failure.path("message").textValue();
    if ("STALE".equals(failure.path("state").textValue()) && message!=null) {
      reply.put("state","STALE");
      reply.put("message",message);
    }
    var closed=failure.path("closed");
    var reason=closed.path("reason").asText();
    if (Set.of("REPLACED","STALE","CURRENT").contains(reason)) {
      var shown=new LinkedHashMap<String,Object>();
      shown.put("reason",reason);
      try { shown.put("at",java.time.Instant.parse(closed.path("at").asText()).toString()); }
      catch (java.time.DateTimeException unknown) { /* The page still says what happened. */ }
      reply.put("closed",shown);
    }
    return response.body(reply);
  }

  @PostMapping("/api/{id}/{action}") public ResponseEntity<String> action(@PathVariable String flow,@PathVariable UUID id,
      @PathVariable String action,@RequestBody byte[] body,HttpServletRequest request)throws Exception{
    String access=token(request);
    if("onboarding".equals(flow)){
      boolean meanings="meanings".equals(action);
      if ("access".equals(action) || meanings) {
        String checked=meanings?null:request.getHeader(RowCsvAccess.CHECKED);
        if (meanings) RowCsvMeanings.parseCommand(body);
        else RowCsvAccess.parseCommand(body,checked);
        var post=HttpRequest.newBuilder(owner(flow,id,"/"+action)).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (checked!=null) post.header(RowCsvAccess.CHECKED,checked);
        var result=send(post,access);
        return upstream(result);
      }
      if(body.length>("changes".equals(action)?52*1024:"confirm".equals(action)?16*1024:4096))throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
      JsonNode proposed;
      try {
        proposed=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
      } catch (IOException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
      }
      if(proposed==null||!proposed.isObject())throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
      boolean budget="budget".equals(action);
      boolean confirm="confirm".equals(action);
      boolean comparison=confirm && proposed.has("comparisonFingerprint");
      boolean links=proposed.has("shownLinkOrdinals");
      if (links && (!confirm || !columnOrdinals(proposed.get("shownLinkOrdinals"))))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"CSV_LINKS_INVALID");
      boolean replacement=proposed.has("confirmReplacement");
      if (replacement && (!confirm || !proposed.get("confirmReplacement").isBoolean()))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
      if(!Set.of("confirm","reject","changes","activate","resume","budget").contains(action)
          ||confirm && proposed.has("consentExpiresAt") && !proposed.get("consentExpiresAt").isNull()
              && !proposed.get("consentExpiresAt").isTextual()
          ||proposed.size()-(links?1:0)-(replacement?1:0)-(confirm && proposed.has("consentExpiresAt")?1:0)!=(budget?7:"resume".equals(action)||comparison?4:"changes".equals(action)||confirm?3:2)
          ||!proposed.hasNonNull("configurationHash")||!proposed.has("expectedVersion")
          ||confirm&&(!proposed.path("termReviewFingerprint").isTextual()
              ||!proposed.path("termReviewFingerprint").asText().matches("sha256:[a-f0-9]{64}"))
          ||comparison&&(!proposed.path("comparisonFingerprint").isTextual()
              ||!proposed.path("comparisonFingerprint").asText().matches("sha256:[a-f0-9]{64}"))
          ||!proposed.get("configurationHash").isTextual()||!proposed.get("configurationHash").asText().matches("sha256:[a-f0-9]{64}")
          ||!proposed.get("expectedVersion").isIntegralNumber()||!proposed.get("expectedVersion").canConvertToLong()||proposed.get("expectedVersion").asLong()<0)
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
      if("changes".equals(action)){
        var notes=proposed.path("reviewFeedback");
        if(!notes.isArray()||notes.isEmpty()||notes.size()>128)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
        for(var note:notes)if(!note.isObject()||note.size()!=(note.has("comment")||note.has("agentNote")?3:2)
            ||!Set.of("FIELD","IDENTITY","SEMANTIC","LIMITS").contains(note.path("section").asText(""))
            ||note.has("agentNote")&&(!note.get("agentNote").isTextual()||note.get("agentNote").textValue().isBlank()
                ||note.get("agentNote").textValue().length()>500)
            ||!note.path("target").isTextual()||note.has("comment")&&(!note.get("comment").isTextual()||note.get("comment").textValue().length()>500))
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
      }
      if("resume".equals(action)&&(!proposed.has("expectedGeneration")||!proposed.get("expectedGeneration").isIntegralNumber()
          ||!proposed.get("expectedGeneration").canConvertToLong()||proposed.get("expectedGeneration").asLong()<1
          ||!proposed.path("blockedCode").isTextual()
          ||!it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.humanRecheckCode(proposed.get("blockedCode").asText())))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
      if(budget&&(!proposed.path("expectedGeneration").isIntegralNumber()||!proposed.path("expectedGeneration").canConvertToLong()
          ||proposed.path("expectedGeneration").asLong()<0||!proposed.path("commandKey").isTextual()
          ||!proposed.path("commandKey").asText().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
          ||!proposed.path("reason").isTextual()||proposed.path("reason").asText().strip().length()<10
          ||proposed.path("reason").asText().length()>500||proposed.path("reason").asText().chars().anyMatch(Character::isISOControl)
          ||!proposed.path("maximumAttempts").isIntegralNumber()||!proposed.path("maximumAttempts").canConvertToInt()
          ||proposed.path("maximumAttempts").asInt()!=3||!proposed.path("maximumElapsedSeconds").isIntegralNumber()
          ||!proposed.path("maximumElapsedSeconds").canConvertToInt()||proposed.path("maximumElapsedSeconds").asInt()!=900))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
    }else if("semantic".equals(flow)&&"decision".equals(action)){
      var current=send(HttpRequest.newBuilder(owner(flow,id,"")).GET(),access);
      if(current.statusCode()!=200)return upstream(current);
      var card=json.readTree(current.body());
      boolean batch=isReviewBatch(card);
      if(batch&&body.length>BATCH_DECISION_BYTES)throw invalidReview();
      if(!batch&&body.length>4096)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
      JsonNode proposed;
      if(batch){
        try{proposed=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);}
        catch(com.fasterxml.jackson.core.JsonProcessingException malformed){throw invalidReview();}
      }else proposed=json.readTree(body);
      if(proposed==null||!proposed.isObject())throw invalidReview();
      if(!proposed.path("expectedContentHash").isTextual()||!proposed.get("expectedContentHash").asText().matches("[a-f0-9]{64}"))throw invalidReview();
      if(batch){
        var items=proposed.path("items");
        var count=card.path("itemCount");
        if(!count.isIntegralNumber()||!count.canConvertToInt()||!items.isArray()||items.size()!=count.intValue())throw invalidReview();
      }else if(proposed.size()!=2||!Set.of("APPROVED","REJECTED").contains(proposed.path("decision").asText("")))throw invalidReview();
      if(!proposed.get("expectedContentHash").equals(card.path("target_content_hash")))
        throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD");
      if(!batch)body=json.writeValueAsBytes(Map.of("decision",proposed.get("decision").asText()));
    }else if("semantic".equals(flow)&&"publish".equals(action)){
      // Semantic authorizes publication and rejects batch challenges on the publish route.
      if(body.length>4096)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
      JsonNode proposed=json.readTree(body);
      if(proposed==null||!proposed.isObject()||proposed.size()!=2
          ||!proposed.path("approvalDecisionId").isTextual()||!proposed.get("approvalDecisionId").asText().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
          ||!proposed.path("contentHash").isTextual()||!proposed.get("contentHash").asText().matches("[a-f0-9]{64}"))throw invalidReview();
    }else{
      throw invalidReview();
    }
    var builder=HttpRequest.newBuilder(owner(flow,id,"/"+action)).header("Content-Type","application/json")
        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    if("publish".equals(action))builder.header("Idempotency-Key","ths-semantic-publish:"+id);
    return upstream(send(builder,access));
  }
  // The positions of the columns in the file, in order. The owner compares them with its own calculation.
  private static boolean columnOrdinals(JsonNode positions) {
    int previous=-1;
    for (var position:positions) {
      if (!position.isInt() || position.intValue()<=previous || position.intValue()>=1024) return false;
      previous=position.intValue();
    }
    return positions.isArray();
  }
  private OwnerResponse send(HttpRequest.Builder builder,String access)throws IOException,InterruptedException{
    String path=builder.build().uri().getPath();
    boolean semantic=path.startsWith(SEMANTIC_CHALLENGES);
    var maximum=!semantic && "POST".equals(builder.build().method())?Duration.ofSeconds(60):OWNER_TIMEOUT;
    return send(http,json,builder,"Bearer "+access,OwnerWindow.nested(maximum,semantic?15:55));
  }
  static OwnerResponse send(HttpClient http,ObjectMapper json,HttpRequest.Builder builder,String authorization,Duration timeout)
      throws IOException,InterruptedException{
    var request=builder.header("Authorization",authorization).header("Accept","application/json")
        .timeout(timeout).build();
    boolean semanticCard="GET".equals(request.method()) && request.uri().getPath().startsWith(SEMANTIC_CHALLENGES);
    boolean onboardingCard="GET".equals(request.method()) && request.uri().getPath().endsWith("/review");
    // Review details can repeat configuration as field rows, verified pins and a diff.
    int maximumBytes=semanticCard||onboardingCard?EXPANDED_CARD_BYTES:3*OWNER_RESPONSE_CHARS;
    var received=new ByteArrayOutputStream();
    HttpResponse<Void> response;
    try{
      response=http.send(request,info->HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk->{
        chunk.ifPresent(bytes->{
          if(bytes.length>maximumBytes-received.size())throw responseTooLarge();
          received.writeBytes(bytes);
        });
      }));
    }catch(IOException failure){
      if(failure.getCause() instanceof ResponseStatusException tooLarge)throw tooLarge;
      throw failure;
    }
    String body=received.toString(StandardCharsets.UTF_8);
    if(body.length()>OWNER_RESPONSE_CHARS && !(response.statusCode()==200 && (onboardingCard||semanticCard&&isExpandedSemanticCard(json,body))))
      throw responseTooLarge();
    return new OwnerResponse(response.statusCode(),body,response.headers().firstValue("Retry-After").orElse(""));
  }
  private static ResponseStatusException invalidReview(){
    return new ResponseStatusException(HttpStatus.BAD_REQUEST,"THS_REVIEW_INVALID");
  }
  private static boolean isReviewBatch(JsonNode card){
    return "REVIEW_BATCH".equals(card.path("kind").textValue());
  }
  private static boolean isExpandedSemanticCard(ObjectMapper json,String body){
    try{
      var card=json.readTree(body);
      return isReviewBatch(card)||"VALUE_MAP".equals(card.path("artifact_type").textValue());
    }
    catch(com.fasterxml.jackson.core.JsonProcessingException failure){return false;}
  }
  private static ResponseStatusException responseTooLarge(){
    return new ResponseStatusException(HttpStatus.BAD_GATEWAY,"THS_OWNER_RESPONSE_TOO_LARGE");
  }
  private String token(HttpServletRequest request){
    return token(request,clients);
  }
  static String token(HttpServletRequest request,OAuth2AuthorizedClientService clients){
    if(!Boolean.TRUE.equals(request.getAttribute("ouf.permissionThsSession"))
        ||!(SecurityContextHolder.getContext().getAuthentication() instanceof OAuth2AuthenticationToken authentication))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"THS_SESSION_REQUIRED");
    var client=clients.loadAuthorizedClient(authentication.getAuthorizedClientRegistrationId(),authentication.getName());
    if(client==null||!"ouf-ths".equals(client.getClientRegistration().getRegistrationId()))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"THS_SESSION_REQUIRED");
    return client.getAccessToken().getTokenValue();
  }
  private static ResponseEntity<String> upstream(OwnerResponse response){
    int status=response.statusCode();
    int seconds=ThsRetryAfter.seconds(response.retryAfter());
    if(RowRetry.temporary(status) && seconds>0)
      return ThsRetryAfter.apply(ResponseEntity.status(status),seconds).cacheControl(CacheControl.noStore()).build();
    if(status<200||status>=500||status>=300&&status<400)
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"THS_WORKFLOW_OWNER_UNAVAILABLE");
    var reply=ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore());
    ThsRetryAfter.apply(reply,seconds);
    return reply.body(response.body());
  }
  static ResponseEntity<byte[]> asset(String name,MediaType type)throws IOException{
    return asset(name,type,false,false);
  }
  private static ResponseEntity<byte[]> asset(String name,MediaType type,boolean versions,boolean references)throws IOException{
    return ResponseEntity.ok().contentType(type).cacheControl(CacheControl.noStore())
        .header("X-Content-Type-Options","nosniff").header("Referrer-Policy","no-referrer").header("X-Frame-Options","DENY")
        .header("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
        .body(ThsAssets.read(name,versions,references));
  }
}

