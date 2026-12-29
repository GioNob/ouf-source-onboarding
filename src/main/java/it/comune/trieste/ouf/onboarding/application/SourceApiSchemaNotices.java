package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;

import static it.comune.trieste.ouf.onboarding.application.SourceApiConversation.*;

@Service
public class SourceApiSchemaNotices {
  public static final String REPORT = "ouf.source.api.schema-notice.report";
  public static final String NOTICE_READ = "ouf.onboarding.schema-notices.read";
  private static final String NOTICES = "ouf_onboarding.api_conversation_schema_notice";
  private static final String REVISIONS = "ouf_onboarding.api_conversation_schema_revision";
  private static final String CODE = "(?!(?i:https?|secret)://)[A-Za-z0-9][A-Za-z0-9_.:/-]{0,255}";
  private static final String HASH = "(?:sha256:)?[a-f0-9]{64}";
  private static final String WIRE_REF = "(?!(?i:https?|secret)://)[A-Za-z0-9][A-Za-z0-9._:/%+~-]{0,511}";
  private final SourceApiConversation conversation;
  private final SourceApiService sources;
  private final OnboardingService onboarding;
  private final ManagedOnboardingReviewService reviews;
  private final AuthorizationPolicyRegistry policy;
  private final ObjectMapper json;
  private final CanonicalHash hashes;

