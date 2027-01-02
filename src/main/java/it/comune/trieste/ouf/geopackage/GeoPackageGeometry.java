package it.comune.trieste.ouf.geopackage;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class GeoPackageGeometry {
  static final int MAX_BYTES=1<<20;
  static final int MAX_ELEMENTS=100_000;

  static final class Limit extends GeoPackageReader.Failure {
    final String reason;
    private Limit(String name,String reason){
      super("ONB_FILE_LIMIT_EXCEEDED",name);
      this.reason=reason;
    }
  }

  static Limit sizeLimit(){ return new Limit("gpkg.max-geometry-bytes","GEOMETRY_SIZE"); }
  private static Limit elementLimit(){ return new Limit("gpkg.max-geometry-elements","GEOMETRY_ELEMENTS"); }
  private static final String INVALID = "GPKG_GEOMETRY_INVALID";
  private static final String DIMENSIONS = "GPKG_GEOMETRY_3D";
  private static final List<String> TYPES = List.of("Point","LineString","Polygon","MultiPoint","MultiLineString",
      "MultiPolygon","GeometryCollection");

  record Result(String type, Map<String,Object> json, int vertices, int offset) {}

  static Result parse(byte[] bytes,Integer srid,GeoPackageBudget budget,boolean materialize) {
    if(bytes.length>MAX_BYTES) throw sizeLimit();
    if(budget!=null) budget.check(materialize ? bytes.length*12L : 4096);
    var input=ByteBuffer.wrap(bytes);
    try {
      if(input.get()!='G' || input.get()!='P' || input.get()!=0) throw invalid();
      int flags=Byte.toUnsignedInt(input.get());
      int envelope=(flags>>1)&7;
      if(envelope>=2 && envelope<=4) throw new GeoPackageReader.Failure(DIMENSIONS);
      if((flags&0xf0)!=0 || envelope>1) throw invalid();
      input.order((flags&1)==1?ByteOrder.LITTLE_ENDIAN:ByteOrder.BIG_ENDIAN);
      int actualSrid=input.getInt();
      if(envelope==1) for(int i=0;i<4;i++) ordinate(input);
      int offset=input.position();
      var parser=new GeoPackageGeometry(input,budget,materialize);
      var node=parser.wkb(1);
      if(input.hasRemaining()) throw invalid();
      if(!Objects.equals(srid,actualSrid)) throw new GeoPackageReader.Failure("GPKG_CRS_UNDECLARED");
      return new Result(node.type(),materialize?node.json():null,parser.vertices,offset);
    } catch(BufferUnderflowException e) {
      throw invalid();
    }
  }

  // Validate counts, depth and ring closure before allowing JTS to allocate coordinate arrays.
  static org.locationtech.jts.geom.Geometry decode(byte[] bytes,int srid,SpatialLayer layer)
      throws org.locationtech.jts.io.ParseException {
    if(bytes.length>MAX_BYTES) throw sizeLimit();
    var input=ByteBuffer.wrap(bytes);
    if(input.get()!='G' || input.get()!='P' || input.get()!=0) throw invalid();
    int flags=Byte.toUnsignedInt(input.get()), envelope=(flags>>1)&7;
    if((flags&0xe0)!=0 || envelope>4) throw invalid();
    input.order((flags&1)==1?ByteOrder.LITTLE_ENDIAN:ByteOrder.BIG_ENDIAN);
    if(input.getInt()!=srid) throw new GeoPackageReader.Failure("GPKG_CRS_UNDECLARED");
    layer.z|=envelope==2 || envelope==4;
    layer.m|=envelope==3 || envelope==4;
    if((flags&16)!=0) return null;
    int doubles=switch(envelope){case 0->0;case 1->4;case 4->8;default->6;};
    for(int i=0;i<doubles;i++) input.getDouble();
    var parser=new GeoPackageGeometry(input,null,false);
    parser.layer=layer;
    int start=input.position();
    var node=parser.wkb(1);
    if(input.hasRemaining() || !"GEOMETRY".equals(layer.geometryType)
        && !node.type().equalsIgnoreCase(layer.geometryType)) throw invalid();
    return new org.locationtech.jts.io.WKBReader().read(java.util.Arrays.copyOfRange(bytes,start,bytes.length));
  }

  private SpatialLayer layer;
  private int extra;
  private void skipExtra(){
    for(int i=0;i<extra;i++) input.getDouble();
  }

  private record Node(String type,Object contents) {
    Map<String,Object> json() {
      return Map.of("type",type,"GeometryCollection".equals(type)?"geometries":"coordinates",contents);
    }
  }

  private final ByteBuffer input;
  private final GeoPackageBudget budget;
  private final boolean materialize;
  private int elements, vertices;

  private GeoPackageGeometry(ByteBuffer input,GeoPackageBudget budget,boolean materialize) {
    this.input=input;
    this.budget=budget;
    this.materialize=materialize;
  }

  private Node wkb(int depth) {
    if(depth>16) throw new Limit("gpkg.max-geometry-depth","GEOMETRY_DEPTH");
    consume();
    int order=Byte.toUnsignedInt(input.get());
    if(order>1) throw invalid();
    input.order(order==1?ByteOrder.LITTLE_ENDIAN:ByteOrder.BIG_ENDIAN);
    int type=input.getInt();
    if(layer!=null){
      int dimensions=(type&0x3fffffff)/1000;
      if(dimensions>3) throw invalid();
      boolean z=(dimensions&1)!=0 || (type&0x80000000)!=0;
      boolean m=(dimensions&2)!=0 || (type&0x40000000)!=0;
      layer.z|=z;
      layer.m|=m;
      extra=(z?1:0)+(m?1:0);
      type=(type&0x3fffffff)%1000;
    } else if((type&0xc0000000)!=0 || type>=1000 && type<4000) throw new GeoPackageReader.Failure(DIMENSIONS);
    if(type<1 || type>TYPES.size()) throw invalid();
    Object coordinates=switch(type) {
      case 1 -> point();
      case 2 -> points(false);
      case 3 -> polygon();
      default -> children(type,depth);
    };
    return new Node(TYPES.get(type-1),coordinates);
  }

  private Object polygon() {
    int count=count(1,4);
    var rings=list(count);
    for(int i=0;i<count;i++) {
      consume();
      var ring=points(true);
      if(materialize) rings.add(ring);
    }
    return rings;
  }

  private Object children(int type,int depth) {
    int count=count(1,5);
    var children=list(count);
    for(int i=0;i<count;i++) {
      var child=wkb(depth+1);
      if(type!=7 && !TYPES.get(type-4).equals(child.type())) throw invalid();
      if(materialize) children.add(type==7?child.json():child.contents());
    }
    return children;
  }

  private Object points(boolean ring) {
    int count=count(ring?4:2,16);
    var points=list(count);
    double firstX=0,firstY=0;
    for(int i=0;i<count;i++) {
      consume();
      vertices++;
      double x=ordinate(input),y=ordinate(input);
      skipExtra();
      if(i==0) { firstX=x; firstY=y; }
      if(ring && i==count-1 && (x!=firstX || y!=firstY)) throw invalid();
      if(materialize) points.add(position(x,y));
    }
    return points;
  }

  private Object point() {
    consume();
    vertices++;
    double x=ordinate(input),y=ordinate(input);
    skipExtra();
    return materialize?position(x,y):null;
  }

  private static List<GeometryCoordinate> position(double x,double y) {
    return List.of(new GeometryCoordinate(x),new GeometryCoordinate(y));
  }

  private ArrayList<Object> list(int size) {
    return materialize?new ArrayList<>(size):null;
  }

  private int count(int minimum,int width) {
    long count=Integer.toUnsignedLong(input.getInt());
    if(count>MAX_ELEMENTS) throw elementLimit();
    if(count<minimum || count*width>input.remaining()) throw invalid();
    return (int)count;
  }

  private void consume() {
    if(++elements>MAX_ELEMENTS) throw elementLimit();
    if(budget!=null && (elements&255)==0) budget.check(4096);
  }

  private static double ordinate(ByteBuffer buffer) {
    double value=buffer.getDouble();
    if(!Double.isFinite(value)) throw invalid();
    return value;
  }

  private static GeoPackageReader.Failure invalid() { return new GeoPackageReader.Failure(INVALID); }
}
