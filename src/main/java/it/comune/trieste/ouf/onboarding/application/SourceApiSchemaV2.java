package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Resolves a record type, never examples or instances. Pointers are relative to one record. */
public final class SourceApiSchemaV2 {
  private static final Set<String> COMMON = Set.of("type","title","description","nullable","$defs","definitions","$schema");
  private static final Set<String> COMPOSITION = Set.of("oneOf","anyOf","allOf","not","if","then","else",
      "patternProperties","prefixItems","dependentSchemas","contains","unevaluatedProperties");
  private static final Set<String> CONSTRAINTS = Set.of("pattern","minLength","maxLength","minimum","maximum",
      "exclusiveMinimum","exclusiveMaximum","multipleOf","const");
  private final JsonNode document;
  private final Set<JsonNode> active = Collections.newSetFromMap(new IdentityHashMap<>());
  private int nodes;
  private int remaining = MAX_BYTES;
  private final ArrayNode nativeKey = JSON.createArrayNode();

  private SourceApiSchemaV2(JsonNode document) { this.document = document; }

  public record Projection(ObjectNode projection, String schemaHash, List<ObjectNode> columns) {}

  public static Projection project(String schemaVersion, JsonNode api) {
    return project(schemaVersion,api,false);
  }

  static Projection project(String schemaVersion, JsonNode api,boolean exact) {
    require(schemaVersion != null && !schemaVersion.isBlank() && api.isObject(), "API_METADATA");
    api.fieldNames().forEachRemaining(k -> require(Set.of("document","operation","typeName","version","key").contains(k),
        "API_METADATA"));
    if (!exact) canonical(api);
    var doc = api.path("document");
    var parser = new SourceApiSchemaV2(doc);
    var root = doc.has("openapi") ? doc.path("components").path("schemas").path(api.path("typeName").asText()) : doc;
    var projection = JSON.createObjectNode();
    for (String k : List.of("operation","typeName","version")) {
      require(api.path(k).isTextual(), "API_METADATA");
      projection.set(k, api.get(k));
    }
    projection.set("document", parser.expand(root, 0, true));
    var key = api.path("key");
    require(!api.has("key") || key.isArray(), "API_KEY");
    if (!api.has("key")) key = parser.nativeKey;
    require(parser.nativeKey.isEmpty() || parser.nativeKey.equals(key), "API_KEY");
    projection.set("key", key);
    if (exact) RowSchema.V2.part("api",projection); else RowSchema.definition("api", projection);
    require(canonical(projection).getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MAX_BYTES, "API_SIZE");
    var layout = layout(projection,exact);
    return new Projection(projection, fingerprint(schemaVersion, projection), List.copyOf(layout.columns.values()));
  }

  static String fingerprint(String version, JsonNode projection) {
    var material = JSON.createObjectNode().put("schemaVersion",version);
    material.set("projection",projection);
    return hash(material);
  }

  private static String token(String name) { return name.replace("~","~0").replace("/","~1"); }

