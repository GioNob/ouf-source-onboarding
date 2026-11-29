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
  private static final String CADENCE_TOOL = "source.api.cadence.set";
  private final SourceApiConversation conversation;
  private final SourceApiService sources;
  private final OnboardingService onboarding;
  private final ManagedOnboardingReviewService reviews;
  private final RuntimePublicationEnvelope envelopes;
  private final CanonicalHash hashes;
  private final int expectedPages;

  SourceApiCadence(SourceApiConversation conversation, SourceApiService sources, OnboardingService onboarding,
      ManagedOnboardingReviewService reviews, RuntimePublicationEnvelope envelopes, CanonicalHash hashes,
      @Value("${ouf.onboarding.source-api.expected-pages-per-poll:0}") int expectedPages) {
    this.conversation = conversation;
    this.sources = sources;
    this.onboarding = onboarding;
    this.reviews = reviews;
    this.envelopes = envelopes;
    this.hashes = hashes;
    this.expectedPages = expectedPages;
  }

  public Map<String,Object> set(PrincipalContext p, UUID practice, String collection, String source, UUID version,
      long expectedVersion, String interval, UUID key, String correlation) {
    var row = conversation.owned(p, practice, CADENCE, "COMMAND");
    if (collection == null || source == null || interval == null || interval.length() > 64) throw invalid();
    conversation.require(p, CADENCE, "source", source, "COMMAND");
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
        var used = committed(window);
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

  private BigDecimal committed(Window window) {
    return conversation.db.sql("""
        select coalesce(sum(q.requests),0) from ouf_onboarding.api_conversation_quota q
        join ouf_onboarding.api_conversation_cadence c using(publication_id)
        where q.limit_ref=:ref and q.window_seconds=:w
          and (c.decision='CONFIRMED' or (c.decision is null and c.expires_at>clock_timestamp()))
        """).param("ref", window.ref()).param("w", window.seconds()).query(BigDecimal.class).single();
  }

  Optional<Map<String,Object>> observe(PrincipalContext p, Map<String,Object> practice, Map<String,Object> entry, Map<String,Object> fields) {
    return find(id(practice), (String)entry.get("collection")).map(row -> waiting(fields, row));
  }

  private Map<String,Object> waiting(Map<String,Object> original, Map<String,Object> row) {
    var fields = new LinkedHashMap<>(original);
    var publication = (UUID)row.get("publication_id");
    fields.put("publicationId", publication.toString());
    fields.put("publicationRef", row.get("publication_ref"));
    fields.put("canonicalType", row.get("canonical_type"));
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
    card.put("published", row.get("published"));
    return card;
  }

  public record TimeZero(UUID challenge, String hash, long lockVersion, boolean activate) {}

  public TimeZero decide(PrincipalContext p, UUID publication, String publicationRef, boolean confirm) {
    var row = ownedPublication(p, publication);
    return conversation.tx.execute(status -> {
      conversation.lock("practice:" + id(row));
      var active = ownedPublication(p, publication);
      String outcome = confirm ? "CONFIRMED" : "DEFERRED";
      if (!Objects.equals(publicationRef, active.get("publication_ref"))) throw conflict("ONB_REVIEW_STALE_CARD");
      if (active.get("decision") != null && !outcome.equals(active.get("decision"))) throw conflict("SOURCE_API_TIME_ZERO_DECISION_CONFLICT");
      if (Boolean.TRUE.equals(active.get("published")) || "DEFERRED".equals(active.get("decision")))
        return new TimeZero(null, null, 0, false);
      var limits = conversation.db.sql("select distinct limit_ref from " + QUOTA + " where publication_id=:pub order by limit_ref")
          .param("pub", publication).query(String.class).list();
      for (var limit : limits) conversation.lock("quota:" + limit);
      if (!instant(active, "expires_at").isAfter(Instant.now())) throw conflict("SOURCE_API_TIME_ZERO_EXPIRED");
      var entry = current(id(active), (String)active.get("collection"), (String)active.get("source_id"));
      long lock = ((Number)active.get("lock_version")).longValue();
      var accepted = approved(p, entry, (UUID)active.get("version_id"), lock);
      if (!Objects.equals(active.get("configuration_hash"), accepted.get("configurationHash"))) throw conflict("ONB_REVIEW_STALE_CARD");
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

  public record RunReceipt(UUID publicationId, String publicationRef, UUID receiptId, UUID runId,
      String confirmedCheckpointRef, boolean positionConfirmed, boolean udpHandoffConfirmed) {}

  public Map<String,Object> observeRun(String tenant, String source, RunReceipt proof) {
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
      if (current.get("run_id") != null && !proof.runId().equals(current.get("run_id"))
          || proof.positionConfirmed() && current.get("confirmed_position_ref") != null
          && !proof.confirmedCheckpointRef().equals(current.get("confirmed_position_ref")))
        throw conflict("SOURCE_API_TIME_ZERO_RECEIPT_CONFLICT");
      conversation.db.sql("update " + TABLE + " set run_id=:run,confirmed_position_ref=coalesce(confirmed_position_ref,:position) where publication_id=:pub")
          .param("run", proof.runId()).param("position", proof.positionConfirmed() ? proof.confirmedCheckpointRef() : null)
          .param("pub", proof.publicationId()).update();
      if (proof.positionConfirmed()) conversation.db.sql("""
          update ouf_onboarding.api_conversation_selection set completed_at=clock_timestamp()
          where practice_id=:id and collection=:c and completed_at is null
          """).param("id", id(current)).param("c", current.get("collection")).update();
      return Map.of("runId", proof.runId().toString(), "publicationId", proof.publicationId().toString(),
          "positionConfirmed", proof.positionConfirmed() || current.get("confirmed_position_ref") != null);
    });
  }

  private Map<String,Object> ownedPublication(PrincipalContext p, UUID publication) {
    var row = byPublication(publication).orElseThrow(SourceApiConversation::denied);
    conversation.owned(p, id(row), READ, "READ");
    conversation.require(p, WRITE, "source", (String)row.get("source_id"), "COMMAND");
    return row;
  }

  private Optional<Map<String,Object>> byPublication(UUID publication) {
    return conversation.db.sql("select c.*,p.tenant_id," + published() + " from " + TABLE + " c "
        + "join ouf_onboarding.api_conversation p using(practice_id) where c.publication_id=:pub")
        .param("pub", publication).query().listOfRows().stream().findFirst();
  }

  private Optional<Map<String,Object>> find(UUID practice, String collection) {
    return conversation.db.sql("select c.*," + published() + " from " + TABLE + " c where practice_id=:id and collection=:c")
        .param("id", practice).param("c", collection).query().listOfRows().stream().findFirst();
  }

  private static String published() {
    return "exists(select 1 from ouf_onboarding.published_configuration p where p.publication_id=c.publication_id) as published";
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
