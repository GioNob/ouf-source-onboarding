package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;

/** One authenticated projection per scheme. No lookup can see a partial reconstruction. */
final class CodelistIndexV2 {
  record Period(LocalDate from,LocalDate until) {
    boolean contains(LocalDate date) {
      return (from==null || !date.isBefore(from)) && (until==null || date.isBefore(until));
    }
  }

  record Entry(JsonNode concept,Period period) {
    String iri() { return concept.get("iri").textValue(); }
    String unavailable(LocalDate date,boolean required) {
      if (period==null) return required || !concept.get("intervals").isEmpty() ? "INVALID_INTERVAL" : null;
      return period.contains(date) ? null : "OUT_OF_PERIOD";
    }
  }

  static LocalDate date(String raw) {
    if (raw==null || !raw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return null;
    try { return LocalDate.parse(raw); }
    catch (DateTimeException badDate) { return null; }
  }

  static Period readPeriod(JsonNode node) {
    var from=date(node.get("from").textValue());
    var until=date(node.get("until").textValue());
    if (from==null && !node.get("from").isNull() || until==null && !node.get("until").isNull()
        || from!=null && until!=null && until.isBefore(from)) return null;
    return new Period(from,until);
  }

  private static final class Anomalies {
    int empty,invalid,multiple;

    Period assess(JsonNode intervals) {
      int positive=0;
      boolean broken=false;
      Period result=null;
      for (var item:intervals) {
        var p=readPeriod(item);
        if (p==null) {
          invalid++;
          broken=true;
        } else if (p.from()!=null && p.from().equals(p.until())) empty++;
        else {
          positive++;
          result=p;
        }
      }
      if (positive>1) multiple++;
      return broken || positive!=1 ? null : result;
    }
  }

  static Map<String,Entry> reconstruct(JsonNode manifest,JsonNode pages,JsonNode rule) {
    return reconstruct(manifest,pages,rule,RowSchema.CodesV2.V2);
  }

  static Map<String,Entry> reconstruct(JsonNode manifest,JsonNode pages,JsonNode rule,RowSchema schema) {
    schema.part("manifest",manifest);
    ObjectNode unsigned=manifest.deepCopy();
    var indexHash=unsigned.remove("indexHash");
    require(hash(unsigned).equals(indexHash.textValue()),"CODELIST_INDEX_HASH");
    for (String key:List.of("indexHash","snapshotHash","indexRef","edition","revisionId","generation","publicationSetId"))
      require(manifest.get(key).equals(rule.get(key)),"CODELIST_INDEX_BINDING");
    require(manifest.get("schemeIri").equals(rule.at("/target/schemeIri")),"CODELIST_INDEX_BINDING");
    var refs=manifest.get("pages");
    require(pages.isArray() && refs.size()==pages.size(),"CODELIST_INCOMPLETE");
    var entries=new LinkedHashMap<String,Entry>();
    var anomalies=new Anomalies();
    String last="";
    for (int i=0;i<pages.size();i++) {
      var page=pages.get(i);
      var ref=refs.get(i);
      schema.part("page",page);
      require(hash(page).equals(ref.get("pageHash").textValue()),"CODELIST_PAGE_HASH");
      for (String key:List.of("indexRef","revisionId","generation"))
        require(page.get(key).equals(manifest.get(key)),"CODELIST_PAGE_BINDING");
      int size=page.get("concepts").size();
      require(ref.get("number").asLong()==i && page.get("number").asLong()==i
          && ref.get("conceptCount").asLong()==size && (i==pages.size()-1 || size==256),"CODELIST_INCOMPLETE");
      for (var concept:page.get("concepts")) {
        var entry=new Entry(concept.deepCopy(),anomalies.assess(concept.get("intervals")));
        require(last.compareTo(entry.iri())<0,"CODELIST_INDEX_ORDER");
        last=entry.iri();
        entries.put(last,entry);
      }
    }
    require(entries.size()==manifest.get("conceptCount").asLong(),"CODELIST_INCOMPLETE");
    var summary=manifest.get("anomalies");
    require(summary.get("emptyIntervals").asLong()==anomalies.empty
        && summary.get("invalidIntervals").asLong()==anomalies.invalid
        && summary.get("multiplePositive").asLong()==anomalies.multiple,"CODELIST_ANOMALIES");
    require(snapshotHash(manifest,pages).equals(manifest.get("snapshotHash").textValue()),"CODELIST_SNAPSHOT_HASH");
    return entries;
  }

  static String snapshotHash(JsonNode manifest,JsonNode pages) {
    var snapshot=JSON.createObjectNode();
    for (String key:List.of("schemeIri","edition","revisionId")) snapshot.set(key,manifest.required(key));
    var concepts=snapshot.putArray("concepts");
    for (var page:pages) page.required("concepts").forEach(concepts::add);
    return hash(snapshot);
  }
}
