package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import static it.comune.trieste.ouf.onboarding.application.SourceApiConversation.*;

@Service
public class SourceApiCadence {
  private static final String TABLE = "ouf_onboarding.api_conversation_cadence";
  private static final String QUOTA = "ouf_onboarding.api_conversation_quota";
  private static final String WRITE = "ouf.onboarding.configuration.write";
  private static final String REQUIRED = "SOURCE_API_TIME_ZERO_CONFIRMATION_REQUIRED";
  static final String BRIDGE_REQUIRED = "ONB_API_TIME_ZERO_PREDECESSOR_REQUIRED";
  private static final String CADENCE_TOOL = "source.api.cadence.set";
  private final SourceApiConversation conversation;
  private final SourceApiService sources;
  private final OnboardingService onboarding;
  private final ManagedOnboardingReviewService reviews;
  private final RuntimePublicationEnvelope envelopes;
  private final CanonicalHash hashes;
  private final int expectedPages;
  // Enable only once the rollback predecessor can serve the time-zero receipt in its feed.
  private final boolean publicationEnabled;

  SourceApiCadence(SourceApiConversation conversation, SourceApiService sources, OnboardingService onboarding,
      ManagedOnboardingReviewService reviews, RuntimePublicationEnvelope envelopes, CanonicalHash hashes,
      @Value("${ouf.onboarding.source-api.expected-pages-per-poll:0}") int expectedPages,
      @Value("${ouf.onboarding.source-api.time-zero-publication-enabled:false}") boolean publicationEnabled) {
    this.conversation = conversation;
    this.sources = sources;
    this.onboarding = onboarding;
    this.reviews = reviews;
    this.envelopes = envelopes;
    this.hashes = hashes;
    this.expectedPages = expectedPages;
    this.publicationEnabled = publicationEnabled;
  }

