package it.comune.trieste.ouf.geopackage;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.zip.*;
import org.geotools.data.shapefile.shp.ShapeType;
import org.locationtech.jts.geom.*;

/** Validate the archive and record boundaries before parsing. No entry becomes a filesystem path. */
final class ShapeArchive {
  private record Entry(String name,byte[] bytes) {}
  private final Map<String,Entry> files=new TreeMap<>();
  private static final int MAX=10<<20;

  ShapeArchive(byte[] archive) throws IOException {
    var directory=ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN);
    int end=archive.length-22;
    while(end>=0 && end>=archive.length-65557 && (directory.getInt(end)!=0x06054b50
        || end+22+Short.toUnsignedInt(directory.getShort(end+20))!=archive.length)) end--;
    if(end<0 || end<archive.length-65557 || directory.getInt(end+4)!=0) throw invalid("ZIP_INVALID");
    int count=Short.toUnsignedInt(directory.getShort(end+10));
    int pos=directory.getInt(end+16);
    if(count>512) throw invalid("ENTRY_LIMIT");
    if(pos<0 || pos+(long)directory.getInt(end+12)!=end || directory.getShort(end+8)!=count) throw invalid("ZIP_INVALID");
    var seen=new HashSet<String>();
    long total=0;
    var stream=new ByteArrayInputStream(archive);
    try(var zip=new ZipInputStream(stream)){
      long local=0;
      for(int i=0;i<count;i++){
        if(pos<0 || pos>end-46 || directory.getInt(pos)!=0x02014b50 || directory.getInt(pos+42)!=local)
          throw invalid("ZIP_INVALID");
        int length=Short.toUnsignedInt(directory.getShort(pos+28));
        if(length==0 || length>255 || pos+46+length>end) throw invalid("UNSAFE_PATH");
        var entry=zip.getNextEntry();
        if(entry==null || !entry.getName().equals(new String(archive,pos+46,length,StandardCharsets.UTF_8)))
          throw invalid("ZIP_INVALID");
        String raw=entry.getName();
        String name=Normalizer.normalize(raw,Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        if(name.startsWith("/") || name.contains("\\") || name.contains(":") || name.contains("//")
            || name.chars().anyMatch(Character::isISOControl)) throw invalid("UNSAFE_PATH");
        for(String part:name.split("/")) if(part.isBlank() || part.endsWith(".") || part.endsWith(" ")) throw invalid("UNSAFE_PATH");
        if(!seen.add(entry.isDirectory()?name.substring(0,name.length()-1):name)) throw invalid("DUPLICATE_COMPONENT");
        byte[] bytes=zip.readNBytes(MAX+1);
        total+=bytes.length;
        if(bytes.length>MAX || total>3L*MAX || bytes.length>65536 && entry.getCompressedSize()*100<bytes.length)
          throw invalid("EXPANDED_SIZE");
        if(entry.isDirectory() && bytes.length!=0) throw invalid("DIRECTORY_CONTENT");
        if(directory.getInt(pos+24)!=bytes.length || directory.getInt(pos+20)!=entry.getCompressedSize()
            || directory.getInt(pos+16)!=(int)entry.getCrc() || directory.getShort(pos+10)!=entry.getMethod())
          throw invalid("ZIP_INVALID");
        if(name.matches(".+\\.(shp|shx|dbf|prj|cpg)")) files.put(name,new Entry(raw,bytes));
        int start=(int)local;
        local+=30+Short.toUnsignedInt(directory.getShort(start+26))+Short.toUnsignedInt(directory.getShort(start+28))
            +entry.getCompressedSize();
        if((directory.getShort(start+6)&8)!=0){
          if(local>archive.length-4) throw invalid("ZIP_INVALID");
          local+=directory.getInt((int)local)==0x08074b50?16:12;
        }
        pos+=46+length+Short.toUnsignedInt(directory.getShort(pos+30))+Short.toUnsignedInt(directory.getShort(pos+32));
      }
      if(local!=directory.getInt(end+16) || pos!=end || zip.getNextEntry()!=null) throw invalid("ZIP_INVALID");
    }
  }

  List<String> layers(){
    var names=files.keySet().stream().filter(n->n.endsWith(".shp")).toList();
    if(names.isEmpty()) throw invalid(files.isEmpty()?"NOT_SHAPEFILE":"MISSING_SHP");
    if(names.size()>64) throw invalid("LAYER_LIMIT");
    for(String file:files.keySet()) if(!file.endsWith(".cpg") && !files.containsKey(file.substring(0,file.length()-4)+".shp"))
      throw invalid("MISSING_SHP");
    return names;
  }

  private byte[] require(String stem,String extension){
    var file=files.get(stem+"."+extension);
    if(file==null) throw invalid("MISSING_"+extension.toUpperCase(Locale.ROOT));
    return file.bytes();
  }

