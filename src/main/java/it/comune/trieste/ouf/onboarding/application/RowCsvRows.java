package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.application.RowKeyPart.Part;
import it.comune.trieste.ouf.onboarding.application.RowKeyPart.Tuple;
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
  /** NO_GROUP before partition means that even one row could not be sent. */
  BitSet oversized() { return (BitSet)reading.oversized.clone(); }
  /** The original partition, including the group of a held row with a readable key. */
  JsonNode member(int ordinal) { return reading.member[ordinal]; }
  /** The rows that explain KEY_REPEATED, this one included, and the one already inside for IDENTICAL_COPY. */
  Map<Integer,List<Integer>> related() { return Collections.unmodifiableMap(reading.related); }
  /** The rows that differ in nothing, by key: the only question about a key for the person. */
  List<Twins> twins() { return List.copyOf(reading.twins); }
  /** One conversion error per field and one ownership conflict per linked step. */
  List<String> issues() { return List.copyOf(reading.issues); }
  Relations relations() { return reading.relations; }
  /** False when a population without pending rows does not need every column of a key. */
  boolean minimal() { return reading.minimal; }
  private volatile List<Identical> questions;
  /** The same rows in one entry for each key that the person may confirm. The page and the agent ask the same. */
  List<Identical> identical() {
    if (questions!=null) return questions;
    var byKey=new LinkedHashMap<List<String>,List<List<Integer>>>();
    for (var same:reading.twins) byKey.computeIfAbsent(same.key(),x->new ArrayList<>()).add(same.rows());
    var out=new ArrayList<Identical>();
    int entered=counts(reading.plan,outcome).entered();
    byKey.forEach((key,sets)->{
      boolean confirmed=reading.choices.guaranteed().contains(key);
      sets.removeIf(set->!reading.complete.get(set.getFirst()));
      if (sets.isEmpty()) return;
      int yes=reading.confirmed(confirmed?List.of():sets,entered);
      if (yes>0) out.add(new Identical(key,List.copyOf(sets),confirmed,yes));
    });
    return questions=List.copyOf(out);
  }
  /** Declining removes the one representative of each confirmed set. */
  List<Question> questions(int limit) {
    int entered=counts(reading.plan,outcome).entered();
    return identical().stream().limit(limit).map(one->new Question("IDENTICAL_ROWS",one.key(),null,one.rows(),one.sets().size(),one.confirmed(),true,
          new Answer("ONE_ROW_PER_GROUP",one.yesEntered()),
          new Answer("ALL_HELD",one.confirmed()?entered-one.sets().size():entered))).toList();
  }
  /** What the agent should read once, because another choice would let more rows in. Counted on the whole file. */
  List<Better> better() { return reading.better(counts(reading.plan,outcome).entered()); }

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
  record Identical(List<String> key,List<List<Integer>> sets,boolean confirmed,int yesEntered) {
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

  /** One occurrence per admitted source and recordGroup step. A versioned list shares LOT keys across groups. */
  record Relations(long total,long missing,long ambiguous,long otherGroup) {
    static final Relations NONE=new Relations(0,0,0,0);

    void describe(ObjectNode counts,boolean versioned) {
      if (total==0) return;
      long absent=versioned?missing:missing+otherGroup;
      var groups=counts.putObject("relations").put("total",total).put("held",absent+ambiguous).putArray("groups");
      if (absent>0) groups.addObject().put("code","NO_MATCH").put("count",absent)
          .put("text","Manca la riga di destinazione tra quelle che entrano");
      if (ambiguous>0) groups.addObject().put("code","MULTIPLE_MATCHES").put("count",ambiguous)
          .put("text","Più righe hanno lo stesso codice di destinazione");
    }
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
   * Only the all-null tuple changes frequency. Use the original proposal, including unused routes.
   */
  static ObjectNode nullTuple(JsonNode proposal,JsonNode columns,JsonNode plan,JsonNode outcome) {
    var names=new HashSet<String>();
    for (var field:proposal.path("fields")) names.add(field.required("field").asText());
    boolean dated=proposal.at("/validity/field").isTextual();
    if (dated) names.add(proposal.at("/validity/field").asText());
    var groups=included(plan);
    int admitted=0;
    rows: for (int i=0;i<outcome.size();i++) if (groups.contains(outcome.get(i).asText())) {
      for (var name:names) if (!columns.required(name).required(i).isNull()) continue rows;
      admitted++;
    }
    return JSON.createObjectNode().put("frequency",admitted)
        .put("category",dated?(CodelistCsvV2.third(proposal)?"negative":"unmatched"):"missing");
  }

  static void onlyEntering(ObjectNode summary,int out,JsonNode tuple) {
    if (out==0) return;
    var rows=(ObjectNode)summary.get("rows");
    var distinct=(ObjectNode)summary.get("distinct");
    String category=tuple==null?"missing":tuple.required("category").asText();
    if (rows.path(category).asLong()<out) return; // No coverage in an unverified response.
    rows.put("total",rows.get("total").asLong()-out).put(category,rows.get(category).asLong()-out);
    if (tuple==null?rows.get(category).asLong()==0:tuple.required("frequency").asInt()==0)
      distinct.put("total",distinct.get("total").asLong()-1).put(category,distinct.get(category).asLong()-1);
    if ("VERIFIED_PARTIAL".equals(summary.path("status").asText()) && rows.path("unmatched").asLong()==0
        && rows.path("negative").asLong()==0 && rows.path("doubt").asLong()==0) summary.put("status","VERIFIED");
    if (summary.has("explanation")) CodelistCsvV2.describe(summary);
  }

  /**
   * One pass in the order of the codes: the first case that applies to a row is its reason.
   *
   * @param cells every column of the file, also those the plan leaves out
   * @param unreadable for each row the reason of its text, or null
   */
  static RowCsvRows classify(JsonNode basis,Map<String,ArrayNode> cells,List<Code> unreadable,RowCsvChoices choices) {
    return classify(basis,cells,unreadable,choices,Map.of());
  }

  static RowCsvRows classify(JsonNode basis,Map<String,ArrayNode> cells,List<Code> unreadable,RowCsvChoices choices,
                             Map<Integer,Map<String,String>> masked) {
    return new Reading(basis,cells,unreadable,choices,masked).rows();
  }

  private static final class Reading {
    private final JsonNode basis,plan;
    private final Map<String,JsonNode> leaves,groups;
    private final Map<String,ArrayNode> cells;
    private final RowCsvChoices choices;
    private final Code[] codes;
    private final JsonNode[] member;
    private final Map<Integer,List<Integer>> related=new HashMap<>();
    private final List<Twins> twins=new ArrayList<>();
    private final List<List<Integer>> copies=new ArrayList<>();
    private final List<String> issues=new ArrayList<>();

    private record Origin(int row,List<String> fields) {}

    /** A scope contains every included group of records, irrespective of class or column names. */
    private static final class Population {
      final Map<Tuple,Origin> first=new HashMap<>();
      final Set<String> candidates=new LinkedHashSet<>();
      int pending;

      boolean minimal(int released) {
        if (pending>released) return true;
        for (String field:candidates) if (removable(field)) return false;
        return true;
      }

      private boolean removable(String field) {
        var reduced=new HashSet<Tuple>();
        for (var entry:first.entrySet()) {
          var fields=entry.getValue().fields();
          int position=fields.size()>1?fields.indexOf(field):-1;
          var tuple=entry.getKey();
          if (!reduced.add(position<0?tuple:tuple.without(position))) return false;
        }
        return true;
      }
    }
    private final Map<JsonNode,Population> byGroup=new IdentityHashMap<>();
    private final Map<JsonNode,List<String>> keys=new IdentityHashMap<>();
    private final Map<JsonNode,List<Integer>> members=new IdentityHashMap<>();
    private final Map<Integer,List<Integer>> repeated=new LinkedHashMap<>();
    private final BitSet complete=new BitSet(), oversized=new BitSet();
    private final boolean numbered;
    private final BitSet needsRecordKey=new BitSet();
    private final BitSet optionalLinks=new BitSet();
    private boolean optionalConflict;
    private final Tuple[] identities;
    private boolean unattributed;
    private boolean minimal=true;
    private Relations relations=Relations.NONE;

    // Private evidence for exact row comparisons only, never for keys or published hashes.
    private final Map<Integer,Map<String,String>> masked;

    Reading(JsonNode basis,Map<String,ArrayNode> cells,List<Code> unreadable,RowCsvChoices choices,
            Map<Integer,Map<String,String>> masked) {
      this.masked=masked;
      this.basis=basis;
      numbered=RowCsvNumbers.numbered(basis);
      plan=basis.path("plan");
      leaves=RowModel.index(plan.path("leaves"),"field");
      groups=RowModel.index(plan.path("groups"),"id");
      this.cells=cells;
      this.choices=choices;
      codes=unreadable.toArray(new Code[0]);
      for (int i=0;i<codes.length;i++) if (codes[i]==Code.NO_GROUP) oversized.set(i);
      member=new JsonNode[codes.length];
      identities=new Tuple[codes.length];
    }

    RowCsvRows rows() {
      for (int i:choices.notRecords()) require(i<codes.length && codes[i]==null,RowCsvChoices.INVALID);
      for (int i:choices.notRecords()) codes[i]=Code.NOT_A_RECORD;
      partition();
      records();
      for (var same:copies) {
        var first=codes[same.getFirst()];
        for (int i:same.subList(1,same.size())) {
          codes[i]=first==null?Code.IDENTICAL_COPY:first;
          if (first==null) related.put(i,List.of(same.getFirst()));
        }
        if (first==Code.KEY_REPEATED) relate(same);
      }
      if (issues.isEmpty()) relations=references();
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
      // Index the first condition. Only matching groups can require more comparisons.
      var index=new LinkedHashMap<String,Map<String,List<JsonNode>>>();
      for (var group:groups.values()) if (group!=fallback) {
        var first=group.get("when").get(0);
        var values=index.computeIfAbsent(first.get("field").asText(),f->new HashMap<>());
        for (String value:conditions.get(first)) values.computeIfAbsent(value,v->new ArrayList<>()).add(group);
      }
      for (int i=0;i<codes.length;i++) {
        if (codes[i]!=null) continue;
        for (var field:index.entrySet()) {
          var value=cells.get(field.getKey()).get(i).textValue();
          if (value==null) continue;
          for (var group:field.getValue().getOrDefault(value,List.of())) {
            boolean matches=true;
            var when=group.get("when");
            for (int j=1;j<when.size();j++) {
              var condition=when.get(j);
              var cell=cells.get(condition.get("field").asText()).get(i);
              if (!cell.isTextual() || !conditions.get(condition).contains(cell.textValue())) {
                matches=false;
                break;
              }
            }
            if (matches) {
              require(member[i]==null,"GROUP_OVERLAP");
              member[i]=group;
            }
          }
        }
        if (member[i]==null) member[i]=fallback;
        if (member[i]==null) codes[i]=Code.NO_GROUP;
      }
    }

    private boolean included(String field) {
      return cells.containsKey(field) && "INCLUDE".equals(leaves.get(field).path("action").asText());
    }

    private void records() {
      var populations=new LinkedHashMap<String,Population>();
      for (var group:groups.values()) if ("INCLUDE".equals(group.path("action").asText())) {
        var key=names(group.path("key"));
        for (var field:key) require(included(field),"RECORD_KEY");
        keys.put(group,key);
        members.put(group,new ArrayList<>());
        byGroup.put(group,populations.computeIfAbsent(group.path("scope").asText(),s->new Population()));
      }
      var owners=new int[codes.length];
      for (int i=0;i<codes.length;i++) {
        if (codes[i]==Code.NOT_A_RECORD) continue;
        var group=member[i];
        if (group==null || empty(i)) unattributed=true;
        var population=byGroup.get(group);
        if (population==null) continue;
        members.get(group).add(i);
        var key=keys.get(group);
        owners[i]=i;
        if (!key.isEmpty()) {
          if (missing(key,i)) {
            codes[i]=Code.KEY_MISSING;
            if (!unlinked(i)) needsRecordKey.set(i);
            continue;
          }
          var tuple=identities[i]=tuple(key,i);
          if (tuple!=null) {
            if (key.size()>1) population.candidates.addAll(key);
            var first=population.first.putIfAbsent(tuple,new Origin(i,key));
            if (first!=null) {
              owners[i]=first.row();
              repeated.computeIfAbsent(first.row(),x->new ArrayList<>(List.of(x))).add(i);
            }
          }
        }
        if (unlinked(i) || numbered && unreadableLink(i)) {
          codes[i]=Code.NODE_KEY_MISSING;
        } else complete.set(i);
      }
      var questions=new IdentityHashMap<JsonNode,List<Twins>>();
      var duplicates=new BitSet();
      for (var same:repeated.values()) {
        same.forEach(duplicates::set);
        var group=member[same.getFirst()];
        var key=keys.get(group);
        boolean one=identical(same);
        if (one) questions.computeIfAbsent(group,g->new ArrayList<>()).add(new Twins(key,List.copyOf(same)));
        if (one && choices.guaranteed().contains(key)) copies.add(same);
        else hold(same);
      }
      // The order of the questions on the card is the order of the plan.
      for (var group:groups.values()) twins.addAll(questions.getOrDefault(group,List.of()));
      // Complete repetitions are still evidence for conversions and linked ownership.
      duplicates.and(complete);
      var invalid=invalidFields(complete,duplicates,keys.values());
      for (int i=0;i<codes.length;i++) if (codes[i]==Code.NODE_KEY_MISSING && absent(i)
          && !(numbered && unreadableLink(i))) optionalLinks.set(i);
      linked(owners,invalid);
      if (!unattributed) {
        for (int i=0;i<codes.length;i++) if (codes[i]!=null && codes[i].held) byGroup.get(member[i]).pending++;
        keys.forEach((group,key)->{
          if (!Collections.disjoint(key,invalid)) byGroup.get(group).pending++;
        });
        minimal=populations.values().stream().allMatch(p->p.minimal(0));
      }
    }

    // QUARANTINE_RELATION: use the final representatives, after holds and confirmed copies.
    // Keep the original cells and rowGroups intact for Ingestion and UDP.
    private Relations references() {
      long total=0,missing=0,ambiguous=0,otherGroup=0;
      Set<String> live=null;
      for (var node:plan.path("nodes")) for (var step:node.path("path")) if (step.has("recordGroup")) {
        // As in RowCsvCompiler, only included columns and their ancestors have projections.
        if (live==null) live=RowCsvCapacity.live(plan,Set.of());
        if (!live.contains(node.path("id").asText())) continue;
        var target=groups.get(step.get("recordGroup").asText());
        var population=byGroup.get(target);
        if (population==null) continue; // RowCsvKeyPlan rejects invalid destinations.
        var key=names(step.path("key"));
        for (int i=complete.nextSetBit(0);i>=0;i=complete.nextSetBit(i+1)) {
          if (codes[i]!=null) continue;
          total++;
          var origin=population.first.get(tuple(key,i));
          if (origin==null) missing++;
          else if (codes[origin.row()]==Code.KEY_REPEATED) ambiguous++;
          else if (codes[origin.row()]!=null) missing++;
          else if (member[origin.row()]!=target) otherGroup++;
        }
      }
      return new Relations(total,missing,ambiguous,otherGroup);
    }

    private boolean empty(int row) {
      for (var field:cells.keySet()) if (included(field) && !RowKeyPart.blank(cells.get(field).get(row))) return false;
      return true;
    }

    private boolean missing(List<String> key,int row) {
      for (var field:key) if (RowKeyPart.blank(cells.get(field).get(row))) return true;
      return false;
    }

    private static List<String> names(JsonNode key) {
      var fields=new ArrayList<String>();
      for (var field:key) fields.add(field.asText());
      return List.copyOf(fields);
    }

    private Set<String> invalidFields(BitSet complete,BitSet duplicates,Collection<List<String>> keys) {
      var components=new HashSet<String>();
      keys.forEach(components::addAll);
      for (var node:plan.path("nodes")) for (var step:node.path("path"))
        components.addAll(names(step.path("key")));
      var invalid=new HashSet<String>();
      boolean typed=RowCsvReaderBinding.present(basis);
      for (var field:cells.keySet()) {
        if (!included(field)) continue;
        var leaf=leaves.get(field);
        String reader=leaf.path("reader").asText();
        if (reader.equals("IDENTITY") || reader.equals("TEXT_NFC_TRIM_V1")) continue;
        // Ordinary properties are checked by Semantic. Repetitions must not hide a bad value.
        // Typed properties with partial coverage have their own proof and cannot serve as keys.
        boolean component=components.contains(field);
        if (!component && (typed && RowCsvReaderProofs.Reader.named(reader)!=null
            || leaf.has("constructor") || leaf.has("valueMapRef") || leaf.has("nativeList"))) continue;
        var rows=component?complete:duplicates;
        var column=cells.get(field);
        for (int i=rows.nextSetBit(0);i>=0;i=rows.nextSetBit(i+1)) {
          var cell=column.get(i);
          if (!RowKeyPart.blank(cell) && RowKeyPart.of(cell,reader)==null) {
            invalid.add(field);
            issues.add("TARGET_VALUES_INVALID");
            break;
          }
        }
      }
      return invalid;
    }

    // Confirming identical rows changes neither the partition nor the identity, conversion
    // and owner indexes. It releases just the complete sets for this key.
    private int confirmed(List<List<Integer>> sets,int entered) {
      if (!minimal || !issues.isEmpty()) return -1;
      var released=new IdentityHashMap<Population,Integer>();
      for (var set:sets) released.merge(byGroup.get(member[set.getFirst()]),set.size(),Integer::sum);
      boolean stillMinimal=unattributed || released.entrySet().stream()
          .allMatch(e->e.getKey().minimal(e.getValue()));
      int count=entered+sets.size();
      try {
        RowCsv.keys(basis,this::included,RowLocalKey.present(basis),issues,stillMinimal,count);
        return count;
      } catch (IllegalArgumentException refused) {
        return -1;
      }
    }

    private boolean identical(List<Integer> same) {
      int first=same.getFirst();
      for (int i:same) if (!Objects.equals(masked.get(i),masked.get(first))) return false;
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

    private Tuple tuple(List<String> key,int row) {
      var parts=new ArrayList<Part>(key.size());
      for (var field:key) {
        var cell=cells.get(field).get(row);
        if (RowKeyPart.blank(cell)) return null;
        String reader=leaves.get(field).path("reader").asText();
        // As in the permanent identity: the type and the value, never the spelling.
        var value=RowKeyPart.strict(cell,reader);
        if (value==null) return null;
        parts.add(new Part(RowKeyPart.type(reader),value));
      }
      return new Tuple(parts);
    }

    /** Rows without a code are judged one by one: a linked code that cannot be read holds its row and no other. */
    private boolean unreadableLink(int row) {
      for (var node:plan.path("nodes")) for (var step:node.path("path")) {
        var key=names(step.path("key"));
        if (!missing(key,row) && tuple(key,row)==null) return true;
      }
      return false;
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

    // A suggested key may split one record into two. Keep the shared links as
    // constraints on the groups involved, without rescanning the file per candidate.
    private record SharedLink(List<Integer> rows,int outside) {}
    private final Map<JsonNode,List<SharedLink>> sharedLinks=new IdentityHashMap<>();

    private void share(List<Integer> same) {
      var parts=new IdentityHashMap<JsonNode,List<Integer>>();
      for (int i:same) parts.computeIfAbsent(member[i],g->new ArrayList<>()).add(i);
      // Only a complete row can impose its current owner on another group.
      var representatives=new ArrayList<Integer>(2);
      for (int i:same) {
        if (!complete.get(i)) break;
        if (representatives.isEmpty() || member[i]!=member[representatives.getFirst()]) representatives.add(i);
        if (representatives.size()==2) break;
      }
      parts.forEach((group,rows)->{
        int outside=-1;
        for (int i:representatives) if (member[i]!=group) {
          outside=i;
          break;
        }
        sharedLinks.computeIfAbsent(group,g->new ArrayList<>()).add(new SharedLink(rows,outside));
      });
    }

    private boolean preservesOwners(JsonNode group,List<String> key) {
      for (var link:sharedLinks.getOrDefault(group,List.of())) {
        int other=link.outside();
        Tuple expected=other<0?null:identities[other];
        for (int i:link.rows()) {
          var identity=tuple(key,i);
          if (identity==null) continue;
          if (other>=0 && byGroup.get(member[other])!=byGroup.get(group)
              || expected!=null && !expected.equals(identity)) return false;
          expected=identity;
        }
      }
      return true;
    }

    /** One owner index per step. A repeated record can provide a different linked key on each row. */
    private void linked(int[] owners,Set<String> invalid) {
      var held=new BitSet();
      var out=new BitSet();
      for (var same:copies) for (int i:same.subList(1,same.size())) out.set(i);
      for (var node:plan.path("nodes")) for (var step:node.path("path")) {
        if (step.has("recordGroup") || step.path("key").isEmpty()) continue;
        var key=names(step.get("key"));
        if (!Collections.disjoint(key,invalid)) continue;
        if (numbered) {
          // Only the last step has values of its own. The others are the same object whatever the row says.
          if (step==node.get("path").get(node.get("path").size()-1)) contradictions(node.get("id").asText(),key,held);
          continue;
        }
        var owner=new HashMap<Tuple,Integer>();
        var shared=new HashMap<Integer,List<Integer>>();
        var entering=new HashMap<Tuple,Integer>();
        var repeated=new LinkedHashMap<Integer,List<Integer>>();
        boolean conflict=false;
        for (int i=complete.nextSetBit(0);i>=0;i=complete.nextSetBit(i+1)) {
          var tuple=tuple(key,i);
          if (tuple==null) continue;
          var first=owner.putIfAbsent(tuple,i);
          if (first!=null) {
            if (owners[first]!=owners[i]) conflict=true;
            shared.computeIfAbsent(first,x->new ArrayList<>(List.of(x))).add(i);
          }
          // Preserve the review of choices: quarantine only collisions between rows actually let in.
          if (choices.isEmpty() || codes[i]!=null || out.get(i)) continue;
          var before=entering.putIfAbsent(tuple,i);
          if (before!=null) repeated.computeIfAbsent(before,x->new ArrayList<>(List.of(x))).add(i);
        }
        // Rows that could enter after a change must respect existing owners too.
        // Look them up only after deciding the current plan.
        var optional=new HashMap<Tuple,Integer>();
        for (int i=optionalLinks.nextSetBit(0);i>=0;i=optionalLinks.nextSetBit(i+1)) {
          var tuple=tuple(key,i);
          if (tuple==null) continue;
          var first=owner.get(tuple);
          if (first==null) first=optional.putIfAbsent(tuple,i);
          if (first!=null && owners[first]!=owners[i]) optionalConflict=true;
        }
        for (int i=needsRecordKey.nextSetBit(0);i>=0;i=needsRecordKey.nextSetBit(i+1)) {
          var tuple=tuple(key,i);
          if (tuple==null) continue;
          var first=owner.putIfAbsent(tuple,i);
          if (first!=null) shared.computeIfAbsent(first,x->new ArrayList<>(List.of(x))).add(i);
        }
        shared.values().forEach(this::share);
        if (conflict) issues.add("NODE_KEY_REPEATED");
        for (var same:repeated.values()) {
          same.forEach(held::set);
          relate(same);
        }
      }
      held.stream().forEach(i->codes[i]=Code.KEY_REPEATED);
    }

    /**
     * Rows without a code share the object that they name with the same key, as in UDP (LotGraph.properties). It is one
     * object only if they all say the same of it: otherwise nobody knows which row is right, and all of them wait.
     */
    private void contradictions(String node,List<String> key,BitSet held) {
      var own=new ArrayList<JsonNode>();
      for (var leaf:leaves.values())
        if ("INCLUDE".equals(leaf.path("action").asText()) && node.equals(leaf.at("/target/node").asText())) own.add(leaf);
      var said=new HashMap<Tuple,List<Object>>();
      var doubtful=new LinkedHashMap<Tuple,List<Integer>>();
      for (int i=complete.nextSetBit(0);i>=0;i=complete.nextSetBit(i+1)) {
        var tuple=tuple(key,i);
        if (tuple==null) continue;
        var now=content(own,i);
        var before=said.putIfAbsent(tuple,now);
        if (before!=null && !before.equals(now)) doubtful.putIfAbsent(tuple,new ArrayList<>());
      }
      if (doubtful.isEmpty()) return;
      for (int i=complete.nextSetBit(0);i>=0;i=complete.nextSetBit(i+1)) {
        var rows=doubtful.get(tuple(key,i));
        if (rows!=null) rows.add(i);
      }
      for (var rows:doubtful.values()) {
        rows.forEach(held::set);
        relate(rows);
      }
    }

    /** What these columns publish. A value that comes from a list also depends on the columns that the list reads. */
    private List<Object> content(List<JsonNode> own,int row) {
      var values=new ArrayList<>();
      for (var leaf:own) {
        String field=leaf.get("field").asText();
        if (leaf.has("constructor")) {
          for (var input:leaf.at("/constructor/inputs"))
            values.add(RowKeyPart.published(cells.get(input.get("fieldName").asText()).get(row),input.get("reader").asText(),null));
        } else if (leaf.has("codelist") || leaf.has("valueMapRef") || leaf.has("nativeList")
            || leaf.get("reader").asText().startsWith("VALUE_MAP_")) {
          values.add(cells.get(field).get(row).textValue());
          for (var other:leaf.path("dependsOn")) values.add(cells.get(other.asText()).get(row).textValue());
        } else values.add(RowKeyPart.published(cells.get(field).get(row),leaf.get("reader").asText(),leaf.get("transformations")));
      }
      return values;
    }

    // Removing one group can release records in another group only for a collision
    // spanning exactly two groups. A third group always keeps that identity occupied.
    private Map<JsonNode,Map<Tuple,Integer>> survivors() {
      var outside=new IdentityHashMap<JsonNode,Map<Tuple,Integer>>();
      for (var same:repeated.values()) {
        var parts=new IdentityHashMap<JsonNode,List<Integer>>();
        for (int i:same) parts.computeIfAbsent(member[i],g->new ArrayList<>()).add(i);
        if (parts.size()==1) continue;
        var identity=identities[same.getFirst()];
        parts.forEach((group,rows)->{
          int count=0;
          if (parts.size()==2) for (var other:parts.entrySet()) if (other.getKey()!=group) {
            var rest=other.getValue();
            if (complete.get(rest.getFirst()) && (rest.size()==1
                || choices.guaranteed().contains(keys.get(other.getKey())) && identical(rest))) count=1;
          }
          outside.computeIfAbsent(group,g->new HashMap<>()).put(identity,count);
        });
      }
      return outside;
    }

    // Only this group's identities change. An occupied identity outside the group
    // loses its current entrant once, however many candidate rows collide with it.
    private int forecast(JsonNode group,String field,Map<Tuple,Integer> outside,int base) {
      var key=List.of(field);
      var first=byGroup.get(group).first;
      var seen=new HashMap<Tuple,Integer>();
      int count=base;
      for (int i:members.get(group)) {
        if (RowKeyPart.blank(cells.get(field).get(i))) continue;
        var identity=tuple(key,i);
        if (identity==null) return -1;
        var previous=seen.putIfAbsent(identity,i);
        if (previous!=null) {
          if (previous>=0 && !(choices.guaranteed().contains(key) && identical(List.of(previous,i)))) {
            count--;
            seen.put(identity,-1);
          }
          continue;
        }
        var original=first.get(identity);
        var remaining=outside.get(identity);
        if (remaining!=null || original!=null && member[original.row()]!=group) {
          if (remaining!=null?remaining==1:codes[original.row()]==null) count--;
        } else if (complete.get(i) || needsRecordKey.get(i)) {
          count++;
          continue;
        }
        seen.put(identity,-1);
      }
      return count;
    }

    List<Better> better(int inside) {
      var out=new ArrayList<Better>();
      var survivors=survivors();
      for (var group:groups.values()) if ("INCLUDE".equals(group.path("action").asText()) && !group.path("key").isEmpty()) {
        int waiting=0,base=inside;
        var collisions=new HashSet<Tuple>();
        for (int i:members.get(group)) {
          if (codes[i]==null) base--;
          if (codes[i]==Code.KEY_MISSING || codes[i]==Code.KEY_REPEATED) waiting++;
          if (codes[i]==Code.KEY_REPEATED) collisions.add(identities[i]);
        }
        if (waiting==0) continue;
        var outside=survivors.getOrDefault(group,Map.of());
        for (int released:outside.values()) base+=released;
        var key=keys.get(group);
        String best=null;
        int most=inside;
        for (var field:cells.keySet()) {
          if (key.contains(field) || !included(field)) continue;
          int n=forecast(group,field,outside,base);
          if (n>most && preservesOwners(group,List.of(field))) {
            best=field;
            most=n;
          }
        }
        if (best!=null) out.add(new Better(new Question(REDUNDANT,key,best,waiting,collisions.size(),null,false,
            new Answer("SAME_PROPOSAL",inside),new Answer("ALTERNATIVE_KEY",most)),
            "Per il gruppo «"+group.get("id").asText()+"» verifica la chiave. Nell’intero file con la chiave «"+String.join("» e «",key)+"» entrano "+inside+" righe su "
            +codes.length+". Con «"+best+"» ne entrerebbero "+most+". Chiedi alla persona quale delle due è assegnata a ogni riga "
            +"dalla fonte. Se la chiave è giusta, presenta di nuovo la stessa proposta. Le altre righe restano in quarantena."));
      }
      if (optionalConflict || optionalLinks.isEmpty()) return out;
      int absent=optionalLinks.cardinality();
      var optional=new LinkedHashSet<String>();
      int possible=inside;
      for (int i=optionalLinks.nextSetBit(0);i>=0;i=optionalLinks.nextSetBit(i+1)) {
        var identity=identities[i];
        if (identity==null || byGroup.get(member[i]).first.get(identity).row()==i) possible++;
        for (var node:plan.path("nodes")) for (var step:node.path("path")) if (missing(step,i)) {
          for (var field:step.get("key")) optional.add(field.asText());
        }
      }
      if (possible>inside) out.add(new Better(new Question(INCOMPLETE,List.copyOf(optional),null,absent,0,null,false,
            new Answer("OPTIONAL_KEY",possible),new Answer("SAME_PROPOSAL",inside)),(absent==1?"In 1 riga manca":"In "+absent+" righe manca")
            +" il codice di un elemento collegato. Se può mancare, rendi facoltativa la sua chiave. Nel file entrerebbero "
            +possible+" righe. Se è obbligatorio, presenta di nuovo la stessa proposta. Entrano "+inside+" righe."));
      return out;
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
