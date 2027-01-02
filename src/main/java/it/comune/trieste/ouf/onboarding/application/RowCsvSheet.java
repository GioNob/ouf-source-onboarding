package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvRows.Code;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.commons.csv.*;

/**
 * The rows of one file for the person who loaded it: how many enter, which ones stay out and why.
 * The outcome is the one of {@link RowCsvRows}. Kept in memory for a short time, never written or logged.
 */
final class RowCsvSheet implements RowCsvReadings.Held {
  /** Rows shown at each end of those that enter, and for each reason. The complete list is the one to download. */
  static final int EDGE=5, SHOWN=20;
  /** Cells and code points shown of a row, and rows named in a reason. */
  static final int CELLS=12, TEXT=80, RELATED=10;

  /** The same file gives other rows with another plan or other choices. */
  record Key(String tenant,String issuer,String subject,UUID practice,UUID asset,String staging,String basis,RowCsvChoices choices)
      implements RowCsvReadings.Key {
    @Override public UUID owner() { return practice; }
  }

  /** Why some rows stay out: a code, or a rule of the plan. */
  private record Reason(Code code,String text) {
    boolean held() { return code!=null && code.held; }
    /** A row that does not fit the table is already no data, and a rule has already left out its own. */
    boolean removable() { return code!=null && code!=Code.COLUMN_COUNT && code!=Code.HEADER_REPEATED; }
  }

  private interface Visitor { void row(int index,int line,CSVRecord row) throws IOException; }

  private final String outcomeHash;
  private final List<Reason> reasons=new ArrayList<>();
  /** For each row its reason, or -1. */
  private final int[] reason;
  private final BitSet oversized;
  /** The number that the row has in a spreadsheet: the header is 1, and empty lines count. */
  private final int[] lines;
  private final Map<Integer,List<Integer>> related;
  /** Without a code of their own, rows can only disagree about an object that they share. */
  private final boolean numbered;
  private final ObjectNode view;
  private long size;

  RowCsvSheet(JsonNode basis,byte[] bytes,RowCsvChoices choices) {
    this(basis,bytes,choices,false);
  }

  RowCsvSheet(JsonNode basis,byte[] bytes,RowCsvChoices choices,boolean versioned) {
    var plan=basis.required("plan");
    var frozen=RowCsv.freeze(basis,bytes,choices);
    var outcome=frozen.asset().required("rowGroups");
    outcomeHash=hash(outcome);
    related=frozen.rows().related();
    numbered=RowCsvNumbers.numbered(basis);
    lines=new int[outcome.size()];
    oversized=frozen.rows().oversized();
    reason=reasons(plan,outcome);
    view=frozen.counts(plan,versioned);
    view.set("header",basis.at("/source/projection/header").deepCopy());

    var places=new LinkedHashMap<Integer,ArrayNode>();
    ends(places);
    var groups=view.putArray("groups");
    for (int n=0;n<reasons.size();n++) {
      var one=reasons.get(n);
      var group=groups.addObject().put("code",one.code()==null?null:one.code().id).put("text",one.text())
          .put("held",one.held()).put("removable",one.removable());
      var ranges=group.putArray("ranges");
      var shown=group.putArray("shown");
      int count=ranges(ranges,n);
      group.put("count",count);
      for (int i=0,found=0;i<reason.length && found<SHOWN;i++) if (reason[i]==n) {
        places.put(i,shown);
        found++;
      }
    }
    var items=new HashMap<Integer,ObjectNode>();
    scan(basis.required("source"),bytes,(i,line,row)->{
      lines[i]=line;
      if (places.containsKey(i)) items.put(i,cells(row));
    });
    places.forEach((i,place)->place.add(item(i,items.get(i))));
    questions(frozen.rows().identical());
    spread(basis,frozen.columns(),outcome);
    var chosen=view.putObject("choices");
    chosen.set("notRecords",ranges(choices.notRecords()));
    chosen.set("guaranteed",choices.json().get("guaranteed"));
    size=oversized.size()/8L+8L*lines.length+96L*related.size()+2L*view.toString().length();
  }

  String outcomeHash() { return outcomeHash; }
  ObjectNode view() { return view; }
  @Override public long bytes() { return size; }
  @Override public boolean values() { return true; }

