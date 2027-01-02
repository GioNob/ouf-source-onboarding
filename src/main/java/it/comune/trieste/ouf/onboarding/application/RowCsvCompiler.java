package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.Instant;
import java.nio.charset.StandardCharsets;

/** Deterministic native projection. Never infer a property or a business key from a header. */
final class RowCsvCompiler {
  record Approval(UUID practice,UUID challenge,UUID decision,String configurationHash,int revision,
                  ObjectNode model,ObjectNode manifest,ObjectNode terms,String generation,
                  String staging,Instant time,String environment,String policy,String proofHash,
                  RowCsvReaderProofs.PartialRule partialRule,boolean links,
                  RowCsvChoices choices,String outcomeHash,int number,CsvVersions.Version version) {
    Approval(UUID practice,UUID challenge,UUID decision,String configurationHash,int revision,
             ObjectNode model,ObjectNode manifest,ObjectNode terms,String generation,
             String staging,Instant time,String environment,String policy,String proofHash,
             RowCsvReaderProofs.PartialRule partialRule,boolean links,RowCsvChoices choices,String outcomeHash) {
      this(practice,challenge,decision,configurationHash,revision,model,manifest,terms,generation,
          staging,time,environment,policy,proofHash,partialRule,links,choices,outcomeHash,1,null);
    }
    Approval(UUID practice,UUID challenge,UUID decision,String configurationHash,int revision,
             ObjectNode model,ObjectNode manifest,ObjectNode terms,String generation,
             String staging,Instant time,String environment,String policy,String proofHash) {
      this(practice,challenge,decision,configurationHash,revision,model,manifest,terms,generation,
          staging,time,environment,policy,proofHash,null,false,RowCsvChoices.NONE,null);
    }
    Approval(UUID practice,UUID challenge,UUID decision,String configurationHash,int revision,
             ObjectNode model,ObjectNode manifest,ObjectNode terms,String generation,
             String staging,Instant time,String environment,String policy) {
      this(practice,challenge,decision,configurationHash,revision,model,manifest,terms,generation,
          staging,time,environment,policy,null);
    }
  }

  static ObjectNode compile(PublishedBundleCompiler compiler,Approval a,byte[] raw) {
    return compile(compiler,a,raw,false);
  }

  static ObjectNode compile(PublishedBundleCompiler compiler,Approval a,byte[] raw,boolean enabled) {
    return compile(compiler,a,check(a,raw,enabled),enabled);
  }

  private static void marker(Approval a) {
    if (a.proofHash()==null) {
      RowCsvReaderBinding.requireUntyped(a.model);
    } else {
      var marker=RowModel.index(a.model.path("evidence"),"id").get(RowCsvReaderBinding.MARKER);
      require(marker!=null && a.proofHash().equals(marker.path("detail").textValue()),RowCsvReaderProofs.MISMATCH);
    }
  }

  /** The only part of the compilation that reads the rows. It does not depend on the decision. */
  static RowCsvChecked check(Approval a,byte[] raw,boolean enabled) {
    marker(a);
    var frozen=RowCsv.freeze(a.model,raw,a.choices(),null,a.proofHash()!=null,a.partialRule());
    RowCsv.keys(a.model,frozen,enabled);
    return new RowCsvChecked(frozen.asset(),raw.length);
  }

