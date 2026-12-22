package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** Only the redacted projection crosses the owner boundary. */
record RowCsvReaderProofs(ObjectNode source,ObjectNode full,ObjectNode transport) {
  static final String CONTRACT="ouf.csv-reader-proofs.v1";
  static final String INTEGER="INTEGER_V1", DATE="DATE_ISO_V1";
  static final String INVALID="CSV_READER_PROOF_INVALID", MISMATCH="CSV_READER_PROOF_MISMATCH";
  static final String BINDING="CSV_READER_BINDING_MISMATCH", LIMIT="CSV_READER_LIMIT";
  static final String IDENTITY="CSV_IDENTITY_READER_FORBIDDEN", ZERO="CSV_READER_LEADING_ZERO";
  static final String DISABLED="CSV_TYPED_NOT_NEGOTIATED";
  static final Set<String> ERRORS=Set.of(INVALID,MISMATCH,BINDING,LIMIT,IDENTITY,ZERO,DISABLED);
  private static final Pattern NUMBER=Pattern.compile("[+-]?[0-9]+");
  private static final Pattern ISO=Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

  static final class Column {
    private int empty,blank,present,numbers,dates,zero,outside,over;
    private BigInteger low,high;
    private String first,last;

    void accept(String raw) {
      if (raw.isEmpty()) { empty++; return; }
      String value=CellWhitespace.trim(raw);
      if (value.isEmpty()) { blank++; return; }
      present++;
      if (NUMBER.matcher(value).matches()) {
        numbers++;
        int start=value.startsWith("+") || value.startsWith("-") ? 1:0;
        if (value.length()-start>1 && value.charAt(start)=='0') zero++;
        if (value.length()-start>256) over++;
        // Count out-of-range values even for enormous zero-padded inputs.
        int significant=start;
        while (significant<value.length() && value.charAt(significant)=='0') significant++;
        if (value.length()-significant>256) { outside++; return; }
        var n=significant==value.length()?BigInteger.ZERO:new BigInteger(value.substring(significant));
        if (value.startsWith("-")) n=n.negate();
        if (n.bitLength()>31) outside++;
        if (low==null || n.compareTo(low)<0) low=n;
        if (high==null || n.compareTo(high)>0) high=n;
      } else if (date(value)) {
        dates++;
        if (first==null || value.compareTo(first)<0) first=value;
        if (last==null || value.compareTo(last)>0) last=value;
      }
    }

    ObjectNode result(int ordinal) {
      var c=JSON.createObjectNode().put("ordinal",ordinal).put("nullCount",empty)
          .put("blankCount",blank).put("nonNullCount",present);
      c.putObject(INTEGER).put("validCount",numbers).put("invalidCount",present-numbers)
          .put("leadingZeroCount",zero).put("outsideIntCount",outside).put("overLimitCount",over)
          .put("min",over>0 || low==null?null:low.toString()).put("max",over>0 || high==null?null:high.toString());
      c.putObject(DATE).put("validCount",dates).put("invalidCount",present-dates).put("min",first).put("max",last);
      return c;
    }
  }

  private static boolean date(String s) {
    if (s.length()!=10 || !ISO.matcher(s).matches()) return false;
    try { return LocalDate.parse(s).getYear()>0; }
    catch (DateTimeException invalid) { return false; }
  }

  static RowCsvReaderProofs build(ObjectNode source,List<Column> readers) {
    var p=JSON.createObjectNode().put("contract",CONTRACT).put("profileHash",hash(source));
    p.set("fileHash",source.at("/observed/fileHash"));
    p.set("unitProfileRef",source.required("unitProfileRef"));
    p.set("rowCount",source.at("/observed/rowCount"));
    var columns=p.putArray("columns");
    for (var reader:readers) columns.add(reader.result(columns.size()));
    return project(source,p);
  }

  static ObjectNode bounded(ObjectNode doc,int limit) {
    require(canonical(doc).getBytes(StandardCharsets.UTF_8).length<=limit,"ROW_SIZE");
    return doc;
  }

  private static int count(JsonNode c,String field,int max) {
    var v=c.path(field);
    require(v.isInt() && v.intValue()>=0 && v.intValue()<=max,INVALID);
    return v.intValue();
  }

  private static int check(JsonNode proof,int n,boolean integer) {
    require(proof.isObject() && proof.size()==(integer?7:4),INVALID);
    int valid=count(proof,"validCount",n);
    require(valid+count(proof,"invalidCount",n)==n,INVALID);
    int over=0,outside=0;
    if (integer) {
      count(proof,"leadingZeroCount",valid);
      outside=count(proof,"outsideIntCount",valid);
      over=count(proof,"overLimitCount",valid);
    }
    var min=proof.path("min");
    var max=proof.path("max");
    if (valid==0 || over>0) require(min.isNull() && max.isNull(),INVALID);
    else {
      require(min.isTextual() && max.isTextual() && (valid>1 || min.equals(max)),INVALID);
      String a=min.textValue(),b=max.textValue();
      if (integer) {
        for (String value:List.of(a,b))
          require(value.matches("0|-?[1-9][0-9]{0,255}"),INVALID);
        var l=new BigInteger(a);
        var h=new BigInteger(b);
        require(l.compareTo(h)<=0 && (outside>0)==(l.bitLength()>31 || h.bitLength()>31),INVALID);
      } else require(date(a) && date(b) && a.compareTo(b)<=0,INVALID);
    }
    return valid;
  }

  static RowCsvReaderProofs project(ObjectNode source,ObjectNode p) {
    bounded(p,512*1024);
    var header=source.at("/projection/header");
    require(p.size()==6 && CONTRACT.equals(p.path("contract").textValue()) && p.path("columns").isArray()
        && header.size()>0 && header.size()<=512 && p.path("columns").size()==header.size(),INVALID);
    require(hash(source).equals(p.path("profileHash").textValue())
        && source.at("/observed/fileHash").equals(p.get("fileHash"))
        && source.path("unitProfileRef").equals(p.get("unitProfileRef")),MISMATCH);
    require("table:0".equals(SourceUnitProfiles.Reference.parse(p.path("unitProfileRef")).unitRef()),INVALID);
    int rows=count(p,"rowCount",10000);
    require(rows>0 && rows==source.at("/observed/rowCount").intValue(),MISMATCH);
    var s=p.deepCopy();
    int i=0;
    for (var c:s.path("columns")) {
      require(c.isObject() && c.size()==6 && count(c,"ordinal",511)==i,INVALID);
      int missing=count(c,"nullCount",rows), n=count(c,"nonNullCount",rows);
      require(missing==source.at("/observed/columns").path(header.get(i++).textValue()).path("nullCount").asInt(-1),MISMATCH);
      require(missing+count(c,"blankCount",rows)+n==rows
          && check(c.path(INTEGER),n,true)+check(c.path(DATE),n,false)<=n,INVALID);
      var digest=hash(JSON.createArrayNode().add(CONTRACT).add(p.get("profileHash")).add(c));
      ((ObjectNode)c).put("columnHash",digest);
      for (String key:List.of(INTEGER,DATE)) ((ObjectNode)c.get(key)).remove(List.of("min","max"));
    }
    return new RowCsvReaderProofs(source,p,bounded(s,256*1024));
  }

  ObjectNode marker() {
    return JSON.createObjectNode().put("contract",CONTRACT).put("proofHash",hash(transport));
  }

  ObjectNode envelope() {
    var out=JSON.createObjectNode().put("contract",CONTRACT);
    out.set("source",source);
    out.set("readerProofs",transport);
    return bounded(out,MAX_BYTES);
  }
}