  private int[] reasons(JsonNode plan,JsonNode outcome) {
    var included=RowCsvRows.included(plan);
    var position=new HashMap<String,Integer>();
    var present=new HashSet<String>();
    for (var id:outcome) present.add(id.textValue());
    // First what waits, then what is out for good: this is the order of the page.
    for (boolean held:List.of(true,false)) for (var code:Code.values()) if (code.held==held && present.contains(code.id)) {
      position.put(code.id,reasons.size());
      reasons.add(new Reason(code,!numbered?code.text:switch (code) {
        case KEY_REPEATED -> "Stesso elemento collegato di altre righe, ma con valori diversi";
        case NODE_KEY_MISSING -> "Il codice di un elemento collegato manca o non si può leggere";
        default -> code.text;
      }));
    }
    for (var group:plan.path("groups")) {
      String id=group.required("id").textValue();
      if (included.contains(id) || !present.contains(id)) continue;
      position.put(id,reasons.size());
      reasons.add(new Reason(null,"Esclusa da una regola: "+group.path("reason").asText()));
    }
    var each=new int[outcome.size()];
    for (int i=0;i<each.length;i++) each[i]=position.getOrDefault(outcome.get(i).textValue(),-1);
    return each;
  }

  private void ends(Map<Integer,ArrayNode> places) {
    var ends=view.putObject("entering");
    var first=ends.putArray("first");
    var last=ends.putArray("last");
    int from=0;
    for (int found=0;from<reason.length && found<EDGE;from++) if (reason[from]<0) {
      places.put(from,first);
      found++;
    }
    var end=new ArrayDeque<Integer>();
    for (int i=reason.length-1;i>=from && end.size()<EDGE;i--) if (reason[i]<0) end.push(i);
    end.forEach(i->places.put(i,last));
  }

  /** Positions from zero, as [first, last]: a person may choose a whole group. */
  private int ranges(ArrayNode out,int n) {
    int count=0,start=-1;
    for (int i=0;i<=reason.length;i++) {
      boolean in=i<reason.length && reason[i]==n;
      if (in) {
        count++;
        if (start<0) start=i;
      } else if (start>=0) {
        out.addArray().add(start).add(i-1);
        start=-1;
      }
    }
    return count;
  }

  private static ArrayNode ranges(SortedSet<Integer> rows) {
    var out=JSON.createArrayNode();
    ArrayNode open=null;
    for (int i:rows) {
      if (open!=null && open.get(1).intValue()==i-1) open.set(1,IntNode.valueOf(i));
      else open=out.addArray().add(i).add(i);
    }
    return out;
  }

  private ObjectNode item(int i,ObjectNode cells) {
    var item=JSON.createObjectNode().put("row",i).put("line",lines[i]).put("reason",reason[i]<0?null:explain(i))
        .put("removable",reason[i]<0 || reasons.get(reason[i]).removable());
    return item.setAll(cells);
  }

  private String explain(int i) {
    if (oversized.get(i)) return "La riga supera il limite di dimensione della pagina di verifica";
    var why=reasons.get(reason[i]);
    var others=others(i);
    if (others.isEmpty()) return why.text();
    if (why.code()==Code.IDENTICAL_COPY) return "Copia identica della riga "+others.getFirst()+", già inclusa";
    if (why.code()!=Code.KEY_REPEATED) return why.text();
    var shown=others.stream().limit(RELATED).map(String::valueOf).collect(java.util.stream.Collectors.joining(", "));
    int more=related.get(i).size()-1-RELATED;
    return (numbered?"Stesso elemento collegato":"Stesso codice")+(others.size()==1?" della riga ":" delle righe ")+shown
        +(more<=0?"":more==1?" e di un’altra":" e di altre "+more)+(numbered?", ma con valori diversi":"");
  }

  // Only what the text or the list needs: a wrong key may relate every row to all the others.
  private List<Integer> others(int i) {
    return related.getOrDefault(i,List.of()).stream().filter(other->other!=i).limit(RELATED+1L)
        .map(other->lines[other]).toList();
  }

  private static ObjectNode cells(CSVRecord row) {
    var out=JSON.createObjectNode().put("width",row.size());
    var cells=out.putArray("cells");
    for (int i=0;i<Math.min(row.size(),CELLS);i++) {
      var cell=row.get(i);
      // A copy: a part of a long cell must not keep the whole cell in memory.
      cells.add(cell.codePointCount(0,cell.length())<=TEXT?cell
          :new String(cell.substring(0,cell.offsetByCodePoints(0,TEXT)))+"…");
    }
    return out;
  }

