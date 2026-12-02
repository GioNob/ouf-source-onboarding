package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.ConfigurationValidator;
import it.comune.trieste.ouf.onboarding.application.SourceApiCompilation;
import java.util.*;
import org.junit.jupiter.api.Test;

/** ouf.source-api.v1 §5: the COLLECTION compilation and the closed validator rule, without a database. */
class SourceApiCompilationTest {
  static final ObjectMapper JSON = new ObjectMapper();

  /** A reviewed configuration as the draft path produces it, before the API parts are compiled. */
  static Map<String,Object> reviewedConfiguration(String sourceId) {
    var out = new LinkedHashMap<String,Object>();
    out.put("syncProfile", new LinkedHashMap<>(Map.of("bootstrap","FULL_SNAPSHOT","incremental","NONE")));
    var extraction = new LinkedHashMap<String,Object>();
    extraction.put("profileId", "ep-api"); extraction.put("version", "1"); extraction.put("sourceId", sourceId);
    extraction.put("selection", Map.of()); extraction.put("projection", Map.of("EDICOLA", List.of("id","cap")));
    extraction.put("sync", Map.of());
    extraction.put("runtime", new LinkedHashMap<>(Map.of("credentialRef","secret://must-not-survive")));
    out.put("extractionProfile", extraction);
    out.put("semanticMapping", Map.of("mappingId","sm-api","sourceType",Map.of("sourceId",sourceId,"typeCode","EDICOLA"),
        "targetClasses",List.of(Map.of("ontologyId","core","ontologyVersion","1","classIri","https://example.org/Edicola")),"semanticRefs",List.of("core@1")));
    out.put("sourceObjectIdentityPolicy", Map.of("sourceFields", List.of("id")));
    out.put("changeRepresentationProfile", Map.of("mode", "FULL_SNAPSHOT"));
    out.put("bundle", new LinkedHashMap<>(Map.of("bundleId","bundle-api","bundleVersion","1.0.0","environment","test",
        "source",Map.of("sourceId",sourceId,"sourceKind","EXTERNAL_API","acquisitionMode","PULL"),"createdFromOnboardingVersion","pending",
        "effectiveFrom","2026-01-01T00:00:00Z","checksum","sha256:pending","status","APPROVED")));
    return out;
  }

  static Map<String,Object> snapshot(String mode, String bootstrap) {
    var extraction = new LinkedHashMap<String,Object>();
    extraction.put("mode", mode); extraction.put("pageSize", 100); extraction.put("pollInterval", "PT1M");
    extraction.put("lookback", "WATERMARK".equals(mode) ? "PT11M" : null); extraction.put("clockMargin", "PT1M");
    extraction.put("revisionFrom", "REVISION"); extraction.put("maxInFlightPages", 4); extraction.put("massDeletionGuard", 20);
    extraction.put("reconcileEvery", null); extraction.put("deletions", "EXPLICIT"); extraction.put("bootstrap", bootstrap);
    var entry = new LinkedHashMap<String,Object>();
    entry.put("deltaModes", List.of("CURSOR","WATERMARK","SNAPSHOT")); entry.put("retention", "P7D");
    entry.put("maxLateness", "PT10M"); entry.put("retainedFrom", null);
    var read = Map.<String,Object>of("api", Map.of("collection","edicole","schemaVersion","v1","fieldsSha256","f".repeat(64),
        "deltaMode",mode,"pageSize",100));
    var out = new LinkedHashMap<String,Object>();
    out.put("profile_id", UUID.fromString("00000000-0000-4000-8000-0000000000a1"));
    out.put("profile_version", 1); out.put("source_id", "api-lab-mock-edicole"); out.put("binding_ref", "gateway://sources/lab-mock");
    out.put("collection", "edicole"); out.put("schema_version", "v1"); out.put("fields_sha256", "f".repeat(64)); out.put("epoch", "e1");
    out.put("schema_hash", "sha256:" + "b".repeat(64)); out.put("status", "READY"); out.put("extraction", extraction);
    out.put("readiness", Map.of("status","READY","recoveryWindow","P7D","findings",List.of()));
    out.put("unit_profile", Map.of("unitName","Edicole","columnCount",3,"readParameters",read));
    out.put("source_schema", Map.of("entry", entry));
    return out;
  }

  static Map<String,Object> copy(Map<String,Object> value) {
    return JSON.convertValue(value, new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {});
  }

  static List<String> errors(Map<String,Object> configuration) {
    return new ConfigurationValidator().validate("api-lab-mock-edicole", configuration).findings().stream()
        .filter(f -> f.severity().equals("ERROR")).map(f -> f.code() + " " + f.path()).toList();
  }

