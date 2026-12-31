package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Owner-approved subset of one verified class revision. A rule is an exact local lookup,
 * never a tokenizer for headings. Only entries can supply outbound strings. */
record CsvDiscoveryLexicon(String version,String digest,Map<UUID,Entry> entries,Map<String,Rule> rules) {
  static final String INVALID="DISCOVERY_LEXICON_INVALID";
  record Entry(UUID id,List<String> meaning,List<String> classes,Set<String> comparisons) {}
  enum Kind { DECIMAL, CLOSED, RESTRICTED }
  record Rule(Kind kind,Set<String> values,List<UUID> entries,UUID automatic) {
    boolean accepts(String cell) {
      return switch(kind) {
        case RESTRICTED -> false;
        case DECIMAL -> cell.matches("-?(0|[1-9][0-9]{0,5})([.,][0-9]{1,6})?");
        case CLOSED -> values.contains(hash(JSON.valueToTree(cell)));
      };
    }
  }

  ObjectNode choices(JsonNode columns,JsonNode warnings) {
    var out=JSON.createObjectNode().put("lexiconVersion",version);
    var list=out.putArray("columns");
    var options=out.putObject("entries");
    for(var col:columns) {
      String name=col.path("title").asText();
      var rule=rules.get(name);
      if(rule==null || rule.kind()==Kind.RESTRICTED || rule.automatic()!=null || warnings.has(name)
          || !"VALUE".equals(col.path("use").asText()) || col.hasNonNull("choice") && !col.at("/choice/open").asBoolean())
        continue;
      var ids=list.addObject().put("ordinal",col.required("ordinal").intValue()).putArray("lexiconEntryIds");
      for(var id:rule.entries()) {
        ids.add(id.toString());
        options.set(id.toString(),JSON.valueToTree(entries.get(id).meaning()));
      }
    }
    return out;
  }

  static boolean validVersion(String version) {
    if(version==null || !version.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return false;
    try { java.time.LocalDate.parse(version); return true; }
    catch(java.time.DateTimeException invalid) { return false; }
  }

  static CsvDiscoveryLexicon parse(String version,JsonNode doc) {
    require(validVersion(version) && doc.isObject() && doc.size()==2 && doc.path("entries").isArray()
        && doc.get("entries").size()<=512 && doc.path("rules").isArray() && doc.get("rules").size()<=512,INVALID);
    var entries=new LinkedHashMap<UUID,Entry>();
    for(var item:doc.get("entries")) {
      var id=VisibilityWire.uuid(item.path("id"));
      var words=new HashSet<String>();
      var forms=item.path("searchForms");
      require(item.size()==4 && forms.isObject(),INVALID);
      var meaning=terms(item.path("meaningTerms"),words,forms);
      var classes=terms(item.path("classTerms"),words,forms);
      require(!meaning.isEmpty() && String.join("",meaning).length()+String.join("",classes).length()<=48,INVALID);
      require(entries.put(id,new Entry(id,meaning,classes,Set.copyOf(words)))==null,INVALID);
    }
    var rules=new HashMap<String,Rule>();
    for(var r:doc.get("rules")) {
      var heading=r.path("heading").asText("");
      require(r.path("heading").isTextual() && heading.matches("\\p{L}+(?:[ _-]\\p{L}+){0,4}")
          && heading.length()<=80 && r.path("kind").isTextual() && r.path("entries").isArray(),INVALID);
      var kind=Kind.valueOf(r.get("kind").asText());
      var values=new HashSet<String>();
      if(kind==Kind.CLOSED) {
        require(r.path("values").isArray() && !r.get("values").isEmpty(),INVALID);
        for(var v:r.get("values")) require(v.isTextual() && v.asText().matches("sha256:[0-9a-f]{64}")
            && values.add(v.asText()),INVALID);
      }
      var ids=new LinkedHashSet<UUID>();
      for(var value:r.get("entries")) {
        var id=VisibilityWire.uuid(value);
        require(entries.containsKey(id) && ids.add(id),INVALID);
      }
      UUID auto=r.has("automatic")?VisibilityWire.uuid(r.get("automatic")):null;
      require((auto==null || ids.contains(auto)) && r.size()==3+(auto==null?0:1)+(kind==Kind.CLOSED?1:0)
          && ids.isEmpty()==(kind==Kind.RESTRICTED),INVALID);
      require(rules.put(heading,new Rule(kind,Set.copyOf(values),List.copyOf(ids),auto))==null,INVALID);
    }
    return new CsvDiscoveryLexicon(version,hash(doc),Map.copyOf(entries),Map.copyOf(rules));
  }

  // The installation supplies the complete search alternatives for each component
  // with the approved release. Do not silently assume an empty synonym set.
  private static List<String> terms(JsonNode terms,Set<String> words,JsonNode forms) {
    require(terms.isArray() && terms.size()<=3,INVALID);
    int count=0;
    var result=new ArrayList<String>();
    for(var node:terms) {
      var term=node.textValue();
      require(term!=null && term.equals(MeaningMetadata.normalize(term))
          && RowCsvAccess.warning(term,Collections.emptyIterator())==null
          && !RowCsvAccess.NAME.matcher(term.replace('_',' ')).matches(),INVALID);
      var key=MeaningMetadata.fold(term);
      require(words.add(key),INVALID);
      words.add(key.replace("_",""));
      for(String part:key.split("_")) {
        var variants=forms.path(part);
        require(++count<=3 && part.matches("[a-z]{2,32}") && variants.isArray()
            && !variants.isEmpty() && variants.size()<=64,INVALID);
        words.add(part);
        // Every prefix actually used by the Italian query stemmer retains at least four letters.
        // Compare the conservative superset, including on installations with a shorter synonym table.
        for(int n=4;n<part.length();n++) words.add(part.substring(0,n));
        for(var variant:variants) {
          require(variant.isTextual() && variant.asText().matches("[a-z]{2,32}"),INVALID);
          words.add(variant.asText());
        }
      }
      result.add(term);
    }
    return List.copyOf(result);
  }
}
