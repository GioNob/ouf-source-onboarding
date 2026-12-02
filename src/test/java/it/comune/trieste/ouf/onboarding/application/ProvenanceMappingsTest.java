package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class ProvenanceMappingsTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Map<String,Object> SOURCE = Map.of("sourceKind","INTERNAL_MANAGED","acquisitionMode","MANAGED");

  @Test void onlyRowIsExecutable() {
    assertThatThrownBy(() -> ProvenanceMappings.decision(decision("fonte", "PROVENANCE",
        JSON.valueToTree(Map.of("type","SOURCE_URL","target","nome")))))
        .isInstanceOfSatisfying(DomainFailure.class, failure ->
            assertThat(failure.code()).isEqualTo("ONB_PROVENANCE_TARGET_UNSUPPORTED"));
  }

  @Test void exclusionRetainsEditorialIntentAndLegacyDecisionsOmitTheExtension() {
    var metadata = JSON.valueToTree(Map.of("type","SOURCE_URL","target","nome"));
    assertThat(ProvenanceMappings.decision(decision("fonte","EXCLUDE",metadata)))
        .isEqualTo(Map.of("type","SOURCE_URL","target","nome","reason","provenienza editoriale della fonte"));
    var legacy = decision("fonte","EXCLUDE",null);
    assertThat(ProvenanceMappings.decision(legacy)).isEmpty();
    assertThat(JSON.valueToTree(legacy).has("provenance")).isFalse();
    assertThat(ProvenanceMappings.validate(Map.of(), SOURCE)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings={"{}", "{\"type\":\"SOURCE_URL\"}", "{\"type\":\"UNKNOWN\",\"target\":\"ROW\"}",
      "{\"type\":\"SOURCE_URL\",\"target\":\"ROW\",\"value\":\"VALORE_GREZZO\"}"})
  void rejectsIncompleteOrUnknownProvenanceMetadata(String metadata) throws Exception {
    assertThatThrownBy(() -> ProvenanceMappings.decision(decision("fonte","PROVENANCE",JSON.readTree(metadata))))
        .isInstanceOfSatisfying(DomainFailure.class, failure -> {
          assertThat(failure.code()).isEqualTo("ONB_PROVENANCE_DECISION_INVALID");
          assertThat(failure.getMessage()).doesNotContain("VALORE_GREZZO");
          assertThat(failure.properties()).isEmpty();
        });
  }

  @Test void requiresMetadataAndRejectsADomainMappingOnTheSameDecision() {
    var metadata = JSON.valueToTree(Map.of("type","SOURCE_URL","target","ROW"));
    var mixed = new ManagedFileService.FieldDecision("fonte","PROVENANCE","OPEN","urn:fixture:property",
        null,null,null,null,null,metadata);
    for(var field : List.of(mixed, decision("fonte","PROVENANCE",null), decision("fonte","INCLUDE",metadata))) {
      assertThatThrownBy(() -> ProvenanceMappings.decision(field))
          .isInstanceOfSatisfying(DomainFailure.class, failure ->
              assertThat(failure.code()).isEqualTo("ONB_PROVENANCE_DECISION_INVALID"));
    }
  }

  @Test void enforcesTheSourceFieldLimit() {
    var metadata = JSON.valueToTree(Map.of("type","CONSULTED_ON","target","ROW"));
    String maxLength = "a".repeat(256);
    assertThat(ProvenanceMappings.decision(decision(maxLength,"PROVENANCE",metadata)))
        .containsEntry("sourceField",maxLength);
    assertThatThrownBy(() -> ProvenanceMappings.decision(decision(maxLength+"a","PROVENANCE",metadata)))
        .isInstanceOf(DomainFailure.class);
  }

  @Test void retainedConfigurationRequiresAProjectedFieldThatIsSeparateFromIdentityAndDomainMappings() {
    var config = configuration();
    assertThat(ProvenanceMappings.validate(config, SOURCE)).containsExactly("fonte");
    config.put("sourceObjectIdentityPolicy",Map.of("sourceFields",List.of("fonte")));
    assertThatThrownBy(() -> ProvenanceMappings.validate(config,SOURCE)).isInstanceOf(DomainFailure.class);
    config.remove("sourceObjectIdentityPolicy");
    config.put("semanticMapping",Map.of("sourceType",Map.of("typeCode","FILE"),
        "propertyMappings",List.of(Map.of("sourceField","fonte","targetPropertyIri","urn:fixture:property"))));
    assertThatThrownBy(() -> ProvenanceMappings.validate(config,SOURCE)).isInstanceOf(DomainFailure.class);
    config.put("semanticMapping",Map.of("sourceType",Map.of("typeCode","FILE"),
        "compositions",List.of(Map.of("kind","CONSTRUCTOR","constructorId","TEXT_JOIN_V1",
            "targetPropertyIri","urn:fixture:property","dataAccessLabel","OPEN",
            "inputs",List.of(Map.of("role","part","fieldName","fonte","reader","IDENTITY"),
                Map.of("role","part","fieldName","nome","reader","IDENTITY")),"params",Map.of("separator"," ")))));
    assertThatThrownBy(() -> ProvenanceMappings.validate(config,SOURCE)).isInstanceOfSatisfying(DomainFailure.class,
        failure -> assertThat(failure.code()).isEqualTo("ONB_PROVENANCE_DECISION_INVALID"));
    config.put("semanticMapping",Map.of("sourceType",Map.of("typeCode","FILE")));
    config.put("extractionProfile",Map.of("runtime",Map.of("recordModel","ONE_ROW_ONE_SOURCE_OBJECT"),
        "projection",Map.of("FILE",List.of("nome"))));
    assertThatThrownBy(() -> ProvenanceMappings.validate(config,SOURCE)).isInstanceOf(DomainFailure.class);
  }

  private static Map<String,Object> configuration() {
    var config = new LinkedHashMap<String,Object>();
    config.put("provenanceMappings",List.of(Map.of("sourceField","fonte","type","SOURCE_URL",
        "target","ROW","dataAccessLabel","OPEN")));
    config.put("semanticMapping",Map.of("sourceType",Map.of("typeCode","FILE")));
    config.put("extractionProfile",Map.of("runtime",Map.of("recordModel","ONE_ROW_ONE_SOURCE_OBJECT"),
        "projection",Map.of("FILE",List.of("nome","fonte"))));
    return config;
  }

  private static ManagedFileService.FieldDecision decision(String field, String decision, JsonNode metadata) {
    return new ManagedFileService.FieldDecision(field,decision,"OPEN",null,null,null,null,null,null,metadata);
  }
}