  static ObjectNode compile(PublishedBundleCompiler compiler,Approval a,RowCsvChecked file,boolean enabled) {
    marker(a);
    var model=a.model.deepCopy();
    boolean local=enabled && RowLocalKey.present(model);
    // Without a published key the identity comes from the acquisition, not from a property of the row.
    boolean keyless=local || RowCsvNumbers.numbered(model);
    var src=model.required("source");
    var id=src.required("sourceId").asText();
    var plan=model.required("plan");
    var asset=file.asset();
    // The rows that enter are those of the approved card.
    require(a.outcomeHash()==null || a.outcomeHash().equals(hash(asset.get("rowGroups"))),"VALUE_EVIDENCE_MISSING");
    require(a.version()==null || CsvComparison.sameFile(a.version().asset(),asset),"CSV_DRIFT");
    String receipt="ths:row-model:"+a.decision;
    ((ObjectNode)model.required("result")).putObject("approval").put("channel","THS").put("receiptRef",receipt)
        .put("basisHash",RowModel.binding(model).path("basisHash").asText()).put("rulesHash",hash(model.at("/result/rules")));
    var ths=JSON.createObjectNode().put("channel","THS").put("decisionId",a.decision.toString())
        .put("configurationHash",a.configurationHash);
    if (a.links) ths.put(RowCsvLinks.FIELD,true);
    var root=plan.at("/roots/record").asText();
    // The versions of a list keep the technical type of the first one, also when the class of the object changes.
    var type=a.version()!=null?a.version().type():"CSV_"+hash(plan.at("/roots/record")).substring(7,23).toUpperCase(Locale.ROOT);
    String schema="onboarding://sources/"+id+"/schemas/"+type;
    var c=a.terms.deepCopy();
    var semantic=(ObjectNode)c.required("semanticMapping");
    var mappingId=a.practice.toString();
    var refs=semantic.putArray("semanticRefs");
    RowCsvTerms.bindValueMaps(model,c.required("semanticReferenceBindings"));
    for(var binding:c.required("semanticReferenceBindings")) {
      refs.add(binding.required("semanticId").asText()+"@"+binding.required("semanticVersion").asText());
      ((ObjectNode)binding).remove("artifactType");
    }
    semantic.put("mappingId",mappingId).putObject("sourceType").put("sourceId",id).put("typeCode",type);
    var properties=semantic.putArray("propertyMappings");
    c.putObject("bundle").put("bundleId",mappingId).put("environment",a.environment).put("schemaRef",schema)
        .putObject("source").put("sourceId",id).put("sourceKind","INTERNAL_MANAGED").put("acquisitionMode","MANAGED");
    c.putObject("syncProfile");
    c.putObject("changeRepresentationProfile").put("mode","FULL_SNAPSHOT");
    // Technical acquisition identity. The approved group keys apply in the lot interpreter.
    c.putObject("sourceObjectIdentityPolicy").putArray("sourceFields").add("$managedRowOrdinal");
    var labels=c.putArray("dataAccessPolicies");
    var extraction=c.putObject("extractionProfile").put("profileId",mappingId).put("version","1");
    extraction.putObject("selection").set("unitProfileRef",src.required("unitProfileRef"));
    var runtime=extraction.putObject("runtime").put("stagingRef",a.staging)
        .put("contentHash",asset.get("fileHash").asText()).put("csvDelimiter",src.at("/projection/delimiter").asText());
    runtime.putObject("execution").put("adapterProfileRef","adapter://managed-tabular/1")
        .put("acquisitionMode","INTERNAL_MANAGED_CSV").put("adapterId","managed-tabular-v1")
        .put("adapterRuntimeVersion","1.0.0").put("sourceSchemaRef",schema).put("sourceSchemaId",id)
        .put("sourceSchemaVersion",src.required("schemaVersion").asText())
        .put("semanticPublicationSetRef",a.manifest.required("publicationSetId").asText())
        .put("observationPolicy","ACQUISITION_TIME").put("authorityPolicyRef",a.policy)
        .put("expectedSize",file.size()).put("maxRows",Math.max(CsvLimits.DEFAULT.maxRows(),asset.get("rowHashes").size())).put("maxColumns",ManagedFileLimits.MAX_COLUMNS)
        .put("maxCellChars",RowCsv.MAX_CELL_CHARS).putArray("mappingRefs").add(mappingId);
    var udp=runtime.putObject("udp");
    var materialization=udp.putObject("materialization").put("policyRef",a.policy).put("checkpointInterval",100);
    materialization.putArray("bitemporalProperties");
    var rules=materialization.putArray("properties");
    var names=extraction.putObject("projection").putArray(type);
    var used=new PropertyIndex();
    String key=null;
    for(var leaf:plan.required("leaves")) if("INCLUDE".equals(leaf.path("action").asText())) {
      names.add(leaf.required("field"));
      if(local && RowLocalKey.technical(leaf)) continue;
      String iri=leaf.at("/target/propertyIri").asText(), label=leaf.required("dataAccessLabel").asText();
      String reader=leaf.required("reader").asText(),field=leaf.required("field").asText();
      boolean first=used.add(leaf);
      String datatype=materializedType(leaf);
      if(leaf.has("transformations")) require("PROPERTY".equals(leaf.at("/target/role").asText()),"CSV_TRANSFORM");
      if(first && "POINT_FROM_LAT_LON_V1".equals(leaf.at("/constructor/constructorId").asText())) {
        require(!udp.has("spatial"),"CSV_MULTIPLE_POINTS");
        var spatial=udp.putObject("spatial").put("policyRef",a.policy);
        spatial.putArray("relationships");
        spatial.putObject("geometry").put("sourceField",iri).put("accessLabel",label)
            .put("expectedSourceCrs","EPSG:4326").put("canonicalSrid",4326)
            .put("normalizationVersion","POINT_FROM_LAT_LON_V1")
            .putObject("crsPolicy").put("sourceAxisOrder","XY").put("mismatchAction","REJECT");
      }
      if(key==null && "IDENTITY".equals(leaf.at("/target/role").asText()) && "record".equals(leaf.at("/target/node").asText())) key=iri;
      var property=properties.addObject().put("sourceField",field).put("targetPropertyIri",iri).put("transform",reader);
      // Ingestion checks a closed three-field native mapping for local keys.
      // The lot reader resolves valueMapRef from mapping.include and mapping.valueMaps.
      if(!local && leaf.has("valueMapRef")) property.set("valueMapRef",leaf.get("valueMapRef"));
      if(!first) continue;
      labels.addObject().put("scope","PROPERTY").put("target",iri).put("label",label);
      rules.addObject().put("sourceField",iri).put("propertyIri",iri).put("accessLabel",label)
          .put("datatype",datatype).putArray("authorityOrder").add(id);
    }
    require((keyless || key!=null) && !a.environment.isBlank() && !a.policy.isBlank(),"CSV_NATIVE_POLICY");
    var resolution=udp.putObject("resolution").put("strategyId","SOURCE").put("strategyVersion","1").put("policyRef",a.policy)
        .put("canonicalType",root);
    if(!keyless) resolution.put("canonicalKeyProperty",key).put("matchProperty",key);
    RowPublication.projection(model,names);
    var projections=JSON.createArrayNode();
    boolean controlled=RowV2.columnPolicy(model);
    var relations=a.links?RowCsvLinks.labels(model,true):Map.<String,String>of();
    var links=new HashSet<String>();
    var nodes=RowModel.index(plan.required("nodes"),"id");
    var live=RowCsvCapacity.live(plan,Set.of());
    // Keep MappingBundleCompiler's root order, including after canonical storage.
    plan.required("roots").fields().forEachRemaining(e->{
      if(!live.contains(e.getKey())) return;
      String code="record".equals(e.getKey())?type:type+"_"+projections.size();
      if(controlled && "dataset".equals(e.getKey())) code=type+"_DATASET";
      project(projections,e.getKey(),0,code,e.getValue().asText(),"SOURCE");
    });
    for(var n:nodes.values()) if(live.contains(n.path("id").asText())) {
      int step=0;
      for(var edge:n.required("path")) {
        String iri=edge.required("propertyIri").asText();
        if(links.add(iri)) labels.addObject().put("scope","RELATIONSHIP").put("target",iri).put("label",controlled?relations.getOrDefault(iri,"RESTRICTED"):"OPEN");
        project(projections,n.get("id").asText(),++step,type+"_"+projections.size(),edge.required("classIri").asText(),
            edge.required("key").isEmpty()?"OCCURRENCE":"CANONICAL_KEY");
      }
    }
    Map<String,Object> config=JSON.convertValue(c,new com.fasterxml.jackson.core.type.TypeReference<>(){});
    var nativeBundle=compiler.compile(id,a.practice,a.number,a.configurationHash,config,a.time,CodelistProfiles.profile(model));
    var publication=JSON.<ObjectNode>valueToTree(nativeBundle);
    var scope=JSON.createObjectNode().put("tenant",model.required("tenant").asText()).put("sourceId",id)
        .put("typeCode",type).put("bundleRef",SourceApiCadence.publicationRef(nativeBundle)).put("bundleVersion",Integer.toString(a.number));
    var pins=new MappingBundleCompiler.Publication(scope,mappingId,a.configurationHash,a.revision,a.generation,
        schema,a.policy,"FULL_SNAPSHOT",projections);
    var mapping=MappingBundleCompiler.compile(model,a.manifest,pins,local,a.links);
    RowPublication.executionPins(publication,mapping,a.manifest,local);
    var check=RowPublication.envelope(publication,mapping,model,a.manifest,ths,a.decision.toString(),a.challenge.toString());
    check.set("asset",a.version()==null?asset:a.version().asset());
    measure(check);
    return check;
  }

