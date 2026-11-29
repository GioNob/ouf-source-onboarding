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
  private static final String NOTICES = "ouf_onboarding.api_conversation_schema_notice";
  private static final String REVISIONS = "ouf_onboarding.api_conversation_schema_revision";
  private static final String CODE = "[A-Za-z0-9][A-Za-z0-9_.:/-]{0,255}";
  private static final String HASH = "(?:sha256:)?[a-f0-9]{64}";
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
    if (polls < 1) throw invalid();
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
        if ("RESOLVED".equals(current.get("state")) || observedAt.isBefore(instant(current,"observed_at")))
          return schemaReceipt(current);
        if ("RESOLVED".equals(state)
            && (!observedSchemaRef.equals(current.get("observed_schema_ref"))
            || !advances(frozen, ref(detail,"confirmedCheckpointRef",CODE))))
          throw conflict("ONB_API_SCHEMA_RESOLUTION_UNATTESTED");
      }
      conversation.db.sql("""
          insert into ouf_onboarding.api_conversation_schema_notice
              (tenant_id,source_id,incident_key,collection,parent_version_id,publication_ref,frozen_checkpoint_ref,
               observed_schema_ref,observed_fingerprint,observed_schema_version,position_expires_at,state,observed_at,observation_polls,differences)
          values(:t,:s,:i,:c,:parent,:pub,:frozen,:schema,:hash,:schemaVersion,cast(:expiry as timestamptz),:state,
            cast(:observed as timestamptz),:polls,cast(:differences as jsonb))
          on conflict(tenant_id,source_id,incident_key) do update
              set observed_schema_ref=excluded.observed_schema_ref,observed_fingerprint=excluded.observed_fingerprint,
                observed_schema_version=excluded.observed_schema_version,state=excluded.state,observed_at=excluded.observed_at,
                observation_generation=api_conversation_schema_notice.observation_generation + case when
                  (api_conversation_schema_notice.observed_schema_ref,api_conversation_schema_notice.observed_fingerprint,
                   api_conversation_schema_notice.observed_schema_version,api_conversation_schema_notice.state)
                    is distinct from (excluded.observed_schema_ref,excluded.observed_fingerprint,
                                      excluded.observed_schema_version,excluded.state) then 1 else 0 end,
                observation_polls=greatest(api_conversation_schema_notice.observation_polls,excluded.observation_polls),
                differences=excluded.differences
          where excluded.observed_at>api_conversation_schema_notice.observed_at
          """).param("t",tenant).param("s",source).param("i",incident).param("c",collection).param("parent",parent)
          .param("pub",publication).param("frozen",frozen).param("schema",observedSchemaRef).param("hash",fingerprint)
          .param("schemaVersion",schemaVersion).param("expiry",positionExpiry==null?null:positionExpiry.toString())
          .param("state",state).param("observed",observedAt.toString()).param("polls",polls)
          .param("differences",conversation.write(differences)).update();
      return schemaReceipt(notice(tenant, source, incident).orElseThrow());
    });
  }

  public record Prepare(String sourceId, UUID parentVersionId, long expectedVersion, String configurationHash,
      String commandKey, String publicationEffect, String incidentKey, String observedSchemaRef, SourceUnitProfiles.Reference unitProfileRef) {}

  public Map<String,Object> prepare(PrincipalContext p, Prepare command, String correlation) {
    conversation.requireEnabled();
    if (command == null || command.sourceId() == null || command.parentVersionId() == null || command.unitProfileRef() == null
        || !SourceApiSchema.UNIT_REF.equals(command.unitProfileRef().unitRef()) || !SourceRevisionService.EFFECT.equals(command.publicationEffect())
        || command.commandKey() == null || !command.commandKey().matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
        || command.incidentKey() == null || command.observedSchemaRef() == null) throw invalid();
    authorize(p,command);
    var hash = hashes.of(command);
    var prior = revisionCommand(p,command,hash);
    if (prior.isPresent()) return prior.get();
    var row = matchingNotice(p, command);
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
        || !withoutAlgorithm((String)row.get("observed_fingerprint")).equals(prepared.get("fieldsSha256"))
        || !Objects.equals(base.get("epoch"),prepared.get("epoch"))) throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
    var newProfile = SourceUnitProfiles.Reference.parse(json.valueToTree(prepared.get("unitProfileRef")));
    var replacement = sources.verify(newProfile, p.tenantId(), p.subjectId());
    requireMappingCompatibility(current, base, replacement);
    return conversation.tx.execute(status -> {
      conversation.lock("schema:" + p.tenantId() + ":" + command.sourceId());
      onboarding.lockPublication(command.sourceId());
      authorize(p, command);
      var winner = revisionCommand(p,command,hash);
      if (winner.isPresent()) return winner.get();
      if (!generation.equals(matchingNotice(p, command).get("observation_generation")))
        throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
      verifyParent(command, onboarding.version(command.sourceId(), command.parentVersionId()));
      var existing = conversation.db.sql("select version_id from " + REVISIONS
          + " where tenant_id=:t and source_id=:s and incident_key=:i and observation_generation=:generation")
          .param("t",p.tenantId()).param("s",command.sourceId()).param("i",command.incidentKey())
          .param("generation",generation).query(UUID.class).optional();
      if (existing.isPresent() || SourceRevisionService.revisionOpen(conversation.db,command.sourceId()))
        throw conflict("ONB_REVISION_OPEN_VERSION_EXISTS");
      var actor = new OnboardingService.Actor(p.subjectId(),"HUMAN_USER",Set.of(SourceRevisionService.PREPARE));
      var draft = onboarding.cloneVersion(command.sourceId(),command.parentVersionId(),actor,correlation);
      var version = (UUID)draft.get("onboarding_version_id");
      var configuration = sources.compile(object(draft.get("configuration")), replacement);
      SourceRevisionService.revisionMetadata(configuration, ((Number)draft.get("version")).intValue());
      draft = onboarding.patchVersion(command.sourceId(),version,((Number)draft.get("lock_version")).longValue(),configuration,actor,correlation);
      var frozen = onboarding.submit(command.sourceId(),version,((Number)draft.get("lock_version")).longValue(),actor,correlation);
      var review = reviews.registerReview(p,command.sourceId(),version,"api-schema:"+command.commandKey(),hash,frozen,actor,correlation);
      conversation.db.sql("insert into " + REVISIONS
          + " (tenant_id,source_id,incident_key,observed_schema_ref,command_key,request_hash,version_id,observation_generation)"
          + " values(:t,:s,:i,:obs,:key,:hash,:v,:generation)")
          .param("t",p.tenantId()).param("s",command.sourceId()).param("i",command.incidentKey())
          .param("obs",command.observedSchemaRef()).param("key",command.commandKey()).param("hash",hash).param("v",version)
          .param("generation",generation).update();
      return revisionResult(command, review, collection(base));
    });
  }

  private Optional<Map<String,Object>> revisionCommand(PrincipalContext p, Prepare command, String hash) {
    return conversation.db.sql("select request_hash,version_id,observation_generation from " + REVISIONS
        + " where tenant_id=:t and source_id=:s and command_key=:key")
        .param("t",p.tenantId()).param("s",command.sourceId()).param("key",command.commandKey()).query().listOfRows().stream()
        .findFirst().map(row -> {
          if (!hash.equals(row.get("request_hash"))) throw conflict("ONB_REVISION_COMMAND_CONFLICT");
          if (!row.get("observation_generation").equals(matchingNotice(p,command).get("observation_generation")))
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
        || !command.parentVersionId().equals(row.get("parent_version_id"))) throw conflict("ONB_API_SCHEMA_OBSERVATION_CHANGED");
    return row;
  }

  private Optional<Map<String,Object>> notice(String tenant, String source, String incident) {
    return conversation.db.sql("select * from " + NOTICES + " where tenant_id=:t and source_id=:s and incident_key=:i")
        .param("t",tenant).param("s",source).param("i",incident).query().listOfRows().stream().findFirst();
  }

  public List<Map<String,Object>> visible(PrincipalContext p, int limit) {
    if (!conversation.enabled() || p.actorType()!=PrincipalContext.ActorType.HUMAN || !p.scopes().contains(READ)) return List.of();
    var candidates=conversation.db.sql("""
        select n.* from ouf_onboarding.api_conversation_schema_notice n
        join ouf_onboarding.api_unit_registration r using(tenant_id,source_id,collection)
        where n.tenant_id=:t and n.state<>'RESOLVED'
        order by (n.state='POSITION_LOST') desc,n.observed_at desc,n.incident_key
        """).param("t",p.tenantId()).query().listOfRows();
    return candidates.stream().filter(row -> conversation.permitted(p, READ, "source", (String)row.get("source_id"), "READ"))
        .limit(limit).map(this::noticeView).toList();
  }

  private Map<String,Object> noticeView(Map<String,Object> row) {
    var fields=new LinkedHashMap<String,Object>();
    fields.put("sourceId",row.get("source_id"));
    fields.put("collection",row.get("collection"));
    fields.put("incidentKey",row.get("incident_key"));
    fields.put("observedSchemaRef",row.get("observed_schema_ref"));
    fields.put("previousCheckpointRef",row.get("frozen_checkpoint_ref"));
    if (row.get("position_expires_at") != null) fields.put("positionExpiresAt",instant(row,"position_expires_at").toString());
    fields.put("noticeStatus",row.get("state"));
    try {
      var observed = json.readTree(row.get("differences").toString());
      var added = new ArrayList<String>();
      var removed = new ArrayList<String>();
      var changed = new ArrayList<String>();
      for (var field : observed) {
        switch (field.path("change").asText()) {
          case "ADDED" -> added.add(field.path("field").asText());
          case "REMOVED" -> removed.add(field.path("field").asText());
          case "CHANGED" -> changed.add(field.path("field").asText());
          default -> throw invalid();
        }
      }
      fields.put("schemaDifference",Map.of("observedSchemaVersion",row.get("observed_schema_version"),
          "addedFields",added,"removedFields",removed,"changedFields",changed));
      return fields;
    } catch (java.io.IOException invalid) {
      throw new IllegalStateException("ONB_API_SCHEMA_NOTICE_UNREADABLE");
    }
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
      return Map.<String,Object>of("field",ref(item,"field","[A-Za-z0-9_ .-]{1,128}"),"change",ref(item,"change","ADDED|REMOVED|CHANGED"));
    }).toList();
  }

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
