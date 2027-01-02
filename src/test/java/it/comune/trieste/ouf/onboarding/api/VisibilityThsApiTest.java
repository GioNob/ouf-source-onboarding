package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.RowVisibility;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.*;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

class VisibilityThsApiTest {
  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  @Test void domainErrorsKeepOnlyTheSafeCodeAndDelay() {
    var visibility=new VisibilityThsApi(null,List.of());
    var open=new OpenDataThsApi(null,null,null,null,"https://gateway.invalid");
    var failure=new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"WAIT","private",Map.of("retryAfter",3600));
    for(var reply:List.of(visibility.domain(failure),open.domain(failure))) {
      assertEquals("3600",reply.getHeaders().getFirst("Retry-After"));
      assertEquals("no-store",reply.getHeaders().getCacheControl());
      assertEquals(Map.of("code","WAIT"),reply.getBody());
    }
    assertEquals(2,ThsRetryAfter.seconds(java.time.Duration.ofMillis(1001)));
    var wait=new ThsRetryAfter();
    for(var hint:List.of("7200","5","invalid")) wait.observe(hint);
    assertEquals(7200,wait.delay());
  }

  @ParameterizedTest
  @ValueSource(strings={"visibility","visibility/decide","visibility/confirm","visibility/seen","withdraw"})
  void requiresSessionHumanAndCsrf(String path) throws Exception {
    var service=mock(RowVisibility.class);
    var api=new VisibilityThsApi(service,List.of("name","preferred_username"));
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

  @Test void nameComesFromTheVerifiedLogin() {
    var service=mock(RowVisibility.class);
    var api=new VisibilityThsApi(service,List.of("name","preferred_username"));
    var human=new PrincipalContext("owner","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
    var body="{}".getBytes();
    var expected=new HashMap<Map<String,Object>,String>();
    expected.put(Map.of("sub","owner","name"," Ada\u0007 Rossi ","preferred_username","arossi"),"Ada Rossi");
    expected.put(Map.of("sub","owner","name"," ","preferred_username","arossi"),"arossi");
    expected.put(Map.of("sub","owner"),null);
    expected.forEach((claims,name)->{
      var user=new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("HUMAN")),claims,"sub");
      SecurityContextHolder.getContext().setAuthentication(new OAuth2AuthenticationToken(user,user.getAuthorities(),"ouf-ths"));
      var request=new MockHttpServletRequest("POST","/trusted-human/published-data/api/visibility/seen");
      request.setAttribute("ouf.permissionThsSession",true);
      request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(human));
      api.post(request,body);
      verify(service).post(human,name,"seen",body);
    });
  }
}
