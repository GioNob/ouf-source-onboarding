package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import static it.comune.trieste.ouf.onboarding.application.RowModelArchive.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.nio.charset.StandardCharsets;
import java.time.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
class RowPublication {
  private final JdbcClient db;
  private final RowDraft drafts;
  private final RowModelArchive archive;
  private final RowModelService rows;
  private final RowSemantic semantic;
  private final RowFileReview csv;
  private final RowGateway gateway;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowControlGateway control;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowPeriodicPreflight preflight;

  RowPublication(JdbcClient db,RowDraft drafts,RowModelArchive archive,RowModelService rows,RowSemantic semantic,RowFileReview csv,RowGateway gateway) {
    this.gateway=gateway;
    this.db=db;
    this.drafts=drafts;
    this.archive=archive;
    this.rows=rows;
    this.semantic=semantic;
    this.csv=csv;
  }

  // This phase runs outside the managed-review transaction. All remote evidence is pinned before the challenge.
  void prepare(PrincipalContext actor,Map<String,Object> version,ManagedFileService files,SourceUnitProfiles.Reference reference,
               ManagedOnboardingReviewService.RowModelBinding binding,long expectedVersion) {
    boolean draft="DRAFT".equals(version.get("state"));
    if (!draft && binding==null) return;
    if (draft && expectedVersion!=((Number)version.get("lock_version")).longValue()) throw stale();
    var tenant=actor.tenantId();
    var source=(String)version.get("source_id");
    UUID id=(UUID)version.get("onboarding_version_id");
    var selection=JSON.<JsonNode>valueToTree(version.get("configuration")).at("/extractionProfile/selection");
    if (reference==null) {
      if (db.sql("select exists(select 1 from ouf_onboarding.row_csv_binding where practice_id=:v)")
          .param("v",id).query(Boolean.class).single()) throw stale();
      if (selection.has("unitProfileRef") && drafts.unit(tenant,source,selection.get("unitProfileRef")).isPresent())
        throw new IllegalArgumentException("ROW_PROFILE_REQUIRED");
      if (selection.has("fileProfileId") && drafts.fileUnit(tenant,source,selection.path("fileProfileId")))
        throw new IllegalArgumentException("ROW_PROFILE_REQUIRED");
      return;
    }
    JsonNode pin=JSON.valueToTree(reference.asMap());
    var rule=drafts.unit(tenant,source,pin).orElse(null);
    if (rule==null) {
      require(binding==null && !db.sql("select exists(select 1 from ouf_onboarding.row_csv_binding where practice_id=:v)")
          .param("v",id).query(Boolean.class).single(),"ROW_PROFILE_REQUIRED");
      return;
    }
    if ("table:0".equals(reference.unitRef())) {
      require(binding!=null && !binding.analysisId().equals(id.toString()),"ROW_BINDING");
      csv.bind(actor,id,source,pin,binding,expectedVersion,rule);
    }
    if (!draft) return;
    int lock=Math.toIntExact(((Number)version.get("lock_version")).longValue());
    var link=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("ruleHash",hash(rule));
    link.set("contracts",rule.required("contracts"));
    link.set("policy",rule.required("policy"));
    link.set("projections",rule.required("projections"));
    if (rule.has("relationshipPolicies")) link.set("relationshipPolicies",rule.required("relationshipPolicies"));
    link.set("nativeProjection",JSON.<JsonNode>valueToTree(version.get("configuration")).at("/extractionProfile/projection"));
    if ("table:0".equals(reference.unitRef())) {
      var analysis=binding.analysisId();
      csv.prepare(actor,version,files,rule,pin,UUID.fromString(analysis));
      var snap=csv.load(tenant,new Scope(id,UUID.fromString(analysis)),lock+1);
      require("PASS".equals(snap.state()) && snap.id()!=null,"VALUE_EVIDENCE_MISSING");
      link.put("practiceRef",id.toString()).put("expectedVersion",lock+1);
      link.set("model",snap.model());
      link.set("asset",snap.material().required("asset"));
      link.set("generation",snap.material().required("generation"));
    } else {
      var practice=archive.resolve(actor,reference.profileId());
      var analyses=db.sql("""
          select analysis_id from ouf_onboarding.row_model_batch where tenant_id=:t and practice_id=:p
          and analysis_id in (select analysis_id from ouf_onboarding.row_model_history where tenant_id=:t
             and practice_id=:p and material::jsonb #>> '{source,unitProfileRef,profileId}'=:pin)
          limit 2
          """).param("t",tenant).param("p",practice).param("pin",reference.profileId().toString()).query(UUID.class).list();
      require(analyses.size()==1,"ROW_AMBIGUOUS_PROFILE");
      var scope=new Scope(practice,analyses.getFirst());
      var approved=rows.read(actor,scope,null);
      require(RowV2.is(approved.material()) && "ATTESA_LOTTO".equals(approved.state())
          && RowDraft.current(approved.material(),rule),"NOT_APPROVED");
      link.put("practiceRef",practice.toString()).put("expectedVersion",approved.version());
      link.set("model",approved.material().get("model"));
      link.set("generation",approved.material().get("generation"));
    }
    link.put("profileHash",hash(link.at("/model/source")));
    require(pin.equals(link.at("/model/source/unitProfileRef")) && tenant.equals(link.at("/model/tenant").asText())
        && source.equals(link.at("/model/source/sourceId").asText()),"ROW_SCOPE");
    if (db.sql("""
        insert into ouf_onboarding.row_review_link(version_id,draft_version,tenant_id,subject_id,material)
        select :v,:l,:t,:u,:m from ouf_onboarding.onboarding_version
        where onboarding_version_id=:v and lock_version=:l and state='DRAFT' and created_at>=:since
        on conflict(version_id,draft_version) do update set material=excluded.material
        where row_review_link.material=excluded.material and row_review_link.tenant_id=:t and row_review_link.subject_id=:u
        """).param("v",id).param("l",lock).param("t",tenant).param("u",actor.subjectId()).param("m",canonical(link))
        .param("since",java.sql.Timestamp.from(Instant.parse(rule.required("eligibleFrom").asText()))).update()!=1) throw stale();
  }

