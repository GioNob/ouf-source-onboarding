package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import static it.comune.trieste.ouf.onboarding.application.RowModelArchive.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.nio.charset.StandardCharsets;
import java.time.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
class RowFileReview {
  static final String EVIDENCE="ouf.onboarding.row-model.evidence.read";
  private final JdbcClient db;
  private final RowSemantic semantic;
  private final RowDraft drafts;
  private final AuthorizationPolicyRegistry grants;
  private final ObjectProvider<ManagedFileStagingStore> storage;
  private final String client;

  RowFileReview(JdbcClient db,RowSemantic semantic,RowDraft drafts,AuthorizationPolicyRegistry grants,
                ObjectProvider<ManagedFileStagingStore> storage,@Value("${ouf.onboarding.row-model.semantic-client:}") String client) {
    this.db=db;
    this.semantic=semantic;
    this.drafts=drafts;
    this.grants=grants;
    this.storage=storage;
    this.client=client;
  }

  void bind(PrincipalContext actor,UUID practice,String source,JsonNode pin,
            ManagedOnboardingReviewService.RowModelBinding binding,long lock,JsonNode rule) {
    require("table:0".equals(pin.path("unitRef").asText()) && actor.actorType()==PrincipalContext.ActorType.HUMAN
        && actor.scopes().contains(ManagedOnboardingReviewService.PREPARE),"ROW_BINDING");
    var analysis=UUID.fromString(binding.analysisId());
    var digest=hash(JSON.createArrayNode().add(actor.tenantId()).add(actor.issuer()).add(actor.subjectId())
        .add(binding.batchId()).add(practice.toString()).add(lock).add(pin).add(binding.analysisId()).add(source).add(hash(rule)));
    db.sql("""
        insert into ouf_onboarding.row_csv_binding(practice_id,tenant_id,issuer,subject_id,batch_id,analysis_id,
            unit_pin,draft_version,binding_hash)
        select :p,:t,:i,:u,:b,:a,:pin,:l,:h from ouf_onboarding.onboarding_version
        where onboarding_version_id=:p and source_id=:s and state='DRAFT' and lock_version=:l and created_at>=:since
        on conflict do nothing
        """).param("p",practice).param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId())
        .param("b",binding.batchId()).param("a",analysis).param("pin",canonical(pin)).param("l",lock)
        .param("h",digest).param("s",source).param("since",java.sql.Timestamp.from(Instant.parse(rule.required("eligibleFrom").asText()))).update();
    if (!db.sql("select exists(select 1 from ouf_onboarding.row_csv_binding where practice_id=:p and binding_hash=:h)")
        .param("p",practice).param("h",digest).query(Boolean.class).single())
      throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
  }

  // The managed review version is the practice fence. Reuse the model ID assigned upstream.
  void prepare(PrincipalContext actor,Map<String,Object> version,ManagedFileService files,ObjectNode rule,JsonNode pin,UUID analysis) {
    String tenant=actor.tenantId(), source=(String)version.get("source_id");
    UUID practice=(UUID)version.get("onboarding_version_id");
    var config=JSON.<JsonNode>valueToTree(version.get("configuration"));
    var scope=new Scope(practice,analysis);
    require("table:0".equals(pin.path("unitRef").asText()),"VALUE_EVIDENCE_MISSING");
    var file=files.resolve(null,null,null,SourceUnitProfiles.Reference.parse(pin),tenant,actor.subjectId(),false);
    var asset=files.asset(file.assetId());
    var src=rule.required("source");
    require("CSV".equals(src.path("mode").asText()) && source.equals(src.path("sourceId").asText())
        && pin.equals(src.get("unitProfileRef")) && file.assetId().toString().equals(config.at("/extractionProfile/selection/assetId").asText())
        && "PROFILED".equals(asset.get("status")) && asset.get("content_hash").equals(src.at("/observed/fileHash").asText())
        && asset.get("staging_ref").equals(config.at("/extractionProfile/runtime/stagingRef").asText()),"CSV_HASH");
    RowSchema.V2.part("source",src);
    var release=semantic.catalog(tenant);
    require(drafts.profile(tenant,src,release.catalog()).equals(rule) && release.generation().isTextual(),"ROW_PROFILE_REQUIRED");
    var material=JSON.createObjectNode().put("revision",0);
    material.set("catalog",release.catalog());
    material.set("generation",release.generation());
    material.set("source",src);
    material.set("pending",RowDraft.first(analysis,material,rule));
    var frozen=RowCsv.freeze(material.get("pending"),storage.getObject().get((String)asset.get("staging_ref")),RowCsvChoices.NONE);
    // This review cannot show a row that waits.
    require(RowCsvRows.counts(material.at("/pending/plan"),frozen.asset().get("rowGroups")).held()==0,"GROUP_MISSING");
    var columns=frozen.columns();
    material.set("asset",frozen.asset());
    require(SourceApiSchemaV2.fingerprint(src.get("schemaVersion").asText(),src.get("projection")).equals(src.get("schemaHash").asText()),
        "SCHEMA_HASH");
    RowCodelist.verifyDraft(material.get("pending"),rule,release,columns,semantic);
    if (!semantic.catalog(tenant).matches(material)) throw stale();
    int expected=Math.addExact(Math.toIntExact(((Number)version.get("lock_version")).longValue()),1);
    db.sql("""
        insert into ouf_onboarding.row_csv_review(tenant_id,practice_id,analysis_id,source_id,asset_id,
              expected_version,material,material_hash,evidence_hash)
        select :t,:p,:a,:s,:asset,:v,:m,:h,:eh from ouf_onboarding.onboarding_version
        where onboarding_version_id=:p and source_id=:s and state='DRAFT' and lock_version=:v-1 and created_at>=:since
        on conflict do nothing
        """).param("t",tenant).param("p",practice).param("a",analysis).param("s",source).param("asset",file.assetId())
        .param("v",expected).param("m",canonical(material)).param("h",hash(material)).param("eh",hash(columns))
        .param("since",java.sql.Timestamp.from(Instant.parse(rule.required("eligibleFrom").asText()))).update();
    var pending=load(tenant,scope,expected);
    require(material.equals(pending.material()),"ROW_PENDING_BASIS");
    if (pending.id()!=null) {
      require(pending.model().path("result").has("binding") && RowDraft.basis(pending.model()).equals(material.get("pending")),"ROW_PENDING_BASIS");
      RowModel.validate(pending.model(),pending.manifest());
      return;
    }
    var request=JSON.createObjectNode().put("practiceRef",practice.toString()).put("analysisId",analysis.toString())
        .put("expectedVersion",expected);
    request.set("basis",material.get("pending"));
    var reply=semantic.assess(tenant,request);
    var recorded=load(tenant,scope,expected);
    require(recorded.id()!=null && reply!=null && reply.size()==3 && reply.path("version").isIntegralNumber() && recorded.id().toString().equals(reply.path("receiptRef").asText())
        && reply.path("version").asLong()==expected+1L && recorded.state().equals(reply.path("state").asText()),"ROW_RECEIPT");
  }

  record Snapshot(ObjectNode material,String staging,String digest,UUID id,String callback,JsonNode model,JsonNode manifest) {
    String state() { return model.at("/result/status").asText(); }
  }

  private static ObjectNode document(String text) {
    return text==null ? JSON.createObjectNode() : parse(text.getBytes(StandardCharsets.UTF_8));
  }

  Snapshot load(String tenant,Scope scope,int version) {
    return db.sql("""
        select r.*,a.staging_ref,a.content_hash from ouf_onboarding.row_csv_review r
          join ouf_onboarding.row_csv_binding b on b.practice_id=r.practice_id and b.tenant_id=r.tenant_id
            and b.analysis_id=r.analysis_id and b.draft_version+1=r.expected_version
          join ouf_onboarding.managed_file_asset a on a.asset_id=r.asset_id and a.tenant_id=r.tenant_id
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=r.practice_id and v.source_id=r.source_id
        where r.tenant_id=:t and r.practice_id=:p and r.analysis_id=:a and r.expected_version=:v
          and a.status='PROFILED' and (v.state in ('IN_REVIEW','APPROVED') or (v.state='DRAFT' and v.lock_version=:v-1))
        """).param("t",tenant).param("p",scope.practiceRef()).param("a",scope.analysisId()).param("v",version)
        .query((r,i) -> {
          var mat=document(r.getString("material"));
          require(hash(mat).equals(r.getString("material_hash"))
              && mat.at("/source/observed/fileHash").asText().equals(r.getString("content_hash")),"CSV_HASH");
          return new Snapshot(mat,r.getString("staging_ref"),r.getString("evidence_hash"),r.getObject("receipt_id",UUID.class),
              r.getString("callback_hash"),document(r.getString("model")),document(r.getString("manifest")));
        }).optional().orElseThrow(RowModelArchive::stale);
  }

  private Snapshot authorized(PrincipalContext p,Scope scope,int version,String capability) {
    if (p.actorType()!=PrincipalContext.ActorType.SERVICE || client.isBlank() || !client.equals(p.servicePrincipalId())
        || !p.scopes().contains(capability)) throw new SecurityException();
    var snapshot=load(p.tenantId(),scope,version);
    var m=snapshot.material();
    var resource=new ResourceContext("source",m.at("/source/sourceId").asText(),p.tenantId(),null,Map.of("analysisId",scope.analysisId().toString(),"sourceRef",m.at("/source/sourceId").asText()));
    if (!grants.authorizeActive(p,resource,capability,EVIDENCE.equals(capability)?"READ":"COMMAND",Instant.now()).allowed())
      throw new SecurityException();
    if (!semantic.catalog(p.tenantId()).matches(m)
        || !RowDraft.current(m,drafts.profile(p.tenantId(),m.get("source"),m.get("catalog")))) throw stale();
    return snapshot;
  }

  ObjectNode evidence(PrincipalContext p,Scope scope,int version,String digest,int offset,int limit) {
    var snapshot=authorized(p,scope,version,EVIDENCE);
    var basis=snapshot.material().get("pending");
    require(snapshot.id()==null && hash(basis.get("source")).equals(digest),"VALUE_EVIDENCE_MISSING");
    var columns=RowCsv.freeze(basis,storage.getObject().get(snapshot.staging()),RowCsvChoices.NONE).columns();
    require(hash(columns).equals(snapshot.digest()),"VALUE_EVIDENCE_MISSING");
    var page=RowCsv.page(basis,columns,digest,offset,limit);
    if (authorized(p,scope,version,EVIDENCE).id()!=null) throw stale();
    return page;
  }

  Event attest(PrincipalContext p,Scope scope,int version,JsonNode body) {
    var snapshot=authorized(p,scope,version,RowModelService.ATTEST);
    var m=snapshot.material();
    var model=body.required("model");
    require(body.required("generation").equals(m.get("generation")) && RowDraft.basis(model).equals(m.get("pending"))
        && !model.required("result").has("approval"),"ROW_PENDING_BASIS");
    RowModel.validate(model,body.required("manifest"));
    var callback=hash(body);
    db.sql("""
        update ouf_onboarding.row_csv_review r set receipt_id=:id,callback_hash=:h,model=:model,manifest=:manifest
        where tenant_id=:t and practice_id=:p and analysis_id=:a and expected_version=:v and receipt_id is null
        and exists(select 1 from ouf_onboarding.onboarding_version where onboarding_version_id=:p and state='DRAFT' and lock_version=:v-1)
        """).param("id",UUID.randomUUID()).param("h",callback).param("model",canonical(model))
        .param("manifest",canonical(body.get("manifest"))).param("t",p.tenantId()).param("p",scope.practiceRef())
        .param("a",scope.analysisId()).param("v",version).update();
    var saved=load(p.tenantId(),scope,version);
    if (!callback.equals(saved.callback())) throw stale();
    return new Event(version+1,saved.id(),Instant.now(),callback,JSON.createObjectNode().put("state",saved.state()),
        p.subjectId(),p.authenticationContextRef());
  }
}
