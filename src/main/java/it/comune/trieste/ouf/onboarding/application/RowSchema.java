package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** Only the vocabulary of the bundled 2020-12 contract. Never resolve a supplied schema or URI. */
final class RowSchema {
  private static final RowSchema V1 = new RowSchema("ouf.row-model.v1");
  static final RowSchema V2 = new RowSchema("ouf.row-model.v2");
  static final RowSchema BUNDLE = new RowSchema("ouf.mapping-bundle.v1");
  static final RowSchema OUTCOME = new RowSchema("ouf.lot-outcome.v1");
  private static final RowSchema HELD = new RowSchema("ouf.held-rows.v1");
  private static final RowSchema NEXT = new RowSchema("contract-next-step-v1.json");
  // The two grammars share logical IDs. Load the extension only on the enabled path.
  private static final class Local {
    static final RowSchema MODEL=new RowSchema("ouf.row-model.v2.csv-key-128");
    static final RowSchema BUNDLE=new RowSchema("ouf.mapping-bundle.v1.csv-key-128");
  }

  static final class CsvVersion {
    static final RowSchema V1=new RowSchema("ouf.csv-version.v1");
  }

  static final class CodesV3 {
    static final RowSchema V3=new RowSchema("ouf.codelist.v3");
  }

  static final class CodesV2 {
    static final RowSchema V2=new RowSchema("ouf.codelist.v2");
    static final RowSchema MODEL=new RowSchema(Codes.MODEL);
    static final RowSchema BUNDLE=new RowSchema(Codes.BUNDLE);
  }

  static final class Codes {
    static final RowSchema MODEL=new RowSchema("ouf.row-model.v2.codelist-v1");
    static final RowSchema BUNDLE=new RowSchema("ouf.mapping-bundle.v1.codelist-v1");
    static final RowSchema OUTCOME=new RowSchema("ouf.lot-outcome.v1.codelist-v1");
    static final RowSchema PROPOSAL=new RowSchema("ouf.codelist.proposal.v1");
    static final RowSchema EVIDENCE=new RowSchema("ouf.codelist.evidence.v1");
    static final RowSchema RECEIPT=new RowSchema("ouf.codelist.receipt.v1");
    static final RowSchema SUMMARY=new RowSchema("ouf.codelist.summary.v1");
    static final RowSchema RULE=new RowSchema("ouf.codelist.rule.v1");
  }

  static void outcome(JsonNode event) {
    if (event.has("heldRows")) {
      var base=event.<com.fasterxml.jackson.databind.node.ObjectNode>deepCopy();
      HELD.verify(base.remove("heldRows"));
      event=base;
    }
    if (event.has("pendingSummary")) Codes.OUTCOME.verify(LotOutcome.withoutClasses(event));
    else OUTCOME.verify(event);
  }

  private static void local(Runnable check) {
    try { check.run(); }
    catch (Violation failure) { throw new IllegalArgumentException(RowLocalKey.INVALID); }
  }

  static void localLeaf(JsonNode leaf) { local(()->Local.MODEL.part("leaf",leaf)); }

  static void csvPlan(JsonNode model,boolean enabled) {
    if (CodelistPractice.present(model)) {
      if (RowLocalKey.present(model)) {
        RowJson.require(enabled,RowLocalKey.INVALID);
        RowLocalKey.plan(model);
      }
      modelSchema(model).part("plan",model.get("plan"));
    } else if (enabled && RowLocalKey.present(model)) {
      RowLocalKey.plan(model);
      local(()->Local.MODEL.part("plan",model.get("plan")));
    } else V2.part("plan",model.get("plan"));
  }

  static void csvModel(JsonNode model,boolean enabled) {
    if (CodelistPractice.present(model)) {
      RowJson.require(enabled || !RowLocalKey.present(model),RowLocalKey.INVALID);
      modelSchema(model).verify(model);
    } else if (enabled && RowV2.is(model)) local(()->Local.MODEL.verify(model));
    else validate(model);
  }

  static void csvBundle(JsonNode mapping,boolean enabled) {
    // Only the schema sees the base form. Hashes and publication use the original.
    JsonNode base=RowCsvLinks.mappingChoice(mapping)
        ? ((com.fasterxml.jackson.databind.node.ObjectNode)mapping).deepCopy().without(RowCsvLinks.FIELD)
        : mapping;
    if (CodelistPractice.present(base)) (CodelistProfiles.jointProfile(CodelistProfiles.profile(base))?CodesV2.BUNDLE:Codes.BUNDLE).verify(base);
    else if (enabled) local(()->Local.BUNDLE.verify(base));
    else BUNDLE.verify(base);
  }

  private static RowSchema modelSchema(JsonNode model) {
    return CodelistProfiles.jointProfile(CodelistProfiles.profile(model))?CodesV2.MODEL:Codes.MODEL;
  }

  // Reuse the closed outer grammar. Only the codelist slot changes schema root.
  private final JsonNode root;
  private final boolean joint;
  private RowSchema(RowSchema envelope) { root=envelope.root; joint=true; }

