package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.ToIntFunction;

/**
 * How large the loading of one table is, before anyone approves it. The elements follow the rule of the lot
 * interpreter: one for each root and one for each step of a linked object that has a key or a value on that row.
 * A row that the interpreter would block counts as loaded, so the number never falls short.
 */
final class RowCsvCapacity {
  static final String EXCEEDED="CSV_LOT_CAPACITY";

  // Fixed parts of the records kept for a lot, measured on complete synthetic lots and rounded up.
  private static final int LOT=20_000, ROW=390, CELL=134, CONTRIBUTION=185, JOB=760, DELIVERY=2_500;
  // The answer of a code list travels with the cell and again with the delivery.
  private static final int CODE=640, CODE_SOURCE=60, CONCEPT=80;

  /** What one loading takes. State and deliveries are prudent estimates in bytes. */
  record Load(long elements,long stateBytes,long deliveryBytes) {}

  /** The whole table, and the same table without the columns that only describe linked objects. */
  record Size(int fileRows,int includedRows,Load load,Load own) {}

  record Limits(long elements,long stateBytes,long deliveryBytes) {
    Limits {
      if (elements<1 || stateBytes<1 || deliveryBytes<1)
        throw new IllegalArgumentException("ouf.onboarding.row-model.csv-lot-max-* must be positive");
    }

    /** Deliveries in groups travel as a stream and leave no copy of the elements behind: only their number counts. */
    static Limits bulk(long elements) { return new Limits(elements,Long.MAX_VALUE,Long.MAX_VALUE); }

    private double bytes(Load load) {
      return Math.max((double)load.stateBytes()/stateBytes,(double)load.deliveryBytes()/deliveryBytes);
    }

    boolean fits(Load load) { return load.elements()<=elements && bytes(load)<=1; }
  }

  /** Why a table cannot be loaded at once, and what a person can do about it. */
  record Excess(int fileRows,int includedRows,long elements,long maximum,boolean estimated,int partRows,
                Set<String> linked,boolean linkedEnough) {
    /** Counts only: this text also reaches the chat, that never sees names or values of the source. */
    String message() {
      String part="dividi il file in parti di circa "+number(partRows)+(partRows==1?" riga":" righe");
      return "Il file ha "+number(fileRows)+(fileRows==1?" riga":" righe")
          +(includedRows==fileRows?"":", "+number(includedRows)+" da caricare,")
          +" e il caricamento creerebbe "+number(elements)+" elementi"
          +(linked.isEmpty()?"":" fra righe e oggetti collegati")+". Il massimo per un caricamento è "
          +(estimated?"di circa ":"di ")+number(maximum)+", quindi la scheda non si può approvare. Per procedere "+part
          +(linked.isEmpty()?".":linkedEnough
              ?", oppure escludi le colonne che creano oggetti collegati."
              :". Escludere le colonne che creano oggetti collegati aiuta, ma da solo non basta.");
    }

    Map<String,Object> card(JsonNode model) {
      var columns=new ArrayList<Integer>();
      int ordinal=0;
      for (var name:model.at("/source/projection/header")) {
        if (linked.contains(name.asText())) columns.add(ordinal);
        ordinal++;
      }
      return Map.of("rows",fileRows,"includedRows",includedRows,"elements",elements,"maxElements",maximum,
          "partRows",partRows,"linkedColumns",columns,"linkedEnough",linkedEnough);
    }

    private static String number(long value) { return String.format(Locale.ITALY,"%,d",value); }
  }

  static Optional<Excess> check(JsonNode model,Size size,Limits limits) {
    var load=size.load();
    if (limits.fits(load)) return Optional.empty();
    double bytes=limits.bytes(load), use=Math.max(bytes,(double)load.elements()/limits.elements());
    // The bytes may run out before the count does: then the maximum is for elements like these.
    long fitting=bytes>1?Math.max(1,round((long)(load.elements()/bytes))):limits.elements();
    var linked=linked(model);
    // One tenth of margin, because the parts of a file are not all alike.
    return Optional.of(new Excess(size.fileRows(),size.includedRows(),load.elements(),Math.min(limits.elements(),fitting),
        fitting<limits.elements(),(int)Math.max(1,round((long)(size.fileRows()/use*0.9))),
        linked,!linked.isEmpty() && limits.fits(size.own())));
  }

  // Two significant digits: a precise number would promise more than an estimate can keep.
  private static long round(long value) {
    long unit=1;
    while (value/unit>=100) unit*=10;
    return value/unit*unit;
  }

  private RowCsvCapacity() {}

