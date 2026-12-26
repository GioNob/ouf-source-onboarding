package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.apache.commons.csv.CSVRecord;

/**
 * Which rows of a file enter. A file is a container: a row that cannot be an object stays out with its reason,
 * and the others go on. Only this class decides. The other modules read the outcome in the rowGroups of the asset.
 */
final class RowCsvRows {
  static final String ALL="CSV_ALL_ROWS_QUARANTINED", REDUNDANT="KEY_UNIQUENESS_OR_MINIMALITY",
      INCOMPLETE="KEY_INCOMPLETE";

  private final Reading reading;
  private final ArrayNode outcome;

  private RowCsvRows(Reading reading,ArrayNode outcome) {
    this.reading=reading;
    this.outcome=outcome;
  }

  /** For each row the group of the plan, or a code that begins with "!", which no group can have. */
  ArrayNode outcome() { return outcome; }
  /** The rows that explain KEY_REPEATED, this one included, and the one already inside for IDENTICAL_COPY. */
  Map<Integer,List<Integer>> related() { return Collections.unmodifiableMap(reading.related); }
  /** The rows that differ in nothing, by key: the only question about a key for the person. */
  List<Twins> twins() { return List.copyOf(reading.twins); }
  /** False when the file, with no row waiting, does not need every column of a key. */
  boolean minimal() { return reading.minimal; }
  /** The same rows in one entry for each key that the person may confirm. The page and the agent ask the same. */
  List<Identical> identical() {
    var byKey=new LinkedHashMap<List<String>,List<List<Integer>>>();
    for (var same:reading.twins) {
      var code=Code.of(outcome.get(same.rows().getFirst()).textValue());
      if (code==null || code==Code.KEY_REPEATED) byKey.computeIfAbsent(same.key(),x->new ArrayList<>()).add(same.rows());
    }
    var out=new ArrayList<Identical>();
    byKey.forEach((key,sets)->out.add(new Identical(key,sets,reading.choices.guaranteed().contains(key))));
    return out;
  }
  /** What changes with each answer, judging the same rows again with the other one. */
  List<Question> questions(int limit) { return identical().stream().limit(limit).map(reading::question).toList(); }
  /** What the agent should read once, because another choice would let more rows in. Counted on the whole file. */
  List<Better> better() { return reading.better(); }

  enum Code {
    COLUMN_COUNT(true,"Numero di celle diverso dall’intestazione"),
    HEADER_REPEATED(true,"Intestazione ripetuta dentro il file"),
    NOT_A_RECORD(false,"Hai indicato che non è un dato"),
    NO_GROUP(true,"Nessuna regola riguarda questa riga"),
    KEY_MISSING(true,"Manca il codice che la identifica"),
    KEY_REPEATED(true,"Stesso codice di altre righe"),
    NODE_KEY_MISSING(true,"Manca il codice di un elemento collegato"),
    IDENTICAL_COPY(false,"Copia identica di una riga già inclusa");

    final String id="!"+name();
    /** In quarantine: it waits for a correction. The others are out by a decision, or already inside. */
    final boolean held;
    final String text;
    private static final Map<String,Code> IDS=new HashMap<>();
    static { for (var code:values()) IDS.put(code.id,code); }

    Code(boolean held,String text) { this.held=held; this.text=text; }

    /** Null for a group of the plan. */
    static Code of(String outcome) { return IDS.get(outcome); }
  }

  /** Rows with the same key and the same spelling in every column of the file, published or not. */
  record Twins(List<String> key,List<Integer> rows) {}

  /** @param confirmed whether the person has said that the source assigns this key */
  record Identical(List<String> key,List<List<Integer>> sets,boolean confirmed) {
    int rows() { return sets.stream().mapToInt(List::size).sum(); }
  }

  /** @param entered the rows of the whole file that enter with this answer */
  record Answer(String effect,int entered) {}

  /**
   * One question about a key, without the sentence that asks it.
   *
   * @param alternative the column that would let more rows in, or null
   * @param rows the rows it is about
   * @param groups the groups of rows with the same key among them
   * @param confirmed what the person has already answered, or null if nothing is kept
   * @param page whether only the person can answer, on the trusted page
   */
  record Question(String code,List<String> key,String alternative,int rows,int groups,Boolean confirmed,boolean page,
                  Answer yes,Answer no) {}

