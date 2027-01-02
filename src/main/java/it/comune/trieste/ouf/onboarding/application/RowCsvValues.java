package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.util.*;

/**
 * The first different values of every column, in the order of the file, for the person who loaded it.
 * One scan with the reader of the practice. Kept in memory for a short time, never written or logged.
 */
final class RowCsvValues implements RowCsvReadings.Held {
  /** Different values of one column that can be browsed, and the code points shown of each. */
  static final int VALUES=50, TEXT=200;
  /** Columns in one answer. */
  static final int COLUMNS=32;

  /** The content alone: revisions and choices do not change the values of the file. */
  record Key(String tenant,String issuer,String subject,UUID practice,UUID asset,String staging,String source)
      implements RowCsvReadings.Key {
    @Override public UUID owner() { return practice; }
  }

  private record Value(String text,int rows,int length) {}
  private record Column(int empty,int distinct,List<Value> values) {}

  private final List<Column> columns=new ArrayList<>();
  private final int rows;
  private long size;

  /** The source is the one frozen with the practice: digest, separator, header and counts must be those. */
  RowCsvValues(JsonNode source,byte[] bytes) {
    var projection=source.required("projection");
    var observed=source.required("observed");
    require("UTF-8".equals(projection.path("encoding").asText()) && bytes.length<=CsvLimits.BYTES,"CSV_DIALECT");
    require(RowCsv.digest(bytes).equals(observed.required("fileHash").asText()),"CSV_HASH");
    var text=CsvFormatAdapter.decode(bytes);
    try (var parser=new CsvRecords(text,RowCsv.format(projection))) {
      var header=parser.getHeaderNames();
      require(JSON.valueToTree(header).equals(projection.required("header")),"CSV_HEADER");
      int width=header.size(),count=0;
      var seen=new ArrayList<LinkedHashMap<String,int[]>>(width);
      for (int i=0;i<width;i++) seen.add(new LinkedHashMap<>());
      var empty=new int[width];
      for (var row:parser) {
        count=parser.count();
        require(CsvLimits.readable(count,width),"CSV_COUNTS");
        boolean readable=RowCsvRows.unreadable(row,header)==null && !RowCsv.exceedsPage(row,header,count);
        for (int i=0;i<width;i++) {
          var cell=readable?RowCsv.delivered(row.get(i)):"";
          if (cell.isEmpty()) {
            empty[i]++;
            continue;
          }
          var values=seen.get(i);
          var known=values.get(cell);
          if (known!=null) known[0]++;
          else if (values.size()<VALUES) values.put(cell,new int[]{1});
        }
      }
      require(count==observed.required("rowCount").asLong(),"CSV_COUNTS");
      rows=count;
      for (int i=0;i<width;i++) {
        var stats=observed.required("columns").required(header.get(i));
        int distinct=stats.required("distinctCount").asInt();
        require(stats.required("nullCount").asInt()==empty[i] && seen.get(i).size()==Math.min(distinct,VALUES),"CSV_COUNTS");
        var values=new ArrayList<Value>();
        for (var entry:seen.get(i).entrySet()) {
          var cell=entry.getKey();
          int length=cell.codePointCount(0,cell.length());
          // A copy: a part of a long cell must not keep the whole cell in memory.
          var shown=length<=TEXT?cell:new String(cell.substring(0,cell.offsetByCodePoints(0,TEXT)));
          values.add(new Value(shown,entry.getValue()[0],length));
          size+=80+2L*shown.length();
        }
        columns.add(new Column(empty[i],distinct,List.copyOf(values)));
        size+=80;
      }
    } catch (IOException|UncheckedIOException invalid) {
      throw new IllegalArgumentException("CSV_DIALECT");
    }
  }

  /** The columns from this position. A shortened value also says how long it is. */
  ObjectNode page(int from) {
    require(from>=0 && from<columns.size(),"CSV_VALUES_COLUMN");
    var page=JSON.createObjectNode().put("rows",rows);
    var out=page.putArray("columns");
    for (int i=from;i<Math.min(columns.size(),from+COLUMNS);i++) {
      var column=columns.get(i);
      var values=out.addObject().put("ordinal",i).put("empty",column.empty).put("distinct",column.distinct).putArray("values");
      for (var value:column.values) {
        var item=values.addArray().add(value.text).add(value.rows);
        if (value.length>TEXT) item.add(value.length);
      }
    }
    return page;
  }

  @Override public long bytes() { return size; }
  @Override public boolean values() { return true; }
}
