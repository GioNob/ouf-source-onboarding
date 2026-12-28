package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Files read without any choice of a person, and tables that never were a file. */
final class RowCsvFiles {
  private RowCsvFiles() {}

  static RowCsv.Frozen freeze(JsonNode basis,byte[] bytes) { return RowCsv.freeze(basis,bytes,RowCsvChoices.NONE); }

  static ObjectNode columns(JsonNode basis,byte[] bytes) { return freeze(basis,bytes).columns(); }

  static RowCsv.Frozen judged(JsonNode basis,JsonNode columns) { return judged(basis,columns,RowCsvChoices.NONE); }

  static RowCsv.Frozen judged(JsonNode basis,JsonNode columns,RowCsvChoices choices) {
    var cells=new LinkedHashMap<String,ArrayNode>();
    columns.properties().forEach(column->cells.put(column.getKey(),(ArrayNode)column.getValue()));
    var rows=RowCsvRows.classify(basis,cells,Collections.nCopies(cells.values().iterator().next().size(),null),choices);
    var asset=RowJson.JSON.createObjectNode();
    asset.set("rowGroups",rows.outcome());
    return new RowCsv.Frozen((ObjectNode)columns,asset,rows.minimal(),rows);
  }

  static void keys(JsonNode basis,JsonNode columns,boolean local) { RowCsv.keys(basis,judged(basis,columns),local); }

  static List<String> outcome(RowCsv.Frozen frozen) {
    var out=new ArrayList<String>();
    frozen.asset().get("rowGroups").forEach(id->out.add(id.asText()));
    return out;
  }
}