  // Publication times and UUIDs have fixed width. Ingestion echoes P14 (whole
  // seconds), UDP may use the full six fractional digits allowed on the wire.
  static void measure(ObjectNode check) {
    long limit=fileBytes(check.at("/asset/rowHashes").size());
    require(size(check)<=limit,"CSV_CHECK_SIZE");
    // Only the evidence changes: the rows are not copied.
    ObjectNode archive=JSON.createObjectNode().setAll(check);
    var evidence=check.required("evidence").<ObjectNode>deepCopy();
    archive.set("evidence",evidence);
    var proofs=evidence.putArray("attestations");
    var id=new UUID(0,0);
    for(String name:List.of("INGESTION_RUNTIME","UDP")) {
      boolean udp="UDP".equals(name);
      var proof=proofs.addObject().put("consumer",name).put("compatible",true)
          .put("attestationRef",udp?id.toString():"ingestion:"+hash(check).substring(7))
          .put("expiresAt",udp?"9999-12-31T23:59:59.999999Z":"9999-12-31T23:59:59Z");
      CodelistProfiles.attach(proof,check.required("mapping"));
      for(String k:List.of("configurationHash","configRevision","bundleHash"))
        proof.set(k,check.required("mapping").required(k));
    }
    var install=RowLotCommands.install(id,archive,check.required("asset"));
    require(size(install)<=limit,"CSV_INSTALL_SIZE");
  }

