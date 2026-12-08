package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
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
  private static final String BROWSER = "/trusted-human/table-review/api/table-1";
  private static final String MCP = "/fixture/tables/table-1";
  private static final String CONTEXT = "/fixture/semantic/by-context";
  private static final String SEMANTIC = "/fixture/semantic/challenges";
  private static final String CHALLENGE = "68654b67-8374-41a1-8c82-afb7d5e0dc20";
  private static final String REVISION = "ab143c39-857f-46a9-9b9e-38a3e28b035a";
  private static final String HASH = "a".repeat(64);
  private static final String CURSOR = "A+/=?&è";
  private final ManagedProfileRecoveryThsTest login = new ManagedProfileRecoveryThsTest();
  private final ObjectMapper json = new ObjectMapper();
  private final MockHttpSession session = new MockHttpSession();
  private final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
  private final AtomicBoolean semanticDisabled = new AtomicBoolean();
  private final AtomicBoolean semanticRequired = new AtomicBoolean(true);
  private HttpServer server;

  private record Call(String method, String path, String query, String authorization, String body) {}

  @AfterEach void cleanup() {
    login.clear();
    if (server != null) server.stop(0);
  }

  @Test void readsEachCursorAndForwardsCommandsWithTheirExactRevisionAndKey() throws Exception {
    var mvc = mvc(8192);
    JsonNode first = card(mvc);
    assertThat(first.path("card").path("items").size()).isEqualTo(8);
    assertThat(first.path("card").path("nextCursor").asText()).isEqualTo(CURSOR);
    JsonNode second = read(mvc, CURSOR);
    assertThat(second.path("card").path("items").get(0).path("ordinal").asInt()).isEqualTo(8);
    assertThat(calls.get(1).query()).isEqualTo("limit=8&maxBytes=8192&cursor=A%2B%2F%3D%3F%26%C3%A8");

    String patch = """
        {"expectedRevision":3,"commandKey":"patch-1","changes":[{"ordinal":2,"action":"EXCLUDE","reason":"Provenienza"}]}""";
    JsonNode conflict = send(mvc, first, "/patch", patch, 409);
    assertThat(conflict.path("code").asText()).isEqualTo("TABLE_REVIEW_REVISION_CONFLICT");
    String submit = """
        {"expectedRevision":4,"commandKey":"submit-1"}""";
    String confirm = """
        {"expectedRevision":5,"commandKey":"confirm-1","mappingHash":"sha256:example"}""";
    send(mvc, first, "/submit", submit, 200);
    send(mvc, first, "/confirm", confirm, 200);
    assertThat(posts()).containsExactly(
        new Call("POST", MCP + "/patch", null, "Bearer fixture-private-token", patch),
        new Call("POST", MCP + "/submit", null, "Bearer fixture-private-token", submit),
        new Call("POST", MCP + "/confirm", null, "Bearer fixture-private-token", confirm));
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
    var context = mvc.perform(get(BROWSER + "/semantic").session(session).requestAttr("ouf.permissionThsSession", true))
        .andExpect(status().isOk()).andReturn().getResponse();
    assertThat(json.readTree(context.getContentAsString()).at("/semantic/card/challenge_id").asText()).isEqualTo(CHALLENGE);
    assertThat(calls.getLast().query()).isEqualTo("reviewContextRef=analysis%3A1");
    String decision = json.writeValueAsString(Map.of("expectedContentHash", HASH, "items", List.of(
        Map.of("position", 1, "revisionId", REVISION, "decision", "CHANGES_REQUESTED", "comment", "Specifica il dominio"))));
    send(mvc, first, "/semantic/decision", decision.replace(HASH, "b".repeat(64)), 412);
    assertThat(posts()).isEmpty();
    JsonNode receipt = send(mvc, first, "/semantic/decision", decision, 200);
    assertThat(receipt.at("/items/0/revisionId").asText()).isEqualTo(REVISION);
    assertThat(posts()).containsExactly(
        new Call("POST", SEMANTIC + "/" + CHALLENGE + "/decision", null, "Bearer fixture-private-token", decision));
  }

  @Test void whenSemanticBatchIsDisabledNoDecisionOrPublicationIsForwarded() throws Exception {
    var mvc = mvc(8192);
    semanticDisabled.set(true);
    JsonNode first = card(mvc);
    String decision = json.writeValueAsString(Map.of("expectedContentHash", HASH, "items", List.of(
        Map.of("position", 1, "revisionId", REVISION, "decision", "APPROVED"))));
    JsonNode failure = send(mvc, first, "/semantic/decision", decision, 409);
    assertThat(failure.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_DISABLED");
    assertThat(posts()).isEmpty();
  }

  @Test void mappingWithOnlyPublishedTermsDoesNotDependOnSemanticBatchAvailability() throws Exception {
    var mvc = mvc(8192);
    semanticDisabled.set(true);
    semanticRequired.set(false);
    JsonNode first = card(mvc);
    var response = mvc.perform(get(BROWSER + "/semantic").session(session).requestAttr("ouf.permissionThsSession", true))
        .andExpect(status().isOk()).andReturn().getResponse();
    assertThat(json.readTree(response.getContentAsString()).at("/semantic/status").asText()).isEqualTo("EMPTY");
    send(mvc, first, "/confirm", "{\"expectedRevision\":4,\"commandKey\":\"confirm-1\",\"mappingHash\":\"sha256:example\"}", 200);
    assertThat(calls).extracting(Call::path).containsExactly(MCP, MCP, MCP + "/confirm");
  }

  private MockMvc mvc(int pageBytes) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        var call = new Call(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
            exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders().getFirst("Authorization"),
            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        calls.add(call);
        int status = 200;
        Object result;
        if (call.path().equals(MCP) && call.method().equals("GET")) {
          result = draft(call.query().contains("&cursor=") ? 8 : 0);
        } else if (call.path().equals(MCP + "/patch")) {
          status = 409;
          result = Map.of("code", "TABLE_REVIEW_REVISION_CONFLICT");
        } else if (call.path().equals(MCP + "/submit") || call.path().equals(MCP + "/confirm")) {
          result = Map.of("revision", 6);
        } else if (call.path().equals(CONTEXT)) {
          if (semanticDisabled.get()) {
            status = 409;
            result = Map.of("code", "SEM_REVIEW_BATCH_DISABLED");
          } else {
            result = Map.of("reviewContextRef", "analysis:1", "allowedActions", List.of("DECIDE"), "card",
                Map.of("kind", "REVIEW_BATCH", "challenge_id", CHALLENGE, "status", "OPEN", "target_content_hash", HASH,
                    "itemCount", 1, "items", List.of(Map.of("position", 1, "revision_id", REVISION))));
          }
        } else if (call.path().equals(SEMANTIC + "/" + CHALLENGE + "/decision")) {
          result = Map.of("items", List.of(Map.of("position", 1, "revisionId", REVISION, "decision", "CHANGES_REQUESTED")));
        } else {
          status = 404;
          result = Map.of("code", "UNKNOWN_ROUTE");
        }
        byte[] response = json.writeValueAsBytes(result);
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
      }
    });
    server.start();
    String origin = "http://127.0.0.1:" + server.getAddress().getPort();
    var settings = new TableReviewOwner.Settings(URI.create(origin + "/fixture/tables"), URI.create(origin + CONTEXT),
        URI.create(origin + SEMANTIC), Duration.ofSeconds(2), Duration.ofSeconds(5), 8, pageBytes,
        8192, 8 * 1024 * 1024, 60 * 1024);
    return MockMvcBuilders.standaloneSetup(new TableReviewThsApi(login.session(), json, settings))
        .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
        .addFilters(new CsrfFilter(new HttpSessionCsrfTokenRepository())).build();
  }

  private JsonNode draft(int offset) {
    var draft = json.createObjectNode().put("tableReviewId", "table-1").put("analysisId", "analysis:1")
        .put("revision", 4).put("phase", "SUBMITTED").put("semanticReviewRequired", semanticRequired.get());
    draft.putArray("allowedActions").add("confirm");
    var items = draft.putArray("items");
    for (int ordinal = offset; ordinal < offset + 8; ordinal++)
      items.addObject().put("ordinal", ordinal).put("name", "column_" + ordinal)
          .putObject("disposition").put("kind", "OPEN");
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
    return calls.stream().filter(call -> call.method().equals("POST")).toList();
  }
}