  /** Why the text of a row does not fit the table, or null. No cell of such a row is used: its columns are unknown. */
  static Code unreadable(CSVRecord row,List<String> header) {
    int width=header.size();
    if (row.size()<width || CsvFormatAdapter.overflow(row,width)) return Code.COLUMN_COUNT;
    if (width<2) return null;
    for (int i=0;i<width;i++) if (!CellWhitespace.trim(row.get(i)).equals(CellWhitespace.trim(header.get(i)))) return null;
    return Code.HEADER_REPEATED;
  }

  /** What a person approves about the rows: their own choices and, row by row, what enters. The one form for every fingerprint. */
  static void bind(ObjectNode configuration,RowCsvChoices choices,String outcomeHash) {
    if (outcomeHash==null) return; // The model did not pass: there is nothing to approve yet.
    configuration.putObject("rows").put("outcome",outcomeHash).set("choices",choices.json());
  }

  record Counts(int rows,int entered,int excluded,Map<Code,Integer> codes) {
    int held() { return codes.entrySet().stream().filter(e->e.getKey().held).mapToInt(Map.Entry::getValue).sum(); }

    ObjectNode json() {
      var out=JSON.createObjectNode().put("rows",rows).put("entered",entered).put("held",held()).put("excluded",excluded);
      var each=out.putObject("codes");
      codes.forEach((code,n)->each.put(code.id,n));
      return out;
    }
  }

  static Counts counts(JsonNode plan,JsonNode outcome) {
    var included=included(plan);
    var codes=new EnumMap<Code,Integer>(Code.class);
    int entered=0,excluded=0;
    for (var id:outcome) {
      var code=Code.of(id.asText());
      if (code!=null) codes.merge(code,1,Integer::sum);
      else if (included.contains(id.asText())) entered++;
      else excluded++;
    }
    return new Counts(outcome.size(),entered,excluded,codes);
  }

  /** Whether there may be a question about identical rows. */
  static boolean repeated(JsonNode outcome) {
    for (var id:outcome) if (Code.KEY_REPEATED.id.equals(id.textValue()) || Code.IDENTICAL_COPY.id.equals(id.textValue())) return true;
    return false;
  }

  static Set<String> included(JsonNode plan) {
    var included=new HashSet<String>();
    for (var group:plan.path("groups"))
      if ("INCLUDE".equals(group.path("action").asText())) included.add(group.required("id").asText());
    return included;
  }

  /** The same table, without the cells of the rows that stay out: their values are nobody's question. */
  static ObjectNode entering(JsonNode plan,JsonNode columns,JsonNode outcome) {
    var included=included(plan);
    var out=JSON.createObjectNode();
    for (var column:columns.properties()) {
      var cells=out.putArray(column.getKey());
      for (int i=0;i<outcome.size();i++) {
        if (included.contains(outcome.get(i).asText())) cells.add(column.getValue().required(i));
        else cells.addNull();
      }
    }
    return out;
  }

  /**
   * The counts of a vocabulary, and the sentences made of them, over the rows that enter only.
   * The rows out were sent without cells: they are among the missing.
   */
  static void onlyEntering(ObjectNode summary,int out) {
    var rows=(ObjectNode)summary.get("rows");
    var distinct=(ObjectNode)summary.get("distinct");
    long missing=rows.path("missing").asLong()-out;
    if (out==0 || missing<0) return;
    rows.put("total",rows.get("total").asLong()-out).put("missing",missing);
    if (missing==0) distinct.put("total",distinct.get("total").asLong()-distinct.path("missing").asLong()).put("missing",0);
    if (summary.has("explanation")) CodelistCsvV2.describe(summary);
  }

  /**
   * One pass in the order of the codes: the first case that applies to a row is its reason.
   *
   * @param cells every column of the file, also those the plan leaves out
   * @param unreadable for each row the reason of its text, or null
   */
  static RowCsvRows classify(JsonNode basis,Map<String,ArrayNode> cells,List<Code> unreadable,RowCsvChoices choices) {
    return new Reading(basis,cells,unreadable,choices).rows();
  }

  private static final class Reading {
    private final JsonNode basis,plan;
    private final List<Code> unreadable;
    private final Map<String,JsonNode> leaves,groups;
    private final Map<String,ArrayNode> cells;
    private final RowCsvChoices choices;
    private final Code[] codes;
    private final JsonNode[] member;
    private final Map<Integer,List<Integer>> related=new HashMap<>();
    private final List<Twins> twins=new ArrayList<>();
    private final List<List<Integer>> copies=new ArrayList<>();
    private record Needed(int size,Set<List<Object>> tuples) {}
    private final List<Needed> needed=new ArrayList<>();
    private boolean minimal=true;

