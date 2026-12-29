package it.comune.trieste.ouf.geopackage;

import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import it.comune.trieste.ouf.onboarding.application.SpatialTables;

/** Read DBF by physical record position (including tombstones). Never shift a later feature's attributes. */
final class ShapeAttributes {
  private record Field(int header,int offset,int width,char type) {}
  private final List<Field> fields=new ArrayList<>();
  private final byte[] data;
  private final int start,stride,rows;
  final Charset encoding;
  private final boolean inferred;
  private final CharsetDecoder decoder;

  ShapeAttributes(byte[] data,byte[] cpg){
    this.data=data;
    var b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    start=Short.toUnsignedInt(b.getShort(8));
    stride=Short.toUnsignedInt(b.getShort(10));
    rows=b.getInt(4);
    if(start<33 || start+(long)stride*rows>data.length || start>data.length || data[start-1]!=13
        || (start-33)%32!=0 || (start-33)/32>254) throw new IllegalArgumentException("DBF_HEADER");
    int offset=1;
    for(int pos=32;pos<start-1;pos+=32){
      int width=Byte.toUnsignedInt(data[pos+16]);
      char type=(char)data[pos+11];
      if(width==0 || "CNFLD".indexOf(type)<0) throw new IllegalArgumentException("DBF_FIELD");
      fields.add(new Field(pos,offset,width,type));
      offset+=width;
    }
    if(offset!=stride) throw new IllegalArgumentException("DBF_LENGTH");
    if(cpg!=null && cpg.length>256) throw new IllegalArgumentException("CPG_SIZE");
    String code=cpg==null?"":new String(cpg,StandardCharsets.UTF_8).replace("\uFEFF","").strip();
    Charset declared=null;
    try {
      declared=Charset.forName(switch(code){
        case "65001" -> "UTF-8";
        case "1252" -> "windows-1252";
        default -> code.matches("[0-9]{3,4}")?"CP"+code:code;
      });
    } catch(IllegalArgumentException ignored){ /* Recover below and record the choice. */ }
    inferred=declared==null;
    encoding=inferred?infer():declared;
    decoder=encoding.newDecoder();
  }

  // Only non-ASCII text in active records provides evidence. A valid multibyte
  // sequence favours UTF-8, a CP1252-only cell favours CP1252. Ties favour UTF-8.
  private Charset infer(){
    var utf=StandardCharsets.UTF_8.newDecoder();
    var western=Charset.forName("windows-1252").newDecoder();
    int balance=0;
    for(int i=0;i<rows;i++){
      int base=start+i*stride;
      if(data[base]!=' ') continue;
      for(var f:fields){
        if(f.type()!='C') continue;
        int pos=base+f.offset();
        for(int j=0;j<f.width();j++) if(data[pos+j]<0){
          if(decodable(utf,pos,f.width())) balance++;
          else if(decodable(western,pos,f.width())) balance--;
          break;
        }
      }
    }
    return balance<0?western.charset():utf.charset();
  }

  private boolean decodable(CharsetDecoder candidate,int pos,int length){
    try { candidate.decode(ByteBuffer.wrap(data,pos,length)); return true; }
    catch(CharacterCodingException invalid){ return false; }
  }

  private int nameLength(int pos){
    int n=0;
    while(n<11 && data[pos+n]!=0) n++;
    return n;
  }

  void columns(SpatialLayer layer){
    if(inferred) layer.warnings.add("Codifica assente o non valida. Verifica la lettura in "+encoding.name()+".");
    boolean shortened=false;
    for(var f:fields){
      int length=nameLength(f.header());
      String label;
      try { label=decoder.decode(ByteBuffer.wrap(data,f.header(),length)).toString().strip(); }
      catch(CharacterCodingException bad){ label=""; }
      if(label.isEmpty() || label.chars().anyMatch(Character::isISOControl)){
        int column=layer.columns.size()+1;
        label="FIELD_"+column;
        layer.warnings.add("DBF_COLUMN. Nome non leggibile nella colonna "+column+".");
      }
      String unique=layer.unique(label);
      shortened|=length>=10 || !unique.equals(label);
      layer.columns.add(unique);
      // Preserve source decimal precision, leading zeros and empty columns.
      layer.types.add("TEXT");
    }
    if(shortened) layer.warnings.add("I nomi DBF possono essere troncati. I doppioni hanno un suffisso numerico.");
  }

  List<Object> values(int index,SpatialLayer layer){
    int base=start+stride*index;
    if(data[base]!=' '){
      layer.issue(index+1,data[base]=='*'?"DBF_DELETED":"DBF_RECORD");
      return null;
    }
    var values=new ArrayList<Object>(fields.size());
    for(var f:fields){
      String value;
      try { value=decoder.decode(ByteBuffer.wrap(data,base+f.offset(),f.width())).toString().trim(); }
      catch(CharacterCodingException bad){
        layer.issues.add(new SpatialTables.Issue(index+1,"DBF_CELL_ENCODING",values.size()+1));
        values.add(null);
        continue;
      }
      if(value.indexOf('\0')>=0){ layer.issue(index+1,"DBF_RECORD"); return null; }
      if(f.type()=='D' && value.matches("[0-9]{8}") && !value.equals("00000000"))
        value=value.substring(0,4)+"-"+value.substring(4,6)+"-"+value.substring(6);
      if(f.type()=='L') value=switch(value.toUpperCase(Locale.ROOT)){
        case "T","Y" -> "true"; case "F","N" -> "false"; default -> "";
      };
      values.add(value.isEmpty()?null:value);
    }
    return values;
  }
}
