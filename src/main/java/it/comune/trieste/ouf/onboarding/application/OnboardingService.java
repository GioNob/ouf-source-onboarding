package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.time.*;
import java.util.*;
import java.util.function.BiConsumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OnboardingService {
  @Value("${ouf.onboarding.source-api.time-zero-publication-enabled:false}")
  private boolean apiTimeZeroPublicationEnabled;
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<RowPublication> publications;
  private RowPublication rowPublication(){return publications==null?null:publications.getIfAvailable();}
  private final JdbcClient db; private final ObjectMapper json; private final CanonicalHash hashes; private final ConfigurationValidator validator; private final PublishedBundleCompiler bundles;private final RuntimeProjectionService projections;private final SchemaSurveillanceService surveillance;private final UdpIdentityActivationVerifier identityVerifier; private final Duration challengeTtl;
  private final DatatypeResolver datatypeResolver;
  private final ObjectProvider<ManagedFileService> managedFiles;
  private final RuntimePublicationEnvelope publicationEnvelopes;
  @Value("${ouf.onboarding.provenance-row-enabled:false}")
  private boolean provenanceRowEnabled;
  public OnboardingService(JdbcClient db,ObjectMapper json,CanonicalHash hashes,ConfigurationValidator validator,PublishedBundleCompiler bundles,RuntimeProjectionService projections,SchemaSurveillanceService surveillance,UdpIdentityActivationVerifier identityVerifier,@Value(ReviewCardLifetime.PROPERTY) Duration challengeTtl,
      DatatypeResolver datatypeResolver,ObjectProvider<ManagedFileService> managedFiles,RuntimePublicationEnvelope publicationEnvelopes){
    this.datatypeResolver=datatypeResolver;this.managedFiles=managedFiles;this.db=db;this.json=json;this.hashes=hashes;
    this.validator=validator;this.bundles=bundles;this.projections=projections;this.surveillance=surveillance;
    this.identityVerifier=identityVerifier;this.challengeTtl=ReviewCardLifetime.checked(challengeTtl);this.publicationEnvelopes=publicationEnvelopes;
  }

  @Transactional public Map<String,Object> createSource(String id,String name,String kind,String mode,String owner,Map<String,Object> metadata,Actor actor,String correlation){
    if("INTERNAL_MANAGED".equals(kind)&&!"MANAGED".equals(mode))throw bad("ONB_SOURCE_MODE_INVALID","INTERNAL_MANAGED requires MANAGED acquisition");
    int inserted=db.sql("insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref,metadata) values(:i,:n,:k,:m,:o,cast(:x as jsonb)) on conflict (source_id) do nothing")
      .param("i",id).param("n",name).param("k",kind).param("m",mode).param("o",owner).param("x",write(metadata)).update();
    if(inserted==0)throw occupiedSource(id);
    audit(id,null,correlation,actor,"SOURCE_CREATED",Map.of("sourceKind",kind)); return source(id);
  }
  static DomainFailure occupiedSource(String id){
    return new DomainFailure(HttpStatus.CONFLICT,"ONB_SOURCE_ID_OCCUPIED",
        "Use a different sourceId or prepare an authorized revision with a new file.",
        Map.of("sourceId",id,"nextActions",List.of("REVISION_PREPARE_WITH_NEW_FILE","USE_DIFFERENT_SOURCE_ID")));
  }
  public Map<String,Object> source(String id){return jsonRow(db.sql("select source_id,name,source_kind,acquisition_mode,status,owner_ref,metadata::text metadata,lock_version,created_at,updated_at from ouf_onboarding.source where source_id=:i").param("i",id).query().listOfRows().stream().findFirst().orElseThrow(()->missing("source")),"metadata");}
  public List<Map<String,Object>> sources(){return db.sql("select source_id,name,source_kind,acquisition_mode,status,owner_ref,metadata::text metadata,lock_version,created_at,updated_at from ouf_onboarding.source order by source_id").query().listOfRows().stream().map(x->jsonRow(x,"metadata")).toList();}
  public List<Map<String,Object>> sources(String after,int limit){if(limit<1||limit>200)throw bad("ONB_PAGE_SIZE_INVALID","limit must be between 1 and 200");return db.sql("select source_id,name,source_kind,acquisition_mode,status,owner_ref,metadata::text metadata,lock_version,created_at,updated_at from ouf_onboarding.source where (:a is null or source_id>:a) order by source_id limit :l").param("a",new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.VARCHAR,after)).param("l",limit).query().listOfRows().stream().map(x->jsonRow(x,"metadata")).toList();}
  @Transactional public Map<String,Object> updateSource(String id,long expected,String name,String owner,String status,Map<String,Object> metadata,Actor actor,String correlation){Map<String,Object> current=source(id);String nextName=name==null?String.valueOf(current.get("name")):name;String nextOwner=owner==null?String.valueOf(current.get("owner_ref")):owner;String nextStatus=status==null?String.valueOf(current.get("status")):status;Object nextMetadata=metadata==null?current.get("metadata"):metadata;int changed=db.sql("update ouf_onboarding.source set name=:n,owner_ref=:o,status=:t,metadata=cast(:m as jsonb),lock_version=lock_version+1,updated_at=transaction_timestamp() where source_id=:s and lock_version=:l").param("n",nextName).param("o",nextOwner).param("t",nextStatus).param("m",write(nextMetadata)).param("s",id).param("l",expected).update();if(changed!=1)throw precondition();audit(id,null,correlation,actor,"SOURCE_UPDATED",Map.of("expectedLockVersion",expected));return source(id);}

  @Transactional public Map<String,Object> createVersion(String sourceId,Map<String,Object> configuration,Actor actor,String correlation){
    return createVersion(sourceId,configuration,null,actor,correlation);
  }
  Map<String,Object> createVersion(String sourceId,Map<String,Object> configuration,UUID parent,Actor actor,String correlation){
    source(sourceId);db.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:s,0))) locked").param("s",sourceId).query(Integer.class).single();UUID id=UUID.randomUUID();
    int version=db.sql("select coalesce(max(version),0)+1 from ouf_onboarding.onboarding_version where source_id=:s").param("s",sourceId).query(Integer.class).single();
    if(parent!=null){
      configuration=retainedJson(write(configuration),Map.class);
      SourceRevisionService.revisionMetadata(configuration,version);
    }
    db.sql("insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,parent_version_id,configuration) values(:i,:s,:v,'DRAFT',:parent,cast(:c as jsonb))")
      .param("parent",parent,java.sql.Types.OTHER).param("i",id).param("s",sourceId).param("v",version).param("c",write(configuration)).update();
    audit(sourceId,id,correlation,actor,"ONBOARDING_VERSION_CREATED",Map.of("version",version)); return version(sourceId,id);
  }
  public Map<String,Object> version(String sourceId,UUID id){return jsonRow(db.sql("select onboarding_version_id,source_id,version,state,parent_version_id,lock_version,configuration::text configuration,configuration_hash,frozen_at,created_at,updated_at from ouf_onboarding.onboarding_version where source_id=:s and onboarding_version_id=:i").param("s",sourceId).param("i",id).query().listOfRows().stream().findFirst().orElseThrow(()->missing("version")),"configuration");}
  @Transactional public Map<String,Object> cloneVersion(String sourceId,UUID parentId,Actor actor,String correlation){Map<String,Object> parent=version(sourceId,parentId);source(sourceId);db.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:s,0))) locked").param("s",sourceId).query(Integer.class).single();int number=db.sql("select coalesce(max(version),0)+1 from ouf_onboarding.onboarding_version where source_id=:s").param("s",sourceId).query(Integer.class).single();UUID id=UUID.randomUUID();db.sql("insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,parent_version_id,configuration) values(:i,:s,:n,'DRAFT',:p,cast(:c as jsonb))").param("i",id).param("s",sourceId).param("n",number).param("p",parentId).param("c",write(parent.get("configuration"))).update();audit(sourceId,id,correlation,actor,"ONBOARDING_VERSION_CLONED",Map.of("parentVersionId",parentId));return version(sourceId,id);}
  public Map<String,Object> diff(String sourceId,UUID id){Map<String,Object> current=version(sourceId,id);Map<String,Object> baseline=db.sql("select configuration::text configuration,onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=(select coalesce(parent_version_id,(select onboarding_version_id from ouf_onboarding.onboarding_version where source_id=:s and state in ('ACTIVE','SUPERSEDED') and onboarding_version_id<>:i order by version desc limit 1)) from ouf_onboarding.onboarding_version where source_id=:s and onboarding_version_id=:i)").param("s",sourceId).param("i",id).query().listOfRows().stream().findFirst().map(r->jsonRow(r,"configuration")).orElse(Map.of("configuration",Map.of()));@SuppressWarnings("unchecked") Map<String,Object> proposed=(Map<String,Object>)current.get("configuration");@SuppressWarnings("unchecked") Map<String,Object> previous=(Map<String,Object>)baseline.get("configuration");List<String> changed=changedSections(proposed,previous);Map<String,Object> before=new LinkedHashMap<>(),after=new LinkedHashMap<>();for(String key:changed){before.put(key,previous.get(key));after.put(key,proposed.get(key));}Map<String,Object> out=new LinkedHashMap<>();out.put("sourceId",sourceId);out.put("onboardingVersionId",id);out.put("baseVersionId",baseline.get("onboarding_version_id"));out.put("changedSections",changed);out.put("before",before);out.put("after",after);return out;}
  public Map<String,Object> buildExtractionProfile(String sourceId,UUID id){Map<String,Object> current=version(sourceId,id);if(!"DRAFT".equals(current.get("state")))throw invalid("Extraction profile can only be built from DRAFT");@SuppressWarnings("unchecked") Map<String,Object> configuration=(Map<String,Object>)current.get("configuration");Object profile=configuration.get("extractionProfile");if(!(profile instanceof Map<?,?>))throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_EXTRACTION_PROFILE_MISSING","Configuration has no extractionProfile");return Map.of("sourceId",sourceId,"onboardingVersionId",id,"extractionProfile",profile,"configurationHash",hashes.of(configuration));}

  @Transactional public Map<String,Object> patchVersion(String sourceId,UUID id,long expected,Map<String,Object> configuration,Actor actor,String correlation){
    int rows=db.sql("update ouf_onboarding.onboarding_version set configuration=cast(:c as jsonb),lock_version=lock_version+1,updated_at=transaction_timestamp() where source_id=:s and onboarding_version_id=:i and state='DRAFT' and lock_version=:l")
      .param("c",write(configuration)).param("s",sourceId).param("i",id).param("l",expected).update();
    if(rows!=1)throw precondition(); audit(sourceId,id,correlation,actor,"DRAFT_UPDATED",Map.of("expectedLockVersion",expected)); return version(sourceId,id);
  }

  void supersedeDraft(String source,Map<String,Object> previous,Actor actor,String correlation){
    UUID version=(UUID)previous.get("onboarding_version_id");
    if(db.sql("""
        update ouf_onboarding.onboarding_version set state='SUPERSEDED',configuration_hash=:hash,
          frozen_at=clock_timestamp(),updated_at=clock_timestamp(),lock_version=lock_version+1
        where source_id=:source and onboarding_version_id=:version and state='DRAFT' and lock_version=:expected
        """).param("source",source).param("version",version).param("expected",previous.get("lock_version"))
        .param("hash",hashes.of(previous.get("configuration"))).update()!=1)throw precondition();
    audit(source,version,correlation,actor,"DRAFT_SUPERSEDED",Map.of());
  }

  void checkDraftReaders(Map<String,Object> draft,Map<String,String> profiles){
    if(!PublishedDatatypes.requiresPreparation(ManagedReviewSnapshot.child(draft,"semanticMapping"),
        ManagedReviewSnapshot.child(draft,"extractionProfile"),draft.get("semanticReferenceBindings")))return;
    try{
      // Keep only coordinates in the draft. Preparation verifies fresh evidence before freezing.
      PublishedDatatypes.prepare(new LinkedHashMap<>(draft),profiles,datatypeResolver,hashes);
    }catch(DomainFailure failure){
      if(!Set.of("ONB_DATATYPE_UNRESOLVED","ONB_VALUE_MAP_UNRESOLVED").contains(failure.code()))throw failure;
      var details=failure.properties().containsKey("fields")?failure.properties():
          PublishedDatatypes.readerFailure(draft,profiles,failure).properties();
      throw new DomainFailure(failure.status(),"ONB_READER_UNSUPPORTED","Review the selected field readers",details);
    }
  }

  @Transactional public Map<String,Object> submit(String sourceId,UUID id,long expected,Actor actor,String correlation){
    Map<String,Object> current=version(sourceId,id);
    @SuppressWarnings("unchecked") var draft=(Map<String,Object>)current.get("configuration");
    var semantic=ManagedReviewSnapshot.child(draft,"semanticMapping");
    var extraction=ManagedReviewSnapshot.child(draft,"extractionProfile");
    Object prior=draft.get("semanticReferenceBindings");
    if(PublishedDatatypes.requiresPreparation(semantic,extraction,prior)){
      if(!"DRAFT".equals(current.get("state"))||((Number)current.get("lock_version")).longValue()!=expected)throw precondition();
      var profiles=managedFiles.getObject().projectedTypes(sourceId,RowPublication.nativeProjection(draft,extraction));
      PublishedDatatypes.prepare(draft,profiles,datatypeResolver,hashes);
      if(!Objects.equals(prior,draft.get("semanticReferenceBindings"))){
        current=patchVersion(sourceId,id,expected,draft,actor,correlation);
        expected=((Number)current.get("lock_version")).longValue();
      }
    }else if(ManagedReviewSnapshot.list(prior).stream().map(ManagedReviewSnapshot::object).anyMatch(PublishedDatatypes::hasPinnedEvidence)){
      throw DatatypeResolver.unresolved();
    }
    return freezeVerifiedDraft(sourceId,id,expected,current,actor,correlation);
  }

  Map<String,Object> verifyValueMapDraft(String sourceId,Map<String,Object> draft,BiConsumer<String,String> observed){
    var verified=new LinkedHashMap<>(draft);
    var profiles=managedFiles.getObject().projectedTypes(sourceId,ManagedReviewSnapshot.child(draft,"extractionProfile"));
    PublishedDatatypes.prepare(verified,profiles,datatypeResolver,hashes,observed);
    return verified;
  }

  /** Caller has verified the bindings and persists the matching draft in the same transaction. */
  Map<String,Object> freezeVerifiedDraft(String sourceId,UUID id,long expected,Map<String,Object> current,Actor actor,String correlation){
    Map<String,Object> validation=validate(sourceId,id,actor,correlation);if(!"PASS".equals(validation.get("result")))throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_VALIDATION_FAILED","Configuration contains blocking validation errors");String hash=hashes.of(current.get("configuration"));
    if(db.sql("""
        select exists(select 1 from ouf_onboarding.managed_candidate_recovery w
          join ouf_onboarding.managed_onboarding_review r on r.onboarding_version_id=w.candidate_id
          join ouf_onboarding.onboarding_version prior on prior.onboarding_version_id=w.candidate_id
          join ouf_onboarding.onboarding_version draft on draft.onboarding_version_id=:v
          where w.source_id=:s and w.operation='WITHDRAW' and r.readiness_attempts>0
            and (prior.parent_version_id is not distinct from draft.parent_version_id
              or not exists(select 1 from ouf_onboarding.published_configuration where source_id=:s))
            and ouf_onboarding.candidate_intent(prior.configuration - 'semanticReviewTerms' - 'excludedFieldReview')
              =ouf_onboarding.candidate_intent(draft.configuration - 'semanticReviewTerms' - 'excludedFieldReview'))
        """).param("s",sourceId).param("v",id).query(Boolean.class).single())
      throw new DomainFailure(HttpStatus.CONFLICT,"ONB_WITHDRAWN_CONFIGURATION_REQUIRES_NEW_INTENT",
          "A withdrawn verification requires a changed candidate");
    int rows=db.sql("update ouf_onboarding.onboarding_version set state='IN_REVIEW',configuration_hash=:h,frozen_at=transaction_timestamp(),lock_version=lock_version+1,updated_at=transaction_timestamp() where source_id=:s and onboarding_version_id=:i and state='DRAFT' and lock_version=:l")
      .param("h",hash).param("s",sourceId).param("i",id).param("l",expected).update();
    if(rows!=1)throw precondition();audit(sourceId,id,correlation,actor,"VERSION_SUBMITTED",Map.of("configurationHash",hash));return version(sourceId,id);
  }

  @Transactional public Map<String,Object> validate(String sourceId,UUID id,Actor actor,String correlation){
    Map<String,Object> current=version(sourceId,id);@SuppressWarnings("unchecked") Map<String,Object> configuration=(Map<String,Object>)current.get("configuration");var result=validator.validate(sourceId,configuration);UUID runId=UUID.randomUUID();String hash=hashes.of(configuration);
    db.sql("insert into ouf_onboarding.validation_run(validation_run_id,onboarding_version_id,source_id,configuration_hash,result,error_count,warning_count,findings,actor_subject,actor_type,correlation_id) values(:i,:v,:s,:h,:r,:e,:w,cast(:f as jsonb),:a,:t,:c)")
      .param("i",runId).param("v",id).param("s",sourceId).param("h",hash).param("r",result.valid()?"PASS":"FAIL").param("e",result.errors()).param("w",result.warnings()).param("f",write(result.findings())).param("a",actor.subject()).param("t",actor.type()).param("c",correlation).update();
    audit(sourceId,id,correlation,actor,"VERSION_VALIDATED",Map.of("validationRunId",runId.toString(),"result",result.valid()?"PASS":"FAIL","errors",result.errors()));
    Map<String,Object> response=new LinkedHashMap<>();response.put("validationRunId",runId);response.put("sourceId",sourceId);response.put("onboardingVersionId",id);response.put("configurationHash",hash);response.put("result",result.valid()?"PASS":"FAIL");response.put("errorCount",result.errors());response.put("warningCount",result.warnings());response.put("findings",result.findings());return response;
  }

  private Map<String,Object> lockChallengeVersion(String source,UUID version){
    db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where source_id=:s and onboarding_version_id=:v for update")
        .param("s",source).param("v",version).query(UUID.class).optional().orElseThrow(()->missing("version"));
    return version(source,version);
  }
  static boolean periodic(Map<String,Object> version) {
    var configuration=ManagedReviewSnapshot.object(version.get("configuration"));
    return configuration.containsKey("rowModel")
        && "SCHEMA".equals(RowJson.JSON.valueToTree(configuration.get("rowModel")).at("/model/source/mode").textValue());
  }

  private Long reviewRevision(Map<String,Object> version) {
    if (!ManagedReviewSnapshot.object(version.get("configuration")).containsKey("rowModel")) return null;
    if (rowPublication()==null || !"IN_REVIEW".equals(version.get("state"))
        || !hashes.of(version.get("configuration")).equals(version.get("configuration_hash"))) throw precondition();
    return ((Number)version.get(periodic(version)?"version":"lock_version")).longValue();
  }

  @Transactional public Map<String,Object> createChallenge(String sourceId,UUID versionId,Actor actor,String correlation){
    Map<String,Object> v=lockChallengeVersion(sourceId,versionId);if(!"IN_REVIEW".equals(v.get("state")))throw invalid("Version must be IN_REVIEW");
    UUID id=UUID.randomUUID();Instant expires=Instant.now().plus(challengeTtl);
    db.sql("insert into ouf_onboarding.approval_challenge(challenge_id,onboarding_version_id,source_id,configuration_hash,status,expires_at,config_revision) values(:c,:v,:s,:h,'CREATED',:e,:rev)")
      .param("rev",reviewRevision(v),java.sql.Types.BIGINT)
      .param("c",id).param("v",versionId).param("s",sourceId).param("h",v.get("configuration_hash")).param("e",OffsetDateTime.ofInstant(expires,ZoneOffset.UTC)).update();
    audit(sourceId,versionId,correlation,actor,"APPROVAL_CHALLENGE_CREATED",Map.of("challengeId",id.toString()));
    Map<String,Object> response=new LinkedHashMap<>(db.sql("select challenge_id,onboarding_version_id,source_id,configuration_hash,status,expires_at,created_at from ouf_onboarding.approval_challenge where challenge_id=:i").param("i",id).query().singleRow());response.put("trustedApprovalRef","ths://approval-challenges/"+id);
    @SuppressWarnings("unchecked") var configuration=(Map<String,Object>)v.get("configuration");
    ConfigurationValidator.spatial(configuration).ifPresent(profile->{response.put("spatialDecision",profile);response.put("spatialDecisionFindings",validator.validate(sourceId,configuration).findings().stream().filter(f->f.path().startsWith("/extractionProfile/runtime/udp/spatial")).toList());});return response;
  }

  static final String OPEN_REVIEW_CHALLENGE = "onboarding_version_id=:v and source_id=:s and status='CREATED' and expires_at>%s and configuration_hash=:h";

  @Transactional public Map<String,Object> confirm(String sourceId,UUID versionId,UUID challengeId,Actor actor,String correlation,String authenticationContextRef){
    return confirmReviewed(sourceId,versionId,challengeId,actor,correlation,authenticationContextRef,null,false);
  }

  @Transactional Map<String,Object> confirmCompared(String sourceId,UUID versionId,UUID challengeId,Actor actor,
      String correlation,String authenticationContextRef,String fingerprint){
    return confirmReviewed(sourceId,versionId,challengeId,actor,correlation,authenticationContextRef,fingerprint,true);
  }

  private Map<String,Object> confirmReviewed(String sourceId,UUID versionId,UUID challengeId,Actor actor,
      String correlation,String authenticationContextRef,String fingerprint,boolean managed){
    if(!"HUMAN_USER".equals(actor.type()))throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_HUMAN_APPROVAL_REQUIRED","Approval requires a HUMAN_USER identity");
    Map<String,Object> v=lockChallengeVersion(sourceId,versionId);
    UploadedFileExpiry.file(db,versionId).ifPresent(file->UploadedFileExpiry.lockAvailable(db,file));
    if (!managed && db.sql("""
        select exists(select from ouf_onboarding.managed_onboarding_review where onboarding_version_id=:v
          union all select from ouf_onboarding.csv_review where practice_id=:v)
        """).param("v",versionId).query(Boolean.class).single())
      throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD");
    requireCurrentApiRevision(versionId);
    if (hasSchemaComparison(versionId)) {
      if (fingerprint==null || db.sql("""
          update ouf_onboarding.api_schema_review_comparison set approved_challenge_id=:c
          where version_id=:v and fingerprint=:f and approved_challenge_id is null
          """).param("c",challengeId).param("v",versionId).param("f",fingerprint).update()!=1)
        throw SourceApiConversation.conflict("ONB_API_SCHEMA_COMPARISON_STALE");
    }
    int challenge=db.sql("update ouf_onboarding.approval_challenge set status='CONFIRMED',confirmed_at=clock_timestamp() where challenge_id=:c and config_revision is not distinct from cast(:rev as bigint) and "+OPEN_REVIEW_CHALLENGE.formatted("clock_timestamp()"))
      .param("rev",reviewRevision(v),java.sql.Types.BIGINT)
      .param("c",challengeId).param("v",versionId).param("s",sourceId).param("h",v.get("configuration_hash")).update();
    if(challenge!=1)throw new DomainFailure(HttpStatus.CONFLICT,"ONB_APPROVAL_CHALLENGE_STALE","Challenge expired, stale, or already consumed");
    previewPublication(v).requireFits();
    int changed=db.sql("update ouf_onboarding.onboarding_version set state='APPROVED',lock_version=lock_version+1,updated_at=transaction_timestamp() where onboarding_version_id=:v and source_id=:s and state='IN_REVIEW'")
      .param("v",versionId).param("s",sourceId).update();if(changed!=1)throw invalid("Version must be IN_REVIEW");
    db.sql("insert into ouf_onboarding.approval_decision(decision_id,challenge_id,onboarding_version_id,actor_subject,decision,target_hash,authentication_context_ref,config_revision) values(:d,:c,:v,:a,'APPROVE',:h,:x,:rev)")
      .param("rev",reviewRevision(v),java.sql.Types.BIGINT)
      .param("d",UUID.randomUUID()).param("c",challengeId).param("v",versionId).param("a",actor.subject()).param("h",v.get("configuration_hash")).param("x",authenticationContextRef).update();
    var approval= new LinkedHashMap<String,Object>();
    approval.put("challengeId",challengeId.toString());
    if (fingerprint!=null) approval.put("comparisonFingerprint",fingerprint);
    audit(sourceId,versionId,correlation,actor,"VERSION_APPROVED",approval);return version(sourceId,versionId);
  }

  void lockPublication(String sourceId) {
    // Serialize publications and revision preparation on the same source fence.
    db.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:s,0))) locked").param("s",sourceId).query(Integer.class).single();
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for update").param("s",sourceId).query(String.class).single();
  }

  UUID apiPublicationParent(String sourceId) {
    var published=db.sql("""
        select p.onboarding_version_id,p.active,v.state from ouf_onboarding.published_configuration p
        join ouf_onboarding.onboarding_version v using(source_id,onboarding_version_id)
        where p.source_id=:s and not exists(select from ouf_onboarding.row_install_pending i where i.publication_id=p.publication_id) order by p.active desc,p.effective_from desc limit 1
        """).param("s",sourceId).query().listOfRows();
    if (published.isEmpty()) return null;
    if (!Boolean.TRUE.equals(published.getFirst().get("active")) || !"ACTIVE".equals(published.getFirst().get("state")))
      throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"ONB_REVISION_PARENT_DRIFT","Publication is no longer active");
    return (UUID)published.getFirst().get("onboarding_version_id");
  }

  @Transactional public Map<String,Object> activate(String sourceId,UUID versionId,Actor actor,String correlation){
    if(!"HUMAN_USER".equals(actor.type()))throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_HUMAN_ACTIVATION_REQUIRED","Activation requires a HUMAN_USER identity");
    lockPublication(sourceId);
    requireCurrentApiRevision(versionId);
    if (hasSchemaComparison(versionId) && !db.sql("""
        select exists(select 1 from ouf_onboarding.api_schema_review_comparison c
          join ouf_onboarding.managed_onboarding_review r on r.challenge_id=c.approved_challenge_id
          where c.version_id=:v and r.onboarding_version_id=:v and r.readiness_phase='ACTIVATING'
            and r.readiness_lease_until>clock_timestamp())
        """).param("v",versionId).query(Boolean.class).single())
      throw SourceApiConversation.conflict("ONB_API_SCHEMA_READINESS_REQUIRED");
    var revision=db.sql("select r.parent_version_id,r.parent_configuration_hash,r.parent_state_at_prepare,r.replacement_profile_id,v.state,v.configuration_hash from ouf_onboarding.source_property_revision r join ouf_onboarding.onboarding_version v on v.onboarding_version_id=r.parent_version_id where r.onboarding_version_id=:v").param("v",versionId).query().listOfRows();
    if(!revision.isEmpty()){
      var base=revision.getFirst();
      boolean firstPublicationChanged="REJECTED".equals(base.get("parent_state_at_prepare"))&&db.sql("""
          select exists(select 1 from ouf_onboarding.published_configuration where source_id=:s)
            or exists(select 1 from ouf_onboarding.onboarding_version where source_id=:s and state in ('ACTIVE','REVOKED'))
          """).param("s",sourceId).query(Boolean.class).single();
      if(firstPublicationChanged||!Objects.equals(base.get("parent_state_at_prepare"),base.get("state"))
          ||!Objects.equals(base.get("parent_configuration_hash"),base.get("configuration_hash")))
        throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"ONB_REVISION_PARENT_DRIFT","ONB_REVISION_PARENT_DRIFT");
    }
    var apiDraft=db.sql("select expected_publication_version from ouf_onboarding.api_draft_command where version_id=:v")
        .param("v",versionId).query().listOfRows();
    if (!apiDraft.isEmpty() && !Objects.equals(apiDraft.getFirst().get("expected_publication_version"),apiPublicationParent(sourceId)))
      throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"ONB_REVISION_PARENT_DRIFT","Publication changed after draft creation");
    surveillance.assertActivationAllowed(sourceId);
    Map<String,Object> v=version(sourceId,versionId);if(!"APPROVED".equals(v.get("state")))throw invalid("Version must be APPROVED");
    requireProvenancePublicationEnabled(v);
    var cadence = admittedApiCadence(sourceId, versionId);
    boolean mapping=ManagedReviewSnapshot.object(v.get("configuration")).containsKey("rowModel");
    if (mapping && rowPublication()==null) throw invalid("ROW_CONTRACT");
    var seed=mapping ? rowPublication().seed(v,cadence,false) : null;
    var bundle = mapping ? rowBundle(v,cadence,seed) : cadence.isEmpty() ? compilePublication(v) : cadencedPublication(v,
        ((Number)cadence.get().get("poll_seconds")).longValue(), Instant.parse((String)cadence.get().get("publication_time")));
    UUID publicationId = mapping ? seed.id() : cadence.map(entry -> (UUID)entry.get("publication_id")).orElseGet(UUID::randomUUID);
    if (cadence.isPresent()) {
      var receipt = cadence.get();
      if (!Objects.equals(receipt.get("tenant_id"), publicationEnvelopes.tenant())
          || !Objects.equals(receipt.get("configuration_hash"), v.get("configuration_hash"))
          || !Objects.equals(receipt.get("lock_version"), v.get("lock_version"))
          || !Objects.equals(receipt.get("publication_ref"), SourceApiCadence.publicationRef(bundle)))
        throw SourceApiConversation.conflict("ONB_REVIEW_STALE_CARD");
    }
    String checksum=(String)bundle.get("checksum");
    String storedBundle=storedPublication(bundle);
    var proof = cadence.<Map<String,Object>>map(row -> Map.of("receiptId",row.get("receipt_id"),"tenantId",row.get("tenant_id"),
        "collection",row.get("collection"),"publicationRef",row.get("publication_ref"))).orElse(Map.of());
    publicationEnvelopes.measure(publicationId,sourceId,versionId,v.get("version"),checksum,storedBundle,proof).requireFits();
    boolean compatible=db.sql("select compatible from ouf_onboarding.consumer_compatibility_attestation where onboarding_version_id=:v and consumer='INGESTION_RUNTIME' and configuration_hash=:h order by created_at desc,attestation_id desc limit 1").param("v",versionId).param("h",v.get("configuration_hash")).query(Boolean.class).optional().orElse(false);if(!compatible)throw new DomainFailure(HttpStatus.CONFLICT,"ONB_INGESTION_COMPAT_REQUIRED","Ingestion Runtime must accept the frozen configuration before activation");
    @SuppressWarnings("unchecked") Map<String,Object> configuration=(Map<String,Object>)v.get("configuration");ResolutionActivationGate.requireExecutable(configuration,sourceId,String.valueOf(v.get("configuration_hash")),identityVerifier);
    if(!revision.isEmpty()&&revision.getFirst().get("replacement_profile_id")!=null){
      var eligible=db.sql("""
          select a.asset_id from ouf_onboarding.file_profile p
          join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=:v
          where p.profile_id=:p and a.status='PROFILED'
            and exists(select 1 from ouf_onboarding.managed_file_effective_binding b
                       where b.asset_id=a.asset_id and b.source_id=v.source_id)
            and a.content_hash=v.configuration#>>'{extractionProfile,runtime,contentHash}'
            and a.staging_ref=v.configuration#>>'{extractionProfile,runtime,stagingRef}'
            and a.size_bytes::text=v.configuration#>>'{extractionProfile,runtime,execution,expectedSize}'
          for share of a
          """).param("p",revision.getFirst().get("replacement_profile_id")).param("v",versionId).query(UUID.class).optional();
      if(eligible.isEmpty())throw new DomainFailure(HttpStatus.CONFLICT,"ONB_REVISION_ASSET_DRIFT","Frozen asset is no longer eligible");
    }
    if (mapping && periodic(v)) {
      if (cadence.isEmpty() || !hashes.of(configuration).equals(v.get("configuration_hash"))) throw invalid("ROW_CONTRACT");
      db.sql("""
          insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
              bundle,checksum,active,effective_from)
          values(:p,:s,:v,:n,cast(:b as jsonb),:h,false,transaction_timestamp())
          """).param("p",publicationId).param("s",sourceId).param("v",versionId).param("n",v.get("version"))
          .param("b",storedBundle).param("h",checksum).update();
      // lockPublication serializes admission and the ACK switch. Never insert behind a later revision.
      int staged=db.sql("""
          insert into ouf_onboarding.row_install_intent(publication_id,tenant_id,source_id,revision,lock_version)
          select :p,:t,:s,:n,:l where not exists(
            select from ouf_onboarding.row_install_intent where tenant_id=:t and source_id=:s and revision>=:n)
          and not exists(select from ouf_onboarding.onboarding_version earlier
            where earlier.source_id=:s and earlier.version<:n and earlier.state='APPROVED'
              and earlier.configuration#>>'{rowModel,model,source,mode}'='SCHEMA'
              and not exists(select from ouf_onboarding.published_configuration prev
                where prev.onboarding_version_id=earlier.onboarding_version_id))
          """).param("p",publicationId).param("t",publicationEnvelopes.tenant()).param("s",sourceId)
          .param("n",v.get("version")).param("l",v.get("lock_version")).update();
      if(staged!=1) throw SourceApiConversation.conflict("SOURCE_API_INSTALL_ORDER");
      rowPublication().publish(publicationEnvelopes.tenant(),publicationId,v,bundle);
      audit(sourceId,versionId,correlation,actor,"VERSION_INSTALL_PENDING",Map.of("checksum",checksum));
      return Map.of("publicationId",publicationId,"state","INSTALL_PENDING");
    }
    db.sql("update ouf_onboarding.published_configuration set active=false where source_id=:s and active=true").param("s",sourceId).update();
    db.sql("update ouf_onboarding.onboarding_version set state='SUPERSEDED',lock_version=lock_version+1,updated_at=transaction_timestamp() where source_id=:s and state='ACTIVE'").param("s",sourceId).update();
    db.sql("insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,bundle,checksum,active,effective_from) values(:p,:s,:v,:n,cast(:b as jsonb),:h,true,transaction_timestamp())")
      .param("p",publicationId).param("s",sourceId).param("v",versionId).param("n",v.get("version")).param("b",storedBundle).param("h",checksum).update();projections.publish(publicationId,bundle);
    if(configuration.containsKey("rowModel")){
      if(rowPublication()==null || !hashes.of(configuration).equals(v.get("configuration_hash")))throw invalid("ROW_CONTRACT");
      rowPublication().publish(publicationEnvelopes.tenant(),publicationId,v,bundle);
    }
    db.sql("update ouf_onboarding.onboarding_version set state='ACTIVE',lock_version=lock_version+1,updated_at=transaction_timestamp() where onboarding_version_id=:v and state='APPROVED'").param("v",versionId).update();
    audit(sourceId,versionId,correlation,actor,"VERSION_ACTIVATED",Map.of("checksum",checksum));return activeBundle(sourceId);
  }
  void checkMapping(ManagedOnboardingReviewService.ActivationClaim claim) {
    if (!claim.configuration().containsKey("rowModel")) return;
    var version=version(claim.source(),claim.version());
    if (rowPublication()==null || !"APPROVED".equals(version.get("state"))
        || !claim.hash().equals(version.get("configuration_hash"))
        || !claim.hash().equals(hashes.of(version.get("configuration")))
        || claim.lockVersion()!=((Number)version.get("lock_version")).longValue()) throw precondition();
    var cadence=admittedApiCadence(claim.source(),claim.version());
    var seed=rowPublication().seed(version,cadence,true);
    rowPublication().check(publicationEnvelopes.tenant(),claim,seed.id(),version,rowBundle(version,cadence,seed));
  }

  @SuppressWarnings("unchecked")
  private Map<String,Object> rowBundle(Map<String,Object> v,Optional<Map<String,Object>> cadence,RowPublication.Seed seed) {
    if (cadence.isPresent()) return cadencedPublication(v,((Number)cadence.get().get("poll_seconds")).longValue(),seed.time());
    return bundles.compile((String)v.get("source_id"),(UUID)v.get("onboarding_version_id"),v.get("version"),
        (String)v.get("configuration_hash"),(Map<String,Object>)v.get("configuration"),seed.time());
  }

  boolean provenancePublicationBlocked(Map<String,Object> version){
    return !provenanceRowEnabled && ManagedReviewSnapshot.child(version,"configuration").get(ProvenanceMappings.KEY) instanceof List<?>;
  }

  void requireProvenancePublicationEnabled(Map<String,Object> version){
    if(provenancePublicationBlocked(version))
      throw new DomainFailure(HttpStatus.CONFLICT,"ONB_PROVENANCE_PUBLICATION_DISABLED",
          "La pubblicazione della provenienza ROW richiede l’abilitazione dei moduli di acquisizione e risoluzione.");
  }

  RuntimePublicationEnvelope.Size previewPublication(Map<String,Object> version){
    var bundle=compilePublication(version);
    // UUIDs and the bundle checksum have fixed-width JSON representations.
    return publicationEnvelopes.measure(new UUID(0,0),(String)version.get("source_id"),
        (UUID)version.get("onboarding_version_id"),version.get("version"),bundle.get("checksum"),storedPublication(bundle));
  }

  Optional<Map<String,Object>> admittedApiCadence(String source, UUID version) {
    var cadence = db.sql("""
        select c.*,p.tenant_id,coalesce(c.quota_expires_at,c.expires_at)>clock_timestamp() as quota_held
        from ouf_onboarding.api_conversation_cadence c join ouf_onboarding.api_conversation p using(practice_id)
        where c.source_id=:s and c.version_id=:v
        """).param("s",source).param("v",version).query().listOfRows().stream().findFirst();
    if (cadence.isEmpty()) {
      if (apiTimeZeroPending(source)) throw SourceApiConversation.conflict("SOURCE_API_TIME_ZERO_CONFIRMATION_REQUIRED");
      return cadence;
    }
    var receipt = cadence.get();
    if (!"CONFIRMED".equals(receipt.get("decision")) || receipt.get("receipt_id") == null)
      throw SourceApiConversation.conflict("SOURCE_API_TIME_ZERO_CONFIRMATION_REQUIRED");
    if (!apiTimeZeroPublicationEnabled) throw SourceApiConversation.conflict(SourceApiCadence.BRIDGE_REQUIRED);
    if (!Boolean.TRUE.equals(receipt.get("quota_held")))
      throw SourceApiConversation.conflict("SOURCE_API_TIME_ZERO_QUOTA_EXPIRED");
    return cadence;
  }

  boolean apiTimeZeroPending(String source) {
    return db.sql("""
        select exists(select 1 from ouf_onboarding.api_conversation_selection
          where source_id=:s and (not already_bound or profile_id is not null))
        and not exists(select 1 from ouf_onboarding.published_configuration where source_id=:s)
        """).param("s",source).query(Boolean.class).single();
  }

  void auditEnvelopeWithdrawal(String source,UUID version,Actor actor,String correlation,RuntimePublicationEnvelope.Size size){
    audit(source,version,correlation,actor,"PUBLICATION_ENVELOPE_WITHDRAWN",
        Map.of("code",RuntimePublicationEnvelope.TOO_LARGE,"bytes",size.bytes(),"limitBytes",size.limitBytes()));
  }

  @SuppressWarnings("unchecked") private Map<String,Object> compilePublication(Map<String,Object> version){
    return bundles.compile((String)version.get("source_id"),(UUID)version.get("onboarding_version_id"),
        version.get("version"),(String)version.get("configuration_hash"),(Map<String,Object>)version.get("configuration"));
  }

  @SuppressWarnings("unchecked")
  Map<String,Object> cadencedPublication(Map<String,Object> version, long seconds, Instant publicationTime) {
    var configuration = new LinkedHashMap<>((Map<String,Object>)version.get("configuration"));
    var sync = new LinkedHashMap<>((Map<String,Object>)configuration.get("syncProfile"));
    sync.put("pollInterval", Duration.ofSeconds(seconds).toString());
    configuration.put("syncProfile", sync);
    return bundles.compile((String)version.get("source_id"), (UUID)version.get("onboarding_version_id"),
        version.get("version"), (String)version.get("configuration_hash"), configuration, publicationTime);
  }

  private boolean hasSchemaComparison(UUID version) {
    return db.sql("select exists(select 1 from ouf_onboarding.api_schema_review_comparison where version_id=:v)")
        .param("v",version).query(Boolean.class).single();
  }

  void requireCurrentApiRevision(UUID version) {
    var notices = db.sql("""
        select n.state,(n.observation_generation=r.observation_generation and n.observed_schema_ref=r.observed_schema_ref) observation_current,
          coalesce(n.position_expires_at<=clock_timestamp(),false) as position_expired,
          exists(select 1 from ouf_onboarding.published_configuration p
            where p.source_id=n.source_id and p.active and p.onboarding_version_id=coalesce(n.review_parent_version_id,n.parent_version_id))
            as parent_current,
          exists(select 1 from ouf_onboarding.api_schema_review_comparison c where c.version_id=r.version_id) as compared
        from ouf_onboarding.api_conversation_schema_revision r
        join ouf_onboarding.api_conversation_schema_notice n using(tenant_id,source_id,incident_key)
        where r.version_id=:v for share of n
        """).param("v", version).query().listOfRows();
    if (notices.isEmpty()) return;
    var current = notices.getFirst();
    if ("POSITION_LOST".equals(current.get("state")) || Boolean.TRUE.equals(current.get("position_expired")))
      throw SourceApiConversation.conflict("POSITION_LOST");
    if (!"OPEN".equals(current.get("state")) || !Boolean.TRUE.equals(current.get("observation_current")))
      throw SourceApiConversation.conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
    if (Boolean.TRUE.equals(current.get("compared")) && !Boolean.TRUE.equals(current.get("parent_current")))
      throw SourceApiConversation.conflict("ONB_REVISION_PARENT_DRIFT");
  }

  private String storedPublication(Map<String,Object> bundle){
    // The runtime reads JSONB as text. Measure after the same PostgreSQL normalization used by storage.
    return db.sql("select cast(:bundle as jsonb)::text").param("bundle",write(bundle)).query(String.class).single();
  }
  @Transactional public Map<String,Object> attestIngestionCompatibility(String sourceId,UUID versionId,boolean compatible,String detail,Actor actor,String correlation){
    if(!"SERVICE".equals(actor.type())||!actor.capabilities().contains("ouf.ingestion.configuration.attest"))throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_INGESTION_ATTESTATION_AUTHORITY_REQUIRED","Compatibility attestation requires the Authorization-owned Ingestion Runtime capability");Map<String,Object> v=version(sourceId,versionId);if(!Set.of("IN_REVIEW","APPROVED").contains(String.valueOf(v.get("state"))))throw invalid("Compatibility may be attested only for a frozen version");UUID id=UUID.randomUUID();db.sql("insert into ouf_onboarding.consumer_compatibility_attestation(attestation_id,onboarding_version_id,consumer,configuration_hash,compatible,detail,actor_subject) values(:i,:v,'INGESTION_RUNTIME',:h,:c,:d,:a)").param("i",id).param("v",versionId).param("h",v.get("configuration_hash")).param("c",compatible).param("d",detail).param("a",actor.subject()).update();audit(sourceId,versionId,correlation,actor,"INGESTION_COMPAT_ATTESTED",Map.of("compatible",compatible));return db.sql("select attestation_id,onboarding_version_id,consumer,configuration_hash,compatible,detail,actor_subject,created_at from ouf_onboarding.consumer_compatibility_attestation where attestation_id=:i").param("i",id).query().singleRow();
  }
  @Transactional public Map<String,Object> attestIngestionCompatibilityBound(String sourceId,UUID versionId,String hash,boolean compatible,String detail,Actor actor,String correlation){
    if(hash==null)return attestIngestionCompatibility(sourceId,versionId,compatible,detail,actor,correlation);
    requireCompatibilityActor(actor,"ouf.ingestion.configuration.attest");
    db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:v for update").param("v",versionId).query(UUID.class).single();
    var current=version(sourceId,versionId);requireCompatibilityHash(current,hash);
    var rows=compatibilityRows(versionId,hash);
    if(!rows.isEmpty()&&Objects.equals(rows.getFirst().get("compatible"),compatible))return rows.getFirst();
    return attestIngestionCompatibility(sourceId,versionId,compatible,detail,actor,correlation);
  }
  public Map<String,Object> ingestionCompatibility(String sourceId,UUID versionId,String hash,Actor actor){
    requireCompatibilityActor(actor,"ouf.onboarding.configuration.read");requireCompatibilityHash(version(sourceId,versionId),hash);
    var rows=compatibilityRows(versionId,hash);var out=new LinkedHashMap<String,Object>();
    out.put("status",rows.isEmpty()?"ABSENT":"PRESENT");out.put("sourceId",sourceId);out.put("onboardingVersionId",versionId);out.put("configurationHash",hash);
    out.put("compatible",!rows.isEmpty()&&Boolean.TRUE.equals(rows.getFirst().get("compatible")));
    if(!rows.isEmpty())out.put("attestation",rows.getFirst());return out;
  }
  private List<Map<String,Object>> compatibilityRows(UUID version,String hash){return db.sql("select attestation_id,onboarding_version_id,consumer,configuration_hash,compatible,detail,actor_subject,created_at from ouf_onboarding.consumer_compatibility_attestation where onboarding_version_id=:v and consumer='INGESTION_RUNTIME' and configuration_hash=:h order by created_at desc,attestation_id desc limit 1").param("v",version).param("h",hash).query().listOfRows();}
  private static void requireCompatibilityActor(Actor actor,String capability){if(!"SERVICE".equals(actor.type())||!actor.capabilities().contains(capability))throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_INGESTION_ATTESTATION_AUTHORITY_REQUIRED","Compatibility evidence requires its SERVICE capability");}
  private static void requireCompatibilityHash(Map<String,Object> current,String hash){if(hash==null||!hash.matches("sha256:[a-f0-9]{64}")||!Objects.equals(hash,current.get("configuration_hash"))||!Set.of("IN_REVIEW","APPROVED","ACTIVE","SUPERSEDED").contains(current.get("state")))throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"ONB_COMPATIBILITY_CONFIGURATION_DRIFT","Frozen configuration identity changed");}

  public Map<String,Object> activeBundle(String sourceId){return jsonRow(db.sql("select publication_id,source_id,onboarding_version_id,bundle_version,bundle::text bundle,checksum,effective_from from ouf_onboarding.published_configuration where source_id=:s and active=true").param("s",sourceId).query().listOfRows().stream().findFirst().orElseThrow(()->missing("active bundle")),"bundle");}
  public Map<String,Object> historicalBundle(String sourceId,UUID versionId){return jsonRow(db.sql("select publication_id,source_id,onboarding_version_id,bundle_version,bundle::text bundle,checksum,effective_from,active,created_at from ouf_onboarding.published_configuration where source_id=:s and onboarding_version_id=:v").param("s",sourceId).param("v",versionId).query().listOfRows().stream().findFirst().orElseThrow(()->missing("historical bundle")),"bundle");}
  public List<Map<String,Object>> bundleHistory(String sourceId){return db.sql("select publication_id,source_id,onboarding_version_id,bundle_version,checksum,effective_from,active,created_at from ouf_onboarding.published_configuration where source_id=:s order by bundle_version desc").param("s",sourceId).query().listOfRows();}

  public Map<String,Object> approvalCard(UUID challengeId){Map<String,Object> row=jsonRow(db.sql("select c.challenge_id,c.source_id,c.onboarding_version_id,c.configuration_hash,c.status,c.expires_at,c.created_at,v.version,v.configuration::text configuration,s.name source_name from ouf_onboarding.approval_challenge c join ouf_onboarding.onboarding_version v on v.onboarding_version_id=c.onboarding_version_id join ouf_onboarding.source s on s.source_id=c.source_id where c.challenge_id=:i").param("i",challengeId).query().listOfRows().stream().findFirst().orElseThrow(()->missing("approval challenge")),"configuration");Map<String,Object> out=new LinkedHashMap<>(row);out.put("trustedApprovalRef","ths://approval-challenges/"+challengeId);out.put("changedSections",changedSections((Map<String,Object>)row.get("configuration"),latestConfigurationBefore(String.valueOf(row.get("source_id")),((Number)row.get("version")).intValue())));
    var configuration=(Map<String,Object>)row.get("configuration");
    if(configuration.get("semanticReferenceBindings") instanceof List<?> bindings){
      var reviewBindings=ManagedReviewSnapshot.reviewBindings(bindings);
      if(!bindings.equals(reviewBindings)){
        var reviewConfiguration=new LinkedHashMap<>(configuration);
        reviewConfiguration.put("semanticReferenceBindings",reviewBindings);
        out.put("configuration",reviewConfiguration);
      }
    }
    ConfigurationValidator.spatial(configuration).ifPresent(profile->{out.put("spatialDecision",profile);out.put("spatialDecisionFindings",validator.validate(String.valueOf(row.get("source_id")),configuration).findings().stream().filter(f->f.path().startsWith("/extractionProfile/runtime/udp/spatial")).toList());});return out;}
  @Transactional public Map<String,Object> reject(String sourceId,UUID versionId,UUID challengeId,Actor actor,String correlation,String authenticationContextRef){
    return closeWithoutApproval(sourceId,versionId,challengeId,actor,correlation,authenticationContextRef,null);
  }
  Map<String,Object> closeWithoutApproval(String sourceId,UUID versionId,UUID challengeId,Actor actor,String correlation,
      String authenticationContextRef,String feedback){
    if(!"HUMAN_USER".equals(actor.type()))throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_HUMAN_APPROVAL_REQUIRED","Human decision required");
    var version=lockChallengeVersion(sourceId,versionId);
    int closed=db.sql("""
        update ouf_onboarding.approval_challenge set status='CANCELLED'
        where challenge_id=:c and
        """+OPEN_REVIEW_CHALLENGE.formatted("clock_timestamp()"))
        .param("c",challengeId).param("s",sourceId).param("v",versionId).param("h",version.get("configuration_hash")).update();
    if(closed!=1||!"IN_REVIEW".equals(version.get("state")))throw new DomainFailure(HttpStatus.CONFLICT,
        "ONB_APPROVAL_CHALLENGE_STALE","Challenge expired, stale, or already consumed");
    db.sql("update ouf_onboarding.onboarding_version set state='REJECTED',lock_version=lock_version+1,updated_at=transaction_timestamp() where onboarding_version_id=:v")
        .param("v",versionId).update();
    db.sql("""
        insert into ouf_onboarding.approval_decision(decision_id,challenge_id,onboarding_version_id,actor_subject,
          decision,target_hash,authentication_context_ref,review_outcome,review_feedback)
        values(:id,:c,:v,:actor,'REJECT',:h,:auth,:outcome,cast(:feedback as jsonb))
        """).param("id",UUID.randomUUID()).param("c",challengeId).param("v",versionId).param("actor",actor.subject())
        .param("h",version.get("configuration_hash")).param("auth",authenticationContextRef)
        .param("outcome",feedback==null?null:"CHANGES_REQUESTED",java.sql.Types.VARCHAR)
        .param("feedback",feedback,java.sql.Types.VARCHAR).update();
    audit(sourceId,versionId,correlation,actor,feedback==null?"VERSION_REJECTED":"VERSION_CHANGES_REQUESTED",Map.of("challengeId",challengeId.toString()));
    return version(sourceId,versionId);
  }

  void auditReadinessResume(String source,UUID version,Actor actor,Map<String,Object> detail){audit(source,version,UUID.randomUUID().toString(),actor,"READINESS_RESUME_REQUESTED",detail);}
  private void audit(String source,UUID version,String correlation,Actor actor,String event,Object payload){db.sql("insert into ouf_onboarding.audit_event(audit_event_id,source_id,onboarding_version_id,correlation_id,actor_subject,actor_type,event_type,payload_summary) values(:i,:s,:v,:c,:a,:t,:e,cast(:p as jsonb))").param("i",UUID.randomUUID()).param("s",source).param("v",version).param("c",correlation).param("a",actor.subject()).param("t",actor.type()).param("e",event).param("p",write(payload)).update();}
  String write(Object value){try{return json.writeValueAsString(value==null?Map.of():value);}catch(Exception e){throw bad("ONB_JSON_INVALID",e.getMessage());}}
  <T> T retainedJson(String value,Class<T> type){
    try{return json.readValue(value,type);}
    catch(java.io.IOException e){throw new IllegalStateException("Invalid retained review evidence",e);}
  }
  List<?> newColumnDecisions(Map<String,Object> revision){
    Object value=revision.get("new_columns");
    if(value==null)return List.of();
    try{return json.readValue(value.toString(),List.class);}
    catch(java.io.IOException e){throw new IllegalStateException("Invalid revision decisions in journal",e);}
  }
  private Map<String,Object> latestConfigurationBefore(String sourceId,int version){return db.sql("select configuration::text configuration from ouf_onboarding.onboarding_version where source_id=:s and version<:v and state in ('ACTIVE','SUPERSEDED') order by version desc limit 1").param("s",sourceId).param("v",version).query().listOfRows().stream().findFirst().map(r->jsonRow(r,"configuration")).map(r->(Map<String,Object>)r.get("configuration")).orElse(Map.of());}
  private static List<String> changedSections(Map<String,Object> proposed,Map<String,Object> previous){Set<String> keys=new TreeSet<>();keys.addAll(proposed.keySet());keys.addAll(previous.keySet());return keys.stream().filter(k->!Objects.equals(proposed.get(k),previous.get(k))).toList();}
  @SuppressWarnings("unchecked") private Map<String,Object> jsonRow(Map<String,Object> row,String field){try{Map<String,Object> out=new LinkedHashMap<>(row);Object value=out.get(field);if(value instanceof String s)out.put(field,json.readValue(s,Object.class));return out;}catch(Exception e){throw new IllegalStateException("database JSON decode failure",e);}}
  private static DomainFailure missing(String what){return new DomainFailure(HttpStatus.NOT_FOUND,"ONB_NOT_FOUND",what+" not found");}
  private static DomainFailure invalid(String message){return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_INVALID_STATE_TRANSITION",message);}
  private static DomainFailure bad(String code,String message){return new DomainFailure(HttpStatus.BAD_REQUEST,code,message);}
  private static DomainFailure precondition(){return new DomainFailure(HttpStatus.PRECONDITION_FAILED,"ONB_ETAG_MISMATCH","Stale ETag or immutable version");}
  public record Actor(String subject,String type,Set<String> capabilities){public Actor(String subject,String type){this(subject,type,Set.of());}public Actor{capabilities=capabilities==null?Set.of():Set.copyOf(capabilities);}}
}