    Reading(JsonNode basis,Map<String,ArrayNode> cells,List<Code> unreadable,RowCsvChoices choices) {
      this.basis=basis;
      this.unreadable=unreadable;
      plan=basis.path("plan");
      leaves=RowModel.index(plan.path("leaves"),"field");
      groups=RowModel.index(plan.path("groups"),"id");
      this.cells=cells;
      this.choices=choices;
      codes=unreadable.toArray(new Code[0]);
      member=new JsonNode[codes.length];
    }

    RowCsvRows rows() {
      for (int i:choices.notRecords()) require(i<codes.length && codes[i]==null,RowCsvChoices.INVALID);
      for (int i:choices.notRecords()) codes[i]=Code.NOT_A_RECORD;
      partition();
      for (var group:groups.values()) if ("INCLUDE".equals(group.path("action").asText())) records(group);
      // Before any choice, as Semantic does. A row that waits may be the one that needs every column.
      if (choices.isEmpty() && Arrays.stream(codes).noneMatch(code->code!=null && code.held)) needed.forEach(this::minimal);
      needed.clear();
      // Semantic has read only the first row of each repeated key. Without choices, it has judged every row that enters.
      if (!choices.isEmpty()) linked();
      for (var same:copies) {
        var first=codes[same.getFirst()];
        for (int i:same.subList(1,same.size())) {
          codes[i]=first==null?Code.IDENTICAL_COPY:first;
          if (first==null) related.put(i,List.of(same.getFirst()));
        }
        if (first==Code.KEY_REPEATED) relate(same);
      }
      var outcome=JSON.createArrayNode();
      for (int i=0;i<codes.length;i++) outcome.add(codes[i]==null?member[i].get("id").textValue():codes[i].id);
      return new RowCsvRows(this,outcome);
    }

    private void partition() {
      JsonNode fallback=null;
      boolean records=false;
      var conditions=new IdentityHashMap<JsonNode,Set<String>>();
      for (var group:groups.values()) {
        String reason=group.path("reason").asText();
        require(!reason.isBlank() && !reason.startsWith("!") && !group.path("id").asText().startsWith("!"),"GROUP_REASON");
        records|="INCLUDE".equals(group.path("action").asText());
        if (group.path("when").isEmpty()) {
          require(fallback==null,"DUPLICATE_DEFAULT");
          fallback=group;
        }
        for (var condition:group.path("when")) {
          require(included(condition.path("field").asText()),"EXCLUDED_CONDITION");
          conditions.put(condition,RowModel.strings(condition.get("in")));
        }
      }
      require(records,"NO_RECORD_GROUP");
      for (int i=0;i<codes.length;i++) {
        if (codes[i]!=null) continue;
        for (var group:groups.values()) {
          if (group==fallback) continue;
          boolean matches=true;
          for (var condition:group.get("when")) {
            var value=cells.get(condition.get("field").asText()).get(i);
            if (!value.isTextual() || !conditions.get(condition).contains(value.textValue())) matches=false;
          }
          if (matches) {
            require(member[i]==null,"GROUP_OVERLAP");
            member[i]=group;
          }
        }
        if (member[i]==null) member[i]=fallback;
        if (member[i]==null) codes[i]=Code.NO_GROUP;
      }
    }

    private boolean included(String field) {
      return cells.containsKey(field) && "INCLUDE".equals(leaves.get(field).path("action").asText());
    }

    private void records(JsonNode group) {
      var key=new ArrayList<String>();
      for (var field:group.path("key")) key.add(field.asText());
      for (var field:key) require(included(field),"RECORD_KEY");
      var first=new HashMap<List<Object>,Integer>();
      var repeated=new LinkedHashMap<Integer,List<Integer>>();
      for (int i=0;i<codes.length;i++) {
        if (codes[i]!=null || member[i]!=group) continue;
        if (!key.isEmpty()) {
          var tuple=tuple(key,i);
          if (tuple.contains(null)) {
            codes[i]=Code.KEY_MISSING;
            continue;
          }
          var before=first.putIfAbsent(tuple,i);
          if (before!=null) repeated.computeIfAbsent(before,x->new ArrayList<>(List.of(before))).add(i);
        }
        if (unlinked(i)) codes[i]=Code.NODE_KEY_MISSING;
      }
      for (var same:repeated.values()) {
        boolean one=oneEnters(same);
        if (one) twins.add(new Twins(List.copyOf(key),List.copyOf(same)));
        if (one && choices.guaranteed().contains(key)) copies.add(same);
        else hold(same);
      }
      if (key.size()>1) needed.add(new Needed(key.size(),first.keySet()));
    }