  public Map<String,Object> set(PrincipalContext p, UUID practice, String collection, String source, UUID version,
      long expectedVersion, String interval, UUID key, String correlation) {
    var row = conversation.owned(p, practice, CADENCE, "COMMAND");
    if (collection == null || source == null || interval == null || interval.length() > 64) throw invalid();
    conversation.require(p, CADENCE, "source", source, "COMMAND");
    if (!publicationEnabled) throw conflict(BRIDGE_REQUIRED);
    var poll = SourceApiReadiness.duration(interval);
    if (poll == null || poll.getNano() != 0 || poll.getSeconds() < 60 || poll.getSeconds() > 2678400)
      throw cadenceInvalid("SOURCE_API_CADENCE_INVALID");
    var hash = hashes.of(Map.of("operation", "CADENCE", "practiceRef", practice, "collection", collection,
        "sourceId", source, "onboardingVersionId", version, "expectedVersion", expectedVersion, "pollInterval", interval));
    var retained = conversation.replay(p, key, hash);
    if (retained.isPresent()) return retained.get();
    var selected = current(practice, collection, source);
    approved(p, selected, version, expectedVersion);
    if (expectedPages < 1 || expectedPages > 10000 || !p.tenantId().equals(envelopes.tenant()))
      throw unavailable("ONB_API_CADENCE_CONFIGURATION_REQUIRED");
    String binding = (String)row.get("binding_ref");
    var evidence = sources.snapshot((UUID)selected.get("profile_id")).orElseThrow();
    var fresh = sources.readSchema(p.tenantId(), binding, collection, correlation);
    if (!Objects.equals(evidence.get("schema_version"), fresh.entry().schemaVersion())
        || !Objects.equals(evidence.get("fields_sha256"), fresh.entry().fieldsSha256())
        || !Objects.equals(evidence.get("epoch"), fresh.entry().epoch()))
      throw conflict("SCHEMA_CHANGED");
    var retention = SourceApiReadiness.duration(fresh.entry().retention());
    if (retention == null || retention.compareTo(poll.multipliedBy(3)) < 0)
      throw cadenceInvalid("ONB_API_RETENTION_TOO_SHORT");
    var windows = windows(conversation.control(p, "quota", binding, Map.of("bindingRef", binding, "collection", collection)));
    return conversation.tx.execute(status -> {
      conversation.lockCommand(p, key);
      conversation.lock("practice:" + practice);
      var active = conversation.owned(p, practice, CADENCE, "COMMAND");
      conversation.require(p, CADENCE, "source", source, "COMMAND");
      var winner = conversation.replay(p, key, hash);
      if (winner.isPresent()) return winner.get();
      var current = current(practice, collection, source);
      var review = approved(p, current, version, expectedVersion);
      if (find(practice, collection).isPresent()) throw conflict("ONB_API_CADENCE_ALREADY_SET");
      var fields = details(active);
      fields.put("sourceId", source);
      fields.put("collection", collection);
      fields.put("onboardingVersionId", version.toString());
      fields.put("expectedVersion", expectedVersion);
      for (var window : windows) conversation.lock("quota:" + window.ref());
      var proposal = new LinkedHashMap<Window,BigDecimal>();
      long minimum = 60;
      boolean feasible = true;
      Map<String,Object> quota = null;
      for (var window : windows) {
        var used = committed(window, null);
        var demand = calls(window.seconds(), poll.getSeconds(), expectedPages);
        var limit = BigDecimal.valueOf(window.maximum());
        long minimumForWindow = expectedPages > window.maximum() ? 0 : minimumInterval(window.seconds(), limit.subtract(used), expectedPages);
        feasible &= minimumForWindow > 0;
        minimum = Math.max(minimum, minimumForWindow);
        var load = used.add(demand);
        if (quota == null && (load.compareTo(limit) > 0 || expectedPages > window.maximum())) {
          quota = new LinkedHashMap<>();
          quota.put("limit", window.maximum());
          quota.put("estimatedLoad", load.stripTrailingZeros());
        }
        proposal.put(window, demand);
      }
      if (quota != null) {
        if (feasible && minimum <= 2678400 && retention.compareTo(Duration.ofSeconds(minimum * 3)) >= 0)
          quota.put("minimumPollInterval", Duration.ofSeconds(minimum).toString());
        fields.put("quota", quota);
        fields.put("commandKey", UUID.randomUUID().toString());
        var reason = "SOURCE_API_QUOTA_EXCEEDED";
        return conversation.record(p, key, hash, practice, answer("QUOTA_EXCEEDED", reason, fields,
            input(reason, CADENCE_TOOL, "La cadenza supera la quota condivisa. Scegli un intervallo sostenibile.")));
      }
      var publication = UUID.randomUUID();
      var publicationTime = Instant.now();
      var bundle = onboarding.cadencedPublication(onboarding.version(source, version), poll.getSeconds(), publicationTime);
      var ref = publicationRef(bundle);
      var canonicalType = canonicalType(bundle);
      conversation.db.sql("""
          insert into ouf_onboarding.api_conversation_cadence
            (practice_id,collection,source_id,version_id,publication_id,publication_ref,publication_time,canonical_type,configuration_hash,
             lock_version,poll_seconds,pages_per_poll,expires_at)
          values(:id,:c,:s,:v,:pub,:ref,:time,:type,:h,:lock,:poll,:pages,clock_timestamp()+interval '1 hour')
          """).param("id", practice).param("c", collection).param("s", source).param("v", version).param("pub", publication)
          .param("ref", ref).param("time",publicationTime.toString()).param("type", canonicalType).param("h", review.get("configurationHash")).param("lock", expectedVersion)
          .param("poll", poll.getSeconds()).param("pages", expectedPages).update();
      proposal.forEach((window, demand) -> conversation.db.sql("insert into " + QUOTA + " values(:t,:r,:w,:pub,:demand)")
          .param("t", p.tenantId()).param("r", window.ref()).param("w", window.seconds()).param("pub", publication)
          .param("demand", demand).update());
      return conversation.record(p, key, hash, practice, waiting(fields, find(practice, collection).orElseThrow()));
    });
  }

  private Map<String,Object> approved(PrincipalContext p, Map<String,Object> selection, UUID version, long expected) {
    if (!(selection.get("profile_id") instanceof UUID profile)) throw conflict("ONB_UNIT_SELECTION_CHANGED");
    var review = reviews.readApiConversation(p, (String)selection.get("source_id"), profile)
        .orElseThrow(() -> conflict("ONB_REVIEW_APPROVAL_REQUIRED"));
    if (!"APPROVED".equals(review.get("state")) || !"CONFIRMED".equals(review.get("challengeStatus"))
        || !version.equals(review.get("onboardingVersionId")) || ((Number)review.get("lockVersion")).longValue() != expected)
      throw conflict("ONB_REVIEW_STALE_CARD");
    return review;
  }

