package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.RowVisibility;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

class VisibilityThsApiTest {
  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  @ParameterizedTest
  @ValueSource(strings={"visibility","visibility/decide","visibility/confirm"})
  void requiresSessionHumanAndCsrf(String path) throws Exception {
    var service=mock(RowVisibility.class);
    var api=new VisibilityThsApi(service);
    var request=new MockHttpServletRequest("POST","/trusted-human/published-data/api/"+path);
    byte[] body={};
    assertThrows(SecurityException.class,()->api.post(request,body));
    SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
    request.setAttribute("ouf.permissionThsSession",true);
    var actor=new PrincipalContext("service","tenant",PrincipalContext.ActorType.SERVICE,
        "worker","acr","issuer","audience",Set.of());
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor));
    assertThrows(SecurityException.class,()->api.post(request,body));
    var human=new PrincipalContext("owner","tenant",PrincipalContext.ActorType.HUMAN,
        null,"acr","issuer","audience",Set.of());
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(human));
    var response=new MockHttpServletResponse();
    new CsrfFilter(new HttpSessionCsrfTokenRepository()).doFilter(request,response,(r,s)->api.post(request,body));
    assertEquals(403,response.getStatus());
    verifyNoInteractions(service);
  }
}
