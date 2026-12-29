package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.http.*;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RowCsvRowsThsApiTest {
  private final ObjectMapper json=new ObjectMapper();
  private final ManagedOnboardingReviewService reviews=mock(ManagedOnboardingReviewService.class);
  private final PrincipalContext actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,"ouf-ths","acr","issuer","audience",Set.of());
  private final UUID id=UUID.randomUUID();
  private static CsvLimits limits(int rows) { return new CsvLimits(rows,10<<20,2_000_000); }
  private final String base="/trusted-human/onboarding/api/";
  // With the page of the card, whose generic actions share the same addresses.
  private final MockMvc mvc=MockMvcBuilders.standaloneSetup(new RowCsvRowsThsApi(reviews,json,limits(10_000)),new RowCsvValuesThsApi(reviews,json),
      new WorkflowThsApi(mock(OAuth2AuthorizedClientService.class),json,"https://gateway.invalid"))
      .setControllerAdvice(new ProblemHandler()).build();

  @BeforeEach void session() { SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class)); }
  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  private MockHttpServletResponse ask(MockHttpServletRequestBuilder request) throws Exception {
    return mvc.perform(request.requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor))
        .requestAttr("ouf.permissionThsSession",true)).andReturn().getResponse();
  }

  private MockHttpServletRequestBuilder choice(String body) {
    return post(base+id+"/rows").contentType(MediaType.APPLICATION_JSON).content(body);
  }
  private static final String BODY="{\"configurationHash\":\"sha256:"+"a".repeat(64)+"\",\"commandKey\":\"11111111-1111-4111-8111-111111111111\","
      +"\"expectedVersion\":4,\"notRecords\":[3],\"guaranteed\":[[\"codice\"]]}";

  @Test void theRowsOfACardAndOfAPracticeWithoutOne() throws Exception {
    when(reviews.humanRows(actor,id,null)).thenReturn(json.createObjectNode().put("rows",301));
    when(reviews.humanRows(actor,id,12)).thenReturn(json.createObjectNode().put("line",12));
    when(reviews.humanRefusedRows(actor,id,null)).thenReturn(json.createObjectNode().put("rows",2));
    for (var entry:Map.of("/rows","{\"rows\":301}","/rows?line=12","{\"line\":12}").entrySet()) {
      var reply=ask(get(base+id+entry.getKey()));
      assertThat(reply.getContentAsString()).isEqualTo(entry.getValue());
      assertThat(reply.getHeader("Cache-Control")).isEqualTo("no-store");
    }
    assertThat(ask(get(base+"practices/"+id+"/rows")).getContentAsString()).isEqualTo("{\"rows\":2}");
  }

  @Test void theListIsAFileThatTheBrowserNeverOpens() throws Exception {
    when(reviews.humanRowList(actor,id)).thenReturn("Riga;è".getBytes(StandardCharsets.UTF_8));
    when(reviews.humanRefusedRowList(actor,id)).thenReturn("Riga;è".getBytes(StandardCharsets.UTF_8));
    for (var path:List.of(id+"/rows/list","practices/"+id+"/rows/list")) {
      var reply=ask(get(base+path));
      assertThat(reply.getContentAsByteArray()).isEqualTo("Riga;è".getBytes(StandardCharsets.UTF_8));
      assertThat(reply.getHeader("Content-Disposition")).startsWith("attachment;");
      assertThat(reply.getHeader("Cache-Control")).isEqualTo("no-store");
    }
  }

  @Test void withoutTheSessionOfThePageThereIsNoAnswer() throws Exception {
    for (var request:List.of(get(base+id+"/rows"),get(base+id+"/rows/list"),get(base+"practices/"+id+"/rows"),
        get(base+"practices/"+id+"/rows/list"),choice(BODY)))
      assertThat(mvc.perform(request.requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor)))
          .andReturn().getResponse().getStatus()).isIn(403,404);
    verifyNoInteractions(reviews);
  }

  @Test void continuationIsForOneVisibleReceiptInTheHumanSession() throws Exception {
    var receipt=UUID.randomUUID();
    var body=json.writeValueAsString(Map.of("expectedVersion",5,"revision",1,"outcomeReceiptRef",receipt));
    var url=base+id+"/continue-visible";
    assertThat(mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(body))
        .andReturn().getResponse().getStatus()).isIn(403,404);
    assertThat(ask(post(url).contentType(MediaType.APPLICATION_JSON).content(body.replace("{","{\"value\":1,"))).getStatus()).isEqualTo(400);
    verifyNoInteractions(reviews);
    when(reviews.humanContinueVisible(actor,id,5,1,receipt)).thenReturn(Map.of("anomalyReviewPending",false))
        .thenThrow(new DomainFailure(HttpStatus.CONFLICT,"CSV_FILE_CHANGED","private"));
    var reply=ask(post(url).contentType(MediaType.APPLICATION_JSON).content(body));
    assertThat(reply.getStatus()).isEqualTo(200);
    assertThat(reply.getContentAsString()).contains("anomalyReviewPending");
    var changed=ask(post(url).contentType(MediaType.APPLICATION_JSON).content(body));
    assertThat(changed.getStatus()).isEqualTo(409);
    assertThat(changed.getContentAsString()).contains("CSV_FILE_CHANGED").doesNotContain("private");
  }

  @Test void aChoiceAnswersWithTheStateOfTheCheck() throws Exception {
    when(reviews.humanRowChoice(eq(actor),eq(id),any())).thenReturn(Map.of("state","VERIFYING"),Map.of("state","IN_REVIEW"));
    assertThat(ask(choice(BODY)).getStatus()).isEqualTo(202);
    assertThat(ask(choice(BODY)).getStatus()).isEqualTo(200);
    verify(reviews,times(2)).humanRowChoice(actor,id,RowCsvChoices.parseCommand(BODY.getBytes(StandardCharsets.UTF_8),limits(1)));
    assertThat(ask(choice("{}")).getStatus()).isEqualTo(422);
  }

  @Test void theAnswerWithoutACardHasItsOwnTokenAndStartsNothing() throws Exception {
    var token=new org.springframework.security.web.csrf.DefaultCsrfToken("X-CSRF-TOKEN","_csrf","fixture");
    when(reviews.humanRefusedRows(actor,id,null)).thenReturn(json.createObjectNode().put("answerable",true));
    var page=ask(get(base+"practices/"+id+"/rows").requestAttr(org.springframework.security.web.csrf.CsrfToken.class.getName(),token));
    assertThat(page.getContentAsString()).isEqualTo("{\"answerable\":true,\"csrfHeader\":\"X-CSRF-TOKEN\",\"csrfToken\":\"fixture\"}");
    var answer=BODY.replace("[3]","[],\"versions\":[{\"key\":[\"codice\"],\"version\":2}]");
    var send=post(base+"practices/"+id+"/rows").contentType(MediaType.APPLICATION_JSON).content(answer);
    when(reviews.humanRefusedRowAnswer(eq(actor),eq(id),any())).thenReturn(Map.of("state","ANSWERED"));
    assertThat(ask(send).getStatus()).isEqualTo(200);
    verify(reviews).humanRefusedRowAnswer(actor,id,RowCsvChoices.parseCommand(answer.getBytes(StandardCharsets.UTF_8),limits(1)));
    when(reviews.humanRefusedRowAnswer(eq(actor),eq(id),any())).thenThrow(
        new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","stale"));
    assertThat(ask(send).getStatus()).isEqualTo(412);
    verify(reviews,never()).humanRowChoice(any(),any(),any());
    assertThat(mvc.perform(send.requestAttr("ouf.permissionThsSession",false)).andReturn().getResponse().getStatus()).isIn(403,404);
  }

  /** The page may take away as many rows as this installation accepts, not as many as the usual one. */
  @Test void theSizeOfAChoiceFollowsTheConfiguredRows() throws Exception {
    var rows=java.util.stream.IntStream.range(0,30_000).mapToObj(String::valueOf).collect(java.util.stream.Collectors.joining(","));
    var many=BODY.replace("[3]","["+rows+"]");
    assertThat(ask(choice(many)).getStatus()).isEqualTo(413);
    verifyNoInteractions(reviews);
    when(reviews.humanRowChoice(eq(actor),eq(id),any())).thenReturn(Map.of("state","VERIFYING"));
    var larger=MockMvcBuilders.standaloneSetup(new RowCsvRowsThsApi(reviews,json,limits(30_000))).build();
    assertThat(larger.perform(choice(many).requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor))
        .requestAttr("ouf.permissionThsSession",true)).andReturn().getResponse().getStatus()).isEqualTo(202);
    verify(reviews).humanRowChoice(eq(actor),eq(id),argThat(command->command.choices().notRecords().size()==30_000));
  }

  @Test void malformedRequestsAreRefusedBeforeReading() throws Exception {
    for (var query:List.of("?line=","?line=0","?line=-1","?line=01","?line=x","?line=1&line=2","?from=1","?line=1&x=2"))
      assertThat(ask(get(base+id+"/rows"+query)).getStatus()).as(query).isEqualTo(400);
    assertThat(ask(get(base+id+"/rows/list?x=1")).getStatus()).isEqualTo(400);
    verifyNoInteractions(reviews);
  }

  @Test void everyFailureHasItsOwnOutcomeAndNoDetail() throws Exception {
    var next=UUID.randomUUID();
    var cases=new LinkedHashMap<RuntimeException,String>();
    cases.put(new SecurityException("segreto"),"404 CSV_ROWS_NOT_VISIBLE|403 CSV_ROWS_DENIED");
    cases.put(new DomainFailure(HttpStatus.FORBIDDEN,"X","segreto"),"404 CSV_ROWS_NOT_VISIBLE|403 CSV_ROWS_DENIED");
    cases.put(new DomainFailure(HttpStatus.GONE,"CSV_FILE_GONE","segreto"),"410 CSV_FILE_GONE|410 CSV_FILE_GONE");
    cases.put(new DomainFailure(HttpStatus.CONFLICT,"CSV_FILE_CHANGED","segreto"),"409 CSV_FILE_CHANGED|409 CSV_FILE_CHANGED");
    cases.put(new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","segreto",Map.of("replacementChallengeId",next)),
        "412 THS_REVIEW_STALE_CARD|412 THS_REVIEW_STALE_CARD");
    cases.put(new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_VALUES_WAIT","segreto",Map.of("retryable",true,"retryAfter",5)),
        "503 CSV_ROWS_WAIT|503 CSV_ROWS_WAIT");
    cases.put(new IllegalArgumentException("segreto"),"500 CSV_ROWS_FAILED|500 CSV_ROWS_FAILED");
    for (var entry:cases.entrySet()) {
      doThrow(entry.getKey()).when(reviews).humanRows(actor,id,null);
      doThrow(entry.getKey()).when(reviews).humanRowChoice(eq(actor),eq(id),any());
      var replies=List.of(ask(get(base+id+"/rows")),ask(choice(BODY)));
      var seen=new ArrayList<String>();
      for (var reply:replies) {
        assertThat(reply.getContentAsString()).doesNotContain("segreto");
        var body=json.readTree(reply.getContentAsString());
        seen.add(reply.getStatus()+" "+body.path("code").asText());
        if (reply.getStatus()==412) assertThat(body.path("replacementChallengeId").asText()).isEqualTo(next.toString());
        assertThat(reply.getHeader("Retry-After")).isEqualTo(reply.getStatus()==503?"5":null);
      }
      assertThat(String.join("|",seen)).isEqualTo(entry.getValue());
    }
    doThrow(new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"CSV_ALL_ROWS_QUARANTINED","segreto")).when(reviews).humanRowChoice(eq(actor),eq(id),any());
    var refused=ask(choice(BODY));
    assertThat(refused.getStatus()+refused.getContentAsString()).isEqualTo("422{\"code\":\"CSV_ALL_ROWS_QUARANTINED\"}");
  }
}