  @SuppressWarnings("unchecked")
  Map<String,Object> attach(PrincipalContext actor,UUID version,long lock,Map<String,Object> config) {
    var link=db.sql("""
        select material from ouf_onboarding.row_review_link where version_id=:v and draft_version=:l
        and tenant_id=:t and subject_id=:u
        """).param("v",version).param("l",lock).param("t",actor.tenantId()).param("u",actor.subjectId())
        .query(String.class).optional();
    if (link.isEmpty()) {
      require(!config.containsKey("rowModel"),"ROW_PROFILE_REQUIRED");
      return config;
    }
    var marker=parse(link.get().getBytes(StandardCharsets.UTF_8));
    var nativeConfig=JSON.<ObjectNode>valueToTree(config);
    var type=nativeConfig.at("/semanticMapping/sourceType/typeCode").asText();
    var projection=nativeConfig.at("/extractionProfile/projection");
    require(projection.isObject() && projection.size()==1 && projection.has(type)
        && projection.equals(marker.required("nativeProjection")),"MODEL_PROJECTION");
    ((ObjectNode)projection).set(type,projection(marker.required("model"),projection.get(type)));
    periodicIdentity(marker,nativeConfig);
    attachRelationships(marker,nativeConfig);
    validateExtraction(marker,nativeConfig);
    Map<String,Object> copy=JSON.convertValue(nativeConfig,Map.class);
    copy.put("rowModel",JSON.convertValue(marker,Map.class));
    return copy;
  }

  static void periodicIdentity(JsonNode marker,ObjectNode config) {
    if (!"SCHEMA".equals(marker.at("/model/source/mode").textValue())) return;
    // Only an explicit resolution policy may supply a missing profile. A label is insufficient.
    var identity=marker.at("/policy/identity");
    if (identity.hasNonNull("strategyId") && identity.hasNonNull("strategyVersion") && identity.hasNonNull("policyRef")) {
      var udp=config.at("/extractionProfile/runtime/udp");
      require(udp.isObject() && (!udp.has("resolution") || identity.equals(udp.get("resolution"))),"ROW_EXECUTION_PINS");
      ((ObjectNode)udp).set("resolution",identity.deepCopy());
    }
    // UDP compares group keys in order. Never let a different native key hide behind the same mapping.
    var fields=config.at("/sourceObjectIdentityPolicy/sourceFields");
    if (fields.isArray()) {
      var paths=JSON.createArrayNode();
      for (var field:fields) {
        String name=field.asText();
        paths.add(name.startsWith("/")?name:"/"+name.replace("~","~0").replace("/","~1"));
      }
      require(!paths.isEmpty() && paths.equals(marker.at("/model/source/projection/key")),"ROW_IDENTITY_KEY");
    }
  }

  // Only the pinned profile may supply graph labels before the native configuration is hashed for THS.
  static void attachRelationships(JsonNode marker,ObjectNode config) {
    if (!marker.has("relationshipPolicies")) return;
    var labels=marker.required("relationshipPolicies");
    require(labels.isArray() && config.path("dataAccessPolicies").isArray(),"ACCESS_POLICY_REQUIRED");
    var policies=(ArrayNode)config.get("dataAccessPolicies");
    var targets=new HashSet<String>();
    for (var existing:policies) if ("RELATIONSHIP".equals(existing.path("scope").asText()))
      targets.add(existing.required("target").asText());
    for (var policy:labels) {
      require(policy.isObject() && "RELATIONSHIP".equals(policy.path("scope").textValue())
          && policy.path("target").isTextual() && !policy.path("target").asText().isBlank()
          && targets.add(policy.path("target").asText())
          && Set.of("OPEN","ANONYMOUS").contains(policy.path("label").asText()),"ACCESS_POLICY_REQUIRED");
      policies.add(policy.deepCopy());
    }
  }

  static Map<?,?> nativeProjection(Map<?,?> config,Map<?,?> extraction) {
    var link=ManagedReviewSnapshot.child(config,"rowModel");
    if (!RowV2.CONTRACT.equals(link.get("contract")) || !link.containsKey("nativeProjection")) return extraction;
    var copy=new LinkedHashMap<Object,Object>(extraction);
    copy.put("projection",link.get("nativeProjection"));
    return copy;
  }

