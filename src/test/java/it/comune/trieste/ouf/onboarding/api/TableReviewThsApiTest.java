package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TableReviewThsApiTest {
  private static final String TABLE = "045a780d-420b-4e16-a3d0-77d4e5e07d01";
  private static final String ANALYSIS = "a".repeat(64);
  private static final String BROWSER = "/trusted-human/table-review/api/" + TABLE;
  private static final String MCP_COLLECTION = "/api/internal/v1/mcp/table-review";
  private static final String MCP = MCP_COLLECTION + "/" + TABLE;
  private static final String CONTEXT = "/api/semantic/v1/proposal-commands/read";
  private static final String SEMANTIC = "/api/trusted-human/v1/semantic-approval-challenges";
  private static final String CHALLENGE = "00000000-0000-4000-8000-000000000100";
  private static final String REVISION = "ab143c39-857f-46a9-9b9e-38a3e28b035a";
  private static final String HASH = "a".repeat(64);
  private static final String CURSOR = "A_-B".repeat(33) + "AA";
  private final ManagedProfileRecoveryThsTest login = new ManagedProfileRecoveryThsTest();
  private final ObjectMapper json = new ObjectMapper();
  private final MockHttpSession session = new MockHttpSession();
  private final List<Call> calls = new ArrayList<>();
  private boolean semanticDisabled;
  private boolean semanticRequired = true;
  private boolean mcpBatchDisabled;
  private Map<String,JsonNode> vectors;
  private JsonNode mcp;
  private ObjectNode observation, nextPage;
  private String cardName = "card-OPEN-" + CHALLENGE;
  private int readStatus = 200;

  private record Call(String method, String path, String query, String authorization, String body) {}

  @Test void d129RemainsTheOnlyReviewWithRowModelAbsentOrDisabled() {
    String origin = "https://" + java.util.UUID.randomUUID() + ".invalid";
    var runner = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withUserConfiguration(TableReviewThsApi.class,RowModelApi.class,RowModelThs.class,
            it.comune.trieste.ouf.onboarding.application.RowModelService.class,
            it.comune.trieste.ouf.onboarding.application.RowModelArchive.class)
        .withBean(ObjectMapper.class, () -> json)
        .withBean(org.springframework.security.oauth2.client.OAuth2AuthorizedClientService.class,
            () -> org.mockito.Mockito.mock(org.springframework.security.oauth2.client.OAuth2AuthorizedClientService.class))
        .withPropertyValues("ouf.authorization.ths.enabled=true",
            "ouf.workflow.table-review.mcp-url="+origin+MCP_COLLECTION);
    for (var context : List.of(runner,runner.withPropertyValues("ouf.onboarding.row-model.enabled=false"))) {
      context.run(ctx -> {
        assertThat(ctx).hasSingleBean(TableReviewThsApi.class).doesNotHaveBean(RowModelApi.class)
            .doesNotHaveBean(RowModelThs.class).doesNotHaveBean(it.comune.trieste.ouf.onboarding.application.RowModelService.class)
            .doesNotHaveBean(it.comune.trieste.ouf.onboarding.application.RowModelArchive.class);
        var limits = ctx.getBean(TableReviewOwner.Settings.class);
        assertThat(limits.pageColumns()).isEqualTo(8);
        assertThat(limits.pageBytes()).isEqualTo(8192);
        assertThat(limits.commandBytes()).isEqualTo(8192);
      });
    }
  }

  @AfterEach void cleanup() {
    login.clear();
  }

  private boolean filtered;
  @Test void emptyPageStillLeadsToTheNextColumns() throws Exception {
    filtered=true;
    var mvc=mvc(8192);
    var first=card(mvc);
    assertThat(first.at("/card/items")).isEmpty();
    assertThat(read(mvc,first.at("/card/nextCursor").asText()).at("/card/items/0/ordinal").asInt()).isEqualTo(8);
  }

  @Test void readsEachCursorAndForwardsCommandsWithTheirExactRevisionAndKey() throws Exception {
    var mvc = mvc(8192);
    JsonNode first = card(mvc);
    assertThat(calls.getFirst()).isEqualTo(new Call("GET", MCP, "limit=8&maxBytes=8192", "Bearer fixture-private-token", ""));
    assertThat(first.has("tableDraft")).isFalse();
    assertThat(first.path("card").path("items").size()).isEqualTo(8);
    assertThat(first.at("/card/items/0/disposition/kind").asText()).isEqualTo("CANDIDATE");
    assertThat(first.at("/card/items/0/disposition/alternatives/0/assessRef").asText()).isEqualTo("assess-1");
    assertThat(first.at("/card/items/0/disposition/alternatives/0/group/members/1/role").asText()).isEqualTo("lon");
    assertThat(first.at("/card/items/1/truncated").asBoolean()).isTrue();
    assertThat(first.at("/card/truncated").asBoolean()).isTrue();
    assertThat(first.at("/card/rowClass/recommendedRef").asText()).isEqualTo("urn:site");
    assertThat(first.at("/card/next/action").asText()).isEqualTo("WAIT_FOR_HUMAN");
    assertThat(first.path("card").path("nextCursor").asText()).isEqualTo(CURSOR);
    JsonNode second = read(mvc, CURSOR);
    assertThat(second.path("card").path("items").get(0).path("ordinal").asInt()).isEqualTo(8);
    assertThat(calls.get(1)).isEqualTo(new Call("GET", MCP,
        "limit=8&maxBytes=8192&cursor=" + CURSOR, "Bearer fixture-private-token", ""));
    assertThat(second.at("/card/next")).isEqualTo(first.at("/card/next"));

    String patch = """
        {"expectedRevision":3,"commandKey":"patch~1","changes":[{"ordinal":2,"action":"EXCLUDE","reason":"Provenienza"}]}""";
    JsonNode conflict = send(mvc, first, "/patch", patch, 409);
    assertThat(conflict.path("code").asText()).isEqualTo("ANALYSIS_REVISION_CONFLICT");
    String submit = """
        {"expectedRevision":4,"commandKey":"submit-1"}""";
    String confirm = """
        {"expectedRevision":5,"commandKey":"confirm-1","mappingHash":"sha256:example"}""";
    assertThat(send(mvc, first, "/submit", submit, 200).path("phase").asText()).isEqualTo("SUBMITTED");
    assertThat(send(mvc, first, "/confirm", confirm, 200).path("phase").asText()).isEqualTo("CONFIRMED");
    assertThat(posts()).containsExactly(
        new Call("POST", MCP + "/patch", null, "Bearer fixture-private-token", patch),
        new Call("POST", MCP + "/submit", null, "Bearer fixture-private-token", submit),
        new Call("POST", MCP + "/confirm", null, "Bearer fixture-private-token", confirm));
  }

  @Test void forwardsClassAndGroupChangesAndPreservesMcpPerColumnOutcomes() throws Exception {
    var mvc = mvc(8192);
    JsonNode first = card(mvc);
    String rowClass = """
        {"expectedRevision":4,"commandKey":"class-1","changes":[{"action":"SELECT_ROW_CLASS","classRef":"urn:site"}]}""";
    String group = """
        {"expectedRevision":5,"commandKey":"group-1","changes":[{"ordinal":0,"action":"SELECT_ALTERNATIVE","assessRef":"assess-1"}]}""";
    assertThat(send(mvc, first, "/patch", rowClass, 200).path("phase").asText()).isEqualTo("DISCOVERY");
    JsonNode outcome = send(mvc, first, "/patch", group, 200);
    assertThat(outcome.at("/outcomes/0/status").asText()).isEqualTo("REJECTED");
    assertThat(outcome.at("/outcomes/0/reasonCode").asText()).isEqualTo("TABLE_ASSESSMENT_REQUIRED");
    assertThat(posts()).containsExactly(
        new Call("POST", MCP + "/patch", null, "Bearer fixture-private-token", rowClass),
        new Call("POST", MCP + "/patch", null, "Bearer fixture-private-token", group));
  }

  @Test void rejectsInvalidCommandEnvelopeBeforeCallingMcp() throws Exception {
    var mvc = mvc(8192);
    JsonNode first = card(mvc);
    send(mvc, first, "/submit", """
        {"expectedRevision":0,"commandKey":"submit-1"}""", 400);
    send(mvc, first, "/patch", """
        {"expectedRevision":4,"commandKey":"patch-1","changes":[]}""", 400);
    send(mvc, first, "/patch", " ".repeat(8193), 413);
    send(mvc, first, "/semantic/decision", " ".repeat(61441), 413);
    send(mvc, first, "/confirm", """
        {"expectedRevision":4,"commandKey":"confirm-1"}""", 400);
    assertThat(posts()).isEmpty();
  }

  @Test void requiresVerifiedSessionAndCsrfBeforeReadingOrForwarding() throws Exception {
    var mvc = mvc(8192);
    mvc.perform(get(BROWSER)).andExpect(status().isForbidden());
    mvc.perform(post(BROWSER + "/submit").session(session).requestAttr("ouf.permissionThsSession", true)
        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":4,\"commandKey\":\"submit-1\"}"))
        .andExpect(status().isForbidden());
    assertThat(calls).isEmpty();
  }

  @Test void rejectsAnOversizeOwnerPageWithoutReturningAnyPartOfTheCard() throws Exception {
    var mvc = mvc(64);
    var response = mvc.perform(get(BROWSER).session(session).requestAttr("ouf.permissionThsSession", true))
        .andExpect(status().isBadGateway()).andReturn().getResponse();
    assertThat(response.getContentAsString()).contains("THS_TABLE_REVIEW_OWNER_RESPONSE_TOO_LARGE")
        .doesNotContain("fixture-private-token", "column_");
    assertThat(calls).hasSize(1);
  }

  @Test void forwardsOneOwnerBatchDecisionWithContentHashAndRetainsEachReceipt() throws Exception {
    var mvc = mvc(8192);
    JsonNode first = card(mvc);
    var response = mvc.perform(get(BROWSER + "/semantic").session(session).requestAttr("ouf.permissionThsSession", true))
        .andExpect(status().isOk()).andReturn().getResponse();
    assertThat(json.readTree(response.getContentAsByteArray()).at("/semantic/card"))
        .isEqualTo(vectors.get("card-OPEN-" + CHALLENGE).get("response"));
    var read = vectors.get("read-context");
    assertThat(calls.get(2)).isEqualTo(new Call(read.get("method").asText(), read.get("route").asText(), null,
        "Bearer fixture-private-token", read.get("body").toString()));
    var decision = vectors.get("decision-APPROVED");
    send(mvc, first, "/semantic/decision", vectors.get("stale-card").get("body").toString(), 412);
    assertThat(posts()).isEmpty();
    var receipt = send(mvc, first, "/semantic/decision", decision.get("body").toString(), 200);
    assertThat(receipt).isEqualTo(decision.get("response"));
    assertThat(posts()).hasSize(1);
    assertThat(json.readTree(posts().getFirst().body())).isEqualTo(decision.get("body"));
  }

  @Test void whenSemanticBatchIsDisabledNoDecisionOrPublicationIsForwarded() throws Exception {
    var mvc = mvc(8192);
    semanticDisabled = true;
    JsonNode first = card(mvc);
    String decision = json.writeValueAsString(Map.of("expectedContentHash", HASH, "items", List.of(
        Map.of("position", 1, "revisionId", REVISION, "decision", "APPROVED"))));
    JsonNode failure = send(mvc, first, "/semantic/decision", decision, 409);
    assertThat(failure.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_DISABLED");
    assertThat(posts()).isEmpty();
  }

  @Test void exposesMcpBatchDisabledOnReadAndStopsBeforeRequestingSemanticContext() throws Exception {
    var mvc = mvc(8192);
    mcpBatchDisabled = true;
    JsonNode first = card(mvc);
    assertThat(first.at("/card/code").asText()).isEqualTo("SEM_REVIEW_BATCH_DISABLED");
    assertThat(first.at("/card/next/actor").asText()).isEqualTo("OPERATOR");
    mvc.perform(get(BROWSER + "/semantic").session(session).requestAttr("ouf.permissionThsSession", true))
        .andExpect(status().isConflict());
    assertThat(calls).extracting(Call::path).containsExactly(MCP, MCP);
  }

  @Test void mappingWithOnlyPublishedTermsDoesNotDependOnSemanticBatchAvailability() throws Exception {
    var mvc = mvc(8192);
    semanticDisabled = true;
    semanticRequired = false;
    JsonNode first = card(mvc);
    var response = mvc.perform(get(BROWSER + "/semantic").session(session).requestAttr("ouf.permissionThsSession", true))
        .andExpect(status().isOk()).andReturn().getResponse();
    assertThat(json.readTree(response.getContentAsString()).at("/semantic/state").asText()).isEqualTo("NONE");
    send(mvc, first, "/confirm", "{\"expectedRevision\":4,\"commandKey\":\"confirm-1\",\"mappingHash\":\"sha256:example\"}", 200);
    assertThat(calls).extracting(Call::path).containsExactly(MCP, MCP, MCP + "/confirm");
  }

  @Test void gatewayOriginMustBeHttpsAndCannotCarryCredentialsOrQueryParameters() {
    for (String url : List.of("http://gateway.internal" + MCP_COLLECTION, "https://user@gateway.internal" + MCP_COLLECTION,
        "https://gateway.internal/wrong", "https://gateway.internal" + MCP_COLLECTION + "?x=y",
        "https://gateway.internal" + MCP_COLLECTION + "#fragment")) {
      org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
          new TableReviewOwner.Settings(URI.create(url), Duration.ofSeconds(2), Duration.ofSeconds(5),
              8, 8192, 8192, 8388608, 61440));
    }
  }

  @Test void forwardsMcpHttpDraftCommandsAndReceipts() throws Exception {
    // Go encoding/json from internal/analysis/table_draft.go (TableDraft, TableCommand, TableReceipt)
    // and kernel.projectTableClass. Synthetic sheet, identity and next.waitRef.
    try (var stream = getClass().getResourceAsStream("/review-batch/mcp-table.json")) {
      mcp = json.readTree(stream);
    }
    var mvc = mvc(8192);
    var first = card(mvc);
    assertThat(first.get("card")).isEqualTo(mcp.get("read"));
    for (String action : List.of("patch", "submit", "confirm")) {
      var vector = mcp.get(action);
      var result = send(mvc, first, "/" + action, vector.get("body").toString(), 200);
      assertThat(result).isEqualTo(vector.get("response"));
    }
    mvc.perform(get(BROWSER).param("cursor", "x+/=&").session(session).requestAttr("ouf.permissionThsSession", true))
        .andExpect(status().isBadRequest());
    assertThat(calls).hasSize(4);
  }

  private org.springframework.test.web.servlet.ResultActions semantic(MockMvc mvc) throws Exception {
    return mvc.perform(get(BROWSER + "/semantic").session(session).requestAttr("ouf.permissionThsSession", true));
  }

  @Test void pagesByBatchIdOnlyAndRejectsChangedOrIncompleteMembership() throws Exception {
    var mvc = mvc(8192);
    var card = (ObjectNode) vectors.get(cardName).get("response");
    var rows = observation.withArray("items");
    for (int i = 6; i < 12; i++) {
      String revision = java.util.UUID.randomUUID().toString();
      rows.add(((ObjectNode) rows.get(i - 6)).deepCopy().put("position", i + 1).put("revisionId", revision));
      card.withArray("items").add(((ObjectNode) card.withArray("items").get(i - 6)).deepCopy()
          .put("position", i + 1).put("revision_id", revision));
    }
    card.put("itemCount", 12);
    observation.put("itemCount", 12).withObject("/counts").put("underReview", 12);
    nextPage = observation.deepCopy().put("itemsOffset", 10);
    nextPage.putArray("items").add(rows.remove(10)).add(rows.remove(10));
    observation.put("nextItemsOffset", 10);
    var response = semantic(mvc).andExpect(status().isOk()).andReturn().getResponse();
    assertThat(json.readTree(response.getContentAsByteArray()).at("/semantic/card/items").size()).isEqualTo(12);
    assertThat(calls).extracting(Call::path).containsExactly(MCP, CONTEXT, CONTEXT, SEMANTIC + "/" + CHALLENGE);
    nextPage.put("version", "c".repeat(64));
    semantic(mvc).andExpect(status().isConflict());
    nextPage.set("version", observation.get("version"));
    nextPage.withArray("items").remove(1);
    semantic(mvc).andExpect(status().isBadGateway());
    observation.put("nextItemsOffset", 0);
    semantic(mvc).andExpect(status().isBadGateway());
    assertThat(posts()).isEmpty();
  }

  @Test void respectsTransientWaitAndStopsOnLostAuthorityOrInvalidChallenge() throws Exception {
    var mvc = mvc(8192);
    for (int status : List.of(429, 503)) {
      readStatus = status;
      var response = semantic(mvc).andExpect(status().isServiceUnavailable()).andReturn().getResponse();
      assertThat(response.getHeader("Retry-After")).isEqualTo("90");
      assertThat(response.getContentAsString()).contains("WAITING").doesNotContain("private");
    }
    readStatus = 401;
    semantic(mvc).andExpect(status().isUnauthorized());
    readStatus = 403;
    semantic(mvc).andExpect(status().isForbidden());
    readStatus = 200;
    observation.withObject("/currentChallenge").put("challengeId", TABLE);
    semantic(mvc).andExpect(status().isBadGateway());
    assertThat(calls).extracting(Call::path).containsOnly(MCP, CONTEXT);
  }

  @Test void emptyCollectingExpiredAndDecidedNeverForwardADecision() throws Exception {
    var mvc = mvc(8192);
    var csrf = card(mvc);
    String decision = vectors.get("decision-APPROVED").get("body").toString();
    var open = observation;
    for (String name : List.of("read-context", "read-collecting", "read-expired")) {
      observation = (ObjectNode) vectors.get(name).get("response");
      cardName = "card-EXPIRED-" + CHALLENGE;
      semantic(mvc).andExpect(status().isOk());
      send(mvc, csrf, "/semantic/decision", decision, 409);
    }
    observation = open.put("state", "DECIDED");
    observation.withObject("/currentChallenge").put("challengeStatus", "DECIDED");
    observation.putArray("allowedActions").add("NONE");
    cardName = "card-DECIDED-APPROVED";
    for (var item : observation.get("items")) {
      var receipt = vectors.get("decision-APPROVED").at("/response/items/" + (item.get("position").asInt() - 1));
      ((ObjectNode) item).put("itemState", "PUBLISHED").set("publication", receipt.get("publication"));
    }
    semantic(mvc).andExpect(status().isOk());
    send(mvc, csrf, "/semantic/decision", decision, 409);
    assertThat(posts()).isEmpty();
  }

  private MockMvc mvc(int pageBytes) throws Exception {
    vectors = SemanticVectorServer.vectors();
    observation = (ObjectNode) vectors.get("read-under-review").get("response");
    var http = mock(HttpClient.class);
    when(http.sendAsync(any(), any())).thenAnswer(invocation -> {
      var request = invocation.<HttpRequest>getArgument(0);
      var uri = request.uri();
      assertThat(uri.getHost()).isEqualTo("gateway.internal");
      var call = new Call(request.method(), uri.getPath(), uri.getRawQuery(),
          request.headers().firstValue("Authorization").orElseThrow(), request.bodyPublisher().isEmpty() ? "" :
              new String(SemanticVectorServer.body(request), StandardCharsets.UTF_8));
      assertThat(call.authorization()).isEqualTo("Bearer fixture-private-token");
      if (call.method().equals("POST")) {
        assertThat(call.query()).isNull();
        assertThat(request.headers().firstValue("Content-Type")).contains("application/json");
      }
      calls.add(call);
      int status = 200;
      Object result;
      if (mcp != null && call.path().startsWith(MCP + "/")) {
        var vector = mcp.required(call.path().substring(MCP.length() + 1));
        assertThat(call.body()).isEqualTo(vector.get("body").toString());
        result = vector.get("response");
      } else if (call.path().equals(MCP) && call.method().equals("GET")) {
        result = mcp != null ? mcp.get("read") : draft(call.query().contains("&cursor=") ? 8 : 0);
      } else if (call.path().equals(MCP + "/patch")) {
        var command = json.readTree(call.body());
        int revision = command.path("expectedRevision").asInt();
        if (revision == 3) {
          status = 409;
          result = Map.of("code", "ANALYSIS_REVISION_CONFLICT", "retryable", false);
        } else if (revision == 4) {
          result = receipt(5, "DISCOVERY");
        } else {
          var receipt = receipt(6, "DRAFT");
          receipt.putArray("outcomes").addObject().put("ordinal", 0).put("status", "REJECTED")
              .put("reasonCode", "TABLE_ASSESSMENT_REQUIRED");
          result = receipt;
        }
      } else if (call.path().equals(MCP + "/submit")) {
        result = receipt(5, "SUBMITTED");
      } else if (call.path().equals(MCP + "/confirm")) {
        result = receipt(json.readTree(call.body()).get("expectedRevision").asInt() + 1, "CONFIRMED");
      } else if (call.path().equals(CONTEXT) && call.method().equals("POST")) {
        if (semanticDisabled) {
          status = 409;
          result = Map.of("code", "SEM_REVIEW_BATCH_DISABLED");
        } else {
          assertThat(request.headers().firstValue("Idempotency-Key")).isPresent();
          var body = json.readTree(call.body());
          status = readStatus;
          if (status != 200) result = Map.of("detail", "private");
          else if (body.equals(vectors.get("read-context").get("body"))) result = observation;
          else {
            assertThat(body).isEqualTo(json.createObjectNode().put("reviewBatchId", CHALLENGE).put("itemsOffset", 10));
            result = nextPage;
          }
        }
      } else if (call.path().equals(SEMANTIC + "/" + CHALLENGE) && call.method().equals("GET")) {
        result = vectors.get(cardName).get("response");
      } else if (call.path().equals(SEMANTIC + "/" + CHALLENGE + "/decision")) {
        result = vectors.get("decision-APPROVED").get("response");
      } else {
        status = 404;
        result = Map.of("code", "UNKNOWN_ROUTE");
      }
      byte[] response = json.writeValueAsBytes(result);
      var subscriber = invocation.<HttpResponse.BodyHandler<Void>>getArgument(1).apply(mock(HttpResponse.ResponseInfo.class));
      subscriber.onSubscribe(mock(Flow.Subscription.class));
      try {
        subscriber.onNext(List.of(ByteBuffer.wrap(response)));
        subscriber.onComplete();
      } catch (RuntimeException error) { return CompletableFuture.failedFuture(error); }
      var reply = mock(HttpResponse.class);
      when(reply.statusCode()).thenReturn(status);
      when(reply.headers()).thenReturn(HttpHeaders.of(status == 200 ? Map.of() : Map.of("Retry-After", List.of("90")), (k,v) -> true));
      return CompletableFuture.completedFuture(reply);
    });
    String origin = "https://gateway.internal:9443";
    var settings = new TableReviewOwner.Settings(URI.create(origin + MCP_COLLECTION + "/"), Duration.ofSeconds(2), Duration.ofSeconds(5), 8, pageBytes,
        8192, 8 * 1024 * 1024, 60 * 1024);
    var clock = java.time.Clock.fixed(java.time.Instant.parse("2026-12-29T09:30:00Z"), java.time.ZoneOffset.UTC);
    var api = new TableReviewThsApi(login.session(), json, settings, new TableReviewOwner(settings, json, http), clock);
    return MockMvcBuilders.standaloneSetup(api)
        .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
        .addFilters(new CsrfFilter(new HttpSessionCsrfTokenRepository())).build();
  }

  private ObjectNode receipt(int revision, String phase) {
    return json.createObjectNode().put("tableReviewId", TABLE).put("analysisId", ANALYSIS)
        .put("revision", revision).put("phase", phase);
  }

  private JsonNode draft(int offset) {
    var draft = receipt(4, "SUBMITTED").put("semanticReviewRequired", semanticRequired).put("truncated", true);
    draft.putArray("allowedActions").add("confirm");
    draft.putObject("rowClass").put("status", "ABSTAIN").put("recommendedRef", "urn:site")
        .putArray("alternatives").addObject().put("classRef", "urn:site");
    var next = draft.putObject("next");
    if (mcpBatchDisabled) {
      draft.put("code", "SEM_REVIEW_BATCH_DISABLED").put("retryable", false);
      next.put("action", "BLOCKED").put("actor", "OPERATOR").put("reasonCode", "SEM_REVIEW_BATCH_DISABLED");
    } else {
      next.put("action", "WAIT_FOR_HUMAN").put("reasonCode", "TABLE_REVIEW_REQUIRED");
    }
    var items = draft.putArray("items");
    for (int ordinal = offset; ordinal < offset + 8; ordinal++) {
      var item = items.addObject().put("ordinal", ordinal).put("name", "column_" + ordinal)
          .put("dataType", "text").put("truncated", ordinal == 1);
      item.putArray("examples");
      var disposition = item.putObject("disposition").put("kind", ordinal == 0 ? "CANDIDATE" : "OPEN");
      if (ordinal == 0) {
        var group = disposition.putArray("alternatives").addObject().put("termRef", "urn:point")
            .put("assessRef", "assess-1").put("verdict", "FIT").putObject("group");
        group.put("groupRef", "urn:point").put("kind", "GEOMETRY");
        var members = group.putArray("members");
        members.addObject().put("ordinal", 0).put("role", "lat");
        members.addObject().put("ordinal", 1).put("role", "lon");
      }
    }
    if (filtered && offset == 0) items.removeAll();
    if (offset == 0) draft.put("nextCursor", CURSOR);
    return draft;
  }

  private JsonNode card(MockMvc mvc) throws Exception {
    return read(mvc, null);
  }

  private JsonNode read(MockMvc mvc, String cursor) throws Exception {
    var request = get(BROWSER).session(session).requestAttr("ouf.permissionThsSession", true);
    if (cursor != null) request.param("cursor", cursor);
    var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(response.getContentAsString()).doesNotContain("fixture-private-token");
    return json.readTree(response.getContentAsString());
  }

  private JsonNode send(MockMvc mvc, JsonNode csrf, String path, String body, int expectedStatus) throws Exception {
    var response = mvc.perform(post(BROWSER + path).session(session).requestAttr("ouf.permissionThsSession", true)
        .contentType(MediaType.APPLICATION_JSON).header(csrf.path("csrfHeader").asText(), csrf.path("csrfToken").asText())
        .content(body)).andExpect(status().is(expectedStatus)).andReturn().getResponse();
    return json.readTree(response.getContentAsString());
  }

  private List<Call> posts() {
    return calls.stream().filter(call -> call.method().equals("POST") && !call.path().equals(CONTEXT)).toList();
  }
}
