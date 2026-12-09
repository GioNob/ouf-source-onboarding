package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.api.TableReviewOwner.Failure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/trusted-human/table-review")
@ConditionalOnProperty(name = "ouf.workflow.table-review.mcp-url")
@EnableConfigurationProperties(TableReviewOwner.Settings.class)
public class TableReviewThsApi {
  private static final Pattern COMMAND_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9:._~\\-]{0,127}");
  private static final Set<String> DECISIONS = Set.of("APPROVED", "REJECTED", "CHANGES_REQUESTED");
  private static final String BATCH_DISABLED = "SEM_REVIEW_BATCH_DISABLED";
  private final OAuth2AuthorizedClientService clients;
  private final TableReviewOwner.Settings settings;
  private final TableReviewOwner owner;
  private final ObjectMapper json;

  public TableReviewThsApi(OAuth2AuthorizedClientService clients, ObjectMapper json, TableReviewOwner.Settings settings) {
    this.clients = clients;
    this.settings = settings;
    this.json = json;
    this.owner = new TableReviewOwner(settings, json);
  }

  @GetMapping("/")
  public ResponseEntity<byte[]> page(HttpServletRequest request) throws IOException {
    return asset(request, "table-review.html", MediaType.TEXT_HTML);
  }

  @GetMapping("/review.js")
  public ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    return asset(request, "table-review.js", MediaType.valueOf("text/javascript"));
  }

  @GetMapping("/review.css")
  public ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    return asset(request, "table-review.css", MediaType.valueOf("text/css"));
  }

  @GetMapping("/api/{id}")
  public ResponseEntity<?> card(@PathVariable String id, @RequestParam(required = false) String cursor,
      HttpServletRequest request) {
    String bearer = WorkflowThsApi.token(request, clients);
    CsrfToken csrf = csrf(request);
    return ok(Map.of("card", read(id, cursor, bearer), "csrfHeader", csrf.getHeaderName(), "csrfToken", csrf.getToken()));
  }

  @PostMapping(path = "/api/{id}/{action:patch|submit|confirm}", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<?> command(@PathVariable String id, @PathVariable String action, HttpServletRequest request)
      throws IOException {
    String bearer = WorkflowThsApi.token(request, clients);
    csrf(request);
    requireId(id);
    byte[] body = body(request, settings.commandBytes());
    JsonNode command = parse(body);
    var revision = command.path("expectedRevision");
    int fields = "submit".equals(action) ? 2 : 3;
    if (command.size() != fields || !revision.isIntegralNumber() || !revision.canConvertToLong()
        || revision.longValue() < 1 || !COMMAND_KEY.matcher(command.path("commandKey").asText("")).matches()
        || !command.path("commandKey").isTextual())
      throw invalidRequest();
    if ("patch".equals(action)) {
      var changes = command.path("changes");
      if (!changes.isArray() || changes.isEmpty() || changes.size() > settings.pageColumns()) throw invalidRequest();
      for (JsonNode change : changes) if (!change.isObject() || change.isEmpty()) throw invalidRequest();
    }
    if ("confirm".equals(action) && !text(command.path("mappingHash"))) throw invalidRequest();
    return ok(owner.command(id, action, body, bearer));
  }

  @GetMapping("/api/{id}/semantic")
  public ResponseEntity<?> semantic(@PathVariable String id, HttpServletRequest request) {
    String bearer = WorkflowThsApi.token(request, clients);
    JsonNode table = read(id, null, bearer);
    return ok(Map.of("tableRevision", table.path("revision"), "decisionBytes", settings.semanticDecisionBytes(),
        "semantic", context(table, bearer)));
  }

  @PostMapping(path = "/api/{id}/semantic/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<?> semanticDecision(@PathVariable String id, HttpServletRequest request) throws IOException {
    String bearer = WorkflowThsApi.token(request, clients);
    csrf(request);
    byte[] body = body(request, settings.semanticDecisionBytes());
    JsonNode decision = parse(body);
    var hash = decision.path("expectedContentHash");
    var choices = decision.path("items");
    if (decision.size() != 2 || !hash.isTextual() || !hash.asText().matches("[a-f0-9]{64}")
        || !choices.isArray() || choices.isEmpty())
      throw invalidRequest();

    // Re-resolve the owner context and current challenge using the HUMAN identity for every write.
    JsonNode table = read(id, null, bearer);
    if (!"SUBMITTED".equals(table.path("phase").asText()))
      throw new Failure(409, "THS_TABLE_REVIEW_NOT_SUBMITTED");
    JsonNode context = context(table, bearer);
    JsonNode batch = context.path("card");
    if (batch.isMissingNode() || !"OPEN".equals(batch.path("status").asText()))
      throw new Failure(409, "THS_TABLE_REVIEW_SEMANTIC_NOT_OPEN");
    if (!contains(context.path("allowedActions"), "DECIDE"))
      throw new Failure(403, "THS_TABLE_REVIEW_SEMANTIC_DECISION_DENIED");
    if (!hash.equals(batch.path("target_content_hash")))
      throw new Failure(412, "THS_REVIEW_STALE_CARD");
    validateChoices(choices, batch.path("items"));
    return ok(owner.semanticDecision(batch.path("challenge_id").asText(), body, bearer));
  }

  private JsonNode read(String id, String cursor, String bearer) {
    requireId(id);
    if (cursor != null && (cursor.isEmpty() || cursor.getBytes(StandardCharsets.UTF_8).length > settings.pageBytes()))
      throw invalidRequest();
    // The owner HTTP route serves the draft directly, including next. The MCP tool wraps it in tableDraft.
    JsonNode card = owner.page(id, cursor, bearer);
    var revision = card.path("revision");
    var items = card.path("items");
    if (!id.equals(card.path("tableReviewId").textValue()) || !text(card.path("analysisId"))
        || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
        || !text(card.path("phase")) || !card.path("allowedActions").isArray()
        || !card.path("semanticReviewRequired").isBoolean()
        || !items.isArray() || items.size() > settings.pageColumns()
        || card.hasNonNull("nextCursor") && (!text(card.path("nextCursor")) || items.isEmpty()))
      throw invalidOwner();
    int previous = -1;
    for (JsonNode item : items) {
      var ordinal = item.path("ordinal");
      var examples = item.path("examples");
      if (!ordinal.isIntegralNumber() || !ordinal.canConvertToInt() || ordinal.intValue() <= previous
          || !text(item.path("name")) || !text(item.path("disposition").path("kind"))
          || item.hasNonNull("examples") && (!examples.isArray() || examples.size() > 2))
        throw invalidOwner();
      for (JsonNode example : examples) if (example.isContainerNode()) throw invalidOwner();
      previous = ordinal.intValue();
    }
    return card;
  }

  private JsonNode context(JsonNode table, String bearer) {
    if (!table.path("semanticReviewRequired").asBoolean(false)) return json.createObjectNode().put("status", "EMPTY");
    if (BATCH_DISABLED.equals(table.path("code").textValue())
        || BATCH_DISABLED.equals(table.path("next").path("reasonCode").textValue()))
      throw new Failure(409, BATCH_DISABLED);
    String analysisId = table.path("analysisId").textValue();
    JsonNode context = owner.semanticContext(analysisId, bearer);
    if (BATCH_DISABLED.equals(context.path("code").textValue())) throw new Failure(409, BATCH_DISABLED);
    if (!analysisId.equals(context.path("reviewContextRef").textValue())) throw invalidOwner();
    var batch = context.path("card");
    if (!context.hasNonNull("card")) return context;
    var items = batch.path("items");
    if (!"REVIEW_BATCH".equals(batch.path("kind").textValue()) || !uuid(batch.path("challenge_id"))
        || !batch.path("target_content_hash").asText("").matches("[a-f0-9]{64}")
        || !items.isArray() || items.isEmpty() || !batch.path("itemCount").isIntegralNumber()
        || !batch.path("itemCount").canConvertToInt() || batch.path("itemCount").intValue() != items.size())
      throw invalidOwner();
    return context;
  }

  private static void validateChoices(JsonNode choices, JsonNode items) {
    if (choices.size() != items.size()) throw invalidRequest();
    var revisions = new HashMap<Integer, JsonNode>();
    for (JsonNode item : items) {
      int position = position(item);
      if (position < 1 || !uuid(item.path("revision_id"))
          || revisions.put(position, item.path("revision_id")) != null) throw invalidOwner();
    }
    var used = new HashSet<Integer>();
    int commentBytes = 0;
    for (JsonNode choice : choices) {
      int position = position(choice);
      String decision = choice.path("decision").asText("");
      var comment = choice.path("comment");
      if (!choice.isObject() || choice.size() != (choice.has("comment") ? 4 : 3) || position < 1 || !used.add(position)
          || !choice.path("revisionId").equals(revisions.get(position)) || !DECISIONS.contains(decision)
          || choice.has("comment") && !comment.isTextual()) throw invalidRequest();
      String note = comment.asText("");
      if (note.codePoints().count() > 500 || note.codePoints().anyMatch(Character::isISOControl)
          || "CHANGES_REQUESTED".equals(decision)
              && note.codePoints().filter(cp -> !Character.isWhitespace(cp) && !Character.isSpaceChar(cp)).count() < 10)
        throw invalidRequest();
      commentBytes += note.getBytes(StandardCharsets.UTF_8).length;
      if (commentBytes > 32 * 1024) throw invalidRequest();
    }
  }

  private static int position(JsonNode item) {
    var position = item.path("position");
    return position.isIntegralNumber() && position.canConvertToInt() ? position.intValue() : -1;
  }

  private static boolean uuid(JsonNode node) {
    return node.isTextual() && uuid(node.textValue());
  }

  private static boolean uuid(String value) {
    try {
      return UUID.fromString(value).toString().equals(value);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static boolean text(JsonNode node) {
    return node.isTextual() && !node.textValue().isBlank();
  }

  private static boolean contains(JsonNode actions, String action) {
    if (!actions.isArray()) return false;
    for (JsonNode allowed : actions) if (action.equals(allowed.textValue())) return true;
    return false;
  }

  private static void requireId(String id) {
    if (!uuid(id)) throw invalidRequest();
  }

  private static CsrfToken csrf(HttpServletRequest request) {
    if (!(request.getAttribute(CsrfToken.class.getName()) instanceof CsrfToken csrf))
      throw new Failure(403, "THS_CSRF_REQUIRED");
    return csrf;
  }

  private static byte[] body(HttpServletRequest request, int limit) throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(limit + 1);
    if (bytes.length > limit) throw new Failure(413, "THS_TABLE_REVIEW_COMMAND_TOO_LARGE");
    return bytes;
  }

  private JsonNode parse(byte[] body) {
    try {
      JsonNode value = json.readerFor(JsonNode.class)
          .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .readValue(body);
      if (value != null && value.isObject()) return value;
    } catch (IOException invalid) {
      throw invalidRequest();
    }
    throw invalidRequest();
  }

  private static Failure invalidRequest() {
    return new Failure(400, "THS_TABLE_REVIEW_INVALID");
  }

  private static Failure invalidOwner() {
    return new Failure(502, "THS_TABLE_REVIEW_OWNER_INVALID");
  }

  private static ResponseEntity<?> ok(Object body) {
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body);
  }

  private ResponseEntity<byte[]> asset(HttpServletRequest request, String name, MediaType type) throws IOException {
    WorkflowThsApi.token(request, clients);
    return WorkflowThsApi.asset(name, type);
  }

  @ExceptionHandler(Failure.class)
  ResponseEntity<?> failure(Failure failure) {
    var response = ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore());
    if (!failure.retryAfter.isEmpty()) response.header("Retry-After", failure.retryAfter);
    return response.body(Map.of("code", failure.code));
  }
}