  private static void project(ArrayNode out,String node,int step,String type,String iri,String strategy) {
    out.addObject().put("node",node).put("step",step).put("typeCode",type).put("classIri",iri)
        .put("resolutionStrategy",strategy).put("onNoMatch","CANONICAL_KEY".equals(strategy)?"QUARANTINE_RELATION":"NONE");
  }

  // Source mappings belong to fields. UDP rules and access policies belong to IRIs.
  static final class PropertyIndex {
    private final Set<List<String>> targets=new HashSet<>();
    private final Map<String,JsonNode> first=new HashMap<>();

    boolean add(JsonNode leaf) {
      String iri=leaf.at("/target/propertyIri").asText("");
      require(!iri.isBlank() && targets.add(List.of(leaf.at("/target/node").asText(),iri)),"CSV_NATIVE_PROPERTY");
      var prior=first.putIfAbsent(iri,leaf);
      if(prior==null) return true;
      String mismatch=mismatch(prior,leaf);
      require(mismatch==null,mismatch);
      return false;
    }

    /** Why the same property cannot be written by both leaves, or null. */
    static String mismatch(JsonNode prior,JsonNode leaf) {
      if(!prior.required("dataAccessLabel").equals(leaf.required("dataAccessLabel"))) return RowCsvAccess.CONFLICT;
      if(!materializedType(prior).equals(materializedType(leaf))) return "CSV_PROPERTY_DATATYPE_CONFLICT";
      String rule="CSV_PROPERTY_RULE_CONFLICT";
      for(String path:List.of("/reader","/transformations","/nativeList/kind","/nativeList/scope",
          "/constructor/constructorId","/constructor/params"))
        if(!prior.at(path).equals(leaf.at(path))) return rule;
      if(!sameVocabulary(prior,leaf)) return rule;
      // Input names and dependencies are local to the node. Roles and readers define the operation.
      var inputs=leaf.at("/constructor/inputs");
      var original=prior.at("/constructor/inputs");
      if(inputs.size()!=original.size()) return rule;
      for(int i=0;i<inputs.size();i++)
        if(!inputs.get(i).path("role").equals(original.get(i).path("role"))
            || !inputs.get(i).path("reader").equals(original.get(i).path("reader"))) return rule;
      return null;
    }
  }

