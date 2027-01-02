package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class RowCsvTermGatewayTest {
  @Test void ownerCodesAndSafeDetails() {
    for(var code:java.util.List.of("SEM_REVIEW_BATCH_CHANGED","SEM_REVIEW_BATCH_ITEMS_NOT_READY",
        "SEM_REVIEW_BATCH_ALREADY_RESUBMITTED","SEM_REVIEW_BATCH_NOT_COLLECTING","DRAFT_VERSION_CONFLICT",
        "CURRENT_GREEN_VALIDATION_REQUIRED","APPROVAL_CHALLENGE_NOT_OPEN")) {
      var failure=RowCsvTermGateway.failure(409,code,"18");
      assertEquals(code,failure.reason);
      assertEquals(18,failure.delay.toSeconds());
    }
    assertEquals("CSV_TERM_VALUES_INCOMPLETE",RowCsvTermGateway.failure(422,"SEM_REVIEW_BATCH_ENUM_INCOMPLETE","").reason);
    assertEquals("CSV_TERM_DUPLICATE",RowCsvTermGateway.failure(409,"SEMANTIC_ID_CONFLICT","").reason);
    var problem=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("detail","secret")
        .put("successorBatchId",java.util.UUID.randomUUID().toString()).put("versionChanged","secret");
    problem.putArray("extraItems").addObject().put("revisionId","secret");
    var safe=RowCsvTermGateway.details(problem);
    assertEquals(problem.get("successorBatchId"),safe.get("successorBatchId"));
    assertFalse(safe.toString().contains("secret"));
  }

  @Test void onlyExplicitOutagesRetry() {
    for(int status:new int[]{408,425,429,500,502,503,504})
      assertEquals(120,RowCsvTermGateway.failure(status,"","120").delay.toSeconds());
    for(int status:new int[]{400,401,403,404,409,412,422})
      assertNull(RowCsvTermGateway.failure(status,"","").delay);
    for(int status=500;status<600;status++) for(String code:new String[]{"","INVALID","MISMATCH","INTEGRITY"}) {
      var failure=RowCsvTermGateway.failure(status,code,"108000");
      assertEquals("WAITING",failure.reason,status+" "+code);
      assertEquals(108000,failure.delay.toSeconds());
    }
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
