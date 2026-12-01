package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Extraction profile of ouf.delta-position.v1 §11 and the PULL readiness of ouf.source-api.v1 §4.
 * Pure functions: the owner evaluates them at prepare, and the same values are frozen in the snapshot.
 */
public final class SourceApiReadiness {
  /** The closed extraction keys of ouf.source-api.v1 §3.1. */
  public static final List<String> EXTRACTION_KEYS = List.of("mode","pageSize","pollInterval","lookback","clockMargin",
      "revisionFrom","maxInFlightPages","massDeletionGuard","reconcileEvery");
  /** Codes whose cause is a prepare argument the agent can correct with a new command (§6). */
  static final Set<String> EXTRACTION_CODES = Set.of("ONB_API_EXTRACTION_INVALID","ONB_API_MODE_NOT_OFFERED",
      "ONB_API_LATENESS_UNDECLARED","ONB_API_RECONCILE_UNAVAILABLE","ONB_API_RETENTION_TOO_SHORT");

  public record Finding(String severity, String code, String path) {
    Map<String,Object> asMap() { return Map.of("severity", severity, "code", code, "path", path); }
  }

  public record Result(String status, List<Finding> findings, String bootstrap, String recoveryWindow) {
    boolean ready() { return "READY".equals(status); }
    /** EXTRACTION when every error is correctable by the agent, SOURCE otherwise (§6 rows REJECTED). */
    String scope() {
      var errors = findings.stream().filter(f -> f.severity().equals("ERROR")).toList();
      if (errors.isEmpty()) return null;
      return errors.stream().allMatch(f -> EXTRACTION_CODES.contains(f.code())) ? "EXTRACTION" : "SOURCE";
    }
  }

  private SourceApiReadiness() {}

  static void validateExtraction(JsonNode extraction) {
    if (extraction==null) return;
    if (!extraction.isObject()) throw new IllegalArgumentException("Invalid extraction");
    for (var names=extraction.fieldNames();names.hasNext();) {
      String field=names.next();
      if (!EXTRACTION_KEYS.contains(field) || extraction.get(field).isNull() && !Set.of("lookback","reconcileEvery").contains(field))
        throw new IllegalArgumentException("Invalid extraction");
      switch (field) {
        case "pageSize","maxInFlightPages","massDeletionGuard" -> intOr(extraction,field,0);
        default -> textOr(extraction,field,null);
      }
    }
  }

  /** Wrong JSON types are rejected as bad arguments; out-of-range values stay for the readiness finding. */
  public static Map<String,Object> normalize(JsonNode requested, SourceApiSchema.Entry entry) {
    if (requested != null && !requested.isNull() && !requested.isObject()) throw new IllegalArgumentException("Invalid extraction");
    var in = requested == null || requested.isNull() ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : requested;
    for (var names = in.fieldNames(); names.hasNext();) if (!EXTRACTION_KEYS.contains(names.next())) throw new IllegalArgumentException("Invalid extraction");
    var out = new LinkedHashMap<String,Object>();
    out.put("mode", textOr(in, "mode", entry.defaultMode()));
    out.put("pageSize", intOr(in, "pageSize", 100));
    out.put("pollInterval", textOr(in, "pollInterval", "PT1M"));
    String clockMargin = textOr(in, "clockMargin", "PT1M");
    String lookback = in.has("lookback") && !in.get("lookback").isNull() ? textOr(in, "lookback", null) : null;
    if (lookback == null && "WATERMARK".equals(out.get("mode")) && entry.maxLateness() != null) {
      var lateness = duration(entry.maxLateness());
      var margin = duration(clockMargin);
      if (lateness != null && margin != null) lookback = lateness.plus(margin).toString();
    }
    out.put("lookback",lookback);
    out.put("clockMargin", clockMargin);
    out.put("revisionFrom", textOr(in, "revisionFrom", "REVISION"));
    out.put("maxInFlightPages", intOr(in, "maxInFlightPages", 4));
    out.put("massDeletionGuard", intOr(in, "massDeletionGuard", 20));
    out.put("reconcileEvery", in.has("reconcileEvery") && !in.get("reconcileEvery").isNull() ? textOr(in, "reconcileEvery", null) : null);
    return out;
  }

