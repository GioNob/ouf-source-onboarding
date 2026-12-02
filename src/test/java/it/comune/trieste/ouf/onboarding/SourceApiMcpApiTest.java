package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.api.PermissionDelegationVerifier;
import it.comune.trieste.ouf.onboarding.api.SourceApiMcpApi;
import it.comune.trieste.ouf.onboarding.application.SourceApiService;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Receipt, capability and closed arguments of the three owner routes, before any service call. */
class SourceApiMcpApiTest {
  static final String BASE = "/api/internal/v1/onboarding/source-api/";
  final PermissionDelegationVerifier receipts = mock(PermissionDelegationVerifier.class);
  final SourceApiService service = mock(SourceApiService.class);
  final it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry policy =
      mock(it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry.class, RETURNS_DEEP_STUBS);
  @org.junit.jupiter.api.BeforeEach void allow() {
    when(policy.authorizeActive(any(),any(),anyString(),anyString(),any()).allowed()).thenReturn(true);
  }
  final it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService reviews = mock(it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.class);
  final SourceApiMcpApi api = new SourceApiMcpApi(receipts, service, new ObjectMapper(), policy,reviews);

  static PermissionDelegationVerifier.Delegated delegated(String capability) {
    var principal = new PrincipalContext("human:alice", "tenant-a", PrincipalContext.ActorType.HUMAN, "ouf-mcp-server", "1",
        "https://iam.example", "gateway", Set.of(capability), new PrincipalContext.IdentityClaims(Set.of(), "1", Set.of(), null));
    return new PermissionDelegationVerifier.Delegated(principal, "idem");
  }

  MockHttpServletRequest request(String route, String capability, byte[] raw) {
    var request = new MockHttpServletRequest("POST", BASE + route);
    request.addHeader("X-OUF-Source-Api-Receipt", "receipt");
    when(receipts.verifySourceApi("receipt", BASE + route, capability, raw)).thenReturn(delegated(capability));
    return request;
  }

  static Map<String,Object> registration(String branch) { return Map.of("branch",branch,"sourceId","test","reasonCode","SOURCE_API_REJECTED_SOURCE","readiness",Map.of("status","REJECTED")); }

  static byte[] body(String arguments) { return ("{\"Arguments\":" + arguments + ",\"CorrelationID\":\"corr-1\"}").getBytes(StandardCharsets.UTF_8); }

  @Test void unsignedCallsNeverReachTheOwner() {
    var real = new PermissionDelegationVerifier(new ObjectMapper(), "", "https://iam.example", "gateway", "ouf-mcp-server");
    var guarded = new SourceApiMcpApi(real, service, new ObjectMapper(), policy,reviews);
    var request = new MockHttpServletRequest("POST", BASE + "prepare");
    assertThatThrownBy(() -> guarded.prepare(body("{}"), request)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(service);
  }

  @Test void revokedGrantPreventsMutationEvenWithValidReceipt() {
    when(policy.authorizeActive(any(),any(),anyString(),anyString(),any()).allowed()).thenReturn(false);
    byte[] raw=body("{\"sourceId\":\"demo\"}");
    assertThatThrownBy(() -> api.prepare(raw,request("prepare","ouf.source.api.prepare",raw)))
        .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("ONB_API_AUTHORIZATION_DENIED"));
    verifyNoInteractions(service);
  }

