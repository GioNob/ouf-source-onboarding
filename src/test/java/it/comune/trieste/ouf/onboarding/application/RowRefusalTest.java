package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RowRefusalTest {
  @Test void onlyKnownCorrectionsSurviveTheChatBoundary() {
    for (var reason:RowCsvCorrection.values()) {
      assertThat(RowCsvCorrection.fromStored(reason.message)).isSameAs(reason);
      assertThat(blocked(RowCsvCorrection.REQUIRED,reason.message)).isEqualTo(reason.message);
    }
    assertThat(blocked(RowCsvCorrection.REQUIRED,RowCsvCorrection.CATALOG.message+" private-cell"))
        .isEqualTo(RowCsvCorrection.UNKNOWN.message);
    assertThat(blocked("GROUP_REASON","private-cell")).isEqualTo(RowRefusal.instruction("GROUP_REASON"));
    assertThat(blocked("UNKNOWN","private-cell")).doesNotContain("private-cell");
  }

  private static String blocked(String code,String text) {
    var next=SourceApiNext.blocked(code,"AGENT",List.of(),text);
    var wire=CodelistChatProjection.workflow(Map.of("message","private-cell","next",next));
    assertThat(wire.toString()).doesNotContain("private-cell");
    return wire.requiredAt("/next/userMessage").asText();
  }

  private static final String STALE_PROOF="SEM_ASSESS_BINDING_STALE";

  private static RowRefusal.Verdict answer(int status,String code) {
    return RowRefusal.of(new SourceApiFetchPort.Failure(status==409?"SOURCE_REQUEST_REJECTED":"SOURCE_REQUEST_INVALID",
        null,code,null,null,status),false);
  }

  // The closed set that Semantic sends when the content of a proposal is wrong.
  @ParameterizedTest @ValueSource(strings={"GROUP_REASON","GROUP_CONDITION","NO_RECORD_GROUP","DUPLICATE_DEFAULT","RECORD_KEY",
      "RECORD_GROUP_REF","RECORD_REFERENCE_UNRESOLVED","KEY_SCOPE","KEY_UNIQUENESS_OR_MINIMALITY","CSV_LOCAL_KEY_INVALID","CSV_LOCAL_KEY_USAGE",
      "CSV_RECORD_PROPERTY_REQUIRED","NODE_KEY","NODE_SCOPE","NODE_PORTION","NODE_CYCLE","UNKNOWN_PARENT","ROOT_SHADOW",
      "LEAF_COVERAGE","INPUT_DEPENDENCY","EXCLUDED_DEPENDENCY","EXCLUDED_CONDITION","TRANSFORM_TYPE","LIST_TYPE","LIST_TARGET",
      "LIST_DEPENDENCY","PAIR_FIELD","CODELIST_COVERAGE","CODELIST_PERIOD","ROW_SIZE"})
  void theContentOfTheProposalIsCorrected(String code) {
    assertThat(answer(400,code)).isEqualTo(new RowRefusal.Verdict(RowRefusal.Outcome.CORRECT,code));
    assertThat(RowRefusal.message(code)).contains("conservati","correggere").hasSizeLessThanOrEqualTo(400);
    assertThat(RowRefusal.instruction(code)).isEqualTo(RowRefusal.message(code));
  }

  @Test void aProofOutOfDateIsNeitherAWaitNorACorrection() {
    assertThat(answer(409,STALE_PROOF)).isEqualTo(new RowRefusal.Verdict(RowRefusal.Outcome.REVERIFY,STALE_PROOF));
    assertThat(RowRefusal.message(STALE_PROOF)).contains("conservati").doesNotContain("correggere","semantic.",STALE_PROOF)
        .hasSizeLessThanOrEqualTo(400);
    assertThat(RowRefusal.instruction(STALE_PROOF)).contains("semantic.discovery.assess","nuova revisione")
        .doesNotContain("correggere").hasSizeLessThanOrEqualTo(400);
  }

  @Test void withoutAKnownCodeTheVerificationWaits() {
    for (var other:List.of(answer(400,null),answer(409,null),answer(409,"ROW_CONTRACT"),
        RowRefusal.of(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null,STALE_PROOF,null,null,503),false)))
      assertThat(other.outcome()).isEqualTo(RowRefusal.Outcome.WAIT);
    assertThat(RowRefusal.of(new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null,STALE_PROOF,null,null,409),true).outcome())
        .isEqualTo(RowRefusal.Outcome.CLOSED);
  }
}
