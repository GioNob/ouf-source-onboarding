package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/**
 * A file whose rows have no code of their own. Every row enters, also those equal to others, and UDP gives each one a
 * number when it publishes them. The number is unknown here: this module only says so before the approval.
 */
final class RowCsvNumbers {
  static final String MIXED="CSV_ROW_NUMBER_MIXED",USAGE="CSV_ROW_NUMBER_USAGE";
  private RowCsvNumbers() {}

  /** @param document a proposal, a model or a published mapping. A forgotten key is never an empty one. */
  static boolean numbered(JsonNode document) { return keyless(document) && !keyed(document); }

  /** Whether some rows that enter have no key: a plan that only numbered rows can admit. */
  static boolean keyless(JsonNode document) {
    if (!"CSV".equals(document.at("/source/mode").textValue())) return false;
    for (var group:included(document)) if (empty(group)) return true;
    return false;
  }

  private static boolean keyed(JsonNode document) {
    for (var group:included(document)) if (!empty(group)) return true;
    return false;
  }

  private static boolean empty(JsonNode group) { return group.path("key").isArray() && group.get("key").isEmpty(); }

  private static List<JsonNode> included(JsonNode document) {
    var out=new ArrayList<JsonNode>();
    for (var group:part(document,"groups")) if ("INCLUDE".equals(group.path("action").textValue())) out.add(group);
    return out;
  }

  private static JsonNode part(JsonNode document,String name) {
    return document.has("plan")?document.get("plan").path(name):document.path("leaves".equals(name)?"include":name);
  }

  /** The rules of these rows. @return false when every row that enters has a key, and then nothing is checked */
  static boolean check(JsonNode document) {
    if (!keyless(document)) return false;
    require(!keyed(document),MIXED);
    for (var group:included(document)) require("LOT".equals(group.path("scope").textValue()),USAGE);
    boolean described=false;
    for (var leaf:part(document,"leaves")) if ("INCLUDE".equals(leaf.path("action").textValue())) {
      var target=leaf.path("target");
      boolean row="record".equals(target.path("node").textValue());
      require(!RowLocalKey.technical(leaf) && !(row && "IDENTITY".equals(target.path("role").textValue())),USAGE);
      described|=row && !"METADATA".equals(target.path("role").textValue());
    }
    // Nothing in the file can name such a row.
    for (var node:part(document,"nodes")) for (var step:node.path("path")) require(!step.has("recordGroup"),USAGE);
    require(described,"CSV_RECORD_PROPERTY_REQUIRED");
    return true;
  }

  /**
   * What the person reads before the approval: the column nearest to a code and how many rows are equal. Equal means in
   * the columns that are loaded, because the others never leave this module. No cell and no row number.
   */
  static ObjectNode facts(JsonNode model,JsonNode asset) {
    var entering=RowCsvRows.included(model.get("plan"));
    var hashes=asset.required("rowHashes");
    var outcome=asset.required("rowGroups");
    var same=new HashMap<String,Integer>();
    for (int i=0;i<outcome.size();i++)
      if (entering.contains(outcome.get(i).textValue())) same.merge(hashes.get(i).textValue(),1,Integer::sum);
    int rows=0,groups=0;
    for (int n:same.values()) if (n>1) {
      rows+=n;
      groups++;
    }
    String nearest=null;
    long most=1;
    for (var field:model.at("/source/projection/header")) {
      long distinct=model.at("/source/observed/columns").path(field.asText()).path("distinctCount").asLong();
      if (distinct>most) {
        nearest=field.asText();
        most=distinct;
      }
    }
    var facts=JSON.createObjectNode().put("equalRows",rows).put("equalGroups",groups);
    if (nearest!=null) facts.putObject("nearest").put("column",nearest).put("distinct",most);
    return facts;
  }
}
