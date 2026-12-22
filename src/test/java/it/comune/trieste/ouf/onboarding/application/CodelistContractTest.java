package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;

class CodelistContractTest {
  private static final Path ROOT = Path.of("contracts", "ouf.codelist.v1");
  private static final Map<String, RowSchema> schemas = new HashMap<>();

  // Private instance only. Reuse the repository's offline validator without registering runtime resources.
  private static RowSchema load(ObjectNode document) throws Exception {
    adaptDictionaries(document);
    var constructor = RowSchema.class.getDeclaredConstructor(String.class);
    constructor.setAccessible(true);
    var validator = constructor.newInstance(RowV2.CONTRACT);
    var root = RowSchema.class.getDeclaredField("root");
    root.setAccessible(true);
    ((ObjectNode) root.get(validator)).removeAll().setAll(document);
    var check = RowSchema.class.getDeclaredMethod("checkVocabulary", JsonNode.class);
    check.setAccessible(true);
    check.invoke(null, document);
    return validator;
  }

  // The sole pattern matches every key. Named properties in the handoff also match the empty schema.
  private static void adaptDictionaries(JsonNode node) {
    if (node instanceof ObjectNode o && o.has("patternProperties")) {
      var patterns = o.remove("patternProperties");
      assertEquals(1, patterns.size());
      var item = patterns.required("^[\\s\\S]*$");
      assertTrue(!o.has("properties") || item.isEmpty());
      assertEquals(false, o.required("additionalProperties").booleanValue());
      o.set("additionalProperties", item);
    }
    node.forEach(CodelistContractTest::adaptDictionaries);
  }