  void proposal(JsonNode proposal) {
    if (this!=CodesV2.V2) {
      part("proposal",proposal);
      RowJson.require(proposal.get("field").equals(proposal.at("/fields/0/field")),"INPUT_DEPENDENCY");
      return;
    }
    RowJson.require(proposal.isObject() && proposal.size()==7 &&
        CodelistCsvV2.PROPOSAL.equals(proposal.path("contract").textValue()),"CODELIST_PIN");
    for (String key:List.of("field","target","validity","labelPolicy")) part(key,proposal.required(key));
    check(root.requiredAt("/$defs/combination/properties/ignoreEmpty"),proposal.required("ignoreEmpty"),"$");
    var fields=proposal.required("fields");
    RowJson.require(fields.isArray() && fields.size()<=32 && proposal.get("field").equals(fields.at("/0/field")),"INPUT_DEPENDENCY");
    for (var field:fields) {
      RowJson.require(field.isObject() && field.size()==2,"INPUT_DEPENDENCY");
      part("field",field.required("field"));
      check(root.requiredAt("/$defs/route/oneOf/0/properties/placeholders"),field.required("placeholders"),"$");
    }
  }

  // The model references the evidence. Only the executable mapping carries the THS decision.
  JsonNode descriptor(JsonNode value) {
    String extra=this==CodesV2.MODEL?"evidenceRef":"approval";
    if (!value.isObject() || !value.has(extra)) throw new Violation("$.codelist","required");
    var published=value.<com.fasterxml.jackson.databind.node.ObjectNode>deepCopy();
    check(root.requiredAt("/$defs/codelist/oneOf/1/properties/"+extra),published.remove(extra),"$.codelist."+extra);
    CodelistCsvV2.schema(published).part("published",published);
    return published;
  }
  private static final Map<String,Pattern> PATTERNS = new java.util.concurrent.ConcurrentHashMap<>();

  // The JSON Pointer grammar of the contracts, whose bytes are frozen by shared digests. Java repeats a group by recursion
  // and a path of a few thousand characters exhausts the stack. Each character has one reading only, so the possessive
  // form accepts exactly the same texts without going back.
  private static final String POINTER="^(?:/(?:[^~/]|~[01])*)*$", POSSESSIVE="^(?:/(?:[^~/]|~[01])*+)*+$";

  static Pattern compile(String pattern) {
    return Pattern.compile(POINTER.equals(pattern)?POSSESSIVE:pattern,Pattern.UNICODE_CHARACTER_CLASS);
  }

  private RowSchema(String contract) {
    joint=false;
    try (var in = RowSchema.class.getResourceAsStream("/contracts/"+(contract.endsWith(".json")?contract:contract+".schema.json"))) {
      root = RowJson.JSON.readTree(Objects.requireNonNull(in));
      checkVocabulary(root);
    } catch (IOException failure) {
      throw new IllegalStateException("ROW_SCHEMA_UNAVAILABLE", failure);
    }
  }

  private static void checkVocabulary(JsonNode schema) {
    schema.fields().forEachRemaining(e -> {
      var v = e.getValue();
      switch (e.getKey()) {
        case "$defs", "properties", "patternProperties", "allOf", "anyOf", "oneOf" -> v.forEach(RowSchema::checkVocabulary);
        case "items", "propertyNames", "if", "then", "not", "contains", "additionalProperties" -> checkVocabulary(v);
        case "$ref" -> RowJson.require(v.asText().startsWith("#"), "ROW_SCHEMA_EXTERNAL");
        case "format" -> { if (!Set.of("date-time","uri").contains(v.asText())) throw new IllegalStateException("ROW_SCHEMA_FORMAT"); }
        case "x-ouf-wait-tool", "$schema", "$id", "title", "description", "type", "required", "const", "minimum", "maximum",
             "minItems", "maxItems", "uniqueItems", "enum", "pattern", "minProperties", "minLength",
             "maxLength", "dependentRequired" -> {}
        default -> throw new IllegalStateException("ROW_SCHEMA_KEYWORD");
      }
    });
  }

  static <T> T next(T value) {
    NEXT.verify(RowJson.JSON.valueToTree(value));
    return value;
  }

  static void validate(JsonNode model) { (CodelistPractice.present(model)?modelSchema(model):RowV2.is(model)?V2:V1).verify(model); }
  static void definition(String name, JsonNode value) { V1.part(name,value); }
  void verify(JsonNode value) { check(root,value,"$"); }
  void part(String name, JsonNode value) { check(root.required("$defs").required(name),value,"$"); }

  private boolean matches(JsonNode s, JsonNode v) {
    try { check(s, v, "$"); return true; }
    catch (Violation failure) { return false; }
  }

  private static final class Violation extends IllegalArgumentException {
    Violation(String path, String keyword) { super(path + " " + keyword); }
  }

