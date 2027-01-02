package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.CsvDiscoveryOffers;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class CsvDiscoveryThsApiTest {
  private final CsvDiscoveryOffers offers=mock(CsvDiscoveryOffers.class);
  private final PrincipalContext actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,
      null,"acr","issuer","audience",Set.of());
  private final ObjectMapper json=new ObjectMapper();
  private final org.springframework.test.web.servlet.MockMvc mvc=MockMvcBuilders.standaloneSetup(new CsvDiscoveryThsApi(offers),
      new WorkflowThsApi(mock(org.springframework.security.oauth2.client.OAuth2AuthorizedClientService.class),json,"https://gateway.invalid")).build();

  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  private MockHttpServletResponse ask(MockHttpServletRequestBuilder request) throws Exception {
    return mvc.perform(request.requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor))
        .requestAttr("ouf.permissionThsSession",true)).andReturn().getResponse();
  }

  @Test void scopedIncrementalViewAndHumanCommandAreNotCacheable() throws Exception {
    var f=json.readTree(getClass().getResourceAsStream("/discovery/offers-v2.json"));
    var id=UUID.fromString(f.at("/view/challengeId").asText());
    String path="/trusted-human/onboarding/api/"+id+"/discovery";
    var bytes=json.writeValueAsBytes(f.get("decision"));
    assertThat(ask(get(path+"?after=11")).getStatus()).isEqualTo(403);
    assertThat(ask(post(path+"-decision").contentType("application/json").content(bytes)).getStatus()).isEqualTo(403);
    SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
    for(var query:List.of("?after=-1","?after=1&after=2","?after=1&text=x"))
      assertThat(ask(get(path+query)).getStatus()).isEqualTo(400);
    verifyNoInteractions(offers);
    when(offers.read(actor,id,11)).thenReturn((ObjectNode)f.get("view"));
    when(offers.decide(actor,id,bytes)).thenReturn((ObjectNode)f.get("requested"));
    var response=ask(get(path+"?after=11"));
    assertThat(json.readTree(response.getContentAsByteArray())).isEqualTo(f.get("view"));
    var empty=ask(get(path+"?after=12"));
    assertThat(empty.getStatus()).isEqualTo(204);
    var decision=ask(post(path+"-decision").contentType("application/json").content(bytes));
    assertThat(json.readTree(decision.getContentAsByteArray())).isEqualTo(f.get("requested"));
    for(var reply:List.of(response,empty,decision)) assertThat(reply.getHeader("Cache-Control")).isEqualTo("no-store");
  }
}