  @BeforeAll static void inventory() throws Exception {
    var manifest = parse(Files.readAllBytes(ROOT.resolve("manifest.json")));
    assertEquals("ouf.codelist.v1", manifest.required("version").asText());
    var files = manifest.required("files");
    var digest = MessageDigest.getInstance("SHA-256");
    try (var tree = Files.walk(ROOT)) {
      var paths = tree.filter(Files::isRegularFile).filter(p -> !p.endsWith("manifest.json")).toList();
      assertEquals(31, paths.size());
      assertEquals(paths.size(), files.size());
      for (var path : paths) {
        String key = ROOT.relativize(path).toString().replace('\\', '/');
        byte[] bytes = Files.readString(path).replace("\r\n", "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(files.required(key).asText(), "sha256:" + HexFormat.of().formatHex(digest.digest(bytes)), key);
        if (key.endsWith(".schema.json")) {
          var schema = parse(bytes);
          assertEquals("https://json-schema.org/draft/2020-12/schema", schema.required("$schema").asText());
          schemas.put(key.replace(".schema.json", "").replace(".codelist-v1", ""), load(schema));
        }
      }
    }
    assertEquals(12, schemas.size());
  }

  @Test void exhaustedIncidentResumesByItselfAfterProbingTheSameCause() throws Exception {
    String contract = Files.readString(ROOT.resolve("CONTRATTO.md")).replaceAll("\\s+", " ");
    assertTrue(contract.contains("Una sonda positiva di una dipendenza diversa non rinnova il budget"));
    assertTrue(contract.contains("Solo se è positiva il servizio avvia da solo una nuova sessione finita"));
    assertTrue(contract.contains("senza attendere una persona (D-155, D-174)"));
  }

  @TestFactory List<DynamicTest> vectors() throws Exception {
    var tests = new ArrayList<DynamicTest>();
    try (var folders = Files.list(ROOT.resolve("vectors"))) {
      var all = folders.sorted().toList();
      assertEquals(18, all.size());
      int index = 0;
      for (var folder : all) {
        String name = folder.getFileName().toString();
        assertTrue(name.startsWith("%02d-".formatted(++index)));
        var vector = parse(Files.readAllBytes(folder.resolve("case.json")));
        tests.add(DynamicTest.dynamicTest(name, () -> verify(vector)));
        for (var mutation : vector.required("reject")) {
          String pointer = mutation.required("path").asText();
          tests.add(DynamicTest.dynamicTest(name + " " + pointer, () -> {
            var changed = vector.deepCopy();
            int slash = pointer.lastIndexOf('/');
            var container = changed.requiredAt(pointer.substring(0, slash));
            String key = pointer.substring(slash + 1);
            if (container instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
              int at = Integer.parseInt(key);
              if (mutation.has("remove")) assertNotNull(array.remove(at));
              else array.set(at, mutation.required("set"));
            } else {
              var parent = (ObjectNode) container;
              if (mutation.has("remove")) assertNotNull(parent.remove(key));
              else parent.set(key, mutation.required("set"));
            }
            var error = assertThrows(IllegalArgumentException.class, () -> verify(changed));
            String expected = mutation.required("error").asText();
            if (expected.equals("schema")) assertTrue(error.getMessage().startsWith("$"), error.getMessage());
            else assertEquals(expected, error.getMessage());
          }));
        }
      }
    }
    return tests;
  }

  private static void validate(JsonNode doc) {
    schemas.get(doc.required("contract").asText()).verify(doc);
  }

  private static void fingerprint(JsonNode owner, String field, JsonNode body) {
    require(hash(body).equals(owner.required(field).asText()), field);
  }

  private static void verify(JsonNode v) {
    var map = v.required("descriptor");
    var definition = map.required("definition");
    var model = schemas.get(RowV2.CONTRACT);
    var bundle = schemas.get(RowV2.BUNDLE);
    model.part("valueMap", map);
    bundle.part("valueMap", map);
    require(hash(definition).substring(7).equals(map.required("definitionSha256").asText()), "definitionSha256");
    if (definition.has("entries")) {
      RowSchema.V2.part("valueMap", map);
      RowSchema.BUNDLE.part("valueMap", map);
      assertEquals(v.required("input"), definition.at("/entries/0/code"));
      assertEquals(v.required("expected"), definition.at("/entries/0/concept"));
      return;
    }
    for (String key : List.of("proposal", "receipt", "summary", "evidence", "index", "published")) validate(v.required(key));
    var published = v.required("published");
    var rule = published.required("rule");
    var receipt = v.required("receipt");
    var evidence = v.required("evidence");
    var index = v.required("index");
    require(v.at("/summary/field").equals(rule.get("field")), "field");
    var update = v.path("update");
    if (update.path("automatic").asBoolean()) {
      require(published.at("/approval/delegateAdditiveUpdates").asBoolean()
          && update.path("verified").asBoolean() && update.path("additiveOnly").asBoolean()
          && update.path("existingMatchesUnchanged").asBoolean(), "delegation");
    }
    for (String section : List.of("distinct", "rows")) {
      var n = receipt.required(section);
      require(n.get("total").asLong() == n.get("matched").asLong() + n.get("unmatched").asLong()
          + n.path("missing").asLong() && n.get("ambiguous").asLong() <= n.get("unmatched").asLong(), "counts");
    }
    require(Set.of("VERIFIED", "VERIFIED_PARTIAL").contains(receipt.get("status").asText())
        && receipt.at("/rows/matched").asLong() > 0, "approval");
    fingerprint(published, "ruleHash", rule);
    fingerprint(receipt, "ruleHash", rule);
    fingerprint(published.get("verification"), "receiptHash", receipt);
    fingerprint(receipt, "evidenceHash", evidence);
    fingerprint(evidence, "inputHash", v.get("input"));
    fingerprint(evidence, "schemaHash", v.get("schema"));
    fingerprint(receipt, "profileHash", v.get("profile"));
    fingerprint(receipt, "catalogHash", v.get("catalog"));
    fingerprint(rule.get("vocabulary"), "indexHash", index);
    fingerprint(definition, "indexHash", index);
    var snapshot = ((ObjectNode) index).deepCopy().retain("schemeIri", "edition", "revisionId", "concepts");
    fingerprint(rule.get("vocabulary"), "snapshotHash", snapshot);
    if (v.has("localMap")) fingerprint(rule.get("match"), "localMapHash", v.get("localMap"));
    var basis = ((ObjectNode) published).deepCopy().retain("ruleHash", "verification");
    basis.set("evidenceRef", evidence.get("evidenceRef"));
    fingerprint(published.get("approval"), "basisHash", basis);
    fingerprint(published.get("approval"), "rulesHash", JSON.createArrayNode().add(rule));
    assertEquals(index.get("conceptCount").asInt(), index.get("concepts").size());
    assertEquals(receipt.get("assessmentRef"), published.at("/verification/assessmentRef"));
    assertEquals(evidence.get("observations"), v.at("/input/observations"));
    for (String k : List.of("field", "status", "distinct", "rows")) assertEquals(receipt.get(k), v.get("summary").get(k));
    for (String k : List.of("tenant","sourceId","practiceRef","analysisId","revision","field","profileHash",
        "pinVersion","catalogHash","generation","basis","evidenceRef")) assertEquals(receipt.get(k), evidence.get(k));
    for (String k : List.of("field","node","propertyIri","rangeIri","match","normalization","validity"))
      assertEquals(rule.get(k), v.get("proposal").get(k));
    for (String k : List.of("indexRef","schemeIri","edition","revisionId")) assertEquals(index.get(k), rule.get("vocabulary").get(k));
    assertEquals(index.get("indexRef"), definition.get("indexRef"));
    assertEquals(map.get("valueMapRef"), rule.get("valueMapRef"));
    assertEquals(map.get("targetVocabulary"), definition.get("targetVocabulary"));
    assertEquals(index.get("publicationSetId"), rule.get("publicationSetId"));
    checkProfiles(v, model, bundle);
    for (var example : v.required("cases")) {
      var value = example.required("expected");
      validate(value);
      assertEquals(example.at("/input/original"), value.get("original"));
      fingerprint(value, "ruleHash", rule);
      for (String key : List.of("field","propertyIri","ruleId","ruleVersion"))
        require(rule.get(key).equals(value.get(key)), key);
      String result = resolve(v, example.get("input"), value.get("referenceDate"));
      String key = value.has("iri") ? "iri" : "reason";
      require(result.equals(value.required(key).asText()), key);
    }
    checkEffects(v);
  }

  private static void checkProfiles(JsonNode v, RowSchema model, RowSchema bundle) {
    var published = (ObjectNode) v.get("published");
    ObjectNode controlled = published.deepCopy().without("approval");
    ObjectNode leaf = JSON.createObjectNode().put("field","f1").put("reader","VALUE_MAP_V2")
        .put("action","INCLUDE").put("verdict","FIT").put("reason","test").put("dataAccessLabel","RESTRICTED")
        .put("accessReason","test").put("policyRef",RowV2.CSV_POLICY);
    leaf.set("dependsOn", v.at("/proposal/dependsOn"));
    leaf.putArray("evidenceRefs").add("file");
    leaf.putArray("alternatives");
    leaf.putObject("target").put("role","CONCEPT").put("node","record").put("direction","FORWARD")
        .set("propertyIri", v.at("/published/rule/propertyIri"));
    leaf.set("valueMapRef", v.at("/descriptor/valueMapRef"));
    controlled.set("evidenceRef", v.at("/evidence/evidenceRef"));
    leaf.set("codelist", controlled);
    model.part("leaf", leaf);
    var plan = JSON.createObjectNode().put("grain","test");
    plan.putObject("roots").put("record","urn:ouf:test:r").put("dataset","urn:ouf:test:d");
    var group = plan.putArray("groups").addObject().put("id","g").put("action","INCLUDE").put("reason","test")
        .put("scope","LOT").put("classIri","urn:ouf:test:r");
    group.putArray("when");
    group.putArray("key").add("f0");
    plan.putArray("nodes");
    plan.putArray("valueMaps").add(v.get("descriptor"));
    var key = leaf.deepCopy().put("field","f0").put("reader","IDENTITY").put("policyRef",RowV2.CSV_POLICY)
        .put("accessReason",RowV2.RESTRICTED_REASON);
    key.remove(List.of("valueMapRef","codelist"));
    key.putArray("dependsOn");
    key.putObject("target").put("role","LOCAL_KEY").put("node","record").put("direction","FORWARD");
    plan.putArray("leaves").add(key).add(leaf);
    model.part("plan", plan);
    bundle.part("include", key);
    leaf.set("codelist", published);
    bundle.part("include", leaf);
  }

  // Oracle limited to the synthetic fixtures, never used for publication.
  private static String resolve(JsonNode v, JsonNode input, JsonNode expectedDate) {
    var rule = v.at("/published/rule");
    var match = rule.get("match");
    var validity = rule.get("validity");
    String date = validity.has("field") ? input.path(validity.get("field").asText()).asText("")
        : input.get("observedAt").asText().substring(0,10);
    if (date.isEmpty()) return "REFERENCE_DATE_MISSING";
    try { LocalDate.parse(date); }
    catch (DateTimeException invalid) { return "REFERENCE_DATE_INVALID"; }
    assertEquals(date, expectedDate.asText());
    if (date.compareTo(validity.path("from").asText("")) < 0) return "RULE_OUT_OF_PERIOD";
    String code = input.get("original").asText().trim().toUpperCase(Locale.ROOT);
    int width = rule.at("/normalization/width").asInt();
    if (width > 0) {
      if (!code.matches("[0-9]+")) return "INVALID_CODE_FORMAT";
      code = "0".repeat(Math.max(0, width - code.length())) + code;
    }
    if (v.has("localMap")) {
      for (var entry : v.at("/localMap/entries"))
        if (entry.get("code").asText().equals(code)) return entry.get("concept").asText();
      return "LOCAL_MAPPING_MISSING";
    }
    var hits = new ArrayList<JsonNode>();
    var notations = new HashSet<String>();
    String miss = "CODE_NOT_FOUND";
    for (var concept : v.at("/index/concepts")) {
      String raw = concept.at("/notations/0").asText();
      if (!raw.trim().toUpperCase(Locale.ROOT).equals(code)) continue;
      if (match.has("level") && !concept.at("/levels/0").equals(match.get("level"))) miss = "LEVEL_MISMATCH";
      else if (date.compareTo(concept.at("/validity/from").asText("")) < 0) miss = "CONCEPT_NOT_YET_VALID";
      else if (date.compareTo(concept.at("/validity/until").asText("9999-12-31")) >= 0) miss = "CONCEPT_EXPIRED";
      else {
        hits.add(concept);
        notations.add(raw);
      }
    }
    if (hits.isEmpty()) return miss;
    if (match.has("descriptionField")) {
      var description = input.get(match.get("descriptionField").asText());
      if (description == null) return "DESCRIPTION_MISSING";
      hits.removeIf(k -> !description.equals(k.at("/labels/0/text")));
      if (hits.isEmpty()) return "DESCRIPTION_MISMATCH";
    }
    if (hits.size() > 1) return notations.size() > 1 ? "NORMALIZATION_COLLISION" : "AMBIGUOUS_CODE";
    return hits.getFirst().get("iri").asText();
  }

  private static void checkEffects(JsonNode v) {
    if (v.has("outcome")) {
      var outcome = (ObjectNode) v.get("outcome");
      validate(outcome);
      var handoff = v.required("handoff");
      schemas.get(outcome.required("contract").asText()).part("lotHandoff", handoff);
      assertEquals(outcome.required("lot"), handoff.required("lot"));
      ObjectNode body = outcome.deepCopy().without("outcomeHash");
      fingerprint(outcome, "outcomeHash", body);
      fingerprint(outcome.get("lot"), "bundleHash", v.get("published"));
      fingerprint(outcome, "handoffsHash", JSON.createArrayNode().add(handoff));
      fingerprint(handoff.required("item"), "payloadHash", handoff.required("payload"));
      for (String k : List.of("contentHash","canonicalContentHash"))
        fingerprint(v.required("contentHashes"), k, handoff.required("payload"));
      assertEquals(v.at("/cases/0/expected"), v.at("/handoff/payload/codeResolutions/urn:ouf:test:p"));
    }
    if (!v.has("pending")) return;
    validate(v.get("pending"));
    schemas.get("ouf.codelist.pending.v1").part("occurrence", v.get("occurrence"));
    var request = v.get("request");
    validate(request);
    assertEquals(v.at("/pending/items/0/original"), v.at("/cases/0/input/original"));
    assertEquals(v.at("/occurrence/referenceDate"), request.get("referenceDate"));
    assertEquals(v.at("/published/ruleHash"), request.at("/target/ruleHash"));
    fingerprint(request.get("target"), "indexHash", v.get("index"));
    fingerprint(request, "idempotencyKey", JSON.createArrayNode().add(request.get("occurrenceId"))
        .add(request.get("expectedSourceRevision")).add(request.at("/target/ruleHash")));
    if (v.has("completion")) {
      var done = v.get("completion");
      validate(done);
      for (String k : List.of("operationId","idempotencyKey","occurrenceId","expectedSourceRevision",
          "expectedOccurrenceVersion","tenant","sourceId")) assertEquals(request.get(k), done.get(k));
      boolean current = request.get("expectedSourceRevision").equals(v.at("/execution/currentRevision"));
      assertEquals(current ? "RESOLVED" : "SUPERSEDED", done.get("result").asText());
      if (current) assertEquals(v.at("/cases/0/expected"), done.get("value"));
      var effects = new HashSet<JsonNode>();
      for (int n = 0; current && n < v.at("/execution/deliveries").asInt(); n++) effects.add(done.get("idempotencyKey"));
      assertEquals(v.at("/execution/expectedEffects").asInt(), effects.size());
    }
    for (var r : v.path("restart")) {
      boolean exhausted = r.get("attempts").asInt() >= 128 || r.get("elapsedSeconds").asInt() >= 86400;
      assertEquals(!r.get("authorized").asBoolean() ? "REVOKED" : exhausted ? "OPEN" : "RESUME", r.get("expected").asText());
    }
    if (v.has("capacity")) {
      var cap = v.get("capacity");
      assertEquals(v.at("/pending/summary/pendingOccurrences"), cap.get("retained"));
      assertEquals(v.at("/pending/items/0/occurrenceCount"), cap.get("retained"));
      assertEquals(1, cap.get("incidents").asInt());
      assertTrue(cap.get("retained").asInt() + cap.get("incoming").asInt() > cap.get("limit").asInt());
      assertEquals("BACKPRESSURE", cap.get("expected").asText());
    }
  }
}
