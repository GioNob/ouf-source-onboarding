package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import org.apache.commons.csv.CSVFormat;

/** Parse only a content-addressed, authorized managed unit. Never use an API source as evidence. */
final class RowCsv {
  /** CSV cells are text. Derive statistics from the complete immutable file,
   * never from a preview or the caller's claimed profile. */
  static ObjectNode source(String id,JsonNode pin,String schemaVersion,String delimiter,byte[] bytes) {
    return scan(id,pin,schemaVersion,delimiter,bytes,null,null);
  }

  static RowCsvReaderProofs prove(String id,JsonNode pin,String schemaVersion,String delimiter,byte[] bytes,String contract) {
    return prove(id,pin,schemaVersion,delimiter,bytes,contract,null);
  }

  static RowCsvReaderProofs prove(String id,JsonNode pin,String schemaVersion,String delimiter,byte[] bytes,String contract,
                                  RowCsvReaderProofs.PartialRule rule) {
    var version=RowCsvReaderProofs.contract(contract);
    var readers=new ArrayList<RowCsvReaderProofs.Column>();
    var source=scan(id,pin,schemaVersion,delimiter,bytes,version,readers);
    return RowCsvReaderProofs.build(source,version,rule,readers);
  }

  private static ObjectNode scan(String id,JsonNode pin,String schemaVersion,String delimiter,byte[] bytes,
                                 RowCsvReaderProofs.Contract contract,List<RowCsvReaderProofs.Column> readers) {
    require(bytes.length<=10485760 && Set.of(",",";").contains(delimiter),"CSV_DIALECT");
    var source=JSON.createObjectNode().put("sourceId",id).put("mode","CSV").put("schemaVersion",schemaVersion);
    source.set("unitProfileRef",pin);
    var projection=source.putObject("projection").put("encoding","UTF-8").put("delimiter",delimiter).put("quote","\"");
    var columns=projection.putObject("columns");
    var observed=source.putObject("observed");
    var counts=new LinkedHashMap<String,ObjectNode>();
    try {
      observed.put("fileHash","sha256:"+HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
      var text=CsvFormatAdapter.decode(bytes);
      try (var parser=format(projection).parse(new StringReader(text))) {
        var header=parser.getHeaderNames();
        require(!header.isEmpty() && header.size()<=ManagedFileLimits.MAX_COLUMNS,"CSV_HEADER");
        if (readers!=null) {
          require(header.size()<=512,"CSV_READER_LIMIT");
          for (int i=0;i<header.size();i++) readers.add(new RowCsvReaderProofs.Column(contract));
        }
        projection.set("header",JSON.valueToTree(header));
        for (var field:header) {
          require(!field.isBlank() && field.length()<=ManagedFileLimits.MAX_COLUMN_NAME_CHARS &&
              counts.put(field,JSON.createObjectNode())==null,"CSV_HEADER");
        }
        var packed=readers==null?null:new FrequencyBuffer(bytes.length,header.size());
        int rows=0;
        for (var row:parser) {
          if (empty(row,header.size(),text)) continue;
          require(++rows<=10000 && (long)rows*header.size()<=2_000_000,"CSV_COUNTS");
          int ordinal=0;
          for (var field:header) {
            var value=row.get(field);
            if (readers!=null) {
              readers.get(ordinal++).accept(value);
              packed.add(value);
            } else if (!value.isEmpty()) {
              var freq=counts.get(field);
              freq.put(value,freq.path(value).asInt()+1);
            }
          }
        }
        require(rows>0,"CSV_COUNTS");
        var stats=observed.put("rowCount",rows).putObject("columns");
        int index=0;
        for (var field:header) {
          var freq=packed==null?counts.get(field):packed.frequencies(index++);
          int missing=rows;
          for (var count:freq) missing-=count.intValue();
          columns.putObject(field).put("type","string").put("description",field).put("nullable",missing>0);
          stats.putObject(field).put("nullCount",missing).put("distinctCount",freq.size()).put("frequenciesHash",hash(freq));
        }
      }
    } catch (IOException|UncheckedIOException|java.security.NoSuchAlgorithmException invalid) {
      throw new IllegalArgumentException("CSV_DIALECT");
    }
    source.put("schemaHash",SourceApiSchemaV2.fingerprint(schemaVersion,projection));
    RowSchema.V2.part("source",source);
    return source;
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

  private static CSVFormat format(JsonNode projection) {
    return CsvFormatAdapter.format(projection.required("delimiter").asText(),projection.required("quote").asText().charAt(0));
  }

  static boolean empty(org.apache.commons.csv.CSVRecord row,int width,String text) {
    int pos=Math.toIntExact(row.getCharacterPosition());
    if(width==1) {
      if(pos<text.length() && (text.charAt(pos)=='\r' || text.charAt(pos)=='\n')) return true;
    } else if(row.stream().allMatch(cell->CellWhitespace.trim(cell).isEmpty())) return true;
    if(row.size()<width || CsvFormatAdapter.overflow(row,width)) {
      int line=1;
      for(int i=0;i<pos;i++) {
        char c=text.charAt(i);
        if(c=='\r' || c=='\n' && (i==0 || text.charAt(i-1)!='\r')) line++;
      }
      throw new IllegalArgumentException((row.size()<width?"CSV incompleto alla riga ":"CSV con dati oltre le colonne alla riga ")+line);
    }
    return false;
  }

  static void keys(JsonNode basis,JsonNode columns) {
    keys(basis,columns,false);
  }

  static void keys(JsonNode basis,JsonNode columns,boolean enabled) {
    boolean local=enabled && RowLocalKey.present(basis);
    if (local) RowLocalKey.plan(basis);
    classify(basis,columns,true,local);
  }

  private static ArrayNode classify(JsonNode basis,JsonNode columns,boolean verifyKeys,boolean local) {
    var ordered=JSON.createArrayNode();
    var leaves=RowModel.index(basis.at("/plan/leaves"),"field");
    var groups=RowModel.index(basis.at("/plan/groups"),"id");
    int count=basis.at("/source/observed/rowCount").intValue();
    var assigned=new HashMap<JsonNode,List<Integer>>();
    JsonNode fallback=null;
    for (var group:groups.values()) {
      require(!group.path("reason").asText().isBlank(),"GROUP_REASON");
      if (group.path("when").isEmpty()) {
        require(fallback==null,"DUPLICATE_DEFAULT");
        fallback=group;
      }
    }
    for (int i=0;i<count;i++) {
      JsonNode match=null;
      for (var group:groups.values()) {
        if (group==fallback) continue;
        boolean matches=true;
        for (var condition:group.get("when")) {
          var value=columns.required(condition.get("field").asText()).required(i);
          if (!value.isTextual() || !RowModel.strings(condition.get("in")).contains(value.textValue())) matches=false;
        }
        if (matches) {
          require(match==null,"GROUP_OVERLAP");
          match=group;
        }
      }
      if (match==null) match=fallback;
      require(match!=null,"GROUP_MISSING");
      ordered.add(match.required("id"));
      if ("INCLUDE".equals(match.path("action").asText()))
        assigned.computeIfAbsent(match,k->new ArrayList<>()).add(i);
    }
    require(!assigned.isEmpty(),"NO_RECORD_GROUP");
    if (!verifyKeys) return ordered;
    for (var group:groups.values()) if (group.has("key")) {
      var key=group.get("key");
      require(!key.isEmpty() && key.size()<=3 && RowModel.strings(key).size()==key.size(),"RECORD_KEY");
      for (var field:key) {
        var leaf=leaves.get(field.asText());
        require(leaf!=null && columns.has(field.asText()) && "record".equals(leaf.at("/target/node").asText())
            && (local && RowLocalKey.technical(leaf)
                || "IDENTITY".equals(leaf.at("/target/role").asText()) && !leaf.at("/target/propertyIri").asText().isBlank()),"RECORD_KEY");
      }
      var rows=assigned.getOrDefault(group,List.of());
      // Test the full ordered tuple and every maximal proper non-empty subset.
      for (int skip=-1;skip<(key.size()==1?0:key.size());skip++) {
        var tuples=new HashSet<List<String>>();
        for (int i:rows) {
          var tuple=new ArrayList<String>();
          for (int j=0;j<key.size();j++) if (j!=skip) {
            var cell=columns.required(key.get(j).asText()).required(i);
            String value=cell.isTextual()?CellWhitespace.trim(cell.textValue()):"";
            require(!value.isEmpty(),"KEY_INCOMPLETE");
            tuple.add(value);
          }
          tuples.add(tuple);
        }
        require(skip<0 ? tuples.size()==rows.size() : tuples.size()<rows.size(),"KEY_UNIQUENESS_OR_MINIMALITY");
      }
    }
    return ordered;
  }

  static ObjectNode snapshot(JsonNode basis,byte[] bytes) {
    return freeze(basis,bytes).columns();
  }

  record Frozen(ObjectNode columns,ObjectNode asset) {}

  static Frozen freeze(JsonNode basis,byte[] bytes) {
    return freeze(basis,bytes,null);
  }

  static Frozen freeze(JsonNode basis,byte[] bytes,ObjectNode warnings) {
    return freeze(basis,bytes,warnings,false);
  }

  static Frozen freeze(JsonNode basis,byte[] bytes,ObjectNode warnings,boolean verifyReaders) {
    return freeze(basis,bytes,warnings,verifyReaders,null);
  }

  /** The rule is the one saved with the practice, never the current one: the proof must come out identical. */
  static Frozen freeze(JsonNode basis,byte[] bytes,ObjectNode warnings,boolean verifyReaders,
                       RowCsvReaderProofs.PartialRule rule) {
    var src=basis.required("source");
    require(RowV2.is(basis) && "CSV".equals(src.path("mode").asText())
        && "table:0".equals(src.at("/unitProfileRef/unitRef").asText()),"VALUE_EVIDENCE_MISSING");
    var projection=src.required("projection");
    var observed=src.required("observed");
    var stats=observed.required("columns");
    require("UTF-8".equals(projection.path("encoding").asText()) && bytes.length<=10485760,"CSV_DIALECT");
    var counts=new LinkedHashMap<String,ObjectNode>();
    var columns=JSON.createObjectNode();
    var asset=JSON.createObjectNode();
    asset.set("unitProfileRef",src.required("unitProfileRef"));
    asset.set("fileHash",observed.required("fileHash"));
    var hashes=asset.putArray("rowHashes");
    var dateFields=new HashSet<String>();
    boolean controlled=RowV2.columnPolicy(basis);
    if (controlled) RowV2.csvAccess(basis,false);
    for (var leaf:basis.at("/plan/leaves")) {
      if (!controlled) RowV2.access(leaf);
      var field=leaf.required("field").asText();
      require(counts.put(field,JSON.createObjectNode())==null,"CSV_HEADER");
      var reader=RowCsvReaderProofs.Reader.named(leaf.path("reader").asText());
      if (reader!=null && reader.dates()) dateFields.add(field);
      if ("INCLUDE".equals(leaf.path("action").asText())) columns.putArray(field);
    }
    try {
      var sha=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
      require(("sha256:"+HexFormat.of().formatHex(sha)).equals(observed.required("fileHash").asText()),"CSV_HASH");
      var text=CsvFormatAdapter.decode(bytes);
      var format=format(projection);
      try (var parser=format.parse(new StringReader(text))) {
        require(!columns.isEmpty() && parser.getHeaderNames().size()==counts.size()
            && JSON.valueToTree(parser.getHeaderNames()).equals(projection.required("header"))
            && counts.keySet().equals(new HashSet<>(parser.getHeaderNames())),"CSV_HEADER");
        var readers=new LinkedHashMap<String,RowCsvReaderProofs.Column>();
        var contract=verifyReaders?RowCsvReaderProofs.contract(RowCsvReaderBinding.contract(basis)):null;
        if (verifyReaders) {
          require(counts.size()<=512,"CSV_READER_LIMIT");
          for (var field:parser.getHeaderNames()) readers.put(field,new RowCsvReaderProofs.Column(contract));
        }
        int rows=0;
        for (var row:parser) {
          if (empty(row,counts.size(),text)) continue;
          require(++rows<=10000 && rows<=observed.required("rowCount").asLong()
              && (long)rows*counts.size()<=2_000_000,"CSV_COUNTS");
          var included=JSON.createObjectNode();
          for (var field:counts.keySet()) {
            var value=row.get(field);
            if (verifyReaders) readers.get(field).accept(value);
            if (!value.isEmpty()) {
              var freq=counts.get(field);
              freq.put(value,freq.path(value).asInt()+1);
            }
            if (columns.has(field)) {
              included.put(field,value.isEmpty()?null:value);
              ((ArrayNode)columns.get(field)).add(included.get(field));
            }
          }
          hashes.add(hash(included));
        }
        require(rows==observed.required("rowCount").asLong(),"CSV_COUNTS");
        if (verifyReaders) RowDraft.readers(basis,RowCsvReaderProofs.build((ObjectNode)src,contract,rule,List.copyOf(readers.values())));
        for (var field:counts.keySet()) {
          var freq=counts.get(field);
          if (warnings!=null) {
            var reason=RowCsvAccess.warning(field,freq.fieldNames(),dateFields.contains(field));
            if (reason!=null) warnings.put(field,reason);
          }
          var expected=stats.required(field);
          long missing=rows;
          for (var n:freq) missing-=n.asLong();
          require(expected.required("nullCount").asLong()==missing && expected.required("distinctCount").asLong()==freq.size()
              && hash(freq).equals(expected.required("frequenciesHash").asText()),"CSV_FREQUENCIES");
        }
      }
      asset.set("rowGroups",classify(basis,columns,false,false));
      return new Frozen(columns,asset);
    } catch (IOException|UncheckedIOException|java.security.NoSuchAlgorithmException e) {
      throw new IllegalArgumentException("VALUE_EVIDENCE_MISSING");
    }
  }

  static ObjectNode page(JsonNode basis,JsonNode columns,String digest,int offset,int limit) {
    return page(basis,columns,digest,offset,limit,MAX_BYTES);
  }

  /** The cells of a frozen table, whatever their form in memory. */
  interface Cells {
    /** Whether the field is present with exactly this number of rows. */
    boolean covers(String field,long rows);
    JsonNode at(String field,int row);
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
    int end=(int)Math.min(count,offset+(long)Math.min(limit,512));
    var page=JSON.createObjectNode().put("profileHash",digest).put("offset",offset);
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
