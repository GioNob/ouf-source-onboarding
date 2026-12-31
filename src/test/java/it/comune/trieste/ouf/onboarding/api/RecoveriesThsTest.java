package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.web.csrf.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RecoveriesThsTest {
  private final ObjectMapper json = new ObjectMapper();
  private final RecoveryGateway gateway = mock(RecoveryGateway.class);
  private final RecoveriesThs api = new RecoveriesThs(json, gateway, Optional.empty());
  private final UUID id = UUID.randomUUID();
  private final String hash = "sha256:" + "a".repeat(64);

  private MockHttpServletRequest session(String... scopes) {
    var r = new MockHttpServletRequest();
    SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
    r.setAttribute("ouf.permissionThsSession", true);
    r.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL, new TrustedPrincipal(new PrincipalContext(
        "one", "tenant", PrincipalContext.ActorType.HUMAN, null, "login", "issuer", "audience", Set.of(scopes))));
    r.setAttribute(PermissionThsSecurity.RECOVERY_TOKEN, new OAuth2AccessToken(
        OAuth2AccessToken.TokenType.BEARER, "fixture", null, null));
    r.setAttribute(CsrfToken.class.getName(), new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "test"));
    return r;
  }

  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  @Test void catalogPauseMatchesTheResponseUsedByTheRecoveryPage() throws Exception {
    var expected=json.readTree(getClass().getResourceAsStream("/ths-responses.json")).required("catalogUnavailable");
    var transport=mock(java.net.http.HttpClient.class);
    var response=mock(java.net.http.HttpResponse.class);
    when(response.statusCode()).thenReturn(503);
    when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of("Retry-After",List.of("3600")),(k,v)->true));
    when(response.body()).thenReturn(json.writeValueAsBytes(Map.of("code","UDP_MATERIALIZATION_CATALOG_UNAVAILABLE","detail","private")));
    doReturn(java.util.concurrent.CompletableFuture.completedFuture(response)).when(transport).sendAsync(any(),any());
    var controller=new RecoveriesThs(json,new RecoveryGateway(json,"https://gateway.invalid",transport),Optional.empty());
    var request=session("udp.materialization.retry");
    var failure=catchThrowableOfType(()->controller.list("materialization",request),RecoveryGateway.Failure.class);
    var result=controller.failure(failure);
    assertThat(result.getStatusCode().value()).isEqualTo(expected.get("status").intValue());
    assertThat(result.getHeaders().getFirst("Retry-After")).isEqualTo(expected.at("/headers/Retry-After").asText());
    assertThat(json.readTree(json.writeValueAsBytes(result.getBody()))).isEqualTo(expected.get("body"));
    verify(transport).sendAsync(any(),any());
  }

  @Test void noSessionOrWrongPermissionsOrMissingCsrf() throws Exception {
    assertThatThrownBy(() -> api.list("discovery", new MockHttpServletRequest())).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.list("quarantine", session())).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.decide("quarantine", id, "{\"expectedVersion\":1}".getBytes(),
        session("ingestion.quarantine.read"))).isInstanceOf(SecurityException.class);
    MockMvcBuilders.standaloneSetup(api).addFilters(new CsrfFilter(new HttpSessionCsrfTokenRepository())).build()
        .perform(post(RecoveriesThs.PATH + "/api/quarantine/" + id).contentType("application/json")
            .content("{\"expectedVersion\":1}")).andExpect(status().isForbidden());
    verifyNoInteractions(gateway);
  }

  @Test void quarantineOnlyProjectsOpenItemsAndForwardsTheExactVersion() throws Exception {
    var r = session("ingestion.quarantine.read", "ouf.ingestion.quarantine.retry");
    var path = "/api/trusted-human/v1/ingestion/quarantine";
    when(gateway.get("fixture", path)).thenReturn(json.readTree("""
        {"items":[{"quarantine_id":"%s","lifecycle_version":8,"lifecycle_state":"OPEN",
        "reason_code":"ING_OBSERVED_AT_INVALID","evidence_ref":"private"},{"lifecycle_state":"RETRY_READY"}]}
        """.formatted(id)));
    String view = json.writeValueAsString(api.list("quarantine", r).getBody());
    assertThat(view).contains(id.toString(), "csrfHeader", "\"version\":8", "data di osservazione")
        .doesNotContain("private", "fixture", "RETRY_READY");
    api.decide("quarantine",id,"{\"expectedVersion\":8}".getBytes(),r);
    verify(gateway).post("fixture",path+"/"+id+"/retry",Map.of("expectedVersion",8L));
  }

  @Test void discoveryExcludesAutomaticAndHeldWorkAndKeepsTruncation() throws Exception {
    var r = session("ouf.semantic.discovery.operations.read","ouf.semantic.discovery.operations.resume");
    var path = "/api/semantic/v1/operations/discovery";
    when(gateway.get("fixture",path)).thenReturn(json.readTree("""
        {"dependencies":[{"state":"RETRY_WAIT","openIncident":{"operatorRecoveryAllowed":false}},
         {"state":"BLOCKED","retryHoldIndefinite":true,"openIncident":{"operatorRecoveryAllowed":true}},
         {"state":"PAUSED_EXHAUSTED","generation":9,"retryHoldIndefinite":false,
          "openIncident":{"incidentId":"%s","operatorRecoveryAllowed":true,"code":"PROVIDER_TIMEOUT"}}],"truncated":true}
        """.formatted(id)));
    var page = json.valueToTree(api.list("discovery", r).getBody());
    assertThat(page.path("items").size()).isOne();
    assertThat(page.at("/items/0/id").asText()).isEqualTo(id.toString());
    assertThat(page.path("truncated").asBoolean()).isTrue();
    when(gateway.post(anyString(),anyString(),anyMap())).thenReturn(json.createObjectNode()
        .put("incidentId",id.toString()).put("expectedGeneration",9).put("sessionId",UUID.randomUUID().toString()));
    api.decide("discovery", id, "{\"expectedGeneration\":9,\"reason\":\"verificato\"}".getBytes(), r);
    verify(gateway).post("fixture",path+"/incidents/"+id+":resume",Map.of("expectedGeneration",9L,"reason","verificato"));
  }

  @Test void udpRequiresBothChecksAndExactSnapshot() throws Exception {
    var r = session("udp.materialization.retry");
    var path = "/api/udp/v1/governance/materialization/jobs/" + id;
    var review = json.createObjectNode().put("jobId",id.toString()).put("state","QUARANTINED")
        .put("retryEligible",true).put("contractReady",false).put("stateVersion",4).put("snapshotHash",hash);
    when(gateway.get("fixture",path)).thenReturn(review);
    assertThat(json.valueToTree(api.job(id,r).getBody()).path("items").size()).isZero();
    review.put("contractReady",true);
    assertThat(json.valueToTree(api.job(id,r).getBody()).at("/items/0/snapshotHash").asText()).isEqualTo(hash);
    var collection="/api/udp/v1/governance/materialization/jobs?limit=20";
    var result=json.createObjectNode().put("nextCursor","a+b/=");
    result.putArray("items");
    when(gateway.get("fixture",collection)).thenReturn(result);
    assertThat(json.valueToTree(api.list("materialization",r).getBody()).path("nextCursor").asText()).isEqualTo("a+b/=");
    assertThat(json.valueToTree(api.list("materialization",r).getBody()).path("canWrite").asBoolean()).isFalse();
    r.setParameter("cursor","a+b/=");
    result.put("partial",true).putNull("nextCursor").withArray("items").add(review.put("sourceId","roads"));
    when(gateway.get("fixture",collection+"&cursor=a%2Bb%2F%3D")).thenReturn(result);
    assertThat(json.valueToTree(api.list("materialization",r).getBody()).at("/items/0/sourceId").asText()).isEqualTo("roads");
    assertThat(json.valueToTree(api.list("materialization",r).getBody()).path("truncated").asBoolean()).isTrue();
    assertThat(json.valueToTree(api.list("materialization",r).getBody()).path("canWrite").asBoolean()).isTrue();
    var command = Map.of("operationId",UUID.randomUUID().toString(),"expectedSnapshotHash",hash,
        "expectedVersion",4L,"reason","verificato");
    var receipt=json.createObjectNode().put("jobId",id.toString()).put("acceptedVersion",5)
        .put("operationId",command.get("operationId").toString());
    when(gateway.post(anyString(),anyString(),anyMap())).thenReturn(receipt);
    api.decide("materialization", id, json.writeValueAsBytes(command),r);
    verify(gateway).post("fixture",path+"/retry",command);
    receipt.put("jobId",UUID.randomUUID().toString());
    assertThatThrownBy(()->api.decide("materialization",id,json.writeValueAsBytes(command),r))
        .isInstanceOf(RecoveryGateway.Failure.class);
  }

  @Test void noCoercionOrImplicitReasonOrIdentityOverrides() {
    var r = session("ouf.semantic.discovery.operations.read","ouf.semantic.discovery.operations.resume");
    for (String invalid : List.of("{\"expectedGeneration\":1,\"reason\":\" \"}",
        "{\"expectedGeneration\":\"2\",\"reason\":\"ok\"}",
        "{\"expectedGeneration\":3,\"reason\":\"ok\",\"tenant\":\"other\"}",
        "{\"expectedGeneration\":2,\"expectedGeneration\":3,\"reason\":\"ok\"}")) {
      assertThatThrownBy(() -> api.decide("discovery", id, invalid.getBytes(), r))
          .isInstanceOf(IllegalArgumentException.class);
    }
    verifyNoInteractions(gateway);
  }
}
