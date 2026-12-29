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

  @Override public Profile profile(byte[] bytes) {
    return profile(bytes,false);
  }

  Profile profile(byte[] bytes,boolean v2) { return profile(bytes,v2,null); }

  /** The tally, if any, counts the same rows. It never changes the profile. */
  Profile profile(byte[] bytes,boolean v2,RowCsvTally tally) {
    String text=decode(bytes);
    char separator=delimiter(text,v2);
    CSVFormat format=format(String.valueOf(separator),'"');
    // validateHeaders rejects duplicates with the retained, data-free profiling diagnostic.
    try(CSVParser parser=CSVParser.parse(text,format)) {
      List<String> headers=parser.getHeaderNames();validateHeaders(headers);
      if(tally!=null)tally.attempt(()->tally.header(headers,String.valueOf(separator)));
      List<Set<String>> distinct=new ArrayList<>(headers.size());
      for(int c=0;c<headers.size();c++)distinct.add(new HashSet<>());
      String[] types=new String[headers.size()];boolean[] nullable=new boolean[headers.size()];
      int[] present=new int[headers.size()];
      List<Map<String,String>> sample=new ArrayList<>(5);int rows=0,out=0,maxCellChars=0;
      for(CSVRecord record:parser) {
        if(v2 && RowCsv.empty(record,headers.size(),text))continue;
        if(rows>=limits.maxRows()){rows++;continue;} // Only counted, to tell how many they are.
        boolean readable=!v2 || RowCsvRows.unreadable(record,headers)==null;
        if(tally!=null)tally.attempt(()->tally.accept(record,readable));
        if(!readable) {out++;rows++;continue;}
        if(!v2 && !record.isConsistent())
          throw new IllegalArgumentException(record.size()>headers.size()
              ?"CSV row exceeds declared headers":"CSV row shorter than declared headers");
        Map<String,String> example=sample.size()<5?new LinkedHashMap<>():null;
        for(int c=0;c<headers.size();c++) {
          String raw=record.get(c);
          maxCellChars=Math.max(maxCellChars,raw.length());
          String value=CellWhitespace.trim(raw);
          if(value.isEmpty())nullable[c]=true;
          else {
            present[c]++;
            distinct.get(c).add(value);
            if(!"STRING".equals(types[c]))types[c]=merge(types[c],infer(value));
          }
          if(example!=null)example.put(headers.get(c),redact(headers.get(c),raw));
        }
        if(example!=null)sample.add(example);
        rows++;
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
        textKeys.add(present[c]<rows?(repeated?"MISSING_AND_REPEATED":"MISSING"):(repeated?"REPEATED":"COMPLETE_UNIQUE"));
        retainDistinct(values,headers.get(c),distinct.get(c));
        distinct.set(c,null);
      }
      return new Profile("CSV",Map.of("encoding","UTF-8","delimiter",String.valueOf(separator),
          "headerRow",1,"rows",rows,"textKeys",textKeys,"columns",headers.size(),"maxCellChars",maxCellChars),List.copyOf(columns),List.copyOf(keys),List.copyOf(sample),
          Map.of(FLAT_PROFILE,values));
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
      try(var parser=CSVParser.parse(text,format(String.valueOf(delimiter(text,true)),'"'))) {
        for(var row:parser)if(!RowCsv.empty(row,parser.getHeaderNames().size(),text))rows++;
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
    try (var parser=CSVParser.parse(text,format(String.valueOf(delimiter(text,true)),'"'))) {
      var names=parser.getHeaderNames();
      validateHeaders(names);
      return List.copyOf(names);
    } catch (IOException | UncheckedIOException e) { throw new IllegalArgumentException("invalid CSV"); }
  }

  // Count only outside quoted fields of the first logical record.
  private char delimiter(String text,boolean v2) {
    int comma=0,semicolon=0;
    boolean quoted=false;
    for(int i=0;i<text.length();i++) {
      char c=text.charAt(i);
      if(c=='"') quoted=!quoted;
      else if(!quoted) {
        if(c=='\r'||c=='\n')break;
        if(c==',')comma++;
        if(c==';')semicolon++;
      }
    }
    char preferred=semicolon>comma?';':',';
    // Preserve the usual tie break. Only a second real candidate can replace the first, when it reads the rows better.
    // A wrong separator misreads most rows. A few of them are defects of those rows, not of the separator.
    if(comma>0 && semicolon>0) {
      char other=preferred==','?';':',';
      if(v2) {
        var first=misread(text,preferred,Long.MAX_VALUE);
        if(first.wrong()) {
          var second=misread(text,other,first.broken()?Long.MAX_VALUE:first.misread());
          if(!second.broken() && (first.broken() || second.misread()<first.misread()))return other;
        }
      } else if(!consistent(text,preferred))return other;
    }
    return preferred;
  }

  /**
   * @param misread how many of the rows do not fit the table
   * @param broken whether the reading stopped after these rows
   */
  private record Fit(long misread,long rows,boolean broken) {
    boolean wrong() { return 2*misread>rows || broken && rows==0; }
  }

  /** How many rows do not fit the table with this separator. It stops at the limit. */
  private Fit misread(String text,char delimiter,long limit) {
    long misread=0,rows=0;
    try(var parser=CSVParser.parse(text,format(String.valueOf(delimiter),'"'))) {
      var header=parser.getHeaderNames();
      for(var row:parser) {
        if(RowCsv.empty(row,header.size(),text))continue;
        // Enough to choose it: the profile then tells that the file has too many rows.
        if(++rows>limits.maxRows())break;
        if(RowCsvRows.unreadable(row,header)!=null && ++misread>=limit)break;
      }
      return new Fit(misread,rows,false);
    } catch(IOException|UncheckedIOException|IllegalArgumentException malformed) {return new Fit(misread,rows,true);}
  }

  private boolean consistent(String text,char delimiter) {
    try(var parser=CSVParser.parse(text,format(String.valueOf(delimiter),'"'))) {
      int count=0;
      for(var row:parser) {
        // Enough to choose it: the profile then tells that the file has too many rows.
        if(++count>limits.maxRows())return true;
        if(!row.isConsistent())return false;
      }
      return true;
    } catch(IOException|UncheckedIOException|IllegalArgumentException malformed) {return false;}
  }
}
