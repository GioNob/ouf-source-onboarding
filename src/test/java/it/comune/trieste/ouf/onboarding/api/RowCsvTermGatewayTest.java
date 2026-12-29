package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class RowCsvTermGatewayTest {
  @Test void onlyExplicitOutagesRetry() {
    for(int status:new int[]{408,425,429,500,502,503,504})
      assertEquals(120,RowCsvTermGateway.failure(status,"","120").delay.toSeconds());
    for(int status:new int[]{400,401,403,404,409,412,422,501,505})
      assertNull(RowCsvTermGateway.failure(status,"","").delay);
    assertNull(RowCsvTermGateway.failure(502,"INVALID_RESPONSE","").delay);
    assertEquals("LOGIN_REQUIRED",RowCsvTermGateway.failure(401,"","").reason);
    assertEquals("REVOKED",RowCsvTermGateway.failure(403,"","").reason);
    assertEquals("CSV_TERM_INTEGRITY",RowCsvTermGateway.failure(404,"","").reason);
    assertEquals("PROPOSAL_RECEIPT_NOT_FOUND",RowCsvTermGateway.failure(404,"PROPOSAL_RECEIPT_NOT_FOUND","").reason);
    assertNull(RowCsvTermGateway.failure(409,"IDEMPOTENCY_KEY_REUSE","").delay);
    assertNull(RowCsvTermGateway.failure(409,"SEMANTIC_ID_CONFLICT","").delay);
    assertNotNull(RowCsvTermGateway.failure(409,"PROPOSAL_RECONCILE_REQUIRED","").delay);
    assertNotNull(RowCsvTermGateway.failure(409,"SEM_REVIEW_BATCH_ALREADY_DECIDED","").delay);
  }
}
