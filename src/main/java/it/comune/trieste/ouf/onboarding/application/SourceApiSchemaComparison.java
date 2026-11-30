package it.comune.trieste.ouf.onboarding.application;

import java.util.*;

import static it.comune.trieste.ouf.onboarding.application.SourceApiConversation.conflict;

/** Builds the retained comparison from immutable profiles and the configuration that will be published. */
public final class SourceApiSchemaComparison {
  public record Provenance(String sourceField, String type, String target,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String accessLabel) {}

  private SourceApiSchemaComparison() {}

  static Map<String,Object> convert(Map<String,Object> configuration,List<SourceRevisionService.Change> conversions) {
    var semantic=ManagedReviewSnapshot.child(configuration,"semanticMapping");
    var extraction=ManagedReviewSnapshot.child(configuration,"extractionProfile");
    var runtime=ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(extraction,"runtime"),"udp");
    var mappings=ManagedReviewSnapshot.list(semantic.get("propertyMappings"));
    var runtimeProperties=ManagedReviewSnapshot.list(ManagedReviewSnapshot.child(runtime,"materialization").get("properties"));
    var decisions=new ArrayList<SourceRevisionService.Change>();
    for (var change : conversions) {
      if (change==null || change.sourceField()==null || change.propertyIri()==null
          || mappings.stream().map(ManagedReviewSnapshot::object).noneMatch(mapping ->
              change.sourceField().equals(mapping.get("sourceField")) && change.propertyIri().equals(mapping.get("targetPropertyIri"))))
        throw conflict("MAPPING_DECISION_REQUIRED");
      var property=runtimeProperties.stream().map(ManagedReviewSnapshot::object)
          .filter(rule -> change.propertyIri().equals(rule.get("propertyIri")))
          .findFirst().orElseThrow(() -> conflict("MAPPING_DECISION_REQUIRED"));
      decisions.add(new SourceRevisionService.Change(change.propertyIri(),(String)property.get("sourceField"),
          change.reconciliation(),change.transform(),change.transformParams()));
    }
    return SourceRevisionService.revise(configuration,decisions);
  }

  @SuppressWarnings("unchecked")
  static Map<String,Object> amend(Map<String,Object> configuration, Map<String,Object> before, Map<String,Object> after,
      List<Provenance> proposed, List<SourceRevisionService.Change> conversions) {
    var oldColumns=columns(before);
    var newColumns=columns(after);
    var semantic=(Map<String,Object>)configuration.get("semanticMapping");
    var kept=new ArrayList<Object>();
    var retired=new ArrayList<Object>();
    for (var raw : ManagedReviewSnapshot.list(semantic.get("propertyMappings"))) {
      var mapping=ManagedReviewSnapshot.object(raw);
      Object field=mapping.get("sourceField");
      if (field!=null && !newColumns.containsKey(field)) retired.add(mapping);
      else {
        if (field!=null && !Objects.equals(oldColumns.getOrDefault(field,Map.of()).get("type"),
            newColumns.getOrDefault(field,Map.of()).get("type"))) {
          boolean converted=conversions!=null && conversions.stream().anyMatch(decision -> field.equals(decision.sourceField())
              && Objects.equals(decision.propertyIri(),mapping.get("targetPropertyIri")) && decision.transform()!=null);
          if (!converted) {
            retired.add(mapping);
            continue;
          }
          if (!ValueReader.named((String)mapping.get("transform")).supports((String)newColumns.get(field).get("dataType")))
            throw conflict("MAPPING_DECISION_REQUIRED");
        }
        kept.add(raw);
      }
    }
    if (!retired.isEmpty()) {
      semantic.put("propertyMappings",kept);
      var stillMapped=new HashSet<Object>();
      kept.forEach(value -> stillMapped.add(ManagedReviewSnapshot.object(value).get("targetPropertyIri")));
      var removed=retired.stream().map(ManagedReviewSnapshot::object)
          .map(mapping -> mapping.get("targetPropertyIri")).filter(Objects::nonNull)
          .filter(property -> !stillMapped.contains(property)).distinct().toList();
      configuration.put("retiredPropertyMappings",removed);
      var extraction=ManagedReviewSnapshot.child(configuration,"extractionProfile");
      var udp=ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(extraction,"runtime"),"udp");
      var materialization=ManagedReviewSnapshot.child(udp,"materialization");
      if (materialization.get("properties") instanceof List<?> properties)
        ((Map<String,Object>)materialization).put("properties",properties.stream().filter(raw -> {
          var property=ManagedReviewSnapshot.object(raw);
          return !removed.contains(property.get("propertyIri"))
              && (newColumns.containsKey(property.get("sourceField")) || !oldColumns.containsKey(property.get("sourceField")));
        }).toList());
    } else configuration.remove("retiredPropertyMappings");

    if (proposed!=null) {
      if (proposed.isEmpty()) configuration.remove("provenanceMappings");
      else {
        var rules=provenance(proposed,newColumns);
        configuration.put("provenanceMappings",Map.of("version",1,"mappings",rules));
      }
    } else if (configuration.containsKey("provenanceMappings")) {
      var inherited=ManagedReviewSnapshot.child(configuration,"provenanceMappings");
      for (var raw : ManagedReviewSnapshot.list(inherited.get("mappings"))) {
        var row=ManagedReviewSnapshot.object(raw);
        requireProvenanceColumn(newColumns,row.get("sourceField"),row.get("type"));
        requireAccessLabel(row.get("accessLabel"));
      }
    }
    return configuration;
  }

  private static List<Map<String,String>> provenance(List<Provenance> rules, Map<Object,Map<String,Object>> columns) {
    var seen=new HashSet<String>();
    var result=new ArrayList<Map<String,String>>();
    for (var rule : rules) {
      if (rule==null || !"ROW".equals(rule.target()) || !seen.add(rule.type()))
        throw conflict("ONB_API_PROVENANCE_MAPPING_INVALID");
      requireProvenanceColumn(columns,rule.sourceField(),rule.type());
      requireAccessLabel(rule.accessLabel());
      result.add(Map.of("sourceField",rule.sourceField(),"type",rule.type(),"target",rule.target(),
          "accessLabel",rule.accessLabel()));
    }
    return List.copyOf(result);
  }

  private static void requireAccessLabel(Object label) {
    if (!(label instanceof String value) || !ValueCompositions.LABELS.contains(value))
      throw conflict("ONB_API_PROVENANCE_ACCESS_LABEL_REQUIRED");
  }

  static void requireProvenanceAccessLabels(Map<String,Object> configuration) {
    var provenance=ManagedReviewSnapshot.child(configuration,"provenanceMappings");
    for (var raw : ManagedReviewSnapshot.list(provenance.get("mappings")))
      requireAccessLabel(ManagedReviewSnapshot.object(raw).get("accessLabel"));
  }

  private static void requireProvenanceColumn(Map<Object,Map<String,Object>> columns,Object field,Object type) {
    Object nativeType=columns.getOrDefault(field,Map.of()).get("type");
    if (!("SOURCE_URL".equals(type) && "string".equals(nativeType)
        || "CONSULTED_ON".equals(type) && ("date".equals(nativeType) || "string".equals(nativeType))))
      throw conflict("ONB_API_PROVENANCE_MAPPING_INVALID");
  }

  static Map<String,Object> build(Map<String,Object> notice,Map<String,Object> parent,Map<String,Object> before,
      Map<String,Object> after,Map<String,Object> configuration,Map<String,Object> replacementPin) {
    var oldColumns=columns(before);
    var newColumns=columns(after);
    var fields=new LinkedHashSet<>(oldColumns.keySet());
    fields.addAll(newColumns.keySet());
    var semantic=ManagedReviewSnapshot.child(configuration,"semanticMapping");
    var proposedMappings=ManagedReviewSnapshot.list(semantic.get("propertyMappings"));
    var oldMappings=ManagedReviewSnapshot.list(ManagedReviewSnapshot.child(
        ManagedReviewSnapshot.object(parent.get("configuration")),"semanticMapping").get("propertyMappings"));
    var provenance=ManagedReviewSnapshot.list(ManagedReviewSnapshot.child(configuration,"provenanceMappings").get("mappings"));
    var differences=new ArrayList<Map<String,Object>>();
    for (var field : fields) {
      var old=oldColumns.getOrDefault(field,Map.of());
      var updated=newColumns.getOrDefault(field,Map.of());
      if (old.equals(updated)) continue;
      var change=new LinkedHashMap<String,Object>();
      change.put("field",field);
      var kinds=new ArrayList<String>();
      if (old.isEmpty()) kinds.add("ADDED");
      else if (updated.isEmpty()) kinds.add("REMOVED");
      else {
        if (!Objects.equals(old.get("type"),updated.get("type"))) kinds.add("TYPE_CHANGED");
        if (!Objects.equals(old.get("nullable"),updated.get("nullable"))) kinds.add("NULLABILITY_CHANGED");
        if (!Objects.equals(old.get("role"),updated.get("role"))) kinds.add("GEOMETRY_CHANGED");
      }
      change.put("changes",kinds);
      change.put("before",old);
      change.put("after",updated);
      change.put("previousMapping",forField(oldMappings,field));
      change.put("proposedMapping",forField(proposedMappings,field));
      change.put("provenance",forField(provenance,field));
      differences.add(change);
    }
    var out=new LinkedHashMap<String,Object>();
    out.put("parentVersionId",parent.get("onboarding_version_id").toString());
    out.put("parentConfigurationHash",parent.get("configuration_hash"));
    out.put("incidentKey",notice.get("incident_key"));
    out.put("observedSchemaRef",notice.get("observed_schema_ref"));
    out.put("unitProfileRef",replacementPin);
    out.put("active",summary(before));
    out.put("observed",summary(after));
    out.put("differences",differences);
    out.put("keyChanged",!Objects.equals(summary(before).get("key"),summary(after).get("key")));
    out.put("geometryChanged",!Objects.equals(summary(before).get("geometry"),summary(after).get("geometry")));
    out.put("frozenCheckpointRef",notice.get("frozen_checkpoint_ref"));
    if (notice.get("position_expires_at")!=null)
      out.put("positionExpiresAt",SourceApiConversation.instant(notice,"position_expires_at").toString());
    out.put("retiredProperties",configuration.getOrDefault("retiredPropertyMappings",List.of()));
    out.put("provenanceMappings",configuration.getOrDefault("provenanceMappings",Map.of()));
    return out;
  }

  private static List<Map<?,?>> forField(List<?> rules,Object field) {
    var result=new ArrayList<Map<?,?>>();
    for (var raw : rules) {
      var rule=ManagedReviewSnapshot.object(raw);
      if (!field.equals(rule.get("sourceField"))) continue;
      var safe=new LinkedHashMap<>();
      for (String key : List.of("sourceField","targetPropertyIri","type","target","transform","accessLabel"))
        if (rule.get(key) instanceof String value) safe.put(key,value);
      result.add(safe);
    }
    return result;
  }

  private static Map<String,Object> summary(Map<String,Object> profile) {
    var unit=ManagedReviewSnapshot.child(profile,"unit_profile");
    var extraction=ManagedReviewSnapshot.child(profile,"extraction");
    var result=new LinkedHashMap<String,Object>();
    result.put("schemaVersion",profile.get("schema_version"));
    result.put("fieldsSha256",profile.get("fields_sha256"));
    result.put("key",ManagedReviewSnapshot.child(unit,"keys").get("declared"));
    result.put("geometry",unit.get("geometry"));
    result.put("bootstrap",extraction.get("bootstrap"));
    result.put("deletions",extraction.get("deletions"));
    result.put("recoveryWindow",ManagedReviewSnapshot.child(profile,"readiness").get("recoveryWindow"));
    return result;
  }

  private static Map<Object,Map<String,Object>> columns(Map<String,Object> profile) {
    var columns=new LinkedHashMap<Object,Map<String,Object>>();
    for (var raw : ManagedReviewSnapshot.list(ManagedReviewSnapshot.child(profile,"unit_profile").get("columns"))) {
      var field=ManagedReviewSnapshot.object(raw);
      columns.put(field.get("name"),Map.of("type",field.get("nativeType"),"dataType",field.get("dataType"),
          "nullable",field.get("nullable"),"role",field.get("role")));
    }
    return columns;
  }
}
