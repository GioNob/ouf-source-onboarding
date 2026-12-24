package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.commons.csv.CSVRecord;

/** The exact counts of a file and its reader proofs, from whoever is already going through its rows. */
final class RowCsvTally {
  /** The counts belong to the content. Source, unit and rule are added by who opens a practice on it. */
  record Key(UUID asset,String staging,String fileHash,String delimiter,String contract) implements RowCsvReadings.Key {
    @Override public UUID owner() { return asset; }
  }

  record Stat(int missing,int distinct,String frequencies) {}

  /** No cell is kept: only counts, digests and the extremes that the saved proof has too. */
  record Counted(RowCsvReaderProofs.Contract contract,String fileHash,String delimiter,List<String> header,int rows,
                 List<Stat> stats,List<RowCsvReaderProofs.Column> readers) implements RowCsvReadings.Held {
    RowCsvReaderProofs proofs(String id,JsonNode pin,String schemaVersion,RowCsvReaderProofs.PartialRule rule) {
      var source=RowCsv.describe(id,pin,schemaVersion,delimiter,fileHash,header,rows,stats);
      return RowCsvReaderProofs.build(source,contract,rule,readers);
    }

    @Override public long bytes() {
      long bytes=0;
      for (var field:header) bytes+=1024+2L*field.length();
      return bytes;
    }

    @Override public boolean values() { return false; }
  }

  private final RowCsvReaderProofs.Contract contract;
  private final int size;
  private final List<RowCsvReaderProofs.Column> readers=new ArrayList<>();
  private List<String> header;
  private String delimiter;
  private FrequencyBuffer packed;
  private int rows;
  private boolean stopped;

  RowCsvTally(RowCsvReaderProofs.Contract contract,int size) {
    this.contract=contract;
    this.size=size;
  }

  void header(List<String> names,String separator) {
    require(size<=10485760 && Set.of(",",";").contains(separator),"CSV_DIALECT");
    require(names.size()<=512 || names.size()>ManagedFileLimits.MAX_COLUMNS,"CSV_READER_LIMIT");
    RowCsv.header(names);
    header=List.copyOf(names);
    delimiter=separator;
    for (int i=0;i<header.size();i++) readers.add(new RowCsvReaderProofs.Column(contract));
    packed=new FrequencyBuffer(size,header.size());
  }

  void accept(CSVRecord row) {
    require(++rows<=10000 && (long)rows*header.size()<=2_000_000,"CSV_COUNTS");
    for (int i=0;i<header.size();i++) {
      var value=row.get(i);
      readers.get(i).accept(value);
      packed.add(value);
    }
  }

  Counted finish(String fileHash) {
    require(rows>0,"CSV_COUNTS");
    var stats=new ArrayList<Stat>();
    for (int i=0;i<header.size();i++) stats.add(stat(packed.frequencies(i),rows));
    return new Counted(contract,fileHash,delimiter,header,rows,List.copyOf(stats),List.copyOf(readers));
  }

  static Stat stat(ObjectNode frequencies,int rows) {
    int missing=rows;
    for (var count:frequencies) missing-=count.intValue();
    return new Stat(missing,frequencies.size(),hash(frequencies));
  }

  /** Someone else's scan never fails because of these counts: they are only not available, and the file is read again. */
  void attempt(Runnable step) {
    if (stopped) return;
    try { step.run(); }
    catch (IllegalArgumentException unusable) {
      stopped=true;
      packed=null;
    }
  }

  Optional<Counted> result(String fileHash) {
    var out=new Counted[1];
    attempt(()->out[0]=finish(fileHash));
    return Optional.ofNullable(out[0]);
  }

  // Exact historical frequencies require the original lexemes. Bound the scratch
  // space by the byte and cell ceilings instead of retaining a JSON entry per
  // distinct cell across the entire table. Only one column is expanded at a time.
  private static final class FrequencyBuffer {
    private final byte[] data;
    private final int[] ends;
    private final int width;
    private int cells;

    FrequencyBuffer(int bytes,int width) {
      this.width=width;
      data=new byte[bytes];
      // Each cell consumes at least one separator, terminator or byte of input
      // (the header accounts for the last record without a line terminator).
      ends=new int[1+Math.min(bytes,Math.min(2_000_000,10000*width))];
    }

    void add(String value) {
      int pos=ends[cells];
      if (!value.isEmpty()) {
        byte[] raw=value.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(raw,0,data,pos,raw.length);
        pos+=raw.length;
      }
      ends[++cells]=pos;
    }

    ObjectNode frequencies(int ordinal) {
      var freq=JSON.createObjectNode();
      for (int i=ordinal;i<cells;i+=width) {
        int size=ends[i+1]-ends[i];
        if (size==0) continue;
        var value=new String(data,ends[i],size,StandardCharsets.UTF_8);
        freq.put(value,freq.path(value).asInt()+1);
      }
      return freq;
    }
  }
}
