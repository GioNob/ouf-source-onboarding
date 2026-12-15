package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.Instant;

/** Deterministic native projection. Never infer a property or a business key from a header. */
final class RowCsvCompiler {
  record Approval(UUID practice,UUID challenge,UUID decision,String configurationHash,int revision,
                  ObjectNode model,ObjectNode manifest,ObjectNode terms,String generation,
                  String staging,Instant time,String environment,String policy) {}

  static ObjectNode compile(PublishedBundleCompiler compiler,Approval a,byte[] raw) {
    var model=a.model.deepCopy();
    var src=model.required("source");
    var id=src.required("sourceId").asText();
    var plan=model.required("plan");
    var frozen=RowCsv.freeze(model,raw);
    RowCsv.keys(model,frozen.columns());
    var asset=frozen.asset();
    String receipt="ths:row-model:"+a.decision;
    ((ObjectNode)model.required("result")).putObject("approval").put("channel","THS").put("receiptRef",receipt)
        .put("basisHash",RowModel.binding(model).path("basisHash").asText()).put("rulesHash",hash(model.at("/result/rules")));
    var ths=JSON.createObjectNode().put("channel","THS").put("decisionId",a.decision.toString())
        .put("configurationHash",a.configurationHash);
    var root=plan.at("/roots/record").asText();
    var type="CSV_"+hash(plan.at("/roots/record")).substring(7,23).toUpperCase(Locale.ROOT);
    String schema="onboarding://sources/"+id+"/schemas/"+type;
    var c=a.terms.deepCopy();
    var semantic=(ObjectNode)c.required("semanticMapping");
    var mappingId=a.practice.toString();
    var refs=semantic.putArray("semanticRefs");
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
        .put("expectedSize",raw.length).put("maxRows",10000).put("maxColumns",ManagedFileLimits.MAX_COLUMNS)
        .put("maxCellChars",1000000).putArray("mappingRefs").add(mappingId);
    var udp=runtime.putObject("udp");
    var rules=udp.putObject("materialization").put("policyRef",a.policy).put("checkpointInterval",100)
        .putArray("properties");
    var names=extraction.putObject("projection").putArray(type);
    var used=new HashSet<String>();
    String key=null;
    for(var leaf:plan.required("leaves")) if("INCLUDE".equals(leaf.path("action").asText())) {
      String iri=leaf.at("/target/propertyIri").asText(), label=leaf.required("dataAccessLabel").asText();
      String reader=leaf.required("reader").asText(),field=leaf.required("field").asText();
      require(!iri.isBlank() && used.add(iri) && !leaf.has("constructor"),"CSV_NATIVE_PROPERTY");
      if(key==null && "IDENTITY".equals(leaf.at("/target/role").asText())) key=iri;
      names.add(field);
      properties.addObject().put("sourceField",field).put("targetPropertyIri",iri).put("transform",reader);
      labels.addObject().put("scope","PROPERTY").put("target",iri).put("label",label);
      rules.addObject().put("sourceField",iri).put("propertyIri",iri).put("accessLabel",label)
          .put("datatype",datatype(reader)).putArray("authorityOrder").add(id);
    }
    require(key!=null && !a.environment.isBlank() && !a.policy.isBlank(),"CSV_NATIVE_POLICY");
    udp.putObject("resolution").put("strategyId","SOURCE").put("strategyVersion","1").put("policyRef",a.policy)
        .put("canonicalType",root).put("canonicalKeyProperty",key).put("matchProperty",key);
    RowPublication.projection(model,names);
    var projections=JSON.createArrayNode();
    project(projections,"record",0,type,root,"SOURCE");
    var links=new HashSet<String>();
    var nodes=RowModel.index(plan.required("nodes"),"id");
    var live=new HashSet<String>();
    for(var leaf:plan.get("leaves")) if("INCLUDE".equals(leaf.path("action").asText())) {
      String n=leaf.at("/target/node").asText();
      while(nodes.containsKey(n) && live.add(n)) n=nodes.get(n).required("parent").asText();
    }
    for(var n:nodes.values()) if(live.contains(n.path("id").asText())) {
      int step=0;
      for(var edge:n.required("path")) {
        String iri=edge.required("propertyIri").asText();
        if(links.add(iri)) labels.addObject().put("scope","RELATIONSHIP").put("target",iri).put("label","OPEN");
        project(projections,n.get("id").asText(),++step,type+"_"+projections.size(),edge.required("classIri").asText(),
            edge.required("key").isEmpty()?"OCCURRENCE":"CANONICAL_KEY");
      }
    }
    Map<String,Object> config=JSON.convertValue(c,new com.fasterxml.jackson.core.type.TypeReference<>(){});
    var nativeBundle=compiler.compile(id,a.practice,1,a.configurationHash,config,a.time);
    var publication=JSON.<ObjectNode>valueToTree(nativeBundle);
    var scope=JSON.createObjectNode().put("tenant",model.required("tenant").asText()).put("sourceId",id)
        .put("typeCode",type).put("bundleRef",SourceApiCadence.publicationRef(nativeBundle)).put("bundleVersion","1");
    var pins=new MappingBundleCompiler.Publication(scope,mappingId,a.configurationHash,a.revision,a.generation,
        schema,a.policy,"FULL_SNAPSHOT",projections);
    var mapping=MappingBundleCompiler.compile(model,a.manifest,pins);
    RowPublication.executionPins(publication,mapping,a.manifest);
    var check=RowPublication.envelope(publication,mapping,model,a.manifest,ths,a.decision.toString(),a.challenge.toString());
    check.set("asset",asset);
    return check;
  }

  private static void project(ArrayNode out,String node,int step,String type,String iri,String strategy) {
    out.addObject().put("node",node).put("step",step).put("typeCode",type).put("classIri",iri)
        .put("resolutionStrategy",strategy).put("onNoMatch","CANONICAL_KEY".equals(strategy)?"QUARANTINE_RELATION":"NONE");
  }

  static String datatype(String reader) {
    return switch(reader) {
      case "IDENTITY","TEXT_NFC_TRIM_V1" -> "string";
      case "DECIMAL_COMMA_V1","DECIMAL_DOT_V1" -> "decimal";
      case "INTEGER_V1" -> "integer";
      case "DATE_ISO_V1" -> "date";
      case "DATETIME_ISO_OFFSET_V1" -> "datetime";
      case "VALUE_MAP_V1","VALUE_MAP_V2" -> "concept";
      default -> throw new IllegalArgumentException("CSV_NATIVE_READER");
    };
  }
}