    /**
     * The only rule about rows with the same key: one of them enters, once the person says that the source assigns it.
     * If it never applies, all of them wait and nobody is asked, neither on the page nor in the chat.
     */
    private boolean oneEnters(List<Integer> same) { return identical(same); }

    private Question question(Identical one) {
      var other=new HashSet<>(choices.guaranteed());
      if (one.confirmed()) other.remove(one.key());
      else other.add(one.key());
      int now=entered(codes,member);
      int then=counts(plan,classify(basis,cells,unreadable,new RowCsvChoices(choices.notRecords(),other)).outcome()).entered();
      return new Question("IDENTICAL_ROWS",one.key(),null,one.rows(),one.sets().size(),one.confirmed(),true,
          new Answer("ONE_ROW_PER_GROUP",one.confirmed()?now:then),new Answer("ALL_HELD",one.confirmed()?then:now));
    }

    private static int entered(Code[] codes,JsonNode[] member) {
      int n=0;
      for (int i=0;i<codes.length;i++) if (codes[i]==null && "INCLUDE".equals(member[i].path("action").asText())) n++;
      return n;
    }

    private boolean identical(List<Integer> same) {
      int first=same.getFirst();
      for (var column:cells.values()) for (int i:same) if (!column.get(i).equals(column.get(first))) return false;
      return true;
    }

    private void hold(List<Integer> same) {
      for (int i:same) codes[i]=Code.KEY_REPEATED;
      relate(same);
    }

    // One list for all of them: a wrong key may give the same value to the whole file.
    private void relate(List<Integer> same) {
      for (int i:same) related.putIfAbsent(i,same);
    }

    private void minimal(Needed key) {
      for (int skip=0;skip<key.size();skip++) {
        var reduced=new HashSet<List<Object>>();
        for (var tuple:key.tuples()) {
          var rest=new ArrayList<>(tuple);
          rest.remove(skip);
          reduced.add(rest);
        }
        if (reduced.size()==key.tuples().size()) minimal=false;
      }
    }

    private List<Object> tuple(List<String> key,int row) {
      var tuple=new ArrayList<Object>(key.size());
      for (var field:key) {
        var cell=cells.get(field).get(row);
        tuple.add(RowKeyPart.blank(cell)?null:RowKeyPart.of(cell,leaves.get(field).path("reader").asText()));
      }
      return tuple;
    }

    private boolean unlinked(int row) {
      for (var node:plan.path("nodes")) for (var step:node.path("path")) if (missing(step,row)) return true;
      return false;
    }

    /** A linked object without its whole key. An optional one may be absent, never incomplete. */
    private boolean missing(JsonNode step,int row) {
      int missing=0;
      for (var field:step.path("key")) {
        require(included(field.asText()),"NODE_KEY");
        if (RowKeyPart.blank(cells.get(field.asText()).get(row))) missing++;
      }
      return missing>0 && !(missing==step.get("key").size() && step.path("optionalKey").asBoolean() && !step.has("recordGroup"));
    }

    /**
     * Two rows that enter cannot be the same linked object. All the steps look at the same rows, those that entered
     * before this check: holding a row never lets another in and never creates a new collision, so one pass is enough.
     */
    private void linked() {
      var held=new TreeSet<Integer>();
      var out=new HashSet<Integer>();
      for (var same:copies) out.addAll(same.subList(1,same.size()));
      for (var node:plan.path("nodes")) for (var step:node.path("path")) {
        if (step.has("recordGroup") || step.path("key").isEmpty()) continue;
        var key=new ArrayList<String>();
        for (var field:step.get("key")) key.add(field.asText());
        var first=new HashMap<List<Object>,Integer>();
        var repeated=new LinkedHashMap<Integer,List<Integer>>();
        for (int i=0;i<codes.length;i++) {
          if (codes[i]!=null || out.contains(i) || !"INCLUDE".equals(member[i].path("action").asText())) continue;
          var tuple=tuple(key,i);
          if (tuple.contains(null)) continue;
          var before=first.putIfAbsent(tuple,i);
          if (before!=null) repeated.computeIfAbsent(before,x->new ArrayList<>(List.of(before))).add(i);
        }
        for (var same:repeated.values()) {
          held.addAll(same);
          relate(same);
        }
      }
      for (int i:held) codes[i]=Code.KEY_REPEATED;
    }

