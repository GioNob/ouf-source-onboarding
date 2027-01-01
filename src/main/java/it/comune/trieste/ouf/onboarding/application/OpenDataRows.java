package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.OpenDataRule.INVALID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Preview proofs expire with the card. Exclusions survive until a matching approval receipt. */
final class OpenDataRows {
  private OpenDataRows() {}

  static void view(ObjectNode j,String part,boolean first,JsonNode items) {
    if(first && "FILE".equals(part)) j.put("seen",OpenDataWire.card(j));
    if("OUT".equals(part)) {
      if(first) j.put("seenOut",OpenDataWire.card(j));
      return;
    }
    // Keep FILE separate: its fingerprint permits exclusion only. Never evict saved decisions.
    var proof=j.withObject("/"+part);
    for(var row:items) proof.set(row.required("id").asText(),row.required("valueHash"));
    if(proof.size()>1000) {
      var current=new HashSet<String>();
      for(var row:items) current.add(row.get("id").asText());
      var keys=proof.fieldNames();
      while(proof.size()>1000) if(!current.contains(keys.next())) keys.remove();
    }
  }

  // A page receipt binds the row identities to the values actually presented, without retaining cells.
  static String pageHash(JsonNode items) {
    var digests=JSON.createObjectNode();
    for(var row:items) digests.set(row.required("id").asText(),row.required("valueHash"));
    require(digests.size()==items.size(),INVALID);
    return hash(digests);
  }

  static Set<String> missing(ObjectNode j,JsonNode input) {
    var ids=new HashSet<String>();
    var rows=input.path("rows");
    require(rows.isArray() && rows.size()<=1000,INVALID);
    for(var row:rows) {
      String id=VisibilityWire.uuid(row.path("id")).toString();
      var digest=row.path("valueHash");
      require(row.path("publish").isBoolean() && digest.asText().matches("sha256:[a-f0-9]{64}"),INVALID);
      if(!digest.equals(j.path("evidence").get(id)) && !digest.equals(j.path("exclusions").get(id))
          && !digest.equals(j.path("HELD").get(id))
          && (row.get("publish").asBoolean() || !digest.equals(j.path("FILE").get(id)))) ids.add(id);
    }
    return ids;
  }

  record Page(String part,String cursor,String hash,List<String> ids) {
    Page {
      ids=List.copyOf(ids);
      require(!ids.isEmpty() && ids.size()<=50 && Set.of("FILE","HELD").contains(part),INVALID);
    }
  }

  record Rechecked(String card,ObjectNode rows) {
    // UDP can stop before or after the original cut. Rebuild exactly the recorded
    // sequence, following even empty fragments, without retaining any cell values.
    void accept(Page page,Set<String> missing,java.util.function.Function<JsonNode,ObjectNode> read) {
      var seen=new HashSet<JsonNode>();
      JsonNode cursor=JSON.valueToTree(page.cursor());
      var digests=JSON.createObjectNode();
      while(digests.size()<page.ids().size()) {
        CsvResponseTime.check();
        require(seen.add(cursor),INVALID);
        var fragment=read.apply(cursor);
        for(var row:fragment.required("items")) {
          String id=row.required("id").asText();
          require(page.ids().get(digests.size()).equals(id) && !digests.has(id),INVALID);
          digests.set(id,row.required("valueHash"));
          if(digests.size()==page.ids().size()) break;
        }
        cursor=fragment.required("nextCursor");
        require(digests.size()==page.ids().size() || cursor.isTextual(),INVALID);
      }
      require(page.hash().equals(hash(digests)),INVALID);
      for(String id:page.ids()) if(missing.contains(id)) rows.withObject("/"+page.part()).set(id,digests.get(id));
    }

    ObjectNode restore(ObjectNode journal) {
      require(OpenData.prepared(journal) && card.equals(OpenDataWire.card(journal)),INVALID);
      // Merge into a private copy only. Neither the cache nor the review markers advance on recheck.
      var copy=journal.deepCopy();
      rows.fields().forEachRemaining(e->copy.withObject("/"+e.getKey()).setAll((ObjectNode)e.getValue()));
      return copy;
    }
  }

  static boolean reviewed(ObjectNode j) {
    String card=OpenDataWire.card(j);
    return card.equals(j.path("seen").textValue()) &&
        (!"EXCLUDED_ROWS_UNKNOWN".equals(j.at("/state/waiting/code").asText())
            || card.equals(j.path("seenOut").textValue()));
  }

  static void remember(ObjectNode j,JsonNode rule) {
    for(var row:rule.path("rows")) if(row.path("publish").isBoolean() && !row.get("publish").asBoolean())
      j.withObject("/exclusions").set(VisibilityWire.uuid(row.get("id")).toString(),row.required("valueHash"));
  }

  static ObjectNode answers(ObjectNode j) {
    ObjectNode input=j.path("input").isObject()?j.get("input").deepCopy():JSON.createObjectNode();
    // A previous draft may contain confirmations that are no longer valid.
    if(input.has("accepted")) input.withArray("accepted").removeIf(a->!"LOCATION".equals(a.path("signal").asText()));
    var rows=input.putArray("rows");
    var excluded=j.path("exclusions");
    for(var row:j.at("/input/rows")) if(row.path("publish").asBoolean() && !excluded.has(row.path("id").asText()))
      rows.add(row);
    excluded.fields().forEachRemaining(e->rows.addObject().put("id",e.getKey()).put("publish",false)
        .set("valueHash",e.getValue()));
    return input;
  }

  static ObjectNode proof(ObjectNode j,JsonNode input,JsonNode removed) {
    require(removed.isArray() && removed.size()<=1000,INVALID);
    var excluded=j.path("exclusions");
    var pending=new HashSet<String>();
    excluded.fieldNames().forEachRemaining(pending::add);
    for(var key:removed) require(pending.remove(VisibilityWire.uuid(key).toString()),INVALID);
    var proof=JSON.createObjectNode();
    for(var row:input.path("rows")) {
      String id=VisibilityWire.uuid(row.path("id")).toString();
      var digest=row.path("valueHash");
      boolean yes=row.path("publish").asBoolean();
      if(excluded.has(id)) {
        require(!yes && pending.remove(id) && (digest.equals(excluded.get(id))
            || digest.equals(j.path("FILE").get(id)) || digest.equals(j.path("evidence").get(id))),INVALID);
      } else {
        require(digest.equals(j.path("evidence").get(id)) || digest.equals(j.path("HELD").get(id))
            || !yes && digest.equals(j.path("FILE").get(id)),INVALID);
      }
      proof.set(id,digest);
    }
    require(pending.isEmpty(),INVALID);
    return proof;
  }
}