  private static boolean type(JsonNode t, JsonNode v) {
    if (t.isArray()) {
      for (JsonNode option : t) if (type(option, v)) return true;
      return false;
    }
    return switch (t.asText()) {
      case "object" -> v.isObject();
      case "array" -> v.isArray();
      case "string" -> v.isTextual();
      case "boolean" -> v.isBoolean();
      case "integer" -> v.isIntegralNumber();
      case "null" -> v.isNull();
      default -> throw new IllegalStateException("ROW_SCHEMA_TYPE");
    };
  }

  private static boolean contains(JsonNode values, JsonNode v) {
    for (var item : values) if (item.equals(v)) return true;
    return false;
  }

  private void check(JsonNode s, JsonNode v, String path) {
    if (joint && "#/$defs/codelist".equals(s.path("$ref").textValue())) {
      descriptor(v);
      return;
    }
    if (s.isBoolean() && !s.booleanValue()) throw new Violation(path, "additionalProperties");
    if (s.has("$ref")) check(root.requiredAt(s.get("$ref").asText().substring(1)), v, path);
    if (s.has("type") && !type(s.get("type"), v)) throw new Violation(path, "type");
    if (s.has("const") && !s.get("const").equals(v)) throw new Violation(path, "const");
    if (s.has("enum") && !contains(s.get("enum"), v)) throw new Violation(path, "enum");
    if (v.isObject()) {
      if (v.size() < s.path("minProperties").asInt()) throw new Violation(path, "minProperties");
      for (var key : s.path("required")) if (!v.has(key.asText())) throw new Violation(path, "required");
      s.path("dependentRequired").fields().forEachRemaining(e -> {
        if (v.has(e.getKey())) for (var k : e.getValue())
          if (!v.has(k.asText())) throw new Violation(path, "dependentRequired");
      });
      v.fields().forEachRemaining(e -> {
        String key = e.getKey();
        if (s.has("propertyNames")) check(s.get("propertyNames"), TextNode.valueOf(key), path);
        var child = s.path("properties").get(key);
        if (child != null) check(child, e.getValue(), path + "." + key);
        boolean matched=child!=null;
        var patterns=s.path("patternProperties").fields();
        while (patterns.hasNext()) {
          var pattern=patterns.next();
          if (PATTERNS.computeIfAbsent(pattern.getKey(),Pattern::compile).matcher(key).find()) {
            check(pattern.getValue(),e.getValue(),path+"."+key);
            matched=true;
          }
        }
        if (!matched && s.has("additionalProperties")) check(s.get("additionalProperties"), e.getValue(), path);
      });
    } else if (v.isArray()) {
      if (v.size() < s.path("minItems").asInt()) throw new Violation(path, "minItems");
      if (v.size() > s.path("maxItems").asInt(Integer.MAX_VALUE)) throw new Violation(path, "maxItems");
      var unique = new HashSet<JsonNode>();
      boolean found = !s.has("contains");
      for (int i = 0; i < v.size(); i++) {
        if (s.path("uniqueItems").asBoolean() && !unique.add(v.get(i))) throw new Violation(path, "uniqueItems");
        if (s.has("items")) check(s.get("items"), v.get(i), path+"["+i+"]");
        if (!found) found = matches(s.get("contains"), v.get(i));
      }
      if (!found) throw new Violation(path, "contains");
    } else if (v.isTextual()) {
      String text = v.textValue();
      if (s.has("format")) {
        try {
          if ("date-time".equals(s.get("format").asText())) java.time.OffsetDateTime.parse(text);
          else if (!java.net.URI.create(text).isAbsolute()) throw new Violation(path,"uri");
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
          throw new Violation(path,"format");
        }
      }
      int length = text.codePointCount(0, text.length());
      if (length < s.path("minLength").asInt()) throw new Violation(path, "minLength");
      if (length > s.path("maxLength").asInt(Integer.MAX_VALUE)) throw new Violation(path, "maxLength");
      if (s.has("pattern") && !PATTERNS.computeIfAbsent(s.get("pattern").asText(),
          RowSchema::compile).matcher(text).find()) throw new Violation(path, "pattern");
    } else if (v.isIntegralNumber()) {
      if (v.longValue() < s.path("minimum").asLong(Long.MIN_VALUE)) throw new Violation(path, "minimum");
      if (v.longValue() > s.path("maximum").asLong(Long.MAX_VALUE)) throw new Violation(path, "maximum");
    }
    for (var sub : s.path("allOf")) check(sub, v, path);
    for (String op : List.of("oneOf", "anyOf")) if (s.has(op)) {
      int n = 0;
      for (var sub : s.get(op)) if (matches(sub, v)) n++;
      if (n == 0 || op.equals("oneOf") && n != 1) throw new Violation(path, op);
    }
    if (s.has("if") && matches(s.get("if"), v)) check(s.required("then"), v, path);
    if (s.has("not") && matches(s.get("not"), v)) throw new Violation(path, "not");
  }
}