  SourceApiSchemaNotices(SourceApiConversation conversation, SourceApiService sources, OnboardingService onboarding,
      ManagedOnboardingReviewService reviews, AuthorizationPolicyRegistry policy, ObjectMapper json, CanonicalHash hashes) {
    this.conversation = conversation;
    this.sources = sources;
    this.onboarding = onboarding;
    this.reviews = reviews;
    this.policy = policy;
    this.json = json;
    this.hashes = hashes;
  }

  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.source-api.ingestion-service-principal:}")
  private String ingestionServicePrincipal;
  // Enable new writes after V55 and the governed Gateway routes are installed.
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.source-api.schema-change-v4-enabled:false}")
  private boolean schemaChangeWriteEnabled;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.source-api.provenance-publication-enabled:false}")
  private boolean provenancePublicationEnabled;

  public void requireIngestion(PrincipalContext principal) {
    if (principal.actorType()!=PrincipalContext.ActorType.SERVICE
        || ingestionServicePrincipal.isBlank() || !ingestionServicePrincipal.equals(principal.servicePrincipalId()))
      throw denied();
  }

  public record Signal(String incidentKey, String state, String expectedSchemaRef,
      String observedSchemaRef, Map<String,Object> observedSchema, List<Map<String,Object>> differences,
      String frozenCheckpointRef, Long observationPolls, Instant observedAt, Instant positionExpiresAt, String reason,
      String collection,String publicationRef,UUID parentVersionId,Map<String,Object> unitProfileRef,
      String previousFingerprint,String observedFingerprint,String classification,String gapFromCheckpointRef,String positionState) {}

  public Map<String,Object> signal(String tenant, String source, Signal signal) {
    conversation.requireEnabled();
    if (signal==null) throw invalid();
    String prefix="ingestion:"+tenant+":"+source+":";
    String incident=signal.incidentKey();
    if (incident==null || incident.length()>428 || !incident.startsWith(prefix)
        || !incident.substring(prefix.length()).matches("[A-Za-z0-9_-]{1,128}")) throw denied();
    if (signal.state()==null || !Set.of("OPEN","UPDATE","RESOLVED").contains(signal.state())
        || signal.observedAt()==null
        || signal.observationPolls()==null && !"RESOLVED".equals(signal.state())
        || signal.observationPolls()!=null && (signal.observationPolls()<0 || signal.observationPolls()>9007199254740991L))
      throw invalid();
    boolean resolve="RESOLVED".equals(signal.state());
    boolean lost=signal.positionState()!=null;
    if (resolve ? !Set.of("SCHEMA_RETURNED","REVISION_ACTIVATED").contains(Objects.toString(signal.reason(),""))
        : signal.reason()!=null) throw invalid();
    if (lost && !Set.of("POSITION_LOST","EPOCH_CHANGED").contains(signal.positionState())) throw invalid();
    if (signal.gapFromCheckpointRef()!=null && !signal.gapFromCheckpointRef().matches(WIRE_REF)) throw invalid();

    return conversation.tx.execute(status -> {
      conversation.lock("schema:" + tenant + ":" + source);
      var existing=notice(tenant,source,incident);
      if (existing.isEmpty()) {
        if (!"OPEN".equals(signal.state())) throw conflict("ONB_SCHEMA_ISSUE_NOT_OPEN");
        if (!schemaChangeWriteEnabled) throw conflict("ONB_API_SCHEMA_CHANGE_NOT_ENABLED");
        openSignal(tenant,source,signal);
      } else {
        var row=existing.get();
        sameReference(signal.collection(),row.get("collection"));
        sameReference(signal.publicationRef(),row.get("publication_ref"));
        if (signal.parentVersionId()!=null && !signal.parentVersionId().equals(row.get("parent_version_id")))
          throw conflict("ONB_API_SCHEMA_NOTICE_CONFLICT");
        sameReference(signal.expectedSchemaRef(),row.get("expected_schema_ref"));
        sameReference(signal.frozenCheckpointRef(),row.get("frozen_checkpoint_ref"));
        if (!"RESOLVED".equals(row.get("state")) && !"OPEN".equals(signal.state())) {
          if (resolve) verifyResolution(tenant,source,signal,row);
          conversation.db.sql("""
              update ouf_onboarding.api_conversation_schema_notice
              set observed_at=greatest(observed_at,cast(:at as timestamptz)),
                  observation_polls=greatest(observation_polls,:polls),
                  state=case when :resolve then 'RESOLVED' when :lost then 'POSITION_LOST' else state end,
                  position_state=coalesce(position_state,:position),
                  gap_from_checkpoint_ref=coalesce(gap_from_checkpoint_ref,:gap),
                  position_expires_at=coalesce(position_expires_at,cast(:expiry as timestamptz)),
                  resolution_reason=:reason
              where tenant_id=:t and source_id=:s and incident_key=:i
              """).param("t",tenant).param("s",source).param("i",incident)
              .param("at",signal.observedAt().toString()).param("polls",Objects.requireNonNullElse(signal.observationPolls(),0L))
              .param("position",signal.positionState()).param("gap",signal.gapFromCheckpointRef())
              .param("expiry",signal.positionExpiresAt()==null?null:signal.positionExpiresAt().toString())
              .param("resolve",resolve).param("lost",lost).param("reason",resolve?signal.reason():null).update();
        }
      }
      return Map.of("noticeId",notice(tenant,source,incident).orElseThrow().get("notice_id"));
    });
  }

  private void openSignal(String tenant,String source,Signal signal) {
    if (signal.collection()==null || signal.differences()==null || signal.expectedSchemaRef()==null
        || signal.observedSchemaRef()==null || signal.frozenCheckpointRef()==null
        || !signal.expectedSchemaRef().matches(WIRE_REF) || !signal.observedSchemaRef().matches(WIRE_REF)
        || !signal.frozenCheckpointRef().matches(WIRE_REF))
      throw invalid();
    var observed=projectObservation(object(signal.observedSchema()));
    if (signal.observedSchema().get("collection")!=null
        && !signal.collection().equals(signal.observedSchema().get("collection"))) throw denied();
    String version=(String)observed.get("schemaVersion"), digest=(String)observed.get("fieldsSha256");
    if (!registered(tenant,source,signal.collection())) throw denied();
    onboarding.lockPublication(source);
    var parent=onboarding.apiPublicationParent(source);
    if (parent==null) throw denied();
    var selection=selected(onboarding.version(source,parent));
    if (!(selection.get("collection") instanceof String collection)
        || !collection.equals(signal.collection()) || !registered(tenant,source,collection)
        || signal.parentVersionId()!=null && !parent.equals(signal.parentVersionId())
        || signal.unitProfileRef()!=null && !Objects.equals(selection.get("unitProfileRef"),signal.unitProfileRef()))
      throw denied();
    String publication=activeReference(source,parent);
    sameReference(signal.publicationRef(),publication);
    conversation.db.sql("""
        insert into ouf_onboarding.api_conversation_schema_notice
          (tenant_id,source_id,incident_key,collection,parent_version_id,publication_ref,frozen_checkpoint_ref,
           observed_schema_ref,observed_fingerprint,observed_schema_version,position_expires_at,state,observed_at,
           observation_polls,differences,expected_schema_ref,first_observed_at,observed_epoch,position_state,gap_from_checkpoint_ref,
           observed_schema)
        values(:t,:s,:i,:c,:parent,:pub,:frozen,:ref,:digest,:version,cast(:expiry as timestamptz),:state,
           cast(:at as timestamptz),:polls,cast(:diff as jsonb),:expected,cast(:at as timestamptz),:epoch,:position,:gap,
           cast(:observation as jsonb))
        """).param("t",tenant).param("s",source).param("i",signal.incidentKey()).param("c",collection)
        .param("parent",parent).param("pub",publication).param("frozen",signal.frozenCheckpointRef())
        .param("ref",signal.observedSchemaRef()).param("digest",Objects.requireNonNullElse(digest,"unverified"))
        .param("version",version).param("epoch",observed.get("epoch"))
        .param("expiry",signal.positionExpiresAt()==null?null:signal.positionExpiresAt().toString())
        .param("at",signal.observedAt().toString()).param("polls",signal.observationPolls())
        .param("state",signal.positionState()==null?"OPEN":"POSITION_LOST").param("position",signal.positionState())
        .param("diff",conversation.write(differences(signal.differences()))).param("expected",signal.expectedSchemaRef())
        .param("gap",signal.gapFromCheckpointRef()).param("observation",conversation.write(observed)).update();
  }

  private static Map<String,Object> projectObservation(Map<String,Object> raw) {
    var out=new LinkedHashMap<String,Object>();
    out.put("schemaVersion",ref(raw,"schemaVersion","[A-Za-z0-9._:-]{1,128}"));
    if (raw.get("fieldsSha256")!=null) out.put("fieldsSha256",ref(raw,"fieldsSha256","[a-f0-9]{64}"));
    if (raw.get("epoch")!=null) out.put("epoch",ref(raw,"epoch",CODE));
    if (raw.get("fields") instanceof List<?> columns) {
      if (columns.size()>1024) throw invalid();
      out.put("fields",columns.stream().map(value -> {
        var field=object(value);
        if (!(field.get("nullable") instanceof Boolean nullable)) throw invalid();
        return Map.of("name",ref(field,"name",DISPLAY_FIELD),"type",ref(field,"type","[A-Za-z0-9_.-]{1,64}"),
            "nullable",nullable);
      }).toList());
    }
    return out;
  }

  private void verifyResolution(String tenant,String source,Signal signal,Map<String,Object> row) {
    // The admitted Ingestion writer owns durable page confirmation. A new snapshot generation
    // can have an incomparable opaque checkpoint, so the owner never infers confirmation from it.
    if ("REVISION_ACTIVATED".equals(signal.reason()) && !conversation.db.sql("""
        select exists(select 1 from ouf_onboarding.api_conversation_schema_revision r
          join ouf_onboarding.published_configuration p on p.onboarding_version_id=r.version_id
          where r.tenant_id=:t and r.source_id=:s and r.incident_key=:i and r.observation_generation=:g)
        """).param("t",tenant).param("s",source).param("i",signal.incidentKey())
        .param("g",row.get("observation_generation")).query(Boolean.class).single())
      throw conflict("ONB_API_SCHEMA_RESOLUTION_UNATTESTED");
  }

  private static void sameReference(String supplied,Object stored) {
    if (supplied!=null && stored!=null && !supplied.equals(stored))
      throw conflict("ONB_API_SCHEMA_NOTICE_CONFLICT");
  }

  public Map<String,Object> report(String tenant, String source, String observedSchemaRef, String fingerprint, Map<String,Object> detail) {
    conversation.requireEnabled();
    var incident = ref(detail, "incidentKey", CODE);
    var state = ref(detail, "state", "OPEN|RESOLVED|POSITION_LOST");
    var collection = ref(detail, "collection", "[a-z][a-z0-9_-]{0,62}");
    var publication = ref(detail, "publicationRef", CODE);
    var frozen = ref(detail, "frozenCheckpointRef", CODE);
    var parent = SourceApiService.commandKey(ref(detail, "parentVersionId", CODE));
    var observedAt = Instant.parse(ref(detail, "observedAt", "[0-9TZ:.+\\-]{10,40}"));
    var positionExpiry = detail.get("positionExpiresAt") == null ? null : Instant.parse(ref(detail, "positionExpiresAt", "[0-9TZ:.+\\-]{10,40}"));
    var observed = object(detail.get("observedSchema"));
    var schemaVersion = ref(observed, "schemaVersion", CODE);
    if (!observedSchemaRef.matches(CODE) || !fingerprint.matches(HASH) || !fingerprint.equals(observed.get("fieldsSha256")))
      throw invalid();
    var differences = differences(detail.get("differences"));
    long polls = detail.get("observationPolls") instanceof Number count ? count.longValue() : 1;
if (polls < 0) throw invalid();
    return conversation.tx.execute(status -> {
      conversation.lock("schema:" + tenant + ":" + source);
      var old = notice(tenant, source, incident);
      if (old.isEmpty() && !"OPEN".equals(state)) throw conflict("ONB_SCHEMA_ISSUE_NOT_OPEN");
      if (old.isEmpty()) {
        var version = onboarding.version(source, parent);
        var selection = selected(version);
        if (!"ACTIVE".equals(version.get("state")) || !collection.equals(selection.get("collection"))
            || !Objects.equals(selection.get("unitProfileRef"), detail.get("unitProfileRef"))
            || !registered(tenant, source, collection) || !publication.equals(activeReference(source, parent)))
          throw denied();
      } else {
        var current = old.get();
        if (!collection.equals(current.get("collection")) || !publication.equals(current.get("publication_ref"))
            || !frozen.equals(current.get("frozen_checkpoint_ref")) || !parent.equals(current.get("parent_version_id")))
          throw conflict("ONB_API_SCHEMA_NOTICE_CONFLICT");
        if ("RESOLVED".equals(current.get("state"))) return schemaReceipt(current);
        if (!"RESOLVED".equals(state) && !observedAt.isAfter(instant(current,"observed_at"))) {
          conversation.db.sql("update "+NOTICES+" set observation_polls=greatest(observation_polls,:p) where tenant_id=:t and source_id=:s and incident_key=:i")
              .param("p",polls).param("t",tenant).param("s",source).param("i",incident).update();
          return schemaReceipt(notice(tenant,source,incident).orElseThrow());
        }
        if ("RESOLVED".equals(state)
            && (!observedSchemaRef.equals(current.get("observed_schema_ref"))
            || !advances(frozen, ref(detail,"confirmedCheckpointRef",CODE))))
          throw conflict("ONB_API_SCHEMA_RESOLUTION_UNATTESTED");
      }
      conversation.db.sql("""
          insert into ouf_onboarding.api_conversation_schema_notice
              (tenant_id,source_id,incident_key,collection,parent_version_id,publication_ref,frozen_checkpoint_ref,
observed_schema_ref,observed_fingerprint,observed_schema_version,position_expires_at,state,observed_at,observation_polls,differences,first_observed_at)
          values(:t,:s,:i,:c,:parent,:pub,:frozen,:schema,:hash,:schemaVersion,cast(:expiry as timestamptz),:state,
            cast(:observed as timestamptz),:polls,cast(:differences as jsonb),cast(:observed as timestamptz))
          on conflict(tenant_id,source_id,incident_key) do update
              set observed_schema_ref=excluded.observed_schema_ref,observed_fingerprint=excluded.observed_fingerprint,
                observed_schema_version=excluded.observed_schema_version,state=excluded.state,
                observed_at=greatest(api_conversation_schema_notice.observed_at,excluded.observed_at),
                observation_generation=api_conversation_schema_notice.observation_generation + case when
                  (api_conversation_schema_notice.observed_schema_ref,api_conversation_schema_notice.observed_fingerprint,
                   api_conversation_schema_notice.observed_schema_version,api_conversation_schema_notice.state)
                    is distinct from (excluded.observed_schema_ref,excluded.observed_fingerprint,
                                      excluded.observed_schema_version,excluded.state) then 1 else 0 end,
                observation_polls=greatest(api_conversation_schema_notice.observation_polls,excluded.observation_polls),
                differences=excluded.differences
          where excluded.observed_at>api_conversation_schema_notice.observed_at or excluded.state='RESOLVED'
          """).param("t",tenant).param("s",source).param("i",incident).param("c",collection).param("parent",parent)
          .param("pub",publication).param("frozen",frozen).param("schema",observedSchemaRef).param("hash",fingerprint)
          .param("schemaVersion",schemaVersion).param("expiry",positionExpiry==null?null:positionExpiry.toString())
          .param("state",state).param("observed",observedAt.toString()).param("polls",polls)
          .param("differences",conversation.write(differences)).update();
      return schemaReceipt(notice(tenant, source, incident).orElseThrow());
    });
  }

  public record Prepare(String sourceId, UUID parentVersionId, long expectedVersion, String configurationHash,
      String commandKey, String publicationEffect, String incidentKey, String observedSchemaRef, SourceUnitProfiles.Reference unitProfileRef,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      List<SourceApiSchemaComparison.Provenance> provenanceMappings,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      List<SourceRevisionService.Change> changes) {
    public Prepare(String sourceId,UUID parentVersionId,long expectedVersion,String configurationHash,String commandKey,
        String publicationEffect,String incidentKey,String observedSchemaRef,SourceUnitProfiles.Reference unitProfileRef) {
      this(sourceId,parentVersionId,expectedVersion,configurationHash,commandKey,publicationEffect,incidentKey,observedSchemaRef,unitProfileRef,null,null);
    }
  }

  public static com.fasterxml.jackson.databind.JsonNode canonicalProfileHash(com.fasterxml.jackson.databind.JsonNode command) {
    var pin=command.path("unitProfileRef");
    String hash=pin.path("schemaHash").textValue();
    if (hash==null || !hash.matches("[a-f0-9]{64}")) return command;
    var copy=command.deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode)copy.path("unitProfileRef")).put("schemaHash","sha256:"+hash);
    return copy;
  }

  private Prepare prepareCommand(Map<String,Object> values) {
    return json.convertValue(canonicalProfileHash(json.valueToTree(values)),Prepare.class);
  }

  public Map<String,Object> prepare(PrincipalContext p, Prepare command, String correlation) {
    conversation.requireEnabled();
    if (command == null || command.sourceId() == null || command.parentVersionId() == null || command.unitProfileRef() == null
        || !SourceApiSchema.UNIT_REF.equals(command.unitProfileRef().unitRef()) || !SourceRevisionService.EFFECT.equals(command.publicationEffect())
        || command.commandKey() == null || !command.commandKey().matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
        || command.changes()!=null && command.changes().size()>256
        || command.provenanceMappings()!=null && command.provenanceMappings().size()>2
        || command.incidentKey() == null || command.observedSchemaRef() == null) throw invalid();
    authorize(p,command);
    var hash = hashes.of(command);
    var prior = revisionCommand(p,command,hash);
    if (prior.isPresent()) return prior.get();
    var row = matchingNotice(p, command);
    String observedFingerprint = (String)row.get("observed_fingerprint");
    if ("unverified".equals(observedFingerprint)) throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
    var generation = row.get("observation_generation");
    var current = onboarding.version(command.sourceId(), command.parentVersionId());
    verifyParent(command, current);
    var base = sources.verify(command.unitProfileRef(), p.tenantId(), p.subjectId());
    if (!command.sourceId().equals(base.get("source_id")) || !row.get("collection").equals(base.get("collection")))
      throw conflict("ONB_UNIT_SELECTION_CHANGED");
    var source = onboarding.source(command.sourceId());
    var normalized = object(base.get("extraction"));
    var extraction = new LinkedHashMap<String,Object>();
    SourceApiReadiness.EXTRACTION_KEYS.forEach(k -> extraction.put(k, normalized.get(k)));
    var cadence = effectiveCadence(p.tenantId(), command.sourceId());
    cadence.ifPresent(interval -> extraction.put("pollInterval", interval));
    var prepareArgs = new LinkedHashMap<String,Object>();
    prepareArgs.put("bindingRef", base.get("binding_ref"));
    prepareArgs.put("collection", base.get("collection"));
    prepareArgs.put("sourceId", command.sourceId());
    prepareArgs.put("name", source.get("name"));
    prepareArgs.put("owner", source.get("owner_ref"));
    prepareArgs.put("extraction", extraction);
    prepareArgs.put("commandKey", profileCommand(p, command, generation));
    var prepared = sources.prepare(p.tenantId(), p.subjectId(), json.valueToTree(prepareArgs), correlation, () -> authorize(p,command));
    if (!"READY".equals(prepared.get("workflowState")) || !row.get("observed_schema_version").equals(prepared.get("schemaVersion"))
        || !withoutAlgorithm(observedFingerprint).equals(prepared.get("fieldsSha256"))
        || !Objects.equals(base.get("epoch"),prepared.get("epoch"))
        || row.get("observed_epoch")!=null && !Objects.equals(row.get("observed_epoch"),prepared.get("epoch")))
      throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
    var newProfile = SourceUnitProfiles.Reference.parse(json.valueToTree(prepared.get("unitProfileRef")));
    var replacement = sources.verify(newProfile, p.tenantId(), p.subjectId());
    boolean v4=row.get("expected_schema_ref")!=null;
    if (!v4) requireMappingCompatibility(current,base,replacement);
    return conversation.tx.execute(status -> {
      conversation.lock("schema:" + p.tenantId() + ":" + command.sourceId());
      onboarding.lockPublication(command.sourceId());
      authorize(p, command);
      var winner = revisionCommand(p,command,hash);
      if (winner.isPresent()) return winner.get();
      if (!generation.equals(matchingNotice(p, command).get("observation_generation")))
        throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
      verifyParent(command, onboarding.version(command.sourceId(), command.parentVersionId()));
      var existing = conversation.db.sql("""
          select r.version_id,r.command_key,v.state from ouf_onboarding.api_conversation_schema_revision r
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=r.version_id
          where r.tenant_id=:t and r.source_id=:s and r.incident_key=:i and r.observation_generation=:generation
          """)
          .param("t",p.tenantId()).param("s",command.sourceId()).param("i",command.incidentKey())
          .param("generation",generation).query().listOfRows().stream().findFirst();
      boolean redraft=existing.filter(item -> "DRAFT".equals(item.get("state"))
          && ((String)item.get("command_key")).startsWith("redraft:")).isPresent();
      if (!redraft && (existing.isPresent() || SourceRevisionService.revisionOpen(conversation.db,command.sourceId())))
        throw conflict("ONB_REVISION_OPEN_VERSION_EXISTS");
      var actor = new OnboardingService.Actor(p.subjectId(),"HUMAN_USER",Set.of(SourceRevisionService.PREPARE));
      var draft = redraft ? onboarding.version(command.sourceId(),(UUID)existing.orElseThrow().get("version_id"))
          : onboarding.cloneVersion(command.sourceId(),command.parentVersionId(),actor,correlation);
      var version = (UUID)draft.get("onboarding_version_id");
      var configuration = sources.compile(object(draft.get("configuration")), replacement);
      if (v4) {
        if (command.provenanceMappings()!=null && !provenancePublicationEnabled)
          throw conflict("ONB_API_PROVENANCE_NOT_ENABLED");
        if (command.changes()!=null && !command.changes().isEmpty())
          configuration=SourceApiSchemaComparison.convert(configuration,command.changes());
        SourceApiSchemaComparison.amend(configuration,base,replacement,command.provenanceMappings(),command.changes());
      }
      SourceRevisionService.revisionMetadata(configuration, ((Number)draft.get("version")).intValue());
      draft = onboarding.patchVersion(command.sourceId(),version,((Number)draft.get("lock_version")).longValue(),configuration,actor,correlation);
      var frozen = onboarding.submit(command.sourceId(),version,((Number)draft.get("lock_version")).longValue(),actor,correlation);
      var review = reviews.registerReview(p,command.sourceId(),version,"api-schema:"+command.commandKey(),hash,frozen,actor,correlation);
      if (redraft) conversation.db.sql("update "+REVISIONS+" set command_key=:key,request_hash=:hash where version_id=:v")
          .param("v",version).param("key",command.commandKey()).param("hash",hash).update();
      else conversation.db.sql("insert into " + REVISIONS
          + " (tenant_id,source_id,incident_key,observed_schema_ref,command_key,request_hash,version_id,observation_generation)"
          + " values(:t,:s,:i,:obs,:key,:hash,:v,:generation)")
          .param("t",p.tenantId()).param("s",command.sourceId()).param("i",command.incidentKey())
          .param("obs",command.observedSchemaRef()).param("key",command.commandKey()).param("hash",hash).param("v",version)
          .param("generation",generation).update();
      if (v4) {
        var comparison=SourceApiSchemaComparison.build(row,current,base,replacement,object(frozen.get("configuration")),newProfile.asMap());
        String fingerprint=hashes.of(List.of(frozen.get("configuration_hash"),comparison,replacement.get("extraction")));
        conversation.db.sql("""
            insert into ouf_onboarding.api_schema_review_comparison(version_id,fingerprint,comparison)
            values(:v,:hash,cast(:comparison as jsonb))
            """).param("v",version).param("hash",fingerprint).param("comparison",conversation.write(comparison)).update();
      }
      return revisionResult(command, review, collection(base));
    });
  }

  private Optional<Map<String,Object>> revisionCommand(PrincipalContext p, Prepare command, String hash) {
    return conversation.db.sql("select request_hash,version_id,observation_generation from " + REVISIONS
        + " where tenant_id=:t and source_id=:s and command_key=:key")
        .param("t",p.tenantId()).param("s",command.sourceId()).param("key",command.commandKey()).query().listOfRows().stream()
        .findFirst().map(row -> {
          if (!hash.equals(row.get("request_hash"))) throw conflict("ONB_REVISION_COMMAND_CONFLICT");
          var incident=notice(p.tenantId(),command.sourceId(),command.incidentKey()).orElseThrow(SourceApiConversation::denied);
          if (incident.get("expected_schema_ref")==null
              && !row.get("observation_generation").equals(matchingNotice(p,command).get("observation_generation")))
            throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
          var version = onboarding.version(command.sourceId(),(UUID)row.get("version_id"));
          var review = reviews.readApiConversation(p,command.sourceId(),
              UUID.fromString((String)selected(version).get("apiProfileId"))).orElseThrow();
          return revisionResult(command,review,(String)selected(version).get("collection"));
        });
  }

  private Map<String,Object> revisionResult(Prepare command, Map<String,Object> review, String collection) {
    var fields = new LinkedHashMap<String,Object>();
    fields.put("sourceId",command.sourceId());
    fields.put("parentVersionId",command.parentVersionId().toString());
    fields.put("onboardingVersionId",review.get("onboardingVersionId").toString());
    fields.put("incidentKey",command.incidentKey());
    fields.put("observedSchemaRef",command.observedSchemaRef());
    fields.put("unitProfileRef",command.unitProfileRef().asMap());
    fields.put("collection",collection);
    var next = call("ouf.ingestion.delta.read",Map.of("sourceId",command.sourceId(),"collection",collection),"SCHEMA_CHANGED",
        "Verifica la ripresa dalla posizione confermata.");
    var state = "RESUME_RUNNING";
    if (Boolean.TRUE.equals(review.get("humanReviewPending"))) {
      state = "REVISION_PENDING";
      fields.put("reviewUrl",conversation.publicUrl(ROOT+"/review/"+review.get("challengeId")));
      String expires = review.get("expiresAt") instanceof java.sql.Timestamp timestamp ? timestamp.toInstant().toString() : review.get("expiresAt").toString();
      fields.put("expiresAt",expires);
      fields.put("observationVersion",review.get("observationVersion"));
      next = SourceApiNext.step("WAIT_FOR_HUMAN","SOURCE_REVIEW","Esamina la revisione e gli effetti sulla ripresa nella THS.");
      next.put("human",Map.of("reviewUrl",fields.get("reviewUrl"),"decisionKind","APPROVE_OR_REJECT","expiresAt",expires));
      next.put("deadline",expires);
      next.put("tool","ouf.wait");
      next.put("arguments",Map.of("sourceId",command.sourceId(),"collection",collection));
    }
    var response = new LinkedHashMap<>(review);
    response.put("sourceAPI",answer(state,"SOURCE_REVIEW",fields,next));
    response.put("next",next);
    return response;
  }

  private void authorize(PrincipalContext p, Prepare command) {
    if (!SourceRevisionService.permitted(policy,p,command.sourceId(),command.parentVersionId(),SourceRevisionService.PREPARE,"COMMAND"))
      throw denied();
    sources.requireSourceOwner(p.tenantId(),p.subjectId(),command.sourceId());
  }

  private void verifyParent(Prepare command, Map<String,Object> parent) {
    if (!"ACTIVE".equals(parent.get("state")) || ((Number)parent.get("lock_version")).longValue()!=command.expectedVersion()
        || !Objects.equals(parent.get("configuration_hash"), command.configurationHash())
        || !Objects.equals(selected(parent).get("unitProfileRef"),command.unitProfileRef().asMap())
        || onboarding.apiPublicationParent(command.sourceId())==null
        || !onboarding.apiPublicationParent(command.sourceId()).equals(command.parentVersionId())) throw conflict("ONB_REVISION_PARENT_DRIFT");
  }

  private Map<String,Object> matchingNotice(PrincipalContext p, Prepare command) {
    var row = notice(p.tenantId(),command.sourceId(),command.incidentKey()).orElseThrow(SourceApiConversation::denied);
    if ("POSITION_LOST".equals(row.get("state")) || row.get("position_expires_at") != null
        && !instant(row,"position_expires_at").isAfter(Instant.now())) throw conflict("POSITION_LOST");
    if (!"OPEN".equals(row.get("state")) || !command.observedSchemaRef().equals(row.get("observed_schema_ref"))
        || !command.parentVersionId().equals(reviewParent(row))) throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
    return row;
  }

  private static UUID reviewParent(Map<String,Object> notice) {
    return (UUID)Objects.requireNonNullElse(notice.get("review_parent_version_id"),notice.get("parent_version_id"));
  }

  record Comparison(String fingerprint,Map<String,Object> details) {}

  Optional<Comparison> comparison(UUID version) {
    return conversation.db.sql("select fingerprint,comparison::text comparison from ouf_onboarding.api_schema_review_comparison where version_id=:v")
        .param("v",version).query().listOfRows().stream().findFirst()
        .map(row -> new Comparison((String)row.get("fingerprint"),object(onboarding.retainedJson((String)row.get("comparison"),Map.class))));
  }

  void verifyComparison(PrincipalContext p,String source,UUID version,String fingerprint) {
    var retained=comparison(version);
    if (retained.isEmpty()) return;
    if (!retained.get().fingerprint().equals(fingerprint)) throw conflict("ONB_API_SCHEMA_COMPARISON_STALE");
    var details=retained.get().details();
    var incident=(String)details.get("incidentKey");
    var baseline=notice(p.tenantId(),source,incident).orElseThrow(SourceApiConversation::denied);
    var parent=UUID.fromString((String)details.get("parentVersionId"));
    if (!SourceRevisionService.permitted(policy,p,source,parent,SourceRevisionService.PREPARE,"COMMAND")) throw denied();
    var pin=SourceUnitProfiles.Reference.parse(json.valueToTree(details.get("unitProfileRef")));
    var profile=sources.retained(source,pin);
    var current=sources.readSchema(p.tenantId(),(String)profile.get("binding_ref"),collection(profile),UUID.randomUUID().toString());
    String currentHash=hashes.of(SourceApiSchema.structure(SourceApiSchema.columns(current.schema()),current.schema().key(),
        SourceApiSchema.geometryOf(current.schema()),SourceApiSchema.readParameters(current.schema(),object(profile.get("extraction")))));
    var active=onboarding.apiPublicationParent(source);
    if (active==null) throw conflict("ONB_REVISION_PARENT_DRIFT");
    if (parent.equals(active) && Objects.equals(pin.schemaHash(),currentHash)
        && Objects.equals(profile.get("epoch"),current.entry().epoch())
        && !"unverified".equals(baseline.get("observed_fingerprint"))
        && details.get("observedSchemaRef").equals(baseline.get("observed_schema_ref"))
        && parent.equals(reviewParent(baseline))) return;
    String observedRef=hashes.of(current.schema().raw());
    var candidate=conversation.tx.execute(status -> {
      conversation.lock("schema:" + p.tenantId() + ":" + source);
      onboarding.lockPublication(source);
      if (!Objects.equals(active,onboarding.apiPublicationParent(source))) throw conflict("ONB_REVISION_PARENT_DRIFT");
      var row=notice(p.tenantId(),source,incident).orElseThrow(SourceApiConversation::denied);
      if (!"OPEN".equals(row.get("state"))) throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
      if (!SourceRevisionService.permitted(policy,p,source,active,SourceRevisionService.PREPARE,"COMMAND")) throw denied();
      if (baseline.get("observation_generation").equals(row.get("observation_generation"))
          && (!current.schema().schemaVersion().equals(row.get("observed_schema_version"))
          || !current.schema().fieldsSha256().equals(withoutAlgorithm((String)row.get("observed_fingerprint")))
          || !active.equals(reviewParent(row)) || details.get("observedSchemaRef").equals(row.get("observed_schema_ref")))) {
        conversation.db.sql("""
            update ouf_onboarding.api_conversation_schema_notice set observed_schema_ref=:ref,observed_schema_version=:v,
              observed_fingerprint=:digest,observed_epoch=:epoch,review_parent_version_id=:parent,observed_schema=cast(:observation as jsonb),
              observation_generation=observation_generation+1 where tenant_id=:t and source_id=:s and incident_key=:i
            """).param("t",p.tenantId()).param("s",source).param("i",incident).param("ref",observedRef)
            .param("v",current.schema().schemaVersion()).param("digest",current.schema().fieldsSha256())
            .param("epoch",current.entry().epoch()).param("parent",active)
            .param("observation",conversation.write(projectObservation(current.schema().raw()))).update();
        row=notice(p.tenantId(),source,incident).orElseThrow();
      }
      return prepareArguments(source,row);
    });
    var next=call("source.onboarding.revision.prepare",candidate,"SCHEMA_CHANGED","Prepara il confronto aggiornato.");
    var remediation=new LinkedHashMap<String,Object>();
    remediation.put("next",next);
    if (sources.ownsSource(p.tenantId(),p.subjectId(),source)
        && Objects.equals(profile.get("epoch"),current.entry().epoch())) {
      try {
        var prepared=prepare(p,prepareCommand(candidate),UUID.randomUUID().toString());
        if (prepared.get("challengeId")!=null) remediation.put("replacementChallengeId",prepared.get("challengeId"));
      } catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure blocked) {
        // The stale card stays unusable; resume the replacement with the supplied command key.
        remediation.put("replacementCode",blocked.code());
      }
    }
    throw new it.comune.trieste.ouf.onboarding.domain.DomainFailure(org.springframework.http.HttpStatus.CONFLICT,
        "ONB_API_SCHEMA_COMPARISON_STALE","Lo schema o la pubblicazione attiva è cambiata.",remediation);
  }

  void requireComparisonGrant(PrincipalContext p,String source,UUID version) {
    authorizedComparison(p,source,version);
  }

  Optional<Comparison> authorizedComparison(PrincipalContext p,String source,UUID version) {
    var retained = comparison(version);
    retained.ifPresent(value -> {
      var parent=UUID.fromString((String)value.details().get("parentVersionId"));
      if (!SourceRevisionService.permitted(policy,p,source,parent,SourceRevisionService.PREPARE,"COMMAND")) throw denied();
    });
    return retained;
  }

  Optional<UUID> requestComparisonChanges(PrincipalContext p,String source,UUID version,
      OnboardingService.Actor actor,String correlation) {
    var retained=comparison(version);
    if (retained.isEmpty()) return Optional.empty();
    requireComparisonGrant(p,source,version);
    var advanced=conversation.db.sql("""
        update ouf_onboarding.api_conversation_schema_notice n
        set observation_generation=n.observation_generation+1
        from ouf_onboarding.api_conversation_schema_revision r
        join ouf_onboarding.api_schema_review_comparison c on c.version_id=r.version_id
        where c.version_id=:v and n.tenant_id=r.tenant_id and n.source_id=r.source_id
          and n.incident_key=r.incident_key and n.state='OPEN' and n.observation_generation=r.observation_generation
        returning n.*
        """).param("v",version).query().listOfRows();
    if (advanced.isEmpty()) return Optional.empty();
    var incident=advanced.getFirst();
    var parent=reviewParent(incident);
    if (!parent.equals(onboarding.apiPublicationParent(source))) return Optional.empty();
    var draft=onboarding.cloneVersion(source,parent,actor,correlation);
    var draftId=(UUID)draft.get("onboarding_version_id");
    conversation.db.sql("insert into "+REVISIONS
        +" (tenant_id,source_id,incident_key,observed_schema_ref,command_key,request_hash,version_id,observation_generation)"
        +" values(:t,:s,:i,:ref,:key,:hash,:v,:g)")
        .param("t",p.tenantId()).param("s",source).param("i",incident.get("incident_key"))
        .param("ref",incident.get("observed_schema_ref")).param("key","redraft:"+draftId)
        .param("hash",retained.get().fingerprint()).param("v",draftId).param("g",incident.get("observation_generation")).update();
    return Optional.of(draftId);
  }

  public boolean provenancePublicationEnabled() { return provenancePublicationEnabled; }

  public UUID prepareVisible(PrincipalContext p,UUID id,String correlation,List<SourceApiSchemaComparison.Provenance> provenance) {
    conversation.requireEnabled();
    var row=conversation.db.sql("""
        select * from ouf_onboarding.api_conversation_schema_notice
        where tenant_id=:t and notice_id=:id and state='OPEN'
        """).param("t",p.tenantId()).param("id",id).query().listOfRows().stream()
        .findFirst().orElseThrow(SourceApiConversation::denied);
    var source=(String)row.get("source_id");
    if (!SourceRevisionService.permitted(policy,p,source,reviewParent(row),SourceRevisionService.PREPARE,"COMMAND")) throw denied();
    var arguments=new LinkedHashMap<>(prepareArguments(source,row));
    if (!provenance.isEmpty()) {
      arguments.put("provenanceMappings",provenance);
      arguments.put("commandKey",UUID.nameUUIDFromBytes(
          hashes.of(arguments).getBytes(StandardCharsets.UTF_8)).toString());
    }
    return (UUID)prepare(p,prepareCommand(arguments),correlation).get("challengeId");
  }

  private Optional<Map<String,Object>> notice(String tenant, String source, String incident) {
    return conversation.db.sql("select * from " + NOTICES + " where tenant_id=:t and source_id=:s and incident_key=:i")
        .param("t",tenant).param("s",source).param("i",incident).query().listOfRows().stream().findFirst();
  }

  public Map<String,Object> page(PrincipalContext p,String state,int limit,UUID after) {
    if (limit<1 || limit>100 || state!=null && !Set.of("OPEN","RESOLVED").contains(state)) throw invalid();
    var page=PageWindow.of(visible(p,limit+1,after,"RESOLVED".equals(state)),limit);
    boolean more=page.more();
    var rows=page.items();
    var result=new LinkedHashMap<String,Object>();
    result.put("notices",rows);
    result.put("hasMore",more);
    result.put("next",more?rows.getLast().get("noticeId"):null);
    return result;
  }

  public List<Map<String,Object>> visible(PrincipalContext p, int limit) {
    return visible(p,limit,null,false);
  }

  public List<Map<String,Object>> visible(PrincipalContext p,int limit,UUID after) {
    return visible(p,limit,after,false);
  }

  private List<Map<String,Object>> visible(PrincipalContext p, int limit, UUID after, boolean resolved) {
    if (!conversation.enabled() || p.actorType()!=PrincipalContext.ActorType.HUMAN
        || !p.scopes().contains(SourceRevisionService.PREPARE)) return List.of();
    if (after!=null) {
      // A notice id is an explicit seek key, never authority to read a different source.
      var previous=conversation.db.sql("select * from "+NOTICES+" where notice_id=:id and tenant_id=:t")
          .param("id",after).param("t",p.tenantId()).query().listOfRows().stream().findFirst().orElseThrow(SourceApiConversation::denied);
      if(!SourceRevisionService.permitted(policy,p,(String)previous.get("source_id"),
          reviewParent(previous),SourceRevisionService.PREPARE,"COMMAND")) throw denied();
    }
    var visible=new ArrayList<Map<String,Object>>();
    UUID cursor=after;
    while (visible.size()<limit) {
      var rows=conversation.db.sql("""
          select n.*,s.name as source_name from ouf_onboarding.api_conversation_schema_notice n
          join ouf_onboarding.api_unit_registration r using(tenant_id,source_id,collection)
          join ouf_onboarding.source s using(source_id)
          where n.tenant_id=:t and (n.state='RESOLVED')=:resolved
            and (cast(:after as uuid) is null or n.notice_id>cast(:after as uuid))
          order by n.notice_id limit 128
          """).param("t",p.tenantId()).param("resolved",resolved)
          .param("after",cursor==null?null:cursor.toString()).query().listOfRows();
      for (var row : rows) {
        cursor=(UUID)row.get("notice_id");
        if (SourceRevisionService.permitted(policy,p,(String)row.get("source_id"),
            reviewParent(row),SourceRevisionService.PREPARE,"COMMAND")) visible.add(noticeView(row));
        if (visible.size()==limit) break;
      }
      if (rows.size()<128) break;
    }
    return visible;
  }

  private Map<String,Object> noticeView(Map<String,Object> row) {
    var fields=new LinkedHashMap<String,Object>();
    fields.put("noticeId",row.get("notice_id"));
    fields.put("sourceId",row.get("source_id"));
    fields.put("sourceName",row.get("source_name"));
    var since=instant(row,row.get("first_observed_at")==null?"observed_at":"first_observed_at");
    fields.put("since",since.toString());
    fields.put("lastObservedAt",instant(row,"observed_at").toString());
    fields.put("blockedSeconds",Math.max(0,java.time.Duration.between(since,Instant.now()).getSeconds()));
    fields.put("observationPolls",row.get("observation_polls"));
    fields.put("collection",row.get("collection"));
    fields.put("incidentKey",row.get("incident_key"));
    fields.put("observedSchemaRef",row.get("observed_schema_ref"));
    fields.put("previousCheckpointRef",row.get("frozen_checkpoint_ref"));
    fields.put("frozenCheckpointRef",row.get("frozen_checkpoint_ref"));
    if (row.get("gap_from_checkpoint_ref")!=null) fields.put("gapFromCheckpointRef",row.get("gap_from_checkpoint_ref"));
    if (row.get("position_state")!=null) fields.put("positionState",row.get("position_state"));
    if (row.get("position_expires_at") != null) fields.put("positionExpiresAt",instant(row,"position_expires_at").toString());
    boolean closed="RESOLVED".equals(row.get("state"));
    boolean lost=!closed && ("POSITION_LOST".equals(row.get("state")) || row.get("position_expires_at")!=null
        && !instant(row,"position_expires_at").isAfter(Instant.now()));
    fields.put("noticeStatus",lost?"POSITION_LOST":row.get("state"));
    if (closed && row.get("resolution_reason")!=null) fields.put("resolutionReason",row.get("resolution_reason"));
    if (!closed) fields.put("nextAction",lost?"RECOVER_POSITION":"REVISE_ONBOARDING");
    if (!lost && !closed) fields.put("revision",Map.of("tool","source.onboarding.revision.prepare",
        "arguments",prepareArguments((String)row.get("source_id"),row)));
    try {
      var observed = json.readTree(row.get("differences").toString());
      var added = new ArrayList<String>();
      var removed = new ArrayList<String>();
      var changed = new ArrayList<String>();
      for (var field : observed) {
        switch (field.path("change").asText()) {
          case "ADDED" -> added.add(field.path("field").asText());
          case "REMOVED" -> removed.add(field.path("field").asText());
case "CHANGED", "TYPE_CHANGED", "NULLABILITY_CHANGED", "KEY_CHANGED", "GEOMETRY_CHANGED" -> changed.add(field.path("field").asText());
          default -> throw invalid();
        }
      }
      fields.put("differences",observed);
      fields.put("schemaDifference",Map.of("observedSchemaVersion",row.get("observed_schema_version"),
          "addedFields",added,"removedFields",removed,"changedFields",changed));
      return fields;
    } catch (java.io.IOException invalid) {
      throw new IllegalStateException("ONB_API_SCHEMA_NOTICE_UNREADABLE");
    }
  }

  private Map<String,Object> prepareArguments(String source,Map<String,Object> row) {
    var parent=onboarding.version(source,reviewParent(row));
    var pin=new LinkedHashMap<>(object(selected(parent).get("unitProfileRef")));
    pin.computeIfPresent("schemaHash",(key,hash) -> withoutAlgorithm((String)hash));
    return Map.of("sourceId",source,"parentVersionId",reviewParent(row).toString(),"expectedVersion",parent.get("lock_version"),
        "configurationHash",parent.get("configuration_hash"),"commandKey",UUID.nameUUIDFromBytes(
            (row.get("incident_key")+":"+row.get("observation_generation")).getBytes(StandardCharsets.UTF_8)).toString(),
        "incidentKey",row.get("incident_key"),"observedSchemaRef",row.get("observed_schema_ref"),
        "unitProfileRef",pin,"publicationEffect",SourceRevisionService.EFFECT);
  }

  public Optional<Map<String,Object>> nextNotice(PrincipalContext p) {
    return visible(p,1).stream().findFirst().map(fields -> {
      var reason="SCHEMA_CHANGED";
      if ("POSITION_LOST".equals(fields.get("noticeStatus"))) return answer("POSITION_LOST","POSITION_LOST",fields,
          SourceApiNext.blocked("POSITION_LOST","HUMAN_THS",List.of(),"La posizione della collezione è scaduta. Apri il recupero governato."));
      return answer("SCHEMA_NOTICE_AVAILABLE",reason,fields,call("ouf.ingestion.delta.read",
          Map.of("sourceId",fields.get("sourceId"),"collection",fields.get("collection")),reason,"Esamina la differenza di schema della collezione."));
    });
  }

  private boolean registered(String tenant, String source, String collection) {
    return conversation.db.sql("select exists(select 1 from ouf_onboarding.api_unit_registration where tenant_id=:t and source_id=:s and collection=:c)")
        .param("t",tenant).param("s",source).param("c",collection).query(Boolean.class).single();
  }

  private String activeReference(String source, UUID version) {
    return conversation.db.sql("""
        select (bundle->>'bundleId')||':'||(bundle->>'bundleVersion')||':'||checksum
        from ouf_onboarding.published_configuration where source_id=:s and onboarding_version_id=:v and active
        """).param("s",source).param("v",version).query(String.class).optional().orElse("");
  }

  private Optional<String> effectiveCadence(String tenant, String source) {
    return conversation.db.sql("""
        select c.poll_seconds from ouf_onboarding.api_conversation_cadence c join ouf_onboarding.api_conversation p using(practice_id)
        where c.source_id=:s and p.tenant_id=:t and c.decision='CONFIRMED' order by c.decided_at desc limit 1
        """).param("s",source).param("t",tenant).query(Long.class).optional().map(seconds -> java.time.Duration.ofSeconds(seconds).toString());
  }

  private static void requireMappingCompatibility(Map<String,Object> parent, Map<String,Object> base, Map<String,Object> replacement) {
    var before = columnTypes(base);
    var after = columnTypes(replacement);
    var config = object(parent.get("configuration"));
    var candidates = object(config.get("semanticMapping")).get("propertyMappings");
    if (candidates instanceof List<?> list) for (var candidate : list) {
      var name = object(candidate).get("sourceField");
      if (name != null && (!after.containsKey(name) || !Objects.equals(before.get(name),after.get(name))))
        throw conflict("MAPPING_DECISION_REQUIRED");
    }
  }

  private static Map<Object,Object> columnTypes(Map<String,Object> profile) {
    var columns = new HashMap<Object,Object>();
    if (object(profile.get("unit_profile")).get("columns") instanceof List<?> list) for (var raw : list) {
      var column = object(raw);
      columns.put(column.get("name"),column.get("dataType"));
    }
    return columns;
  }

  private static List<Map<String,Object>> differences(Object raw) {
    if (!(raw instanceof List<?> list)) return List.of();
    if (list.size()>1024) throw invalid();
    return list.stream().map(value -> {
      var item = object(value);
      return Map.<String,Object>of("field",ref(item,"field",DISPLAY_FIELD),
          "change",ref(item,"change","ADDED|REMOVED|CHANGED|TYPE_CHANGED|NULLABILITY_CHANGED|KEY_CHANGED|GEOMETRY_CHANGED"));
    }).toList();
  }
  private static final String DISPLAY_FIELD = "[\\p{L}\\p{N}_ .-]{1,256}";

  private static boolean advances(String frozen, String confirmed) {
    int separator=frozen.lastIndexOf('/');
    if (separator<0 || !confirmed.startsWith(frozen.substring(0,separator+1))) return false;
    try { return Long.parseLong(confirmed.substring(separator+1)) > Long.parseLong(frozen.substring(separator+1)); }
    catch (NumberFormatException invalid) { return false; }
  }

  private static Map<String,Object> schemaReceipt(Map<String,Object> row) {
    return Map.of("incidentKey",row.get("incident_key"),"state",row.get("state"),"collection",row.get("collection"),
        "observedSchemaRef",row.get("observed_schema_ref"),"observationPolls",row.get("observation_polls"));
  }

  private static String collection(Map<String,Object> profile) { return (String)profile.get("collection"); }
  private static String withoutAlgorithm(String hash) { return hash.replaceFirst("^sha256:",""); }
  private static Map<String,Object> selected(Map<String,Object> version) {
    return object(object(object(version.get("configuration")).get("extractionProfile")).get("selection"));
  }
  @SuppressWarnings("unchecked")
  private static Map<String,Object> object(Object value) { return (Map<String,Object>)ManagedReviewSnapshot.object(value); }

  private static String profileCommand(PrincipalContext p, Prepare command, Object generation) {
    var seed = String.join("\n","revision",p.tenantId(),p.subjectId(),command.sourceId(),command.incidentKey(),
        command.observedSchemaRef(),generation.toString());
    var id = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
    return new UUID((id.getMostSignificantBits()&~0xf000L)|0x4000L,id.getLeastSignificantBits()).toString();
  }
}