  static ArrayNode projection(JsonNode model,JsonNode names) {
    var fields=JSON.createArrayNode();
    boolean csv="CSV".equals(model.at("/source/mode").asText());
    var declared=csv?RowModel.strings(model.at("/source/projection/header"))
        :SourceApiSchemaV2.layout(model.at("/source/projection"),true).columns.keySet();
    var unique=new HashSet<String>();
    require(names.isArray(),"MODEL_PROJECTION");
    for (var name:names) {
      require(name.isTextual(),"MODEL_PROJECTION");
      var field=name.asText();
      if (!csv) {
        String flat="/"+field.replace("~","~0").replace("/","~1");
        if (field.startsWith("/")) require(!declared.contains(flat),"MODEL_PROJECTION");
        else field=flat;
      }
      require(declared.contains(field) && unique.add(field),"MODEL_PROJECTION");
      fields.add(field);
    }
    var expected=JSON.createArrayNode();
    for (var leaf:model.at("/plan/leaves")) if ("INCLUDE".equals(leaf.path("action").asText())) {
      require(unique.containsAll(RowModel.strings(leaf.required("dependsOn"))),"EXCLUDED_DEPENDENCY");
      expected.add(leaf.required("field"));
    }
    require(expected.equals(fields),"MODEL_PROJECTION");
    return fields;
  }

  static void validateExtraction(JsonNode link,JsonNode config) {
    var model=link.required("model");
    var pin=model.at("/source/unitProfileRef");
    var selection=config.at("/extractionProfile/selection");
    if ("CSV".equals(model.at("/source/mode").asText()))
      require(pin.get("profileId").equals(selection.get("fileProfileId")),"ROW_SCOPE");
    else require(pin.equals(selection.get("unitProfileRef")),"ROW_SCOPE");
    var fields=JSON.createArrayNode();
    for (var leaf:model.at("/plan/leaves")) if ("INCLUDE".equals(leaf.path("action").asText())) fields.add(leaf.get("field"));
    var extraction=config.at("/extractionProfile/projection");
    var type=config.at("/semanticMapping/sourceType/typeCode").asText();
    boolean csv="CSV".equals(model.at("/source/mode").asText());
    var included=RowModel.strings(fields);
    var leaves=RowModel.index(model.at("/plan/leaves"),"field");
    var mapped=new HashSet<String>();
    for (var entry:config.at("/semanticMapping/propertyMappings")) {
      var field=entry.path("sourceField").textValue();
      require(field!=null,"MODEL_PROJECTION");
      if (!csv && !field.startsWith("/")) field="/"+field.replace("~","~0").replace("/","~1");
      require(mapped.add(field) && included.contains(field)
          && leaves.get(field).at("/target/propertyIri").equals(entry.get("targetPropertyIri")),"MODEL_PROJECTION");
    }
    require(mapped.equals(included) && extraction.size()==1 && fields.equals(extraction.get(type))
        && fields.equals(projection(model,link.required("nativeProjection").required(type))),"MODEL_PROJECTION");
    require(config.path("dataAccessPolicies").isArray() && !config.path("dataAccessPolicies").isEmpty(),"ACCESS_POLICY_REQUIRED");
    for (var policy:config.path("dataAccessPolicies"))
      require(Set.of("OPEN","ANONYMOUS").contains(policy.path("label").asText()),"ACCESS_POLICY_REQUIRED");
  }

  void live(Map<?,?> config,String tenant) {
    if (!config.containsKey("rowModel")) return;
    var link=JSON.<JsonNode>valueToTree(config.get("rowModel"));
    var release=semantic.catalog(tenant);
    if (!release.catalog().equals(link.at("/model/catalog")) || !release.generation().equals(link.get("generation"))) throw stale();
    profile(tenant,link);
    var scope=new Scope(UUID.fromString(link.required("practiceRef").asText()),UUID.fromString(link.at("/model/analysisId").asText()));
    int expected=link.required("expectedVersion").intValue();
    if ("SCHEMA".equals(link.at("/model/source/mode").asText())) {
      var head=archive.read(tenant,scope,null);
      if (head.version()!=expected || !link.get("model").equals(head.material().get("model"))) throw stale();
      archive.requireCurrent(scope,head);
      rows.verifyApproval(tenant,scope,head);
    } else {
      var saved=csv.load(tenant,scope,expected);
      if (!saved.model().equals(link.get("model"))) throw stale();
    }
  }

  private ObjectNode profile(String tenant,JsonNode link) {
    RowV2.negotiated(link);
    var rule=drafts.profile(tenant,link.at("/model/source"),link.at("/model/catalog"));
    require(hash(rule).equals(link.path("ruleHash").asText()) && hash(link.at("/model/source")).equals(link.path("profileHash").asText()) && rule.required("policy").equals(link.get("policy"))
        && rule.required("projections").equals(link.get("projections"))
        && rule.path("relationshipPolicies").equals(link.path("relationshipPolicies")),"ROW_PROFILE_REQUIRED");
    return rule;
  }