  SpatialLayer read(String name) throws IOException {
    String stem=name.substring(0,name.length()-4);
    if(stem.isBlank() || stem.endsWith("/")) throw invalid("UNSAFE_PATH");
    byte[] shp=files.get(name).bytes(),shx=require(stem,"shx"),dbf=require(stem,"dbf"),prj=require(stem,"prj");
    validateHeaders(shp,shx,dbf);
    var crs=ShapeReference.resolve(prj);
    var attrs=new ShapeAttributes(dbf,files.containsKey(stem+".cpg")?require(stem,"cpg"):null);
    int shape=ByteBuffer.wrap(shp).order(ByteOrder.LITTLE_ENDIAN).getInt(32);
    String type=switch(shape%10){
      case 1 -> "POINT";
      case 3 -> "MULTILINESTRING";
      case 5 -> "MULTIPOLYGON";
      case 8 -> "MULTIPOINT";
      default -> throw invalid("SHAPE_TYPE");
    };
    String table=stem.startsWith("sqlite_") || stem.startsWith("gpkg_")?"layer_"+stem:stem;
    var layer=new SpatialLayer(files.get(name).name(),table,type,crs.epsg(),crs.wkt(),attrs.encoding.name());
    if(crs.warning()!=null) layer.warnings.add(crs.warning());
    attrs.columns(layer);
    layer.key=layer.unique("fid");
    layer.geometryColumn=layer.unique("geom");
    layer.z=shape/10==1;
    layer.m=shape/10==2;
    var index=ByteBuffer.wrap(shx);
    var kind=ShapeType.forID(shape);
    var handler=kind.getShapeHandler(new GeometryFactory());
    for(int i=0;i<(shx.length-100)/8;i++){
      int offset=2*index.getInt(100+i*8)+8,length=2*index.getInt(104+i*8);
      var data=ByteBuffer.wrap(shp,offset,length).slice().order(ByteOrder.LITTLE_ENDIAN);
      var values=attrs.values(i,layer);
      if(values==null) continue;
      int record=data.getInt();
      if(record==0){ layer.issue(i+1,"GEOMETRY_MISSING"); continue; }
      if(record!=shape){ layer.issue(i+1,"GEOMETRY_INVALID"); continue; }
      try {
        int base=shape%10;
        int points=base==1?1:data.getInt(base==8?36:40);
        int parts=base==3 || base==5?data.getInt(36):0;
        if(points==0){ layer.issue(i+1,"GEOMETRY_EMPTY"); continue; }
        if(points>GeoPackageGeometry.MAX_ELEMENTS){ layer.issue(i+1,"VERTEX_LIMIT"); continue; }
        if(length>GeoPackageGeometry.MAX_BYTES){ layer.issue(i+1,"GEOMETRY_SIZE"); continue; }
        if(points<0 || parts<0 || parts>points) throw new IllegalArgumentException();
        int xy=base==1?20:(base==8?40:44)+4*parts+16*points;
        int extra=(base==1?0:16)+8*points;
        int min=xy+(layer.z?extra:0);
        if(length!=min && (shape<10 || length!=min+extra)) throw new IllegalArgumentException();
        if(length>min) layer.m=true;
        Geometry g=(Geometry)handler.read(data,kind,false);
        if(g==null || g.getNumPoints()!=points || !type.equals(g.getGeometryType().toUpperCase(Locale.ROOT)))
          throw new IllegalArgumentException();
        layer.add(i+1,values,g);
      } catch(BufferUnderflowException | IndexOutOfBoundsException | IllegalArgumentException |
              NegativeArraySizeException | TopologyException malformed){
        layer.issue(i+1,"GEOMETRY_INVALID");
      }
    }
    return layer;
  }
  private static void validateHeaders(byte[] shp,byte[] shx,byte[] dbf){
    if(shp.length<100||shx.length<100||dbf.length<32||(shx.length-100)%8!=0)throw invalid("HEADER_INVALID");
    var s=ByteBuffer.wrap(shp);var x=ByteBuffer.wrap(shx);
    if(s.getInt(0)!=9994||x.getInt(0)!=9994||2L*s.getInt(24)!=shp.length||2L*x.getInt(24)!=shx.length)throw invalid("LENGTH_INVALID");
    s.order(ByteOrder.LITTLE_ENDIAN);x.order(ByteOrder.LITTLE_ENDIAN);
    int shape=s.getInt(32);if(s.getInt(28)!=1000||x.getInt(28)!=1000||shape!=x.getInt(32)||!Set.of(1,3,5,8,11,13,15,18,21,23,25,28).contains(shape))throw invalid("SHAPE_TYPE");
    int count=(shx.length-100)/8;long dbfRows=Integer.toUnsignedLong(ByteBuffer.wrap(dbf).order(ByteOrder.LITTLE_ENDIAN).getInt(4));
    if(count>10000||count!=dbfRows)throw invalid("RECORD_COUNT_MISMATCH");
    s.order(ByteOrder.BIG_ENDIAN);x.order(ByteOrder.BIG_ENDIAN);long expected=100;
    for(int i=0;i<count;i++){
      long offset=2L*x.getInt(100+i*8),length=2L*x.getInt(104+i*8);
      if(offset!=expected||length<4||offset+8+length>shp.length||s.getInt((int)offset)!=i+1||2L*s.getInt((int)offset+4)!=length)throw invalid("INDEX_MISMATCH");
      expected=offset+8+length;
    }
    if(expected!=shp.length)throw invalid("TRAILING_RECORDS");
  }
  private static IllegalArgumentException invalid(String reason){return new IllegalArgumentException(reason);}
}