  static Size measure(JsonNode model,RowCsv.Frozen frozen) {
    var groups=frozen.asset().required("rowGroups");
    var included=new HashSet<String>();
    for (var group:model.at("/plan/groups"))
      if ("INCLUDE".equals(group.path("action").asText())) included.add(group.required("id").asText());
    var rows=new BitSet();
    for (int i=0;i<groups.size();i++) if (included.contains(groups.get(i).asText())) rows.set(i);
    var load=load(model,frozen.columns(),rows,groups.size(),Set.of());
    var linked=linked(model);
    return new Size(groups.size(),rows.cardinality(),load,
        linked.isEmpty()?load:load(model,frozen.columns(),rows,groups.size(),linked));
  }

  /** Columns that a person can leave out so that fewer linked objects are created. */
  static Set<String> linked(JsonNode model) {
    var needed=new HashSet<String>();
    for (var group:model.at("/plan/groups")) {
      for (var key:group.path("key")) needed.add(key.asText());
      for (var test:group.path("when")) needed.add(test.path("field").asText());
    }
    var nodes=RowModel.index(model.at("/plan/nodes"),"id");
    var linked=new TreeSet<String>();
    for (var leaf:model.at("/plan/leaves")) if ("INCLUDE".equals(leaf.path("action").asText()))
      if (nodes.containsKey(leaf.at("/target/node").asText())) linked.add(leaf.path("field").asText());
      else needed.addAll(RowModel.strings(leaf.path("dependsOn")));
    linked.removeAll(needed);
    return linked;
  }

  /** The nodes that the included columns bring to life, with the ones above them. */
  static Set<String> live(JsonNode plan,Set<String> without) {
    var nodes=RowModel.index(plan.required("nodes"),"id");
    var live=new HashSet<>(Set.of("record"));
    for (var leaf:plan.required("leaves"))
      if ("INCLUDE".equals(leaf.path("action").asText()) && !without.contains(leaf.path("field").asText())) {
        String n=leaf.at("/target/node").asText();
        while (live.add(n) && nodes.containsKey(n)) n=nodes.get(n).required("parent").asText();
      }
    return live;
  }

  /** Fixed bytes of one column: in the row, among the values of its object, in the delivery of that object. */
  private record Column(String field,JsonNode leaf,JsonNode cells,List<String> sources,int kept,int value,int sent) {
    static Column of(JsonNode leaf,JsonNode cells) {
      String field=leaf.required("field").asText();
      int name=bytes(field), code=0, concept=0;
      var sources=sources(leaf);
      if (leaf.has("codelist")) {
        var target=leaf.at("/codelist/rule/target");
        if (target.isMissingNode()) target=leaf.at("/codelist/target");
        code=CODE+size(target);
        for (var source:sources) code+=CODE_SOURCE+bytes(source);
        concept=CONCEPT;
      }
      return new Column(field,leaf,cells,sources,CELL+2*name+code+concept,name+6+concept,
          bytes(leaf.at("/target/propertyIri").asText())+16+code+concept);
    }

    // A code list may answer from other columns too.
    private static Set<String> named(JsonNode list) {
      var names=new LinkedHashSet<String>();
      for (var item:list) names.add(item.path("field").asText());
      return names;
    }

    private static List<String> sources(JsonNode leaf) {
      var names=named(leaf.at("/codelist/fields"));
      names.addAll(named(leaf.at("/codelist/rule/routes")));
      return List.copyOf(names);
    }

    // Before v3 a cell of blanks is still a value for the list.
    boolean filled(JsonNode columns,int row) {
      boolean third=Set.of(CodelistCsvV2.PROPOSAL3,CodelistCsvV2.PUBLISHED3).contains(leaf.at("/codelist/contract").asText());
      if (RowCsvCapacity.filled(cells,row,leaf.has("codelist") && !third)) return true;
      if (third) for (var source:sources) if (RowCsvCapacity.filled(columns.path(source),row,false)) return true;
      return false;
    }
  }

  private record Step(List<String> key,boolean last,int bytes) {}