  private Map<String,Object> current(UUID practice, String collection, String source) {
    var current = conversation.current(practice).orElseThrow(() -> conflict("SOURCE_API_SELECTION_CHANGED"));
    if (!collection.equals(current.get("collection")) || !source.equals(current.get("source_id")))
      throw conflict("SOURCE_API_SELECTION_CHANGED");
    return current;
  }

  private record Window(String ref, long seconds, long maximum) {}

  private static List<Window> windows(Map<String,Object> result) {
    if (!(result.get("windows") instanceof List<?> list) || list.isEmpty() || list.size() > 16)
      throw unavailable("ONB_API_QUOTA_EVIDENCE_REQUIRED");
    var windows = new TreeMap<String,Window>();
    for (var raw : list) {
      var value = ManagedReviewSnapshot.object(raw);
      var ref = ref(value, "limitRef", "[A-Za-z0-9_.:-]{1,256}");
      if (!(value.get("windowSeconds") instanceof Number seconds) || !(value.get("maxRequests") instanceof Number maximum)
          || seconds.doubleValue() != seconds.longValue() || seconds.longValue() < 1 || seconds.longValue() > 2678400
          || maximum.doubleValue() != maximum.longValue() || maximum.longValue() < 1 || maximum.longValue() > Integer.MAX_VALUE)
        throw unavailable("ONB_API_QUOTA_EVIDENCE_REQUIRED");
      var window = new Window(ref, seconds.longValue(), maximum.longValue());
      if (windows.putIfAbsent(ref + "/" + window.seconds(), window) != null) throw unavailable("ONB_API_QUOTA_EVIDENCE_REQUIRED");
    }
    return List.copyOf(windows.values());
  }

  /** Expected requests per quota window. Gateway still enforces the instantaneous request limit. */
  static BigDecimal calls(long windowSeconds, long intervalSeconds, int pages) {
    return BigDecimal.valueOf(windowSeconds * pages).divide(BigDecimal.valueOf(intervalSeconds),9,RoundingMode.CEILING);
  }

  static long minimumInterval(long windowSeconds, BigDecimal remaining, int pages) {
    if (remaining.signum() <= 0) return 0;
    var interval = BigDecimal.valueOf(windowSeconds * pages).divide(remaining,0,RoundingMode.CEILING);
    if (interval.compareTo(BigDecimal.valueOf(2678400)) > 0) return 0;
    return Math.max(60, interval.longValueExact());
  }

  private BigDecimal committed(Window window, UUID excludedPublication) {
    return conversation.db.sql("""
        select coalesce(sum(q.requests),0) from ouf_onboarding.api_conversation_quota q
        join ouf_onboarding.api_conversation_cadence c using(publication_id)
        where q.limit_ref=:ref and q.window_seconds=:w
          and c.publication_id is distinct from :excluded
          and ((c.decision is null and c.expires_at>clock_timestamp()) or
            (c.decision='CONFIRMED' and (coalesce(c.quota_expires_at,c.expires_at)>clock_timestamp()
              or exists(select 1 from ouf_onboarding.published_configuration pub where pub.publication_id=c.publication_id))))
        """).param("ref", window.ref()).param("w", window.seconds())
        .param("excluded", excludedPublication, java.sql.Types.OTHER).query(BigDecimal.class).single();
  }

