package it.comune.trieste.ouf.onboarding.api;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.*;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The decision as Ingestion asks for it, through the real endpoint and its checks of the caller. */
public final class LotStateCall {
  private static final byte[] PEER={1,2,3};
  private final MockMvc mvc;

  public LotStateCall(CsvExecutionAccess access,RowIngestionDecision decisions,String tenant) throws Exception {
    var binding=new CsvBinding();
    ReflectionTestUtils.setField(binding,"tenant",tenant);
    ReflectionTestUtils.setField(binding,"peer","sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(PEER)));
    var api=new RowAuthorityApi(decisions,null);
    ReflectionTestUtils.setField(api,"binding",binding);
    ReflectionTestUtils.setField(api,"access",access);
    mvc=MockMvcBuilders.standaloneSetup(api).build();
  }

  public MockHttpServletResponse ask(String tenant,String client,String digest,String state) throws Exception {
    String scope="ouf.onboarding.ingestion-decision.read";
    var jwt=Jwt.withTokenValue("fixture").header("alg","RS256").issuer("https://issuer.invalid").audience(List.of("gateway"))
        .subject("service").expiresAt(Instant.now().plusSeconds(120)).claim("acr","1").claim("tenant_id",tenant)
        .claim("ouf_actor_type","SERVICE").claim("scope",scope).claim("client_id",client).build();
    var token=new IamSecurityConfiguration().trustedJwtAuthenticationConverter("gateway","ouf_actor_type").convert(jwt);
    var certificate=mock(X509Certificate.class);
    when(certificate.getEncoded()).thenReturn(PEER);
    try {
      return mvc.perform(get("/api/internal/v1/onboarding/ingestion-decision?scopeHash="+digest)
          .header(CsvBinding.HEADER,"OWNER").header("X-OUF-Lot-State",state).with(request->{
            SecurityContextHolder.getContext().setAuthentication(token);
            request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,token.getPrincipal());
            request.setSecure(true);
            request.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{certificate});
            return request;
          })).andReturn().getResponse();
    } finally { SecurityContextHolder.clearContext(); }
  }
}
