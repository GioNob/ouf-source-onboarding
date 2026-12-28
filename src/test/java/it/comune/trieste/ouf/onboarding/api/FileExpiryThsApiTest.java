package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.UploadedFileExpiry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.csrf.*;

class FileExpiryThsApiTest {
  private static final UUID KEY=UUID.fromString("00000000-0000-4000-8000-000000000002");
  private static final String COMMAND="{\"days\":20,\"expectedVersion\":3,\"commandKey\":\""+KEY+"\",\"confirmed\":true}";
  private final UploadedFileExpiry expiry=mock(UploadedFileExpiry.class);
  private final FileExpiryThsApi api=new FileExpiryThsApi(expiry,new TrustedActorResolver(),new ObjectMapper());

  @BeforeEach void start() {
    SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
    when(expiry.settings("tenant-a")).thenReturn(Map.of("days",30));
    when(expiry.preview("tenant-a",20)).thenReturn(Map.of("files",2));
    when(expiry.change(any(),any(),any(),any(),any(),anyInt(),anyInt())).thenReturn(Map.of("days",20));
  }
  @AfterEach void stop() { SecurityContextHolder.clearContext(); }

  private MockHttpServletRequest request(String... capabilities) {
    var request=new MockHttpServletRequest();
    TestAuthorization.bind(request,"persona","HUMAN",Set.of(capabilities));
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(CsrfToken.class.getName(),new DefaultCsrfToken("X-CSRF-TOKEN","_csrf","csrf"));
    return request;
  }

  private static byte[] bytes(String body) { return body.getBytes(StandardCharsets.UTF_8); }

  @Test void whoHasThePermissionReadsPreviewsAndChangesTheTermOfTheirOwnTenant() {
    var request=request(UploadedFileExpiry.MANAGE);
    assertThat(api.term(request).getBody()).isEqualTo(Map.of("term",Map.of("days",30),"csrfHeader","X-CSRF-TOKEN","csrfToken","csrf"));
    assertThat(api.preview(20,request).getBody()).isEqualTo(Map.of("files",2));
    assertThat(api.change(bytes(COMMAND),request).getBody()).isEqualTo(Map.of("term",Map.of("days",20)));
    verify(expiry).change("tenant-a","persona","fixture-issuer","fixture-authentication",KEY,3,20);
  }

  @Test void withoutThePermissionNothingIsReadOrChanged() {
    // The permission of whoever uploads and approves is not enough.
    var request=request("ouf.managed-source.file.upload","ouf.onboarding.configuration.write","authorization.policy.admin");
    for (var use:List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(()->api.term(request),()->api.preview(20,request),
        ()->api.change(bytes(COMMAND),request)))
      assertThatThrownBy(use).isInstanceOfSatisfying(DomainFailure.class,f->{
        assertThat(f.status().value()).isEqualTo(403);
        assertThat(f.code()).isEqualTo("ONB_CAPABILITY_DENIED");
      });
    verifyNoInteractions(expiry);
  }

  @Test void aTokenOutsideTheSessionOfThePageIsRefused() {
    var request=request(UploadedFileExpiry.MANAGE);
    request.removeAttribute("ouf.permissionThsSession");
    for (var use:List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(()->api.html(request),()->api.term(request),
        ()->api.change(bytes(COMMAND),request)))
      assertThatThrownBy(use).isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("THS_SESSION_REQUIRED"));
    verifyNoInteractions(expiry);
  }

  @ParameterizedTest @ValueSource(strings={"","[]","{}","{\"days\":20}",
      "{\"days\":20,\"expectedVersion\":3,\"commandKey\":\"x\",\"confirmed\":true}",
      "{\"days\":20,\"expectedVersion\":3,\"commandKey\":\"00000000-0000-4000-8000-000000000002\",\"confirmed\":false}",
      "{\"days\":20.5,\"expectedVersion\":3,\"commandKey\":\"00000000-0000-4000-8000-000000000002\",\"confirmed\":true}",
      "{\"days\":20,\"days\":7,\"expectedVersion\":3,\"commandKey\":\"00000000-0000-4000-8000-000000000002\",\"confirmed\":true}"})
  void onlyAnExplicitConfirmationChangesTheTerm(String body) {
    assertThatThrownBy(()->api.change(bytes(body),request(UploadedFileExpiry.MANAGE)))
        .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.status().value()).isEqualTo(400));
    verify(expiry,never()).change(any(),any(),any(),any(),any(),anyInt(),anyInt());
  }

  @Test void thePageCarriesTheSharedSessionCode() throws Exception {
    var request=request(UploadedFileExpiry.MANAGE);
    assertThat(new String(api.script(request).getBody(),StandardCharsets.UTF_8)).contains("ThsSession","api/preview?days=");
    assertThat(api.html(request).getHeaders().getFirst("Content-Security-Policy")).contains("default-src 'none'");
    assertThat(api.css(request).getStatusCode().value()).isEqualTo(200);
  }
}