  // Count candidates before testing the pins. An ambiguous history must never auto-complete a selection.
  private static final String BOUND = """
      with candidates as (
        select c.*,s.practice_id as resumed,s.profile_id,pub.active as published,
          (select install_state from ouf_onboarding.row_install_status i where i.publication_id=c.publication_id) install_state,
          count(*) over (partition by s.practice_id,s.collection) as matches,
          (origin.profile_id=s.profile_id and (not origin.already_bound or exists(
             select from ouf_onboarding.row_install_intent i where i.publication_id=c.publication_id)) and (pub.active and v.state='ACTIVE' or exists(
             select from ouf_onboarding.row_install_pending i where i.publication_id=pub.publication_id))
           and c.version_id=pub.onboarding_version_id and c.configuration_hash=v.configuration_hash
           and pub.bundle->>'createdFromOnboardingVersion'=c.version_id::text
           and pub.bundle->>'configurationHash'=c.configuration_hash and pub.bundle->>'bindingRef'=owner.binding_ref
           and pub.bundle#>>'{extractionProfile,selection,collection}'=c.collection
           and pub.bundle#>>'{extractionProfile,selection,apiProfileId}'=s.profile_id::text
           and pub.bundle#>>'{extractionProfile,selection,unitProfileRef,profileId}'=s.profile_id::text
           and pub.bundle#>>'{extractionProfile,selection,unitProfileRef,unitRef}'='collection:0'
           and pub.bundle#>>'{extractionProfile,selection,unitProfileRef,profileVersion}'=u.profile_version::text
           and pub.bundle#>>'{extractionProfile,selection,unitProfileRef,schemaHash}'=u.schema_hash
           and pub.bundle->>'checksum'=pub.checksum
           and c.publication_ref=(pub.bundle->>'bundleId')||':'||(pub.bundle->>'bundleVersion')||':'||pub.checksum) as matched
        from ouf_onboarding.api_conversation_selection s
        join ouf_onboarding.api_conversation current_owner on current_owner.practice_id=s.practice_id
        join ouf_onboarding.api_conversation owner on owner.binding_ref=current_owner.binding_ref
          and owner.tenant_id=current_owner.tenant_id and owner.subject_id=current_owner.subject_id
        join ouf_onboarding.api_conversation_cadence c on c.practice_id=owner.practice_id
          and c.source_id=s.source_id and c.collection=s.collection
        join ouf_onboarding.api_conversation_selection origin on origin.practice_id=c.practice_id
          and origin.collection=c.collection and origin.source_id=c.source_id
        left join ouf_onboarding.api_unit_snapshot u on u.profile_id=s.profile_id and u.status='READY'
          and u.tenant_id=owner.tenant_id and u.binding_ref=owner.binding_ref and u.source_id=s.source_id
          and u.collection=s.collection
        join ouf_onboarding.published_configuration pub on pub.publication_id=c.publication_id and pub.source_id=c.source_id
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=c.version_id and v.source_id=c.source_id
        where s.practice_id=:id and s.already_bound and s.profile_id is not null and s.completed_at is null
          and not exists(select from ouf_onboarding.row_install_intent h
            where h.publication_id=pub.publication_id and (h.closed_at is not null or h.installed_at is not null and not pub.active))
          and not exists(select from ouf_onboarding.onboarding_version newer
            join ouf_onboarding.managed_onboarding_review mr on mr.onboarding_version_id=newer.onboarding_version_id
            where newer.source_id=s.source_id and newer.version>v.version and newer.state in ('IN_REVIEW','APPROVED')
              and mr.tenant_id=:t and mr.subject_id=:u and newer.configuration#>>'{rowModel,practiceRef}'=s.practice_id::text
              and newer.configuration#>>'{rowModel,model,source,mode}'='SCHEMA')
          and owner.tenant_id=:t and owner.subject_id=:u and c.decision='CONFIRMED' and c.receipt_id is not null
      )
      """;

  Optional<Map<String,Object>> observe(PrincipalContext p, Map<String,Object> practice, Map<String,Object> entry, Map<String,Object> fields) {
    var own = find(id(practice), (String)entry.get("collection"));
    if (own.isPresent() || !Boolean.TRUE.equals(entry.get("already_bound")) || entry.get("profile_id") == null)
      return own.map(row -> waiting(fields, row));
    var matches = conversation.db.sql(BOUND + """
        select * from candidates where source_id=:s and collection=:c and profile_id=:profile limit 2
        """).param("id",id(practice)).param("t",p.tenantId()).param("u",p.subjectId())
        .param("s",entry.get("source_id")).param("c",entry.get("collection")).param("profile",entry.get("profile_id"))
        .query().listOfRows();
    if (matches.size()>1 || !matches.isEmpty() && !Boolean.TRUE.equals(matches.getFirst().get("matched")))
      throw conflict("SOURCE_API_SELECTION_CHANGED");
    return matches.stream().findFirst().map(row -> waiting(fields, row));
  }

  boolean completeBoundSelections(PrincipalContext p, UUID practice) {
    return conversation.db.sql(BOUND + """
        update ouf_onboarding.api_conversation_selection s set completed_at=clock_timestamp()
        where s.practice_id=:id and s.already_bound and s.completed_at is null
          and not exists(select from ouf_onboarding.api_conversation_cadence own
            where own.practice_id=s.practice_id and own.collection=s.collection)
          and exists (
          select 1 from candidates c where c.resumed=s.practice_id and c.source_id=s.source_id
            and c.collection=s.collection and c.profile_id=s.profile_id and c.matches=1 and c.matched
            and c.run_id is not null and c.confirmed_position_ref is not null)
        """).param("id",practice).param("t",p.tenantId()).param("u",p.subjectId()).update() > 0;
  }

