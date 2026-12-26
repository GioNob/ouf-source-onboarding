package it.comune.trieste.ouf.onboarding.application;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** UDP OpenDataSignals, default national profile. See contracts/row-qualification/open-data-signals.tsv. */
final class RowCsvSignals {
  private RowCsvSignals() {}

  private static final Pattern TAX=Pattern.compile("(?<![A-Z0-9])[A-Z]{3} ?[A-Z]{3} ?[0-9LMNPQRSTUV]{2} ?[ABCDEHLMPRST] ?[0-9LMNPQRSTUV]{2} ?[A-Z] ?[0-9LMNPQRSTUV]{3} ?[A-Z](?![A-Z0-9])",Pattern.CASE_INSENSITIVE);
  static final Pattern PHONE=Pattern.compile("(?<![\\p{L}\\d])(?:(?:\\+39|0039)[ .-]{0,3})?(?:\\(?0\\)?\\d{1,4}|3\\d{2})\\)?[ ./-]{0,3}\\d(?:[ .-]?\\d){4,9}(?![\\p{L}\\d])");
  private static final Pattern BLANK=Pattern.compile("[\\s\\p{Z}\u0085]"),INVISIBLE=Pattern.compile("\\p{Cf}");
  private static final Pattern START=Pattern.compile("(?i)(?<![a-z0-9])[a-z]{2}\\d{2}");
  private static final int[] ODD={1,0,5,7,9,13,15,17,19,21,1,0,5,7,9,13,15,17,19,21,2,4,18,20,11,3,6,8,12,14,16,10,22,25,24,23};

  /** Pasted text often carries no-break spaces, invisible marks or full-width letters. */
  static String plain(String value){
    int i=0;
    while(i<value.length() && value.charAt(i)>=32 && value.charAt(i)<127)i++;
    if(i==value.length())return value;
    return INVISIBLE.matcher(BLANK.matcher(Normalizer.normalize(value,Normalizer.Form.NFKC)).replaceAll(" "))
        .replaceAll("").strip();
  }

  static boolean tax(String text){
    var codes=TAX.matcher(text);
    while(codes.find())if(validTax(codes.group()))return true;
    return false;
  }

  // Only a whole date can override the phone profile. Keep impossible dates visible.
  static boolean isPhone(String s){
    class CalendarText {
      static final Pattern DATE=Pattern.compile(
          "(\\d{4}-\\d{2}-\\d{2}|\\d{2}([./-])\\d{2}\\2\\d{4})"
          +"(?:[T ](\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,9})?)?) ?(Z|[+-]\\d{2}:?\\d{2})?)?");
    }
    if(s.length()>=10 && s.length()<=36 && Character.isDigit(s.charAt(0))){
      var date=CalendarText.DATE.matcher(s);
      if(date.matches()){
        try{
          boolean iso=s.charAt(4)=='-';
          int year=Integer.parseInt(s,iso?0:6,iso?4:10,10);
          int month=Integer.parseInt(s,iso?5:3,iso?7:5,10);
          int day=Integer.parseInt(s,iso?8:0,iso?10:2,10);
          if(year==0)return true;
          java.time.LocalDate.of(year,month,day);
          if(date.group(3)!=null)java.time.LocalTime.parse(date.group(3));
          if(date.group(4)!=null)java.time.ZoneOffset.of(date.group(4));
          return false;
        }catch(java.time.DateTimeException invalid){return true;}
      }
    }
    return PHONE.matcher(s).find();
  }

  private static boolean validTax(String text){
    String code=text.replace(" ","").toUpperCase(Locale.ROOT);
    if(code.length()!=16)return false;
    int total=0;
    for(int i=0;i<15;i++){
      int n=Character.digit(code.charAt(i),36);
      if(n<0)return false;
      total+=(i%2==0?ODD[n]:n<10?n:n-10);
    }
    return code.charAt(15)=='A'+total%26;
  }

  // Test each possible end, including a space before the next word. No large integers.
  static boolean iban(String text){
    var start=START.matcher(text);
    while(start.find()){
      String prefix=start.group().toUpperCase(Locale.ROOT);
      int size=prefix.startsWith("IT")?27:0;
      int rem=0,n=4;
      for(int i=start.end();i<text.length() && n<(size==0?34:size);i++){
        char c=text.charAt(i);
        if(Character.isWhitespace(c))continue;
        if(!alnum(c))break;
        rem=step(rem,c);
        n++;
        if((size==0?n>=15:n==size) && (i+1==text.length() || !alnum(text.charAt(i+1)))){
          int check=rem;
          for(int k=0;k<4;k++)check=step(check,prefix.charAt(k));
          if(check==1)return true;
        }
      }
    }
    return false;
  }

  private static boolean alnum(char c){return c<128 && Character.isLetterOrDigit(c);}
  private static int step(int rem,char c){
    int n=Character.digit(c,36);
    return (rem*(n<10?10:100)+n)%97;
  }
}
