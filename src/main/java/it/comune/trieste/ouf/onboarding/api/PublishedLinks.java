package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.PublishedDataThsApi.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import java.io.IOException;
import java.security.*;
import java.util.*;

/** Closed v2 projection. No object identifiers or semantic addresses leave this adapter. */
final class PublishedLinks {
  private final ObjectMapper json;
  private final RowCsvPractice.Published saved;
  private final JsonNode terms;
  private final MessageDigest sha;
  private final Set<String> cursors=new HashSet<>();
  private final Map<String,String> labels=new LinkedHashMap<>();

  PublishedLinks(ObjectMapper json,RowCsvPractice.Published saved,JsonNode terms) throws NoSuchAlgorithmException {
    this.json=json;
    this.saved=saved;
    this.terms=terms;
    sha=MessageDigest.getInstance("SHA-256");
  }

  private static void check(boolean valid) {
    if (!valid) throw new IllegalArgumentException("PUBLISHED_DATA_INVALID");
  }

  private String identity(Object... values) throws IOException {
    return HexFormat.of().formatHex(sha.digest(json.writeValueAsBytes(values)));
  }

  private void cursor(JsonNode cursor) {
    check(cursor.isNull() || cursor.isTextual() && cursor.textValue().matches("[A-Za-z0-9_-]{107,256}")
        && cursors.add(cursor.textValue()));
  }

  private static String id(JsonNode item) {
    String value=item.required("id").asText();
    check(UUID.fromString(value).toString().equals(value));
    return value;
  }

  private String label(String node,String iri) {
    String field=saved.byNode().getOrDefault(node,Map.of()).get(iri);
    check(field!=null);
    String label=terms.path(iri).path("labelIt").asText("");
    return shorten(label.isBlank()?field:label,120);
  }

  private JsonNode value(JsonNode raw) {
    if (!raw.isArray()) return TextNode.valueOf(scalar(raw));
    var result=json.createArrayNode();
    for (var item:raw) {
      if (item.isBoolean() || item.isNumber() && item.asText().length()<=14 && !item.asText().contains("E"))
        result.add(item);
      else result.add(scalar(item));
    }
    return result;
  }

  private Map<String,JsonNode> properties(JsonNode item,String node) {
    var values=new LinkedHashMap<String,JsonNode>();
    var properties=item.required("properties");
    check(properties.isArray() && properties.size()<=1024);
    for (var property:properties) {
      String iri=property.required("propertyIri").textValue();
      check(property.size()==3 && node.equals(property.path("node").textValue()) && iri!=null
          && saved.byNode().getOrDefault(node,Map.of()).containsKey(iri));
      check(values.put(iri,value(property.required("value")))==null);
    }
    return values;
  }

  private ArrayNode groups(JsonNode row,String root,boolean continuation) throws IOException {
    var result=json.createArrayNode();
    var seen=new HashSet<String>();
    var groups=row.required("groups");
    check(groups.isArray() && (!continuation || groups.size()==1));
    for (var group:groups) {
      var node=group.required("path").textValue();
      check(group.size()==3 && node!=null && !"record".equals(node) && seen.add(node)
          && saved.byNode().containsKey(node));
      var objects=group.required("objects");
      var next=group.required("nextCursor");
      cursor(next);
      check(objects.isArray() && objects.size()<=50 && (!objects.isEmpty() || !continuation && !next.isNull()));
      var section=result.addObject().put("path",identity(root,node));
      section.set("nextCursor",next);
      var entries=section.putArray("objects");
      var ids=new HashSet<String>();
      for (var object:objects) {
        check(object.size()==2 && ids.add(id(object)));
        var values=properties(object,node);
        check(!values.isEmpty());
        var pairs=entries.addArray();
        for (var entry:values.entrySet()) {
          var title=label(node,entry.getKey());
          if (!section.has("title")) section.put("title",title);
          pairs.addArray().add(title).add(entry.getValue());
        }
      }
      if (!section.has("title")) section.put("title","Elementi collegati");
    }
    return result;
  }

  byte[] project(JsonNode data,boolean continuation,int limit) throws IOException {
    var items=data.required("items");
    var count=data.required("count");
    var restricted=data.required("linksRestricted");
    var generation=data.required("visibleHash");
    var next=data.required("nextCursor");
    cursor(next);
    check(data.size()==7 && saved.publicationRef().equals(data.path("publicationRef").textValue())
        && generation.isTextual() && !generation.asText().isBlank() && restricted.isBoolean()
        && count.isIntegralNumber() && count.canConvertToInt() && count.intValue()<=10000
        && items.isArray() && items.size()<=50 && count.intValue()>=items.size()
        && (!continuation || items.size()==1 && next.isNull()));
    var out=json.createObjectNode().put("identity",identity(saved.publicationRef(),generation,count,restricted));
    if (continuation) {
      var row=items.get(0);
      check(row.size()==2);
      out.set("group",groups(row,id(row),true).get(0));
    } else {
      out.put("name",saved.name()).set("count",count);
      out.set("linksRestricted",restricted);
      out.set("nextCursor",next);
      var groups=out.putArray("groups");
      var rows=new ArrayList<Map<String,JsonNode>>();
      var ids=new HashSet<String>();
      for (var row:items) {
        String root=id(row);
        check(row.size()==3 && ids.add(root));
        var values=properties(row,"record");
        for (var iri:values.keySet()) labels.computeIfAbsent(iri,key->label("record",key));
        rows.add(values);
        groups.add(groups(row,root,false));
      }
      var columns=out.putArray("columns");
      var keys=out.putArray("keys");
      var verified=out.putArray("verified");
      for (var entry:labels.entrySet()) {
        columns.add(entry.getValue());
        keys.add(identity("record",entry.getKey()));
        verified.add(!terms.path(entry.getKey()).path("labelIt").asText("").isBlank());
      }
      var projected=out.putArray("rows");
      for (var values:rows) {
        var row=projected.addArray();
        for (var key:labels.keySet()) row.add(values.get(key));
      }
    }
    var bytes=json.writeValueAsBytes(out);
    if (bytes.length<=limit) return bytes;
    // Replace repeated headings with references before considering a page too large.
    var dictionary=new LinkedHashMap<String,Integer>();
    if (continuation) compact(out.required("group"),dictionary);
    else for (var row:out.required("groups")) for (var group:row) compact(group,dictionary);
    out.set("headings",json.valueToTree(dictionary.keySet()));
    bytes=json.writeValueAsBytes(out);
    check(bytes.length<=limit);
    return bytes;
  }

  private static void compact(JsonNode group,Map<String,Integer> dictionary) {
    for (var object:group.required("objects")) for (var pair:object) {
      int index=dictionary.computeIfAbsent(pair.get(0).asText(),k->dictionary.size());
      ((ArrayNode)pair).set(0,IntNode.valueOf(index));
    }
  }
}