  Map<String,Object> waiting(Map<String,Object> original, Map<String,Object> row) {
    var fields = new LinkedHashMap<>(original);
    var publication = (UUID)row.get("publication_id");
    fields.put("publicationId", publication.toString());
    fields.put("publicationRef", row.get("publication_ref"));
    fields.put("canonicalType", row.get("canonical_type"));
    if (row.get("install_state") instanceof String state) {
      String message=RowPeriodicInstall.message(state);
      if (RowPeriodicInstall.stopped(state))
        return answer("BLOCKED","SOURCE_API_INSTALL_"+state,fields,
            SourceApiNext.blocked("SOURCE_API_INSTALL_"+state,"OPERATOR",List.of(),message));
      var reason="SOURCE_API_INSTALL_PENDING";
      var deadline=instant(row,"decided_at").plus(Duration.ofHours(24)).toString();
      var next=SourceApiNext.poll(READ_TOOL,Map.of("view","OPEN","practiceRef",fields.get("practiceRef")),
          reason,deadline,5);
      next.put("terminalStates",List.of("TIME_ZERO_RUNNING","TIME_ZERO_COMPLETE","BLOCKED"));
      next.put("userMessage",message);
      return answer("INSTALL_PENDING",reason,fields,next);
    }
    if (Boolean.TRUE.equals(row.get("published"))) {
      var reason = "SOURCE_API_TIME_ZERO_RUNNING";
      var args = new LinkedHashMap<String,Object>();
      for (var key : List.of("sourceId", "publicationId", "publicationRef", "practiceRef", "canonicalType")) args.put(key, fields.get(key));
      if (row.get("run_id") instanceof UUID run) {
        fields.put("runId", run.toString());
        args.put("runId", run.toString());
      }
      var deadline = instant(row, "decided_at").plus(Duration.ofHours(24)).toString();
      fields.put("deadline", deadline);
      fields.put("pollAfterSeconds", 5);
      var next = SourceApiNext.poll("ouf.ingestion.status", args, reason, deadline, 5);
      next.put("terminalStates", List.of("TIME_ZERO_COMPLETE", "FAILED", "BLOCKED", "ABORTED", "SCHEMA_CHANGED", "POSITION_LOST"));
      return answer("TIME_ZERO_RUNNING", reason, fields, next);
    }
    var expires = instant(row, "expires_at");
    if (!publicationEnabled && !"DEFERRED".equals(row.get("decision")))
      return answer("BLOCKED", BRIDGE_REQUIRED, fields,
          SourceApiNext.blocked(BRIDGE_REQUIRED, "OPERATOR", List.of(), "Il feed compatibile con la conferma deve essere disponibile anche al ritorno."));
    if ("CONFIRMED".equals(row.get("decision"))) {
      var reason = "SOURCE_API_TIME_ZERO_ACTIVATION_PENDING";
      fields.put("reviewUrl", conversation.publicUrl(ROOT + "/time-zero/" + publication));
      var waitUntil = instant(row, "decided_at").plus(Duration.ofHours(24));
      fields.put("expiresAt", waitUntil.toString());
      if (waitUntil.isAfter(Instant.now())) {
        // Bound MCP observation of the retained decision separately from the original form expiry.
        return answer("TIME_ZERO_CONFIRMATION_REQUIRED", reason, fields,
            waitStep(fields, "CONFIRM_SOURCE_TIME_ZERO", reason, "Riprendi l’avvio dalla THS."));
      }
      var form = Map.of("reviewUrl", fields.get("reviewUrl"), "decisionKind", "CONFIRM_SOURCE_TIME_ZERO");
      var action = Map.of("action", "WAIT_FOR_HUMAN", "reasonCode", reason,
          "userMessage", "Riprendi l’avvio dalla THS.", "human", form);
      return answer("BLOCKED", reason, fields, SourceApiNext.blocked(reason, "HUMAN_THS", List.of(action), "La conferma è registrata."));
    }
    if ("DEFERRED".equals(row.get("decision")) || !expires.isAfter(Instant.now())) {
      var reason = "DEFERRED".equals(row.get("decision")) ? "SOURCE_API_TIME_ZERO_DEFERRED" : "SOURCE_API_TIME_ZERO_EXPIRED";
      return answer("BLOCKED", reason, fields, SourceApiNext.blocked(reason, "HUMAN_THS", List.of(), "La prima acquisizione resta in attesa."));
    }
    fields.put("reviewUrl", conversation.publicUrl(ROOT + "/time-zero/" + publication));
    fields.put("expiresAt", expires.toString());
    return answer("TIME_ZERO_CONFIRMATION_REQUIRED", REQUIRED, fields,
        waitStep(fields, "CONFIRM_SOURCE_TIME_ZERO", REQUIRED, "Avviare ora la prima acquisizione?"));
  }

