package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.util.*;

/**
 * Catalogue entry and {@code /schema} of one collection (ouf.vertical-source.v1, ouf.vertical-mock.v1 §4.1-§4.2)
 * and the immutable SCHEMA_ONLY unit profile derived from them (ouf.extraction-unit.v1 §5, §6 and §10).
 */
public final class SourceApiSchema {
  public static final String COLLECTION_PATTERN = "^[a-z][a-z0-9_-]{0,62}$";
  public static final String BINDING_PATTERN = "^gateway://sources/[a-z0-9][a-z0-9-]{0,62}$";
  public static final String UNIT_REF = "collection:0";
  public static final String PROPOSED_ACCESS_LABEL = "RESTRICTED";
  static final Set<String> NATIVE_TYPES = Set.of("string","integer","decimal","boolean","date","datetime","geometry");
  static final int MAX_FIELDS = 1024;
  private static final Map<String,String> DATA_TYPES = Map.of("string","STRING","integer","LONG","decimal","DECIMAL",
      "boolean","BOOLEAN","date","DATE","datetime","DATETIME","geometry","GEOMETRY");

  /** Thrown when the source answer cannot be interpreted at all: no profile is created. */
  static final class Unreadable extends RuntimeException {
    static final String CODE = "ONB_API_SCHEMA_UNREADABLE";
    Unreadable() { super(CODE); }
  }

  /** The catalogue entry as declared; optional declarations stay absent, never defaulted. */
  public record Entry(String collection, String title, String schemaVersion, String fieldsSha256, List<String> deltaModes,
                      String defaultMode, String deletions, String maxLateness, String retention, boolean retainedFromDeclared,
                      String retainedFrom, String epoch, Map<String,Object> raw) {
    public boolean offers(String mode) { return deltaModes.contains(mode); }
  }

  public record Field(String name, String type, boolean nullable, String description) {
    Map<String,Object> canonical() {
      var out = new LinkedHashMap<String,Object>();
      out.put("description", description); out.put("name", name); out.put("nullable", nullable); out.put("type", type);
      return out;
    }
  }

  public record Schema(String collection, String schemaVersion, String fieldsSha256, List<Field> fields, List<String> key,
                       Map<String,Object> geometry, Map<String,Object> raw) {}

  private SourceApiSchema() {}

  static String text(JsonNode node, String key) { return node.path(key).isTextual() ? node.get(key).textValue() : null; }

  /** Entries of a catalogue body. A malformed catalogue is unreadable; malformed declarations are kept for readiness. */
  @SuppressWarnings("unchecked")
  static List<Entry> catalogue(JsonNode body, com.fasterxml.jackson.databind.ObjectMapper json) {
    if (body == null || !body.path("collections").isArray()) throw new Unreadable();
    var out = new ArrayList<Entry>();
    var seen = new HashSet<String>();
    for (JsonNode item : body.get("collections")) {
      String collection = text(item, "collection");
      if (collection == null || !collection.matches(COLLECTION_PATTERN) || !seen.add(collection)) throw new Unreadable();
      var modes = new ArrayList<String>();
      if (item.path("deltaModes").isArray()) for (JsonNode mode : item.get("deltaModes")) if (mode.isTextual()) modes.add(mode.textValue());
      String title=text(item,"title");
      if (title==null || title.isBlank() || title.length()>256 || text(item,"schemaVersion")==null ||
          text(item,"fieldsSha256")==null || !text(item,"fieldsSha256").matches("[0-9a-f]{64}")) throw new Unreadable();
      var declarations=new LinkedHashMap<String,Object>();
      for(String k:List.of("collection","title","schemaVersion","fieldsSha256","defaultMode","deletions","maxLateness","retention","epoch","retainedFrom"))
        if(item.has(k)) declarations.put(k,text(item,k));
      declarations.put("deltaModes",List.copyOf(modes));
      out.add(new Entry(collection, Objects.requireNonNullElse(text(item, "title"), collection), text(item, "schemaVersion"),
          text(item, "fieldsSha256"), List.copyOf(modes), text(item, "defaultMode"), text(item, "deletions"),
          text(item, "maxLateness"), text(item, "retention"), item.has("retainedFrom") && (item.get("retainedFrom").isNull() || item.get("retainedFrom").isTextual()), text(item, "retainedFrom"),
          text(item, "epoch") != null ? text(item, "epoch") : text(body, "epoch"), declarations));
    }
    out.sort(Comparator.comparing(Entry::collection));
    return out;
  }

