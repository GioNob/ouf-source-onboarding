package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** Every code of ouf.source-api.v1 §4 with a positive and a negative case; §11 defaults and limits. */
class SourceApiReadinessTest {
  static final ObjectMapper JSON = new ObjectMapper();
  static final CanonicalHash HASHES = new CanonicalHash(JSON);

  static SourceApiSchema.Entry entry(List<String> modes, String defaultMode, String deletions, String lateness,
      String retention, boolean retainedDeclared, String retainedFrom, String epoch) {
    return new SourceApiSchema.Entry("edicole", "Edicole", "v1", "f".repeat(64), modes, defaultMode, deletions, lateness,
        retention, retainedDeclared, retainedFrom, epoch, Map.of());
  }

  static SourceApiSchema.Entry mock() {
    return entry(List.of("CURSOR","WATERMARK","SNAPSHOT"), "CURSOR", "EXPLICIT", "PT10M", "P7D", true, "2026-11-17T22:00:00Z", "e1");
  }

  static SourceApiSchema.Schema schema(List<SourceApiSchema.Field> fields, List<String> key, Map<String,Object> geometry) {
    return new SourceApiSchema.Schema("edicole", "v1", "f".repeat(64), fields, key, geometry, Map.of());
  }

  static SourceApiSchema.Schema valid() {
    return schema(List.of(new SourceApiSchema.Field("id","string",false,"Id"), new SourceApiSchema.Field("cap","string",false,"CAP"),
        new SourceApiSchema.Field("geometria","geometry",false,"Posizione")), List.of("id"),
        Map.of("field","geometria","type","Point","crs","EPSG:4326"));
  }

  static Map<String,Object> extraction(String json, SourceApiSchema.Entry entry) throws Exception {
    return SourceApiReadiness.normalize(json == null ? null : JSON.readTree(json), entry);
  }

  private static SourceApiReadiness.Result evaluate(SourceApiSchema.Entry e,SourceApiSchema.Schema s,Map<String,Object> x,
      boolean bound,boolean taken) {
    return SourceApiReadiness.evaluate(e,s,x,bound,taken,Set.of("RESUME","EXPLICIT_DELETES"));
  }

  @Test void snapshotRequiresVerifiedResumeAndExplicitTombstones() throws Exception {
    for(String proof:List.of("RESUME","EXPLICIT_DELETES")) {
      var outcome=SourceApiReadiness.evaluate(mock(),valid(),extraction(null,mock()),false,false,Set.of(proof));
      assertThat(codes(outcome)).contains("ERROR:ONB_API_GUARANTEE_UNDECLARED");
    }
  }

  static Set<String> codes(SourceApiReadiness.Result result) {
    var out = new HashSet<String>();
    result.findings().forEach(f -> out.add(f.severity() + ":" + f.code()));
    return out;
  }

  @Test void defaultsFollowDeltaPositionSection11() throws Exception {
    var x = extraction(null, mock());
    assertThat(x).containsExactly(Map.entry("mode","CURSOR"), Map.entry("pageSize",100), Map.entry("pollInterval","PT1M"),
        entry("lookback", null), Map.entry("clockMargin","PT1M"), Map.entry("revisionFrom","REVISION"),
        Map.entry("maxInFlightPages",4), Map.entry("massDeletionGuard",20), entry("reconcileEvery", null));
    var r = evaluate(mock(), valid(), x, false, false);
    assertThat(r.status()).isEqualTo("READY");
    assertThat(r.findings()).isEmpty();
    assertThat(r.bootstrap()).isEqualTo("SNAPSHOT");
    assertThat(r.recoveryWindow()).isEqualTo("P7D");
  }

  static Map.Entry<String,Object> entry(String key, Object value) { return new AbstractMap.SimpleEntry<>(key, value); }

  @Test void watermarkDefaultLookbackIsLatenessPlusMargin() throws Exception {
    var x = extraction("{\"mode\":\"WATERMARK\"}", mock());
    assertThat(x.get("lookback")).isEqualTo("PT11M");
    assertThat(evaluate(mock(), valid(), x, false, false).ready()).isTrue();
  }

