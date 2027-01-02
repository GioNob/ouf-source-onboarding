package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Only a completed positive risk check may transition to NEEDS_MEANING or ALLOWED. */
record CsvDiscoveryClassification(State state,String reason,String version,CsvDiscoveryLexicon.Entry entry,String field) {
  enum State { PENDING, DENIED_PERSONAL, DENIED_RESTRICTED, NEEDS_MEANING, ALLOWED }

  static CsvDiscoveryClassification pending() {
    return new CsvDiscoveryClassification(State.PENDING,"PROFILE_CLASSIFICATION_PENDING",null,null,null);
  }
  static CsvDiscoveryClassification denied(String reason) {
    return new CsvDiscoveryClassification("PERSONAL_DATA_RISK".equals(reason)?State.DENIED_PERSONAL:State.DENIED_RESTRICTED,
        reason,null,null,null);
  }
  static CsvDiscoveryClassification positive(String version,CsvDiscoveryLexicon.Entry entry,String field) {
    return entry==null ? new CsvDiscoveryClassification(State.NEEDS_MEANING,"NO_APPROVED_MEANING",version,null,null)
        :new CsvDiscoveryClassification(State.ALLOWED,null,version,entry,field);
  }

  ObjectNode response() {
    var out=JSON.createObjectNode().put("contract",CsvDiscoveryEvidence.CONTRACT);
    return switch(state) {
      case PENDING -> out.put("state","WAIT_CLASSIFICATION").put("reasonCode",reason).put("retryAfterSeconds",15);
      case NEEDS_MEANING -> out.put("state","WAIT_HUMAN").put("reasonCode",reason);
      case DENIED_PERSONAL,DENIED_RESTRICTED -> out.put("state","LOCAL_ONLY").put("reasonCode",reason);
      case ALLOWED -> throw new IllegalStateException("DISCOVERY_EVIDENCE_REQUIRED");
    };
  }
}
