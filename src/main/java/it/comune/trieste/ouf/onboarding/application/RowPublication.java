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

  RowPublication(JdbcClient db,RowDraft drafts,RowModelArchive archive,RowModelService rows,RowSemantic semantic,RowFileReview csv) {
    this.db=db;
    this.drafts=drafts;
    this.archive=archive;
    this.rows=rows;
    this.semantic=semantic;
    this.csv=csv;
  }

  // This phase runs outside the managed-review transaction. All remote evidence is pinned before the challenge.
  void prepare(PrincipalContext actor,Map<String,Object> version,ManagedFileService files,SourceUnitProfiles.Reference reference) {
    if (!"DRAFT".equals(version.get("state"))) return;
    var tenant=actor.tenantId();
    var source=(String)version.get("source_id");
    UUID id=(UUID)version.get("onboarding_version_id");
    var selection=JSON.<JsonNode>valueToTree(version.get("configuration")).at("/extractionProfile/selection");
    if (reference==null) {
      if (selection.has("unitProfileRef") && drafts.unit(tenant,source,selection.get("unitProfileRef")).isPresent())
        throw new IllegalArgumentException("ROW_PROFILE_REQUIRED");
      return;
    }
    JsonNode pin=JSON.valueToTree(reference.asMap());
    var rule=drafts.unit(tenant,source,pin).orElse(null);
    if (rule==null) return;
    int lock=Math.toIntExact(((Number)version.get("lock_version")).longValue());
    var link=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("profileHash",hash(rule));
    link.set("contracts",rule.required("contracts"));
    link.set("policy",rule.required("policy"));
    link.set("projections",rule.required("projections"));
    if ("table:0".equals(reference.unitRef())) {
      csv.prepare(actor,version,files,rule,pin);
      var analysis=JSON.<JsonNode>valueToTree(version.get("configuration")).at("/rowModel/analysisId").asText();
      var snap=csv.load(tenant,new Scope(id,UUID.fromString(analysis)),lock+1);
      require("PASS".equals(snap.state()) && snap.id()!=null,"VALUE_EVIDENCE_MISSING");
      link.put("practiceRef",id.toString()).put("expectedVersion",lock+1);
      link.set("model",snap.model());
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
          && hash(rule).equals(approved.material().path("profileHash").asText()),"NOT_APPROVED");
      link.put("practiceRef",practice.toString()).put("expectedVersion",approved.version());
      link.set("model",approved.material().get("model"));
      link.set("generation",approved.material().get("generation"));
    }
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
    validateExtraction(marker,JSON.valueToTree(config));
    var copy=new LinkedHashMap<>(config);
    copy.put("rowModel",JSON.convertValue(marker,Map.class));
    return copy;
  }

  private static void validateExtraction(JsonNode link,JsonNode config) {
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
    require(extraction.size()==1 && fields.equals(extraction.get(type)),"MODEL_PROJECTION");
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
    require(hash(rule).equals(link.path("profileHash").asText()) && rule.required("policy").equals(link.get("policy"))
        && rule.required("projections").equals(link.get("projections")),"ROW_PROFILE_REQUIRED");
    return rule;
  }

  // Called in OnboardingService.activate. Any failure rolls back the native publication and projections as well.
  void publish(String tenant,UUID publication,Map<String,Object> version,Map<String,Object> nativeBundle) {
    var config=JSON.<JsonNode>valueToTree(version.get("configuration"));
    var link=config.required("rowModel");
    var rule=profile(tenant,link);
    var model=(ObjectNode)link.required("model").deepCopy();
    var id=(UUID)version.get("onboarding_version_id");
    var scope=new Scope(UUID.fromString(link.required("practiceRef").asText()),UUID.fromString(model.required("analysisId").asText()));
    var expected=link.required("expectedVersion").intValue();
    var source=(String)version.get("source_id");
    validateExtraction(link,config);
    require(!tenant.isBlank() && tenant.equals(model.path("tenant").asText()) && source.equals(model.at("/source/sourceId").asText())
        && JSON.valueToTree(RowV2.CONTRACTS).equals(rule.at("/readers/INGESTION"))
        && JSON.valueToTree(RowV2.CONTRACTS).equals(rule.at("/readers/UDP"))
        && rule.path("historyAccessible").isBoolean() && rule.path("historyAccessible").booleanValue(),"ROW_COMPATIBILITY");
    var decision=db.sql("""
        select d.decision_id from ouf_onboarding.approval_decision d
        join ouf_onboarding.managed_onboarding_review r on r.challenge_id=d.challenge_id
        join ouf_onboarding.row_review_link l on l.version_id=r.onboarding_version_id and l.tenant_id=r.tenant_id
        where d.onboarding_version_id=:v and r.onboarding_version_id=:v and d.target_hash=:h and r.configuration_hash=:h
          and r.tenant_id=:t and r.source_id=:s and d.decision='APPROVE' and r.readiness_phase='ACTIVATING'
          and r.readiness_lease_until>clock_timestamp() and l.material=:m
        """).param("v",id).param("t",tenant).param("s",source).param("h",version.get("configuration_hash"))
        .param("m",canonical(link)).query(UUID.class).single();
    JsonNode manifest;
    if ("CSV".equals(model.at("/source/mode").asText())) {
      var snap=csv.load(tenant,scope,expected);
      require(id.equals(scope.practiceRef()) && snap.model().equals(model) && snap.material().get("generation").equals(link.get("generation"))
          && "PASS".equals(snap.state()),"NOT_APPROVED");
      manifest=snap.manifest();
      ((ObjectNode)model.required("result")).putObject("approval").put("channel","THS").put("receiptRef","ths:row-model:"+decision)
          .put("basisHash",RowModel.binding(model).path("basisHash").asText()).put("rulesHash",hash(model.at("/result/rules")));
    } else {
      db.sql("select pg_advisory_xact_lock(hashtextextended(:k,0))").param("k","api-conversation:practice:"+scope.practiceRef()).query().singleRow();
      var current=archive.read(tenant,scope,null);
      require(current.version()==expected && model.equals(current.material().get("model"))
          && current.material().get("generation").equals(link.get("generation")),"NOT_APPROVED");
      archive.requireCurrent(scope,current);
      rows.verifyApproval(tenant,scope,current);
      manifest=current.material().required("manifest");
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
    require(mode.equals(rule.at("/policy/changeRepresentation").asText()),"ROW_CHANGE_PROFILE");
    var pins=new MappingBundleCompiler.Publication(binding,id.toString(),version.get("configuration_hash").toString(),
        ((Number)version.get("version")).longValue(),link.required("generation").textValue(),
        nativeDoc.at("/objectTypes/0/schemaRef").asText(),rule.at("/policy/authority").textValue(),mode,link.get("projections"));
    var artifact=MappingBundleCompiler.compile(model,manifest,pins);
    String body=canonical(artifact);
    require(body.getBytes(StandardCharsets.UTF_8).length<=MAX_BYTES,"ROW_SIZE");
    db.sql("""
        insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
          bundle_hash,receipt_ref,artifact,approved_model,manifest)
        values(:ref,:id,:t,:s,:a,:h,:r,:b,:m,:manifest)
        """).param("ref",ref).param("id",publication).param("t",tenant).param("s",source).param("a",scope.analysisId())
        .param("h",artifact.required("bundleHash").asText()).param("r",model.at("/result/approval/receiptRef").asText())
        .param("b",body).param("m",canonical(model)).param("manifest",canonical(manifest)).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_outbox(publication_id,bundle_ref,bundle_hash)
        values(:id,:ref,:h)
        """).param("id",publication).param("ref",ref).param("h",artifact.required("bundleHash").asText()).update();
  }
}
