package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpServer;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.*;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.web.csrf.*;
import org.springframework.web.server.ResponseStatusException;

class CodelistDoubtsThsApiTest {
  private static final String LIST="00000000-0000-4000-8000-000000000001",KEY="00000000-0000-4000-8000-000000000002";
  private static final Path CONTRACT=Path.of("contracts/ouf.codelist-doubts.v1");
  private static final TrustedPrincipal PERSON=TestAuthorization.principal("persona","HUMAN",Set.of());
  private static final String COMMAND="""
      {"contract":"ouf.codelist-doubts.v1","listId":"%s","page":1,"commandKey":"%s","choices":[
       {"doubtId":"00000000-0000-4000-8000-000000000011","iri":"https://example.invalid/voce/2"},
       {"doubtId":"00000000-0000-4000-8000-000000000012","iri":null}]}
      """.formatted(LIST,KEY);
  private static final String SAVED="""
      {"contract":"ouf.codelist-doubts.v1","listId":"%s","page":1,"saved":1,"closedBefore":1}
      """.formatted(LIST);
  private final ObjectMapper json=new ObjectMapper();
  private final AtomicReference<String> reply=new AtomicReference<>(),sent=new AtomicReference<>(),auth=new AtomicReference<>();
  private final AtomicInteger status=new AtomicInteger(200);
  private final ManagedFileService files=mock(ManagedFileService.class);
  private HttpServer gateway;
  private CodelistDoubtsThsApi api;
  private ObjectNode sample;

