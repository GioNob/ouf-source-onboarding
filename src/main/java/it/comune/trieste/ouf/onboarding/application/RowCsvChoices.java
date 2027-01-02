package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.springframework.http.HttpStatus;

/**
 * What the person said about the rows of one file: which ones are not data, and which keys the source guarantees.
 * It never changes the plan. It is part of what the person approves and of every reading of the file.
 *
 * @param notRecords positions among the rows of the file, from zero
 * @param guaranteed the columns of each key, in the order of the plan. A plan with another key has no answer yet.
 */
public record RowCsvChoices(SortedSet<Integer> notRecords,Set<List<String>> guaranteed) {
  static final RowCsvChoices NONE=new RowCsvChoices(new TreeSet<>(),Set.of());
  static final String INVALID="CSV_ROW_CHOICE_INVALID";

  public RowCsvChoices {
    notRecords=Collections.unmodifiableSortedSet(new TreeSet<>(notRecords));
    guaranteed=Set.copyOf(guaranteed);
  }

  boolean isEmpty() { return notRecords.isEmpty() && guaranteed.isEmpty(); }

  /** Only the answers that still have a question: a key that the plan no longer has is forgotten. */
  RowCsvChoices of(JsonNode basis) {
    var keys=keys(basis);
    return keys.containsAll(guaranteed)?this
        :new RowCsvChoices(notRecords,guaranteed.stream().filter(keys::contains).collect(java.util.stream.Collectors.toSet()));
  }

  static Set<List<String>> keys(JsonNode basis) {
    var keys=new LinkedHashSet<List<String>>();
    for (var group:basis.at("/plan/groups"))
      if ("INCLUDE".equals(group.path("action").asText()) && group.has("key")) keys.add(List.copyOf(names(group.get("key"))));
    return keys;
  }

  private static List<String> names(JsonNode key) {
    var names=new ArrayList<String>();
    for (var name:key) names.add(name.asText());
    return names;
  }

  ObjectNode json() {
    var out=JSON.createObjectNode();
    var rows=out.putArray("notRecords");
    notRecords.forEach(rows::add);
    var keys=out.putArray("guaranteed");
    guaranteed.stream().sorted(Comparator.comparing(List::toString)).forEach(key->{
      var item=keys.addArray();
      key.forEach(item::add);
    });
    return out;
  }

  static RowCsvChoices parse(JsonNode saved) {
    if (saved==null) return NONE;
    var rows=new TreeSet<Integer>();
    for (var row:saved.required("notRecords")) rows.add(row.intValue());
    var keys=new HashSet<List<String>>();
    for (var key:saved.required("guaranteed")) keys.add(names(key));
    return new RowCsvChoices(rows,keys);
  }

  /** The choices in force on a practice. */
  static RowCsvChoices load(org.springframework.jdbc.core.simple.JdbcClient db,UUID practice) {
    return db.sql("select choices from ouf_onboarding.csv_row_choice where practice_id=:p order by revision desc limit 1")
        .param("p",practice).query(String.class).optional().map(RowCsvChoices::document).orElse(NONE);
  }

  static RowCsvChoices document(String saved) {
    return saved==null?NONE:parse(RowJson.parse(saved.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  /** Cards replace all choices. On a refusal only the keys in versions are being answered. */
  public record Command(String configurationHash,int expectedVersion,UUID key,RowCsvChoices choices,
                        Map<List<String>,Integer> versions) implements RowCsvAccess.ReviewCommand {}

  /** @param limits those of this installation: a person may take away almost every row of the longest file */
  public static Command parseCommand(byte[] bytes,CsvLimits limits) {
    if (bytes.length>limits.maxRows()*9L+65536) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,INVALID,INVALID);
    try {
      var body=RowJson.parse(bytes);
      var hash=body.path("configurationHash").asText("");
      var key=body.path("commandKey").asText("");
      var version=body.path("expectedVersion");
      require(body.size()==(body.has("versions")?6:5) && hash.matches("sha256:[a-f0-9]{64}") && version.isInt() && version.intValue()>0
          && key.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
          && body.path("notRecords").isArray() && body.path("guaranteed").isArray() && body.get("guaranteed").size()<=128,INVALID);
      var rows=new TreeSet<Integer>();
      for (var row:body.get("notRecords")) require(row.isInt() && row.intValue()>=0 && rows.add(row.intValue()),INVALID);
      var keys=new HashSet<List<String>>();
      for (var item:body.get("guaranteed")) {
        require(item.isArray() && !item.isEmpty() && item.size()<=3,INVALID);
        for (var name:item) require(name.isTextual(),INVALID);
        require(keys.add(names(item)),INVALID);
      }
      var versions=new LinkedHashMap<List<String>,Integer>();
      if (body.has("versions")) {
        var changes=body.get("versions");
        require(changes.isArray() && !changes.isEmpty() && changes.size()<=128,INVALID);
        for (var change:changes) {
          var fields=change.path("key");
          var expected=change.path("version");
          require(change.size()==2 && fields.isArray() && !fields.isEmpty() && fields.size()<=3
              && expected.isInt() && expected.intValue()>=0,INVALID);
          for (var field:fields) require(field.isTextual(),INVALID);
          require(versions.put(names(fields),expected.intValue())==null,INVALID);
        }
        require(rows.isEmpty() && versions.keySet().containsAll(keys),INVALID);
      }
      return new Command(hash,version.intValue(),UUID.fromString(key),new RowCsvChoices(rows,keys),Map.copyOf(versions));
    } catch (IllegalArgumentException invalid) {
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,INVALID,INVALID);
    }
  }
}
