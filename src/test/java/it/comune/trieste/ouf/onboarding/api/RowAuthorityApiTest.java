package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RowAuthorityApiTest {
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