  @SuppressWarnings("unchecked")
  static Schema schema(JsonNode body, String collection, com.fasterxml.jackson.databind.ObjectMapper json) {
    if (body == null || !collection.equals(text(body, "collection")) || text(body, "schemaVersion") == null
        || text(body, "fieldsSha256") == null || !body.path("fields").isArray() || !body.path("key").isArray())
      throw new Unreadable();
    var fields = new ArrayList<Field>();
    var names = new HashSet<String>();
    for (JsonNode field : body.get("fields")) {
      String name = text(field, "name"), type = text(field, "type"), description = text(field, "description");
      if (field.size()!=4 || name == null || name.isBlank() || name.indexOf(0)>=0 || name.length() > 256 || !names.add(name)
          || type == null || description == null || description.indexOf(0)>=0
          || !field.path("nullable").isBoolean())
        throw new Unreadable();
      fields.add(new Field(name, type, field.get("nullable").booleanValue(), description));
    }
    var key = new ArrayList<String>();
    for (JsonNode part : body.get("key")) { if (!part.isTextual()) throw new Unreadable(); key.add(part.textValue()); }
    Map<String,Object> geometry = null;
    if(body.hasNonNull("geometry")) {
      JsonNode geo=body.get("geometry");
      if(!geo.isObject()) throw new Unreadable();
      geometry=new LinkedHashMap<>();
      for(String k:List.of("field","type","crs")) geometry.put(k,text(geo,k));
    }
    var projection=new LinkedHashMap<String,Object>();
    for(String k:List.of("collection","schemaVersion","fieldsSha256","epoch")) if(body.has(k)) projection.put(k,text(body,k));
    projection.put("fields",fields.stream().map(Field::canonical).toList());
    projection.put("key",key);
    projection.put("geometry",geometry);
    return new Schema(collection, text(body, "schemaVersion"), text(body, "fieldsSha256"), List.copyOf(fields), List.copyOf(key),
        geometry, projection);
  }

  /** {@code CanonicalHash.of(fields ordered by name)} without the prefix: the fingerprint of ouf.vertical-source.v1 §1. */
  static String fieldsSha256(List<Field> fields, CanonicalHash hashes) {
    var ordered = fields.stream().sorted(Comparator.comparing(Field::name)).map(Field::canonical).toList();
    return hashes.of(ordered).substring("sha256:".length());
  }

  static Map<String,Object> geometryOf(Schema schema) {
    if (schema.geometry() == null) return null;
    var out = new LinkedHashMap<String,Object>();
    String crs = Objects.toString(schema.geometry().get("crs"), null);
    out.put("column", schema.geometry().get("field"));
    out.put("geometryType", schema.geometry().get("type"));
    out.put("dimensions", 2);
    out.put("srsId", crs != null && crs.matches("EPSG:[1-9][0-9]{0,5}") ? Integer.valueOf(crs.substring(5)) : null);
    out.put("sourceCrs", crs);
    return out;
  }

  /** Columns in the original {@code fields} order, which fixes the ordinals (§10). */
  static List<Map<String,Object>> columns(Schema schema) {
    var out = new ArrayList<Map<String,Object>>();
    Object geometryField = schema.geometry() == null ? null : schema.geometry().get("field");
    for (var field : schema.fields()) {
      var column = new LinkedHashMap<String,Object>();
      boolean geometry = "geometry".equals(field.type()) || field.name().equals(geometryField);
      column.put("ordinal", out.size());
      column.put("name", field.name());
      column.put("nativeType", field.type());
      column.put("dataType", DATA_TYPES.getOrDefault(field.type(), "UNSUPPORTED"));
      column.put("baseType", NATIVE_TYPES.contains(field.type()) ? field.type() : null);
      column.put("nullable", field.nullable());
      column.put("distinctCount", null);
      column.put("role", geometry ? "GEOMETRY" : "ATTRIBUTE");
      column.put("accessLabel", PROPOSED_ACCESS_LABEL);
      out.add(column);
    }
    return out;
  }

  static Map<String,Object> readParameters(Schema schema, Map<String,Object> extraction) {
    var api = new LinkedHashMap<String,Object>();
    api.put("collection", schema.collection());
    api.put("schemaVersion", schema.schemaVersion());
    api.put("fieldsSha256", schema.fieldsSha256());
    api.put("deltaMode", extraction.get("mode"));
    api.put("pageSize", extraction.get("pageSize"));
    return Map.of("api", api);
  }

  /** The structural projection of ouf.extraction-unit.v1 §6: no counts, values or candidates. */
  static Map<String,Object> structure(List<Map<String,Object>> columns, List<String> key, Map<String,Object> geometry,
      Map<String,Object> readParameters) {
    var structural = new ArrayList<Map<String,Object>>();
    for (var column : columns) {
      var item = new LinkedHashMap<String,Object>();
      for (String k : List.of("ordinal","name","nativeType","dataType","nullable","role")) item.put(k, column.get(k));
      structural.add(item);
    }
    return SourceUnitProfiles.structureOf("COLLECTION","ONE_ITEM_ONE_SOURCE_OBJECT",structural,List.of(key),geometry,readParameters);
  }
}
