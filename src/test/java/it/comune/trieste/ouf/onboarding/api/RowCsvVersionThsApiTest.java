package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.HttpStatus;
import java.util.*;

class RowCsvVersionThsApiTest {
  @Test void exactDestinationByteLimit() {
    var rows=new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode();
    var item=rows.addObject();
    int remaining=65536-rows.toString().length()-8;
    item.put("ref","a".repeat(remaining));
    assertEquals(65536,RowModelApi.destinationBytes(rows).length);
    item.put("ref","a".repeat(remaining+1));
    assertEquals("ROW_SIZE",assertThrows(DomainFailure.class,()->RowModelApi.destinationBytes(rows)).code());
  }

  @Test void offServesOriginalScript() throws Exception {
    var charset=java.nio.charset.StandardCharsets.UTF_8;
    var current=new String(ThsAssets.read("workflow-review.js",true),charset);
    assertTrue(current.contains("csvStandalone"));
    var previous=new String(ThsAssets.read("workflow-review.js"),charset);
    assertFalse(previous.contains("csvStandalone"));
    var off=previous.substring(new String(ThsAssets.read("session.js"),charset).length()+3)
        .replace("\r\n","\n").getBytes(charset);
    assertEquals("d04cba6937e684cf6c3b9082a27117ee69988e1eee4a0094ea871d9ff5e85af9",
        HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(off)));
  }

  @Test void transientStatusWinsAndNoDetailsEscape() {
    for(var status:List.of(408,425,429,500,502,503,504)) {
      var response=RowCsvVersionThsApi.error(new DomainFailure(HttpStatus.valueOf(status),"CSV_EXPIRED","private",Map.of("retryAfter",75)));
      assertEquals(status==429?429:503,response.getStatusCode().value());
      assertEquals("75",response.getHeaders().getFirst("Retry-After"));
      assertEquals(Map.of("status","WAITING","code",status==429?"RATE_LIMITED":"CSV_SERVICE_WAIT","retryAfterSeconds",75L),response.getBody());
    }
    assertEquals(503,RowCsvVersionThsApi.error(new java.io.UncheckedIOException(new javax.net.ssl.SSLException("private"))).getStatusCode().value());
    assertEquals(503,RowCsvVersionThsApi.error(new org.springframework.dao.DataAccessResourceFailureException("private")).getStatusCode().value());
    assertEquals(403,RowCsvVersionThsApi.error(new SecurityException("private")).getStatusCode().value());
    assertEquals(409,RowCsvVersionThsApi.error(new IllegalArgumentException("CSV_RENEWAL_CONFLICT")).getStatusCode().value());
    assertEquals(422,RowCsvVersionThsApi.error(new IllegalArgumentException("CSV_RENEWAL_INVALID")).getStatusCode().value());
  }
}