  /** One question for each key, and only if rows that differ in nothing are waiting for it or have followed its answer. */
  private void questions(List<RowCsvRows.Identical> identical) {
    var out=view.putArray("questions");
    for (var one:identical) {
      var question=out.addObject().put("sets",one.sets().size()).put("rows",one.rows()).put("guaranteed",one.confirmed());
      question.set("key",JSON.valueToTree(one.key()));
      var examples=question.putArray("examples");
      one.sets().stream().limit(3).forEach(set->{
        var example=examples.addArray();
        set.stream().limit(RELATED).forEach(i->example.add(lines[i]));
      });
    }
  }

  /** What a key of more columns avoids: the rows that its most distinct column alone would not tell apart. */
  private void spread(JsonNode basis,JsonNode columns,JsonNode outcome) {
    var leaves=RowModel.index(basis.at("/plan/leaves"),"field");
    var out=view.putArray("spread");
    for (var group:basis.at("/plan/groups")) {
      if (!"INCLUDE".equals(group.path("action").asText()) || group.path("key").size()<2) continue;
      String best=null;
      int most=-1,same=0;
      for (var field:group.get("key")) {
        var seen=new HashMap<Object,Integer>();
        var cells=columns.required(field.asText());
        String reader=leaves.get(field.asText()).path("reader").asText();
        for (int i=0;i<outcome.size();i++) if (outcome.get(i).equals(group.get("id")))
          seen.merge(RowKeyPart.of(cells.get(i),reader),1,Integer::sum);
        if (seen.size()<=most) continue;
        best=field.asText();
        most=seen.size();
        same=seen.values().stream().filter(n->n>1).mapToInt(Integer::intValue).sum();
      }
      var one=out.addObject().put("column",best).put("rows",same);
      one.set("key",group.get("key").deepCopy());
    }
  }

  /** The row that has this number in the file, whatever its outcome. Null if there is none. */
  ObjectNode at(int line,JsonNode source,byte[] bytes) {
    int i=Arrays.binarySearch(lines,line);
    if (i<0) return null;
    var found=new ObjectNode[1];
    scan(source,bytes,(index,number,row)->{ if (index==i) found[0]=cells(row); });
    return item(i,found[0]);
  }

  /** Every row that stays out, with its cells as they are in the file. */
  byte[] list(JsonNode source,byte[] bytes) {
    var out=new ByteArrayOutputStream();
    out.writeBytes(new byte[]{(byte)0xEF,(byte)0xBB,(byte)0xBF});
    try (var printer=new CSVPrinter(new OutputStreamWriter(out,StandardCharsets.UTF_8),
        CSVFormat.RFC4180.builder().setDelimiter(';').get())) {
      var head=new ArrayList<>(List.of("Riga nel file","In quarantena","Motivo","Righe collegate"));
      for (var name:source.at("/projection/header")) head.add(harmless(name.asText()));
      printer.printRecord(head);
      scan(source,bytes,(i,line,row)->{
        if (reason[i]<0) return;
        var others=others(i);
        var cells=new ArrayList<Object>(List.of(line,reasons.get(reason[i]).held()?"sì":"no",harmless(explain(i)),
            others.stream().limit(RELATED).map(String::valueOf).collect(java.util.stream.Collectors.joining(" "))
                +(others.size()>RELATED?" …":"")));
        for (var cell:row) cells.add(harmless(cell));
        printer.printRecord(cells);
      });
    } catch (IOException impossible) { throw new UncheckedIOException(impossible); }
    return out.toByteArray();
  }

  /** A spreadsheet runs a cell that begins like a formula, also with full-width signs. A number or a telephone with its sign is not one. */
  static String harmless(String cell) {
    if (cell.isEmpty() || "=@+-\t\r\n\uFF1D\uFF20\uFF0B\uFF0D".indexOf(cell.charAt(0))<0 || cell.matches("[+-][0-9][0-9 .,/()-]*")) return cell;
    return "'"+cell;
  }

  private void scan(JsonNode source,byte[] bytes,Visitor visitor) {
    int i=0;
    var text=CsvFormatAdapter.decode(bytes);
    try (var parser=new CsvRecords(text,RowCsv.format(source.required("projection")))) {
      for (var row:parser) {
        i=parser.count();
        require(i<=lines.length,"CSV_COUNTS");
        visitor.row(i-1,Math.toIntExact(row.getRecordNumber()+1),row);
      }
    } catch (IOException|UncheckedIOException invalid) { throw new IllegalArgumentException("CSV_DIALECT"); }
    require(i==lines.length,"CSV_COUNTS");
  }
}
