package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionTemplate;

/** Prepares one immutable source review. A delegated request cannot approve or activate it. */
@EnableConfigurationProperties(AcquisitionLimits.class)
@Service
public class ManagedOnboardingReviewService {
  public static final String PREPARE="ouf.managed-source.onboarding.review.prepare";
  public static final String READ="ouf.managed-source.onboarding.read";
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<RowPublication> publications;
  private RowPublication rowPublication(){return publications==null?null:publications.getIfAvailable();}
  private final JdbcClient db;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowCsvPractice csv;
  private final OnboardingService onboarding;
  private final ManagedFileService files;
  @org.springframework.beans.factory.annotation.Autowired private SourceApiService apiSources;
  @org.springframework.beans.factory.annotation.Autowired private org.springframework.beans.factory.ObjectProvider<SourceApiSchemaNotices> schemaNotices;
  private final CanonicalHash hashes;
  private final AuthorizationPolicyRegistry policy;
  private final String publicOrigin;
  private final TransactionTemplate tx;
  private final ManagedValueMapPreparation valueMaps;
  private final AcquisitionLimits acquisitionLimits;
  public record RowModelBinding(String contract,String batchId,String analysisId) {
    public RowModelBinding {
      RowJson.require(RowV2.CONTRACT.equals(contract) && batchId!=null && batchId.matches("[a-f0-9]{64}")
          && analysisId!=null && UUID.fromString(analysisId).toString().equals(analysisId),"ROW_BINDING");
    }
  }
  public record Prepare(String sourceId,UUID onboardingVersionId,long expectedVersion,
      String commandKey,ManagedFileExecutionProposal.Proposal executionProposal,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String candidateAction,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      SourceUnitProfiles.Reference unitProfileRef,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      RowModelBinding rowModelBinding) {
    public Prepare(String sourceId,UUID version,long expectedVersion,String key,ManagedFileExecutionProposal.Proposal proposal,
        String action,SourceUnitProfiles.Reference pin){
      this(sourceId,version,expectedVersion,key,proposal,action,pin,null);
    }
    public Prepare(String sourceId,UUID version,long expectedVersion,String key,ManagedFileExecutionProposal.Proposal proposal,String action){
      this(sourceId,version,expectedVersion,key,proposal,action,null);
    }
    public Prepare(String sourceId,UUID version,long expectedVersion,String key,ManagedFileExecutionProposal.Proposal proposal){
      this(sourceId,version,expectedVersion,key,proposal,null);
    }
  }
  public ManagedOnboardingReviewService(JdbcClient db,OnboardingService onboarding,
      ManagedFileService files,CanonicalHash hashes,AuthorizationPolicyRegistry policy,TransactionTemplate tx,
      ManagedValueMapPreparation valueMaps, AcquisitionLimits acquisitionLimits,
      @Value("${ouf.authorization.ths.public-origin:}") String publicOrigin){
    this.db=db;this.onboarding=onboarding;this.files=files;this.hashes=hashes;
    this.policy=policy;this.publicOrigin=publicOrigin;this.tx=tx;this.valueMaps=valueMaps;
    this.acquisitionLimits=acquisitionLimits;
  }
  private static DomainFailure fail(HttpStatus status,String code){return new DomainFailure(status,code,code);}
  private static void identity(String source,UUID version){
    if(source==null||!source.matches("[A-Za-z0-9_.:-]{1,160}")||version==null)
      throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_IDENTITY_INVALID");
  }
  private void authorize(PrincipalContext principal,String capability,String operation,String source,UUID version){
    identity(source,version);
    if(principal==null||principal.actorType()!=PrincipalContext.ActorType.HUMAN
        ||!principal.scopes().contains(capability))throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_HUMAN_DELEGATION_REQUIRED");
    var resource=new ResourceContext("source",source,principal.tenantId(),null,
        Map.of("onboardingVersionId",version.toString()));
    if(!policy.authorizeActive(principal,resource,capability,operation,Instant.now()).allowed())
      throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED");
  }
  @SuppressWarnings("unchecked") private Map<String,Object> ownedVersion(PrincipalContext p,String source,UUID version){
    var current=onboarding.version(source,version);
    requireManagedOwner(p,source);
    return current;
  }
  @SuppressWarnings("unchecked") private void requireManagedOwner(PrincipalContext p,String source){
    var metadata=(Map<String,Object>)onboarding.source(source).get("metadata");
    if(metadata.containsKey("apiTenantId")) {
      apiSources.requireSourceOwner(p.tenantId(),p.subjectId(),source);
      return;
    }
    if(metadata.containsKey("managedTenantId")&&!Objects.equals(metadata.get("managedTenantId"),p.tenantId()))
      throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED");
    Object raw=metadata.get("managedFileAssetId");
    if(!(raw instanceof String value))throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_MANAGED_SOURCE_REQUIRED");
    files.requireOwner(ManagedFileService.retainedFileId(value),p.subjectId());
  }
  private String url(UUID challenge){
    return ThsPublicOrigin.base(publicOrigin)+"/trusted-human/onboarding/?challenge="+challenge;
  }
  private record Preparation(Map<String,Object> receipt,Map<String,Object> draft,ManagedValueMapPreparation.Admission admission){
    static Preparation done(Map<String,Object> receipt){return new Preparation(receipt,null,null);}
  }

  @Transactional(propagation=Propagation.NOT_SUPPORTED)
  public Map<String,Object> prepare(PrincipalContext p,Prepare request,String correlation){
    if(request==null)throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_REQUEST_INVALID");
    authorize(p,PREPARE,"COMMAND",request.sourceId(),request.onboardingVersionId());
    if(request.commandKey()==null||!request.commandKey().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        ||request.expectedVersion()<0||request.expectedVersion()>9007199254740991L)
      throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_REQUEST_INVALID");
    url(request.onboardingVersionId()); // Validate delivery configuration before any mutation.
    if (csv!=null && csv.contains(request.onboardingVersionId())) {
      requireManagedOwner(p,request.sourceId());
      return csv.prepare(p,request,hashes.of(request));
    }
    var publicationPin=request.unitProfileRef();
    var binding=request.rowModelBinding();
    if(binding!=null && (rowPublication()==null || request.candidateAction()!=null || publicationPin==null
        || !"table:0".equals(publicationPin.unitRef())))throw fail(HttpStatus.CONFLICT,"ROW_BINDING");
    if(request.unitProfileRef()!=null && SourceApiSchema.UNIT_REF.equals(request.unitProfileRef().unitRef())) {
      var selected=apiSources.verify(request.unitProfileRef(),p.tenantId(),p.subjectId());
      var version=ownedVersion(p,request.sourceId(),request.onboardingVersionId());
      var extraction=ManagedReviewSnapshot.child(ManagedReviewSnapshot.object(version.get("configuration")),"extractionProfile");
      if(!request.sourceId().equals(selected.get("source_id")) || !request.unitProfileRef().asMap().equals(
          ManagedReviewSnapshot.child(extraction,"selection").get("unitProfileRef")))
        throw fail(HttpStatus.CONFLICT,"ONB_UNIT_SELECTION_CHANGED");
    } else if(request.unitProfileRef()!=null){
      var pin=request.unitProfileRef();
      var selected=files.resolve(null,null,null,pin,p.tenantId(),p.subjectId());
      var version=ownedVersion(p,request.sourceId(),request.onboardingVersionId());
      var extraction=ManagedReviewSnapshot.child(ManagedReviewSnapshot.object(version.get("configuration")),"extractionProfile");
      var selection=ManagedReviewSnapshot.child(extraction,"selection");
      var evidence=files.evidenceFor(extraction);
      if(!selected.assetId().toString().equals(selection.get("assetId")) || !selected.profileId().toString().equals(selection.get("fileProfileId"))
          || !pin.unitRef().equals(ManagedFileService.unitRef(evidence)))throw fail(HttpStatus.CONFLICT,"ONB_UNIT_SELECTION_CHANGED");
      // The configured ROW rule binds the retained source, not its MCP projection.
      publicationPin=selected.pin()!=null ? selected.pin()
          : files.retainedUnit(evidence,pin);
      if(selected.pin()==null && binding==null)request=new Prepare(request.sourceId(),request.onboardingVersionId(),request.expectedVersion(),request.commandKey(),
          request.executionProposal(),request.candidateAction());
    }
    if(rowPublication()!=null && request.candidateAction()==null)
      rowPublication().prepare(p,ownedVersion(p,request.sourceId(),request.onboardingVersionId()),files,publicationPin,binding,request.expectedVersion());
    String fingerprint=hashes.of(request);
    if(request.candidateAction()!=null && (!Set.of("WITHDRAW","RESTART_DRAFT").contains(request.candidateAction())
        ||request.executionProposal()!=null))throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_REQUEST_INVALID");
    try{
      return prepareAuthorized(p,request,fingerprint,correlation);
    }catch(DomainFailure failure){
      if(!"ONB_DATATYPE_UNRESOLVED".equals(failure.code()))throw failure;
      var properties=new LinkedHashMap<>(failure.properties());
      if(!properties.containsKey("fields")){
        var version=ownedVersion(p,request.sourceId(),request.onboardingVersionId());
        var config=ManagedReviewSnapshot.object(version.get("configuration"));
        properties.putAll(PublishedDatatypes.readerFailure(config,files.projectedTypes(request.sourceId(),
            ManagedReviewSnapshot.child(config,"extractionProfile")),failure).properties());
      }
      List<String> resolutions=new ArrayList<>();
      if(permittedCommand(p,"ouf.managed-source.onboarding.create")
          && files.canReplaceDraft(p,request.sourceId(),request.onboardingVersionId()))resolutions.add("REPLACE_DRAFT");
      if(resolutions.isEmpty() && p.scopes().contains("ouf.onboarding.configuration.write"))resolutions.add("UPDATE_DRAFT");
      if(resolutions.isEmpty() && request.executionProposal()!=null)resolutions.add("CORRECT_EXECUTION_PROPOSAL");
      properties.put("resolutions",resolutions);
      throw new DomainFailure(failure.status(),failure.code(),failure.getMessage(),properties);
    }
  }

  private Map<String,Object> prepareAuthorized(PrincipalContext p,Prepare request,String fingerprint,String correlation){
    var preparation=tx.execute(status->beginPreparation(p,request,fingerprint,correlation));
    if(preparation.admission()==null)return preparation.receipt();
    if(preparation.admission().failure()!=null)throw preparation.admission().failure();
    var claim=preparation.admission().claim();
    Map<String,Object> verified;
    try{
      // Every attempt resolves live. The journal holds only digests and the attempt fence.
      verified=onboarding.verifyValueMapDraft(request.sourceId(),preparation.draft(),
          (ref,digest)->valueMaps.observe(claim,ref,digest));
    }catch(RuntimeException failure){
      throw preparationFailure(claim,failure);
    }
    try{
      return tx.execute(status->{
        lockPreparation(p,request);
        db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:v for update")
            .param("v",request.onboardingVersionId()).query(UUID.class).optional();
        authorize(p,PREPARE,"COMMAND",request.sourceId(),request.onboardingVersionId());
        var current=ownedVersion(p,request.sourceId(),request.onboardingVersionId());
        requireCurrentDraft(current,request);
        @SuppressWarnings("unchecked") var configuration=(Map<String,Object>)current.get("configuration");
        var draft=request.executionProposal()==null?configuration:compileProposal(p,request,current,configuration);
        if(!draft.equals(preparation.draft()))throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_VERSION");
        valueMaps.complete(claim);
        return finishPreparation(p,request,fingerprint,correlation,current,draft,verified);
      });
    }catch(RuntimeException failure){
      throw preparationFailure(claim,failure);
    }
  }

  private RuntimeException preparationFailure(ManagedValueMapPreparation.Claim claim,RuntimeException failure){
    if(failure instanceof DataAccessException)return failure;
    if(failure instanceof DomainFailure domain)return valueMaps.failed(claim,domain);
    valueMaps.failed(claim,fail(HttpStatus.INTERNAL_SERVER_ERROR,"ONB_REVIEW_INTERNAL_ERROR"));
    return failure;
  }

