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
  private static final int OUTSIDE=10;
  private final ObjectMapper json;
  private final RowCsvPractice.Published saved;
  private final JsonNode terms;
  private final Set<String> scopes;
  private final MessageDigest sha;
  private final Set<String> cursors=new HashSet<>();
  private final Map<String,String> labels=new LinkedHashMap<>();

  PublishedLinks(ObjectMapper json,RowCsvPractice.Published saved,JsonNode terms,Set<String> scopes)
      throws NoSuchAlgorithmException {
    this.json=json;
    this.saved=saved;
    this.terms=terms;
    this.scopes=scopes;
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
    var detail=PublishedReviewTerms.caption(terms.path(iri));
    return shorten((label.isBlank()?field:label)+(detail.isBlank()?"":" · "+detail),120);
  }

  // The same words the person approved on the card. The last step is enough, unless two of them read the same.
  private String title(String node) {
    var route=steps(node);
    if (route.isEmpty()) return null;
    String last=route.getLast();
    boolean unique=saved.byNode().keySet().stream().filter(other->!other.equals(node)).map(this::steps)
        .noneMatch(other->!other.isEmpty() && other.getLast().equals(last));
    return shorten(unique?last:String.join(" → ",route),120);
  }

  private List<String> steps(String node) {
    var route=saved.routes().getOrDefault(node,List.of()).stream()
        .map(iri->terms.path(iri).path("labelIt").asText("")).toList();
    return route.stream().anyMatch(String::isBlank)?List.of():route;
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

  // Every name must belong to one textual value of its own property. The browser receives compact triples.
  private ArrayNode names(JsonNode labels,JsonNode raw) {
    check(labels.isArray() && !labels.isEmpty());
    var values=new HashSet<String>();
    for (var item:raw.isArray()?raw:List.of(raw)) if (item.isTextual()) values.add(item.textValue());
    var names=json.createArrayNode();
    for (var entry:labels) {
      check(entry.isObject() && entry.size()==3);
      var value=entry.required("value");
      var label=entry.required("label");
      var language=entry.required("language");
      check(value.isTextual() && values.remove(value.textValue()) && label.isTextual()
          && (language.isNull() || language.isTextual() && language.textValue().length()<=64
              && language.textValue().matches("[A-Za-z]{1,8}(-[A-Za-z0-9]{1,8})*")));
      String text=label.textValue();
      check(!text.isEmpty() && text.codePointCount(0,text.length())<=512
          && text.chars().noneMatch(Character::isISOControl));
      names.addArray().add(value).add(label).add(language);
    }
    return names;
  }

  private Map<String,JsonNode> properties(JsonNode item,String node) {
    var values=new LinkedHashMap<String,JsonNode>();
    var properties=item.required("properties");
    check(properties.isArray() && properties.size()<=1024);
    for (var property:properties) {
      String iri=property.required("propertyIri").textValue();
      var labels=property.get("labels");
      check(property.size()==(labels==null?3:4) && node.equals(property.path("node").textValue()) && iri!=null
          && saved.byNode().getOrDefault(node,Map.of()).containsKey(iri));
      var raw=property.required("value");
      var cell=value(raw);
      if (labels!=null) {
        var names=names(labels,raw);
        cell=json.createObjectNode().<ObjectNode>set("value",cell).set("names",names);
      }
      check(values.put(iri,cell)==null);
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
      String route=title(node);
      if (route!=null) section.put("title",route);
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

  // Which public columns this page does not show, and why. The names are those of the person's own file.
  private ObjectNode outside(JsonNode items) {
    var visible=new HashSet<String>();
    for (var row:items) for (var group:row.path("groups")) visible.add(group.path("path").asText());
    // Only the cause that several objects have in common, once.
    var causes=new LinkedHashMap<List<Object>,List<String>>();
    var explained=new HashSet<String>();
    for (var out:saved.outside()) if (!visible.contains(out.node())) {
      explained.add(out.node());
      causes.computeIfAbsent(List.of(out.reason(),out.missing(),out.local()),k->new ArrayList<>()).addAll(out.fields());
    }
    var result=json.createObjectNode();
    // Other links that this person does not see: here a permission is what is missing. Not for an object that
    // the rights of this person already open: on this page its cells are only empty.
    result.put("permission",saved.byNode().keySet().stream()
        .anyMatch(node->!"record".equals(node) && !visible.contains(node) && !explained.contains(node)
            && !(saved.readWithRow().containsKey(node) && scopes.containsAll(saved.readWithRow().get(node)))));
    var list=result.putArray("causes");
    causes.entrySet().stream().limit(OUTSIDE).forEach(entry->{
      var cause=list.addObject().put("reason",entry.getKey().get(0).toString()).put("local",(boolean)entry.getKey().get(2));
      names(cause,"columns",entry.getValue());
      names(cause,"missing",(List<?>)entry.getKey().get(1));
    });
    result.put("more",Math.max(0,causes.size()-OUTSIDE));
    return result;
  }

  private static void names(ObjectNode cause,String key,List<?> names) {
    var list=cause.putArray(key);
    names.stream().limit(OUTSIDE).forEach(name->list.add(shorten(name.toString(),120)));
    cause.put(key+"More",Math.max(0,names.size()-OUTSIDE));
  }

  byte[] project(JsonNode data,boolean continuation,int limit) throws IOException {
    var items=data.required("items");
    var count=data.required("count");
    var held=data.required("heldRows");
    var restricted=data.required("linksRestricted");
    var generation=data.required("visibleHash");
    var next=data.required("nextCursor");
    cursor(next);
    check(data.size()==8 && saved.publicationRef().equals(data.path("publicationRef").textValue())
        && generation.isTextual() && !generation.asText().isBlank() && restricted.isBoolean()
        && count.isIntegralNumber() && count.canConvertToInt() && count.intValue()<=it.comune.trieste.ouf.onboarding.application.CsvLimits.ROWS
        && held.isIntegralNumber() && held.canConvertToInt() && held.intValue()>=0 && held.intValue()<=it.comune.trieste.ouf.onboarding.application.CsvLimits.ROWS
        && items.isArray() && items.size()<=50 && count.intValue()>=items.size()
        && (!continuation || items.size()==1 && next.isNull()));
    var out=json.createObjectNode().put("identity",identity(saved.publicationRef(),generation,count,restricted));
    if (continuation) {
      var row=items.get(0);
      check(row.size()==2);
      out.set("group",groups(row,id(row),true).get(0));
    } else {
      out.put("name",saved.name()).set("count",count);
      out.set("heldRows",held);
      out.set("linksRestricted",restricted);
      out.set("nextCursor",next);
      var groups=out.putArray("groups");
      var rows=new ArrayList<Map<String,JsonNode>>();
      var ids=new HashSet<String>();
      for (var row:items) {
        String root=id(row);
        check(row.size()==3 && ids.add(root));
        var values=properties(row,"record");
        for (var iri:values.keySet()) label("record",iri);
        rows.add(values);
        groups.add(groups(row,root,false));
      }
      if (restricted.booleanValue() && !saved.outside().isEmpty()) out.set("outside",outside(items));
      // People compare this page with their own file: keep its column order.
      for (var iri:saved.byNode().getOrDefault("record",Map.of()).keySet())
        if (rows.stream().anyMatch(values->values.containsKey(iri))) labels.put(iri,label("record",iri));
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
    if (bytes.length<=limit) return bytes;
    // Names are an aid: give them up before any row.
    for (var row:out.path("rows")) unname(row);
    for (var groups:continuation?List.of(json.createArrayNode().add(out.required("group"))):out.required("groups"))
      for (var group:groups) for (var object:group.required("objects")) object.forEach(PublishedLinks::unname);
    bytes=json.writeValueAsBytes(out);
    check(bytes.length<=limit);
    return bytes;
  }

  private static void unname(JsonNode cells) {
    for (int i=0;i<cells.size();i++)
      if (cells.get(i).isObject()) ((ArrayNode)cells).set(i,cells.get(i).required("value"));
  }

  private static void compact(JsonNode group,Map<String,Integer> dictionary) {
    for (var object:group.required("objects")) for (var pair:object) {
      int index=dictionary.computeIfAbsent(pair.get(0).asText(),k->dictionary.size());
      ((ArrayNode)pair).set(0,IntNode.valueOf(index));
    }
  }
}
