package it.comune.trieste.ouf.onboarding.application;

import java.io.IOException;
import java.util.Iterator;
import java.util.List;
import org.apache.commons.csv.*;

/** One pass over data records. Keep the original record number separate from the practice ordinal. */
final class CsvRecords implements AutoCloseable, Iterable<CSVRecord> {
  private final CSVParser parser;
  private final String text;
  private int count;

  CsvRecords(String text,CSVFormat format) throws IOException {
    this.text=text;
    try {
      parser=CSVParser.parse(text,format);
    } catch (IllegalArgumentException invalidHeader) {
      // Commons includes the entire first record in its exception.
      throw new IllegalArgumentException("headers must be non-empty and unique");
    }
  }

  List<String> getHeaderNames() { return parser.getHeaderNames(); }
  int count() { return count; }
  @Override public Iterator<CSVRecord> iterator() {
    int width=getHeaderNames().size();
    return parser.stream().filter(row->!RowCsv.empty(row,width,text)).map(row->{ count++; return row; }).iterator();
  }
  @Override public void close() throws IOException { parser.close(); }
}
