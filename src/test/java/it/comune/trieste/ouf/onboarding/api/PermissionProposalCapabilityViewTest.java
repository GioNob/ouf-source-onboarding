package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationAdminService;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry.ActiveBundle;
import it.comune.trieste.ouf.onboarding.authorization.PermissionProposalService;
import it.comune.trieste.ouf.onboarding.authorization.SuperadminAuthority;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PermissionProposalCapabilityViewTest {
  @Test
  void capabilitiesPreserveImportedRevisionAndOmitV1OnTheWire() throws Exception {
    var json = new ObjectMapper().registerModule(new JavaTimeModule());
    var now = Instant.parse("2026-12-01T10:00:00Z");
    var principal = new PrincipalContext("reader", "tenant-a", PrincipalContext.ActorType.HUMAN,
        null, "authn", "issuer", "gateway", Set.of(PermissionProposalService.READ));
    var payload = """
        {"bundleId":"permissions","version":3,"publishedAt":"2026-12-01T10:00:00Z","grants":[],"capabilities":[
          {"capabilityId":"ouf.system.status","operation":"READ","requiredScope":"fixture.v2.scope","allowedActors":["HUMAN"],"revision":2},
          {"capabilityId":"authorization.permissions.read","operation":"READ","requiredScope":"authorization.permissions.read","allowedActors":["HUMAN"],"revision":1}
        ]}
        """;
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    when(db.sql(argThat(sql -> sql.startsWith("select bundle_payload::text ")))
        .param("id", "permissions").param("version", 3L).query(String.class).single()).thenReturn(payload);
    when(db.sql("select clock_timestamp()").query(ArgumentMatchers.<RowMapper<Instant>>any()).single())
        .thenReturn(now);

    var registry = spy(new AuthorizationPolicyRegistry(db, json, null));
    doReturn(Optional.of(new ActiveBundle("permissions", 3, now))).when(registry).active();
    doReturn(new AuthorizationDecision(true, "ALLOW", "fixture", "permissions", 3))
        .when(registry).authorizeActive(eq(principal), any(ResourceContext.class),
            eq(PermissionProposalService.READ), eq("READ"), eq(now));
    var admin = new AuthorizationAdminService(db, json, registry, null, null, null, null, null);
    var service = new PermissionProposalService(db, json, null, registry, admin, null,
        mock(SuperadminAuthority.class), null, null, null);
    var verifier = mock(PermissionDelegationVerifier.class);
    var path = "/api/internal/v1/authorization/permissions/read";
    when(verifier.verify(eq("fixture"), eq(path), eq(PermissionProposalService.READ), any(byte[].class)))
        .thenReturn(new PermissionDelegationVerifier.Delegated(principal, "fixture"));
    var http = MockMvcBuilders.standaloneSetup(new PermissionProposalApi(verifier, service, admin, json))
        .setMessageConverters(new ByteArrayHttpMessageConverter(), new MappingJackson2HttpMessageConverter(json))
        .build();

    var response = http.perform(post(path).contentType(MediaType.APPLICATION_JSON)
        .header("X-OUF-Authorization-Receipt", "fixture")
        .content("""
            {"Arguments":{"view":"CAPABILITIES"}}
            """)).andExpect(status().isOk()).andReturn().getResponse();

    assertThat(json.readTree(response.getContentAsByteArray())).isEqualTo(json.readTree("""
        [
          {"capabilityId":"authorization.permissions.read","operation":"READ","requiredScope":"authorization.permissions.read","allowedActors":["HUMAN"]},
          {"capabilityId":"ouf.system.status","operation":"READ","requiredScope":"fixture.v2.scope","allowedActors":["HUMAN"],"revision":2}
        ]
        """));
  }
}