  @BeforeEach void start() throws Exception {
    sample=(ObjectNode)json.readTree(Files.readAllBytes(CONTRACT.resolve("page.json")));
    reply.set(sample.toString());
    gateway=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    gateway.createContext("/api/udp/v1/governance/codelist/doubts/",exchange->{
      sent.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
      auth.set(exchange.getRequestMethod()+" "+exchange.getRequestURI().getPath().replaceAll(".*/","")
          +" "+exchange.getRequestHeaders().getFirst("Authorization"));
      var bytes=reply.get().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Retry-After","81");
      exchange.sendResponseHeaders(status.get(),bytes.length==0?-1:bytes.length);
      try (var out=exchange.getResponseBody()) { out.write(bytes); }
    });
    gateway.start();
    var login=mock(OAuth2AuthenticationToken.class);
    when(login.getAuthorizedClientRegistrationId()).thenReturn("ouf-ths");
    when(login.getName()).thenReturn("persona");
    SecurityContextHolder.getContext().setAuthentication(login);
    var registration=ClientRegistration.withRegistrationId("ouf-ths").clientId("c")
        .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS).tokenUri("https://example.invalid/token").build();
    var clients=mock(OAuth2AuthorizedClientService.class);
    when(clients.loadAuthorizedClient("ouf-ths","persona")).thenReturn(new OAuth2AuthorizedClient(registration,"persona",
        new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,"human",Instant.now(),Instant.now().plusSeconds(60))));
    api=new CodelistDoubtsThsApi(clients,json,files,"http://127.0.0.1:"+gateway.getAddress().getPort());
  }
  @AfterEach void stop() {
    gateway.stop(0);
    SecurityContextHolder.clearContext();
  }

  private MockHttpServletRequest request(String... parameters) {
    var request=new MockHttpServletRequest("GET","/trusted-human/codelist-doubts/api/page");
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,PERSON);
    request.setAttribute(CsrfToken.class.getName(),new DefaultCsrfToken("X-CSRF-TOKEN","_csrf","csrf"));
    for (int i=0;i<parameters.length;i+=2) request.addParameter(parameters[i],parameters[i+1]);
    return request;
  }
  private ResponseEntity<?> approve(String body) throws Exception {
    var request=request();
    request.setMethod("POST");
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    return api.approve(request);
  }
  private JsonNode body(ResponseEntity<?> response) throws Exception {
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    return json.valueToTree(response.getBody());
  }

  @Test void absentUnlessEnabledWithThs() {
    var runner=new ApplicationContextRunner().withUserConfiguration(CodelistDoubtsThsApi.class);
    runner.withPropertyValues("ouf.authorization.ths.enabled=true")
        .run(c->assertThat(c).doesNotHaveBean(CodelistDoubtsThsApi.class));
    runner.withPropertyValues("ouf.authorization.ths.enabled=true","ouf.onboarding.codelist-doubts.enabled=false")
        .run(c->assertThat(c).doesNotHaveBean(CodelistDoubtsThsApi.class));
    runner.withPropertyValues("ouf.onboarding.codelist-doubts.enabled=true")
        .run(c->assertThat(c).doesNotHaveBean(CodelistDoubtsThsApi.class));
  }

  @Test void firstReadResumesTheList() throws Exception {
    var out=body(api.page(request()));
    assertThat(auth.get()).isEqualTo("POST read Bearer human");
    assertThat(json.readTree(sent.get())).isEqualTo(json.readTree("{\"contract\":\"ouf.codelist-doubts.v1\"}"));
    assertThat(out.path("page")).isEqualTo(sample);
    assertThat(out.path("csrfHeader").asText()+out.path("csrfToken").asText()).isEqualTo("X-CSRF-TOKENcsrf");
  }

  // Only the sources UDP has just shown to this person, in the person's own tenant.
  @Test void theFileNameAccompaniesTheSourcesAlreadyVisible() throws Exception {
    when(files.fileNames("tenant-a",Set.of("Fonte di esempio"))).thenReturn(Map.of("Fonte di esempio","Mercati 2026.csv"));
    var out=body(api.page(request()));
    assertThat(out.path("page")).isEqualTo(sample);
    assertThat(out.path("files")).isEqualTo(json.createObjectNode().put("Fonte di esempio","Mercati 2026.csv"));
    status.set(403);
    clearInvocations(files);
    api.page(request());
    verifyNoInteractions(files);
  }

  @Test void pagesAreExactSlicesOfTheFrozenList() throws Exception {
    var row=(ObjectNode)sample.at("/items/0");
    sample.put("page",3).put("values",120);
    var items=sample.putArray("items");
    for (int i=0;i<20;i++) items.add(row.deepCopy().put("doubtId","00000000-0000-4000-8000-0000000001"+(10+i)));
    reply.set(sample.toString());
    body(api.page(request("list",LIST,"page","3")));
    assertThat(json.readTree(sent.get())).isEqualTo(json.createObjectNode()
        .put("contract","ouf.codelist-doubts.v1").put("listId",LIST).put("page",3));
    assertThat(api.page(request("list",LIST,"page","2")).getStatusCode().value()).isEqualTo(503);
    assertThat(api.page(request("list",KEY,"page","3")).getStatusCode().value()).isEqualTo(503);
    var last=items.remove(19);
    reply.set(sample.toString());
    assertThat(api.page(request("list",LIST,"page","3")).getStatusCode().value()).isEqualTo(503);
    items.add(items.get(0));
    reply.set(sample.toString());
    assertThat(api.page(request("list",LIST,"page","3")).getStatusCode().value()).as("repeated doubt").isEqualTo(503);
    assertThat(last).isNotNull();
  }

  @Test void emptyListIsAnAnswer() throws Exception {
    sample.put("values",0).putArray("items");
    reply.set(sample.toString());
    assertThat(body(api.page(request())).at("/page/items")).isEmpty();
  }

  @Test void approvalForwardsExactlyTheVisibleChoices() throws Exception {
    reply.set(SAVED);
    var out=body(approve(COMMAND));
    assertThat(auth.get()).isEqualTo("POST approve Bearer human");
    assertThat(json.readTree(sent.get())).isEqualTo(json.readTree(COMMAND));
    assertThat(out).isEqualTo(json.readTree("{\"saved\":1,\"closedBefore\":1}"));
    // A receipt that does not account for every choice is not a confirmation.
    for (String wrong:new String[]{SAVED.replace("\"saved\":1","\"saved\":2"),SAVED.replace("\"page\":1","\"page\":2"),
        SAVED.replace(LIST,KEY),"{}",""}) {
      reply.set(wrong);
      assertThat(approve(COMMAND).getStatusCode().value()).as(wrong).isEqualTo(503);
    }
    reply.set(SAVED.replace(":1,\"closedBefore\":1",":0,\"closedBefore\":0"));
    body(approve(COMMAND.replaceAll("(?s)\\[.*]","[]")));
  }

  @Test void invalidRequestsNeverReachTheOwner() throws Exception {
    for (var bad:new String[][]{{"list",LIST},{"page","1"},{"list","x","page","1"},{"list",LIST,"page","0"},
        {"list",LIST,"page","1000001"},{"list",LIST,"page","1","value","x"},{"list",LIST,"page","1","page","2"}})
      assertThat(api.page(request(bad)).getStatusCode().value()).as(String.join(" ",bad)).isEqualTo(400);
    for (String bad:new String[]{"","[]",COMMAND+"{}",COMMAND.replace("\"page\":1","\"page\":0"),
        COMMAND.replace("\"page\":1","\"page\":1,\"all\":true"),COMMAND.replace("0012","0011"),
        COMMAND.replace("null","\"\""),COMMAND.replace("null","7"),COMMAND.replace(",\"iri\":null",""),
        COMMAND.replace(KEY,"x"),COMMAND.replace("doubts.v1","doubts.v2"),COMMAND+" ".repeat(128*1024)})
      assertThat(approve(bad).getStatusCode().value()).as(bad.strip()).isEqualTo(400);
    assertThatThrownBy(()->api.page(new MockHttpServletRequest())).isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(()->api.approve(new MockHttpServletRequest())).isInstanceOf(ResponseStatusException.class);
    assertThat(sent.get()).isNull();
  }

  @Test void onlyDefinitiveAnswersStopTheRetry() throws Exception {
    for (int code:new int[]{302,400,401,403,404,408,409,422,425,429,500,503,507}) {
      status.set(code);
      boolean denied=code==403 || code==404;
      var read=api.page(request());
      assertThat(read.getStatusCode().value()).as("read %d",code).isEqualTo(denied?code:503);
      assertThat(read.getHeaders().getFirst("Retry-After")).isEqualTo(denied?null:"81");
      assertThat(read.getBody().toString()).doesNotContain("voce");
      assertThat(approve(COMMAND).getStatusCode().value()).as("approve %d",code)
          .isEqualTo(denied || code==409 || code==422?code:503);
    }
    status.set(200);
    for (String broken:new String[]{"","{",sample+"{}",sample.toString().replace("doubts.v1","doubts.v2"),
        sample.toString().replace("1240","-1"),sample.toString().replace("\"OPEN\"","\"ALTRO\""),
        " ".repeat(4*1024*1024+1)}) {
      reply.set(broken);
      assertThat(api.page(request()).getStatusCode().value()).isEqualTo(503);
    }
    gateway.stop(0);
    assertThat(api.page(request()).getHeaders().getFirst("Retry-After")).isEqualTo("5");
  }

  @Test void theBrowserRoundTripNeedsTheCsrfToken() throws Exception {
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api)
        .setMessageConverters(new org.springframework.http.converter.ByteArrayHttpMessageConverter(),
            new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json))
        .addFilters(new CsrfFilter(new HttpSessionCsrfTokenRepository())).build();
    var session=new org.springframework.mock.web.MockHttpSession();
    String path="/trusted-human/codelist-doubts/api/";
    var read=json.readTree(mvc.perform(get(path+"page").session(session).requestAttr("ouf.permissionThsSession",true)
        .requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,PERSON))
        .andReturn().getResponse().getContentAsByteArray());
    assertThat(read.path("page")).isEqualTo(sample);
    reply.set(SAVED);
    sent.set(null);
    var approve=post(path+"approve").session(session).requestAttr("ouf.permissionThsSession",true)
        .contentType("application/json").content(COMMAND);
    assertThat(mvc.perform(approve).andReturn().getResponse().getStatus()).isEqualTo(403);
    assertThat(sent.get()).isNull();
    var response=mvc.perform(approve.header(read.path("csrfHeader").asText(),read.path("csrfToken").asText())).andReturn().getResponse();
    assertThat(json.readTree(response.getContentAsByteArray())).isEqualTo(json.readTree("{\"saved\":1,\"closedBefore\":1}"));
  }

  @Test void pageCarriesTheSharedSessionCode() throws Exception {
    assertThat(api.html(request()).getHeaders().getFirst("Content-Security-Policy")).contains("frame-ancestors 'none'");
    assertThat(new String(api.script(request()).getBody(),StandardCharsets.UTF_8)).contains("const ThsSession");
    assertThat(api.css(request()).getBody()).isNotEmpty();
  }
}
