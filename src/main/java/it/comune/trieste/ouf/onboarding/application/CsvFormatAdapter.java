package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ManagedFileProfiler.*;
import java.util.*;
import java.io.*;
import java.nio.charset.*;
import org.apache.commons.csv.*;

final class CsvFormatAdapter implements ManagedFileFormatAdapter {
  private final CsvLimits limits;

  CsvFormatAdapter() { this(CsvLimits.DEFAULT); }
  CsvFormatAdapter(CsvLimits limits) { this.limits=limits; }

  static String decode(byte[] bytes) {
    String text;
    try {
      text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    } catch(CharacterCodingException e) {throw new IllegalArgumentException("CSV must be valid UTF-8 text",e);}
    if(text.startsWith("\uFEFF"))text=text.substring(1);
    if(text.indexOf('\u0000')>=0)throw new IllegalArgumentException("CSV must be UTF-8 text");
    return text;
  }

  static CSVFormat format(String delimiter,char quote) {
    return CSVFormat.RFC4180.builder().setDelimiter(delimiter).setQuote(quote).setHeader()
        .setSkipHeaderRecord(true).setDuplicateHeaderMode(DuplicateHeaderMode.ALLOW_ALL).get();
  }

  private static CsvRecords open(String text,char separator) throws IOException {
    return new CsvRecords(text,format(String.valueOf(separator),'"'));
  }

  @Override public Profile profile(byte[] bytes) {
    return countedProfile(bytes,null);
  }

  /** The tally, if any, counts the same rows. It never changes the profile. */
  Profile countedProfile(byte[] bytes,RowCsvTally tally) {
    String text=decode(bytes);
    char separator=delimiter(text);
    try(var parser=open(text,separator)) {
      List<String> headers=parser.getHeaderNames();validateHeaders(headers);
      if(tally!=null)tally.attempt(()->tally.header(headers,String.valueOf(separator)));
      List<Set<String>> distinct=new ArrayList<>(headers.size());
      for(int c=0;c<headers.size();c++)distinct.add(new HashSet<>());
      String[] types=new String[headers.size()];boolean[] nullable=new boolean[headers.size()];
      int[] present=new int[headers.size()];
      List<Map<String,String>> sample=new ArrayList<>(5);int rows=0,out=0,maxCellChars=0;
      var isolated=new ArrayList<Isolation>();
      int isolatedMaxChars=0;
      for(CSVRecord record:parser) {
        rows=parser.count();
        if(rows>limits.maxRows())continue;
        var reason=RowCsvRows.unreadable(record,headers);
        if(tally!=null)tally.attempt(()->tally.accept(parser.count(),record,reason==null));
        if(reason!=null) {
          for(int c=0;c<Math.min(headers.size(),record.size());c++)
            isolatedMaxChars=Math.max(isolatedMaxChars,record.get(c).length());
          isolated.add(new Isolation(record.getRecordNumber()+1,reason.name(),null,null));
          out++;continue;
        }
        boolean tooWide=RowCsv.exceedsPage(record,headers,rows);
        Map<String,String> example=sample.size()<5?new LinkedHashMap<>():null;
        for(int c=0;c<headers.size();c++) {
          String raw=record.get(c);
          maxCellChars=Math.max(maxCellChars,raw.length());
          String value=tooWide?"":CellWhitespace.trim(RowCsv.delivered(raw));
          if(value.isEmpty())nullable[c]=true;
          else {
            present[c]++;
            distinct.get(c).add(value);
            if(!"STRING".equals(types[c]))types[c]=merge(types[c],infer(value));
          }
          if(example!=null)example.put(headers.get(c),redact(headers.get(c),raw));
        }
        if(example!=null)sample.add(example);
      }
      limits.check(rows,0);
      List<ColumnProfile> columns=new ArrayList<>(headers.size());List<String> keys=new ArrayList<>();
      var textKeys=new ArrayList<String>(headers.size());
      Map<String,List<String>> values=new LinkedHashMap<>();
      for(int c=0;c<headers.size();c++) {
        columns.add(new ColumnProfile(headers.get(c),types[c]==null?"STRING":types[c],nullable[c],distinct.get(c).size(),dateReader(distinct.get(c))));
        if(!nullable[c]&&rows>out&&distinct.get(c).size()==rows-out)keys.add(headers.get(c));
        // Raw frequencies deliberately preserve spelling. A text key instead
        // uses the trimmed, NFC-normalized identity of RowKeyPart.strict.
        var seen=distinct.get(c);
        boolean repeated=seen.size()<present[c];
        if (!repeated && seen.stream().anyMatch(v->!java.text.Normalizer.isNormalized(v,java.text.Normalizer.Form.NFC)))
          repeated=seen.stream().map(v->java.text.Normalizer.normalize(v,java.text.Normalizer.Form.NFC)).distinct().count()<present[c];
        textKeys.add(present[c]<rows-out?(repeated?"MISSING_AND_REPEATED":"MISSING"):(repeated?"REPEATED":"COMPLETE_UNIQUE"));
        retainDistinct(values,headers.get(c),distinct.get(c));
        distinct.set(c,null);
      }
      var metadata=new LinkedHashMap<String,Object>(Map.of("encoding","UTF-8","delimiter",String.valueOf(separator),
          "headerRow",1,"rows",rows,"textKeys",textKeys,"columns",headers.size(),"maxCellChars",maxCellChars));
      // Preserve the practice ordinals and key evidence. Only the historical reader
      // measures blank records and the mapped cells of short records.
      if(parser.records()!=rows)metadata.put("acquisitionRows",parser.records());
      int extraMax=Math.max(isolatedMaxChars,parser.skippedMaxChars());
      if(extraMax>maxCellChars)metadata.put("acquisitionMaxCellChars",extraMax);
      if(!isolated.isEmpty()) {
        metadata.put("usableRows",rows-out);
        metadata.put("isolatedCount",out);
      }
      return new Profile("CSV",Map.copyOf(metadata),List.copyOf(columns),List.copyOf(keys),List.copyOf(sample),
          Map.of(FLAT_PROFILE,values),List.copyOf(isolated));
    } catch(IOException e) {throw new IllegalArgumentException("invalid CSV",e);
    } catch(UncheckedIOException e) {throw broken(e);}
  }