  public Map<String,Object> card(PrincipalContext p, UUID publication) {
    var row = ownedPublication(p, publication);
    var card = new LinkedHashMap<String,Object>();
    card.put("collection", row.get("collection"));
    card.put("publicationRef", row.get("publication_ref"));
    card.put("pollInterval", Duration.ofSeconds(((Number)row.get("poll_seconds")).longValue()).toString());
    card.put("expiresAt", instant(row, "expires_at").toString());
    if (row.get("decision") != null) card.put("decision", row.get("decision"));
    if (row.get("install_state") instanceof String state) {
      card.put("installMessage",RowPeriodicInstall.message(state));
      card.put("installStopped",RowPeriodicInstall.stopped(state));
    }
    card.put("published", row.get("published"));
    card.put("publicationEnabled", publicationEnabled);
    return card;
  }

  public record TimeZero(UUID challenge, String hash, long lockVersion, boolean activate) {}

  public TimeZero decide(PrincipalContext p, UUID publication, String publicationRef, boolean confirm) {
    var row = ownedPublication(p, publication);
    if (!Objects.equals(publicationRef, row.get("publication_ref"))) throw conflict("ONB_REVIEW_STALE_CARD");
    if (confirm && row.get("install_state")!=null) return new TimeZero(null,null,0,false);
    if (confirm && !Boolean.TRUE.equals(row.get("published")) && !publicationEnabled) throw conflict(BRIDGE_REQUIRED);
    var limits = confirm && !Boolean.TRUE.equals(row.get("published"))
        ? windows(conversation.control(p, "quota", (String)row.get("binding_ref"),
            Map.of("bindingRef", row.get("binding_ref"), "collection", row.get("collection"))))
        : List.<Window>of();
    return conversation.tx.execute(status -> {
      conversation.lock("practice:" + id(row));
      var active = ownedPublication(p, publication);
      String outcome = confirm ? "CONFIRMED" : "DEFERRED";
      if (!Objects.equals(publicationRef, active.get("publication_ref"))) throw conflict("ONB_REVIEW_STALE_CARD");
      if (active.get("decision") != null && !outcome.equals(active.get("decision"))) throw conflict("SOURCE_API_TIME_ZERO_DECISION_CONFLICT");
      if (active.get("install_state")!=null || Boolean.TRUE.equals(active.get("published")) || "DEFERRED".equals(active.get("decision")))
        return new TimeZero(null, null, 0, false);
      var reservedLimits = conversation.db.sql("select distinct limit_ref from " + QUOTA + " where publication_id=:pub order by limit_ref")
          .param("pub", publication).query(String.class).list();
      for (var limit : reservedLimits) conversation.lock("quota:" + limit);
      if (active.get("decision") == null && !instant(active, "expires_at").isAfter(Instant.now()))
        throw conflict("SOURCE_API_TIME_ZERO_EXPIRED");
      var entry = current(id(active), (String)active.get("collection"), (String)active.get("source_id"));
      long lock = ((Number)active.get("lock_version")).longValue();
      var accepted = approved(p, entry, (UUID)active.get("version_id"), lock);
      if (!Objects.equals(active.get("configuration_hash"), accepted.get("configurationHash"))) throw conflict("ONB_REVIEW_STALE_CARD");
      if (confirm) reserveActivation(publication, limits);
      if (active.get("decision") == null) {
        int changed = conversation.db.sql("update " + TABLE
            + " set decision=:d,receipt_id=:r,decided_at=clock_timestamp(),decided_by=:u"
            + " where publication_id=:p and decision is null and expires_at>clock_timestamp()")
            .param("d", outcome).param("r", UUID.randomUUID()).param("u", p.subjectId()).param("p", publication).update();
        if (changed != 1) throw conflict("SOURCE_API_TIME_ZERO_EXPIRED");
      }
      return new TimeZero((UUID)accepted.get("challengeId"), (String)accepted.get("configurationHash"), lock, confirm);
    });
  }