  @Test void wrongJsonTypesAndUnknownKeysAreBadArguments() {
    assertThatThrownBy(() -> extraction("{\"pageSize\":\"100\"}", mock())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> extraction("{\"cursor\":\"x\"}", mock())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> extraction("[]", mock())).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"pageSize\":0}", "{\"pageSize\":1001}", "{\"pollInterval\":\"PT30S\"}", "{\"pollInterval\":\"P32D\"}",
      "{\"clockMargin\":\"PT11M\"}", "{\"maxInFlightPages\":0}", "{\"maxInFlightPages\":17}", "{\"massDeletionGuard\":0}",
      "{\"massDeletionGuard\":101}", "{\"revisionFrom\":\"SEQUENCE\"}", "{\"reconcileEvery\":\"PT0S\"}"})
  void extractionLimitsReject(String requested) throws Exception {
    var r = evaluate(mock(), valid(), extraction(requested, mock()), false, false);
    assertThat(codes(r)).contains("ERROR:ONB_API_EXTRACTION_INVALID");
    assertThat(r.scope()).isEqualTo("EXTRACTION");
    var corrected = SourceApiReadiness.correct(extraction(requested, mock()), mock());
    assertThat(corrected).isNotNull();
    assertThat(evaluate(mock(), valid(), corrected, false, false).ready()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"pageSize\":1}", "{\"pageSize\":1000}", "{\"pollInterval\":\"P2D\"}", "{\"clockMargin\":\"PT0S\"}",
      "{\"maxInFlightPages\":16}", "{\"massDeletionGuard\":100}", "{\"revisionFrom\":\"CHANGED_AT\"}", "{\"reconcileEvery\":\"P1D\"}"})
  void extractionLimitsAccept(String requested) throws Exception {
    assertThat(evaluate(mock(), valid(), extraction(requested, mock()), false, false).findings()).isEmpty();
  }

  @Test void keyMustBeExactlyANonNullableStringId() throws Exception {
    var x = extraction(null, mock());
    var nullableId = schema(List.of(new SourceApiSchema.Field("id","string",true,"Id")), List.of("id"), null);
    var otherKey = schema(List.of(new SourceApiSchema.Field("id","string",false,"Id")), List.of("id","cap"), null);
    var integerId = schema(List.of(new SourceApiSchema.Field("id","integer",false,"Id")), List.of("id"), null);
    for (var s : List.of(nullableId, otherKey, integerId))
      assertThat(codes(evaluate(mock(), s, x, false, false))).contains("ERROR:ONB_API_KEY_UNSUPPORTED");
    var ok = schema(List.of(new SourceApiSchema.Field("id","string",false,"Id")), List.of("id"), null);
    assertThat(evaluate(mock(), ok, x, false, false).ready()).isTrue();
  }

  @Test void onlySevenNativeTypesAndGeometryNeedsEpsg() throws Exception {
    var x = extraction(null, mock());
    var concept = schema(List.of(new SourceApiSchema.Field("id","string",false,"Id"), new SourceApiSchema.Field("c","concept",false,"C")), List.of("id"), null);
    var noCrs = schema(List.of(new SourceApiSchema.Field("id","string",false,"Id"), new SourceApiSchema.Field("g","geometry",false,"G")),
        List.of("id"), Map.of("field","g","type","Point"));
    var fields = new ArrayList<SourceApiSchema.Field>();
    fields.add(new SourceApiSchema.Field("id","string",false,"Id"));
    for (int i = 0; i < 1024; i++) fields.add(new SourceApiSchema.Field("f" + i, "integer", true, ""));
    var wide = schema(fields, List.of("id"), null);
    for (var s : List.of(concept, noCrs, wide))
      assertThat(codes(evaluate(mock(), s, x, false, false))).contains("ERROR:ONB_API_FIELD_TYPE_UNSUPPORTED");
    var allTypes = schema(List.of(new SourceApiSchema.Field("id","string",false,""), new SourceApiSchema.Field("a","integer",true,""),
        new SourceApiSchema.Field("b","decimal",true,""), new SourceApiSchema.Field("c","boolean",true,""), new SourceApiSchema.Field("d","date",true,""),
        new SourceApiSchema.Field("e","datetime",true,""), new SourceApiSchema.Field("g","geometry",true,"")), List.of("id"),
        Map.of("field","g","type","Polygon","crs","EPSG:3004"));
    assertThat(evaluate(mock(), allTypes, x, false, false).ready()).isTrue();
  }

  @Test void modeMustBeOffered() throws Exception {
    var cursorOnly = entry(List.of("CURSOR","SNAPSHOT"), "CURSOR", "EXPLICIT", "PT10M", "P7D", true, null, "e1");
    var r = evaluate(cursorOnly, valid(), extraction("{\"mode\":\"WATERMARK\"}", cursorOnly), false, false);
    assertThat(codes(r)).contains("ERROR:ONB_API_MODE_NOT_OFFERED");
    assertThat(r.scope()).isEqualTo("EXTRACTION");
    var corrected = SourceApiReadiness.correct(extraction("{\"mode\":\"WATERMARK\"}", cursorOnly), cursorOnly);
    assertThat(corrected).containsEntry("mode", "CURSOR").containsEntry("lookback", null);
    assertThat(evaluate(cursorOnly, valid(), extraction("{\"mode\":\"SNAPSHOT\"}", cursorOnly), false, false).ready()).isTrue();
  }

  @Test void watermarkNeedsDeclaredLatenessAndSufficientLookback() throws Exception {
    var noLateness = entry(List.of("CURSOR","WATERMARK","SNAPSHOT"), "CURSOR", "EXPLICIT", null, "P7D", true, null, "e1");
    assertThat(codes(evaluate(noLateness, valid(), extraction("{\"mode\":\"WATERMARK\"}", noLateness), false, false)))
        .contains("ERROR:ONB_API_LATENESS_UNDECLARED");
    var tooShort = extraction("{\"mode\":\"WATERMARK\",\"lookback\":\"PT10M\"}", mock());
    assertThat(codes(evaluate(mock(), valid(), tooShort, false, false))).contains("ERROR:ONB_API_LATENESS_UNDECLARED");
    var corrected = SourceApiReadiness.correct(tooShort, mock());
    assertThat(corrected).containsEntry("lookback", "PT11M");
    var exact = extraction("{\"mode\":\"WATERMARK\",\"lookback\":\"PT11M\"}", mock());
    assertThat(evaluate(mock(), valid(), exact, false, false).ready()).isTrue();
  }

  @Test void bootstrapWithoutSnapshotNeedsExplicitNullRetainedFromAndCursor() throws Exception {
    var integral = entry(List.of("CURSOR"), "CURSOR", "EXPLICIT", "PT10M", "P7D", true, null, "e1");
    var r = evaluate(integral, valid(), extraction(null, integral), false, false);
    assertThat(r.ready()).isTrue();
    assertThat(r.bootstrap()).isEqualTo("CURSOR_FROM_START");
    var compacted = entry(List.of("CURSOR"), "CURSOR", "EXPLICIT", "PT10M", "P7D", true, "2026-11-17T22:00:00Z", "e1");
    var undeclared = entry(List.of("CURSOR"), "CURSOR", "EXPLICIT", "PT10M", "P7D", false, null, "e1");
    var watermarkOnly = entry(List.of("WATERMARK"), "WATERMARK", "EXPLICIT", "PT10M", "P7D", true, null, "e1");
    for (var e : List.of(compacted, undeclared, watermarkOnly)) {
      var rejected = evaluate(e, valid(), extraction(null, e), false, false);
      assertThat(codes(rejected)).contains("ERROR:ONB_API_BOOTSTRAP_INCOMPLETE");
      assertThat(rejected.scope()).isEqualTo("SOURCE");
    }
  }

  @Test void deletionsByAbsenceNeedSnapshotOrReconciliation() throws Exception {
    var absenceNoSnapshot = entry(List.of("CURSOR"), "CURSOR", "SNAPSHOT_ABSENCE", "PT10M", "P7D", true, null, "e1");
    assertThat(codes(evaluate(absenceNoSnapshot, valid(), extraction(null, absenceNoSnapshot), false, false)))
        .contains("ERROR:ONB_API_DELETIONS_UNREACHABLE");
    var absence = entry(List.of("CURSOR","SNAPSHOT"), "CURSOR", "SNAPSHOT_ABSENCE", "PT10M", "P7D", true, null, "e1");
    assertThat(codes(evaluate(absence, valid(), extraction(null, absence), false, false)))
        .contains("ERROR:ONB_API_DELETIONS_UNREACHABLE");
    assertThat(evaluate(absence, valid(), extraction("{\"reconcileEvery\":\"P1D\"}", absence), false, false).ready()).isTrue();
    assertThat(evaluate(absence, valid(), extraction("{\"mode\":\"SNAPSHOT\"}", absence), false, false).ready()).isTrue();
  }

  @Test void reconciliationNeedsSnapshot() throws Exception {
    var integral = entry(List.of("CURSOR"), "CURSOR", "EXPLICIT", "PT10M", "P7D", true, null, "e1");
    var r = evaluate(integral, valid(), extraction("{\"reconcileEvery\":\"P1D\"}", integral), false, false);
    assertThat(codes(r)).contains("ERROR:ONB_API_RECONCILE_UNAVAILABLE");
    assertThat(SourceApiReadiness.correct(extraction("{\"reconcileEvery\":\"P1D\"}", integral), integral)).containsEntry("reconcileEvery", null);
    assertThat(evaluate(mock(), valid(), extraction("{\"reconcileEvery\":\"P1D\"}", mock()), false, false).ready()).isTrue();
  }

  @Test void guaranteesMustBeDeclared() throws Exception {
    var noEpoch = entry(List.of("CURSOR","SNAPSHOT"), "CURSOR", "EXPLICIT", "PT10M", "P7D", true, null, null);
    var noRetention = entry(List.of("CURSOR","SNAPSHOT"), "CURSOR", "EXPLICIT", "PT10M", null, true, null, "e1");
    var noDeletions = entry(List.of("CURSOR","SNAPSHOT"), "CURSOR", null, "PT10M", "P7D", true, null, "e1");
    var badLateness = entry(List.of("CURSOR","SNAPSHOT"), "CURSOR", "EXPLICIT", "ten minutes", "P7D", true, null, "e1");
    for (var e : List.of(noEpoch, noRetention, noDeletions, badLateness))
      assertThat(codes(evaluate(e, valid(), extraction(null, e), false, false))).contains("ERROR:ONB_API_GUARANTEE_UNDECLARED");
  }

  @Test void retentionTooShortIsErrorBelowThreePollsAndWarningBelowOneDay() throws Exception {
    var hours = entry(List.of("CURSOR","SNAPSHOT"), "CURSOR", "EXPLICIT", "PT10M", "PT12H", true, null, "e1");
    var warning = evaluate(hours, valid(), extraction(null, hours), false, false);
    assertThat(warning.ready()).isTrue();
    assertThat(codes(warning)).containsExactly("WARNING:ONB_API_RETENTION_TOO_SHORT");
    var error = evaluate(hours, valid(), extraction("{\"pollInterval\":\"PT5H\"}", hours), false, false);
    assertThat(codes(error)).contains("ERROR:ONB_API_RETENTION_TOO_SHORT");
    assertThat(evaluate(mock(), valid(), extraction(null, mock()), false, false).findings()).isEmpty();
  }

  @Test void pairAlreadyBoundAndSourceIdTaken() throws Exception {
    var x = extraction(null, mock());
    assertThat(codes(evaluate(mock(), valid(), x, true, false))).contains("ERROR:ONB_UNIT_ALREADY_BOUND");
    assertThat(codes(evaluate(mock(), valid(), x, false, true))).contains("ERROR:ONB_API_SOURCE_ID_UNAVAILABLE");
    assertThat(evaluate(mock(), valid(), x, true, false).scope()).isEqualTo("SOURCE");
  }

  @Test void fieldsSha256MatchesTheMockVectorAndColumnsKeepTheOriginalOrder() {
    var vector = List.of(new SourceApiSchema.Field("id","string",false,"Caffè"));
    assertThat(SourceApiSchema.fieldsSha256(vector, HASHES)).isEqualTo("9d6a480a969b79b83dc6398f197b32c3c9dffa10e8cdd82dd34fa250fa632610");
    var columns = SourceApiSchema.columns(schema(List.of(new SourceApiSchema.Field("z","integer",true,""), new SourceApiSchema.Field("id","string",false,""),
        new SourceApiSchema.Field("a","geometry",false,"")), List.of("id"), Map.of("field","a","type","Point","crs","EPSG:4326")));
    assertThat(columns).extracting(c -> c.get("name")).containsExactly("z","id","a");
    assertThat(columns).extracting(c -> c.get("ordinal")).containsExactly(0,1,2);
    assertThat(columns.get(0)).containsEntry("dataType","LONG").containsEntry("baseType","integer").containsEntry("distinctCount",null);
    assertThat(columns.get(2)).containsEntry("role","GEOMETRY").containsEntry("dataType","GEOMETRY");
    // Field order is structural: the same fields reordered give the same fieldsSha256 but a different schemaHash.
    var reordered = SourceApiSchema.columns(schema(List.of(new SourceApiSchema.Field("id","string",false,""), new SourceApiSchema.Field("z","integer",true,""),
        new SourceApiSchema.Field("a","geometry",false,"")), List.of("id"), Map.of("field","a","type","Point","crs","EPSG:4326")));
    var parameters = Map.<String,Object>of("api", Map.of());
    assertThat(HASHES.of(SourceApiSchema.structure(columns, List.of("id"), null, parameters)))
        .isNotEqualTo(HASHES.of(SourceApiSchema.structure(reordered, List.of("id"), null, parameters)));
  }
}
