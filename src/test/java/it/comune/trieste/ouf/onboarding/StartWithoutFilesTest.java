package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.MinioManagedFileStagingStore;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.*;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;

/** Every file of the installation is still missing when the service starts. Each function waits for its own. */
@SpringBootTest(properties={"ouf.iam.issuer=https://iam.example/realm","ouf.iam.audience=ouf-gateway",
    "ouf.onboarding.staging.bucket=ouf-managed-files","ouf.onboarding.staging.endpoint=http://127.0.0.1:9",
    "ouf.onboarding.staging.connect-timeout=PT1S",
    "ouf.onboarding.row-control.enabled=true","ouf.onboarding.row-control.issuer=https://iam.example/realm",
    "ouf.onboarding.row-control.audience=ouf-gateway",
    "ouf.authorization.analysis-mandate.enabled=true","ouf.authorization.analysis-mandate.mode=LOCAL",
    "ouf.authorization.analysis-mandate.installation=site","ouf.authorization.analysis-mandate.issuer=https://iam.example/realms/realm",
    "ouf.authorization.analysis-mandate.mcp-workload=mcp","ouf.authorization.analysis-mandate.ths-client=ths",
    "ouf.authorization.analysis-mandate.gateway-cert-sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "ouf.authorization.analysis-mandate.local.tenant=city","ouf.authorization.analysis-mandate.local.plan-client=plan",
    "ouf.authorization.analysis-mandate.local.audience=aud","ouf.authorization.analysis-mandate.local.operator-role=operator",
    "ouf.authorization.analysis-mandate.local.revoke-scope=revoke","ouf.authorization.analysis-mandate.local.freshness-ms=10000",
    "ouf.authorization.analysis-mandate.local.keycloak.realm=realm",
    "ouf.authorization.analysis-mandate.local.keycloak.token-uri=https://iam.example/realms/realm/token",
    "ouf.authorization.analysis-mandate.local.keycloak.introspection-uri=https://iam.example/realms/realm/introspect",
    "ouf.authorization.analysis-mandate.local.keycloak.users-uri=https://iam.example/admin/realms/realm/users",
    "ouf.authorization.analysis-mandate.local.keycloak.client-id=reader",
    "ouf.authorization.analysis-mandate.local.keycloak.ssl-bundle=iam",
    "ouf.authorization.analysis-mandate.local.keycloak.tenant-attribute=tenant",
    "ouf.authorization.analysis-mandate.local.keycloak.actor-attribute=kind",
    "ouf.authorization.analysis-mandate.local.keycloak.tenant-claim=tenant",
    "ouf.authorization.analysis-mandate.local.keycloak.timeout-ms=2000",
    "ouf.authorization.analysis-mandate.local.keycloak.max-bytes=16384"})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class StartWithoutFilesTest {
  private static final Path DIRECTORY;
  static {
    try { DIRECTORY=Files.createTempDirectory("ouf-later-"); }
    catch (java.io.IOException e) { throw new ExceptionInInitializerError(e); }
  }
  private static final String PATH="/api/internal/v1/onboarding/ths-links/ingestion-run-recovery";
  private static final String CAPABILITY="ouf.onboarding.ths-links.ingestion-run-recovery";
  private static final List<String> FUNCTIONS=List.of("AGENT_REQUESTS","FILE_STORAGE","PREVIEW_PAGES","ROW_CHANNEL","CURRENT_RIGHTS");

  @Autowired MockMvc http;
  @Autowired ObjectMapper json;
  @Autowired MinioManagedFileStagingStore storage;

  @DynamicPropertySource static void properties(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url",()->System.getenv("OUF_ONB_DB_URL"));
    properties.add("spring.datasource.username",()->System.getenv("OUF_ONB_DB_USER"));
    properties.add("spring.datasource.password",()->System.getenv("OUF_ONB_DB_PASSWORD"));
    Map.of("ouf.authorization.delegation.key-file","delegation","ouf.onboarding.preview.cursor-key-file","cursor",
        "ouf.onboarding.staging.access-key-file","access","ouf.onboarding.staging.secret-key-file","secret",
        "ouf.onboarding.row-control.issuer-public-key","issuer","ouf.onboarding.row-control.routes-file","routes",
        "ouf.authorization.analysis-mandate.local.keycloak.secret-file","iam-secret")
        .forEach((name,file)->properties.add(name,()->DIRECTORY.resolve(file).toString()));
    properties.add("spring.ssl.bundle.pem.iam.truststore.certificate",()->DIRECTORY.resolve("ca.pem").toUri().toString());
  }

  @BeforeEach @AfterEach void nothingThere() throws Exception {
    for (var file:Objects.requireNonNull(DIRECTORY.toFile().listFiles())) Files.delete(file.toPath());
  }

  private ResultActions ask(byte[] key) throws Exception {
    var body=json.writeValueAsBytes(Map.of("sourceId","none","runId","123e4567-e89b-42d3-a456-426614174000","expectedVersion",7));
    return http.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body)
        .header("X-OUF-Managed-File-Receipt",ManagedFileDelegationVerifierTest.sign(json,key,PATH,CAPABILITY,body,"tenant-a","human:alice")));
  }

  private com.fasterxml.jackson.databind.JsonNode functions() throws Exception {
    var body=http.perform(get("/actuator/health/functions")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(body).doesNotContain(DIRECTORY.getFileName().toString(),"SENTINEL",".pem");
    return json.readTree(body).at("/components/configuration/details");
  }

  @Test void theServiceIsUpAndSaysWhatIsWaiting() throws Exception {
    for (String probe:List.of("","/liveness","/readiness"))
      http.perform(get("/actuator/health"+probe)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    var functions=functions();
    for (String name:FUNCTIONS) assertThat(functions.path(name).asText()).as(name).isEqualTo("WAITING");
  }

  @Test void aRequestWaitsForItsKeyAndNoOtherIsAccepted(CapturedOutput output) throws Exception {
    byte[] key="e".repeat(64).getBytes(), other="f".repeat(64).getBytes();
    var file=DIRECTORY.resolve("delegation");
    for (int turn=0;turn<2;turn++) {
      ask(key).andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After","60"))
          .andExpect(jsonPath("$.code").value("ONB_CONFIGURATION_WAIT")).andExpect(jsonPath("$.retryable").value(true));
      Files.write(file,key);
      // Past the receipt: the source does not exist.
      ask(key).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ONB_THS_LINK_SOURCE_SCOPE_UNPROVEN"));
      ask(other).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ONB_MANAGED_FILE_RECEIPT_INVALID"));
      assertThat(functions().path("AGENT_REQUESTS").asText()).isEqualTo("READY");
      Files.delete(file);
    }
    for (String wrong:List.of("","SENTINEL-not-a-key")) {
      Files.writeString(file,wrong);
      ask(key).andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("ONB_CONFIGURATION_INVALID"));
      assertThat(functions().path("AGENT_REQUESTS").asText()).isEqualTo("INVALID");
    }
    assertThat(output.getAll()).contains("AGENT_REQUESTS").doesNotContain("SENTINEL",DIRECTORY.getFileName()+"/");
  }

  @Test void theFileStorageStartsWhenItsCredentialsArrive() throws Exception {
    String ref="object://managed-files/"+UUID.randomUUID();
    for (int turn=0;turn<2;turn++) {
      Files.writeString(DIRECTORY.resolve("access"),"fixture");
      for (ThrowingUse use:List.<ThrowingUse>of(()->storage.get(ref),()->storage.delete(ref),
          ()->storage.put(new java.io.ByteArrayInputStream(new byte[]{1}),1,"text/csv")))
        assertThatThrownBy(use::run).isInstanceOfSatisfying(DomainFailure.class,f->{
          assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_WAIT");
          assertThat(f.status().value()).isEqualTo(503);
          assertThat(f.properties()).containsEntry("retryAfter",60);
        });
      // Not being able to look does not prove that the original has been lost.
      assertThat(storage.missing(ref)).isFalse();
      Files.writeString(DIRECTORY.resolve("secret"),"fixture-only");
      // Now the request leaves. Nobody listens at that address.
      assertThatThrownBy(()->storage.get(ref)).isInstanceOfSatisfying(DomainFailure.class,
          f->assertThat(f.code()).isEqualTo("ONB_STAGING_READ_FAILED"));
      assertThat(functions().path("FILE_STORAGE").asText()).isEqualTo("READY");
      nothingThere();
    }
  }

  @FunctionalInterface private interface ThrowingUse { void run() throws Exception; }
}
