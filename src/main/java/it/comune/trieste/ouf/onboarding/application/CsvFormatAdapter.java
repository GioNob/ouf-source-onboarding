package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ManagedFileProfiler.*;
import java.util.*;
import java.io.*;
import java.nio.charset.*;
import org.apache.commons.csv.*;

final class CsvFormatAdapter implements ManagedFileFormatAdapter {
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
      List<Map<String,String>> sample=new ArrayList<>(5);int rows=0,maxCellChars=0;
      for(CSVRecord record:parser) {
        if(v2 && RowCsv.empty(record,headers.size(),text))continue;
        if(rows>=MAX_ROWS)throw new IllegalArgumentException("row limit exceeded");
        if(tally!=null)tally.attempt(()->tally.accept(record));
        if(!v2 && !record.isConsistent())
          throw new IllegalArgumentException(record.size()>headers.size()
              ?"CSV row exceeds declared headers":"CSV row shorter than declared headers");
        Map<String,String> example=rows<5?new LinkedHashMap<>():null;
        for(int c=0;c<headers.size();c++) {
          String raw=record.get(c);
          maxCellChars=Math.max(maxCellChars,raw.length());
          String value=CellWhitespace.trim(raw);
          if(value.isEmpty())nullable[c]=true;
          else {
            distinct.get(c).add(value);
            types[c]=merge(types[c],infer(value));
          }
          if(example!=null)example.put(headers.get(c),redact(headers.get(c),raw));
        }
        if(example!=null)sample.add(example);
        rows++;
      }
      List<ColumnProfile> columns=new ArrayList<>(headers.size());List<String> keys=new ArrayList<>();
      Map<String,List<String>> values=new LinkedHashMap<>();
      for(int c=0;c<headers.size();c++) {
        columns.add(new ColumnProfile(headers.get(c),types[c]==null?"STRING":types[c],nullable[c],distinct.get(c).size()));
        if(!nullable[c]&&rows>0&&distinct.get(c).size()==rows)keys.add(headers.get(c));
        retainDistinct(values,headers.get(c),distinct.get(c));
        distinct.set(c,null);
      }
      return new Profile("CSV",Map.of("encoding","UTF-8","delimiter",String.valueOf(separator),
          "headerRow",1,"rows",rows,"columns",headers.size(),"maxCellChars",maxCellChars),List.copyOf(columns),List.copyOf(keys),List.copyOf(sample),
          Map.of(FLAT_PROFILE,values));
    } catch(IOException e) {throw new IllegalArgumentException("invalid CSV",e);}
  }
  static boolean overflow(CSVRecord row,int width) {
    for(int i=width;i<row.size();i++) if(!CellWhitespace.trim(row.get(i)).isEmpty()) return true;
    return false;
  }

  // Count only outside quoted fields of the first logical record. An escaped
  // quote toggles twice, so it leaves the quoted state unchanged.
  private static char delimiter(String text,boolean v2) {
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
    // Preserve the usual tie break. Only a second real candidate can replace
    // an inconsistent one. The profile loop validates every selected record.
    if(comma>0 && semicolon>0 && !consistent(text,preferred,v2)) {
      char other=preferred==','?';':',';
      if(!v2 || consistent(text,other,true))return other;
    }
    return preferred;
  }

  private static boolean consistent(String text,char delimiter,boolean v2) {
    try(var parser=CSVParser.parse(text,format(String.valueOf(delimiter),'"'))) {
      int count=0;
      for(var row:parser) {
        if(v2 && RowCsv.empty(row,parser.getHeaderNames().size(),text))continue;
        if(++count>MAX_ROWS || !v2 && !row.isConsistent())return false;
      }
      return true;
    } catch(IOException|UncheckedIOException|IllegalArgumentException malformed) {return false;}
  }
}