  private ObjectNode expand(JsonNode raw, int depth, boolean root) {
    require(raw.isObject(), "API_TYPE_MISSING");
    require(++nodes <= 4096 && depth <= 48, "API_DEPTH_OR_SIZE");
    require(active.add(raw), "API_REF_CYCLE");
    try {
      raw.fieldNames().forEachRemaining(k -> require(!COMPOSITION.contains(k), "API_COMPOSITION_UNSUPPORTED"));
      if (raw.has("$ref")) {
        String ref = raw.path("$ref").asText();
        require(ref.equals("#") || ref.startsWith("#/"), "API_REF_EXTERNAL");
        require(!ref.matches(".*~(?![01]).*") && !ref.contains("%"), "API_REF_INVALID");
        raw.fieldNames().forEachRemaining(k -> require(Set.of("$ref","title","description","$defs","definitions").contains(k),
            "API_REF_SIBLING"));
        var target = document.at(ref.substring(1));
        require(target.isObject(), "API_REF_MISSING");
        var resolved = expand(target, depth+1, root);
        if (raw.has("description")) resolved.set("description", bounded(raw.get("description")));
        return resolved;
      }
      var type = raw.path("type");
      boolean nullable = raw.path("nullable").asBoolean(false);
      require(!raw.has("nullable") || raw.get("nullable").isBoolean(), "API_NULLABLE");
      if (type.isArray()) {
        var variants = new LinkedHashSet<String>();
        type.forEach(t -> variants.add(t.asText()));
        require(type.size() == variants.size() && variants.remove("null") && variants.size() == 1, "API_UNION_UNSUPPORTED");
        require(!raw.has("nullable") || nullable, "API_NULLABLE");
        nullable = true;
        type = TextNode.valueOf(variants.iterator().next());
      }
      String kind = type.isMissingNode() && raw.has("properties") ? "object" : type.asText();
      var node = JSON.createObjectNode().put("type",kind).put("nullable",nullable).put("description","");
      if (raw.has("description")) node.set("description", bounded(raw.get("description")));
      var allowed = new HashSet<>(COMMON);
      switch (kind) {
        case "object" -> {
          allowed.addAll(List.of("properties","required"));
          if (root) {
            allowed.add("x-primary-key");
            if (raw.has("x-primary-key")) {
              require(raw.get("x-primary-key").isArray(), "API_KEY");
              for (var k : raw.get("x-primary-key")) {
                require(k.isTextual(), "API_KEY");
                nativeKey.add("/" + token(k.asText()));
              }
            }
          }
          require(raw.path("properties").isObject(), "API_PROPERTIES");
          node.set("required", raw.has("required") ? bounded(raw.get("required")) : JSON.createArrayNode());
          var props = node.putObject("properties");
          raw.get("properties").fields().forEachRemaining(e -> {
            require(e.getKey().length() <= 256, "API_FIELD_SIZE");
            props.set(e.getKey(), expand(e.getValue(), depth+1, false));
          });
        }
        case "array" -> {
          allowed.addAll(List.of("items","minItems","maxItems"));
          node.put("minItems",0);
          for (String k : List.of("minItems","maxItems")) if (raw.has(k)) node.set(k, bounded(raw.get(k)));
          node.set("items", expand(raw.path("items"), depth+1, false));
        }
        case "string","integer","number","boolean" -> {
          allowed.addAll(List.of("enum","format","x-code-list"));
          allowed.addAll(CONSTRAINTS);
          if (raw.has("format")) node.set("format", bounded(raw.get("format")));
          if (raw.has("enum")) node.set("enum", enumeration(kind,raw.get("enum")));
          if (raw.has("x-code-list")) {
            require(!node.has("enum") || node.get("enum").equals(enumeration(kind,raw.get("x-code-list"))), "API_ENUM_CONFLICT");
            node.set("enum", enumeration(kind,raw.get("x-code-list")));
          }
          var constraints = JSON.createObjectNode();
          for (String k : CONSTRAINTS) if (raw.has(k)) constraints.set(k, bounded(kind.equals("number") ? RowDecimal.exact(raw.get(k)) : raw.get(k)));
          if (!constraints.isEmpty()) node.set("constraints",constraints);
        }
        default -> throw new IllegalArgumentException("API_TYPE_UNSUPPORTED");
      }
      raw.fieldNames().forEachRemaining(k -> require(allowed.contains(k), "API_CONSTRAINT_UNSUPPORTED"));
      return node;
    } finally { active.remove(raw); }
  }

  private JsonNode enumeration(String kind,JsonNode values) {
    if (!kind.equals("number") || !values.isArray()) return bounded(values);
    var out=JSON.createArrayNode();
    values.forEach(x -> out.add(RowDecimal.exact(x)));
    return bounded(out);
  }