  private void reserveActivation(UUID publication, List<Window> limits) {
    var demands = conversation.db.sql("select limit_ref,window_seconds,requests from " + QUOTA + " where publication_id=:pub")
        .param("pub",publication).query().listOfRows();
    if (limits.size() != demands.size()) throw conflict("ONB_API_QUOTA_EVIDENCE_REQUIRED");
    int pages = conversation.db.sql("select pages_per_poll from " + TABLE + " where publication_id=:pub")
        .param("pub",publication).query(Integer.class).single();
    for (var limit : limits) {
      var demand = demands.stream().filter(q -> limit.ref().equals(q.get("limit_ref"))
          && limit.seconds() == ((Number)q.get("window_seconds")).longValue()).findFirst()
          .map(q -> (BigDecimal)q.get("requests")).orElseThrow(() -> conflict("ONB_API_QUOTA_EVIDENCE_REQUIRED"));
      var load = committed(limit, publication).add(demand);
      if (pages > limit.maximum() || load.compareTo(BigDecimal.valueOf(limit.maximum())) > 0)
        throw conflict("SOURCE_API_QUOTA_EXCEEDED");
    }
    conversation.db.sql("update " + TABLE + " set quota_expires_at=clock_timestamp()+interval '2 minutes' where publication_id=:pub")
        .param("pub",publication).update();
  }

  public record RunReceipt(UUID publicationId, String publicationRef, UUID receiptId, UUID runId,
      String confirmedCheckpointRef, boolean positionConfirmed, boolean udpHandoffConfirmed) {}

  public Map<String,Object> observeRun(String tenant, String source, RunReceipt proof) {
    return observeRun(tenant,source,proof,()->{ throw denied(); });
  }

  static void firstRun(RunReceipt proof,com.fasterxml.jackson.databind.JsonNode request) {
    String prefix="api-position:"+request.required("scopeId").textValue()+"/";
    if (!proof.positionConfirmed() || !proof.udpHandoffConfirmed() || proof.confirmedCheckpointRef()==null
        || !proof.confirmedCheckpointRef().startsWith(prefix)
        || !proof.confirmedCheckpointRef().substring(prefix.length()).matches("[1-9][0-9]*")
        || !proof.publicationId().toString().equals(request.path("publicationId").textValue())
        || !proof.publicationRef().equals(request.at("/lot/scope/bundleRef").textValue())
        || !proof.receiptId().toString().equals(request.path("receiptId").textValue())
        || request.path("snapshotGeneration").longValue()!=1
        || !proof.runId().toString().equals(request.at("/lot/ingestionRunId").textValue()))
      throw conflict("SOURCE_API_TIME_ZERO_RECEIPT_CONFLICT");
  }

