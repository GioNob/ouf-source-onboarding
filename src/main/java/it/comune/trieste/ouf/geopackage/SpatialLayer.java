package it.comune.trieste.ouf.geopackage;

import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import java.util.*;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.io.WKBWriter;

/** One dimensionality and quarantine policy for SHP and GeoPackage inputs. */
final class SpatialLayer {
  record Row(long key,List<Object> attributes,byte[] geometry,Double height) {}
  final String source,name,geometryType,encoding,definition;
  final int epsg;
  final List<String> columns=new ArrayList<>(),types=new ArrayList<>(),warnings=new ArrayList<>();
  final List<SpatialTables.Issue> issues=new ArrayList<>();
  final List<Row> rows=new ArrayList<>();
  private final Set<String> used=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
  private final WKBWriter writer=new WKBWriter(2);
  final Envelope bounds=new Envelope();
  String key,geometryColumn,heightColumn;
  boolean z,m;
  private boolean elevated,onlyPoints=true;

  SpatialLayer(String source,String name,String type,int epsg,String definition,String encoding) {
    this.source=source;
    this.name=name;
    this.geometryType=type;
    this.epsg=epsg;
    this.definition=definition;
    this.encoding=encoding;
  }

  String unique(String label){
    String value=label;
    if(label.length()>256) throw new IllegalArgumentException("COLUMNS_INVALID");
    for(int i=2;!used.add(value);i++){
      String suffix="_"+i;
      int end=Math.min(label.length(),256-suffix.length());
      if(end>0 && Character.isHighSurrogate(label.charAt(end-1))) end--;
      value=label.substring(0,end)+suffix;
    }
    return value;
  }

  void issue(long id,String code) { issues.add(new SpatialTables.Issue(id,code)); }

  void add(long id,List<Object> attributes,Geometry geometry) {
    if(geometry==null){ issue(id,"GEOMETRY_MISSING"); return; }
    if(geometry.isEmpty()){ issue(id,"GEOMETRY_EMPTY"); return; }
    if(geometry.getNumPoints()>GeoPackageGeometry.MAX_ELEMENTS){ issue(id,"VERTEX_LIMIT"); return; }
    for(var c:geometry.getCoordinates()) {
      if(!Double.isFinite(c.x) || !Double.isFinite(c.y)){ issue(id,"GEOMETRY_INVALID"); return; }
    }
    if(!geometry.isValid()){ issue(id,"GEOMETRY_INVALID"); return; }
    byte[] wkb=writer.write(geometry);
    if(wkb.length+8>GeoPackageGeometry.MAX_BYTES){ issue(id,"GEOMETRY_SIZE"); return; }
    Double height=null;
    if(geometry instanceof Point p) {
      double value=p.getCoordinate().getZ();
      if(Double.isFinite(value) && value>=-1e38) {
        height=value;
        elevated|=value!=0;
      }
    } else onlyPoints=false;
    bounds.expandToInclude(geometry.getEnvelopeInternal());
    rows.add(new Row(id,attributes,wkb,height));
  }

  SpatialTables.Layer finish(){
    if(z && elevated && onlyPoints) heightColumn=unique("Z");
    else if(z) warnings.add("Quote Z conservate solo nell’originale. Nessuna quota puntuale non nulla o geometria non puntuale.");
    if(m) warnings.add("Le misure M sono conservate solo nell’originale.");
    if(!issues.isEmpty()) warnings.add("Le righe e le celle isolate restano nell’originale.");
    if(columns.size()+2+(heightColumn==null?0:1)>256) throw new IllegalArgumentException("COLUMN_LIMIT");
    return new SpatialTables.Layer(source,name,epsg,encoding,heightColumn,issues,warnings);
  }
}
