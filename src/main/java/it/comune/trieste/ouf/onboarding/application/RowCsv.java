package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;

/** Parse only a content-addressed, authorized managed unit. Never use an API source as evidence. */
final class RowCsv {
  /** CSV cells are text. Derive statistics from the complete immutable file,
   * never from a preview or the caller's claimed profile. */
  static ObjectNode source(String id,JsonNode pin,String schemaVersion,String delimiter,byte[] bytes) {
    dialect(delimiter,bytes);
    try {
      var text=CsvFormatAdapter.decode(bytes);
      try (var parser=new CsvRecords(text,CsvFormatAdapter.format(delimiter,'"'))) {
        var header=parser.getHeaderNames();
        header(header);
        var counts=new LinkedHashMap<String,ObjectNode>();
        for (var field:header) counts.put(field,JSON.createObjectNode());
        int rows=0;
        for (var row:parser) {
          rows=parser.count();
          require(CsvLimits.readable(rows,header.size()),"CSV_COUNTS");
          if (RowCsvRows.unreadable(row,header)!=null || exceedsPage(row,header,rows)) continue;
          for (var field:header) {
            var value=delivered(row.get(field));
            if (!value.isEmpty()) {
              var freq=counts.get(field);
              freq.put(value,freq.path(value).asInt()+1);
            }
          }
        }
        require(rows>0,"CSV_COUNTS");
        var stats=new ArrayList<RowCsvTally.Stat>();
        for (var freq:counts.values()) stats.add(RowCsvTally.stat(freq,rows));
        return describe(id,pin,schemaVersion,delimiter,digest(bytes),header,rows,stats);
      }
    } catch (IOException|UncheckedIOException invalid) {
      throw new IllegalArgumentException("CSV_DIALECT");
    }
  }

  static RowCsvReaderProofs prove(String id,JsonNode pin,String schemaVersion,String delimiter,byte[] bytes,String contract) {
    return prove(id,pin,schemaVersion,delimiter,bytes,contract,null);
  }

  static RowCsvReaderProofs prove(String id,JsonNode pin,String schemaVersion,String delimiter,byte[] bytes,String contract,
                                  RowCsvReaderProofs.PartialRule rule) {
    return count(delimiter,bytes,RowCsvReaderProofs.contract(contract)).proofs(id,pin,schemaVersion,rule);
  }

  static RowCsvTally.Counted count(String delimiter,byte[] bytes,RowCsvReaderProofs.Contract contract) {
    dialect(delimiter,bytes);
    try {
      var text=CsvFormatAdapter.decode(bytes);
      try (var parser=new CsvRecords(text,CsvFormatAdapter.format(delimiter,'"'))) {
        var tally=new RowCsvTally(contract,bytes.length);
        tally.header(parser.getHeaderNames(),delimiter);
        var header=parser.getHeaderNames();
        for (var row:parser) tally.accept(parser.count(),row,RowCsvRows.unreadable(row,header)==null);
        return tally.finish(digest(bytes));
      }
    } catch (IOException|UncheckedIOException invalid) {
      throw new IllegalArgumentException("CSV_DIALECT");
    }
  }

  private static void dialect(String delimiter,byte[] bytes) {
    require(bytes.length<=CsvLimits.BYTES && Set.of(",",";").contains(delimiter),"CSV_DIALECT");
  }

  static void header(List<String> header) {
    require(!header.isEmpty() && header.size()<=ManagedFileLimits.MAX_COLUMNS,"CSV_HEADER");
    var seen=new HashSet<String>();
    for (var field:header)
      require(!field.isBlank() && field.length()<=ManagedFileLimits.MAX_COLUMN_NAME_CHARS && seen.add(field),"CSV_HEADER");
  }

