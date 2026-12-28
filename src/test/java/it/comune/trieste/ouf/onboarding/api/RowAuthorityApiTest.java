package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

public class RowAuthorityApiTest {
  @Test void commonTlsIdentities() throws Exception {
    var request=new MockHttpServletRequest();
    request.setSecure(true);
    var vectors=new com.fasterxml.jackson.databind.ObjectMapper().readTree(
        getClass().getResourceAsStream("/vettori/vettori.json")).required("vectors");
    for(var entry:vectors.properties()) {
      var name=entry.getKey();
      var leaf=certificate(name);
      leaf.verify(certificate("ca").getPublicKey());
      request.setAttribute("jakarta.servlet.request.X509Certificate",new java.security.cert.X509Certificate[]{leaf});
      var expected=entry.getValue();
      assertEquals(!expected.isNull(),RowAuthorityApi.trustedPeer(request,"sha256:"+
          (expected.isNull()?java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
              .digest(leaf.getEncoded())):expected.asText())),name);
      assertEquals(name.equals("primo") || name.equals("rinnovato"),
          RowAuthorityApi.trustedPeer(request,"sha256:"+vectors.required("primo").asText()),name);
    }
    assertNotEquals(certificate("primo").getPublicKey(),certificate("rinnovato").getPublicKey());
  }

  public static java.security.cert.X509Certificate certificate(String name) throws Exception {
    try(var pem=RowAuthorityApiTest.class.getResourceAsStream("/vettori/"+name+".pem")) {
      return (java.security.cert.X509Certificate)java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(pem);
    }
  }
  @Test void rejectsExpiredLeafAndForeignAuthority() throws Exception {
    var request=new MockHttpServletRequest();
    request.setSecure(true);
    var leaf=certificate("primo");
    var expired=org.mockito.Mockito.mock(java.security.cert.X509Certificate.class);
    org.mockito.Mockito.when(expired.getSubjectAlternativeNames()).thenReturn(leaf.getSubjectAlternativeNames());
    org.mockito.Mockito.doThrow(new java.security.cert.CertificateExpiredException()).when(expired).checkValidity();
    request.setAttribute("jakarta.servlet.request.X509Certificate",new java.security.cert.X509Certificate[]{expired});
    assertFalse(RowAuthorityApi.trustedPeer(request,"sha256:"+it.comune.trieste.ouf.onboarding.application.TlsIdentity.of(leaf)));

    // JSSE validates the chain before the servlet gets its request attribute.
    var store=java.security.KeyStore.getInstance("PKCS12");
    store.load(null,null);
    var factory=javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
    var chain=new java.security.cert.X509Certificate[]{leaf};
    store.setCertificateEntry("anchor",certificate("altro-ruolo"));
    factory.init(store);
    var foreign=(javax.net.ssl.X509TrustManager)factory.getTrustManagers()[0];
    assertThrows(java.security.cert.CertificateException.class,()->foreign.checkClientTrusted(chain,"EC"));
    assertThrows(java.security.cert.CertificateException.class,()->foreign.checkServerTrusted(chain,"EC"));
    store.setCertificateEntry("anchor",certificate("ca"));
    factory.init(store);
    var local=(javax.net.ssl.X509TrustManager)factory.getTrustManagers()[0];
    local.checkClientTrusted(chain,"EC");
    local.checkServerTrusted(chain,"ECDHE_ECDSA");
  }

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
