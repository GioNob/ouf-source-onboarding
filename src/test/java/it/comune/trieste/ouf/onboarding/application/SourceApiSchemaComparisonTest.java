package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class SourceApiSchemaComparisonTest {
  @Test void rowProvenanceFreezesColumnSelectionsWithoutAddingCanonicalMappings() {
    var config=configuration();
    var profile=profile(field("source","string",false),field("date","date",true));
    SourceApiSchemaComparison.amend(config,profile,profile,List.of(
        new SourceApiSchemaComparison.Provenance("source","SOURCE_URL","ROW","SENSITIVE"),
        new SourceApiSchemaComparison.Provenance("date","CONSULTED_ON","ROW","OPEN")),null);
    assertThat(ManagedReviewSnapshot.child(config,"provenanceMappings"))
        .isEqualTo(Map.of("version",1,"mappings",List.of(
            Map.of("sourceField","source","type","SOURCE_URL","target","ROW","accessLabel","SENSITIVE"),
            Map.of("sourceField","date","type","CONSULTED_ON","target","ROW","accessLabel","OPEN"))));
    assertThat(ManagedReviewSnapshot.child(config,"semanticMapping").get("propertyMappings")).isEqualTo(List.of());
  }

  @Test void rowProvenanceRejectsDuplicateEvidenceTypes() {
    var profile=profile(field("first","string",false),field("second","string",false));
    assertThatThrownBy(() -> SourceApiSchemaComparison.amend(configuration(),profile,profile,List.of(
        new SourceApiSchemaComparison.Provenance("first","SOURCE_URL","ROW","OPEN"),
        new SourceApiSchemaComparison.Provenance("second","SOURCE_URL","ROW","OPEN")),null))
        .isInstanceOfSatisfying(DomainFailure.class, e -> assertThat(e.code()).isEqualTo("ONB_API_PROVENANCE_MAPPING_INVALID"));
  }

  @Test void rowProvenanceRejectsAnAbsentColumn() {
    var profile=profile(field("source","string",false));
    assertThatThrownBy(() -> SourceApiSchemaComparison.amend(configuration(),profile,profile,List.of(
        new SourceApiSchemaComparison.Provenance("absent","SOURCE_URL","ROW","OPEN")),null))
        .isInstanceOfSatisfying(DomainFailure.class, e -> assertThat(e.code()).isEqualTo("ONB_API_PROVENANCE_MAPPING_INVALID"));
  }

  @Test void removedMappingProjectsRetirementAndDoesNotLeaveRuntimeProperty() {
    var config=configuration(Map.of("sourceField","old","targetPropertyIri","urn:fixture:old"));
    config.put("extractionProfile",Map.of("runtime",Map.of("udp",Map.of("materialization",new LinkedHashMap<>(Map.of(
        "properties",List.of(Map.of("sourceField","old","propertyIri","urn:fixture:old"))))))));
    SourceApiSchemaComparison.amend(config,profile(field("old","string",false)),profile(field("new","string",false)),null,null);
    assertThat(config.get("retiredPropertyMappings")).isEqualTo(List.of("urn:fixture:old"));
    var runtime=ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(config,"extractionProfile"),"runtime");
    assertThat(ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(runtime,"udp"),"materialization").get("properties"))
        .isEqualTo(List.of());
  }

  @Test void sideBySideComparisonRecordsEachStructuralChangeAndRecoveryPolicy() {
    var before=profile(field("removed","string",false),field("changed","string",false));
    var after=profile(field("added","string",true),field("changed","integer",true));
    var notice=Map.<String,Object>of("incident_key","ingestion:fixture:source:incident",
        "observed_schema_ref","schema:observed","frozen_checkpoint_ref","checkpoint:frozen");
    var parent=Map.<String,Object>of("onboarding_version_id",UUID.randomUUID(),"configuration_hash","frozen-hash","configuration",configuration());
    var comparison=SourceApiSchemaComparison.build(notice,parent,before,after,configuration(),Map.of("unitRef","collection:0"));
    var rows=ManagedReviewSnapshot.list(comparison.get("differences")).stream().map(ManagedReviewSnapshot::object).toList();
    assertThat(rows).<Object>extracting(row -> row.get("changes"))
        .containsExactly(List.of("REMOVED"),List.of("TYPE_CHANGED","NULLABILITY_CHANGED"),List.of("ADDED"));
    assertThat(comparison.get("frozenCheckpointRef")).isEqualTo("checkpoint:frozen");
    assertThat(ManagedReviewSnapshot.child(comparison,"observed").get("recoveryWindow")).isEqualTo("P7D");
  }

  @SafeVarargs private static Map<String,Object> configuration(Map<String,Object>... mappings) {
    return new LinkedHashMap<>(Map.of("semanticMapping",new LinkedHashMap<>(Map.of("propertyMappings",List.of(mappings)))));
  }

  @SafeVarargs private static Map<String,Object> profile(Map<String,Object>... fields) {
    return Map.of("schema_version","fixture","fields_sha256","fixture-hash","unit_profile",Map.of("columns",List.of(fields)),
        "extraction",Map.of("bootstrap","SNAPSHOT","deletions","EXPLICIT"),"readiness",Map.of("recoveryWindow","P7D"));
  }

  private static Map<String,Object> field(String name,String type,boolean nullable) {
    String dataType=switch(type) { case "integer" -> "LONG"; case "date" -> "DATE"; default -> "STRING"; };
    return Map.of("name",name,"nativeType",type,"dataType",dataType,"nullable",nullable,"role","ATTRIBUTE");
  }
}
