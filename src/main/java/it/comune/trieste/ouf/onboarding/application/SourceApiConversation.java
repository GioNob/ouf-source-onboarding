package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SourceApiConversation {
  public static final String REGISTRATION = "ouf.source.api.registration.prepare";
  public static final String SELECT = "ouf.source.api.collections.select";
  public static final String CADENCE = "ouf.source.api.cadence.set";
  public static final String READ = "ouf.source.api.read";
  static final String SCHEMA = "ouf.source-api-conversation.v1";
  static final String ROOT = "/trusted-human/onboarding/source-api";
  static final String REGISTER_TOOL = "source.api.registration.prepare";
  static final String READ_TOOL = "source.api.read";
  static final String SELECT_TOOL = "source.api.collections.select";
  private static final String CREDENTIAL_MESSAGE = "Inserisci la credenziale solo nel modulo THS. Non incollarla in chat.";
  private static final String REF = "secret://[a-z0-9][a-z0-9-]{0,62}";
  private static final String PRACTICE = "ouf_onboarding.api_conversation";
  private static final String SELECTION = "ouf_onboarding.api_conversation_selection";
  private static final String COMMAND = "ouf_onboarding.api_conversation_command";

  final JdbcClient db;
  final TransactionTemplate tx;
  final ObjectMapper json;
  private final CanonicalHash hashes;
  private final SourceApiService sources;
  private final ManagedOnboardingReviewService reviews;
  private final AuthorizationPolicyRegistry policy;
  private final SourceApiRecovery recovery;
  private final ObjectProvider<SourceApiFetchPort> transport;
  private final ObjectProvider<SourceApiCustody> custody;
  private final ObjectProvider<SourceApiCadence> cadence;
  @org.springframework.beans.factory.annotation.Autowired private ObjectProvider<SourceApiSchemaNotices> schemaNotices;
  private final boolean enabled;
  @Value("${ouf.onboarding.row-control.periodic-enabled:false}") private boolean periodic;
  private final String publicOrigin;

  SourceApiConversation(JdbcClient db, TransactionTemplate tx, ObjectMapper json, CanonicalHash hashes,
      SourceApiService sources, ManagedOnboardingReviewService reviews, AuthorizationPolicyRegistry policy,
      SourceApiRecovery recovery, ObjectProvider<SourceApiFetchPort> transport, ObjectProvider<SourceApiCustody> custody,
      ObjectProvider<SourceApiCadence> cadence,
      @Value("${ouf.onboarding.source-api.conversation-enabled:false}") boolean enabled,
      @Value("${ouf.authorization.ths.public-origin:}") String publicOrigin) {
    this.db = db;
    this.tx = tx;
    this.json = json;
    this.hashes = hashes;
    this.sources = sources;
    this.reviews = reviews;
    this.policy = policy;
    this.recovery = recovery;
    this.transport = transport;
    this.custody = custody;
    this.cadence = cadence;
    this.enabled = enabled;
    this.publicOrigin = publicOrigin;
  }

  public Map<String,Object> register(PrincipalContext p, String endpoint, UUID key) {
    requireEnabled();
    if (p.actorType() != PrincipalContext.ActorType.HUMAN || !p.scopes().contains(REGISTRATION)) throw denied();
    validateEndpoint(endpoint);
    ThsPublicOrigin.base(publicOrigin);
    var hash = hashes.of(Map.of("operation", "REGISTER", "endpoint", endpoint));
    var retained = replay(p, key, hash);
    if (retained.isPresent()) return retained.get();
    var resolution = control(p, "resolve", "endpoint:" + hash, Map.of("endpoint", endpoint));
    var binding = ref(resolution, "bindingRef", SourceApiSchema.BINDING_PATTERN);
    var slot = ref(resolution, "credentialRef", REF);
    require(p, REGISTRATION, "binding", binding, "COMMAND");
    return tx.execute(status -> {
      lockCommand(p, key);
      require(p, REGISTRATION, "binding", binding, "COMMAND");
      var winner = replay(p, key, hash);
      if (winner.isPresent()) return winner.get();
      UUID practice = UUID.randomUUID();
      db.sql("""
          insert into ouf_onboarding.api_conversation
            (practice_id,tenant_id,subject_id,binding_ref,custody_slot,credential_state,credential_challenge,credential_expires_at)
          values(:id,:t,:u,:b,:slot,'CREDENTIAL_REQUIRED',:challenge,clock_timestamp()+interval '1 hour')
          """).param("id", practice).param("t", p.tenantId()).param("u", p.subjectId()).param("b", binding)
          .param("slot", slot).param("challenge", UUID.randomUUID()).update();
      return record(p, key, hash, practice, credentialView(owned(p, practice, REGISTRATION, "COMMAND")));
    });
  }

  public Map<String,Object> open(PrincipalContext p, UUID practice, UUID after) {
    requireEnabled();
    if (p.actorType() != PrincipalContext.ActorType.HUMAN || !p.scopes().contains(READ)) throw denied();
    if (practice != null) return observe(p, owned(p, practice, READ, "READ"));
    if (after == null) {
      var notice = schemaNotices.getObject().nextNotice(p);
      if (notice.isPresent()) return notice.get();
    }
    // The scan can end on a denied record. Only resolve a pagination reference in its owner's scope.
    UUID position=after==null?null:db.sql("""
        select practice_id from ouf_onboarding.api_conversation
        where tenant_id=:t and subject_id=:u and page_ref=:after
        """).param("t",p.tenantId()).param("u",p.subjectId()).param("after",after)
        .query(UUID.class).optional().orElseThrow(SourceApiConversation::denied);
    var candidates = db.sql("""
        select p.* from ouf_onboarding.api_conversation p
        where tenant_id=:t and subject_id=:u and (cast(:after as uuid) is null or practice_id>:after)
          and (not exists (select 1 from ouf_onboarding.api_conversation_selection s where s.practice_id=p.practice_id)
               or exists (select 1 from ouf_onboarding.api_conversation_selection s
                          where s.practice_id=p.practice_id and s.completed_at is null))
        order by practice_id limit 65
        """).param("t", p.tenantId()).param("u", p.subjectId()).param("after", position, java.sql.Types.OTHER)
        .query().listOfRows();
    var scan=PageWindow.of(candidates,64);
    var visible = scan.items().stream().filter(r -> permitted(p, READ, "binding", (String)r.get("binding_ref"), "READ"))
          .filter(r -> current(id(r)).map(s -> permitted(p, READ, "source", (String)s.get("source_id"), "READ")).orElse(true))
          .limit(4).toList();
    boolean scanContinues = scan.more();
    if (visible.isEmpty() && !scanContinues) return answer("EMPTY", "SOURCE_API_ENDPOINT_REQUIRED", Map.of(),
        input("SOURCE_API_ENDPOINT_REQUIRED", REGISTER_TOOL, "Qual è l’endpoint pubblico? Non incollare credenziali in chat."));
    if (visible.size() == 1 && after == null && !scanContinues) {
      var only=visible.getFirst();
      boolean needsChoice=periodic && db.sql("""
          select exists(select from ouf_onboarding.row_model_history h
            join ouf_onboarding.api_conversation_selection s on s.practice_id=h.practice_id
              and s.profile_id::text=h.material::jsonb#>>'{model,source,unitProfileRef,profileId}'
            where h.practice_id=:p and h.tenant_id=:t and s.completed_at is null
              and h.material::jsonb#>>'{model,contract}'=:contract
              and h.material::jsonb#>>'{model,source,mode}'='SCHEMA')
          """).param("p",id(only)).param("t",p.tenantId()).param("contract",RowV2.CONTRACT).query(Boolean.class).single();
      if (!needsChoice) return observe(p, only);
    }
    var window=PageWindow.of(visible,3);
    boolean more = window.more() || scanContinues;
    var rows = window.items().stream()
        .map(r -> Map.of("practiceRef", id(r).toString(), "state", r.get("credential_state"))).toList();
    var arguments = new LinkedHashMap<String,Object>();
    arguments.put("practices", rows);
    arguments.put("hasMore", more);
    var options = new ArrayList<Map<String,Object>>();
    var reason = "SOURCE_API_PRACTICE_SELECTION_REQUIRED";
    rows.forEach(r -> options.add(choice(READ_TOOL, Map.of("view", "OPEN", "practiceRef", r.get("practiceRef")),
        reason, "Riprendi la pratica selezionata.")));
    if (more) {
      var boundary=window.more()?window.items().getLast():scan.items().getLast();
      var cursor=boundary.get("page_ref").toString();
      arguments.put("nextCursor", cursor);
      options.add(choice(READ_TOOL, Map.of("view", "OPEN", "after", cursor), reason, "Leggi altre pratiche."));
    } else options.add(choice(REGISTER_TOOL, null, reason, "Apri una nuova pratica."));
    return answer("PRACTICE_SELECTION_REQUIRED", reason, arguments,
        SourceApiNext.blocked(reason, "AGENT", options, rows.isEmpty()
            ? "Nessuna pratica visibile in questa pagina. Continua con Leggi altre pratiche."
            : "Scegli una pratica o inizia una nuova registrazione."));
  }

  public Map<String,Object> catalogue(PrincipalContext p, UUID practice, String binding, int limit, String after, String correlation) {
    var row = owned(p, practice, "ouf.source.api.collections.read", "READ");
    requireBinding(row, binding);
    if (!"BINDING_AVAILABLE".equals(row.get("credential_state"))) return credentialView(row);
    Map<String,Object> catalog;
    try {
      catalog = sources.collections(p.tenantId(), p.subjectId(), binding, limit, after, correlation);
    } catch (DomainFailure problem) {
      // The read waits like any other. The person need not: only another credential can end this wait.
      if (!"ONB_API_SOURCE_CREDENTIAL_REJECTED".equals(problem.code())
          && !SourceApiFetchPort.Failure.CREDENTIAL_REJECTED.equals(problem.properties().get("reason"))) throw problem;
      rejectedCredential(row);
      return credentialView(owned(p, practice, "ouf.source.api.collections.read", "READ"));
    }
    owned(p, practice, "ouf.source.api.collections.read", "READ");
    var fields = details(row);
    var entries = (List<?>)catalog.get("collections");
    fields.put("collections", entries.stream().map(raw -> {
      var entry = new LinkedHashMap<String,Object>();
      ManagedReviewSnapshot.object(raw).forEach((key, value) -> entry.put((String)key, value));
      entry.remove("prepareArguments");
      if (entry.get("boundSourceId") instanceof String source && !reviews.mayReadApiLatest(p, source)) entry.remove("boundSourceId");
      return entry;
    }).toList());
    fields.put("catalogue", catalog.get("catalogue"));
    fields.put("hasMore", catalog.get("hasMore"));
    var reason = "SOURCE_API_COLLECTION_SELECTION_REQUIRED";
    var options = new ArrayList<Map<String,Object>>();
    options.add(choice(SELECT_TOOL, null, reason, "Raccogli la scelta ordinata delle collezioni."));
    if (Boolean.TRUE.equals(catalog.get("hasMore"))) {
      fields.put("nextCursor", catalog.get("nextCursor"));
      var args = Map.of("practiceRef", practice.toString(), "bindingRef", binding, "after", catalog.get("nextCursor"));
      options.add(choice(SourceApiNext.COLLECTIONS, args, "SOURCE_API_CATALOG_PAGE", "Leggi la pagina successiva."));
    }
    var next = SourceApiNext.blocked(reason, "AGENT", options, "Quali collezioni vuoi acquisire, e in quale ordine?");
    var response = new LinkedHashMap<>(fields);
    response.put("schema", catalog.get("schema"));
    response.put("workflowState", catalog.get("workflowState"));
    response.put("reasonCode", catalog.get("reasonCode"));
    response.putIfAbsent("nextCursor", null);
    response.put("state", "COLLECTION_SELECTION_REQUIRED");
    response.put("sourceAPI", answer("COLLECTION_SELECTION_REQUIRED", "SOURCE_API_CATALOG_PAGE", fields, next));
    response.put("next", next);
    return response;
  }

  public Map<String,Object> select(PrincipalContext p, UUID practice, String binding, List<String> selected,
      long expected, UUID key, String correlation) {
    var row = owned(p, practice, SELECT, "COMMAND");
    requireBinding(row, binding);
    if (selected.isEmpty() || selected.size() > 128 || new HashSet<>(selected).size() != selected.size()
        || selected.stream().anyMatch(name -> !name.matches("[a-z][a-z0-9_-]{0,62}"))) throw invalid();
    var hash = hashes.of(Map.of("operation", "SELECT", "practiceRef", practice, "bindingRef", binding,
        "collections", selected, "expectedVersion", expected));
    var retained = replay(p, key, hash);
    if (retained.isPresent()) return retained.get();
    requireVersion(row, expected);
    if (!"BINDING_AVAILABLE".equals(row.get("credential_state"))) throw conflict("SOURCE_API_CREDENTIAL_REQUIRED");
    var entries = new HashMap<String,SourceApiSchema.Entry>();
    sources.readCatalogue(p.tenantId(), binding, correlation).forEach(entry -> entries.put(entry.collection(), entry));
    if (!entries.keySet().containsAll(selected)) throw invalid();
    return tx.execute(status -> {
      lockCommand(p, key);
      lock("practice:" + practice);
      lock("selection:" + p.tenantId() + ":" + binding);
      var current = owned(p, practice, SELECT, "COMMAND");
      var winner = replay(p, key, hash);
      if (winner.isPresent()) return winner.get();
      requireVersion(current, expected);
      if (!"BINDING_AVAILABLE".equals(current.get("credential_state")) || !selection(practice).isEmpty())
        throw conflict("SOURCE_API_SELECTION_CHANGED");
      for (int i = 0; i < selected.size(); i++) {
        var name = selected.get(i);
        var bound = db.sql("""
            select source_id from ouf_onboarding.api_unit_registration
            where tenant_id=:t and binding_ref=:b and collection=:c
            """).param("t", p.tenantId()).param("b", binding).param("c", name).query(String.class).optional();
        var args = bound.isEmpty() ? sources.prepareArguments(p.tenantId(), binding, entries.get(name)) : Map.<String,Object>of();
        var source = bound.orElseGet(() -> (String)args.get("sourceId"));
        require(p, READ, "source", source, "READ");
        if (bound.isPresent() && !reviews.mayReadApiLatest(p, source)) throw denied();
        if (bound.isEmpty()) require(p, "ouf.source.api.prepare", "source", source, "COMMAND");
        int inserted = db.sql("""
            insert into ouf_onboarding.api_conversation_selection
              (practice_id,ordinal,collection,source_id,prepare_arguments,prepare_key,already_bound)
            values(:id,:n,:c,:s,cast(:args as jsonb),:key,:bound) on conflict do nothing
            """).param("id", practice).param("n", i).param("c", name).param("s", source).param("args", write(args))
            .param("key", UUID.randomUUID()).param("bound", bound.isPresent()).update();
        if (inserted != 1) throw conflict("SOURCE_API_SELECTION_CHANGED");
      }
      db.sql("update " + PRACTICE + " set version=version+1 where practice_id=:id").param("id", practice).update();
      return record(p, key, hash, practice, observe(p, owned(p, practice, READ, "READ")));
    });
  }

  public Map<String,Object> prepare(PrincipalContext p, UUID practice, JsonNode args, String correlation, Runnable recheck) {
    SourceApiService.forbidPreparePlaintext(args);
    var row = owned(p, practice, READ, "READ");
    var entry = current(practice).orElseThrow(() -> conflict("SOURCE_API_SELECTION_CHANGED"));
    checkCurrent(row, entry, args.path("bindingRef").asText(), args.path("collection").asText(), args.path("sourceId").asText());
    var raw = ((com.fasterxml.jackson.databind.node.ObjectNode)args).deepCopy();
    raw.remove("practiceRef");
    var fixed = decode((String)entry.get("prepare_arguments"));
    if (!Objects.equals(fixed.get("name"), raw.path("name").textValue())
        || !Objects.equals(fixed.get("owner"), raw.path("owner").textValue())) throw invalid();
    var key = SourceApiService.commandKey(raw.path("commandKey").textValue());
    var hash = hashes.of(raw);
    tx.executeWithoutResult(status -> {
      recheck.run();
      lockCommand(p,key);
      db.sql("""
          insert into ouf_onboarding.api_conversation_prepare values(:t,:u,:k,:id,:c,:hash)
          on conflict(tenant_id,subject_id,command_key) do nothing
          """).param("t",p.tenantId()).param("u",p.subjectId()).param("k",key).param("id",practice)
          .param("c",entry.get("collection")).param("hash",hash).update();
      var retained = db.sql("""
          select practice_id,request_hash from ouf_onboarding.api_conversation_prepare where tenant_id=:t and subject_id=:u and command_key=:k
          """).param("t",p.tenantId()).param("u",p.subjectId()).param("k",key).query().singleRow();
      if (!practice.equals(retained.get("practice_id")) || !hash.equals(retained.get("request_hash")))
        throw conflict("ONB_COMMAND_KEY_CONFLICT");
    });
    var result = SourceApiNext.registration(sources.prepare(p.tenantId(), p.subjectId(), raw, correlation, () -> {
      recheck.run();
      var active = owned(p, practice, READ, "READ");
      checkCurrent(active, current(practice).orElseThrow(() -> conflict("SOURCE_API_SELECTION_CHANGED")),
          args.path("bindingRef").asText(), args.path("collection").asText(), args.path("sourceId").asText());
    }));
    if (!"READY".equals(result.get("workflowState"))) return result;
    UUID profile = UUID.fromString((String)ManagedReviewSnapshot.object(result.get("unitProfileRef")).get("profileId"));
    return tx.execute(status -> {
      recheck.run();
      lock("practice:" + practice);
      var active = owned(p, practice, READ, "READ");
      checkCurrent(active, current(practice).orElseThrow(() -> conflict("SOURCE_API_SELECTION_CHANGED")),
          args.path("bindingRef").asText(), args.path("collection").asText(), args.path("sourceId").asText());
      int changed = db.sql("update " + SELECTION + " set profile_id=:profile where practice_id=:id and collection=:c and profile_id is null")
          .param("profile", profile).param("id", practice).param("c", entry.get("collection")).update();
      if (changed == 0 && !profile.equals(current(practice).orElseThrow().get("profile_id")))
        throw conflict("ONB_UNIT_SELECTION_CHANGED");
      return unitRequired(active, entry, result);
    });
  }

  public void requirePracticeUnit(PrincipalContext p, UUID practice, UUID profile) {
    owned(p, practice, READ, "READ");
    if (!current(practice).map(r -> profile.equals(r.get("profile_id"))).orElse(false)) throw denied();
  }

  public Optional<Map<String,Object>> command(PrincipalContext p, UUID key) {
    if (!enabled) return Optional.empty();
    return receiptRow(p,key).map(row -> {
      owned(p, (UUID)row.get("practice_id"), READ, "READ");
      var receipt = decode((String)row.get("receipt"));
      receipt.put("commandKey", key.toString());
      return receipt;
    });
  }

  public Optional<Map<String,Object>> preparedCommand(PrincipalContext p, UUID key) {
    if (!enabled) return Optional.empty();
    return db.sql("""
        select s.* from ouf_onboarding.api_conversation_selection s
        join ouf_onboarding.api_conversation_prepare c using(practice_id,collection)
        where c.tenant_id=:t and c.subject_id=:u and c.command_key=:k
        """).param("t", p.tenantId()).param("u", p.subjectId()).param("k", key).query().listOfRows().stream().findFirst()
        .map(entry -> {
          var practice = id(entry);
          var row = owned(p, practice, READ, "READ");
          require(p, READ, "source", (String)entry.get("source_id"), "READ");
          var result = SourceApiNext.registration(sources.readCommand(p.tenantId(), p.subjectId(), key));
          if (!"READY".equals(result.get("workflowState"))) return result;
          var pin = ManagedReviewSnapshot.object(result.get("unitProfileRef"));
          var profile = UUID.fromString((String)pin.get("profileId"));
          db.sql("update " + SELECTION + " set profile_id=:profile where practice_id=:id and collection=:c and profile_id is null")
              .param("profile",profile).param("id",practice).param("c",entry.get("collection")).update();
          var receipt = unitRequired(row, entry, result);
          receipt.put("commandKey", key.toString());
          return receipt;
        });
  }

  public Map<String,Object> projectLatest(PrincipalContext p, String source, Map<String,Object> response) {
    if (enabled && source != null && p.scopes().contains(READ) && sources.ownsSource(p.tenantId(), p.subjectId(), source)) {
      var version = response.get("onboardingVersionId");
      for (var entry : db.sql("""
          select s.*,p.binding_ref from ouf_onboarding.api_conversation_selection s
          join ouf_onboarding.api_conversation p using(practice_id)
          where p.tenant_id=:t and p.subject_id=:u and p.credential_state='BINDING_AVAILABLE'
            and s.source_id=:s and s.already_bound and s.profile_id is null and s.completed_at is null
            and not exists (select 1 from ouf_onboarding.api_conversation_selection earlier
              where earlier.practice_id=s.practice_id and earlier.ordinal<s.ordinal and earlier.completed_at is null)
          """).param("t",p.tenantId()).param("u",p.subjectId()).param("s",source).query().listOfRows()) {
        if (!permitted(p, READ, "binding", (String)entry.get("binding_ref"), "READ")
            || !permitted(p, READ, "source", source, "READ")) continue;
        var profile = version == null
            ? db.sql("""
                select profile_id::text from ouf_onboarding.api_unit_snapshot
                where source_id=:s and tenant_id=:t and prepared_by=:u and status='READY'
                order by profile_version desc limit 1
                """).param("s",source).param("t",p.tenantId()).param("u",p.subjectId()).query(String.class).optional()
            : db.sql("""
                select configuration#>>'{extractionProfile,selection,apiProfileId}'
                from ouf_onboarding.onboarding_version where source_id=:s and onboarding_version_id=:v
                """).param("s",source).param("v",UUID.fromString(version.toString())).query(String.class).optional();
        if (profile.isEmpty()) continue;
        db.sql("""
            update ouf_onboarding.api_conversation_selection s set profile_id=a.profile_id
            from ouf_onboarding.api_unit_snapshot a
            where s.practice_id=:id and s.collection=:c and s.profile_id is null and s.completed_at is null
              and a.profile_id=:profile and a.tenant_id=:t and a.prepared_by=:u and a.source_id=s.source_id
              and a.binding_ref=:binding and a.collection=s.collection and a.status='READY'
            """).param("id",id(entry)).param("c",entry.get("collection")).param("profile",UUID.fromString(profile.get()))
            .param("t",p.tenantId()).param("u",p.subjectId()).param("binding",entry.get("binding_ref")).update();
      }
    }
    return projectReview(p, source, response);
  }

  public Map<String,Object> projectReview(PrincipalContext p, String source, Map<String,Object> response) {
    if (!enabled || source == null || !p.scopes().contains(READ)) return response;
    // The analysis owner supplies an execution proposal when a draft still needs one.
    if (Boolean.TRUE.equals(response.get("executionProposalRequired"))) return response;
    var practice = db.sql("""
        select s.practice_id from ouf_onboarding.api_conversation_selection s
        join ouf_onboarding.api_conversation p using(practice_id)
        where p.tenant_id=:t and p.subject_id=:u and s.source_id=:s
          and s.completed_at is null and s.profile_id is not null
          and not exists (select 1 from ouf_onboarding.api_conversation_selection earlier
            where earlier.practice_id=s.practice_id and earlier.ordinal<s.ordinal and earlier.completed_at is null)
        order by s.already_bound,p.practice_id limit 1
        """).param("t", p.tenantId()).param("u", p.subjectId()).param("s", source).query(UUID.class).optional();
    if (practice.isEmpty()) return response;
    var entry = current(practice.get());
    if (entry.isEmpty() || !source.equals(entry.get().get("source_id"))) return response;
    var state = open(p, practice.get(), null);
    if (source.equals(state.get("sourceId")) && response.get("onboardingVersionId") != null && state.get("onboardingVersionId") != null
        && !response.get("onboardingVersionId").toString().equals(state.get("onboardingVersionId"))) return response;
    var result = new LinkedHashMap<>(response);
    result.put("sourceAPI", state);
    result.put("next", state.get("next"));
    return result;
  }

  public Map<String,Object> credentialCard(PrincipalContext p, UUID challenge) {
    var row = byCredentialChallenge(p, challenge);
    return Map.of("state", row.get("credential_state"), "expiresAt", instant(row, "credential_expires_at").toString());
  }

  public Map<String,Object> storeCredential(PrincipalContext p, UUID challenge, byte[] value) {
    if (!SourceApiFileCustody.validSecret(value)) throw invalid();
    var initial = byCredentialChallenge(p, challenge);
    var deposit = custody.getIfAvailable();
    if (deposit == null) throw unavailable("ONB_API_CUSTODY_UNCONFIGURED");
    var practice = id(initial);
    var row = tx.execute(status -> {
      lock("practice:" + practice);
      var current = byCredentialChallenge(p, challenge);
      var state = (String)current.get("credential_state");
      if ("BINDING_AVAILABLE".equals(state)) return current;
      if (!instant(current, "credential_expires_at").isAfter(Instant.now())) throw conflict("SOURCE_API_CREDENTIAL_EXPIRED");
      if (!Set.of("CREDENTIAL_REQUIRED", "CREDENTIAL_REJECTED").contains(state))
        throw conflict("ONB_API_CUSTODY_RECONCILIATION_REQUIRED");
      lockCustody(p, current);
      if (db.sql("select exists(select 1 from " + PRACTICE
          + " where tenant_id=:t and custody_slot=:slot and credential_state='CUSTODY_PENDING')")
          .param("t", p.tenantId()).param("slot", current.get("custody_slot")).query(Boolean.class).single())
        throw conflict("ONB_API_CUSTODY_RECONCILIATION_REQUIRED");
      db.sql("update " + PRACTICE + " set credential_state='CUSTODY_PENDING',version=version+1 where practice_id=:id")
          .param("id", practice).update();
      return byCredentialChallenge(p, challenge);
    });
    if ("BINDING_AVAILABLE".equals(row.get("credential_state"))) return credentialView(row);
    String reference = tx.execute(status -> {
      lock("practice:" + practice);
      var current = byCredentialChallenge(p, challenge);
      if (!"CUSTODY_PENDING".equals(current.get("credential_state")) || !row.get("version").equals(current.get("version")))
        throw conflict("ONB_API_CUSTODY_RECONCILIATION_REQUIRED");
      if (!instant(current, "credential_expires_at").isAfter(Instant.now())) throw conflict("SOURCE_API_CREDENTIAL_EXPIRED");
      lockCustody(p, current);
      return deposit.store(p.tenantId(), (String)current.get("custody_slot"), challenge, value);
    });
    return confirmCredential(p, challenge, practice, reference);
  }

  public Map<String,Object> reconcileCredential(PrincipalContext p, UUID challenge) {
    var row = byCredentialChallenge(p, challenge);
    if (!"CUSTODY_PENDING".equals(row.get("credential_state"))) return credentialView(row);
    var deposit = custody.getIfAvailable();
    if (deposit == null) throw unavailable("ONB_API_CUSTODY_UNCONFIGURED");
    var practice = id(row);
    var reference = tx.execute(status -> {
      lock("practice:" + practice);
      var current = byCredentialChallenge(p, challenge);
      if (!"CUSTODY_PENDING".equals(current.get("credential_state"))) return Optional.<String>empty();
      lockCustody(p, current);
      var evidence = deposit.reconcile(p.tenantId(), (String)current.get("custody_slot"), challenge);
      if (evidence.isEmpty()) db.sql("update " + PRACTICE
          + " set credential_state='CREDENTIAL_REQUIRED',version=version+1 where practice_id=:id").param("id", practice).update();
      return evidence;
    });
    return reference.isPresent() ? confirmCredential(p, challenge, practice, reference.get())
        : credentialView(byCredentialChallenge(p, challenge));
  }

  private void lockCustody(PrincipalContext p, Map<String,Object> row) {
    boolean locked = db.sql("select pg_try_advisory_xact_lock(hashtextextended(:k,0))")
        .param("k", "api-conversation:custody:" + p.tenantId() + ":" + row.get("custody_slot")).query(Boolean.class).single();
    if (!locked) throw conflict("ONB_API_CUSTODY_RECONCILIATION_REQUIRED");
  }

  private Map<String,Object> confirmCredential(PrincipalContext p, UUID challenge, UUID practice, String reference) {
    var row = byCredentialChallenge(p, challenge);
    if (!row.get("custody_slot").equals(reference)) throw conflict("ONB_API_CUSTODY_RECEIPT_INVALID");
    if ("BINDING_AVAILABLE".equals(row.get("credential_state"))) return credentialView(row);
    if (!instant(row, "credential_expires_at").isAfter(Instant.now())) throw conflict("SOURCE_API_CREDENTIAL_EXPIRED");
    String binding = (String)row.get("binding_ref");
    var proof = control(p, "confirm", binding, Map.of("bindingRef", binding, "credentialRef", reference));
    if (!binding.equals(proof.get("bindingRef")) || !"ACTIVE".equals(proof.get("status")))
      throw conflict("ONB_API_CUSTODY_RECEIPT_INVALID");
    return tx.execute(status -> {
      lock("practice:" + practice);
      var current = byCredentialChallenge(p, challenge);
      if ("BINDING_AVAILABLE".equals(current.get("credential_state"))) return credentialView(current);
      if (!"CUSTODY_PENDING".equals(current.get("credential_state"))
          || !instant(current, "credential_expires_at").isAfter(Instant.now()))
        throw conflict("SOURCE_API_CREDENTIAL_EXPIRED");
      db.sql("update " + PRACTICE + " set credential_ref=:ref,credential_state='BINDING_AVAILABLE',version=version+1 where practice_id=:id")
          .param("ref", reference).param("id", practice).update();
      recovery.credentialChanged(p.tenantId(), binding);
      return credentialView(owned(p, practice, REGISTRATION, "COMMAND"));
    });
  }

  private Map<String,Object> byCredentialChallenge(PrincipalContext p, UUID challenge) {
    requireEnabled();
    var practice = db.sql("select practice_id from " + PRACTICE + " where credential_challenge=:c and tenant_id=:t and subject_id=:u")
        .param("c", challenge).param("t", p.tenantId()).param("u", p.subjectId()).query(UUID.class).optional().orElseThrow(SourceApiConversation::denied);
    return owned(p, practice, REGISTRATION, "COMMAND");
  }

  private void rejectedCredential(Map<String,Object> row) {
    db.sql("""
        update ouf_onboarding.api_conversation set credential_state='CREDENTIAL_REJECTED',credential_ref=null,
          credential_challenge=:challenge,credential_expires_at=clock_timestamp()+interval '1 hour',version=version+1
        where practice_id=:id and version=:version and credential_state='BINDING_AVAILABLE'
        """).param("challenge", UUID.randomUUID()).param("id", id(row)).param("version", row.get("version")).update();
  }

  private Map<String,Object> credentialView(Map<String,Object> row) {
    var fields = details(row);
    var state = (String)row.get("credential_state");
    if ("BINDING_AVAILABLE".equals(state)) {
      var reason = "SOURCE_API_BINDING_AVAILABLE";
      return answer(state, reason, fields, call(SourceApiNext.COLLECTIONS,
          Map.of("practiceRef", id(row).toString(), "bindingRef", row.get("binding_ref")), reason, "Leggi il catalogo autorizzato."));
    }
    var reason = "CREDENTIAL_REJECTED".equals(state) ? "SOURCE_CREDENTIAL_REJECTED" : "SOURCE_API_CREDENTIAL_REQUIRED";
    var expires = instant(row, "credential_expires_at");
    if ("CUSTODY_PENDING".equals(state) && !expires.isAfter(Instant.now())) {
      reason = "ONB_API_CUSTODY_RECONCILIATION_REQUIRED";
      fields.put("reviewUrl", publicUrl(ROOT + "/credential/" + row.get("credential_challenge")));
      fields.put("expiresAt",expires.toString());
      var form = Map.of("reviewUrl",fields.get("reviewUrl"),"decisionKind","ENTER_SOURCE_CREDENTIAL");
      var action = Map.of("action","WAIT_FOR_HUMAN","reasonCode",reason,"userMessage","Verifica l’esito del deposito.","human",form);
      return answer("BLOCKED",reason,fields,SourceApiNext.blocked(reason,"HUMAN_THS",List.of(action),"Verifica l’esito del deposito nella THS."));
    }
    if (!expires.isAfter(Instant.now())) return answer("BLOCKED", "SOURCE_API_CREDENTIAL_EXPIRED", fields,
        input("SOURCE_API_CREDENTIAL_EXPIRED", REGISTER_TOOL, "Apri una nuova pratica per ottenere un modulo valido."));
    fields.put("reviewUrl", publicUrl(ROOT + "/credential/" + row.get("credential_challenge")));
    fields.put("expiresAt", expires.toString());
    return answer("CUSTODY_PENDING".equals(state) ? "CREDENTIAL_REQUIRED" : state, reason, fields,
        waitStep(fields, "ENTER_SOURCE_CREDENTIAL", reason, CREDENTIAL_MESSAGE));
  }

  public Map<String,Object> plaintextRecovery(PrincipalContext p, JsonNode args) {
    if (!enabled || p == null) return Map.of();
    var reason = "ONB_API_PLAINTEXT_FORBIDDEN";
    try {
      if (!args.path("practiceRef").isTextual()) {
        var form = Map.of("reviewUrl", publicUrl(ROOT+"/credential"), "decisionKind", "ENTER_SOURCE_CREDENTIAL");
        var alternative = Map.of("action","WAIT_FOR_HUMAN","reasonCode",reason,"userMessage",CREDENTIAL_MESSAGE,"human",form);
        return Map.of("next",SourceApiNext.blocked(reason,"HUMAN_THS",List.of(alternative),CREDENTIAL_MESSAGE));
      }
      var row = owned(p, SourceApiService.commandKey(args.path("practiceRef").asText()), READ, "READ");
      require(p, REGISTRATION, "binding", (String)row.get("binding_ref"), "COMMAND");
      var fields = details(row);
      var expires = instant(row, "credential_expires_at");
      if (!expires.isAfter(Instant.now())) return Map.of();
      fields.put("reviewUrl", publicUrl(ROOT + "/credential/" + row.get("credential_challenge")));
      fields.put("expiresAt", expires.toString());
      var next = waitStep(fields, "ENTER_SOURCE_CREDENTIAL", reason, CREDENTIAL_MESSAGE);
      return Map.of("next", next, "sourceAPI", answer("CREDENTIAL_REQUIRED", reason, fields, next));
    } catch (IllegalArgumentException | DomainFailure invalid) {
      return Map.of();
    }
  }

  private Map<String,Object> observe(PrincipalContext p, Map<String,Object> row) {
    if (!"BINDING_AVAILABLE".equals(row.get("credential_state"))) return credentialView(row);
    var list = selection(id(row));
    if (list.isEmpty()) return credentialView(row);
    var fields = details(row);
    var visible = list.stream().filter(entry -> permitted(p, READ, "source", (String)entry.get("source_id"), "READ")).toList();
    if (visible.size() != list.size()) throw denied();
    if (cadence.getObject().completeBoundSelections(p, id(row))) visible = selection(id(row));
    fields.put("selectionCount", visible.size());
    fields.put("selection", visible.stream().map(entry -> Map.of("collection", entry.get("collection"),
        "sourceId", entry.get("source_id"), "state", entry.get("completed_at") == null ? "PENDING" : "COMPLETE")).toList());
    var candidate = visible.stream().filter(entry -> entry.get("completed_at") == null).findFirst();
    if (candidate.isEmpty()) {
      var reason = "SOURCE_API_SELECTION_COMPLETE";
      return answer("SELECTION_COMPLETE", reason, fields, done(reason, "Le collezioni selezionate sono state acquisite.", "SUCCEEDED"));
    }
    var entry = candidate.get();
    var source = (String)entry.get("source_id");
    fields.put("currentCollection", entry.get("collection"));
    fields.put("collection", entry.get("collection"));
    fields.put("sourceId", source);
    var cadenceView = cadence.getObject().observe(p, row, entry, fields);
    if (cadenceView.isPresent()) return cadenceView.get();
    if (entry.get("profile_id") instanceof UUID profile) {
      var pin = sources.result(sources.snapshot(profile).orElseThrow()).get("unitProfileRef");
      fields.put("unitProfileRef", pin);
      var review = reviews.readApiConversation(p, source, profile);
      if (review.isPresent() && !(Boolean.TRUE.equals(entry.get("already_bound")) && "ACTIVE".equals(review.get().get("state"))))
        return reviewView(p,fields, review.get());
      return unitRequired(row, entry, Map.of("unitProfileRef", pin, "selection", fields.get("selection"), "selectionCount", visible.size()));
    }
    var state = ((int)entry.get("ordinal")) == 0 ? "COLLECTION_SELECTED" : "NEXT_COLLECTION";
    var reason = ((int)entry.get("ordinal")) == 0 ? "SOURCE_API_COLLECTION_AVAILABLE" : "SOURCE_API_NEXT_COLLECTION";
    if (Boolean.TRUE.equals(entry.get("already_bound"))) {
      if (!reviews.mayReadApiLatest(p, source)) throw denied();
      fields.put("boundSourceId", source);
      return answer(state, reason, fields, call("source.onboarding.read", Map.of("sourceId", source, "view", "LATEST"),
          reason, "Leggi la sorgente già associata."));
    }
    var args = decode((String)entry.get("prepare_arguments"));
    fields.put("prepareArguments", args);
    var complete = new LinkedHashMap<>(args);
    complete.put("practiceRef", id(row).toString());
    complete.put("commandKey", entry.get("prepare_key").toString());
    return answer(state, reason, fields, call(SourceApiNext.PREPARE, complete, reason, "Prepara la collezione corrente."));
  }

  private Map<String,Object> reviewView(PrincipalContext p,Map<String,Object> fields, Map<String,Object> review) {
    for (var name : List.of("onboardingVersionId", "configurationHash", "analysisId", "reviewUrl", "expiresAt")) {
      if (review.get(name) != null) fields.put(name, review.get(name).toString());
    }
    fields.put("expectedVersion", review.get("lockVersion"));
    if (review.get("challengeId") != null) fields.put("reviewUrl", publicUrl(ROOT + "/review/" + review.get("challengeId")));
    return switch ((String)review.get("state")) {
      case "APPROVED" -> {
        var intent="cadence:"+fields.get("practiceRef")+":"+fields.get("onboardingVersionId")+":"+fields.get("expectedVersion");
        var initial=UUID.nameUUIDFromBytes(intent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // Follow only the retained quota replies for this exact review. UNION also fences a cyclic chain.
        var key=db.sql("""
            with recursive keys(next_key) as (
              select :key::uuid
              union
              select (c.receipt->>'commandKey')::uuid from keys k
              join ouf_onboarding.api_conversation_command c on c.command_key=k.next_key
              where c.tenant_id=:t and c.subject_id=:u and c.practice_id=:id
                and c.receipt->>'state'='QUOTA_EXCEEDED' and c.receipt->>'sourceId'=:s
                and c.receipt->>'collection'=:c and c.receipt->>'onboardingVersionId'=:v
                and c.receipt->>'expectedVersion'=:expected
            )
            select next_key from keys k where not exists (
              select 1 from ouf_onboarding.api_conversation_command used
              where used.tenant_id=:t and used.subject_id=:u and used.command_key=k.next_key)
            """).param("key",initial).param("id",UUID.fromString((String)fields.get("practiceRef")))
            .param("t",p.tenantId()).param("u",p.subjectId()).param("s",fields.get("sourceId"))
            .param("c",fields.get("collection")).param("v",fields.get("onboardingVersionId"))
            .param("expected",fields.get("expectedVersion").toString()).query(UUID.class).optional()
            .orElseThrow(()->conflict("ONB_COMMAND_KEY_CONFLICT"));
        fields.put("commandKey",key.toString());
        yield answer("CADENCE_REQUIRED", "SOURCE_API_CADENCE_REQUIRED", fields,
            input("SOURCE_API_CADENCE_REQUIRED", "source.api.cadence.set", "Ogni quanto vuoi acquisire questa collezione?"));
      }
      case "IN_REVIEW" -> Boolean.TRUE.equals(review.get("humanReviewPending"))
          ? answer("REVIEW_PENDING", "SOURCE_REVIEW", fields,
              waitStep(fields, "APPROVE_OR_REJECT", "SOURCE_REVIEW", "Esamina la proposta di attribuzione nella THS."))
          : answer("BLOCKED", "ONB_REVIEW_EXPIRED", fields, SourceApiNext.blocked("ONB_REVIEW_EXPIRED", "OPERATOR", List.of(), "La proposta richiede una nuova scheda."));
      case "REJECTED" -> answer("REJECTED", "SOURCE_REJECTED", fields, done("SOURCE_REJECTED", "La proposta è stata respinta.", "REJECTED_BY_HUMAN"));
      case "CHANGES_REQUESTED" -> fields.get("analysisId") instanceof String analysis
          ? answer("CHANGES_REQUESTED", "ANALYSIS_SUMMARY", fields, call("source.analysis.read", Map.of("analysisId", analysis, "view", "SUMMARY"),
              "ANALYSIS_SUMMARY", "Riapri la proposta con le modifiche richieste."))
          : answer("BLOCKED", "MAPPING_DECISION_REQUIRED", fields, SourceApiNext.blocked("MAPPING_DECISION_REQUIRED", "AGENT", List.of(), "Riapri la proposta di attribuzione."));
      default -> {
        var args = new LinkedHashMap<String,Object>();
        for (var name : List.of("sourceId", "onboardingVersionId", "expectedVersion", "unitProfileRef", "analysisId"))
          if (fields.containsKey(name)) args.put(name, fields.get(name));
        args.put("commandKey", UUID.nameUUIDFromBytes((fields.get("onboardingVersionId") + ":" + fields.get("expectedVersion")).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        yield answer("REVIEW_REQUIRED", "PREPARE_SOURCE_REVIEW", fields,
            call("source.onboarding.review.prepare", args, "PREPARE_SOURCE_REVIEW", "Prepara la proposta per la revisione nella THS."));
      }
    };
  }

  private Map<String,Object> unitRequired(Map<String,Object> row, Map<String,Object> entry, Map<String,Object> result) {
    var fields = details(row);
    fields.putAll(result);
    fields.put("sourceId", entry.get("source_id"));
    fields.put("collection", entry.get("collection"));
    fields.put("currentCollection", entry.get("collection"));
    var pin = ManagedReviewSnapshot.object(result.get("unitProfileRef"));
    var reason = "SOURCE_API_UNIT_REQUIRED";
    return answer("UNIT_REQUIRED", reason, fields, call(READ_TOOL, Map.of("view", "UNIT", "practiceRef", id(row).toString(),
        "profileId", pin.get("profileId"), "unitRef", SourceApiSchema.UNIT_REF), reason, "Leggi lo schema della collezione."));
  }

  Map<String,Object> control(PrincipalContext p, String operation, String scope, Map<String,Object> args) {
    var port = transport.getIfAvailable();
    if (port == null) throw unavailable("ONB_API_FETCH_UNCONFIGURED");
    try {
      port.requireTenant(p.tenantId());
      return recovery.fetch(p.tenantId(), scope, "control/" + operation, () -> port.control(operation, args));
    } catch (SourceApiFetchPort.Failure failure) {
      throw SourceApiService.failure("SOURCE_BINDING_NOT_ALLOWED".equals(failure.code()) ? HttpStatus.FORBIDDEN : HttpStatus.BAD_GATEWAY,
          failure.code(), false);
    }
  }

  Map<String,Object> owned(PrincipalContext p, UUID practice, String cap, String operation) {
    requireEnabled();
    var row = db.sql("select * from " + PRACTICE + " where practice_id=:id and tenant_id=:t and subject_id=:u")
        .param("id", practice).param("t", p.tenantId()).param("u", p.subjectId()).query().listOfRows().stream().findFirst().orElseThrow(SourceApiConversation::denied);
    require(p, cap, "binding", (String)row.get("binding_ref"), operation);
    return row;
  }

  List<Map<String,Object>> selection(UUID practice) {
    return db.sql("select *,prepare_arguments::text as prepare_args from " + SELECTION + " where practice_id=:id order by ordinal")
        .param("id", practice).query().listOfRows().stream().map(row -> {
          var safe = new LinkedHashMap<>(row);
          safe.put("prepare_arguments", safe.remove("prepare_args"));
          return (Map<String,Object>)safe;
        }).toList();
  }

  Optional<Map<String,Object>> current(UUID practice) {
    return selection(practice).stream().filter(row -> row.get("completed_at") == null).findFirst();
  }

  String publicUrl(String path) { return ThsPublicOrigin.base(publicOrigin) + path; }

  void require(PrincipalContext p, String cap, String type, String ref, String operation) {
    if (!permitted(p, cap, type, ref, operation)) throw denied();
  }

  boolean permitted(PrincipalContext p, String cap, String type, String ref, String operation) {
    if (p.actorType() != PrincipalContext.ActorType.HUMAN || !p.scopes().contains(cap)) return false;
    try {
      return policy.authorizeActive(p, new ResourceContext(type, ref, p.tenantId(), null, Map.of()), cap, operation, Instant.now()).allowed();
    } catch (IllegalStateException unavailable) {
      return false;
    }
  }

  void lock(String scope) {
    ConversationLock.acquire(db,scope);
  }

  void lockCommand(PrincipalContext p, UUID key) { lock(p.tenantId() + ":" + p.subjectId() + ":" + key); }

  private Optional<Map<String,Object>> receiptRow(PrincipalContext p, UUID key) {
    return db.sql("select practice_id,request_hash,receipt::text receipt from " + COMMAND + " where tenant_id=:t and subject_id=:u and command_key=:k")
        .param("t", p.tenantId()).param("u", p.subjectId()).param("k", key).query().listOfRows().stream().findFirst();
  }

  Optional<Map<String,Object>> replay(PrincipalContext p, UUID key, String hash) {
    return receiptRow(p,key).map(row -> {
      owned(p, (UUID)row.get("practice_id"), READ, "READ");
      if (!hash.equals(row.get("request_hash"))) throw conflict("ONB_COMMAND_KEY_CONFLICT");
      return decode((String)row.get("receipt"));
    });
  }

  Map<String,Object> record(PrincipalContext p, UUID key, String hash, UUID practice, Map<String,Object> receipt) {
    String wire = write(receipt);
    db.sql("insert into " + COMMAND + " values(:t,:u,:k,:h,:id,cast(:receipt as jsonb))")
        .param("t", p.tenantId()).param("u", p.subjectId()).param("k", key).param("h", hash).param("id", practice)
        .param("receipt", wire).update();
    return decode(wire);
  }

  String write(Object value) {
    try { return json.writeValueAsString(value); }
    catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("ONB_API_SERIALIZATION"); }
  }

  @SuppressWarnings("unchecked")
  Map<String,Object> decode(String value) {
    try { return json.readValue(value, LinkedHashMap.class); }
    catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("ONB_API_RECEIPT_INVALID"); }
  }

  boolean enabled() { return enabled; }
  void requireEnabled() { if (!enabled) throw unavailable("ONB_API_CONVERSATION_DISABLED"); }
  static UUID id(Map<String,Object> row) { return (UUID)row.get("practice_id"); }
  static Instant instant(Map<String,Object> row, String key) { return ((java.sql.Timestamp)row.get(key)).toInstant(); }
  static DomainFailure denied() { return SourceApiService.failure(HttpStatus.FORBIDDEN, "ONB_API_AUTHORIZATION_DENIED", false); }
  static DomainFailure conflict(String code) { return SourceApiService.failure(HttpStatus.CONFLICT, code, false); }
  static DomainFailure unavailable(String code) { return SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE, code, false); }
  static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid source API arguments"); }
  static String ref(Map<?,?> body, String key, String pattern) {
    if (!(body.get(key) instanceof String value) || !value.matches(pattern)) throw unavailable("SOURCE_RESPONSE_INVALID");
    return value;
  }
  static void requireVersion(Map<String,Object> row, long expected) {
    if (((Number)row.get("version")).longValue() != expected) throw conflict("SOURCE_API_PRACTICE_CHANGED");
  }
  static void requireBinding(Map<String,Object> row, String ref) {
    if (!row.get("binding_ref").equals(ref)) throw denied();
  }
  private static void checkCurrent(Map<String,Object> row, Map<String,Object> entry, String binding, String collection, String source) {
    requireBinding(row, binding);
    if (!"BINDING_AVAILABLE".equals(row.get("credential_state")) || !source.equals(entry.get("source_id"))
        || !collection.equals(entry.get("collection")) || Boolean.TRUE.equals(entry.get("already_bound")))
      throw conflict("SOURCE_API_SELECTION_CHANGED");
  }

  static void validateEndpoint(String value) {
    boolean valid = false;
    try {
      URI uri = URI.create(value);
      String host = Objects.toString(uri.getHost(), "").toLowerCase(Locale.ROOT);
      valid = value.length() <= 271 && "https".equals(uri.getScheme()) && host.length() <= 253
          && host.matches("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
          && !host.substring(host.lastIndexOf('.') + 1).matches("[0-9]+")
          && List.of(".localhost",".local",".internal",".lan",".home.arpa").stream().noneMatch(host::endsWith)
          && Set.of("", "/").contains(uri.getRawPath()) && uri.getRawUserInfo() == null && uri.getRawQuery() == null
          && uri.getRawFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535 && !uri.getRawAuthority().endsWith(":");
    } catch (IllegalArgumentException | NullPointerException ignored) {
      // Do not preserve the URI parser's exception or input.
    }
    if (!valid) throw new DomainFailure(HttpStatus.BAD_REQUEST, "SOURCE_API_ENDPOINT_INVALID", "Endpoint pubblico non valido",
        Map.of("next", input("SOURCE_API_ENDPOINT_INVALID", REGISTER_TOOL, "Indica un endpoint pubblico HTTPS senza credenziali.")));
  }

  static Map<String,Object> details(Map<String,Object> row) {
    var fields = new LinkedHashMap<String,Object>();
    fields.put("practiceRef", id(row).toString());
    fields.put("bindingRef", row.get("binding_ref"));
    fields.put("expectedVersion", row.get("version"));
    return fields;
  }

  static Map<String,Object> answer(String state, String reason, Map<String,Object> fields, Map<String,Object> next) {
    var out = new LinkedHashMap<>(fields);
    out.put("schema", SCHEMA);
    out.put("state", state);
    out.put("workflowState", state);
    if (fields.get("expiresAt") != null) out.put("observationVersion", state + ":" + fields.get("expiresAt"));
    out.put("reasonCode", reason);
    out.put("next", next);
    return out;
  }

  public static Map<String,Object> choice(String tool, Map<?,?> arguments, String reason, String message) {
    var out = new LinkedHashMap<String,Object>();
    out.put("action", "CALL_TOOL");
    out.put("tool", tool);
    if (arguments != null) out.put("arguments", arguments);
    out.put("reasonCode", reason);
    out.put("userMessage", message);
    return out;
  }

  static Map<String,Object> call(String tool, Map<?,?> arguments, String reason, String message) {
    var out = choice(tool, arguments, reason, message);
    out.put("contract", "ouf.next-step.v1");
    return out;
  }

  static Map<String,Object> input(String reason, String tool, String message) {
    return SourceApiNext.blocked(reason, "AGENT", List.of(choice(tool, null, reason, message)), message);
  }

  static Map<String,Object> waitStep(Map<String,Object> fields, String decision, String reason, String message) {
    var next = SourceApiNext.step("WAIT_FOR_HUMAN", reason, message);
    next.put("human", Map.of("reviewUrl", fields.get("reviewUrl"), "expiresAt", fields.get("expiresAt"), "decisionKind", decision));
    next.put("deadline", fields.get("expiresAt"));
    next.put("tool", "ouf.wait");
    // The MCP exchanges this authorized owner observation for its signed wait reference.
    next.put("arguments", Map.of("view", "OPEN", "practiceRef", fields.get("practiceRef")));
    return next;
  }

  static Map<String,Object> done(String reason, String message, String outcome) {
    var next = SourceApiNext.step("DONE", reason, message);
    next.put("outcome", outcome);
    return next;
  }
}