  static String digest(byte[] bytes) {
    try {
      return "sha256:"+HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  /** The source of a practice, from the counts of its whole file. */
  static ObjectNode describe(String id,JsonNode pin,String schemaVersion,String delimiter,String fileHash,List<String> header,
                             int rows,List<RowCsvTally.Stat> counts) {
    var source=JSON.createObjectNode().put("sourceId",id).put("mode","CSV").put("schemaVersion",schemaVersion);
    source.set("unitProfileRef",pin);
    var projection=source.putObject("projection").put("encoding","UTF-8").put("delimiter",delimiter).put("quote","\"");
    var columns=projection.putObject("columns");
    projection.set("header",JSON.valueToTree(header));
    var stats=source.putObject("observed").put("fileHash",fileHash).put("rowCount",rows).putObject("columns");
    for (int i=0;i<header.size();i++) {
      var field=header.get(i);
      var count=counts.get(i);
      columns.putObject(field).put("type","string").put("description",field).put("nullable",count.missing()>0);
      stats.putObject(field).put("nullCount",count.missing()).put("distinctCount",count.distinct())
          .put("frequenciesHash",count.frequencies());
    }
    source.put("schemaHash",SourceApiSchemaV2.fingerprint(schemaVersion,projection));
    RowSchema.V2.part("source",source);
    return source;
  }

  static CSVFormat format(JsonNode projection) {
    return CsvFormatAdapter.format(projection.required("delimiter").asText(),projection.required("quote").asText().charAt(0));
  }

  /** A line without any value is not a row. A row that does not fit the table is one: {@link RowCsvRows#unreadable}. */
  static boolean empty(org.apache.commons.csv.CSVRecord row,int width,String text) {
    int pos=Math.toIntExact(row.getCharacterPosition());
    if(width==1) return pos<text.length() && (text.charAt(pos)=='\r' || text.charAt(pos)=='\n');
    return row.stream().allMatch(cell->CellWhitespace.trim(cell).isEmpty());
  }

  /** What the plan says about its keys, once the rows are known. Which rows a key lets in is decided by {@link RowCsvRows}. */
  static void keys(JsonNode basis,Frozen frozen,boolean enabled) {
    keys(basis,frozen.columns()::has,
        enabled,frozen.issues(),frozen.minimal(),RowCsvRows.counts(basis.path("plan"),frozen.asset().get("rowGroups")).entered());
  }

  static void keys(JsonNode basis,java.util.function.Predicate<String> fields,boolean enabled,List<String> issues,boolean minimal,int entered) {
    boolean numbered=RowCsvNumbers.check(basis);
    boolean local=enabled && RowLocalKey.present(basis);
    if (local) RowLocalKey.plan(basis);
    var leaves=RowModel.index(basis.at("/plan/leaves"),"field");
    RowCsvKeyPlan.check(basis.path("plan"),leaves);
    if (!numbered) for (var group:basis.at("/plan/groups")) if (group.has("key")) {
      var key=group.get("key");
      require(!key.isEmpty() && key.size()<=3 && RowModel.strings(key).size()==key.size(),"RECORD_KEY");
      for (var field:key) {
        var leaf=leaves.get(field.asText());
        require(leaf!=null && fields.test(field.asText()) && "record".equals(leaf.at("/target/node").asText())
            && (local && RowLocalKey.technical(leaf)
                || "IDENTITY".equals(leaf.at("/target/role").asText()) && !leaf.at("/target/propertyIri").asText().isBlank()),"RECORD_KEY");
      }
    }
    if (!issues.isEmpty()) throw new IllegalArgumentException(issues.getFirst());
    require(minimal,RowCsvRows.REDUNDANT);
    require(entered>0,"NO_RECORD_GROUP");
  }

  /** @param rows how the rows were judged, only for who has just read the file */
  record Frozen(ObjectNode columns,ObjectNode asset,boolean minimal,List<String> issues,RowCsvRows.Relations relations,RowCsvRows rows) {
    Frozen(ObjectNode columns,ObjectNode asset,boolean minimal) { this(columns,asset,minimal,List.of(),RowCsvRows.Relations.NONE,null); }
    Frozen(ObjectNode columns,ObjectNode asset,boolean minimal,RowCsvRows rows) {
      this(columns,asset,minimal,rows.issues(),rows.relations(),rows);
    }

    ObjectNode counts(JsonNode plan,boolean versioned) {
      var counts=RowCsvRows.counts(plan,asset.required("rowGroups")).json();
      relations.describe(counts,versioned);
      return counts;
    }
  }

  /** The choices are those saved with the practice: without them the same file would give other rows. */
  static Frozen freeze(JsonNode basis,byte[] bytes,RowCsvChoices choices) {
    return freeze(basis,bytes,choices,null);
  }

  static Frozen freeze(JsonNode basis,byte[] bytes,RowCsvChoices choices,ObjectNode warnings) {
    return freeze(basis,bytes,choices,warnings,false,null);
  }

  /** The rule is the one saved with the practice, never the current one: the proof must come out identical. */
  static Frozen freeze(JsonNode basis,byte[] bytes,RowCsvChoices choices,ObjectNode warnings,boolean verifyReaders,
                       RowCsvReaderProofs.PartialRule rule) {
    var src=basis.required("source");
    require(RowV2.is(basis) && "CSV".equals(src.path("mode").asText())
        && "table:0".equals(src.at("/unitProfileRef/unitRef").asText()),"VALUE_EVIDENCE_MISSING");
    var projection=src.required("projection");
    var observed=src.required("observed");
    var stats=observed.required("columns");
    require("UTF-8".equals(projection.path("encoding").asText()) && bytes.length<=CsvLimits.BYTES,"CSV_DIALECT");
    var cells=new LinkedHashMap<String,ArrayNode>();
    var columns=JSON.createObjectNode();
    var asset=JSON.createObjectNode();
    asset.set("unitProfileRef",src.required("unitProfileRef"));
    asset.set("fileHash",observed.required("fileHash"));
    var hashes=asset.putArray("rowHashes");
    boolean controlled=RowV2.columnPolicy(basis);
    if (controlled) RowV2.csvAccess(basis,false);
    for (var leaf:basis.at("/plan/leaves")) {
      if (!controlled) RowV2.access(leaf);
      var field=leaf.required("field").asText();
      require(cells.put(field,JSON.createArrayNode())==null,"CSV_HEADER");
      if ("INCLUDE".equals(leaf.path("action").asText())) columns.set(field,cells.get(field));
    }
    try {
      var sha=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
      require(("sha256:"+HexFormat.of().formatHex(sha)).equals(observed.required("fileHash").asText()),"CSV_HASH");
      var text=CsvFormatAdapter.decode(bytes);
      var format=format(projection);
      try (var parser=new CsvRecords(text,format)) {
        require(!columns.isEmpty() && parser.getHeaderNames().size()==cells.size()
            && JSON.valueToTree(parser.getHeaderNames()).equals(projection.required("header"))
            && cells.keySet().equals(new HashSet<>(parser.getHeaderNames())),"CSV_HEADER");
        var readers=new LinkedHashMap<String,RowCsvReaderProofs.Column>();
        var contract=verifyReaders?RowCsvReaderProofs.contract(RowCsvReaderBinding.contract(basis)):null;
        if (verifyReaders) {
          require(cells.size()<=CsvLimits.TYPED_COLUMNS,"CSV_READER_LIMIT");
          for (var field:parser.getHeaderNames()) readers.put(field,new RowCsvReaderProofs.Column(contract));
        }
        var header=parser.getHeaderNames();
        var unreadable=new ArrayList<RowCsvRows.Code>();
        var masked=new HashMap<Integer,Map<String,String>>();
        int rows=0;
        require(observed.path("rowCount").isInt() && observed.get("rowCount").intValue()>0,"CSV_COUNTS");
        int expectedRows=observed.get("rowCount").intValue();
        for (var row:parser) {
          rows=parser.count();
          require(rows<=expectedRows && CsvLimits.readable(rows,cells.size()),"CSV_COUNTS");
          var reason=RowCsvRows.unreadable(row,header);
          boolean tooWide=reason==null && exceedsPage(row,header,rows);
          unreadable.add(tooWide && !choices.notRecords().contains(rows-1)?RowCsvRows.Code.NO_GROUP:reason);
          var included=JSON.createObjectNode();
          for (var column:cells.entrySet()) {
            var raw=reason==null?row.get(column.getKey()):"";
            var value=tooWide?"":delivered(raw);
            boolean oversized=raw.length()>MAX_CELL_CHARS;
            if (oversized) masked.computeIfAbsent(rows-1,k->new HashMap<>())
                .put(column.getKey(),digest(raw.getBytes(StandardCharsets.UTF_8)));
            if (verifyReaders) readers.get(column.getKey()).accept(value);
            JsonNode cell=value.isEmpty()?NullNode.instance:TextNode.valueOf(value);
            column.getValue().add(cell);
            if (columns.has(column.getKey())) {
              // Ingestion hashes a typed marker. Neither a missing cell nor literal JSON is that marker.
              if (oversized) included.putObject(column.getKey()).put("cellType","OVERSIZED_TEXT");
              else if (tooWide && !raw.isEmpty()) included.put(column.getKey(),raw);
              else included.set(column.getKey(),cell);
            }
          }
          hashes.add(hash(included));
        }
        require(rows==expectedRows,"CSV_COUNTS");
        if (verifyReaders) RowDraft.readers(basis,RowCsvReaderProofs.build((ObjectNode)src,contract,rule,List.copyOf(readers.values())));
        // One column at a time: the frequencies of the whole table would weigh more than its cells.
        for (var column:cells.entrySet()) {
          var field=column.getKey();
          var freq=JSON.createObjectNode();
          for (var cell:column.getValue()) if (!cell.isNull())
            freq.put(cell.textValue(),freq.path(cell.textValue()).asInt()+1);
          if (warnings!=null) {
            var reason=RowCsvAccess.warning(field,freq.fieldNames());
            if (reason!=null) warnings.put(field,reason);
          }
          var expected=stats.required(field);
          long missing=rows;
          for (var n:freq) missing-=n.asLong();
          require(expected.path("nullCount").isInt() && expected.get("nullCount").intValue()==missing
              && expected.path("distinctCount").isInt() && expected.get("distinctCount").intValue()==freq.size()
              && hash(freq).equals(expected.required("frequenciesHash").asText()),"CSV_FREQUENCIES");
        }
        var judged=RowCsvRows.classify(basis,cells,unreadable,choices,masked);
        asset.set("rowGroups",judged.outcome());
        return new Frozen(columns,asset,judged.minimal(),judged);
      }
    } catch (IOException|UncheckedIOException|java.security.NoSuchAlgorithmException e) {
      throw new IllegalArgumentException("VALUE_EVIDENCE_MISSING");
    }
  }

  /** What bounds a page is its size in bytes: a page of rows that is too large is halved. */
  static final int PAGE_ROWS=32768, MAX_CELL_CHARS=1_000_000;

  /** Empty text is the CSV representation of a null in the evidence page. */
  static String delivered(String raw) {
    return raw.length()>MAX_CELL_CHARS?"":raw;
  }

  // Before selection, reserve a single-row page for every field and the optional record exclusion.
  static boolean exceedsPage(CSVRecord row,List<String> header,int ordinal) {
    long upper=256+10L*header.size();
    for (int i=0;i<header.size();i++)
      upper+=6L*(header.get(i).length()+delivered(row.get(i)).length());
    if (upper<=MAX_BYTES) return false;
    var page=pageHeader(digest(new byte[0]),ordinal-1);
    page.withArray("notRecords").add(ordinal-1);
    if (Integer.toString(ordinal).length()>"null".length()) page.put("nextOffset",ordinal);
    else page.putNull("nextOffset");
    var columns=page.putObject("columns");
    for (int i=0;i<header.size();i++) {
      var value=delivered(row.get(i));
      columns.putArray(header.get(i)).add(value.isEmpty()?NullNode.instance:TextNode.valueOf(value));
    }
    return size(page)>MAX_BYTES;
  }

  private static ObjectNode pageHeader(String digest,int offset) {
    var page=JSON.createObjectNode().put("profileHash",digest).put("offset",offset);
    page.putArray("notRecords");
    return page;
  }

  static ObjectNode page(JsonNode basis,JsonNode columns,String digest,int offset,int limit) {
    return page(basis,columns,digest,offset,limit,MAX_BYTES);
  }

  /** The cells of a frozen table, whatever their form in memory. */
  interface Cells {
    /** Whether the field is present with exactly this number of rows. */
    boolean covers(String field,long rows);
    JsonNode at(String field,int row);
    default boolean notRecord(int row) { return false; }
  }

  static ObjectNode page(JsonNode basis,JsonNode columns,String digest,int offset,int limit,int pageBytes) {
    return page(basis,new Cells() {
      @Override public boolean covers(String field,long rows) {
        return columns.path(field).isArray() && columns.path(field).size()==rows;
      }
      @Override public JsonNode at(String field,int row) { return columns.get(field).get(row); }
    },digest,offset,limit,pageBytes);
  }

  static ObjectNode page(JsonNode basis,Cells cells,String digest,int offset,int limit,int pageBytes) {
    require("CSV".equals(basis.at("/source/mode").asText()) && hash(basis.required("source")).equals(digest)
        && offset>=0 && limit>0,"VALUE_EVIDENCE_MISSING");
    long count=basis.at("/source/observed/rowCount").asLong();
    require(offset<count || count==0 && offset==0,"ROW_PAGE");
    int end=(int)Math.min(count,offset+(long)Math.min(limit,PAGE_ROWS));
    var page=pageHeader(digest,offset);
    // Global ordinals within this page. The source, cells and their hashes stay intact.
    var excluded=page.withArray("notRecords");
    for (int i=offset;i<end;i++) if (cells.notRecord(i)) excluded.add(i);
    var slice=page.putObject("columns");
    boolean controlled=RowV2.columnPolicy(basis);
    if (controlled) RowV2.csvAccess(basis,false);
    for (var leaf:basis.at("/plan/leaves")) if ("INCLUDE".equals(leaf.path("action").asText())) {
      if (!controlled) RowV2.access(leaf);
      var f=leaf.path("field").asText();
      require(cells.covers(f,count),"VALUE_EVIDENCE_MISSING");
      var array=slice.putArray(f);
      for (int i=offset;i<end;i++) array.add(cells.at(f,i));
    }
    require(!slice.isEmpty(),"VALUE_EVIDENCE_MISSING");
    if (end==count) page.putNull("nextOffset"); else page.put("nextOffset",end);
    if (canonical(page).getBytes(StandardCharsets.UTF_8).length>Math.min(pageBytes,MAX_BYTES)) {
      require(end-offset>1,"ROW_SIZE");
      return page(basis,cells,digest,offset,(end-offset)/2,pageBytes);
    }
    return page;
  }
}
