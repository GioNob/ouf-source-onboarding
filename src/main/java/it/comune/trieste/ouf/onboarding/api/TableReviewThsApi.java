package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.application.RowCsvTermCommands;
import it.comune.trieste.ouf.onboarding.application.RowCsvTermCommands.Refusal;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import it.comune.trieste.ouf.onboarding.api.TableReviewOwner.Failure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
  private static final Pattern CURSOR = Pattern.compile("[A-Za-z0-9_-]{1,8192}");
  private static final Pattern COMMAND_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9:._~\\-]{0,127}");
  private static final Set<String> DECISIONS = Set.of("APPROVED", "REJECTED", "CHANGES_REQUESTED");
  private static final String BATCH_DISABLED = "SEM_REVIEW_BATCH_DISABLED";
  private final OAuth2AuthorizedClientService clients;
  private final TableReviewOwner.Settings settings;
  private final TableReviewOwner owner;
  private final ObjectMapper json;

  private final Clock clock;

  @Autowired
  public TableReviewThsApi(OAuth2AuthorizedClientService clients, ObjectMapper json, TableReviewOwner.Settings settings) {
    this(clients, json, settings, new TableReviewOwner(settings, json), Clock.systemUTC());
  }

  TableReviewThsApi(OAuth2AuthorizedClientService clients, ObjectMapper json, TableReviewOwner.Settings settings,
      TableReviewOwner owner, Clock clock) {
    this.clock = clock;
    this.clients = clients;
    this.settings = settings;
    this.json = json;
    this.owner = owner;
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
      if (!changes.isArray() || changes.isEmpty() || changes.size() > 8) throw invalidRequest();
      for (JsonNode change : changes) if (!change.isObject() || change.isEmpty()) throw invalidRequest();
    }
    if ("confirm".equals(action) && !text(command.path("mappingHash"))) throw invalidRequest();
    JsonNode receipt = owner.command(id, action, body, bearer);
    if (!id.equals(receipt.path("tableReviewId").textValue()) || !digest(receipt.path("analysisId"))
        || !receipt.path("revision").isIntegralNumber() || !receipt.get("revision").canConvertToLong() || receipt.get("revision").longValue() < 1
        || receipt.get("revision").longValue() != revision.longValue() + 1 || !text(receipt.path("phase"))
        || receipt.has("outcomes") && !receipt.get("outcomes").isArray()) throw invalidOwner();
    return ok(receipt);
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
    ObjectNode decision = parse(body);
    var hash = decision.path("expectedContentHash");
    var choices = decision.path("items");
    if (decision.size() != 2 || !hash.isTextual() || !hash.asText().matches("[a-f0-9]{64}")
        || !choices.isArray() || choices.isEmpty() || choices.size() > 100)
      throw invalidRequest();

    // Re-resolve the owner context and current challenge using the HUMAN identity for every write.
    JsonNode table = read(id, null, bearer);
    if (!"SUBMITTED".equals(table.path("phase").asText()))
      throw new Failure(409, "THS_TABLE_REVIEW_NOT_SUBMITTED");
    JsonNode context = context(table, bearer);
    JsonNode batch = context.path("card");
    if (batch.isMissingNode() || !"OPEN".equals(batch.path("status").asText()))
      throw new Failure(409, "THS_TABLE_REVIEW_SEMANTIC_NOT_OPEN");
    if (!Instant.parse(batch.get("expires_at").asText()).isAfter(clock.instant()))
      throw new Failure(412, "THS_REVIEW_STALE_CARD");
    if (!contains(context.path("allowedActions"), "WAIT_HUMAN_DECISION"))
      throw new Failure(403, "THS_TABLE_REVIEW_SEMANTIC_DECISION_DENIED");
    if (!hash.equals(batch.path("target_content_hash")))
      throw new Failure(412, "THS_REVIEW_STALE_CARD");
    validateChoices(choices, batch.path("items"));
    var receipt = owner.semantic(bearer).decide(batch.get("challenge_id").asText(), decision);
    if (receipt == null || !batch.get("challenge_id").equals(receipt.path("reviewBatchId"))
        || !"DECIDED".equals(receipt.path("state").textValue()) || !receipt.path("items").isArray()
        || choices.size() != receipt.get("items").size()) throw invalidOwner();
    for (JsonNode choice : choices) {
      var result = receipt.get("items").path(position(choice) - 1);
      if (position(choice) != position(result) || !choice.get("revisionId").equals(result.path("revisionId"))
          || !choice.get("decision").equals(result.path("decision"))) throw invalidOwner();
    }
    return ok(receipt);
  }

  private JsonNode read(String id, String cursor, String bearer) {
    requireId(id);
    if (cursor != null && !CURSOR.matcher(cursor).matches())
      throw invalidRequest();
    // The owner HTTP route serves the draft directly, including next. The MCP tool wraps it in tableDraft.
    JsonNode card = owner.page(id, cursor, bearer);
    var revision = card.path("revision");
    var items = card.path("items");
    if (!id.equals(card.path("tableReviewId").textValue()) || !digest(card.path("analysisId"))
        || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
        || !text(card.path("phase")) || !card.path("allowedActions").isArray()
        || !card.path("semanticReviewRequired").isBoolean()
        || !items.isArray() || items.size() > settings.pageColumns()
        || card.hasNonNull("nextCursor") && (!text(card.path("nextCursor")) || !CURSOR.matcher(card.path("nextCursor").asText("")).matches() || card.path("nextCursor").asText().equals(cursor)))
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
    if (!table.path("semanticReviewRequired").asBoolean(false)) return json.createObjectNode().put("state", "NONE");
    if (BATCH_DISABLED.equals(table.path("code").textValue())
        || BATCH_DISABLED.equals(table.path("next").path("reasonCode").textValue()))
      throw new Failure(409, BATCH_DISABLED);
    String analysisId = table.path("analysisId").textValue();
    var remote = owner.semantic(bearer);
    try {
      var observation = RowCsvTermCommands.readContext(remote, "table:" + analysisId + ":context", analysisId);
      String state = observation.path("state").asText();
      var context = json.createObjectNode().put("state", state);
      if ("NONE".equals(state) || "COLLECTING".equals(state)) return context;
      if (!Set.of("UNDER_REVIEW", "DECIDED", "EXPIRED").contains(state)) throw invalidOwner();
      var card = batchCard(remote, analysisId, observation, state);
      context.set("allowedActions", observation.get("allowedActions"));
      context.set("card", card);
      return context;
    } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
      throw invalidOwner();
    }
  }

  private static JsonNode batchCard(RowCsvTermGateway remote, String analysisId, JsonNode observation, String state) {
    String status = "UNDER_REVIEW".equals(state) ? "OPEN" : state;
    var batch = observation.path("reviewBatchId");
    var challenge = observation.path("currentChallenge");
    int count = observation.path("itemCount").asInt();
    if (!uuid(batch) || !batch.equals(challenge.path("challengeId"))
        || !status.equals(challenge.path("challengeStatus").textValue()) || !observation.path("allowedActions").isArray()
        || !observation.path("itemCount").isInt() || count < 1 || count > 100) throw invalidOwner();

    var revisions = new HashSet<String>();
    var rows = new ArrayList<JsonNode>(count);
    RowCsvTermCommands.readPages(remote, analysisId, batch.textValue(), state, "table:" + batch.textValue() + ":items:",
        observation, page -> {
          if (!observation.get("itemCount").equals(page.path("itemCount"))
              || rows.size() + page.get("items").size() > count) throw invalidOwner();
          for (var item : page.get("items")) {
            if (position(item) != rows.size() + 1 || !uuid(item.path("revisionId"))
                || !revisions.add(item.get("revisionId").textValue())) throw invalidOwner();
            rows.add(item);
          }
        });
    if (rows.size() != count) throw invalidOwner();
    var card = remote.card(batch.textValue());
    if (card == null || !"REVIEW_BATCH".equals(card.path("kind").textValue())
        || !batch.equals(card.path("challenge_id")) || !digest(card.path("target_content_hash"))
        || !card.path("items").isArray() || card.get("items").size() != count
        || !observation.get("itemCount").equals(card.path("itemCount"))) throw invalidOwner();
    if (!status.equals(card.path("status").textValue()))
      throw new Failure(409, "SEM_REVIEW_BATCH_CHANGED");
    Instant.parse(card.path("expires_at").asText());
    for (int i = 0; i < count; i++) {
      checkRow(card.get("items").get(i), rows.get(i), i + 1, status);
    }
    return card;
  }

  private static void checkRow(JsonNode item, JsonNode row, int expectedPosition, String status) {
    if (position(item) != expectedPosition || !row.get("revisionId").equals(item.path("revision_id"))
        || !text(row.path("semanticId")) || !text(row.path("artifactType"))
        || !row.path("semanticId").equals(item.path("semantic_id"))
        || !row.path("artifactType").equals(item.path("artifact_type"))) throw invalidOwner();
    if ("DECIDED".equals(status)) {
      String decision = item.path("decision").asText();
      boolean approved = "APPROVED".equals(decision);
      if (!DECISIONS.contains(decision) || !(approved ? "PUBLISHED" : decision).equals(row.path("itemState").asText())
          || approved && (!uuid(item.path("publicationSetId"))
              || !item.get("publicationSetId").equals(row.at("/publication/publicationSetId")))) throw invalidOwner();
    } else if (item.hasNonNull("decision") || "OPEN".equals(status) && !"UNDER_REVIEW".equals(row.path("itemState").textValue()))
      throw invalidOwner();
  }

  private static boolean digest(JsonNode node) {
    return node.isTextual() && node.textValue().matches("[a-f0-9]{64}");
  }

  private static void validateChoices(JsonNode choices, JsonNode items) {
    if (choices.size() != items.size()) throw invalidRequest();
    var used = new HashSet<Integer>();
    int commentBytes = 0;
    for (JsonNode choice : choices) {
      int position = position(choice);
      String decision = choice.path("decision").asText("");
      var comment = choice.path("comment");
      if (!choice.isObject() || choice.size() != (choice.has("comment") ? 4 : 3) || position < 1 || !used.add(position)
          || position > items.size() || !choice.path("revisionId").equals(items.get(position - 1).get("revision_id")) || !DECISIONS.contains(decision)
          || choice.has("comment") && !comment.isTextual()) throw invalidRequest();
      String note = comment.asText("");
      if (!StandardCharsets.UTF_8.newEncoder().canEncode(note) || note.codePoints().count() > 500 || note.codePoints().anyMatch(Character::isISOControl)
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

  private ObjectNode parse(byte[] body) {
    try {
      JsonNode value = json.readerFor(JsonNode.class)
          .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .readValue(body);
      if (value instanceof ObjectNode object) return object;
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

  @ExceptionHandler(Refusal.class)
  ResponseEntity<?> semanticFailure(Refusal refusal) {
    int status = switch (refusal.reason) {
      case "WAITING" -> 503;
      case "LOGIN_REQUIRED" -> 401;
      case "REVOKED" -> 403;
      case "SEM_REVIEW_BATCH_STALE_CARD" -> 412;
      case "CSV_TERM_INTEGRITY" -> 502;
      case BATCH_DISABLED, "SEM_REVIEW_BATCH_ALREADY_DECIDED", "APPROVAL_CHALLENGE_NOT_OPEN",
          "SEM_REVIEW_BATCH_CHANGED", "PROPOSAL_RECONCILE_REQUIRED" -> 409;
      default -> 422;
    };
    if (status == 502) return failure(invalidOwner());
    return failure(new Failure(status, refusal.reason,
        refusal.delay == null || refusal.delay.isZero() ? "" : Long.toString(refusal.delay.toSeconds())));
  }

  @ExceptionHandler(Failure.class)
  ResponseEntity<?> failure(Failure failure) {
    var response = ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore());
    if (!failure.retryAfter.isEmpty()) response.header("Retry-After", failure.retryAfter);
    if (!failure.retryable && failure.status >= 500) response.header("X-OUF-Retryable", "false");
    return response.body(Map.of("code", failure.code, "retryable", failure.retryable));
  }
}
