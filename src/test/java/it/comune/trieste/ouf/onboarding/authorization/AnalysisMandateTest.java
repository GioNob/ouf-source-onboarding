package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.INVALID_REQUEST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import it.comune.trieste.ouf.onboarding.application.SourceUnitProfiles.Reference;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class AnalysisMandateTest {
  private static final String ASSET = UUID.randomUUID().toString();
  private static final UUID PROFILE = UUID.randomUUID();
  private static final String SCHEMA = "a".repeat(64);

  @ParameterizedTest
  @ValueSource(strings = {"table:0", "sheet:0", "sheet:1", "sheet:9999"})
  void fileUnitRetainsItsAssetAndReference(String unit) {
    var ref = reference(unit);
    var issue = issue(ASSET, ref);
    issue.validate();
    assertThat(issue.binding().assetId()).isEqualTo(ASSET);
    assertThat(issue.binding().unitProfileRef()).isEqualTo(ref);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"invalid-asset"})
  void fileUnitRequiresAnAssetUuid(String asset) {
    assertInvalid(issue(asset, reference("table:0")));
    assertInvalid(issue(asset, reference("sheet:1")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"table:1", "layer:0", "collection:0"})
  void otherUnitTypesAreRejectedWithAnAsset(String unit) {
    assertInvalid(issue(ASSET, reference(unit)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"sheet:10000", "sheet:01", "sheet:-1"})
  void nonCanonicalSheetOrdinalsAreRejected(String unit) {
    assertThatThrownBy(() -> reference(unit)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void fileUnitRequiresMatchingProfileAndSchemaHash() {
    assertInvalid(issue(ASSET, new Reference(UUID.randomUUID(), 1, "table:0", "sha256:" + SCHEMA)));
    assertInvalid(issue(ASSET, new Reference(PROFILE, 1, "sheet:1", "sha256:" + "b".repeat(64))));
  }

  @ParameterizedTest
  @NullAndEmptySource
  void collectionStillNormalizesItsAbsentAsset(String asset) {
    var ref = reference("collection:0");
    var issue = issue(asset, ref);
    issue.validate();
    assertThat(issue.binding().assetId()).isEmpty();
    assertThat(issue.binding().unitProfileRef()).isEqualTo(ref);
  }

  @Test
  void legacyFileStillRequiresOnlyAnAssetAndTopLevelProfileFields() {
    var issue = issue(ASSET, null);
    issue.validate();
    assertThat(issue.binding().assetId()).isEqualTo(ASSET);
    assertThat(issue.binding().unitProfileRef()).isNull();
    assertInvalid(issue(null, null));
  }

  private static AnalysisMandate.Issue issue(String asset, Reference ref) {
    String key = UUID.randomUUID().toString();
    return new AnalysisMandate.Issue("c".repeat(64), asset, PROFILE.toString(), SCHEMA, "issuer:test", "tenant-test",
        "owner-test", "plan-client", "mcp-test", UUID.randomUUID().toString(), key, key, "d".repeat(64),
        List.of("ouf.semantic.discovery", "ouf.semantic.search"), 1, 0L, null, null, ref);
  }

  private static Reference reference(String unit) {
    return new Reference(PROFILE, 1, unit, "sha256:" + SCHEMA);
  }

  private static void assertInvalid(AnalysisMandate.Issue issue) {
    assertThatThrownBy(issue::validate).isInstanceOfSatisfying(AnalysisMandate.Failure.class,
        failure -> assertThat(failure.error).isEqualTo(INVALID_REQUEST));
  }
}
