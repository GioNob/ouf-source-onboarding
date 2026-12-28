package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.csrf.*;

class CertificateSettingsThsApiTest {
  private final CertificateSettings service=mock(CertificateSettings.class);
  private final TrustedActorResolver actors=new TrustedActorResolver();
  private final ObjectMapper json=new ObjectMapper();
  private final CertificateSettingsThsApi api=new CertificateSettingsThsApi(service,actors,json);
  private final CertificateSettingsInternalApi internal=new CertificateSettingsInternalApi(service,actors);

  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  private MockHttpServletRequest request(String type,String capability) {
    var request=new MockHttpServletRequest();
    TestAuthorization.bind(request,"persona",type,Set.of(capability));
    if (type.equals("HUMAN")) {
      SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
      request.setAttribute("ouf.permissionThsSession",true);
      request.setAttribute(CsrfToken.class.getName(),new DefaultCsrfToken("X-CSRF-TOKEN","_csrf","csrf"));
    }
    return request;
  }

  @Test void distinctPermissionsAndActors() {
    var file=request("HUMAN",UploadedFileExpiry.MANAGE);
    var outside=request("HUMAN",CertificateSettings.MANAGE);
    outside.removeAttribute("ouf.permissionThsSession");
    for (var call:List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
        ()->api.html(file),()->api.page(file),()->api.preview(new byte[0],file),()->api.change(new byte[0],file),
        ()->api.page(outside),()->internal.read(request("HUMAN",CertificateSettings.READ)),
        ()->internal.read(request("SERVICE",CertificateSettings.MANAGE))))
      assertThatThrownBy(call).isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(403));
    verifyNoInteractions(service);
  }

  @Test void authenticatedPageAndExplicitConfirmation() throws Exception {
    var person=request("HUMAN",CertificateSettings.MANAGE);
    when(service.page("tenant-a")).thenReturn(Map.of());
    assertThat(api.page(person).getBody().toString()).contains("X-CSRF-TOKEN");
    assertThat(api.html(person).getHeaders().getFirst("Content-Security-Policy")).contains("default-src 'none'");
    for (var body:List.of("{}","{}{}","{\"confirmed\":true,\"confirmed\":true}",
        "{\"confirmed\":false,\"expectedVersion\":0,\"commandKey\":\""+UUID.randomUUID()+"\",\"settings\":{}}"))
      assertThatThrownBy(()->api.change(body.getBytes(),person)).isInstanceOfSatisfying(DomainFailure.class,
          e->assertThat(e.status().value()).isEqualTo(400));
    verify(service).page("tenant-a");
    verifyNoMoreInteractions(service);
  }

  @Test void onlyServiceReceivesContract() throws Exception {
    var contract=json.readTree("{\"schema\":\"ouf.certificate-settings.v1\"}");
    when(service.download("tenant-a")).thenReturn(contract);
    assertThat(internal.read(request("SERVICE",CertificateSettings.READ)).getBody().toString()).isEqualTo(contract.toString());
  }
}