  private static final java.util.regex.Pattern LINE=java.util.regex.Pattern.compile("(?:startline |at line: )([0-9]+(?:[^0-9][0-9]{2,3})*)");

  /** After a quote out of place no row can be told from the next one: the file is refused, with the line to look at. */
  static IllegalArgumentException broken(UncheckedIOException failure) {
    var line=LINE.matcher(String.valueOf(failure.getMessage()));
    // The parser groups the digits as the locale of this machine does: 1,502 or 1.502 is line 1502.
    return new IllegalArgumentException(line.find()?QUOTES+line.group(1).replaceAll("[^0-9]",""):"invalid CSV",failure);
  }
  static final String QUOTES="CSV con virgolette non chiuse alla riga ";

  /** Refuses a file with too many rows when it arrives. Rows are never more than line ends: only then they are counted. */
  void admit(byte[] bytes) {
    int ends=0;
    for(int i=0;i<bytes.length;i++)if(bytes[i]=='\n'||bytes[i]=='\r'&&(i+1==bytes.length||bytes[i+1]!='\n'))ends++;
    if(ends<=limits.maxRows())return;
    long rows=0;
    try {
      String text=decode(bytes);
      try(var parser=open(text,delimiter(text))) {
        for(var ignored:parser) { /* count all logical rows */ }
        rows=parser.count();
      }
    } catch(IOException|UncheckedIOException|IllegalArgumentException malformed) {return;} // The profile tells why.
    limits.check(rows,0);
  }

  static boolean overflow(CSVRecord row,int width) {
    for(int i=width;i<row.size();i++) if(!CellWhitespace.trim(row.get(i)).isEmpty()) return true;
    return false;
  }

  List<String> previewHeader(byte[] bytes) {
    String text=decode(bytes);
    try (var parser=open(text,delimiter(text))) {
      var names=parser.getHeaderNames();
      validateHeaders(names);
      return List.copyOf(names);
    } catch (IOException | UncheckedIOException e) { throw new IllegalArgumentException("invalid CSV"); }
  }

  // A delimiter must actually divide the header if either does. Otherwise both readings
  // are candidates for a one-column table. Never hide a bad header or broken multi-column
  // CSV behind a single opaque column. Stable final tie break: comma.
  private static char delimiter(String text) {
    var comma=fit(text,',');
    var semicolon=fit(text,';');
    return Fit.ORDER.compare(comma,semicolon)>=0?',':';';
  }

  // Commons accepts a quote in the middle of unquoted text literally. Such a
  // reading can split a quoted header and still look perfectly rectangular.
  private static boolean quotesAtBoundaries(String text,char separator) {
    boolean quoted=false;
    for(int i=0;i<text.length();i++) {
      if(text.charAt(i)!='"') continue;
      if(quoted && i+1<text.length() && text.charAt(i+1)=='"') { i++; continue; }
      if(!quoted && i>0) {
        char before=text.charAt(i-1);
        if(before!=separator && before!='\r' && before!='\n') return false;
      }
      quoted=!quoted;
    }
    return true;
  }

  private record Fit(int width,boolean valid,boolean aligned,boolean complete,int good,int bad) {
    static final Comparator<Fit> ORDER=Comparator
        .comparing((Fit f)->f.width>1)
        .thenComparing(f->f.valid && f.complete && f.aligned)
        .thenComparing(Fit::valid)
        .thenComparing(Fit::aligned)
        .thenComparing(Fit::complete)
        // Prefer the most cells in full-width records. One short record cannot
        // by itself promote punctuation repeated inside a text column.
        .thenComparingLong(f->(long)f.good*f.width)
        .thenComparingInt(f->-f.bad)
        .thenComparingInt(Fit::good)
        .thenComparingInt(Fit::width);
  }

  private static Fit fit(String text,char separator) {
    int width=0,good=0,bad=0;
    boolean valid=false,aligned=quotesAtBoundaries(text,separator);
    var candidate=format(String.valueOf(separator),'"').builder().setAllowMissingColumnNames(true).get();
    try(var parser=new CsvRecords(text,candidate)) {
      var header=parser.getHeaderNames();
      width=header.size();
      try { validateHeaders(header); valid=true; }
      catch(IllegalArgumentException invalid) { /* The selected reading reports its own error. */ }
      for(var row:parser) {
        if(row.size()==width) good++;
        else bad++;
      }
      return new Fit(width,valid,aligned,true,good,bad);
    } catch(IOException|UncheckedIOException|IllegalArgumentException broken) {
      return new Fit(width,valid,aligned,false,good,bad);
    }
  }
}
