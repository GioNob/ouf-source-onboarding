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
  static final String V1="ouf.csv-reader-proofs.v1", V2="ouf.csv-reader-proofs.v2", V3="ouf.csv-reader-proofs.v3";
  /** Names the protocol of the readiness probe, whatever the version of the proof. */
  static final String READY_PROFILE=V1;
  private static final String XSD="http://www.w3.org/2001/XMLSchema#", AMBIGUOUS="ambiguousCount";
  static final String INVALID="CSV_READER_PROOF_INVALID", MISMATCH="CSV_READER_PROOF_MISMATCH";
  static final String BINDING="CSV_READER_BINDING_MISMATCH", LIMIT="CSV_READER_LIMIT";
  static final String IDENTITY="CSV_IDENTITY_READER_FORBIDDEN", ZERO="CSV_READER_LEADING_ZERO";
  static final String DISABLED="CSV_TYPED_NOT_NEGOTIATED";
  static final Set<String> ERRORS=Set.of(INVALID,MISMATCH,BINDING,LIMIT,IDENTITY,ZERO,DISABLED);
  private static final Pattern NUMBER=Pattern.compile("[+-]?[0-9]+");

  /** The only list of proven readers, with their ranges and the counters that each one adds to the proof. */
  enum Reader {
    INTEGER_V1(null,Set.of(XSD+"integer",XSD+"int"),List.of("leadingZeroCount","outsideIntCount","overLimitCount")),
    DATE_ISO_V1("(?<y>[0-9]{4})-(?<m>[0-9]{2})-(?<d>[0-9]{2})",Set.of(XSD+"date"),List.of()),
    DATE_DMY_V1("(?<d>[0-9]{2})/(?<m>[0-9]{2})/(?<y>[0-9]{4})",Set.of(XSD+"date"),List.of(AMBIGUOUS)),
    DATE_DMY_DASH_V1("(?<d>[0-9]{2})-(?<m>[0-9]{2})-(?<y>[0-9]{4})",Set.of(XSD+"date"),List.of(AMBIGUOUS));

    private final Pattern form;
    final Set<String> ranges;
    final List<String> counters;

    Reader(String form,Set<String> ranges,List<String> counters) {
      this.form=form==null?null:Pattern.compile(form);
      this.ranges=ranges;
      this.counters=counters;
    }

    private java.util.regex.Matcher shaped(String s) {
      if (s.length()!=10) return null;
      var m=form.matcher(s);
      return m.matches()?m:null;
    }

    /** A day of the calendar, including those of year 0, which is a leap year. */
    private static LocalDate day(java.util.regex.Matcher m) {
      try {
        return LocalDate.of(Integer.parseInt(m.group("y")),Integer.parseInt(m.group("m")),Integer.parseInt(m.group("d")));
      } catch (DateTimeException invalid) { return null; }
    }

    LocalDate date(String s) {
      var m=shaped(s);
      var day=m==null?null:day(m);
      return day!=null && day.getYear()>0?day:null;
    }

    /**
     * A cell with digits that this reader refuses although a person could understand it: emptying it would lose data.
     * In the form of the reader only a real day of year 0 is understandable. Every other cell of that form is unreadable.
     */
    boolean otherFormat(String s) {
      if (form==null) return !NUMBER.matcher(s).matches();
      var m=shaped(s);
      if (m==null) return true;
      var day=day(m);
      return day!=null && day.getYear()==0;
    }

    boolean dates() { return form!=null; }

    static Reader named(String id) {
      for (var reader:values()) if (reader.name().equals(id)) return reader;
      return null;
    }
  }

  /** A saved proof must stay reproducible: a published contract never changes its readers or its limit. */
  record Contract(String id,int fullBytes,List<Reader> readers,boolean partial) {}
  private static final Map<String,Contract> CONTRACTS=Map.of(
      V1,new Contract(V1,512*1024,List.of(Reader.INTEGER_V1,Reader.DATE_ISO_V1),false),
      V2,new Contract(V2,1024*1024,List.of(Reader.values()),false),
      V3,new Contract(V3,1024*1024,List.of(Reader.values()),true));

  /** How many unreadable cells a column may have. Each practice keeps the rule of its opening. */
  record PartialRule(int minReadablePerMille,int minValues) {
    static boolean allowed(int minReadablePerMille,int minValues) {
      return minReadablePerMille>=900 && minReadablePerMille<=1000 && minValues>=1 && minValues<=10000;
    }

    PartialRule { require(allowed(minReadablePerMille,minValues),INVALID); }

    /** The rule of a proof, or null when its contract has none. */
    static PartialRule of(JsonNode proofs) {
      var rule=proofs.get("partialRule");
      if (rule==null) return null;
      require(rule.isObject() && rule.size()==2,INVALID);
      return new PartialRule(count(rule,"minReadablePerMille",1000),count(rule,"minValues",10000));
    }

    ObjectNode json() {
      return JSON.createObjectNode().put("minReadablePerMille",minReadablePerMille).put("minValues",minValues);
    }

    /** The only reader that the counts let apply despite some unreadable cells. The cells may still deny it. */
    private Reader candidate(Contract contract,JsonNode column) {
      Reader only=null;
      for (var reader:contract.readers()) if (column.path(reader.name()).path("validCount").asInt()>0) {
        if (only!=null) return null;
        only=reader;
      }
      if (only==null) return null;
      var proof=column.path(only.name());
      int n=column.path("nonNullCount").asInt();
      for (String counter:List.of(AMBIGUOUS,"leadingZeroCount","overLimitCount")) if (proof.path(counter).asInt()>0) return null;
      return n>=minValues && proof.path("invalidCount").asInt()>0
          && proof.path("validCount").asInt()*1000L>=n*(long)minReadablePerMille?only:null;
    }
  }

  static Set<String> contracts() { return CONTRACTS.keySet(); }

  static Contract contract(String id) {
    var contract=id==null?null:CONTRACTS.get(id);
    require(contract!=null,INVALID);
    return contract;
  }

  private static final class Dates {
    private int valid,ambiguous;
    private boolean certain;
    private LocalDate first,last;

    void accept(LocalDate date) {
      valid++;
      // One reader covers the whole column: a single day after the 12th settles the order for all its values.
      if (date.getDayOfMonth()>12) certain=true;
      else if (date.getDayOfMonth()!=date.getMonthValue()) ambiguous++;
      if (first==null || date.isBefore(first)) first=date;
      if (last==null || date.isAfter(last)) last=date;
    }
  }

  static final class Column {
    private int empty,blank,present,numbers,zero,outside,over;
    private BigInteger low,high;
    private final Map<Reader,Dates> dates=new EnumMap<>(Reader.class);
    private final Contract contract;
    // The readers that met a cell in another format.
    private final Set<Reader> denied=EnumSet.noneOf(Reader.class);

    Column(Contract contract) {
      this.contract=contract;
      for (var reader:contract.readers()) if (reader.dates()) dates.put(reader,new Dates());
    }

    void accept(String raw) {
      if (raw.isEmpty()) { empty++; return; }
      String value=CellWhitespace.trim(raw);
      if (value.isEmpty()) { blank++; return; }
      present++;
      if (contract.partial() && value.chars().anyMatch(c->c>='0' && c<='9'))
        for (var reader:contract.readers()) if (!denied.contains(reader) && reader.otherFormat(value)) denied.add(reader);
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
      } else for (var reader:dates.entrySet()) {
        var date=reader.getKey().date(value);
        if (date!=null) { reader.getValue().accept(date); return; }
      }
    }

    ObjectNode result(int ordinal) { return result(ordinal,null); }

    ObjectNode result(int ordinal,PartialRule rule) {
      var c=JSON.createObjectNode().put("ordinal",ordinal).put("nullCount",empty)
          .put("blankCount",blank).put("nonNullCount",present);
      c.putObject(Reader.INTEGER_V1.name()).put("validCount",numbers).put("invalidCount",present-numbers)
          .put("leadingZeroCount",zero).put("outsideIntCount",outside).put("overLimitCount",over)
          .put("min",over>0 || low==null?null:low.toString()).put("max",over>0 || high==null?null:high.toString());
      dates.forEach((reader,d)->{
        var proof=c.putObject(reader.name()).put("validCount",d.valid).put("invalidCount",present-d.valid)
            .put("min",d.first==null?null:d.first.toString()).put("max",d.last==null?null:d.last.toString());
        if (reader.counters.contains(AMBIGUOUS)) proof.put(AMBIGUOUS,d.certain?0:d.ambiguous);
      });
      if (contract.partial()) {
        var reader=rule.candidate(contract,c);
        c.put("partial",reader!=null && !denied.contains(reader));
      }
      return c;
    }
  }

  static RowCsvReaderProofs build(ObjectNode source,Contract contract,PartialRule rule,List<Column> readers) {
    require(contract.partial()==(rule!=null),INVALID);
    var p=JSON.createObjectNode().put("contract",contract.id()).put("profileHash",hash(source));
    p.set("fileHash",source.at("/observed/fileHash"));
    p.set("unitProfileRef",source.required("unitProfileRef"));
    p.set("rowCount",source.at("/observed/rowCount"));
    if (rule!=null) p.set("partialRule",rule.json());
    var columns=p.putArray("columns");
    for (var reader:readers) columns.add(reader.result(columns.size(),rule));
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

  private static int check(JsonNode proof,int n,Reader reader) {
    require(proof.isObject() && proof.size()==4+reader.counters.size(),INVALID);
    int valid=count(proof,"validCount",n);
    require(valid+count(proof,"invalidCount",n)==n,INVALID);
    for (String counter:reader.counters) count(proof,counter,valid);
    int over=proof.path("overLimitCount").asInt(), outside=proof.path("outsideIntCount").asInt();
    var min=proof.path("min");
    var max=proof.path("max");
    if (valid==0 || over>0) require(min.isNull() && max.isNull(),INVALID);
    else {
      require(min.isTextual() && max.isTextual() && (valid>1 || min.equals(max)),INVALID);
      String a=min.textValue(),b=max.textValue();
      if (reader==Reader.INTEGER_V1) {
        for (String value:List.of(a,b))
          require(value.matches("0|-?[1-9][0-9]{0,255}"),INVALID);
        var l=new BigInteger(a);
        var h=new BigInteger(b);
        require(l.compareTo(h)<=0 && (outside>0)==(l.bitLength()>31 || h.bitLength()>31),INVALID);
      } else {
        var from=Reader.DATE_ISO_V1.date(a);
        var until=Reader.DATE_ISO_V1.date(b);
        require(from!=null && until!=null && !from.isAfter(until) && (proof.path(AMBIGUOUS).asInt()==0
            || from.getDayOfMonth()<=12 && until.getDayOfMonth()<=12),INVALID);
      }
    }
    return valid;
  }

  /** The digest covers the extremes, which never leave the owner. */
  static ObjectNode redact(Contract contract,JsonNode profileHash,ObjectNode column) {
    column.put("columnHash",hash(JSON.createArrayNode().add(contract.id()).add(profileHash).add(column)));
    for (var reader:contract.readers()) ((ObjectNode)column.get(reader.name())).remove(List.of("min","max"));
    return column;
  }

  static RowCsvReaderProofs project(ObjectNode source,ObjectNode p) {
    var contract=contract(p.path("contract").textValue());
    bounded(p,contract.fullBytes());
    var header=source.at("/projection/header");
    var rule=PartialRule.of(p);
    require(contract.partial()==(rule!=null) && p.size()==(rule==null?6:7) && p.path("columns").isArray()
        && header.size()>0 && header.size()<=CsvLimits.TYPED_COLUMNS && p.path("columns").size()==header.size(),INVALID);
    require(hash(source).equals(p.path("profileHash").textValue())
        && source.at("/observed/fileHash").equals(p.get("fileHash"))
        && source.path("unitProfileRef").equals(p.get("unitProfileRef")),MISMATCH);
    require("table:0".equals(SourceUnitProfiles.Reference.parse(p.path("unitProfileRef")).unitRef()),INVALID);
    int rows=count(p,"rowCount",CsvLimits.ROWS);
    require(rows>0 && p.get("rowCount").equals(source.at("/observed/rowCount")),MISMATCH);
    var s=p.deepCopy();
    int i=0;
    for (var c:s.path("columns")) {
      require(c.isObject() && c.size()==(rule==null?4:5)+contract.readers().size() && count(c,"ordinal",511)==i,INVALID);
      int missing=count(c,"nullCount",rows), n=count(c,"nonNullCount",rows);
      var stats=source.at("/observed/columns").path(header.get(i++).textValue());
      require(c.get("nullCount").equals(stats.get("nullCount")),MISMATCH);
      int valid=0;
      for (var reader:contract.readers()) valid+=check(c.path(reader.name()),n,reader);
      require(missing+count(c,"blankCount",rows)+n==rows && valid<=n,INVALID);
      if (rule!=null) require(c.path("partial").isBoolean()
          && (!c.path("partial").booleanValue() || rule.candidate(contract,c)!=null),INVALID);
      redact(contract,p.get("profileHash"),(ObjectNode)c);
    }
    return new RowCsvReaderProofs(source,p,bounded(s,256*1024));
  }

  Contract contract() { return contract(full.path("contract").textValue()); }

  PartialRule rule() { return PartialRule.of(full); }

  ObjectNode marker() {
    return JSON.createObjectNode().put("contract",contract().id()).put("proofHash",hash(transport));
  }

  ObjectNode envelope() {
    var out=JSON.createObjectNode().put("contract",contract().id());
    out.set("source",source);
    out.set("readerProofs",transport);
    return bounded(out,MAX_BYTES);
  }
}