  private static Load load(JsonNode model,JsonNode columns,BitSet rows,int total,Set<String> without) {
    var plan=model.required("plan");
    var nodes=RowModel.index(plan.required("nodes"),"id");
    var live=live(plan,without);
    var used=new LinkedHashMap<String,Column>();
    var leaves=RowModel.index(plan.required("leaves"),"field");
    for (var leaf:leaves.values()) {
      String field=leaf.path("field").asText();
      if (!"INCLUDE".equals(leaf.path("action").asText()) || without.contains(field)) continue;
      used.put(field,Column.of(leaf,columns.required(field)));
    }
    // The columns of a node and of everything below it say whether that object exists.
    var below=new HashMap<String,List<Column>>();
    var own=new HashMap<String,List<Column>>();
    for (var column:used.values()) {
      if (RowLocalKey.technical(column.leaf())) continue;
      String node=column.leaf().at("/target/node").asText();
      own.computeIfAbsent(node,k->new ArrayList<>()).add(column);
      var seen=new HashSet<String>();
      while (seen.add(node)) {
        below.computeIfAbsent(node,k->new ArrayList<>()).add(column);
        if (!nodes.containsKey(node)) break;
        node=nodes.get(node).required("parent").asText();
      }
    }
    int roots=0;
    long rootBytes=0;
    for (var root:plan.required("roots").properties()) if (live.contains(root.getKey())) {
      roots++;
      rootBytes+=bytes(root.getValue().asText())+bytes(root.getKey());
    }
    var steps=new LinkedHashMap<String,List<Step>>();
    for (var node:nodes.values()) {
      String id=node.required("id").asText();
      if (!live.contains(id)) continue;
      var list=steps.computeIfAbsent(id,k->new ArrayList<>());
      var path=node.required("path");
      for (var edge:path) {
        var key=new ArrayList<String>();
        for (var field:edge.path("key")) key.add(field.asText());
        list.add(new Step(key,list.size()+1==path.size(),bytes(edge.path("classIri").asText())+bytes(id)));
      }
    }
    long elements=0, state=LOT+size(plan), delivery=0;
    // A row left out is kept as it was read, without its objects.
    for (int row=rows.nextClearBit(0);row<total;row=rows.nextClearBit(row+1)) {
      state+=ROW;
      for (var column:used.values()) state+=bytes(column.field())+6+bytes(column.cells().get(row).asText(""));
    }
    var lengths=new HashMap<String,Integer>();
    for (int row=rows.nextSetBit(0);row>=0;row=rows.nextSetBit(row+1)) {
      lengths.clear();
      long kept=ROW, sent=0, count=roots;
      for (var column:used.values()) {
        var cell=column.cells().get(row);
        int length=cell.isTextual()?bytes(cell.textValue()):0;
        lengths.put(column.field(),length);
        kept+=column.kept()+4L*length;
      }
      kept+=roots*(long)CONTRIBUTION+rootBytes;
      for (var root:own.entrySet()) if (!nodes.containsKey(root.getKey())) {
        kept+=sum(root.getValue(),lengths,Column::value);
        sent+=sum(root.getValue(),lengths,Column::sent);
      }
      for (var entry:steps.entrySet()) {
        boolean content=content(below.getOrDefault(entry.getKey(),List.of()),columns,row);
        for (var step:entry.getValue()) {
          if (!content && !keyed(step,leaves,columns,row)) continue;
          count++;
          kept+=CONTRIBUTION+step.bytes();
          for (var field:step.key()) kept+=lengths.getOrDefault(field,0)+3;
          if (!step.last()) continue;
          var values=own.getOrDefault(entry.getKey(),List.of());
          kept+=sum(values,lengths,Column::value);
          sent+=sum(values,lengths,Column::sent);
        }
      }
      elements+=count;
      sent+=count*DELIVERY;
      delivery+=sent;
      state+=kept+sent+count*JOB;
    }
    return new Load(elements,state,delivery);
  }

  private static long sum(List<Column> columns,Map<String,Integer> lengths,ToIntFunction<Column> fixed) {
    long bytes=0;
    for (var column:columns) bytes+=fixed.applyAsInt(column)+lengths.get(column.field());
    return bytes;
  }

  private static boolean content(List<Column> below,JsonNode columns,int row) {
    for (var column:below) if (column.filled(columns,row)) return true;
    return false;
  }

  private static boolean keyed(Step step,Map<String,JsonNode> leaves,JsonNode cells,int row) {
    for (var field:step.key()) if (keyed(leaves.get(field),cells,row)) return true;
    return false;
  }

  // A calculated value can complete a key when its own cell is empty.
  private static boolean keyed(JsonNode leaf,JsonNode cells,int row) {
    if (leaf==null || filled(cells.path(leaf.path("field").asText()),row,false)) return true;
    for (var input:leaf.at("/constructor/inputs"))
      if (filled(cells.path(input.path("fieldName").asText()),row,false)) return true;
    return false;
  }

  /** A column whose values are not at hand counts as filled. */
  private static boolean filled(JsonNode cells,int row,boolean blanks) {
    if (cells.isMissingNode()) return true;
    var cell=cells.get(row);
    return cell.isTextual() && !(blanks?cell.textValue():CellWhitespace.trim(cell.textValue())).isEmpty();
  }

  private static int size(JsonNode document) { return canonical(document).getBytes(StandardCharsets.UTF_8).length; }

  /** Length of the text inside a JSON document in UTF-8. */
  private static int bytes(String text) {
    int length=0;
    for (int i=0;i<text.length();i++) {
      char c=text.charAt(i);
      length+=c<0x20?6:c=='"' || c=='\\'?2:c<0x80?1:c<0x800 || Character.isSurrogate(c)?2:3;
    }
    return length;
  }
}