  private JsonNode bounded(JsonNode node) {
    remaining -= canonical(node).length();
    require(remaining >= 0, "API_SIZE");
    return node;
  }

  static final class Layout {
    final Map<String,ObjectNode> columns = new TreeMap<>();
    final Map<String,Set<String>> contexts = new HashMap<>();
    final Set<String> mandatory = new HashSet<>();
  }

  static Layout layout(JsonNode projection) {
    return layout(projection,false);
  }

  static Layout layout(JsonNode projection,boolean exact) {
    Layout out = new Layout();
    walk(out, projection.get("document"), "", true, Set.of(),exact);
    for (var k : projection.path("key")) require(out.mandatory.contains(k.asText()), "API_KEY");
    return out;
  }

  private static void walk(Layout out, JsonNode node, String path, boolean required, Set<String> arrays,boolean exact) {
    require(out.contexts.size() < 4096 && path.length() < 4096, "API_SIZE");
    out.contexts.put(path,arrays);
    boolean present = required && !node.get("nullable").asBoolean();
    String kind = node.get("type").asText();
    switch (kind) {
      case "object" -> {
        var props = node.get("properties");
        if (exact) require(!props.has("*"),"ARRAY_POINTER");
        Set<String> keys = new HashSet<>();
        for (var k : node.get("required")) {
          require(props.has(k.asText()), "UNKNOWN_REQUIRED");
          keys.add(k.asText());
        }
        props.fields().forEachRemaining(e -> walk(out,e.getValue(),path+"/"+token(e.getKey()),
            present && keys.contains(e.getKey()),arrays,exact));
      }
      case "array" -> {
        long min = node.get("minItems").longValue();
        require(node.path("maxItems").asLong(Long.MAX_VALUE) >= min, "ARRAY_BOUNDS");
        var nested = new HashSet<>(arrays);
        nested.add(path);
        walk(out,node.get("items"),path+"/*",present && min > 0,nested,exact);
      }
      default -> {
        require(out.columns.size() < SourceApiSchema.MAX_FIELDS, "API_FIELDS");
        if (exact && kind.equals("number")) RowDecimal.validate(node);
        for (var x : node.path("enum")) require(scalar(kind,x) || x.isNull() && node.get("nullable").asBoolean(), "ENUM_TYPE");
        var constraints = node.path("constraints");
        constraints.fields().forEachRemaining(e -> {
          var x = e.getValue();
          require(switch (e.getKey()) {
            case "pattern" -> kind.equals("string") && x.isTextual();
            case "minLength","maxLength" -> kind.equals("string") && x.isIntegralNumber() && x.longValue() >= 0;
            case "const" -> !x.isObject() && scalar(kind,x);
            case "minimum","maximum","exclusiveMinimum","exclusiveMaximum","multipleOf" ->
                exact && kind.equals("number") || (kind.equals("number") || kind.equals("integer")) && x.isIntegralNumber()
                && (!e.getKey().equals("multipleOf") || x.longValue() > 0);
            default -> false;
          }, "API_CONSTRAINT_UNSUPPORTED");
        });
        require(constraints.path("minLength").asLong() <= constraints.path("maxLength").asLong(Long.MAX_VALUE)
            && constraints.path("minimum").asLong(Long.MIN_VALUE) <= constraints.path("maximum").asLong(Long.MAX_VALUE),
            "API_BOUNDS");
        if (present && arrays.isEmpty()) out.mandatory.add(path);
        ObjectNode col = node.deepCopy();
        col.put("field",path).put("required",required).put("repeated",!arrays.isEmpty());
        out.columns.put(path,col);
      }
    }
  }

  private static boolean scalar(String type, JsonNode x) {
    return switch(type) {
      case "integer" -> x.isIntegralNumber();
      case "number" -> x.isIntegralNumber() || x.has("decimal");
      case "boolean" -> x.isBoolean();
      case "string" -> x.isTextual();
      default -> false;
    };
  }
}
