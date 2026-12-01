package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.springframework.http.HttpStatus;
import static it.comune.trieste.ouf.onboarding.application.ManagedReviewSnapshot.*;

final class ProvenanceMappings {
  static final String KEY = "provenanceMappings";
  static final String EDITORIAL_REASON = "provenienza editoriale della fonte";
  private static final Set<String> TYPES = Set.of("SOURCE_URL", "CONSULTED_ON");
  private static final Set<String> LABELS = Set.of("OPEN", "ANONYMOUS", "PERSONAL", "SENSITIVE", "RESTRICTED");
  private static final String INVALID = "ONB_PROVENANCE_DECISION_INVALID";

  private ProvenanceMappings() {}

  static Map<String, Object> decision(ManagedFileService.FieldDecision field) {
    boolean active = "PROVENANCE".equals(field.extractionDecision());
    if (!active && field.provenance() == null) return Map.of();
    JsonNode metadata = field.provenance();
    if ((!active && !"EXCLUDE".equals(field.extractionDecision())) || !validField(field.fieldName())
        || metadata == null || !metadata.isObject() || metadata.size() != 2
        || !metadata.path("type").isTextual() || !TYPES.contains(metadata.path("type").asText())
        || !metadata.path("target").isTextual() || !validField(metadata.path("target").asText())
        || field.targetPropertyIri() != null || field.transform() != null || field.transformParams() != null
        || field.vocabularyId() != null || field.vocabularyVersion() != null || field.valueMapRef() != null) {
      throw invalid("Specificare il tipo e il bersaglio della provenienza editoriale senza un mapping di dominio.");
    }
    String type = metadata.path("type").asText();
    String target = metadata.path("target").asText();
    if (!active) return Map.of("type", type, "target", target, "reason", EDITORIAL_REASON);
    requireRow(target);
    return Map.of("sourceField", field.fieldName(), "type", type, "target", target,
        "dataAccessLabel", field.dataAccessLabel());
  }

  static Set<String> validate(Map<?, ?> configuration, Map<?, ?> source) {
    if (!configuration.containsKey(KEY)) return Set.of();
    if ("EXTERNAL_API".equals(source.get("sourceKind")) && "PULL".equals(source.get("acquisitionMode"))
        && "COLLECTION".equals(child(child(configuration, "semanticMapping"), "sourceType").get("typeCode"))
        && configuration.get(KEY) instanceof Map<?, ?>) {
      SourceApiSchemaComparison.requireProvenanceAccessLabels(configuration);
      return Set.of();
    }
    if (!(configuration.get(KEY) instanceof List<?> rules) || rules.isEmpty()) {
      throw invalid("Specificare almeno una regola di provenienza.");
    }
    var extraction = child(configuration, "extractionProfile");
    var semantic = child(configuration, "semanticMapping");
    var runtime = child(extraction, "runtime");
    if (!"INTERNAL_MANAGED".equals(source.get("sourceKind")) || !"MANAGED".equals(source.get("acquisitionMode"))
        || !"FILE".equals(child(semantic, "sourceType").get("typeCode"))
        || !"ONE_ROW_ONE_SOURCE_OBJECT".equals(runtime.get("recordModel"))) {
      throw invalid("La provenienza ROW richiede una fonte gestita con un oggetto per riga.");
    }
    var projected = list(child(extraction, "projection").get("FILE"));
    var fields = new LinkedHashSet<String>();
    var types = new HashSet<String>();
    for (var raw : rules) {
      var rule = object(raw);
      if (!rule.keySet().equals(Set.of("sourceField", "type", "target", "dataAccessLabel"))
          || !(rule.get("sourceField") instanceof String field) || !validField(field)
          || !(rule.get("type") instanceof String type) || !TYPES.contains(type)
          || !(rule.get("dataAccessLabel") instanceof String label) || !LABELS.contains(label)) {
        throw invalid("La regola di provenienza deve indicare colonna sorgente, tipo, bersaglio ed etichetta di accesso.");
      }
      requireRow(rule.get("target"));
      if (!types.add(type)) {
        throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY, "ONB_PROVENANCE_DUPLICATE_TYPE",
            "È ammessa una sola regola di provenienza ROW per tipo.");
      }
      if (!fields.add(field) || Collections.frequency(projected, field) != 1) {
        throw invalid("La colonna di provenienza deve comparire una sola volta nella proiezione di lettura.");
      }
    }
    if (list(child(configuration, "sourceObjectIdentityPolicy").get("sourceFields")).stream().anyMatch(fields::contains)
        || List.of("propertyMappings", "vocabularyMappings").stream().flatMap(key -> list(semantic.get(key)).stream())
            .map(ManagedReviewSnapshot::object).anyMatch(mapping -> fields.contains(mapping.get("sourceField")))) {
      throw invalid("Una colonna di provenienza non può alimentare l’identità o un mapping di dominio.");
    }
    if (semantic.containsKey("compositions")) {
      var inputs = new HashMap<String, String>();
      for (var field : projected) if (field instanceof String name) inputs.put(name, null);
      var compositions = new ValueCompositions(semantic.get("compositions"), inputs, null);
      if (!Collections.disjoint(fields, compositions.used)) {
        throw invalid("Una colonna di provenienza non può alimentare una composizione di dominio.");
      }
    }
    return fields;
  }

  private static boolean validField(String field) {
    return field != null && !field.isBlank() && field.codePointCount(0, field.length()) <= 256
        && field.codePoints().noneMatch(Character::isISOControl);
  }

  private static void requireRow(Object target) {
    if (!"ROW".equals(target)) {
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY, "ONB_PROVENANCE_TARGET_UNSUPPORTED",
          "Il bersaglio della provenienza deve essere ROW.");
    }
  }

  private static DomainFailure invalid(String message) {
    return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY, INVALID, message);
  }
}
