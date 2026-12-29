package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.onboarding.application.SourceApiSchemaNotices;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.DefaultCsrfToken;

class SourceApiThsTest {
  @Test void theLastVisibleNoticeLeadsToTheNextPage() {
    var notices=mock(SourceApiSchemaNotices.class);
    var principal=TestAuthorization.principal("alice","HUMAN",Set.of());
    var controller=new SourceApiThs(null,null,null,null,null,notices);
    var request=new MockHttpServletRequest();
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,principal);
    request.setAttribute("ouf.permissionThsSession",true);
    SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
    try {
      var window=java.util.stream.IntStream.range(0,21)
          .mapToObj(i->Map.<String,Object>of("noticeId",new UUID(0,i),"collection","item-"+i)).toList();
      when(notices.visible(principal.context(),21)).thenReturn(window);
      assertThat(controller.notices(request).getBody()).contains("?after="+new UUID(0,19)).doesNotContain("item-20");
      request.setParameter("after",new UUID(0,19).toString());
      when(notices.visible(principal.context(),21,new UUID(0,19))).thenReturn(List.of(window.getLast()));
      assertThat(controller.notices(request).getBody()).contains("item-20").doesNotContain("Pagina successiva");
      request.setParameter("after","tampered");
      assertThat(controller.notices(request).getStatusCode().value()).isEqualTo(400);
    } finally { SecurityContextHolder.clearContext(); }
  }

  @Test void provenanceFieldsShowTheProposedLabelSelectedAndAllowOtherLabels() {
    var notices=mock(SourceApiSchemaNotices.class);
    var principal=TestAuthorization.principal("alice","HUMAN",Set.of());
    when(notices.visible(principal.context(),21)).thenReturn(List.of(Map.of(
        "noticeId",UUID.randomUUID(),"nextAction","REVISE_ONBOARDING")));
    when(notices.provenancePublicationEnabled()).thenReturn(true);
    var controller=new SourceApiThs(null,null,null,null,null,notices);
    var request=new MockHttpServletRequest();
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,principal);
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(CsrfToken.class.getName(),new DefaultCsrfToken("X-CSRF-TOKEN","_csrf","test"));
    var user=new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("HUMAN")),Map.of("sub","alice"),"sub");
    SecurityContextHolder.getContext().setAuthentication(new OAuth2AuthenticationToken(user,user.getAuthorities(),"ouf-ths"));
    try {
      var body=controller.notices(request).getBody();
      var options="<option>OPEN</option><option>ANONYMOUS</option><option>PERSONAL</option>"
          +"<option>SENSITIVE</option><option selected>RESTRICTED</option>";
      assertThat(body).contains("<select name=\"sourceUrlAccessLabel\">"+options+"</select>",
          "<select name=\"consultedOnAccessLabel\">"+options+"</select>");
    } finally {
      SecurityContextHolder.clearContext();
    }
  }
}