  // From v2 every column has its own rule, and the map takes its name from the rule. Fields, routes and dates
  // say how a column is read. The columns of one property share the terms they can give.
  static boolean sameVocabulary(JsonNode a,JsonNode b) {
    var left=a.path("codelist");
    var right=b.path("codelist");
    if(!OWN_RULE.contains(left.path("contract").asText()) || !OWN_RULE.contains(right.path("contract").asText()))
      return a.path("valueMapRef").equals(b.path("valueMapRef"));
    boolean published=left.has("rule") && right.has("rule");
    return terms(left,published).equals(terms(right,published));
  }

  private static final Set<String> OWN_RULE=Set.of(CodelistCsvV2.PROPOSAL,CodelistCsvV2.PROPOSAL3,
      CodelistCsvV2.PUBLISHED,CodelistCsvV2.PUBLISHED3);

  private static JsonNode terms(JsonNode codes,boolean published) {
    ObjectNode shared=codes.path("rule").isObject()?codes.get("rule").deepCopy():codes.deepCopy();
    if(published) shared.remove(List.of("ruleId","ruleVersion","field","dependsOn","valueMapRef","routes","combination","validity"));
    else shared.retain("target");
    ((ObjectNode)shared.required("target")).remove("node");
    return shared;
  }

  static String materializedType(JsonNode leaf) {
    String type=leafDatatype(leaf);
    if(leaf.has("constructor")) return switch(leaf.at("/constructor/constructorId").asText()) {
      case "TEXT_JOIN_V1" -> ValueReader.DATATYPES.get("string");
      case "POINT_FROM_LAT_LON_V1" -> ValueReader.DATATYPES.get("geometry");
      default -> throw new IllegalArgumentException("CSV_CONSTRUCTOR");
    };
    if(leaf.has("nativeList") && !"LIST".equals(leaf.at("/nativeList/kind").asText()))
      return ValueReader.DATATYPES.get("concept");
    return type;
  }

  static String leafDatatype(JsonNode leaf) {
    String reader=leaf.path("reader").asText(),role=leaf.at("/target/role").asText();
    String type=datatype(reader);
    if("CONCEPT".equals(role))
      require(leaf.has("nativeList") || "VALUE_MAP_V1".equals(reader) || "VALUE_MAP_V2".equals(reader),
          "CSV_CONCEPT_REQUIRES_MAP_OR_LIST");
    if(leaf.has("constructor")) {
      require("IDENTITY".equals(reader) && "PROPERTY".equals(role)
          && !leaf.has("transformations") && !leaf.has("nativeList"),"CSV_CONSTRUCTOR");
      var expected=RowModel.strings(leaf.path("dependsOn"));
      expected.add(leaf.path("field").asText());
      var roles=new HashSet<String>();
      for(var input:leaf.at("/constructor/inputs")) {
        datatype(input.path("reader").asText());
        require(expected.remove(input.path("fieldName").asText()),"CSV_CONSTRUCTOR_INPUTS");
        roles.add(input.path("role").asText());
      }
      require(expected.isEmpty(),"CSV_CONSTRUCTOR_INPUTS");
      if("POINT_FROM_LAT_LON_V1".equals(leaf.at("/constructor/constructorId").asText()))
        require(roles.equals(Set.of("lat","lon")),"CSV_POINT_REQUIRES_LAT_LON");
    }
    return type;
  }

  static String datatype(String reader) {
    if("VALUE_MAP_V2".equals(reader)) return ValueReader.DATATYPES.get("concept");
    // CSV v2 leaves cannot negotiate a WKT CRS or a GeoJSON encoding with the lot consumers.
    String iri=ValueReader.READER_DATATYPES.get(reader);
    require(iri!=null && !"WKT_V1".equals(reader) && !"GEOJSON_V1".equals(reader),"CSV_NATIVE_READER");
    return iri;
  }
}