  record Seed(UUID id,Instant time) {}

  Seed seed(Map<String,Object> v,Optional<Map<String,Object>> cadence,boolean prepare) {
    if (cadence.isPresent()) return new Seed((UUID)cadence.get().get("publication_id"),
        Instant.parse((String)cadence.get().get("publication_time")));
    if (prepare) db.sql("""
        insert into ouf_onboarding.row_publication_seed(version_id,publication_id,publication_time,configuration_hash)
        select onboarding_version_id,:p,:time,configuration_hash from ouf_onboarding.onboarding_version
        where onboarding_version_id=:v and configuration_hash=:h and state='APPROVED' on conflict do nothing
        """).param("p",UUID.randomUUID()).param("time",Instant.now().toString()).param("v",v.get("onboarding_version_id"))
        .param("h",v.get("configuration_hash")).update();
    return db.sql("""
        select publication_id,publication_time from ouf_onboarding.row_publication_seed
        where version_id=:v and configuration_hash=:h
        """).param("v",v.get("onboarding_version_id")).param("h",v.get("configuration_hash"))
        .query((r,i)->new Seed(r.getObject(1,UUID.class),Instant.parse(r.getString(2)))).optional().orElseThrow(RowModelArchive::stale);
  }

  private ObjectNode candidate(String tenant,Map<String,Object> version,Map<String,Object> nativeBundle,boolean activating) {
    require(control!=null,"ROW_CONTROL_REQUIRED");
    control.requireRoutes(tenant,(String)version.get("source_id"));
    var config=JSON.<JsonNode>valueToTree(version.get("configuration"));
    var link=config.required("rowModel");
    var rule=profile(tenant,link);
    var model=(ObjectNode)link.required("model").deepCopy();
    var id=(UUID)version.get("onboarding_version_id");
    var scope=new Scope(UUID.fromString(link.required("practiceRef").asText()),UUID.fromString(model.required("analysisId").asText()));
    if (CodelistPractice.present(model)) {
      require(semantic.codesEnabled(),"ROW_COMPATIBILITY");
      CodelistPractice.requireProfile(rule);
    }
    var expected=link.required("expectedVersion").intValue();
    var source=(String)version.get("source_id");
    validateExtraction(link,config);
    require(!tenant.isBlank() && tenant.equals(model.path("tenant").asText()) && source.equals(model.at("/source/sourceId").asText())
        && JSON.valueToTree(RowV2.CONTRACTS).equals(rule.at("/readers/INGESTION"))
        && JSON.valueToTree(RowV2.CONTRACTS).equals(rule.at("/readers/UDP"))
        && rule.path("historyAccessible").isBoolean() && rule.path("historyAccessible").booleanValue(),"ROW_COMPATIBILITY");
    var decision=db.sql("""
        select d.decision_id,d.config_revision,d.challenge_id from ouf_onboarding.approval_decision d
        join ouf_onboarding.approval_challenge c on c.challenge_id=d.challenge_id
          and c.onboarding_version_id=:v and c.source_id=:s and c.configuration_hash=:h and c.status='CONFIRMED'
          and c.config_revision=d.config_revision and c.config_revision=:rev
        join ouf_onboarding.source src on src.source_id=c.source_id and src.status<>'DISABLED'
        join ouf_onboarding.managed_onboarding_review r on r.challenge_id=d.challenge_id
        join ouf_onboarding.row_review_link l on l.version_id=r.onboarding_version_id and l.tenant_id=r.tenant_id
        where d.onboarding_version_id=:v and r.onboarding_version_id=:v and d.target_hash=:h and r.configuration_hash=:h
          and r.tenant_id=:t and r.source_id=:s and d.decision='APPROVE' and r.readiness_phase=:phase
          and r.readiness_lease_until>clock_timestamp() and l.material=:m
        """).param("v",id).param("t",tenant).param("s",source).param("h",version.get("configuration_hash"))
        .param("phase",activating?"ACTIVATING":"CHECKING_IDENTITY")
        .param("rev",OnboardingService.periodic(version)?((Number)version.get("version")).longValue()
            :((Number)version.get("lock_version")).longValue()-1)
        .param("m",canonical(link)).query().singleRow();
    var decisionId=decision.get("decision_id").toString();
    var revision=((Number)decision.get("config_revision")).longValue();
    var ths=JSON.createObjectNode().put("channel","THS");
    JsonNode manifest;
    if ("CSV".equals(model.at("/source/mode").asText())) {
      var snap=csv.load(tenant,scope,expected);
      require(id.equals(scope.practiceRef()) && snap.model().equals(model) && snap.material().get("generation").equals(link.get("generation"))
          && snap.material().required("asset").equals(link.get("asset")) && "PASS".equals(snap.state()),"NOT_APPROVED");
      manifest=snap.manifest();
      ths.put("decisionId",decisionId).put("configurationHash",version.get("configuration_hash").toString());
      ((ObjectNode)model.required("result")).putObject("approval").put("channel","THS").put("receiptRef","ths:row-model:"+decisionId)
          .put("basisHash",RowModel.binding(model).path("basisHash").asText()).put("rulesHash",hash(model.at("/result/rules")));
    } else {
      if (activating) db.sql("select pg_advisory_xact_lock(hashtextextended(:k,0))").param("k","api-conversation:practice:"+scope.practiceRef()).query().singleRow();
      var current=archive.read(tenant,scope,null);
      require(current.version()==expected && model.equals(current.material().get("model"))
          && current.material().get("generation").equals(link.get("generation")),"NOT_APPROVED");
      archive.requireCurrent(scope,current);
      rows.verifyApproval(tenant,scope,current);
      manifest=current.material().required("manifest");
      ths.put("decisionId",current.id().toString()).put("version",current.version());
      ths.set("configurationHash",current.material().at("/decision/configurationHash"));
    }
    var nativeDoc=JSON.<JsonNode>valueToTree(nativeBundle);
    require(nativeDoc.required("configurationHash").asText().equals(version.get("configuration_hash"))
        && source.equals(nativeDoc.at("/source/sourceId").asText())
        && id.toString().equals(nativeDoc.path("createdFromOnboardingVersion").asText()),"ROW_SCOPE");
    var ref=SourceApiCadence.publicationRef(nativeBundle);
    var binding=JSON.createObjectNode().put("tenant",tenant).put("sourceId",source)
        .put("typeCode",nativeDoc.at("/objectTypes/0/typeCode").asText()).put("bundleRef",ref)
        .put("bundleVersion",nativeDoc.path("bundleVersion").asText());
    var mode=nativeDoc.at("/changeRepresentationProfile/mode").asText();
    require("FULL_SNAPSHOT".equals(mode) && mode.equals(rule.at("/policy/changeRepresentation").asText()),"ROW_CHANGE_PROFILE");
    var execution=nativeDoc.at("/extractionProfile/runtime/execution");
    var schema=nativeDoc.at("/objectTypes/0/schemaRef");
    require(nativeDoc.path("objectTypes").size()==1 && schema.isTextual() && !schema.asText().isBlank()
        && schema.equals(execution.get("sourceSchemaRef")) && schema.equals(config.at("/bundle/schemaRef"))
        && schema.equals(rule.get("sourceSchemaRef"))
        && rule.at("/policy/authority").equals(execution.get("authorityPolicyRef"))
        && rule.at("/policy/authority").equals(nativeDoc.at("/extractionProfile/runtime/udp/materialization/policyRef")),
        "ROW_EXECUTION_PINS");
    var pins=new MappingBundleCompiler.Publication(binding,id.toString(),version.get("configuration_hash").toString(),
        revision,link.required("generation").textValue(),
        nativeDoc.at("/objectTypes/0/schemaRef").asText(),rule.at("/policy/authority").textValue(),mode,link.get("projections"));
    var artifact=MappingBundleCompiler.compile(model,manifest,pins);
    executionPins(nativeDoc,artifact,manifest);
    var candidate=envelope(nativeDoc,artifact,model,manifest,ths,decisionId,decision.get("challenge_id").toString());
    if(link.has("asset")) candidate.set("asset",link.get("asset"));
    return candidate;
  }