  public Map<String,Object> observeRun(String tenant,String source,RunReceipt proof,Runnable verifyPeriodic) {
    conversation.requireEnabled();
    if (proof == null || proof.publicationId() == null || proof.runId() == null || proof.receiptId() == null
        || proof.positionConfirmed() != proof.udpHandoffConfirmed()
        || (proof.positionConfirmed() && (proof.confirmedCheckpointRef() == null
        || !proof.confirmedCheckpointRef().matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,255}")))) throw invalid();
    return conversation.tx.execute(status -> {
      var row = byPublication(proof.publicationId()).orElseThrow(SourceApiConversation::denied);
      conversation.lock("practice:" + id(row));
      var current = byPublication(proof.publicationId()).orElseThrow(SourceApiConversation::denied);
      if (!tenant.equals(current.get("tenant_id")) || !source.equals(current.get("source_id"))
          || !Boolean.TRUE.equals(current.get("published")) || !"CONFIRMED".equals(current.get("decision"))
          || !Objects.equals(proof.publicationRef(), current.get("publication_ref"))
          || !proof.receiptId().equals(current.get("receipt_id"))) throw denied();
      boolean periodic=conversation.db.sql("select exists(select from ouf_onboarding.row_periodic_preflight where publication_id=:p)")
          .param("p",proof.publicationId()).query(Boolean.class).single();
      if (periodic) verifyPeriodic.run();
      if (current.get("run_id") != null && !proof.runId().equals(current.get("run_id"))
          || proof.positionConfirmed() && current.get("confirmed_position_ref") != null
          && !proof.confirmedCheckpointRef().equals(current.get("confirmed_position_ref")))
        throw conflict("SOURCE_API_TIME_ZERO_RECEIPT_CONFLICT");
      // Start and confirmation are separate legacy deliveries. A delayed start keeps its original ACK.
      var ack=Map.<String,Object>of("runId",proof.runId().toString(),"publicationId",proof.publicationId().toString(),
          "positionConfirmed",proof.positionConfirmed());
      if (!periodic && proof.runId().equals(current.get("run_id"))
          && (!proof.positionConfirmed() || current.get("confirmed_position_ref")!=null)) return ack;
      if (periodic) {
        var first=conversation.db.sql("""
            select s.request_body from ouf_onboarding.row_periodic_slot s
            join ouf_onboarding.row_periodic_projection p using(request_hash)
            where s.publication_id=:p and s.generation=1 and s.run_id=:run and s.tenant_id=:t and s.source_id=:s
            """).param("p",proof.publicationId()).param("run",proof.runId()).param("t",tenant).param("s",source)
            .query(String.class).optional().orElseThrow(()->conflict("SOURCE_API_TIME_ZERO_RECEIPT_CONFLICT"));
        var request=RowJson.parse(first.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        firstRun(proof,request);
        if (!proof.runId().equals(current.get("run_id"))) throw conflict("SOURCE_API_TIME_ZERO_RECEIPT_CONFLICT");
        if (current.get("confirmed_position_ref")!=null) return ack;
        conversation.db.sql("select source_id from ouf_onboarding.source where source_id=:s for update")
            .param("s",source).query(String.class).single();
        if (RowPeriodicEvidence.outcome(conversation.db,request.required("lot")).isEmpty())
          throw unavailable("ROW_OUTCOME_PENDING");
      }
      conversation.db.sql("update " + TABLE + " set run_id=:run,confirmed_position_ref=coalesce(confirmed_position_ref,:position) where publication_id=:pub")
          .param("run", proof.runId()).param("position", proof.positionConfirmed() ? proof.confirmedCheckpointRef() : null)
          .param("pub", proof.publicationId()).update();
      if (proof.positionConfirmed()) conversation.db.sql("""
          update ouf_onboarding.api_conversation_selection set completed_at=clock_timestamp()
          where practice_id=:id and collection=:c and completed_at is null
          """).param("id", id(current)).param("c", current.get("collection")).update();
      return ack;
    });
  }

  private Map<String,Object> ownedPublication(PrincipalContext p, UUID publication) {
    var row = byPublication(publication).orElseThrow(SourceApiConversation::denied);
    conversation.owned(p, id(row), READ, "READ");
    conversation.require(p, WRITE, "source", (String)row.get("source_id"), "COMMAND");
    return row;
  }

  private Optional<Map<String,Object>> byPublication(UUID publication) {
    return conversation.db.sql("select c.*,p.tenant_id,p.binding_ref," + published() + " from " + TABLE + " c "
        + "join ouf_onboarding.api_conversation p using(practice_id) where c.publication_id=:pub")
        .param("pub", publication).query().listOfRows().stream().findFirst();
  }

  private Optional<Map<String,Object>> find(UUID practice, String collection) {
    return conversation.db.sql("select c.*," + published() + " from " + TABLE + " c where practice_id=:id and collection=:c")
        .param("id", practice).param("c", collection).query().listOfRows().stream().findFirst();
  }

  private static String published() {
    return """
        exists(select from ouf_onboarding.published_configuration p where p.publication_id=c.publication_id
          and p.active) as published,
        (select install_state from ouf_onboarding.row_install_status i where i.publication_id=c.publication_id) install_state
        """;
  }

  static String publicationRef(Map<String,Object> bundle) {
    return bundle.get("bundleId") + ":" + bundle.get("bundleVersion") + ":" + bundle.get("checksum");
  }

  @SuppressWarnings("unchecked")
  private static String canonicalType(Map<String,Object> bundle) {
    if (!(bundle.get("objectTypes") instanceof List<?> list) || list.size() != 1) throw conflict("ONB_API_CANONICAL_TYPE_REQUIRED");
    var type = (Map<String,Object>)ManagedReviewSnapshot.object(list.getFirst());
    return ref(type, "typeCode", "[A-Za-z0-9_.:-]{1,160}");
  }

  private static DomainFailure cadenceInvalid(String reason) {
    return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY, reason, reason,
        Map.of("next", input(reason, CADENCE_TOOL, "Scegli una cadenza compatibile con la retention della collezione.")));
  }
}