  @Test void eachRouteRequiresItsOwnCapability() {
    byte[] raw = body("{\"bindingRef\":\"gateway://sources/lab-mock\"}");
    var request = new MockHttpServletRequest("POST", BASE + "collections");
    when(receipts.verifySourceApi(any(), eq(BASE + "collections"), eq("ouf.source.api.collections.read"), eq(raw))).thenThrow(new SecurityException("x"));
    assertThatThrownBy(() -> api.collections(raw, request)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(service);
  }

  @Test void collectionsPassesTheAuthenticatedTenantAndSubject() {
    byte[] raw = body("{\"bindingRef\":\"gateway://sources/lab-mock\",\"limit\":2,\"after\":\"cantieri\"}");
    when(service.collections("tenant-a", "human:alice", "gateway://sources/lab-mock", 2, "cantieri", "corr-1")).thenReturn(Map.of("ok",true,"collections",java.util.List.of(),"reasonCode","SOURCE_API_NO_COLLECTION"));
    assertThat(api.collections(raw, request("collections", "ouf.source.api.collections.read", raw))).containsEntry("ok", true);
  }

  @Test void closedArgumentsRejectUnknownAndPlaintextFields() {
    byte[] unknown = body("{\"bindingRef\":\"gateway://sources/lab-mock\",\"cursor\":\"x\"}");
    assertThatThrownBy(() -> api.collections(unknown, request("collections", "ouf.source.api.collections.read", unknown))).isInstanceOf(IllegalArgumentException.class);
    byte[] plaintext = body("{\"bindingRef\":\"gateway://sources/lab-mock\",\"endpoint\":\"https://example.invalid\"}");
    assertThatThrownBy(() -> api.collections(plaintext, request("collections", "ouf.source.api.collections.read", plaintext)))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_PLAINTEXT_FORBIDDEN"));
    byte[] mixed = body("{\"sourceId\":\"s\",\"commandKey\":\"" + UUID.randomUUID() + "\"}");
    assertThatThrownBy(() -> api.read(mixed, request("read", "ouf.source.api.read", mixed))).isInstanceOf(IllegalArgumentException.class);
    byte[] badView = body("{\"view\":\"COLUMNS\",\"profileId\":\"" + UUID.randomUUID() + "\",\"unitRef\":\"collection:0\"}");
    assertThatThrownBy(() -> api.read(badView, request("read", "ouf.source.api.read", badView))).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(service);
  }

  @Test void readHasThreeExclusiveBranches() {
    UUID key = UUID.randomUUID(), profile = UUID.randomUUID();
    byte[] byKey = body("{\"commandKey\":\"" + key + "\"}");
    when(service.sourceOfCommand("tenant-a","human:alice",key)).thenReturn("test");
    when(service.readCommand("tenant-a", "human:alice", key)).thenReturn(registration("command"));
    assertThat(api.read(byKey, request("read", "ouf.source.api.read", byKey))).containsEntry("branch", "command");
    byte[] bySource = body("{\"sourceId\":\"api-lab-mock-edicole\"}");
    when(service.readSource("tenant-a", "human:alice", "api-lab-mock-edicole")).thenReturn(registration("source"));
    assertThat(api.read(bySource, request("read", "ouf.source.api.read", bySource))).containsEntry("branch", "source");
    byte[] unit = body("{\"view\":\"UNIT\",\"profileId\":\"" + profile + "\",\"unitRef\":\"collection:0\",\"offset\":0,\"limit\":64}");
    when(service.sourceOfProfile("tenant-a","human:alice",profile)).thenReturn("test");
    when(service.readUnit("tenant-a", "human:alice", profile, "collection:0", 0, 64)).thenReturn(Map.of("branch", "unit"));
    assertThat(api.read(unit, request("read", "ouf.source.api.read", unit))).containsEntry("branch", "unit");
  }

  @Test void prepareUsesThePrepareCapability() throws Exception {
    byte[] raw = body("{\"sourceId\":\"test\",\"bindingRef\":\"gateway://sources/lab-mock\"}");
    when(service.prepare(eq("tenant-a"), eq("human:alice"), any(), eq("corr-1"), any())).thenReturn(registration("prepared"));
    assertThat(api.prepare(raw, request("prepare", "ouf.source.api.prepare", raw))).containsEntry("branch","prepared");
    verify(receipts).verifySourceApi("receipt", BASE + "prepare", "ouf.source.api.prepare", raw);
  }
}
