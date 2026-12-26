package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RowAuthorityApiTest {
  @Test void preservesConflictLimitAndTemporaryStatusWithoutExposingDetails() {
    var api=new RowAuthorityApi(null,null);
    for (int status:List.of(409,413,503)) {
      var response=api.paused(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
          org.springframework.http.HttpStatus.valueOf(status),"test","internal",
          status==503?java.util.Map.of("retryAfter",120):java.util.Map.of()));
      assertEquals(status,response.getStatusCode().value());
      assertEquals("no-store",response.getHeaders().getCacheControl());
      assertEquals(status==503?"120":null,response.getHeaders().getFirst("Retry-After"));
      assertNull(response.getBody());
    }
  }

  @Test void theCallerWaitsAsLongAsTheNeighbourAsksAndNoMore() {
    var api=new RowAuthorityApi(null,null);
    var request=new MockHttpServletRequest();
    request.setAttribute(CsvBinding.class.getName()+".verified",Boolean.TRUE);
    java.util.function.BiFunction<String,Integer,String> told=(code,seconds)->api.dependency(
        new it.comune.trieste.ouf.onboarding.application.SourceApiFetchPort.Failure(code,
            seconds==null?null:java.time.Duration.ofSeconds(seconds)),request).getHeaders().getFirst("Retry-After");
    assertEquals("1",told.apply("SOURCE_UNAVAILABLE",null));
    assertEquals("1",told.apply("SOURCE_UNAVAILABLE",0));
    assertEquals("1",told.apply("SOURCE_UNAVAILABLE",1));
    assertEquals("40",told.apply("SOURCE_UNAVAILABLE",40));
    assertEquals("5",told.apply("SOURCE_RATE_LIMITED",null));
  }

  @Test void aVerifiedPeriodicPeerAlsoGetsServiceUnavailable() throws Exception {
    var api=new RowAuthorityApi(null,null);
    var request=new MockHttpServletRequest();
    var failure=new it.comune.trieste.ouf.onboarding.application.SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
    assertEquals(403,api.dependency(failure,request).getStatusCode().value());
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("service","tenant",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE,"worker","test","issuer","audience",
        java.util.Set.of("test.read"));
    var certificate=org.mockito.Mockito.mock(java.security.cert.X509Certificate.class);
    byte[] der={1,2,3};
    org.mockito.Mockito.when(certificate.getEncoded()).thenReturn(der);
    var pin="sha256:"+java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(der));
    request.setAttribute("jakarta.servlet.request.X509Certificate",new java.security.cert.X509Certificate[]{certificate});
    RowAuthorityApi.verifyWriter(request,actor,"worker","test.read",pin);
    assertEquals(503,api.dependency(failure,request).getStatusCode().value());
  }

  @Test void revocationRequiresDedicatedClientScopeAndAuthenticatedPeerEvenWithoutPeriodicAdmission() throws Exception {
    var request=new MockHttpServletRequest();
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("service","tenant",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE,"iam","test","issuer","audience",
        java.util.Set.of("test.revoke"));
    var certificate=org.mockito.Mockito.mock(java.security.cert.X509Certificate.class);
    byte[] der={1,2,3};
    org.mockito.Mockito.when(certificate.getEncoded()).thenReturn(der);
    var pin="sha256:"+java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(der));
    assertThrows(SecurityException.class,()->RowAuthorityApi.verifyRevoker(request,actor,"iam","test.revoke",pin));
    request.setAttribute("jakarta.servlet.request.X509Certificate",new java.security.cert.X509Certificate[]{certificate});
    RowAuthorityApi.verifyRevoker(request,actor,"iam","test.revoke",pin);
    assertThrows(SecurityException.class,()->RowAuthorityApi.verifyRevoker(request,actor,"reader","test.revoke",pin));
    assertThrows(SecurityException.class,()->RowAuthorityApi.verifyRevoker(request,actor,"iam","test.read",pin));
    assertThrows(SecurityException.class,()->RowAuthorityApi.verifyRevoker(request,actor,"iam","test.revoke",""));
    request.setQueryString("sourceId=other");
    assertThrows(SecurityException.class,()->RowAuthorityApi.verifyRevoker(request,actor,"iam","test.revoke",pin));
  }

  @Test void rejectsGetPayloadWhenContentLengthIsUnknown() {
    var request=new MockHttpServletRequest() {
      @Override public long getContentLengthLong() { return -1; }
    };
    request.setQueryString("scopeHash="+"a".repeat(64));
    request.setContent(new byte[]{1});
    assertThrows(SecurityException.class,() -> RowAuthorityApi.scopeHash(request));
  }

  @Test void scopeHashIsOneLiteralUnprefixedDigestAndGetHasNoBody() {
    String hash="6d04320db58955562fc67217dd3f68342354b2d89444e31d4bf34a59bcf2a89a";
    var request=new MockHttpServletRequest();
    request.setQueryString("scopeHash="+hash);
    assertEquals(hash,RowAuthorityApi.scopeHash(request));

    for (String query:List.of("scopeHash=sha256:"+hash,"scopeHash=%36"+hash.substring(1),
        "scopeHash="+hash+"&scopeHash="+hash,"scopeHash="+hash+"&extra=x","scopeHash="+hash.toUpperCase(java.util.Locale.ROOT))) {
      request.setQueryString(query);
      assertThrows(SecurityException.class,() -> RowAuthorityApi.scopeHash(request));
    }
    request.setQueryString("scopeHash="+hash);
    request.setContent(new byte[]{1});
    assertThrows(SecurityException.class,() -> RowAuthorityApi.scopeHash(request));
    request.setContent(new byte[0]);
    request.addHeader("Transfer-Encoding","chunked");
    assertThrows(SecurityException.class,() -> RowAuthorityApi.scopeHash(request));
  }
}
