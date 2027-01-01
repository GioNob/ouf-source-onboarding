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

  // A whole cell written as a date is not a phone, even when that day does not exist in the calendar.
  // Either part may be the month: some sources write it first.
  private static final Pattern DATE_SHAPE=Pattern.compile(
      "(?:[12]\\d{3}([.-])\\d{2}\\1\\d{2}|(?:0?[1-9]|[12]\\d|3[01])([./-])(?:0?[1-9]|[12]\\d|3[01])\\2[12]\\d{3})"
      +"(?:[T ]\\d{2}:\\d{2}(?::\\d{2}(?:[.,]\\d{1,9})?)? ?(?:Z|[+-]\\d{2}:?\\d{2})?)?");

  static boolean isPhone(String s){
    return !DATE_SHAPE.matcher(s).matches() && PHONE.matcher(s).find();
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
    return ibanRange(text,0)!=null;
  }

  private static int[] ibanRange(String text,int from){
    var start=START.matcher(text);
    while(start.find(from)){
      from=start.end();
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
          if(check==1)return new int[]{start.start(),i+1};
        }
      }
    }
    return null;
  }

  static boolean email(String value){
    return value.contains("@") && value.contains(".");
  }

  static String chatNote(String value){
    String text=plain(value).strip().replaceAll(" +"," ");
    String mask="[omesso]";
    // Match complete accounts before masking phone-like groups or cutting the note.
    var out=new StringBuilder();
    int from=0;
    for(int[] range;(range=ibanRange(text,from))!=null;from=range[1])
      out.append(text,from,range[0]).append(mask);
    String[] words=out.append(text,from,text.length()).toString().split(" ");
    for(int i=0;i<words.length;i++) if(email(words[i])) words[i]=mask;
    text=TAX.matcher(String.join(" ",words)).replaceAll(mask);
    text=PHONE.matcher(text).replaceAll(mask);
    text=RowCsvAccess.NAME.matcher(text).replaceAll(mask);
    if(text.length()<=500)return text;
    int end=Character.isHighSurrogate(text.charAt(499))?499:500;
    int last=text.lastIndexOf(mask,end);
    if(last>=0 && last+mask.length()>end)end=last;
    return text.substring(0,end).stripTrailing();
  }

  private static boolean alnum(char c){return c<128 && Character.isLetterOrDigit(c);}
  private static int step(int rem,char c){
    int n=Character.digit(c,36);
    return (rem*(n<10?10:100)+n)%97;
  }
}