    List<Better> better() {
      var out=new ArrayList<Better>();
      int inside=entered(codes,member);
      for (var group:groups.values()) if ("INCLUDE".equals(group.path("action").asText()) && !group.path("key").isEmpty()) {
        var rows=new ArrayList<Integer>();
        int entered=0,waiting=0;
        for (int i=0;i<codes.length;i++) if (member[i]==group) {
          rows.add(i);
          if (codes[i]==null) entered++;
          if (codes[i]==Code.KEY_MISSING || codes[i]==Code.KEY_REPEATED) waiting++;
        }
        if (waiting==0) continue;
        var key=new ArrayList<String>();
        for (var field:group.get("key")) key.add(field.asText());
        rows.removeIf(this::unlinked);
        String best=null;
        int most=entered;
        for (var field:cells.keySet()) {
          int n=key.contains(field)?0:distinguished(field,rows);
          if (n>most) {
            best=field;
            most=n;
          }
        }
        if (best!=null) out.add(new Better(new Question(REDUNDANT,List.copyOf(key),best,waiting,repeated(group,key),null,false,
            new Answer("SAME_PROPOSAL",inside),new Answer("ALTERNATIVE_KEY",inside-entered+most)),"Con la chiave «"+String.join("» e «",key)+"» entrano "+entered+" righe su "
            +codes.length+". Con «"+best+"» ne entrerebbero "+most+". Chiedi alla persona quale delle due è assegnata a ogni riga "
            +"dalla fonte. Se la chiave è giusta, presenta di nuovo la stessa proposta: le altre righe restano in quarantena."));
      }
      int absent=0,entering=0;
      var again=new HashSet<Integer>();
      for (var same:copies) again.addAll(same.subList(1,same.size()));
      var optional=new LinkedHashSet<String>();
      for (int i=0;i<codes.length;i++) if (codes[i]==Code.NODE_KEY_MISSING && absent(i)) {
        absent++;
        if (!again.contains(i)) entering++;
        for (var node:plan.path("nodes")) for (var step:node.path("path")) if (missing(step,i))
          for (var field:step.get("key")) optional.add(field.asText());
      }
      if (absent>0) out.add(new Better(new Question(INCOMPLETE,List.copyOf(optional),null,absent,0,null,false,
          new Answer("OPTIONAL_KEY",inside+entering),new Answer("SAME_PROPOSAL",inside)),(absent==1?"In 1 riga manca":"In "+absent+" righe manca")
          +" il codice di un elemento collegato. Se quell’elemento può mancare davvero, rendi facoltativa la sua chiave: "
          +"così entrano anche quelle righe. Se è obbligatorio, presenta di nuovo la stessa proposta: restano in quarantena."));
      return out;
    }

    private int repeated(JsonNode group,List<String> key) {
      var seen=new HashSet<List<Object>>();
      for (int i=0;i<codes.length;i++) if (member[i]==group && codes[i]==Code.KEY_REPEATED) seen.add(tuple(key,i));
      return seen.size();
    }

    /** How many of these rows the column alone would identify. */
    private int distinguished(String field,List<Integer> rows) {
      var seen=new HashMap<Object,Integer>();
      String reader=leaves.get(field).path("reader").asText();
      for (int i:rows) {
        var cell=cells.get(field).get(i);
        if (!RowKeyPart.blank(cell)) seen.merge(RowKeyPart.of(cell,reader),1,Integer::sum);
      }
      return (int)seen.values().stream().filter(n->n==1).count();
    }

    /** Every linked object that this row lacks could be optional, and is absent as a whole. */
    private boolean absent(int row) {
      for (var node:plan.path("nodes")) for (var step:node.path("path")) if (missing(step,row)) {
        if (step.has("recordGroup")) return false;
        for (var field:step.get("key")) if (!RowKeyPart.blank(cells.get(field.asText()).get(row))) return false;
      }
      return true;
    }
  }

  /** The code of the question is one of those the agent can already correct. */
  record Better(Question question,String message) {
    String code() { return question.code(); }
  }
}
