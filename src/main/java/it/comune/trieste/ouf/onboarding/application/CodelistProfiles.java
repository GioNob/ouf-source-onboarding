package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** A selected profile is a pin, never a list of fallback choices. */
final class CodelistProfiles {
  static final String V2="ouf.codelist.v2";
  enum Stage { PIN, VERIFY, CHECK, INSTALL, GRANT }

  static void requireVersion(JsonNode message,String selected) {
    require(message!=null && message.isObject(),"ROW_COMPATIBILITY");
    var extensions=message.path("extensions");
    for (var profile:extensions)
      if (profile.asText().startsWith("ouf.codelist."))
        require(selected.equals(profile.asText()),"CODELIST_VERSION_UNSUPPORTED");
    require(JSON.createArrayNode().add(selected).equals(extensions),"ROW_COMPATIBILITY");
  }

  static void negotiate(Stage stage,JsonNode message,String pinned,boolean supportsV2) {
    require(CodelistPractice.PROFILE.equals(pinned) || (supportsV2 && V2.equals(pinned)),
        "CODELIST_VERSION_UNSUPPORTED");
    requireVersion(message,pinned);
    RowSchema.CodesV2.V2.part("negotiation",message);
    require(stage.name().equals(message.path("stage").asText()),"CODELIST_STAGE_MISMATCH");
  }

  // Existing CHECK and INSTALL envelopes stay byte-for-byte v1.
  static void checkCandidate(JsonNode candidate,boolean install) {
    boolean extended=CodelistPractice.present(candidate.path("mapping"));
    for (var leaf:candidate.at("/evidence/model/plan/leaves")) CodelistPractice.requireLegacy(leaf.path("codelist"));
    for (String part:List.of("publication","evidence")) {
      var document=candidate.path(part);
      if (extended || document.has("extensions")) CodelistPractice.requireProfile(document);
      require(extended==document.has("extensions"),"ROW_COMPATIBILITY");
    }
    if (install) {
      var proofs=candidate.at("/evidence/attestations");
      if (extended) require(proofs.isArray() && proofs.size()==2,"ROW_COMPATIBILITY");
      for (var proof:proofs) {
        if (extended || proof.has("extensions")) CodelistPractice.requireProfile(proof);
        require(extended==proof.has("extensions"),"ROW_COMPATIBILITY");
      }
    }
  }
}