  private static String textOr(JsonNode node, String key, String fallback) {
    if (!node.has(key) || node.get(key).isNull()) return fallback;
    if (!node.get(key).isTextual() || node.get(key).textValue().length() > 64 || node.get(key).textValue().indexOf(0)>=0) throw new IllegalArgumentException("Invalid extraction");
    return node.get(key).textValue();
  }

  private static int intOr(JsonNode node, String key, int fallback) {
    if (!node.has(key) || node.get(key).isNull()) return fallback;
    if (!node.get(key).isIntegralNumber() || !node.get(key).canConvertToInt()) throw new IllegalArgumentException("Invalid extraction");
    return node.get(key).intValue();
  }

  static Duration duration(String value) {
    if (value == null) return null;
    try {
      var parsed = Duration.parse(value);
      return parsed.isNegative() || parsed.getSeconds()>Long.MAX_VALUE/4 ? null : parsed;
    } catch (DateTimeParseException invalid) {
      try {
        var period = java.time.Period.parse(value);
        return period.isNegative() || period.getYears() != 0 || period.getMonths() != 0 ? null : Duration.ofDays(period.getDays());
      } catch (DateTimeParseException alsoInvalid) { return null; }
    }
  }

  /**
   * Every rule of §4. {@code boundElsewhere}: the pair is already bound to another source.
   * {@code sourceIdTaken}: the requested sourceId already identifies another source.
   */
  public static Result evaluate(SourceApiSchema.Entry entry, SourceApiSchema.Schema schema, Map<String,Object> x,
      boolean boundElsewhere, boolean sourceIdTaken, Set<String> snapshotGuarantees) {
    var out = new ArrayList<Finding>();
    String mode = (String)x.get("mode");
    // Extraction limits (§11).
    int page = (Integer)x.get("pageSize"), inFlight = (Integer)x.get("maxInFlightPages"), guard = (Integer)x.get("massDeletionGuard");
    if (page < 1 || page > 1000) error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/pageSize");
    var poll = duration((String)x.get("pollInterval"));
    if (poll == null || poll.compareTo(Duration.ofMinutes(1)) < 0 || poll.compareTo(Duration.ofDays(31)) > 0)
      error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/pollInterval");
    var margin = duration((String)x.get("clockMargin"));
    if (margin == null || margin.compareTo(Duration.ofMinutes(10)) > 0) error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/clockMargin");
    if (inFlight < 1 || inFlight > 16) error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/maxInFlightPages");
    if (guard < 1 || guard > 100) error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/massDeletionGuard");
    if (!Set.of("REVISION","CHANGED_AT").contains(x.get("revisionFrom"))) error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/revisionFrom");
    if (mode == null || !Set.of("CURSOR","WATERMARK","SNAPSHOT").contains(mode)) error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/mode");
    var reconcile = x.get("reconcileEvery") == null ? null : duration((String)x.get("reconcileEvery"));
    if (x.get("reconcileEvery") != null && (reconcile == null || reconcile.isZero()))
      error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/reconcileEvery");
    if (x.get("lookback") != null && (!"WATERMARK".equals(mode) || duration((String)x.get("lookback")) == null))
      error(out, "ONB_API_EXTRACTION_INVALID", "/extraction/lookback");

    // Key and types.
    var idField = schema.fields().stream().filter(f -> f.name().equals("id")).findFirst();
    if (!schema.key().equals(List.of("id")) || idField.isEmpty() || !"string".equals(idField.get().type()) || idField.get().nullable())
      error(out, "ONB_API_KEY_UNSUPPORTED", "/schema/key");
    if (schema.fields().size() > SourceApiSchema.MAX_FIELDS) error(out, "ONB_API_FIELD_TYPE_UNSUPPORTED", "/schema/fields");
    for (int i = 0; i < schema.fields().size(); i++)
      if (!SourceApiSchema.NATIVE_TYPES.contains(schema.fields().get(i).type()))
        error(out, "ONB_API_FIELD_TYPE_UNSUPPORTED", "/schema/fields/" + i + "/type");
    boolean hasGeometry = schema.fields().stream().anyMatch(f -> "geometry".equals(f.type()));
    if ((hasGeometry || schema.geometry()!=null) && (schema.geometry() == null
        || schema.fields().stream().filter(f -> "geometry".equals(f.type())).count()!=1
        || schema.fields().stream().noneMatch(f -> "geometry".equals(f.type()) && f.name().equals(schema.geometry().get("field"))) || !(schema.geometry().get("crs") instanceof String crs) || !crs.matches("EPSG:[1-9][0-9]{0,5}")))
      error(out, "ONB_API_FIELD_TYPE_UNSUPPORTED", "/schema/geometry/crs");

    // Modes, lateness, bootstrap, deletions and reconciliation.
    if (mode != null && !entry.offers(mode)) error(out, "ONB_API_MODE_NOT_OFFERED", "/extraction/mode");
    var lateness = duration(entry.maxLateness());
    if ("WATERMARK".equals(mode)) {
      var lookback = duration((String)x.get("lookback"));
      if (lateness == null || lookback == null || margin == null || lookback.compareTo(lateness.plus(margin)) < 0)
        error(out, "ONB_API_LATENESS_UNDECLARED", "/extraction/lookback");
    }
    boolean snapshot = entry.offers("SNAPSHOT");
    String bootstrap = snapshot ? "SNAPSHOT" : null;
    if (!snapshot) {
      if (entry.offers("CURSOR") && entry.retainedFromDeclared() && entry.retainedFrom() == null && "CURSOR".equals(mode))
        bootstrap = "CURSOR_FROM_START";
      else error(out, "ONB_API_BOOTSTRAP_INCOMPLETE", "/catalogue/deltaModes");
    }
    if ("SNAPSHOT_ABSENCE".equals(entry.deletions())) {
      if (!snapshot || !"SNAPSHOT".equals(mode) && (reconcile == null || reconcile.isZero()))
        error(out, "ONB_API_DELETIONS_UNREACHABLE", "/catalogue/deletions");
    }
    if (x.get("reconcileEvery") != null && !snapshot) error(out, "ONB_API_RECONCILE_UNAVAILABLE", "/extraction/reconcileEvery");

    // Declarations required by G1-G10 for the chosen mode.
    // The read-only catalogue has no item payloads. Snapshot behavioural guarantees are
    // installation evidence for this binding; missing evidence keeps evaluation closed.
    if(snapshot && !snapshotGuarantees.contains("RESUME"))
      error(out,"ONB_API_GUARANTEE_UNDECLARED","/guarantees/resume");
    if(snapshot && "EXPLICIT".equals(entry.deletions()) && !snapshotGuarantees.contains("EXPLICIT_DELETES"))
      error(out,"ONB_API_GUARANTEE_UNDECLARED","/guarantees/snapshotDeletes");
    var retention = duration(entry.retention());
    if (entry.epoch() == null || entry.epoch().isBlank()) error(out, "ONB_API_GUARANTEE_UNDECLARED", "/catalogue/epoch");
    if (retention == null) error(out, "ONB_API_GUARANTEE_UNDECLARED", "/catalogue/retention");
    if (!Set.of("EXPLICIT","SNAPSHOT_ABSENCE").contains(Objects.toString(entry.deletions(), "")))
      error(out, "ONB_API_GUARANTEE_UNDECLARED", "/catalogue/deletions");
    if (entry.defaultMode() == null || !entry.offers(entry.defaultMode())) error(out, "ONB_API_GUARANTEE_UNDECLARED", "/catalogue/defaultMode");
    if (lateness == null && (!"SNAPSHOT".equals(mode) || entry.maxLateness() != null)) error(out, "ONB_API_GUARANTEE_UNDECLARED", "/catalogue/maxLateness");
    if (retention != null && poll != null && poll.compareTo(Duration.ofDays(31)) <= 0) {
      if (retention.compareTo(poll.multipliedBy(3)) < 0) error(out, "ONB_API_RETENTION_TOO_SHORT", "/catalogue/retention");
      else if (retention.compareTo(Duration.ofDays(1)) < 0) out.add(new Finding("WARNING", "ONB_API_RETENTION_TOO_SHORT", "/catalogue/retention"));
    }
    if (boundElsewhere) error(out, "ONB_UNIT_ALREADY_BOUND", "/collection");
    if (sourceIdTaken) error(out, "ONB_API_SOURCE_ID_UNAVAILABLE", "/sourceId");
    boolean ready = out.stream().noneMatch(f -> f.severity().equals("ERROR"));
    return new Result(ready ? "READY" : "REJECTED", List.copyOf(out), bootstrap, entry.retention());
  }

