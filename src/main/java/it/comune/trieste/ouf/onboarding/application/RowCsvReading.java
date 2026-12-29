package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** The verified columns of one revision, in the compact form that serves every page. Immutable. */
final class RowCsvReading implements RowCsvReadings.Held, RowCsv.Cells {
  /** Everything a page depends on. The basis has the source, with the digest of the file. The revision has its choices. */
  record Key(String tenant,String issuer,String subject,UUID practice,int revision,int version,
             UUID asset,String staging,String basis,String digest) implements RowCsvReadings.Key {
    @Override public UUID owner() { return practice; }
  }

  private final Map<String,Integer> fields=new LinkedHashMap<>();
  private final int rows;
  private final BitSet notRecords=new BitSet();
  // One column after the other. An empty cell is the null of the frozen columns: it never holds an empty text.
  private final byte[] data;
  private final int[] ends;
  private final byte[] asset;
  private final String digest;
  private final int size;
  private final boolean proven;
  private final boolean minimal;
  private final List<String> issues;
  private final RowCsvRows.Relations relations;

  /**
   * One scan for the pages, the attestation and the compiler. With reader proofs, it also counts them again.
   * If they do not match, the values are still those of the file: the compiler repeats the check and tells the reason.
   */
  static RowCsvReading of(JsonNode basis,byte[] bytes,RowCsvChoices choices,ObjectNode warnings,RowCsvReaderProofs proofs) {
    return of(basis,bytes,choices,warnings,proofs,rows->{});
  }

  /** The judgement on the rows needs every cell of the file: who wants it takes it now, because the reading does not keep it. */
  static RowCsvReading of(JsonNode basis,byte[] bytes,RowCsvChoices choices,ObjectNode warnings,RowCsvReaderProofs proofs,
                          java.util.function.Consumer<RowCsvRows> judged) {
    if (proofs!=null) {
      try {
        var frozen=RowCsv.freeze(basis,bytes,choices,warnings,true,proofs.rule());
        judged.accept(frozen.rows());
        return new RowCsvReading(frozen,bytes.length,true);
      } catch (IllegalArgumentException unproven) {
        if (warnings!=null) warnings.removeAll();
      }
    }
    var frozen=RowCsv.freeze(basis,bytes,choices,warnings);
    judged.accept(frozen.rows());
    return new RowCsvReading(frozen,bytes.length,proofs==null);
  }

  RowCsvReading(RowCsv.Frozen frozen,int size,boolean proven) {
    this.size=size;
    this.proven=proven;
    minimal=frozen.minimal();
    issues=frozen.issues();
    relations=frozen.relations();
    digest=hash(frozen.columns());
    asset=canonical(frozen.asset()).getBytes(StandardCharsets.UTF_8);
    rows=frozen.asset().required("rowHashes").size();
    var outcome=frozen.asset().path("rowGroups");
    for (int i=0;i<outcome.size();i++)
      if (RowCsvRows.Code.NOT_A_RECORD.id.equals(outcome.get(i).textValue())) notRecords.set(i);
    ends=new int[Math.addExact(1,Math.multiplyExact(rows,frozen.columns().size()))];
    var out=new ByteArrayOutputStream();
    int cell=0;
    for (var column:frozen.columns().properties()) {
      fields.put(column.getKey(),fields.size());
      require(column.getValue().size()==rows,"VALUE_EVIDENCE_MISSING");
      for (var value:column.getValue()) {
        if (!value.isNull()) out.writeBytes(value.textValue().getBytes(StandardCharsets.UTF_8));
        ends[++cell]=out.size();
      }
    }
    data=out.toByteArray();
  }

  String digest() { return digest; }

  /** For the compiler, once the caller has also checked the keys. Null if the reader proofs are still to be checked. */
  RowCsvChecked checked(RowCsv.Frozen frozen) { return proven?new RowCsvChecked(frozen.asset(),size):null; }

  @Override public boolean covers(String field,long count) { return rows==count && fields.containsKey(field); }

  @Override public boolean notRecord(int row) { return notRecords.get(row); }

  @Override public JsonNode at(String field,int row) {
    int cell=fields.get(field)*rows+Objects.checkIndex(row,rows);
    int size=ends[cell+1]-ends[cell];
    return size==0?NullNode.instance:TextNode.valueOf(new String(data,ends[cell],size,StandardCharsets.UTF_8));
  }

  /** The same documents of the original reading, for who needs the whole table. */
  RowCsv.Frozen frozen() {
    var columns=JSON.createObjectNode();
    for (var field:fields.keySet()) {
      var column=columns.putArray(field);
      for (int i=0;i<rows;i++) column.add(at(field,i));
    }
    try {
      return new RowCsv.Frozen(columns,(ObjectNode)JSON.readTree(asset),minimal,issues,relations,null);
    } catch (IOException impossible) { throw new UncheckedIOException(impossible); }
  }

  @Override public long bytes() {
    long names=0;
    for (var field:fields.keySet()) names+=64+2L*field.length();
    return data.length+4L*ends.length+asset.length+names+notRecords.size()/8;
  }

  @Override public boolean values() { return true; }
}