  static void executionPins(JsonNode publication,JsonNode mapping,JsonNode manifest) {
    executionPins(publication,mapping,manifest,false);
  }

  static void executionPins(JsonNode publication,JsonNode mapping,JsonNode manifest,boolean enabled) {
    var runtime=publication.at("/extractionProfile/runtime");
    var execution=runtime.path("execution");
    var adapter=execution.path("adapterProfileRef").asText();
    require(manifest.required("publicationSetId").equals(execution.get("semanticPublicationSetRef"))
        && mapping.at("/source/sourceSchemaRef").equals(execution.get("sourceSchemaRef"))
        && mapping.required("authorityPolicyRef").equals(execution.get("authorityPolicyRef"))
        && mapping.required("authorityPolicyRef").equals(runtime.at("/udp/materialization/policyRef")),"ROW_EXECUTION_PINS");
    if ("collection:0".equals(mapping.at("/source/unitProfileRef/unitRef").asText())) {
      require(SourceApiCompilation.ADAPTER_PROFILE_REF.equals(adapter)
          && SourceApiCompilation.ADAPTER_ID.equals(execution.path("adapterId").asText())
          && SourceApiCompilation.ACQUISITION_MODE.equals(execution.path("acquisitionMode").asText())
          && "COLLECTION".equals(runtime.path("unitKind").asText())
          && "collection:0".equals(runtime.path("unitRef").asText())
          && "ONE_ITEM_ONE_SOURCE_OBJECT".equals(runtime.path("recordModel").asText())
          && mapping.at("/scope/sourceId").equals(execution.get("sourceSchemaId"))
          && mapping.at("/source/schemaVersion").equals(execution.get("sourceSchemaVersion"))
          && runtime.at("/readParameters/api/schemaVersion").equals(execution.get("sourceSchemaVersion"))
          && runtime.at("/readParameters/api/fieldsSha256").asText().matches("[a-f0-9]{64}")
          && runtime.at("/readParameters/api/collection").equals(publication.at("/extractionProfile/selection/collection"))
          && runtime.at("/readParameters/api").isObject()
          && runtime.required("readParameters").equals(execution.get("readParameters")),"ROW_EXECUTION_PINS");
    } else require("adapter://managed-tabular/1".equals(adapter)
        && "INTERNAL_MANAGED_CSV".equals(execution.path("acquisitionMode").asText())
        && "managed-tabular-v1".equals(execution.path("adapterId").asText()),"ROW_EXECUTION_PINS");
    if (RowV2.columnPolicy(mapping)) {
      boolean local=enabled && RowLocalKey.present(mapping);
      if(local) validateExtraction(publication,mapping,runtime.path("udp"));
      else if(RowCsvNumbers.numbered(mapping)) require(sourceResolution(mapping,runtime.path("udp")),"ROW_EXECUTION_PINS");
      try { accessPins(publication,mapping,runtime.path("udp"),local); }
      catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("ROW_EXECUTION_PINS"); }
      return;
    }
    var properties=RowModel.index(runtime.at("/udp/materialization/properties"),"propertyIri");
    var expected=new HashSet<String>();
    var csvTargets="CSV".equals(mapping.at("/source/mode").asText()) ? new RowCsvCompiler.PropertyIndex() : null;
    for (var leaf:mapping.required("include")) {
      String iri=leaf.at("/target/propertyIri").asText();
      var rule=properties.get(iri);
      if(csvTargets!=null && !csvTargets.add(leaf))
        require(RowCsvCompiler.materializedType(leaf).equals(rule.path("datatype").asText()),"ROW_EXECUTION_PINS");
      expected.add(iri);
      require(rule!=null && iri.equals(rule.path("sourceField").asText())
          && !rule.path("datatype").asText().isBlank() && leaf.required("dataAccessLabel").equals(rule.get("accessLabel"))
          && RowModel.strings(rule.required("authorityOrder")).contains(mapping.at("/scope/sourceId").asText()),
          "ROW_EXECUTION_PINS");
    }
    require(properties.keySet().equals(expected),"ROW_EXECUTION_PINS");
    for (var node:mapping.required("nodes")) for (var edge:node.required("path")) {
      int count=0;
      for (var policy:publication.required("dataAccessPolicies"))
        if ("RELATIONSHIP".equals(policy.path("scope").asText()) && edge.required("propertyIri").equals(policy.get("target"))
            && Set.of("OPEN","ANONYMOUS").contains(policy.path("label").asText())) count++;
      require(count==1,"ROW_EXECUTION_PINS");
    }
  }

  /** The identity comes from the acquisition: no property of the row is looked up. */
  private static boolean sourceResolution(JsonNode mapping,JsonNode udp) {
    var resolution=udp.path("resolution");
    return resolution.size()==4 && "SOURCE".equals(resolution.path("strategyId").textValue())
        && "1".equals(resolution.path("strategyVersion").textValue())
        && mapping.required("authorityPolicyRef").equals(resolution.get("policyRef"))
        && mapping.at("/roots/record").equals(resolution.get("canonicalType"));
  }

  // CHECK from the managed CSV compiler. Generic publication keeps its own projection contract.
  private static void validateExtraction(JsonNode publication,JsonNode mapping,JsonNode udp) {
    final String error="ROW_EXECUTION_PINS";
    require(sourceResolution(mapping,udp),RowLocalKey.RESOLUTION);
    require("FULL_SNAPSHOT".equals(mapping.path("changeRepresentationProfile").textValue())
        && "FULL_SNAPSHOT".equals(publication.at("/changeRepresentationProfile/mode").textValue())
        && "CSV".equals(mapping.at("/source/mode").textValue())
        && mapping.at("/source/unitProfileRef").equals(publication.at("/extractionProfile/selection/unitProfileRef"))
        && JSON.createArrayNode().add("$managedRowOrdinal").equals(publication.at("/sourceObjectIdentityPolicy/sourceFields")),error);
    var fields=JSON.createArrayNode();
    var expected=JSON.createArrayNode();
    var iris=new HashSet<String>();
    for(var leaf:mapping.required("include")) {
      fields.add(leaf.required("field"));
      if(RowLocalKey.technical(leaf)) continue;
      String iri=leaf.at("/target/propertyIri").asText();
      require(!iri.isBlank(),error);
      iris.add(iri);
      expected.addObject().put("sourceField",leaf.path("field").asText())
          .put("targetPropertyIri",iri).put("transform",leaf.path("reader").asText());
    }
    var projection=publication.at("/extractionProfile/projection");
    require(projection.size()==1 && fields.equals(projection.get(mapping.at("/scope/typeCode").asText())),error);
    require(expected.equals(publication.at("/semanticMapping/propertyMappings")),RowLocalKey.MATERIALIZED);
    for(var property:udp.at("/materialization/properties"))
      require(iris.contains(property.path("propertyIri").textValue()),RowLocalKey.MATERIALIZED);
    for(var policy:publication.path("dataAccessPolicies")) if("PROPERTY".equals(policy.path("scope").textValue()))
      require(iris.contains(policy.path("target").textValue()),RowLocalKey.MATERIALIZED);
  }

  private static void accessPins(JsonNode publication,JsonNode mapping,JsonNode udp,boolean local) {
    final String error="ROW_EXECUTION_PINS";
    RowV2.csvAccess(mapping,false);
    boolean confirmed=RowCsvLinks.confirmed(mapping);
    var expected=confirmed?RowCsvLinks.labels(mapping,true):Map.<String,String>of();
    require(!confirmed || expected.containsValue("OPEN"),error);
    var properties=RowModel.index(udp.at("/materialization/properties"),"propertyIri");
    var policies=new HashMap<List<String>,String>();
    for (var policy:publication.required("dataAccessPolicies")) {
      var key=List.of(policy.path("scope").asText(),policy.path("target").asText());
      require(policies.put(key,policy.path("label").asText())==null,error);
    }
    var seen=new HashSet<String>();
    var targets=new RowCsvCompiler.PropertyIndex();
    String geometry=null;
    for (var leaf:mapping.required("include")) {
      if(local && RowLocalKey.technical(leaf)) continue;
      String iri=leaf.at("/target/propertyIri").asText(), label=leaf.required("dataAccessLabel").asText();
      var rule=properties.get(iri);
      if(!targets.add(leaf)) {
        require(RowCsvCompiler.materializedType(leaf).equals(rule.path("datatype").asText()),error);
        continue;
      }
      seen.add(iri);
      require(rule!=null && iri.equals(rule.path("sourceField").asText())
          && !rule.path("datatype").asText().isBlank() && label.equals(rule.path("accessLabel").asText())
          && label.equals(policies.remove(List.of("PROPERTY",iri)))
          && RowModel.strings(rule.required("authorityOrder")).contains(mapping.at("/scope/sourceId").asText()),error);
      boolean point="POINT_FROM_LAT_LON_V1".equals(leaf.at("/constructor/constructorId").asText());
      require(point==ValueReader.DATATYPES.get("geometry").equals(rule.path("datatype").asText()),error);
      if (point) {
        require(geometry==null && iri.equals(udp.at("/spatial/geometry/sourceField").asText())
            && label.equals(udp.at("/spatial/geometry/accessLabel").asText()),error);
        geometry=iri;
      }
    }
    require(properties.keySet().equals(seen) && (geometry==null)==udp.at("/spatial/geometry").isMissingNode(),error);
    var links=new HashSet<String>();
    for (var node:mapping.required("nodes")) for (var edge:node.required("path")) {
      String iri=edge.required("propertyIri").asText();
      if (links.add(iri)) require(expected.getOrDefault(iri,"RESTRICTED").equals(policies.remove(List.of("RELATIONSHIP",iri))),error);
    }
    require(policies.isEmpty(),error);
  }

  static ObjectNode envelope(JsonNode nativeDoc,JsonNode artifact,JsonNode model,JsonNode manifest,
                             ObjectNode ths,String decisionId,String challengeId) {
    RowCsvLinks.paired(artifact,ths,model);
    var candidate=JSON.createObjectNode();
    candidate.set("publication",nativeDoc);
    candidate.set("mapping",artifact);
    var proof=candidate.putObject("evidence");
    proof.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
    if (CodelistPractice.present(artifact)) {
      CodelistProfiles.expect(nativeDoc,CodelistProfiles.profile(artifact));
      CodelistProfiles.attach(proof,artifact);
    }
    for (String key:List.of("scope","bundleHash","onboardingVersionId","configRevision","configurationHash",
        "generation","authorityPolicyRef","changeRepresentationProfile")) proof.set(key,artifact.required(key));
    proof.set("sourceSchemaRef",artifact.at("/source/sourceSchemaRef"));
    proof.set("model",model);
    proof.set("manifest",manifest);
    var receipt=model.at("/result/approval/receiptRef").asText();
    require(receipt.equals("ths:row-model:"+ths.path("decisionId").asText()),"NOT_APPROVED");
    proof.put("receiptRef",receipt);
    proof.set("thsApproval",ths.put("receiptRef",receipt));
    var decision=proof.putObject("nativeDecision").put("decisionId",decisionId).put("decision","APPROVE")
        .put("challengeId",challengeId);
    for (String key:List.of("onboardingVersionId","configRevision","configurationHash"))
      decision.set(key,artifact.required(key));
    return candidate;
  }

  // Remote operations are outside the final publication transaction and its locks.
  void check(String tenant,ManagedOnboardingReviewService.ActivationClaim claim,UUID publication,
             Map<String,Object> version,Map<String,Object> nativeBundle) {
    var candidate=candidate(tenant,version,nativeBundle,false);
    var digest=hash(candidate);
    ArrayNode proofs;
    if ("SCHEMA".equals(candidate.at("/mapping/source/mode").textValue())) {
      require(preflight!=null,"ROW_PREFLIGHT_REQUIRED");
      var frozen=preflight.deliver(tenant,publication,candidate,claim);
      proofs=gateway.attestPeriodic(tenant,frozen,()->preflight.valid(tenant,publication,frozen,claim));
    } else proofs=gateway.attest(tenant,candidate);
    live(claim.configuration(),tenant);
    var evidence=(ObjectNode)candidate.required("evidence");
    evidence.set("attestations",proofs);
    var body=canonical(evidence);
    require(body.getBytes(StandardCharsets.UTF_8).length<=MAX_BYTES,"ROW_SIZE");
    if (db.sql("""
        insert into ouf_onboarding.row_mapping_check(challenge_id,generation,candidate_hash,archive,publication_id)
        select challenge_id,readiness_generation,:h,:body,:p from ouf_onboarding.managed_onboarding_review
          where challenge_id=:c and readiness_generation=:g and readiness_phase='CHECKING_IDENTITY'
            and readiness_lease_until>clock_timestamp() and configuration_hash=:cfg and tenant_id=:t
        on conflict do nothing
        """).param("c",claim.challenge()).param("g",claim.generation()).param("cfg",claim.hash()).param("t",tenant)
        .param("h",digest).param("p",publication).param("body",body).update()!=1) throw stale();
  }

  void publish(String tenant,UUID publication,Map<String,Object> version,Map<String,Object> nativeBundle) {
    var candidate=candidate(tenant,version,nativeBundle,true);
    var evidence=candidate.required("evidence");
    var stored=db.sql("""
        select a.archive from ouf_onboarding.row_mapping_check a
        join ouf_onboarding.managed_onboarding_review r on r.challenge_id=a.challenge_id and r.readiness_generation=a.generation
        where a.publication_id=:p and a.candidate_hash=:h and r.onboarding_version_id=:v
          and r.readiness_phase='ACTIVATING' and r.readiness_lease_until>clock_timestamp()
        """).param("p",publication).param("h",hash(candidate)).param("v",version.get("onboarding_version_id"))
        .query(String.class).optional().orElseThrow(RowModelArchive::stale);
    var checked=parse(stored.getBytes(StandardCharsets.UTF_8));
    var artifact=candidate.required("mapping");
    var proofs=checked.remove("attestations");
    RowGateway.verify(proofs,artifact);
    Instant installUntil=Instant.parse(proofs.at("/1/expiresAt").asText());
    if ("SCHEMA".equals(artifact.at("/source/mode").textValue())) {
      require(preflight!=null,"ROW_PREFLIGHT_REQUIRED");
      var frozen=preflight.read(tenant,artifact.at("/scope/sourceId").textValue(),publication);
      require(frozen.acknowledged() && canonical(candidate).equals(canonical(frozen.candidate())),"ROW_PREFLIGHT_REQUIRED");
      RowPeriodicGrant.verifyAttestations(proofs,frozen.candidate(),frozen.facts());
      installUntil=Collections.min(List.of(installUntil,RowPeriodicGrant.instant(proofs.get(0),"expiresAt"),
          RowPeriodicGrant.instant(frozen.facts(),"expiresAt")));
    }
    require(canonical(checked).equals(canonical(evidence)),"ROW_COMPATIBILITY");
    archivePublication(tenant,publication,candidate,proofs,installUntil,JSON.<JsonNode>valueToTree(version.get("configuration")).at("/rowModel/asset"));
  }

  void archivePublication(String tenant,UUID publication,ObjectNode candidate,JsonNode proofs,Instant installUntil,JsonNode asset) {
    var evidence=candidate.required("evidence");
    var artifact=candidate.required("mapping");
    var model=evidence.required("model");
    var manifest=evidence.required("manifest");
    var source=artifact.at("/scope/sourceId").asText();
    var ref=artifact.at("/scope/bundleRef").asText();
    String body=canonical(artifact);
    require(body.getBytes(StandardCharsets.UTF_8).length<=MAX_BYTES,"ROW_SIZE");
    db.sql("""
        insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
          bundle_hash,receipt_ref,artifact,approved_model,manifest)
        values(:ref,:id,:t,:s,:a,:h,:r,:b,:m,:manifest)
        """).param("ref",ref).param("id",publication).param("t",tenant).param("s",source).param("a",UUID.fromString(model.required("analysisId").asText()))
        .param("h",artifact.required("bundleHash").asText()).param("r",model.at("/result/approval/receiptRef").asText())
        .param("b",body).param("m",canonical(model)).param("manifest",canonical(manifest)).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_outbox(publication_id,bundle_ref,bundle_hash)
        values(:id,:ref,:h)
        """).param("id",publication).param("ref",ref).param("h",artifact.required("bundleHash").asText()).update();
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
          stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until)
        values(:id,:tenant,:source,:ref,'ONBOARDING','PUBLISH',:stream,1,:version,:revision,:decision,true,
          clock_timestamp(),least(clock_timestamp()+interval '24 hours',:until))
        """).param("id",publication).param("tenant",tenant).param("source",source).param("ref",ref)
        .param("until",java.sql.Timestamp.from(installUntil))
        .param("stream","PUBLISH:"+ref).param("version",UUID.fromString(artifact.required("onboardingVersionId").asText()))
        .param("revision",artifact.required("configRevision").longValue())
        .param("decision",evidence.at("/nativeDecision/decisionId").asText()).update();
    ((ObjectNode)evidence).set("attestations",proofs);
    var install=RowLotCommands.install(UUID.randomUUID(),candidate,asset);
    RowLotCommands.enqueue(db,install,"INSTALL",ref,installUntil);
  }
}