  private void lockPreparation(PrincipalContext p,Prepare request){
    // All command journals share one key namespace, including across source versions.
    db.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:k,0))) locked")
        .param("k","review-command:"+hashes.of(List.of(p.tenantId(),p.subjectId(),request.commandKey()))).query(Integer.class).single();
    db.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:v,0))) locked")
        .param("v",request.onboardingVersionId().toString()).query(Integer.class).single();
  }

  private Preparation beginPreparation(PrincipalContext p,Prepare request,String fingerprint,String correlation){
    lockPreparation(p,request);
    var current=ownedVersion(p,request.sourceId(),request.onboardingVersionId());
    var key=new ManagedValueMapPreparation.Key(p.tenantId(),p.subjectId(),request.commandKey());
    valueMaps.checkKey(key,fingerprint);
    var past=db.sql("select request_hash,result_id from ouf_onboarding.managed_candidate_recovery where tenant_id=:t and subject_id=:s and command_key=:k")
        .param("t",p.tenantId()).param("s",p.subjectId()).param("k",request.commandKey()).query().listOfRows();
    if(!past.isEmpty()){
      if(!fingerprint.equals(past.getFirst().get("request_hash")))throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_COMMAND_CONFLICT");
      UUID result=(UUID)past.getFirst().get("result_id");
      authorize(p,PREPARE,"COMMAND",request.sourceId(),result);
      requireCandidateOwner(p,request.sourceId(),request.onboardingVersionId());
      var resultReview=db.sql("select * from ouf_onboarding.managed_onboarding_review where onboarding_version_id=:v")
          .param("v",result).query().listOfRows();
      if(!resultReview.isEmpty()&&(!p.tenantId().equals(resultReview.getFirst().get("tenant_id"))
          ||!p.subjectId().equals(resultReview.getFirst().get("subject_id"))))throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED");
      return Preparation.done(receipt(ownedVersion(p,request.sourceId(),result),resultReview.isEmpty()?null:resultReview.getFirst()));
    }
    var retained=db.sql("select * from ouf_onboarding.managed_onboarding_review where onboarding_version_id=:v or (tenant_id=:t and subject_id=:s and command_key=:k) for update")
        .param("v",request.onboardingVersionId()).param("t",p.tenantId()).param("s",p.subjectId())
        .param("k",request.commandKey()).query().listOfRows();
    if(!retained.isEmpty()){
      if(retained.size()!=1||!retained.getFirst().get("onboarding_version_id").equals(request.onboardingVersionId())
          ||!retained.getFirst().get("tenant_id").equals(p.tenantId())
          ||!retained.getFirst().get("subject_id").equals(p.subjectId()))
        throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_COMMAND_CONFLICT");
      var review=retained.getFirst();
      if(review.get("command_key").equals(request.commandKey())){
        if(!review.get("request_hash").equals(fingerprint))throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_COMMAND_CONFLICT");
        return Preparation.done(receipt(ownedVersion(p,request.sourceId(),request.onboardingVersionId()),review));
      }
    }
    if(request.candidateAction()!=null||!retained.isEmpty())
      return Preparation.done(recoverCandidate(p,request,fingerprint,retained.isEmpty()?null:retained.getFirst(),correlation));
    requireCurrentDraft(current,request);
    @SuppressWarnings("unchecked") var configuration=(Map<String,Object>)current.get("configuration");
    if(onboarding.source(request.sourceId()).get("metadata") instanceof Map<?,?> metadata && metadata.containsKey("apiTenantId")) {
      var selected=ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(configuration,"extractionProfile"),"selection");
      var row=apiSources.retained(request.sourceId(),files.retainedPin(selected));
      if (!apiSources.compile(configuration,row).equals(configuration)) throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_CONFIGURATION_DRIFT");
      if (Objects.toString(ManagedReviewSnapshot.child(row,"source_schema").get("bindingTitle"),"").isBlank())
        throw fail(HttpStatus.CONFLICT,"ONB_API_BINDING_TITLE_REQUIRED");
    }
    if(request.executionProposal()==null){
      var missing=ManagedFileExecutionProposal.missingSections(configuration);
      if(!missing.isEmpty())throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_EXECUTION_PROPOSAL_REQUIRED",
          "Complete the execution proposal before preparing this draft",Map.of("missingSections",missing));
      var extraction=ManagedReviewSnapshot.child(configuration,"extractionProfile");
      var execution=ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(extraction,"runtime"),"execution");
      var selection=ManagedReviewSnapshot.child(extraction,"selection");
      if(selection.containsKey("fileProfileId") && List.of("INTERNAL_MANAGED_CSV","INTERNAL_MANAGED_XLSX","INTERNAL_MANAGED_GEOPACKAGE")
          .contains(Objects.toString(execution.get("acquisitionMode"),""))){
        var profile=files.evidenceFor(extraction);
        for(var measure:acquisitionLimits.measures(profile).ordered())measure.requireWithinInstallation();
      }
    }
    var draft=request.executionProposal()==null?configuration:compileProposal(p,request,current,configuration);
    ProvenanceMappings.validate(draft,ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(draft,"bundle"),"source"));
    var selection=PublishedDatatypes.valueMapSelection(draft);
    if(selection.isEmpty())return Preparation.done(finishPreparation(p,request,fingerprint,correlation,current,draft,null));
    String selectionHash=hashes.of(List.of(request.expectedVersion(),selection));
    return new Preparation(null,draft,valueMaps.claim(key,request.onboardingVersionId(),fingerprint,selectionHash));
  }

  private static void requireCurrentDraft(Map<String,Object> current,Prepare request){
    if(!ManagedMcpObservation.draftState(current)
        ||((Number)current.get("lock_version")).longValue()!=request.expectedVersion())
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_VERSION");
  }

  private Map<String,Object> compileProposal(PrincipalContext p,Prepare request,Map<String,Object> current,
      Map<String,Object> configuration){
      @SuppressWarnings("unchecked") var metadata=(Map<String,Object>)onboarding.source(request.sourceId()).get("metadata");
      var selection=ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(configuration,"extractionProfile"),"selection");
      if (selection.containsKey("apiProfileId")) {
        var pin=files.retainedPin(selection);
        var snapshot=apiSources.retained(request.sourceId(),pin);
        apiSources.verify(pin,p.tenantId(),p.subjectId());
        var draft=apiSources.compile(configuration,snapshot);
        return ManagedFileExecutionProposal.compile(draft,Map.of(),Map.of(),p.tenantId(),request.executionProposal(),acquisitionLimits);
      }
      UUID selected=ManagedFileService.retainedFileId(selection.get("assetId"));
      if(!selected.toString().equals(metadata.get("managedFileAssetId"))){
        files.requireTenantOwner(selected,p.tenantId(),p.subjectId());
        boolean sameRefusedInput=db.sql("""
            select exists(select 1 from ouf_onboarding.source_property_revision r
              join ouf_onboarding.file_profile f on f.profile_id=:profile
              join ouf_onboarding.onboarding_version anchor on anchor.onboarding_version_id=r.parent_version_id
              join ouf_onboarding.onboarding_version parent on parent.onboarding_version_id=r.onboarding_version_id
              where parent.onboarding_version_id=:parent and parent.state='REJECTED' and r.source_id=:source
                and r.tenant_id=:tenant and r.subject_id=:subject and f.asset_id=:asset
                and parent.configuration #>> '{extractionProfile,selection,fileProfileId}'=cast(:profile as text)
                and (r.replacement_profile_id=:profile or (r.replacement_profile_id is null
                  and anchor.configuration #>> '{extractionProfile,selection,fileProfileId}'=cast(:profile as text))))
            """).param("parent",current.get("parent_version_id"),java.sql.Types.OTHER).param("source",request.sourceId())
            .param("tenant",p.tenantId()).param("subject",p.subjectId()).param("asset",selected)
            .param("profile",ManagedFileService.retainedFileId(selection.get("fileProfileId"))).query(Boolean.class).single();
        if(!sameRefusedInput){
          var pin=files.retainedPin(selection);
          throw assetConflict(p,files.boundSource(selected,pin==null?"table:0":pin.unitRef()));
        }
      }
      var evidence=files.evidenceFor(ManagedReviewSnapshot.child(configuration,"extractionProfile"));
      if(ManagedFileExecutionProposal.UNIT_CONTRACT.equals(request.executionProposal().contract()) && "XLSX".equals(evidence.get("format"))
          && !SourceUnitProfiles.XLSX_READER.equals(ManagedReviewSnapshot.child(evidence,"metadata").get("reader")))
        throw fail(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_UNIT_PROFILE_OUTDATED");
      // A retained layer DRAFT can predate durable unit references. Its runtime already froze the layer name.
      if(request.unitProfileRef()!=null && !selection.containsKey("unitProfileRef") && "LAYER".equals(evidence.get("unitKind"))){
        @SuppressWarnings("unchecked") Map<String,Object> upgraded=onboarding.retainedJson(onboarding.write(configuration),Map.class);
        @SuppressWarnings("unchecked") var extraction=(Map<String,Object>)upgraded.get("extractionProfile");
        @SuppressWarnings("unchecked") var runtime=(Map<String,Object>)extraction.get("runtime");
        @SuppressWarnings("unchecked") var chosen=(Map<String,Object>)extraction.get("selection");
        chosen.put("unitProfileRef",evidence.get("unitProfileRef"));
        for(String field:List.of("unitRef","unitKind","readParameters"))runtime.put(field,evidence.get(field));
        configuration=upgraded;
      }
      var asset=files.scopedAsset(files.asset(selected),ManagedFileService.unitRef(evidence),request.sourceId(),p);
      return ManagedFileExecutionProposal.compile(configuration,asset,evidence,p.tenantId(),request.executionProposal(),acquisitionLimits);
  }

  private Map<String,Object> finishPreparation(PrincipalContext p,Prepare request,String fingerprint,String correlation,
      Map<String,Object> current,Map<String,Object> draft,Map<String,Object> verified){
    var actor=new OnboardingService.Actor(p.subjectId(),"HUMAN_USER",Set.of(PREPARE));
    long version=request.expectedVersion();
    if(rowPublication()!=null){
      draft=rowPublication().attach(p,request.onboardingVersionId(),version,draft);
      if(verified!=null)verified=rowPublication().attach(p,request.onboardingVersionId(),version,verified);
    }
    if(request.executionProposal()!=null || draft.containsKey("rowModel")){
      current=onboarding.patchVersion(request.sourceId(),request.onboardingVersionId(),version,draft,actor,correlation);
      version=((Number)current.get("lock_version")).longValue();
    }
    if(verified==null)current=onboarding.submit(request.sourceId(),request.onboardingVersionId(),version,actor,correlation);
    else{
      if(!verified.equals(draft)){
        current=onboarding.patchVersion(request.sourceId(),request.onboardingVersionId(),version,verified,actor,correlation);
        version=((Number)current.get("lock_version")).longValue();
      }
      current=onboarding.freezeVerifiedDraft(request.sourceId(),request.onboardingVersionId(),version,current,actor,correlation);
    }
    var challenge=onboarding.createChallenge(request.sourceId(),request.onboardingVersionId(),actor,correlation);
    db.sql("insert into ouf_onboarding.managed_onboarding_review(tenant_id,subject_id,command_key,request_hash,source_id,onboarding_version_id,challenge_id,configuration_hash) values(:t,:s,:k,:r,:source,:v,:c,:h)")
        .param("t",p.tenantId()).param("s",p.subjectId()).param("k",request.commandKey()).param("r",fingerprint)
        .param("source",request.sourceId()).param("v",request.onboardingVersionId())
        .param("c",challenge.get("challenge_id")).param("h",current.get("configuration_hash")).update();
    if(current.get("parent_version_id") instanceof UUID parent){
      // Carry the original activation fence through a refusal, even across several redrafts.
      db.sql("""
          insert into ouf_onboarding.source_property_revision(tenant_id,subject_id,command_key,request_hash,source_id,
            parent_version_id,parent_configuration_hash,onboarding_version_id,publication_effect,replacement_profile_id,parent_state_at_prepare)
          select r.tenant_id,r.subject_id,:key,:hash,r.source_id,coalesce(base.parent_version_id,r.onboarding_version_id),
            coalesce(base.parent_configuration_hash,r.configuration_hash),:v,'NEW_PUBLICATION_MAY_START_ACQUISITION',
            cast(parent.configuration #>> '{extractionProfile,selection,fileProfileId}' as uuid),
            coalesce(base.parent_state_at_prepare,'REJECTED')
          from ouf_onboarding.managed_onboarding_review r
          join ouf_onboarding.onboarding_version parent using(onboarding_version_id,source_id)
          join ouf_onboarding.approval_decision d on d.challenge_id=r.challenge_id and d.decision='REJECT'
            and d.target_hash=r.configuration_hash
          left join ouf_onboarding.source_property_revision base on base.onboarding_version_id=r.onboarding_version_id and base.source_id=r.source_id
          where r.onboarding_version_id=:parent and r.source_id=:source and parent.state='REJECTED'
            and r.tenant_id=:tenant and r.subject_id=:subject
            and not exists(select 1 from ouf_onboarding.api_draft_command api where api.version_id=:v)
            and not exists(select 1 from ouf_onboarding.managed_candidate_recovery w where w.result_id=:v and w.operation='RESTART_DRAFT')
          """).param("key","redraft:"+request.onboardingVersionId()).param("hash",fingerprint)
          .param("v",request.onboardingVersionId()).param("parent",parent).param("source",request.sourceId())
          .param("tenant",p.tenantId()).param("subject",p.subjectId()).update();
    }
    freezeSnapshot(current);
    return receipt(current,Map.of("challenge_id",challenge.get("challenge_id"),"configuration_hash",current.get("configuration_hash")));
  }

  private void requireCandidateOwner(PrincipalContext p,String source,UUID version){
    var metadata=(Map<?,?>)onboarding.source(source).get("metadata");
    if(metadata.containsKey("apiTenantId")) {
      apiSources.requireSourceOwner(p.tenantId(),p.subjectId(),source);
      return;
    }
    if(!(metadata.get("managedFileAssetId") instanceof String asset)
        ||(metadata.containsKey("managedTenantId")&&!p.tenantId().equals(metadata.get("managedTenantId"))))
      throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED");
    files.requireTenantOwner(ManagedFileService.retainedFileId(asset),p.tenantId(),p.subjectId());
    db.sql("""
        select f.asset_id from ouf_onboarding.source_property_revision r
        join ouf_onboarding.file_profile f on f.profile_id=r.replacement_profile_id
        where r.onboarding_version_id=:v
        """).param("v",version).query(UUID.class).optional()
        .ifPresent(id->files.requireTenantOwner(id,p.tenantId(),p.subjectId()));
  }

  private void closeCandidate(UUID version,String hash){
    db.sql("update ouf_onboarding.onboarding_version set state='REJECTED',configuration_hash=:h,frozen_at=coalesce(frozen_at,clock_timestamp()),lock_version=lock_version+1,updated_at=clock_timestamp() where onboarding_version_id=:v")
        .param("v",version).param("h",hash).update();
    valueMaps.cancel(version);
    db.sql("update ouf_onboarding.approval_challenge set status='INVALIDATED' where onboarding_version_id=:v and status='CREATED'")
        .param("v",version).update();
    db.sql("update ouf_onboarding.managed_onboarding_review set readiness_generation=readiness_generation+1,readiness_lease_until=null where onboarding_version_id=:v")
        .param("v",version).update();
  }

  /** The file of these open candidates has expired. Their source is free again for a new upload. The caller holds their locks. */
  void closeExpired(Collection<UUID> versions){
    db.sql("""
        select onboarding_version_id,source_id from ouf_onboarding.onboarding_version v
        where onboarding_version_id in (:versions) and state in ('DRAFT','IN_REVIEW')
          and not exists(select from ouf_onboarding.csv_practice p where p.practice_id=v.onboarding_version_id)
        """).param("versions",versions).query().listOfRows().forEach(row->{
          var version=(UUID)row.get("onboarding_version_id");
          closeCandidate(version,hashes.of(onboarding.version((String)row.get("source_id"),version).get("configuration")));
        });
  }

  private Map<String,Object> recoverCandidate(PrincipalContext p,Prepare request,String fingerprint,
      Map<String,Object> review,String correlation){
    String source=request.sourceId();
    UUID version=request.onboardingVersionId();
    String operation=request.candidateAction()==null?"RENEW_CHALLENGE":request.candidateAction();
    if("RENEW_CHALLENGE".equals(operation)&&request.executionProposal()!=null)
      throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_COMMAND_CONFLICT");

    db.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:s,0))) locked")
        .param("s",source).query(Integer.class).single();
    db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:v for update")
        .param("v",version).query(UUID.class).single();
    var current=ownedVersion(p,source,version);
    requireCandidateOwner(p,source,version);
    String hash=hashes.of(current.get("configuration"));
    if((current.get("configuration_hash")!=null&&!hash.equals(current.get("configuration_hash")))
        ||(review!=null&&!hash.equals(review.get("configuration_hash"))))
      throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_CONFIGURATION_DRIFT");
    var actor=new OnboardingService.Actor(p.subjectId(),"HUMAN_USER",Set.of(PREPARE));
    UUID old=review==null?null:(UUID)review.get("challenge_id"),issued=null,result=version;
    if("RENEW_CHALLENGE".equals(operation)){
      if(!"IN_REVIEW".equals(current.get("state"))||old==null||
          db.sql("""
              update ouf_onboarding.approval_challenge set status='EXPIRED'
              where challenge_id=:c and onboarding_version_id=:v and configuration_hash=:h and
              """+RENEWABLE_CHALLENGE).param("c",old).param("v",version).param("h",hash).update()!=1)
        throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_COMMAND_CONFLICT");
    }
    if(((Number)current.get("lock_version")).longValue()!=request.expectedVersion())
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_VERSION");
    switch(operation){
      case "RENEW_CHALLENGE" -> {
        issued=(UUID)onboarding.createChallenge(source,version,actor,correlation).get("challenge_id");
        db.sql("update ouf_onboarding.managed_onboarding_review set challenge_id=:new where challenge_id=:old")
            .param("new",issued).param("old",old).update();
        db.sql("update ouf_onboarding.onboarding_version set lock_version=lock_version+1 where onboarding_version_id=:v")
            .param("v",version).update();
        review=new LinkedHashMap<>(review);review.put("challenge_id",issued);
      }
      case "WITHDRAW" -> {
        if(!Set.of("DRAFT","IN_REVIEW","APPROVED").contains(current.get("state"))||
            db.sql("select exists(select 1 from ouf_onboarding.published_configuration where onboarding_version_id=:v)")
                .param("v",version).query(Boolean.class).single())
          throw fail(HttpStatus.CONFLICT,"ONB_CANDIDATE_WITHDRAW_NOT_ALLOWED");
        if(!"DRAFT".equals(current.get("state"))){
          var envelope=onboarding.previewPublication(current);
          if(envelope.exceedsLimit())onboarding.auditEnvelopeWithdrawal(source,version,actor,correlation,envelope);
        }
        closeCandidate(version,hash);
      }
      case "RESTART_DRAFT" -> {
        // Only the latest never-published lineage can restart. Active parents use revision.prepare.
        boolean eligible=db.sql("""
            select not exists(select 1 from ouf_onboarding.published_configuration where source_id=:s)
              and not exists(select 1 from ouf_onboarding.onboarding_version where source_id=:s
                and (version>:n or state in ('DRAFT','IN_REVIEW','APPROVED','ACTIVE','REVOKED')))
              and not exists(select 1 from ouf_onboarding.source_property_revision where onboarding_version_id=:v)
            """).param("s",source).param("n",current.get("version")).param("v",version).query(Boolean.class).single();
        if(!eligible||!"REJECTED".equals(current.get("state")))throw fail(HttpStatus.CONFLICT,"ONB_CANDIDATE_RESTART_NOT_ALLOWED");
        var draft=onboarding.cloneVersion(source,version,actor,correlation);
        result=(UUID)draft.get("onboarding_version_id");
        @SuppressWarnings("unchecked") var configuration=(Map<String,Object>)draft.get("configuration");
        int number=((Number)draft.get("version")).intValue();
        SourceRevisionService.revisionMetadata(configuration,number);
        if(configuration.get("extractionProfile") instanceof Map<?,?> extraction
            &&extraction.get("runtime") instanceof Map<?,?> runtime&&runtime.get("execution") instanceof Map<?,?> raw){
          @SuppressWarnings("unchecked") var execution=(Map<String,Object>)raw;
          if(source.equals(execution.get("sourceSchemaId")))execution.put("sourceSchemaVersion",String.valueOf(number));
        }
        onboarding.patchVersion(source,result,((Number)draft.get("lock_version")).longValue(),configuration,actor,correlation);
        review=null;
      }
      default -> throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_REQUEST_INVALID");
    }
    db.sql("""
        insert into ouf_onboarding.managed_candidate_recovery
          (tenant_id,subject_id,command_key,request_hash,operation,source_id,candidate_id,result_id,previous_challenge,issued_challenge)
        values(:t,:u,:k,:h,:op,:s,:v,:result,:old,:issued)
        """).param("t",p.tenantId()).param("u",p.subjectId()).param("k",request.commandKey()).param("h",fingerprint)
        .param("op",operation).param("s",source).param("v",version).param("result",result)
        .param("old",old,java.sql.Types.OTHER).param("issued",issued,java.sql.Types.OTHER).update();
    return receipt(onboarding.version(source,result),review);
  }

  /** Internal owner composition; called in the revision transaction after full validation/submission. */
  Map<String,Object> registerReview(PrincipalContext p,String source,UUID version,String key,String fingerprint,
      Map<String,Object> frozen,OnboardingService.Actor actor,String correlation){
    url(version);
    var challenge=onboarding.createChallenge(source,version,actor,correlation);
    db.sql("insert into ouf_onboarding.managed_onboarding_review(tenant_id,subject_id,command_key,request_hash,source_id,onboarding_version_id,challenge_id,configuration_hash) values(:t,:s,:k,:r,:source,:v,:c,:h)")
        .param("t",p.tenantId()).param("s",p.subjectId()).param("k",key).param("r",fingerprint)
        .param("source",source).param("v",version).param("c",challenge.get("challenge_id")).param("h",frozen.get("configuration_hash")).update();
    freezeSnapshot(frozen);
    return receipt(frozen,Map.of("challenge_id",challenge.get("challenge_id"),"configuration_hash",frozen.get("configuration_hash")));
  }


  private Map<?,?> buildSnapshot(Map<String,Object> version){
    var config=ManagedReviewSnapshot.object(version.get("configuration"));
    var extraction=ManagedReviewSnapshot.child(config,"extractionProfile");
    var selection=ManagedReviewSnapshot.child(extraction,"selection");
    var runtime=ManagedReviewSnapshot.child(extraction,"runtime");
    if(selection.containsKey("apiProfileId")) {
      String sourceId=(String)version.get("source_id");
      var row=apiSources.retained(sourceId,files.retainedPin(selection));
      var source=onboarding.source(sourceId);
      var snapshot=ManagedReviewSnapshot.build(config,Map.of(),SourceApiService.mappingProfile(row),source.get("owner_ref"),source.get("name"),acquisitionLimits);
      snapshot.put("api",SourceApiCompilation.reviewCard(row));
      return snapshot;
    }
    if(!selection.containsKey("assetId")&&!selection.containsKey("fileProfileId"))return Map.of(); // Non-file revision.
    UUID assetId=ManagedFileService.retainedFileId(selection.get("assetId")),profileId=ManagedFileService.retainedFileId(selection.get("fileProfileId"));
    var profile=files.evidenceFor(extraction);
    var asset=files.scopedAsset(files.asset(assetId),ManagedFileService.unitRef(profile),(String)version.get("source_id"),null);
    if(!Objects.equals(asset.get("source_id"),version.get("source_id"))||!Objects.equals(asset.get("content_hash"),runtime.get("contentHash")))
      throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_CONFIGURATION_DRIFT");
    var source=onboarding.source((String)version.get("source_id"));
    return ManagedReviewSnapshot.build(config,asset,profile,source.get("owner_ref"),source.get("name"),acquisitionLimits);
  }
  private void freezeSnapshot(Map<String,Object> version){
    db.sql("insert into ouf_onboarding.managed_review_snapshot values(:v,cast(:snapshot as jsonb))")
        .param("v",version.get("onboarding_version_id")).param("snapshot",onboarding.write(buildSnapshot(version))).update();
  }
  private Map<?,?> snapshot(Map<String,Object> version){
    return db.sql("select snapshot::text from ouf_onboarding.managed_review_snapshot where onboarding_version_id=:v")
        .param("v",version.get("onboarding_version_id")).query(String.class).optional()
        .<Map<?,?>>map(value->onboarding.retainedJson(value,Map.class)).orElseGet(()->buildSnapshot(version));
  }
  private List<?> feedback(Object version){
    return db.sql("select review_feedback::text from ouf_onboarding.approval_decision where onboarding_version_id=:v and review_outcome='CHANGES_REQUESTED'")
        .param("v",version).query(String.class).optional().map(value->onboarding.retainedJson(value,List.class)).orElse(List.of());
  }

  /** Resolve a current reference from owner state, not chatbot memory. */
  // The owner read also persists the authorization decision in this transaction.
  @Transactional(isolation=Isolation.REPEATABLE_READ)
  public Map<String,Object> readLatest(PrincipalContext p,String source){
    return readLatest(p,source,null);
  }

  @Transactional(isolation=Isolation.REPEATABLE_READ) @SuppressWarnings("unchecked")
  public Map<String,Object> readLatest(PrincipalContext p,String source,String ifObservationVersion){
    UUID version=latestVersionId(source);
    if (version==null) {
      if (!permittedLatest(p,source,null) || !apiSources.ownsSource(p.tenantId(),p.subjectId(),source))
        throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED");
      return SourceApiNext.registration(apiSources.readSource(p.tenantId(),p.subjectId(),source));
    }
    requireLatestOwner(p,source,version);
    if (csv!=null && csv.contains(version)) {
      visibleReviews(p,source,version);
      return csv.latest(p,source,version);
    }
    return readAuthorized(p,source,version,ifObservationVersion);
  }

  /** The state alone of a CSV practice, for an owner reading that has its own permission. */
  Optional<ManagedMcpObservation.State> csvState(PrincipalContext p,String source,UUID version) {
    if (csv==null || !csv.contains(version)) return Optional.empty();
    return Optional.of(csv.state(p,source,version));
  }

  public boolean mayReadApiLatest(PrincipalContext p,String source) {
    try { return permittedLatest(p,source,latestVersionId(source)); }
    catch (IllegalStateException unavailable) { return false; }
  }

  Optional<Map<String,Object>> readApiConversation(PrincipalContext p, String source, UUID profile) {
    if (!permittedLatest(p, source, latestVersionId(source))) throw SourceApiConversation.denied();
    apiSources.requireSourceOwner(p.tenantId(), p.subjectId(), source);
    return db.sql("""
        select v.onboarding_version_id from ouf_onboarding.onboarding_version v
        where v.source_id=:source and v.configuration#>>'{extractionProfile,selection,apiProfileId}'=cast(:profile as text)
        order by v.version desc limit 1
        """).param("source", source).param("profile", profile).query(UUID.class).optional().map(version -> {
          var current = onboarding.version(source, version);
          var review = db.sql("""
              select * from ouf_onboarding.managed_onboarding_review
              where onboarding_version_id=:v and tenant_id=:t and subject_id=:u
              """).param("v", version).param("t", p.tenantId()).param("u", p.subjectId()).query().listOfRows().stream().findFirst().orElse(null);
          var result = new LinkedHashMap<>(receipt(current, review));
          if (review != null) result.put("expiresAt", ((java.sql.Timestamp)onboarding.approvalCard((UUID)review.get("challenge_id")).get("expires_at")).toInstant().toString());
          return result;
        });
  }

  private boolean permittedLatest(PrincipalContext p,String source,UUID version) {
    var attributes=version==null ? Map.<String,String>of() : Map.of("onboardingVersionId",version.toString());
    return p!=null && p.actorType()==PrincipalContext.ActorType.HUMAN && p.scopes().contains(READ)
        && policy.authorizeActive(p,new ResourceContext("source",source,p.tenantId(),null,attributes),
            READ,"READ",Instant.now()).allowed();
  }

  private UUID latestVersionId(String source) {
    if(source==null||!source.matches("[A-Za-z0-9_.:-]{1,160}"))throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_IDENTITY_INVALID");
    return db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where source_id=:s order by version desc limit 1")
        .param("s",source).query(UUID.class).optional().orElse(null);
  }

  private UUID latestReadableVersion(PrincipalContext p,String source){
    UUID version=latestVersionId(source);
    if(version==null) throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED");
    return requireLatestOwner(p,source,version);
  }

  private UUID requireLatestOwner(PrincipalContext p,String source,UUID version){
    authorize(p,READ,"READ",source,version);
    var metadata=(Map<String,Object>)onboarding.source(source).get("metadata");
    if(metadata.containsKey("apiTenantId")) {
      apiSources.requireSourceOwner(p.tenantId(),p.subjectId(),source);
      return version;
    }
    boolean proven=metadata.containsKey("managedTenantId")
      ?Objects.equals(metadata.get("managedTenantId"),p.tenantId())
      :db.sql("select 1 from ouf_onboarding.managed_onboarding_review where source_id=:source and tenant_id=:tenant and subject_id=:subject limit 1")
        .param("source",source).param("tenant",p.tenantId()).param("subject",p.subjectId()).query(Integer.class).optional().isPresent();
    if(!proven)throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_OWNER_SCOPE_UNPROVEN");
    return version;
  }

  @Transactional(isolation=Isolation.REPEATABLE_READ)
  public Map<String,Object> read(PrincipalContext p,String source,UUID version){
    return read(p,source,version,null);
  }

  @Transactional(isolation=Isolation.REPEATABLE_READ)
  public Map<String,Object> read(PrincipalContext p,String source,UUID version,String ifObservationVersion){
    authorize(p,READ,"READ",source,version);
    if (csv!=null && csv.contains(version)) return csv.read(p,source,version);
    return readAuthorized(p,source,version,ifObservationVersion);
  }

  private List<Map<String,Object>> visibleReviews(PrincipalContext p,String source,UUID version){
    requireManagedOwner(p,source);
    var retained=db.sql("select * from ouf_onboarding.managed_onboarding_review where onboarding_version_id=:v")
        .param("v",version).query().listOfRows();
    if(!retained.isEmpty()&&(!Objects.equals(retained.getFirst().get("tenant_id"),p.tenantId())||!Objects.equals(retained.getFirst().get("subject_id"),p.subjectId())))throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHORIZATION_DENIED");
    return retained;
  }

  private boolean permittedCommand(PrincipalContext p,String capability){
    if(p==null || p.actorType()!=PrincipalContext.ActorType.HUMAN || !p.scopes().contains(capability))return false;
    try{
      return policy.authorizeActive(p,new ResourceContext("capability",null,p.tenantId(),null,Map.of()),
          capability,"COMMAND",Instant.now()).allowed();
    }catch(IllegalStateException unavailable){
      // A missing active policy cannot prove this optional recovery hint.
      return false;
    }
  }

  DomainFailure assetConflict(PrincipalContext p,String bound){
    String code="ONB_REVISION_ASSET_SOURCE_CONFLICT";
    return new DomainFailure(HttpStatus.CONFLICT,code,code,assetConflictProperties(p,bound));
  }

  Map<String,Object> assetConflictProperties(PrincipalContext p,String bound){
    var properties=new LinkedHashMap<String,Object>();
    var resolutions=new ArrayList<String>();
    if(p!=null && bound!=null && p.scopes().contains(READ)){
      try{
        UUID version=latestReadableVersion(p,bound);
        visibleReviews(p,bound,version);
        properties.put("boundSourceId",bound);
        var current=onboarding.version(bound,version);
        if(SourceRevisionService.revisionEligible(db,current) && SourceRevisionService.permitted(policy,p,bound,version,
            SourceRevisionService.PREPARE,"COMMAND"))resolutions.add("CREATE_REVISION");
        else if(permittedCommand(p,"ouf.managed-source.onboarding.create") && files.canReplaceDraft(p,bound,version))
          resolutions.add("CREATE_REVISION");
      }catch(DomainFailure denied){
        if(denied.status()!=HttpStatus.FORBIDDEN && denied.status()!=HttpStatus.NOT_FOUND
            && !Set.of("ONB_REVIEW_MANAGED_SOURCE_REQUIRED","ONB_REVIEW_IDENTITY_INVALID","ONB_REVIEW_CONFIGURATION_DRIFT").contains(denied.code()))throw denied;
      }catch(IllegalStateException unavailable){
        // Without a policy decision, return only independently authorized resolutions.
      }
    }
    if(permittedCommand(p,"ouf.managed-source.file.upload"))
      resolutions.add("UPLOAD_NEW_FILE");
    properties.put("resolutions",resolutions);
    return properties;
  }

  private Map<String,Object> readAuthorized(PrincipalContext p,String source,UUID version,String ifObservationVersion){
    var current=db.sql("""
        select source_id,onboarding_version_id,state,lock_version,configuration_hash,version
        from ouf_onboarding.onboarding_version where source_id=:s and onboarding_version_id=:v
        """).param("s",source).param("v",version).query().listOfRows().stream().findFirst()
        .orElseThrow(()->new DomainFailure(HttpStatus.NOT_FOUND,"ONB_NOT_FOUND","version not found"));
    var retained=visibleReviews(p,source,version);
    var loadVersion=(java.util.function.Supplier<Map<String,Object>>)()->onboarding.version(source,version);
    var observation=observe(current,retained.isEmpty()?null:retained.getFirst(),loadVersion);
    if(observation.version().equals(ifObservationVersion)){
      var unchanged=new LinkedHashMap<String,Object>();
      for(String field:List.of("sourceId","onboardingVersionId","state","lockVersion","workflowState","reasonCode","allowedActions","observationVersion"))
        unchanged.put(field,observation.fields().get(field));
      if(ManagedMcpObservation.draftState(current))
        for(String field:List.of("executionProposalRequired","missingSections"))unchanged.put(field,observation.fields().get(field));
      unchanged.put("unchanged",true);
      return unchanged;
    }
    return render(observation,loadVersion);
  }

  private static final String RENEWABLE_CHALLENGE="""
      status in ('CREATED','EXPIRED') and expires_at<=statement_timestamp()
        and not exists(select 1 from ouf_onboarding.approval_decision where onboarding_version_id=:v)
      """;
  private record Observation(Map<String,Object> fields,String feedback,boolean latestRefusal,String version){}

  Map<String,Object> receipt(Map<String,Object> current,Map<String,Object> review){
    return render(observe(current,review,()->current),()->current);
  }

  private Observation observe(Map<String,Object> current,Map<String,Object> review,
      java.util.function.Supplier<Map<String,Object>> loadVersion){
    var result=new LinkedHashMap<String,Object>();
    result.put("sourceId",current.get("source_id"));result.put("onboardingVersionId",current.get("onboarding_version_id"));
    result.put("state",current.get("state"));result.put("lockVersion",current.get("lock_version"));
    result.put("configurationHash",current.get("configuration_hash"));
    if(ManagedMcpObservation.draftState(current))ManagedMcpObservation.describeDraft(result,loadVersion.get());
    if("REJECTED".equals(current.get("state"))&&db.sql("select exists(select 1 from ouf_onboarding.managed_candidate_recovery where candidate_id=:v and operation='WITHDRAW')")
        .param("v",current.get("onboarding_version_id")).query(Boolean.class).single())result.put("candidateDisposition","WITHDRAWN");
    result.put("humanApprovalRequired",!Set.of("APPROVED","ACTIVE","SUPERSEDED").contains(current.get("state")));
    UploadedFileExpiry.file(db,(UUID)current.get("onboarding_version_id")).ifPresent(file->files.expiry(List.of(file)).values().stream()
        .filter(expiry->!"SCHEDULED".equals(expiry.get("phase"))).forEach(expiry->result.put("fileExpiry",expiry)));
    // Closed by the expiry of its file: nobody refused it.
    if("REJECTED".equals(current.get("state"))&&result.get("fileExpiry") instanceof Map<?,?> expiry&&"EXPIRED".equals(expiry.get("phase"))
        &&!db.sql("select exists(select from ouf_onboarding.approval_decision where onboarding_version_id=:v)")
            .param("v",current.get("onboarding_version_id")).query(Boolean.class).single())result.put("candidateDisposition","WITHDRAWN");
    if(review!=null){
      if(!Objects.equals(review.get("configuration_hash"),current.get("configuration_hash")))
        throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_CONFIGURATION_DRIFT");
      UUID id=(UUID)review.get("challenge_id");
      var challenge=db.sql("""
          select status,expires_at,expires_at<=statement_timestamp() expired,
          (onboarding_version_id=:v and configuration_hash=:h and (
          """+RENEWABLE_CHALLENGE+")) renewable, ("+OnboardingService.OPEN_REVIEW_CHALLENGE.formatted("statement_timestamp()")
          +") pending from ouf_onboarding.approval_challenge where challenge_id=:c")
          .param("c",id).param("v",current.get("onboarding_version_id")).param("h",current.get("configuration_hash"))
          .param("s",current.get("source_id"))
          .query().singleRow();
      boolean inReview="IN_REVIEW".equals(current.get("state"));
      result.put("challengeId",id);result.put("challengeStatus",challenge.get("status"));
      result.put("expiresAt",challenge.get("expires_at"));result.put("reviewUrl",url(id));
      result.put("challengeExpired",challenge.get("expired"));
      result.put("challengeRenewable",inReview&&Boolean.TRUE.equals(challenge.get("renewable")));
      result.put("humanReviewPending",inReview&&Boolean.TRUE.equals(challenge.get("pending")));
    }
    boolean envelopeBlocked=false;
    if(review!=null&&Set.of("IN_REVIEW","APPROVED").contains(current.get("state"))){
      var frozenVersion=loadVersion.get();
      if(onboarding.provenancePublicationBlocked(frozenVersion))result.put("provenancePublicationBlocked",true);
      var size=onboarding.previewPublication(frozenVersion);
      envelopeBlocked=size.exceedsLimit();
      if(envelopeBlocked)result.put("publicationEnvelopeBlock",size);
    }
    String notes=null;
    boolean latestRefusal=false;
    if("REJECTED".equals(current.get("state"))&&review!=null){
      if(!"WITHDRAWN".equals(result.get("candidateDisposition"))){
        notes=db.sql("select review_feedback::text from ouf_onboarding.approval_decision where onboarding_version_id=:v and review_outcome='CHANGES_REQUESTED'")
            .param("v",current.get("onboarding_version_id")).query(String.class).optional().filter(value->!"[]".equals(value)).orElse(null);
        if(notes!=null)result.put("state","CHANGES_REQUESTED");
      }
      latestRefusal=db.sql("select not exists(select 1 from ouf_onboarding.onboarding_version where source_id=:s and version>:n)")
          .param("s",current.get("source_id")).param("n",current.get("version")).query(Boolean.class).single();
      if(latestRefusal&&review.get("tenant_id") instanceof String tenant&&review.get("subject_id") instanceof String subject){
        boolean allowed=files.sameFileRedraftAllowed((UUID)current.get("onboarding_version_id"),(String)current.get("source_id"),tenant,subject);
        if(notes!=null||allowed)result.put("sameFileRedraftAllowed",allowed);
      }
    }
    var publications=db.sql("select publication_id,checksum,active from ouf_onboarding.published_configuration where onboarding_version_id=:v order by created_at desc limit 1")
        .param("v",current.get("onboarding_version_id")).query().listOfRows();
    if(!publications.isEmpty())result.put("publication",publications.getFirst());
    result.put("ingestionCompatibilityObserved",db.sql("select coalesce((select compatible from ouf_onboarding.consumer_compatibility_attestation where onboarding_version_id=:v and consumer='INGESTION_RUNTIME' and configuration_hash=:h order by created_at desc,attestation_id desc limit 1),false)")
        .param("v",current.get("onboarding_version_id")).param("h",current.get("configuration_hash")).query(Boolean.class).single());
    if(review!=null){
      var budget=budgetState((UUID)review.get("challenge_id"));boolean session=budget.get("readiness_session_id")!=null;
      var value=new LinkedHashMap<String,Object>();
      for(String key:List.of("readiness_started_at","readiness_attempts","readiness_generation","readiness_phase",
          "readiness_lease_until","readiness_next_at","readiness_last_code"))value.put(key,budget.get(key));
      value.put("profile",session?"managed-review-recovery.v1":"managed-review-activation.v1");
      value.put("maximumAttempts",session?budget.get("session_maximum_attempts"):128);
      value.put("maximumElapsedSeconds",session?budget.get("session_maximum_seconds"):86400);
      value.put("cumulativeAttempts",budget.get("readiness_attempts"));
      value.put("sessionAttempts",((Number)budget.get("readiness_attempts")).longValue()
          -(session?((Number)budget.get("session_base_attempts")).longValue():0));
      value.put("sessionId",budget.get("readiness_session_id"));value.put("decisionRef",budget.get("decision_ref"));
      value.put("budgetExpiresAt",budget.get("budget_deadline"));
      value.put("budgetExhausted",requiresHumanBudget(budget));
      value.put("alertOpen",Boolean.TRUE.equals(budget.get("budget_exhausted")) && !"ACTIVE".equals(budget.get("readiness_phase")));
      value.put("counterLineageVerified",Boolean.TRUE.equals(budget.get("budget_lineage_valid")));
      boolean approved=!envelopeBlocked&&!result.containsKey("provenancePublicationBlocked")
          &&approvedReview(current,result.get("challengeStatus"));
      value.put("humanRecheckAllowed",approved&&recheckDenial(budget)==null);
      value.put("humanActivationAllowed",approved&&activationDenial(budget)==null);
      value.put("leased",Boolean.TRUE.equals(budget.get("leased")));
      value.put("delayed",Boolean.TRUE.equals(budget.get("delayed")));
      String reason=budgetGrantReason(current,budget);
      boolean available=approved&&reason!=null&&requiresHumanBudget(budget);
      value.put("humanBudgetGrantAvailable",available);
      if(available)value.put("reconciledBudgetReason",reason);
      value.put("newBudgetProfile",Map.of("profile","managed-review-recovery.v1","maximumAttempts",3,"maximumElapsedSeconds",900));
      value.put("requiresAuthenticatedHumanResume",true);result.put("activationProgress",value);
    }
    if (Set.of("APPROVED","REVOKED","SUPERSEDED").contains(current.get("state")))
      RowPeriodicInstall.status(db,(UUID)current.get("onboarding_version_id")).ifPresent(state->{
        result.put("installMessage",RowPeriodicInstall.message(state));
        result.put("activationProgress",Map.of("leased",!RowPeriodicInstall.stopped(state),
            "humanActivationAllowed",false,"requiresAuthenticatedHumanResume",false,"installState",state));
      });
    var fields=ManagedMcpObservation.version(result,SourceRevisionService.revisionEligible(db,current));
    // Never make an observation validator a digest of a private THS comment.
    String validator=hashes.of(List.of(CodelistChatProjection.workflow(fields),notes!=null,latestRefusal));
    fields.put("observationVersion",validator);
    return new Observation(fields,notes,latestRefusal,validator);
  }

  private Map<String,Object> render(Observation observation,java.util.function.Supplier<Map<String,Object>> loadVersion){
    var result=observation.fields();
    if(result.containsKey("publicationEnvelopeBlock")){
      result.put("nextAction",Map.of("tool","source.onboarding.review.prepare","candidateAction","WITHDRAW",
          "sourceId",result.get("sourceId"),"onboardingVersionId",result.get("onboardingVersionId"),
          "expectedVersion",result.get("lockVersion"),"newCommandKeyRequired",true,
          "instruction","Ritira questa proposta e prepara una nuova revisione più piccola con l’agente."));
    }else if(Boolean.TRUE.equals(result.get("challengeExpired"))&&"IN_REVIEW".equals(result.get("state"))
        &&Set.of("CREATED","EXPIRED").contains(result.get("challengeStatus")))
      result.put("nextAction",Map.of("tool","source.onboarding.review.prepare","sourceId",result.get("sourceId"),
          "onboardingVersionId",result.get("onboardingVersionId"),"expectedVersion",result.get("lockVersion"),
          "newCommandKeyRequired",true));
    if(observation.feedback()!=null)
      result.put("changesRequested",true);
    if(observation.latestRefusal()&&(observation.feedback()!=null||Boolean.TRUE.equals(result.get("sameFileRedraftAllowed")))){
      var current=loadVersion.get();
      var selection=ManagedReviewSnapshot.child(ManagedReviewSnapshot.child(ManagedReviewSnapshot.object(current.get("configuration")),"extractionProfile"),"selection");
      if(selection.containsKey("assetId")&&selection.containsKey("fileProfileId"))
        result.put("nextAction",Map.of("tool","source.onboarding.create","sourceId",current.get("source_id"),
            "assetId",selection.get("assetId"),"profileId",selection.get("fileProfileId"),"newCommandKeyRequired",true,
            "instruction",observation.feedback()==null?"Prepara una nuova bozza più piccola sullo stesso file.":
                "Prepara una nuova bozza sullo stesso file tenendo conto delle modifiche richieste."));
    }
    return result;
  }
  private Map<String,Object> humanReview(PrincipalContext p,UUID challenge){
    var rows=db.sql("select * from ouf_onboarding.managed_onboarding_review where challenge_id=:c and tenant_id=:t")
        .param("c",challenge).param("t",p.tenantId()).query().listOfRows();
    if(rows.isEmpty())throw fail(HttpStatus.NOT_FOUND,"ONB_REVIEW_NOT_FOUND");
    var review=rows.getFirst();
    authorize(p,"ouf.onboarding.configuration.write","COMMAND",String.valueOf(review.get("source_id")),(UUID)review.get("onboarding_version_id"));
    return review;
  }
  private UUID csvReview(PrincipalContext p,UUID challenge) {
    if (csv==null) return null;
    UUID id=csv.challenge(p.tenantId(),challenge).orElse(null);
    if (id!=null) {
      String source=db.sql("select source_id from ouf_onboarding.csv_practice where practice_id=:p").param("p",id)
          .query(String.class).single();
      authorize(p,"ouf.onboarding.configuration.write","COMMAND",source,id);
    }
    return id;
  }
  public Map<String,Object> humanMeanings(PrincipalContext p,UUID challenge,RowCsvMeanings.Command command) {
    UUID id=csvReview(p,challenge);
    if (id==null) throw new SecurityException();
    try { return csv.meanings(p,challenge,id,command); }
    catch (IllegalArgumentException invalid) {
      String code=RowCsvAccess.PERSONAL.equals(invalid.getMessage())?RowCsvAccess.PERSONAL:RowCsvMeanings.SELECTION;
      throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
          org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,code,code);
    }
  }

  public Map<String,Object> humanAccess(PrincipalContext p,UUID challenge,RowCsvAccess.Command command) {
    UUID id=csvReview(p,challenge);
    if (id==null) throw new SecurityException();
    try { return csv.access(p,challenge,id,command); }
    catch (IllegalArgumentException invalid) {
      if (RowV2.INVALID_SELECTION.equals(invalid.getMessage()) || RowCsvAccess.PERSONAL.equals(invalid.getMessage())
          || RowCsvAccess.CONFLICT.equals(invalid.getMessage()))
        throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
            org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,invalid.getMessage(),invalid.getMessage());
      throw invalid;
    }
  }

  /** The values of the file, for the trusted page only: no other route may call this. */
  public com.fasterxml.jackson.databind.node.ObjectNode humanValues(PrincipalContext p,UUID challenge,int from) {
    UUID id=csvReview(p,challenge);
    if (id==null) throw new SecurityException();
    return csv.values(p,challenge,id,from);
  }

  /** The rows of a card, for the trusted page only: no other route may call these. */
  public com.fasterxml.jackson.databind.node.ObjectNode humanRows(PrincipalContext p,UUID challenge,Integer line) {
    return csv.rowSheet(p,challenge,rowReview(p,challenge),line);
  }

  public Map<String,Object> humanContinueVisible(PrincipalContext p,UUID challenge,int version,int revision,UUID receipt) {
    return csv.continueVisible(p,challenge,rowReview(p,challenge),version,revision,receipt);
  }

  public byte[] humanRowList(PrincipalContext p,UUID challenge) { return csv.rowList(p,challenge,rowReview(p,challenge)); }

  public Map<String,Object> humanRowChoice(PrincipalContext p,UUID challenge,RowCsvChoices.Command command) {
    return csv.rows(p,challenge,rowReview(p,challenge),command);
  }

  /** The practice whose file has no row that can enter: there is no card yet. */
  public com.fasterxml.jackson.databind.node.ObjectNode humanRefusedRows(PrincipalContext p,UUID practice,Integer line) {
    if (csv==null || !csv.contains(practice)) throw new SecurityException();
    return csv.rowSheet(p,null,practice,line);
  }

  public Map<String,Object> humanRefusedRowAnswer(PrincipalContext p,UUID practice,RowCsvChoices.Command command) {
    if (csv==null || !csv.contains(practice)) throw new SecurityException();
    return csv.answerRows(p,practice,command);
  }

  public byte[] humanRefusedRowList(PrincipalContext p,UUID practice) {
    if (csv==null || !csv.contains(practice)) throw new SecurityException();
    return csv.rowList(p,null,practice);
  }

  private UUID rowReview(PrincipalContext p,UUID challenge) {
    UUID id=csvReview(p,challenge);
    if (id==null) throw new SecurityException();
    return id;
  }

  /** Only the card read after CSV resolution and authorization uses CSV error handling. */
  public static final class CsvCardFailure extends RuntimeException {
    private CsvCardFailure(RuntimeException cause) { super("CSV card read failed",cause); }
    @Override public RuntimeException getCause() { return (RuntimeException)super.getCause(); }
  }

  public Map<String,Object> humanCard(PrincipalContext p,UUID challenge){
    UUID id=csvReview(p,challenge);
    if (id!=null) {
      try { return csv.card(p,challenge,id); }
      catch (RuntimeException failure) { throw new CsvCardFailure(failure); }
    }
    var checked=humanReview(p,challenge);
    var prior=onboarding.version((String)checked.get("source_id"),(UUID)checked.get("onboarding_version_id"));
    if(Set.of("IN_REVIEW","APPROVED").contains(prior.get("state")))
      verifyRowRelease(p,ManagedReviewSnapshot.object(prior.get("configuration")));
    return tx.execute(status -> humanCardLocked(p,challenge,prior));
  }

  private Map<String,Object> humanCardLocked(PrincipalContext p,UUID challenge,Map<String,Object> prior){
    var review=humanReview(p,challenge);
    String source=String.valueOf(review.get("source_id"));
    UUID versionId=(UUID)review.get("onboarding_version_id");
    var file=UploadedFileExpiry.file(db,versionId);
    file.ifPresent(id->UploadedFileExpiry.requireAvailable(db,id));
    var comparison=schemaNotices.getObject().authorizedComparison(p,source,versionId);
    var card=new LinkedHashMap<>(onboarding.approvalCard(challenge));
    var version=onboarding.version(source,versionId);
    if(!Objects.equals(prior.get("configuration_hash"),version.get("configuration_hash")))throw fail(HttpStatus.CONFLICT,"ROW_STALE_VERSION");
    card.put("onboardingState",version.get("state"));card.put("lockVersion",version.get("lock_version"));
    var rowLink=ManagedReviewSnapshot.child(ManagedReviewSnapshot.object(version.get("configuration")),"rowModel");
    if(!rowLink.isEmpty())card.put("rowModel",rowLink.get("model"));
    var progress=receipt(version,review);
    card.put("progress",progress);card.put("onboardingState",progress.get("state"));
    if (onboarding.apiTimeZeroPending((String)version.get("source_id"))) card.put("sourceApiConversation",true);
    if(progress.containsKey("publicationEnvelopeBlock")){
      card.remove("configuration");
      return card;
    }
    file.ifPresent(id->files.expiry(List.of(id)).values().forEach(expiry->card.put("fileExpiry",expiry)));
    var snapshot=snapshot(version);
    if(!snapshot.isEmpty())card.put("reviewSnapshot",snapshot);
    comparison.ifPresent(value -> {
      card.put("schemaComparison",value.details());
      card.put("comparisonFingerprint",value.fingerprint());
    });
    if(version.get("parent_version_id") instanceof UUID parentId){
      var parent=onboarding.version((String)version.get("source_id"),parentId);
      // Compare only reviews in the same delegated ownership scope.
      boolean sameScope=db.sql("select exists(select 1 from ouf_onboarding.managed_onboarding_review where onboarding_version_id=:p and tenant_id=:t and subject_id=:s)")
          .param("p",parentId).param("t",review.get("tenant_id")).param("s",review.get("subject_id")).query(Boolean.class).single();
      if(sameScope)card.put("previousReview",Map.of("version",parent.get("version"),"feedback",feedback(parentId),
          "changes",ManagedReviewSnapshot.differences(snapshot(parent),snapshot)));
    }
    var revision=db.sql("""
        select r.parent_version_id,r.parent_configuration_hash,r.publication_effect,p.asset_id,r.replacement_profile_id,r.new_columns
        from ouf_onboarding.source_property_revision r left join ouf_onboarding.file_profile p on p.profile_id=r.replacement_profile_id
        where r.onboarding_version_id=:v
        """).param("v",version.get("onboarding_version_id")).query().listOfRows();
    if(!revision.isEmpty()){
      var base=new LinkedHashMap<>(revision.getFirst());
      Object profile=base.remove("replacement_profile_id"),asset=base.remove("asset_id");
      if(profile!=null){
        card.put("assetRef",Map.of("assetId",asset,"profileId",profile));
        card.put("newColumns",onboarding.newColumnDecisions(base));
      }
      base.remove("new_columns");
      card.put("revisionBase",base);card.put("publicationEffects",SourceRevisionService.effects());
    }
    return card;
  }
  /** Owner-local finite recovery sessions. Granting one never invokes activation. */
  public record BudgetDecision(String configurationHash,long expectedVersion,long expectedGeneration,
      String commandKey,String reason,int maximumAttempts,int maximumElapsedSeconds){}
  private static boolean transientReadinessCode(Object code){
    if (!(code instanceof String value)) return false;
    if (value.matches("ONB_READINESS_DEPENDENCY_[0-9]{3}"))
      return RowRetry.temporary(Integer.parseInt(value.substring(value.length()-3)));
    return value.matches("ONB_READINESS_(DEPENDENCY_UNAVAILABLE|CAPACITY_PAUSED|INTERRUPTED)");
  }
  private Map<String,Object> budgetState(UUID challenge){
    return db.sql("""
        select r.*, r.readiness_lease_until>clock_timestamp() leased,
          r.readiness_next_at>clock_timestamp() delayed,
          exists(select 1 from ouf_onboarding.published_configuration pc
            where pc.onboarding_version_id=r.onboarding_version_id) has_publication,
          exists(select 1 from ouf_onboarding.approval_decision d join ouf_onboarding.approval_challenge c
            on c.challenge_id=d.challenge_id where c.challenge_id=r.challenge_id and c.status='CONFIRMED'
            and c.source_id=r.source_id and c.onboarding_version_id=r.onboarding_version_id
            and d.onboarding_version_id=r.onboarding_version_id and d.decision='APPROVE'
            and d.target_hash=r.configuration_hash and c.configuration_hash=r.configuration_hash) confirmed_approval,
          b.base_attempts session_base_attempts,b.maximum_attempts session_maximum_attempts,
          b.maximum_elapsed_seconds session_maximum_seconds,b.issued_at session_issued_at,
          b.expires_at session_expires_at,b.state session_state,b.decision_ref,
          ((r.readiness_session_id is null and r.readiness_attempts>=0) or (b.session_id is not null
            and r.readiness_attempts>=b.base_attempts and b.configuration_hash=r.configuration_hash)) budget_lineage_valid,
          case when r.readiness_session_id is null
            then r.readiness_started_at+interval '24 hours'
            else b.expires_at end budget_deadline,
          case when r.readiness_session_id is null then
            r.readiness_attempts>=128 or coalesce(r.readiness_started_at+interval '24 hours'<=clock_timestamp()+interval '50 seconds',false)
            else b.session_id is null or b.state<>'ACTIVE' or b.configuration_hash<>r.configuration_hash
              or r.readiness_attempts-b.base_attempts>=b.maximum_attempts
              or b.expires_at<=clock_timestamp()+interval '50 seconds' end budget_exhausted
        from ouf_onboarding.managed_onboarding_review r
        left join ouf_onboarding.managed_readiness_budget_session b on b.session_id=r.readiness_session_id
        where r.challenge_id=:c
        """).param("c",challenge).query().singleRow();
  }
  public static boolean humanRecheckCode(String code){
    // Pre-V42 the final UDP read conflated transport failures and invalid evidence.
    return "ONB_UDP_IDENTITY_PREFLIGHT_REQUIRED".equals(code)
        ||code!=null&&code.matches("ONB_READINESS_DEPENDENCY_4[0-9]{2}")&&!transientReadinessCode(code);
  }
  private static boolean recheckableBlock(Map<String,Object> state){
    return "BLOCKED".equals(state.get("readiness_phase"))&&!Boolean.TRUE.equals(state.get("leased"))
        &&state.get("readiness_started_at")!=null&&((Number)state.get("readiness_attempts")).intValue()>0
        &&((Number)state.get("readiness_generation")).longValue()>0
        &&humanRecheckCode((String)state.get("readiness_last_code"));
  }
  private static boolean approvedReview(Map<String,Object> current,Object challengeStatus){
    return "APPROVED".equals(current.get("state"))&&"CONFIRMED".equals(challengeStatus);
  }

  private record ReadinessDenial(HttpStatus status,String code){
    DomainFailure failure(){return fail(status,code);}
  }

  private static ReadinessDenial recheckDenial(Map<String,Object> state){
    if(!recheckableBlock(state))return new ReadinessDenial(HttpStatus.CONFLICT,"ONB_READINESS_RESUME_NOT_ALLOWED");
    return availableBudget(state);
  }

  private static ReadinessDenial activationDenial(Map<String,Object> state){
    if(!Boolean.TRUE.equals(state.get("budget_lineage_valid")))
      return new ReadinessDenial(HttpStatus.CONFLICT,"ONB_READINESS_COUNTER_LINEAGE_UNPROVEN");
    if(Boolean.TRUE.equals(state.get("leased")))return new ReadinessDenial(HttpStatus.CONFLICT,"ONB_READINESS_IN_PROGRESS");
    if("BLOCKED".equals(state.get("readiness_phase")))return new ReadinessDenial(HttpStatus.CONFLICT,"ONB_READINESS_BLOCKED");
    return availableBudget(state);
  }

  // A refusal may require a new human review. Outages and interrupted leases only slow down.
  private static boolean requiresHumanBudget(Map<String,Object> state) {
    return Boolean.TRUE.equals(state.get("budget_exhausted")) &&
        ("BLOCKED".equals(state.get("readiness_phase")) || humanRecheckCode((String)state.get("readiness_last_code")));
  }

  private static ReadinessDenial availableBudget(Map<String,Object> state){
    if(!Boolean.TRUE.equals(state.get("budget_lineage_valid")))
      return new ReadinessDenial(HttpStatus.CONFLICT,"ONB_READINESS_COUNTER_LINEAGE_UNPROVEN");
    if(requiresHumanBudget(state))return new ReadinessDenial(HttpStatus.CONFLICT,"ONB_READINESS_BUDGET_EXHAUSTED");
    if(Boolean.TRUE.equals(state.get("delayed")))return new ReadinessDenial(HttpStatus.TOO_MANY_REQUESTS,"ONB_READINESS_BACKOFF");
    return null;
  }

  private static String budgetGrantReason(Map<String,Object> current,Map<String,Object> state){
    if(!"APPROVED".equals(current.get("state"))||((Number)state.get("readiness_attempts")).longValue()>Integer.MAX_VALUE-3)
      return null;
    return renewalCode(state);
  }

  private static String renewalCode(Map<String,Object> state){
    if(!Boolean.TRUE.equals(state.get("budget_lineage_valid"))||!Boolean.TRUE.equals(state.get("budget_exhausted"))
        ||(state.get("readiness_session_id")!=null&&!"ACTIVE".equals(state.get("session_state"))&&!"EXHAUSTED".equals(state.get("session_state")))
        ||Boolean.TRUE.equals(state.get("leased"))||Boolean.TRUE.equals(state.get("delayed"))
        ||!Boolean.TRUE.equals(state.get("confirmed_approval"))||Boolean.TRUE.equals(state.get("has_publication"))
        ||state.get("readiness_started_at")==null||((Number)state.get("readiness_attempts")).longValue()<1
        ||((Number)state.get("readiness_generation")).longValue()<1)return null;
    String phase=(String)state.get("readiness_phase"),code=(String)state.get("readiness_last_code");
    if(Set.of("PAUSED","EXHAUSTED").contains(phase)&&transientReadinessCode(code))return code;
    if(Set.of("BLOCKED","PAUSED","EXHAUSTED").contains(phase)&&humanRecheckCode(code))return code;
    // Publication, projections and ACTIVE commit together. Compatibility is read back by frozen hash
    // before a new probe. An expired in-flight claim can therefore be fenced without replaying it.
    if(code==null&&("EXHAUSTED".equals(phase)||(state.get("readiness_lease_until")!=null
        &&Set.of("CHECKING_COMPATIBILITY","CHECKING_IDENTITY","ACTIVATING").contains(phase))))
      return "ONB_READINESS_INTERRUPTED";
    return null;
  }
  @Transactional public Map<String,Object> grantReadinessBudget(PrincipalContext p,UUID challenge,BudgetDecision decision){
    var review=humanReview(p,challenge);
    if(decision==null||decision.commandKey()==null||!decision.commandKey().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        ||decision.reason()==null||decision.reason().strip().length()<10||decision.reason().length()>500
        ||decision.reason().chars().anyMatch(Character::isISOControl)
        ||decision.maximumAttempts()!=3||decision.maximumElapsedSeconds()!=900
        ||decision.expectedGeneration()<0||decision.expectedGeneration()>9007199254740991L
        ||decision.expectedVersion()<0||decision.expectedVersion()>9007199254740991L)
      throw fail(HttpStatus.BAD_REQUEST,"ONB_READINESS_BUDGET_DECISION_INVALID");
    db.sql("select challenge_id from ouf_onboarding.managed_onboarding_review where challenge_id=:c for update")
        .param("c",challenge).query(UUID.class).single();
    String source=String.valueOf(review.get("source_id"));UUID version=(UUID)review.get("onboarding_version_id");
    db.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:s,0))) locked")
        .param("s",source).query(Integer.class).single();
    db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:v for update")
        .param("v",version).query(UUID.class).single();
    var current=ownedVersion(p,source,version);
    requireCandidateOwner(p,source,version);
    String hash=String.valueOf(current.get("configuration_hash"));
    if(!Objects.equals(decision.configurationHash(),hash)||!Objects.equals(review.get("configuration_hash"),hash))
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_CARD");
    String fingerprint=hashes.of(decision);
    var retained=db.sql("select * from ouf_onboarding.managed_readiness_budget_session where tenant_id=:t and subject_id=:s and command_key=:k")
        .param("t",p.tenantId()).param("s",p.subjectId()).param("k",decision.commandKey()).query().listOfRows();
    if(!retained.isEmpty()){
      var row=retained.getFirst();
      if(!row.get("challenge_id").equals(challenge)||!row.get("request_hash").equals(fingerprint))
        throw fail(HttpStatus.CONFLICT,"ONB_READINESS_BUDGET_COMMAND_CONFLICT");
      var result=new LinkedHashMap<>(receipt(current,review));
      result.put("reconciledBudgetSessionId",row.get("session_id"));return result;
    }
    var state=budgetState(challenge);
    if(!approvedReview(current,onboarding.approvalCard(challenge).get("status")))
      throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_APPROVAL_REQUIRED");
    if(((Number)current.get("lock_version")).longValue()!=decision.expectedVersion()
        ||((Number)state.get("readiness_generation")).longValue()!=decision.expectedGeneration())
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_CARD");
    onboarding.previewPublication(current).requireFits();
    String reasonCode=budgetGrantReason(current,state);
    if(reasonCode==null||!hash.equals(hashes.of(current.get("configuration"))))
      throw fail(HttpStatus.CONFLICT,"ONB_READINESS_BUDGET_RECONCILIATION_REQUIRED");
    // The old session, legacy start, attempts, last code and backoff are never reset.
    db.sql("update ouf_onboarding.managed_readiness_budget_session set state='EXHAUSTED' where challenge_id=:c and state='ACTIVE'")
        .param("c",challenge).update();
    UUID session=UUID.randomUUID(),decisionRef=UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.managed_readiness_budget_session
        (session_id,challenge_id,tenant_id,subject_id,command_key,request_hash,configuration_hash,decision_ref,
         reason,profile,base_attempts,prior_generation,prior_started_at,prior_phase,prior_last_code,prior_session_id,
         prior_last_code_absent,maximum_attempts,maximum_elapsed_seconds,issued_at,expires_at,state)
        select :session,r.challenge_id,:tenant,:subject,:key,:fingerprint,r.configuration_hash,:decision,
          :reason,'managed-review-recovery.v1',r.readiness_attempts,r.readiness_generation,r.readiness_started_at,
          r.readiness_phase,:priorCode,r.readiness_session_id,r.readiness_last_code is null,3,900,t.now,t.now+interval '900 seconds','ACTIVE'
        from ouf_onboarding.managed_onboarding_review r cross join (select clock_timestamp() now) t where r.challenge_id=:c
        """).param("session",session).param("tenant",p.tenantId()).param("subject",p.subjectId())
        .param("key",decision.commandKey()).param("fingerprint",fingerprint).param("decision",decisionRef)
        .param("reason",decision.reason().strip()).param("priorCode",reasonCode).param("c",challenge).update();
    // Fence every earlier worker; granting this session does not reserve an attempt.
    db.sql("update ouf_onboarding.managed_onboarding_review set readiness_session_id=:session,readiness_generation=readiness_generation+1,readiness_phase='PAUSED',readiness_lease_until=null,readiness_last_code=:code where challenge_id=:c")
        .param("session",session).param("code",reasonCode).param("c",challenge).update();
    return receipt(current,review);
  }
  public record ActivationClaim(UUID challenge,UUID version,String source,String hash,long lockVersion,long generation,
      Map<String,Object> configuration,Map<String,Object> progress,boolean reconciled,boolean recheck){}
  @Transactional(noRollbackFor=DomainFailure.class)
  @SuppressWarnings("unchecked") public ActivationClaim claimActivation(PrincipalContext p,UUID challenge,Decision decision){
    var review=humanReview(p,challenge);
    db.sql("select challenge_id from ouf_onboarding.managed_onboarding_review where challenge_id=:c for update").param("c",challenge).query(UUID.class).single();
    String source=String.valueOf(review.get("source_id"));UUID version=(UUID)review.get("onboarding_version_id");
    var current=onboarding.version(source,version);String hash=String.valueOf(current.get("configuration_hash"));
    if(decision==null||!Objects.equals(decision.configurationHash(),hash)||!Objects.equals(review.get("configuration_hash"),hash))throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_CARD");
    if("ACTIVE".equals(current.get("state")) || "APPROVED".equals(current.get("state"))
        && RowPeriodicInstall.status(db,version).isPresent())return new ActivationClaim(challenge,version,source,hash,((Number)current.get("lock_version")).longValue(),0,Map.of(),receipt(current,review),true,false);
    onboarding.requireCurrentApiRevision(version);
    onboarding.admittedApiCadence(source,version);
    if(!approvedReview(current,onboarding.approvalCard(challenge).get("status")))throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_APPROVAL_REQUIRED");
    if(((Number)current.get("lock_version")).longValue()!=decision.expectedVersion())throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_CARD");
    onboarding.requireProvenancePublicationEnabled(current);
    onboarding.previewPublication(current).requireFits();
    var state=budgetState(challenge);
    var denial=activationDenial(state);
    if(denial!=null&&"ONB_READINESS_BUDGET_EXHAUSTED".equals(denial.code())){
      db.sql("update ouf_onboarding.managed_onboarding_review set readiness_phase='EXHAUSTED',readiness_lease_until=null where challenge_id=:c").param("c",challenge).update();
      db.sql("update ouf_onboarding.managed_readiness_budget_session set state='EXHAUSTED' where challenge_id=:c and state='ACTIVE'").param("c",challenge).update();
    }
    if(denial!=null)throw denial.failure();
    boolean recheck="PAUSED".equals(state.get("readiness_phase"))&&humanRecheckCode((String)state.get("readiness_last_code"));
    long generation=db.sql("update ouf_onboarding.managed_onboarding_review set readiness_started_at=coalesce(readiness_started_at,clock_timestamp()),readiness_attempts=readiness_attempts+1,readiness_generation=readiness_generation+1,readiness_phase='CHECKING_COMPATIBILITY',readiness_lease_until=clock_timestamp()+interval '60 seconds',readiness_next_at=null,readiness_last_code=null where challenge_id=:c returning readiness_generation").param("c",challenge).query(Long.class).single();
    return new ActivationClaim(challenge,version,source,hash,decision.expectedVersion(),generation,(Map<String,Object>)current.get("configuration"),receipt(current,review),false,recheck);
  }
  @Transactional public void activationPhase(ActivationClaim claim,String phase){
    if(!Set.of("CHECKING_IDENTITY","ACTIVATING").contains(phase))throw fail(HttpStatus.BAD_REQUEST,"ONB_READINESS_PHASE_INVALID");
    if(db.sql("update ouf_onboarding.managed_onboarding_review set readiness_phase=:p where challenge_id=:c and readiness_generation=:g and readiness_lease_until>clock_timestamp()").param("p",phase).param("c",claim.challenge()).param("g",claim.generation()).update()!=1)
      throw fail(HttpStatus.CONFLICT,"ONB_READINESS_LEASE_LOST");
  }
  @Transactional public Map<String,Object> finishActivation(PrincipalContext p,ActivationClaim claim,String authentication){
    var state=db.sql("select readiness_generation,readiness_lease_until>clock_timestamp() valid from ouf_onboarding.managed_onboarding_review where challenge_id=:c for update").param("c",claim.challenge()).query().singleRow();
    if(((Number)state.get("readiness_generation")).longValue()!=claim.generation()||!Boolean.TRUE.equals(state.get("valid")))throw fail(HttpStatus.CONFLICT,"ONB_READINESS_LEASE_LOST");
    humanAction(p,claim.challenge(),"activate",new Decision(claim.hash(),claim.lockVersion()),authentication);
    if(db.sql("update ouf_onboarding.managed_onboarding_review set readiness_phase='ACTIVE',readiness_lease_until=null,readiness_next_at=null,readiness_last_code=null where challenge_id=:c and readiness_generation=:g and readiness_lease_until>clock_timestamp()").param("c",claim.challenge()).param("g",claim.generation()).update()!=1)
      throw fail(HttpStatus.CONFLICT,"ONB_READINESS_LEASE_LOST");
    db.sql("update ouf_onboarding.managed_readiness_budget_session set state='COMPLETED' where challenge_id=:c and state='ACTIVE'")
        .param("c",claim.challenge()).update();
    return receipt(onboarding.version(claim.source(),claim.version()),humanReview(p,claim.challenge()));
  }
  @Transactional public void activationFailure(ActivationClaim claim,String code,boolean transientFailure){activationFailure(claim,code,transientFailure,0);}
  @Transactional public void activationFailure(ActivationClaim claim,String code,boolean transientFailure,int retryAfterSeconds){
    String safe=code!=null&&code.matches("[A-Z0-9_]{1,100}")?code:"ONB_READINESS_FAILED";
    var counts=db.sql("select case when readiness_started_at<=clock_timestamp()-interval '24 hours' then 128 else readiness_attempts end from ouf_onboarding.managed_onboarding_review where challenge_id=:c and readiness_generation=:g").param("c",claim.challenge()).param("g",claim.generation()).query(Integer.class).optional();
    if(counts.isEmpty())return;
    int base=switch(counts.get()){case 1->5;case 2->15;case 3->60;case 4->300;default->900;};
    int delay=Math.max(retryAfterSeconds,base==900?900:java.util.concurrent.ThreadLocalRandom.current().nextInt(base,base*6/5+1));
    db.sql("update ouf_onboarding.managed_onboarding_review set readiness_phase=:p,readiness_lease_until=null,readiness_next_at=case when :retry then clock_timestamp()+make_interval(secs=>:delay) else null end,readiness_last_code=:code where challenge_id=:c and readiness_generation=:g and readiness_lease_until>clock_timestamp()")
        .param("p",transientFailure?"PAUSED":"BLOCKED").param("retry",transientFailure).param("delay",delay).param("code",safe).param("c",claim.challenge()).param("g",claim.generation()).update();
  }

  /** Dedicated workload read: never exposes the HUMAN lifecycle wildcard to SERVICE. */
  // Authorization is audited in the same transaction; domain configuration remains unchanged.
  @Transactional
  public Map<String,Object> ingestionConfiguration(PrincipalContext p,String source,UUID version,String hash){
    identity(source,version);
    String capability="ouf.onboarding.configuration.read";
    if(p==null||p.actorType()!=PrincipalContext.ActorType.SERVICE||!p.scopes().contains(capability))
      throw fail(HttpStatus.FORBIDDEN,"ONB_INGESTION_CONFIGURATION_AUTHORITY_REQUIRED");
    var resource=new ResourceContext("published-configuration",source,p.tenantId(),null,Map.of("module","ONBOARDING","onboardingVersionId",version.toString()));
    if(!policy.authorizeActive(p,resource,capability,"READ",Instant.now()).allowed())
      throw fail(HttpStatus.FORBIDDEN,"ONB_INGESTION_CONFIGURATION_DENIED");
    var rows=db.sql("select tenant_id,challenge_id,configuration_hash from ouf_onboarding.managed_onboarding_review where source_id=:s and onboarding_version_id=:v")
        .param("s",source).param("v",version).query().listOfRows();
    if(rows.size()!=1||!Objects.equals(rows.getFirst().get("tenant_id"),p.tenantId()))
      throw fail(HttpStatus.FORBIDDEN,"ONB_INGESTION_CONFIGURATION_DENIED");
    var current=onboarding.version(source,version);var review=rows.getFirst();
    if(hash==null||!hash.matches("sha256:[a-f0-9]{64}")||!Objects.equals(hash,current.get("configuration_hash"))
        ||!Objects.equals(hash,review.get("configuration_hash"))||!"APPROVED".equals(current.get("state"))
        ||!"CONFIRMED".equals(onboarding.approvalCard((UUID)review.get("challenge_id")).get("status")))
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_INGESTION_CONFIGURATION_DRIFT");
    return current;
  }
  /** Exact frozen managed-source read; Authorization evaluates the same owner resource as configuration GET. */
  @Transactional public Map<String,Object> ingestionCompatibilityRead(PrincipalContext p,String source,UUID version,String hash){
    var actor=compatibilityActor(p,source,version,hash,"ouf.onboarding.configuration.read","READ");
    return onboarding.ingestionCompatibility(source,version,hash,actor);
  }

  /** Authorization audit and deduplicated attestation commit in the same owner transaction. */
  @Transactional public Map<String,Object> ingestionCompatibilityAttest(PrincipalContext p,String source,UUID version,String hash,boolean compatible,String detail,String correlation){
    var actor=compatibilityActor(p,source,version,hash,"ouf.ingestion.configuration.attest","COMMAND");
    return onboarding.attestIngestionCompatibilityBound(source,version,hash,compatible,detail,actor,correlation);
  }

  private OnboardingService.Actor compatibilityActor(PrincipalContext p,String source,UUID version,String hash,String capability,String operation){
    identity(source,version);
    if(p==null||p.actorType()!=PrincipalContext.ActorType.SERVICE||!p.scopes().contains(capability))
      throw fail(HttpStatus.FORBIDDEN,"ONB_COMPATIBILITY_AUTHORITY_REQUIRED");
    var rows=db.sql("select tenant_id,configuration_hash from ouf_onboarding.managed_onboarding_review where source_id=:s and onboarding_version_id=:v")
        .param("s",source).param("v",version).query().listOfRows();
    if(rows.size()!=1||!Objects.equals(rows.getFirst().get("tenant_id"),p.tenantId()))
      throw fail(HttpStatus.FORBIDDEN,"ONB_COMPATIBILITY_AUTHORIZATION_DENIED");
    var current=onboarding.version(source,version);
    if(hash==null||!hash.matches("sha256:[a-f0-9]{64}")||!Objects.equals(hash,current.get("configuration_hash"))
        ||!Objects.equals(hash,rows.getFirst().get("configuration_hash"))
        ||!Set.of("IN_REVIEW","APPROVED","ACTIVE","SUPERSEDED").contains(String.valueOf(current.get("state"))))
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_COMPATIBILITY_CONFIGURATION_DRIFT");
    var resource=new ResourceContext("published-configuration",source,p.tenantId(),null,Map.of("module","ONBOARDING","onboardingVersionId",version.toString()));
    if(!policy.authorizeActive(p,resource,capability,operation,Instant.now()).allowed())
      throw fail(HttpStatus.FORBIDDEN,"ONB_COMPATIBILITY_AUTHORIZATION_DENIED");
    return new OnboardingService.Actor(p.subjectId(),"SERVICE",Set.of(capability));
  }

  public record Resume(String configurationHash,long expectedVersion,long expectedGeneration,String blockedCode){}
  /** Explicit HUMAN reconciliation only. Retains cumulative attempts and the current finite budget. */
  @Transactional public Map<String,Object> resumeActivation(PrincipalContext p,UUID challenge,Resume request,String authentication){
    var review=humanReview(p,challenge);
    db.sql("select challenge_id from ouf_onboarding.managed_onboarding_review where challenge_id=:c for update")
        .param("c",challenge).query(UUID.class).single();
    var state=budgetState(challenge);
    String source=String.valueOf(review.get("source_id"));UUID version=(UUID)review.get("onboarding_version_id");
    db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:v for update").param("v",version).query(UUID.class).single();
    var current=onboarding.version(source,version);
    if(request==null||!Objects.equals(request.configurationHash(),current.get("configuration_hash"))
        ||!Objects.equals(request.configurationHash(),review.get("configuration_hash"))
        ||request.expectedVersion()!=((Number)current.get("lock_version")).longValue()
        ||request.expectedGeneration()!=((Number)state.get("readiness_generation")).longValue()
        ||!Objects.equals(request.blockedCode(),state.get("readiness_last_code")))
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_CARD");
    if(!approvedReview(current,onboarding.approvalCard(challenge).get("status")))
      throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_APPROVAL_REQUIRED");
    onboarding.previewPublication(current).requireFits();
    var denial=recheckDenial(state);
    if(denial!=null)throw denial.failure();
    if(authentication==null||authentication.isBlank())throw fail(HttpStatus.FORBIDDEN,"ONB_REVIEW_AUTHENTICATION_REQUIRED");
    db.sql("update ouf_onboarding.managed_onboarding_review set readiness_generation=readiness_generation+1,readiness_phase='PAUSED',readiness_lease_until=null,readiness_next_at=null where challenge_id=:c")
        .param("c",challenge).update();
    onboarding.auditReadinessResume(source,version,new OnboardingService.Actor(p.subjectId(),"HUMAN_USER",Set.of("ouf.onboarding.configuration.write")),
        Map.of("challengeId",challenge.toString(),"previousGeneration",request.expectedGeneration(),"previousCode",request.blockedCode(),
            "attemptsPreserved",state.get("readiness_attempts"),"authenticationContextRef",authentication));
    return receipt(current,review);
  }

  public record Feedback(String section,String target,String comment,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String agentNote) {
    public Feedback(String section,String target,String comment) { this(section,target,comment,null); }

    boolean validNote() {
      if (agentNote!=null && (comment!=null || agentNote.isBlank())) return false;
      String text=agentNote!=null?agentNote:comment;
      return text==null || text.length()<=500
          && text.chars().noneMatch(c->Character.isISOControl(c) && c!='\n' && c!='\r' && c!='\t');
    }
  }
  public record Decision(String configurationHash,long expectedVersion,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      List<Feedback> reviewFeedback,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String comparisonFingerprint,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String termReviewFingerprint,
      @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=ConsentField.class)
      com.fasterxml.jackson.databind.JsonNode consentExpiresAt,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      List<Integer> shownLinkOrdinals,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Boolean confirmReplacement){
    public Decision(String hash,long version,List<Feedback> feedback,String comparison,String terms,
                    com.fasterxml.jackson.databind.JsonNode consent,List<Integer> links){
      this(hash,version,feedback,comparison,terms,consent,links,null);
    }
    public Decision(String hash,long version,List<Feedback> feedback,String comparison,String terms,
                    com.fasterxml.jackson.databind.JsonNode consent){
      this(hash,version,feedback,comparison,terms,consent,null);
    }
    public Decision(String hash,long version,List<Feedback> feedback,String comparison,String terms){
      this(hash,version,feedback,comparison,terms,com.fasterxml.jackson.databind.node.NullNode.instance);
    }
    public Decision(String hash,long version){this(hash,version,null,null,null);}
    public Decision(String hash,long version,List<Feedback> feedback){this(hash,version,feedback,null,null);}
    public Decision(String hash,long version,List<Feedback> feedback,String comparison){this(hash,version,feedback,comparison,null);}
  }

  public Map<String,Object> blockCsvReviewTerms(PrincipalContext person,UUID challenge,long version,Map<String,String> issues) {
    UUID practice=csvReview(person,challenge);
    if (practice==null) throw new SecurityException();
    return csv.blockReviewTerms(person,challenge,practice,version,issues);
  }

  public Map<String,Object> setCsvReviewTermWait(PrincipalContext person,UUID challenge,long version,Map<String,String> issues) {
    UUID practice=csvReview(person,challenge);
    if (practice==null) throw new SecurityException();
    return csv.setReviewTermWait(person,challenge,practice,version,issues);
  }
  private String validateFeedback(Map<String,Object> version,List<Feedback> feedback){
    if(feedback==null||feedback.isEmpty()||feedback.size()>128)throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_FEEDBACK_INVALID");
    var snapshot=snapshot(version);var seen=new HashSet<List<String>>();
    for(var note:feedback){
      if(note==null||note.section()==null||!Set.of("FIELD","IDENTITY","SEMANTIC","LIMITS").contains(note.section())
          ||note.target()==null||!ManagedReviewSnapshot.child(snapshot,note.section()).containsKey(note.target())
          ||!seen.add(List.of(note.section(),note.target()))||note.agentNote()!=null||!note.validNote())
        throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_FEEDBACK_INVALID");
    }
    String value=onboarding.write(feedback);
    if(value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>48*1024)throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_FEEDBACK_TOO_LARGE");
    return value;
  }
  public Map<String,Object> humanAction(PrincipalContext p,UUID challenge,String action,Decision decision,String authentication){
    if(!Set.of("confirm","reject","changes","activate").contains(action)||decision==null
        ||(!"changes".equals(action)&&decision.reviewFeedback()!=null))
      throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_ACTION_INVALID");
    UUID practice=csvReview(p,challenge);
    if (decision.shownLinkOrdinals()!=null && (practice==null || !"confirm".equals(action)))
      throw fail(HttpStatus.BAD_REQUEST,RowCsvLinks.INVALID);
    if (decision.confirmReplacement()!=null && (practice==null || !"confirm".equals(action)))
      throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_ACTION_INVALID");
    if (decision.consentExpiresAt()!=null && !decision.consentExpiresAt().isMissingNode()
        && !decision.consentExpiresAt().isNull() && (practice==null || !"confirm".equals(action)))
      throw fail(HttpStatus.BAD_REQUEST,"ONB_REVIEW_ACTION_INVALID");
    if (practice!=null) return csv.decide(p,challenge,practice,action,decision,authentication);
    if ("confirm".equals(action)) {
      var review=humanReview(p,challenge);
      verifyRowRelease(p,ManagedReviewSnapshot.object(onboarding.version((String)review.get("source_id"),
          (UUID)review.get("onboarding_version_id")).get("configuration")));
      schemaNotices.getObject().verifyComparison(p,(String)review.get("source_id"),
          (UUID)review.get("onboarding_version_id"),decision.comparisonFingerprint());
    }
    return tx.execute(status -> applyHumanAction(p,challenge,action,decision,authentication));
  }

  void checkMapping(ActivationClaim claim) {
    if (claim.configuration().containsKey("rowModel")) onboarding.checkMapping(claim);
  }

  void verifyRowRelease(PrincipalContext p,Map<?,?> config) {
    if(!config.containsKey("rowModel"))return;
    if(rowPublication()==null)throw fail(HttpStatus.CONFLICT,"ROW_CONTRACT");
    rowPublication().live(config,p.tenantId());
  }

  private Map<String,Object> applyHumanAction(PrincipalContext p,UUID challenge,String action,Decision decision,String authentication) {
    var review=humanReview(p,challenge);String source=String.valueOf(review.get("source_id"));UUID id=(UUID)review.get("onboarding_version_id");
    if ("confirm".equals(action) || "activate".equals(action) || "changes".equals(action)) onboarding.lockPublication(source);
    db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:v for update").param("v",id).query(UUID.class).single();
    var current=onboarding.version(source,id);
    if(!Objects.equals(decision.configurationHash(),current.get("configuration_hash"))
        ||!Objects.equals(review.get("configuration_hash"),current.get("configuration_hash"))
        ||((Number)current.get("lock_version")).longValue()!=decision.expectedVersion())
      throw fail(HttpStatus.PRECONDITION_FAILED,"ONB_REVIEW_STALE_CARD");
    var actor=new OnboardingService.Actor(p.subjectId(),"HUMAN_USER",Set.of("ouf.onboarding.configuration.write"));
    String correlation=UUID.randomUUID().toString();
    UUID redraft=null;
    if("confirm".equals(action)) {
      schemaNotices.getObject().requireComparisonGrant(p,source,id);
      onboarding.confirmCompared(source,id,challenge,actor,correlation,authentication,decision.comparisonFingerprint());
    } else if("changes".equals(action)) {
      onboarding.closeWithoutApproval(source,id,challenge,actor,correlation,authentication,validateFeedback(current,decision.reviewFeedback()));
      redraft=schemaNotices.getObject().requestComparisonChanges(p,source,id,actor,correlation).orElse(null);
    }
    else if("reject".equals(action))onboarding.reject(source,id,challenge,actor,correlation,authentication);
    else {
      if(!"CONFIRMED".equals(onboarding.approvalCard(challenge).get("status")))
        throw fail(HttpStatus.CONFLICT,"ONB_REVIEW_APPROVAL_REQUIRED");
      onboarding.activate(source,id,actor,correlation);
    }
    var result=receipt(onboarding.version(source,id),review);
    if (redraft!=null) result.put("draftVersionId",redraft);
    return result;
  }

}

