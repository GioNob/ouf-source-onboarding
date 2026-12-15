package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AnalysisMandateWireTest {
  private final ObjectMapper json=new ObjectMapper();

  @Test void v3PreservesConsentWithoutChangingLegacyProofBytes() throws Exception {
    String legacy = "{\"actorType\":\"HUMAN\",\"mode\":\"BATCH_V1\",\"phase\":\"FIRST_ROUND\","
        + "\"authenticatedAtMs\":1,\"observedAtMs\":2,\"validUntilMs\":3}";
    assertThat(json.writeValueAsString(json.readValue(legacy, Proof.class))).isEqualTo(legacy);
    String current = legacy.substring(0, legacy.length()-1) + ",\"acr\":\"mfa\",\"amr\":[\"otp\",\"pwd\"]}";
    assertThat(json.writeValueAsString(json.readValue(current, Proof.class))).isEqualTo(current);
  }

  @Test void gatewayViewAndAdmissionDistinguishHistoricalMandates() throws Exception {
    var wire=json.createObjectNode().put("mandateRef",UUID.randomUUID().toString()).put("generation",1)
        .put("version",1).put("state","ACTIVE").put("analysisId","a".repeat(64)).put("expiresAtMs",1234);
    for (boolean table:new boolean[]{false,true}) {
      if (table) wire.put("tableDiscoveryVersion",1);
      var view=json.treeToValue(wire,View.class);
      assertThat(json.readTree(json.writeValueAsBytes(view))).isEqualTo(wire);
      var admission=json.readTree(json.writeValueAsBytes(new Admission(view,null)));
      assertThat(admission.get("tableDiscoveryVersion")).isEqualTo(wire.get("tableDiscoveryVersion"));
    }
  }

  @Test void expireAcceptsOnlyTheTableDiscriminantForCsv() throws Exception {
    var body=json.createObjectNode().put("mandateRef",UUID.randomUUID().toString()).put("generation",1)
        .put("expectedVersion",1).put("analysisId","a".repeat(64)).put("reason","CLOSED")
        .put("correlationId",UUID.randomUUID().toString()).put("tableDiscoveryVersion",1);
    json.treeToValue(body,Expire.class).validate();
    assertThatThrownBy(()->json.treeToValue(body.put("tableDiscoveryVersion",2),Expire.class).validate())
        .isInstanceOf(Failure.class);
    body.put("tableDiscoveryVersion",1).put("discoveryKind","API_SCHEMA").put("discoveryVersion",1);
    assertThatThrownBy(()->json.treeToValue(body,Expire.class).validate()).isInstanceOf(Failure.class);
  }
}
