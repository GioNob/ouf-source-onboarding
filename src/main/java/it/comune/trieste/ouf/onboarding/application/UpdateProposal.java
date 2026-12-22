package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;

/** Closed projection of ouf.update-notice.v1. Deployment owns candidate qualification. */
final class UpdateProposal {
  static final Set<String> FIELDS=Set.of(("contract noticeId revision tenantId installationRef componentRef dedupKey "+
      "scanRunRef observedAt firstSeenAt lastSeenAt evidenceRefs type currentVersion currentImageId currentManifestDigest "+
      "baselineFingerprint targetVersion targetImageId targetManifestDigest sourceRepository pullRequest sourceCommit "+
      "testedCommit ciRunRef artifactId artifactSha256 title reason affectedDependencies advisoryRefs supportEndsAt "+
      "severity severityReason expectedImpact serviceInterruption migrationSummary compatibility recoveryStrategy "+
      "workflowRef deployCommit profileFingerprint proposalHash state dueAt candidateExpiresAt riskRef incidentRef").split(" "));
  static final Set<String> HISTORY=Set.of("LOW","INFO");
  static final Set<String> SCAN_STATES=Set.of("DETECTED","PREPARING","BLOCKED","READY_FOR_REVIEW");
  static final String DIGEST="sha256:[0-9a-f]{64}";
  static void check(boolean ok) {
    if (!ok) throw new DomainFailure(HttpStatus.BAD_REQUEST,"UPDATE_INVALID","UPDATE_INVALID");
  }
  static void current(boolean ok) {
    if (!ok) throw new DomainFailure(HttpStatus.CONFLICT,"UPDATE_STALE","UPDATE_STALE");
  }
  static String ref(String value) {
    check(value!=null && value.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}"));
    return value;
  }
  static Instant time(JsonNode n,String key) {
    try { return Instant.parse(n.path(key).asText("")); }
    catch (DateTimeException bad) { throw new IllegalArgumentException("UPDATE_DATE_INVALID"); }
  }
  static Instant due(JsonNode p) {
    return switch(p.path("severity").asText()) {
      case "HIGH" -> time(p,"firstSeenAt").plus(Duration.ofDays(7));
      case "CRITICAL" -> time(p,"firstSeenAt").plus(Duration.ofHours(24));
      case "MEDIUM","LOW","INFO" -> null;
      default -> throw new IllegalArgumentException("UPDATE_SEVERITY_INVALID");
    };
  }
  static String fingerprint(JsonNode p,ObjectMapper json,CanonicalHash hash) {
    var values=json.convertValue(p,Map.class);
    for (String k:List.of("proposalHash","scanRunRef","observedAt","lastSeenAt","state","releasePlanHash",
        "releaseRunRef","receiptRef","challengeId","decisionRef","exceptionRef")) values.remove(k);
    return digest(values,hash);
  }
  // Deploy uses compact sorted JSON with ensure_ascii=True and lower-case Unicode escapes.
  private static final ObjectMapper COMPACT=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
      .disable(com.fasterxml.jackson.core.JsonGenerator.Feature.WRITE_HEX_UPPER_CASE);
  static String digest(Object value,CanonicalHash hash) {
    var ascii=new StringBuilder();
    String compact;
    try {
      compact=COMPACT.writeValueAsString(value);
    } catch (java.io.IOException invalid) { throw new IllegalArgumentException("UPDATE_JSON_INVALID"); }
    for (int i=0;i<compact.length();i++) {
      char c=compact.charAt(i);
      if (c>=127) ascii.append(String.format(Locale.ROOT,"\\u%04x",(int)c));
      else ascii.append(c);
    }
    return hash.ofBytes(ascii.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII)).substring(7);
  }
  static void validate(JsonNode p,Instant now,ObjectMapper json,CanonicalHash hash) {
    check(p.isObject() && "ouf.update-notice.v1".equals(p.path("contract").textValue())
        && p.path("revision").isInt() && p.path("revision").intValue()>0);
    p.fields().forEachRemaining(e->{
      var v=e.getValue();
      check(FIELDS.contains(e.getKey()));
      if (Set.of("evidenceRefs","advisoryRefs","affectedDependencies").contains(e.getKey())) {
        var unique=new HashSet<String>();
        check(v.isArray());
        v.forEach(item->check(item.isTextual() && !item.asText().isBlank() && item.asText().length()<=4096
            && unique.add(item.asText())));
      } else if (Set.of("revision","pullRequest","artifactId").contains(e.getKey())) {
        check(v.isIntegralNumber() && v.canConvertToLong() && v.longValue()>0);
      } else check(v.isTextual() && !v.asText().isBlank() && v.asText().length()<=4096);
    });
    for (var k:List.of("noticeId","dedupKey","componentRef","scanRunRef")) ref(p.path(k).textValue());
    check(p.path("noticeId").asText().length()<=128);
    if (p.has("supportEndsAt")) time(p,"supportEndsAt");
    for (var k:List.of("title","reason","severityReason","currentVersion")) check(p.path(k).isTextual());
    check(Set.of("SECURITY_PATCH","LIBRARY_UPDATE","NEW_LIBRARY","DEPRECATION","ABANDONMENT","PLATFORM_EOL",
        "PLATFORM_UPDATE").contains(p.path("type").asText()));
    check(!time(p,"firstSeenAt").isAfter(time(p,"lastSeenAt")) && !time(p,"observedAt").isAfter(time(p,"lastSeenAt"))
        && !time(p,"lastSeenAt").isAfter(now) && p.path("evidenceRefs").size()>0);
    Instant due=due(p);
    if (p.hasNonNull("dueAt")) check(time(p,"dueAt").equals(due));
    if (due==null) check(!p.has("riskRef") && !p.has("incidentRef"));
    else check(p.has("riskRef") && p.has("incidentRef") && p.has("dueAt"));
    check(p.has("affectedDependencies") && p.has("advisoryRefs") && p.path("currentImageId").asText().matches(DIGEST));
    for (var k:List.of("dedupKey","baselineFingerprint")) check(p.path(k).asText().matches("[a-f0-9]{64}"));
    String state=p.path("state").asText();
    check(SCAN_STATES.contains(state));
    if (!state.equals("READY_FOR_REVIEW")) return;
    for (var k:List.of("targetVersion","sourceRepository","pullRequest","ciRunRef","artifactId","expectedImpact",
        "serviceInterruption","migrationSummary","compatibility","recoveryStrategy","workflowRef"))
      check(p.hasNonNull(k));
    for (String prefix:List.of("plan:","recovery:"))
      check(java.util.stream.StreamSupport.stream(p.get("evidenceRefs").spliterator(),false)
          .filter(v->v.asText().matches(prefix+"[a-f0-9]{64}")).count()==1);
    check(p.path("profileFingerprint").asText().matches("[a-f0-9]{64}"));
    for (var k:List.of("currentImageId","targetImageId"))
      check(p.path(k).asText().matches(DIGEST));
    for (var k:List.of("currentManifestDigest","targetManifestDigest"))
      if (p.hasNonNull(k)) check(p.path(k).asText().matches(DIGEST));
    for (var k:List.of("sourceCommit","testedCommit","deployCommit"))
      check(p.path(k).asText().matches("[a-f0-9]{40}"));
    check(p.path("artifactSha256").asText().matches("[a-f0-9]{64}")
        && time(p,"candidateExpiresAt").isAfter(now)
        && fingerprint(p,json,hash).equals(p.path("proposalHash").asText()));
  }
}
