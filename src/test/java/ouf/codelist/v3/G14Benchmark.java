package ouf.codelist.v3;

import java.nio.file.*;
import java.util.*;
import java.time.LocalDate;
import static ouf.codelist.v3.RowIndex.*;

public class G14Benchmark {
  public static void main(String[] args) throws Exception {
    var tables=G14.tables(Files.readAllBytes(Path.of("contracts/ouf.codelist.v3/g14.txt")));
    var entries=new ArrayList<Concept>();
    var random=new Random(341);
    var values=new HashSet<String>();
    Period always=new Period(null,null);
    var date=LocalDate.of(2026,1,1);
    for (int i=0;i<12000;i++) {
      var text=new StringBuilder();
      for (int j=0;j<12;j++) text.append((char)('a'+random.nextInt(26)));
      entries.add(new Concept("urn:t:"+i,always,List.of(),Map.of(0,List.of(text.toString()))));
      if (i<10000) values.add(text.deleteCharAt(5).toString());
    }
    long start=System.nanoTime();
    var index=new RowIndex(tables,"x",List.of(new Route("x",Criterion.LABEL,List.of())),Set.of(),always,entries,date);
    int matched=0;
    for (String value:values) if (index.resolve(Map.of("x",value),date).result().kind()==G14.Kind.POSITIVE) matched++;
    long millis=(System.nanoTime()-start)/1000000;
    System.out.println("G14 "+values.size()+" x "+entries.size()+" matched="+matched+" ms="+millis);
    if (values.size()!=10000 || matched!=10000 || millis>=20000) throw new AssertionError();
  }
}