  /**
   * The corrected extraction for an EXTRACTION-scoped rejection: limits clamped, the default mode when the mode is not
   * offered, the minimum lookback, no reconciliation without SNAPSHOT. Null when no correction is provable.
   */
  static Map<String,Object> correct(Map<String,Object> x, SourceApiSchema.Entry entry) {
    var c = new LinkedHashMap<>(x);
    c.put("pageSize", Math.max(1, Math.min(1000, (Integer)x.get("pageSize"))));
    c.put("maxInFlightPages", Math.max(1, Math.min(16, (Integer)x.get("maxInFlightPages"))));
    c.put("massDeletionGuard", Math.max(1, Math.min(100, (Integer)x.get("massDeletionGuard"))));
    var poll = duration((String)x.get("pollInterval"));
    c.put("pollInterval", poll == null || poll.compareTo(Duration.ofMinutes(1)) < 0 ? "PT1M"
        : poll.compareTo(Duration.ofDays(31)) > 0 ? "P31D" : x.get("pollInterval"));
    var retention = duration(entry.retention());
    var pollNow = duration((String)c.get("pollInterval"));
    // The source retention is fixed: a poll interval above a third of it is shortened, never below PT1M.
    if (retention != null && pollNow != null && retention.compareTo(pollNow.multipliedBy(3)) < 0) {
      var third = retention.dividedBy(3).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
      if (third.compareTo(Duration.ofMinutes(1)) < 0) return null;
      c.put("pollInterval", third.toString());
    }
    var margin = duration((String)x.get("clockMargin"));
    c.put("clockMargin", margin == null || margin.compareTo(Duration.ofMinutes(10)) > 0 ? "PT1M" : x.get("clockMargin"));
    if (!Set.of("REVISION","CHANGED_AT").contains(x.get("revisionFrom"))) c.put("revisionFrom", "REVISION");
    if (!entry.offers(Objects.toString(x.get("mode"), ""))) c.put("mode", entry.defaultMode());
    if (!entry.offers("SNAPSHOT")) c.put("reconcileEvery", null);
    else if (x.get("reconcileEvery") != null) {
      var reconcile = duration((String)x.get("reconcileEvery"));
      if (reconcile == null || reconcile.isZero()) c.put("reconcileEvery", null);
    }
    if (entry.offers("SNAPSHOT") && "SNAPSHOT_ABSENCE".equals(entry.deletions())
        && !"SNAPSHOT".equals(c.get("mode")) && c.get("reconcileEvery") == null)
      c.put("reconcileEvery", c.get("pollInterval"));
    if (!entry.offers("SNAPSHOT") && entry.offers("CURSOR") && entry.retainedFromDeclared() && entry.retainedFrom() == null)
      c.put("mode", "CURSOR");
    c.put("lookback", null);
    if ("WATERMARK".equals(c.get("mode")) && duration(entry.maxLateness()) == null)
      c.put("mode", entry.offers("CURSOR") ? "CURSOR" : entry.offers("SNAPSHOT") ? "SNAPSHOT" : null);
    if (c.get("mode") == null) return null;
    if ("WATERMARK".equals(c.get("mode"))) {
      var lateness = duration(entry.maxLateness());
      var marginNow = duration((String)c.get("clockMargin"));
      if (lateness == null || marginNow == null) return null;
      var requested = duration((String)x.get("lookback"));
      var minimum = lateness.plus(marginNow);
      c.put("lookback", requested != null && requested.compareTo(minimum) >= 0 ? x.get("lookback") : minimum.toString());
    }
    return c.equals(x) ? null : c;
  }

  private static void error(List<Finding> out, String code, String path) { out.add(new Finding("ERROR", code, path)); }
}
