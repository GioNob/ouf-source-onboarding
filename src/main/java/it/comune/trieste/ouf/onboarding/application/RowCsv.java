package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.apache.commons.csv.CSVFormat;

/** Parse only a content-addressed, authorized managed unit. Never use an API source as evidence. */
final class RowCsv {
  static ObjectNode snapshot(JsonNode basis,byte[] bytes) {
    return freeze(basis,bytes).columns();
  }

  record Frozen(ObjectNode columns,ObjectNode asset) {}

  static Frozen freeze(JsonNode basis,byte[] bytes) {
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
    for (var leaf:basis.at("/plan/leaves")) {
      RowV2.access(leaf);
      var field=leaf.required("field").asText();
      require(counts.put(field,JSON.createObjectNode())==null,"CSV_HEADER");
      if ("INCLUDE".equals(leaf.path("action").asText())) columns.putArray(field);
    }
    try {
      var sha=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
      require(("sha256:"+HexFormat.of().formatHex(sha)).equals(observed.required("fileHash").asText()),"CSV_HASH");
      var text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      var format=CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).setIgnoreEmptyLines(false)
          .setDelimiter(projection.required("delimiter").asText()).setQuote(projection.required("quote").asText().charAt(0)).get();
      try (var parser=format.parse(new StringReader(text))) {
        require(!columns.isEmpty() && parser.getHeaderNames().size()==counts.size()
            && JSON.valueToTree(parser.getHeaderNames()).equals(projection.required("header"))
            && counts.keySet().equals(new HashSet<>(parser.getHeaderNames())),"CSV_HEADER");
        int rows=0;
        for (var row:parser) {
          require(row.isConsistent() && ++rows<=10000 && rows<=observed.required("rowCount").asLong()
              && (long)rows*counts.size()<=2_000_000,"CSV_COUNTS");
          var included=JSON.createObjectNode();
          for (var field:counts.keySet()) {
            var value=row.get(field);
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
        for (var field:counts.keySet()) {
          var freq=counts.get(field);
          var expected=stats.required(field);
          long missing=rows;
          for (var n:freq) missing-=n.asLong();
          require(expected.required("nullCount").asLong()==missing && expected.required("distinctCount").asLong()==freq.size()
              && hash(freq).equals(expected.required("frequenciesHash").asText()),"CSV_FREQUENCIES");
        }
      }
      return new Frozen(columns,asset);
    } catch (IOException|UncheckedIOException|java.security.NoSuchAlgorithmException e) {
      throw new IllegalArgumentException("VALUE_EVIDENCE_MISSING");
    }
  }

  static ObjectNode page(JsonNode basis,JsonNode columns,String digest,int offset,int limit) {
    require("CSV".equals(basis.at("/source/mode").asText()) && hash(basis.required("source")).equals(digest)
        && offset>=0 && limit>0 && !columns.isEmpty(),"VALUE_EVIDENCE_MISSING");
    long count=basis.at("/source/observed/rowCount").asLong();
    require(offset<count || count==0 && offset==0,"ROW_PAGE");
    int end=(int)Math.min(count,offset+(long)Math.min(limit,512));
    var page=JSON.createObjectNode().put("profileHash",digest).put("offset",offset);
    var slice=page.putObject("columns");
    for (var leaf:basis.at("/plan/leaves")) if ("INCLUDE".equals(leaf.path("action").asText())) {
      RowV2.access(leaf);
      var f=leaf.path("field").asText();
      var cells=columns.required(f);
      require(cells.isArray() && cells.size()==count,"VALUE_EVIDENCE_MISSING");
      var array=slice.putArray(f);
      for (int i=offset;i<end;i++) array.add(cells.get(i));
    }
    if (end==count) page.putNull("nextOffset"); else page.put("nextOffset",end);
    if (canonical(page).getBytes(StandardCharsets.UTF_8).length>MAX_BYTES) {
      require(end-offset>1,"ROW_SIZE");
      return page(basis,columns,digest,offset,(end-offset)/2);
    }
    return page;
  }
}