  @Test void everyModeCompilesToAnAcceptedBundleWithoutCredential() throws Exception {
    for (var mode : List.of("CURSOR","WATERMARK","SNAPSHOT")) {
      var compiled = SourceApiCompilation.compile(reviewedConfiguration("api-lab-mock-edicole"), snapshot(mode, "SNAPSHOT"),
          SourceApiCompilation.Policy.defaults("Europe/Rome"));
      assertThat(errors(compiled)).as(mode).isEmpty();
      @SuppressWarnings("unchecked") var sync = (Map<String,Object>)compiled.get("syncProfile");
      assertThat(sync).containsEntry("bootstrap", "FULL_SNAPSHOT").containsEntry("pageSize", 100).containsEntry("retryBackoffSeconds", 5)
          .containsKey("operationalPolicy");
      assertThat(sync.get("incremental")).isEqualTo(Map.of("CURSOR","CHANGE_TOKEN","WATERMARK","LAST_MODIFIED","SNAPSHOT","SNAPSHOT_DIFF").get(mode));
      String text = JSON.writeValueAsString(compiled);
      assertThat(text).doesNotContain("secret://").doesNotContain("credentialRef");
      assertThat(text).contains("\"acquisitionMode\":\"VERTICAL_SOURCE_V1\"", "\"adapterId\":\"vertical-source-v1\"", "adapter://vertical-source/1");
    }
  }

  @Test void cursorFromStartIsEncodedOnlyInTheExtractionSync() {
    var compiled = SourceApiCompilation.compile(reviewedConfiguration("api-lab-mock-edicole"), snapshot("CURSOR", "CURSOR_FROM_START"),
        SourceApiCompilation.Policy.defaults("Europe/Rome"));
    assertThat(errors(compiled)).isEmpty();
    @SuppressWarnings("unchecked") var extraction = (Map<String,Object>)compiled.get("extractionProfile");
    assertThat((Map<String,Object>)extraction.get("sync")).containsEntry("bootstrap", "CURSOR_FROM_START").containsEntry("retainedFrom", null);
    assertThat(((Map<?,?>)compiled.get("syncProfile")).get("bootstrap")).isEqualTo("FULL_SNAPSHOT");
  }

  @Test @SuppressWarnings("unchecked") void validatorRejectsPartialOrInconsistentCollectionBundles() {
    var compiled = SourceApiCompilation.compile(reviewedConfiguration("api-lab-mock-edicole"), snapshot("CURSOR", "SNAPSHOT"),
        SourceApiCompilation.Policy.defaults("Europe/Rome"));
    var withCredential = copy(compiled);
    ((Map<String,Object>)((Map<String,Object>)withCredential.get("extractionProfile")).get("runtime")).put("credentialRef", "secret://x");
    assertThat(errors(withCredential)).anyMatch(e -> e.startsWith("ONB_API_BUNDLE_INVALID /extractionProfile/runtime/credentialRef"));
    var wrongAdapter = copy(compiled);
    ((Map<String,Object>)((Map<String,Object>)((Map<String,Object>)wrongAdapter.get("extractionProfile")).get("runtime")).get("execution")).put("adapterId", "gateway-rest-json-v1");
    assertThat(errors(wrongAdapter)).anyMatch(e -> e.startsWith("ONB_API_BUNDLE_INVALID"));
    var pageDrift = copy(compiled);
    ((Map<String,Object>)pageDrift.get("syncProfile")).put("pageSize", 50);
    assertThat(errors(pageDrift)).anyMatch(e -> e.startsWith("ONB_API_BUNDLE_INVALID /extractionProfile/sync"));
    var missing = copy(compiled);
    ((Map<String,Object>)((Map<String,Object>)missing.get("extractionProfile")).get("sync")).remove("massDeletionGuard");
    assertThat(errors(missing)).anyMatch(e -> e.equals("ONB_API_BUNDLE_INVALID /extractionProfile/sync/massDeletionGuard"));
    var badBinding = copy(compiled);
    ((Map<String,Object>)badBinding.get("bundle")).put("bindingRef", "https://example.invalid/items");
    assertThat(errors(badBinding)).anyMatch(e -> e.startsWith("ONB_API_BUNDLE_INVALID /bundle/bindingRef"));
  }

  @Test void rejectedSnapshotNeverCompiles() {
    var rejected = snapshot("CURSOR", "SNAPSHOT");
    rejected.put("status", "REJECTED");
    assertThatThrownBy(() -> SourceApiCompilation.compile(reviewedConfiguration("api-lab-mock-edicole"), rejected,
        SourceApiCompilation.Policy.defaults("Europe/Rome"))).hasMessage("ONB_UNIT_REJECTED");
  }

  @Test void thsCardIsItalianCompleteAndNeverShowsTheOrigin() throws Exception {
    var card = SourceApiCompilation.reviewCard(snapshot("WATERMARK", "SNAPSHOT"));
    assertThat(card).extracting(r -> r.get("label")).contains("Collegamento", "Collezione", "Schema approvato", "Modalità", "Pagina", "Frequenza",
        "Margine di rilettura", "Margine d'orologio", "Ordine delle revisioni", "Pagine in volo", "Protezione dalle cancellazioni di massa",
        "Riconciliazione periodica", "Primo caricamento", "Cancellazioni", "Finestra di recupero", "Cambio di schema");
    assertThat(card).allSatisfy(r -> assertThat(r.get("explanation")).isNotBlank());
    String text = JSON.writeValueAsString(card);
    assertThat(text).contains("PT11M", "P7D", "il consumo si ferma").doesNotContain("http://").doesNotContain("https://").doesNotContain("secret://");
  }
}
