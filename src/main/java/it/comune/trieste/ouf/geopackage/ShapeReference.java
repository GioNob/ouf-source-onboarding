package it.comune.trieste.ouf.geopackage;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.geotools.api.referencing.crs.*;
import org.geotools.referencing.CRS;

/** A datum identifies the reference frame. Neither the file name nor the projected CRS label is evidence. */
record ShapeReference(int epsg,String wkt,String warning) {
  static ShapeReference resolve(byte[] bytes) {
    if(bytes.length>16384) throw new IllegalArgumentException("CRS_SIZE");
    String text=new String(bytes,StandardCharsets.UTF_8).replace("\uFEFF","").strip();
    try {
      var parsed=CRS.parseWKT(text);
      if(!(parsed instanceof GeographicCRS || parsed instanceof ProjectedCRS)) throw unresolved();
      var geographic=parsed instanceof ProjectedCRS p?p.getBaseCRS():(GeographicCRS)parsed;
      var datum=geographic.getDatum();
      String frame=datum.getName().getCode().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]","");
      Integer declared=null;
      for(var id:parsed.getIdentifiers()) if("EPSG".equalsIgnoreCase(id.getCodeSpace())) {
        if(declared!=null) throw unresolved();
        declared=Integer.valueOf(id.getCode());
      }
      if(frame.matches("D?(RDN2008|RETEDINAMICANAZIONALE2008)")) {
        // EPSG publishes both axis orders for each UTM zone in RDN2008.
        for(int zone=32;zone<=34;zone++){
          int xy=7791+zone-32, yx=6707+zone-32;
          if(declared!=null && declared!=xy && declared!=yx) continue;
          var candidate=CRS.decode("EPSG:"+xy,true);
          if(matches(parsed,candidate)){
            // Preserve a declared code. With no authority use the smaller equivalent code
            // consistently. GeoPackage positions are X,Y irrespective of CRS axis metadata.
            int chosen=declared!=null?declared:Math.min(xy,yx);
            return new ShapeReference(chosen,CRS.decode("EPSG:"+chosen,false).toWKT(),
                "EPSG "+chosen+(declared==null?" scelto come codice minore equivalente. ":" dichiarato. ")+
                "EPSG "+yx+" usa Nord,Est e EPSG "+xy+" Est,Nord. Il GeoPackage conserva X,Y (Est,Nord).");
          }
        }
        if(parsed instanceof ProjectedCRS && declared==null) throw unresolved();
      }
      Integer code=declared;
      if(code==null) {
        if(frame.isEmpty() || frame.contains("UNKNOWN") || frame.contains("UNSPECIFIED")) throw unresolved();
        code=CRS.lookupEpsgCode(parsed,true);
      }
      if(code==null || code<1 || code>999999) throw unresolved();
      var candidate=CRS.decode("EPSG:"+code,true);
      if(!matches(parsed,candidate)) throw unresolved();
      return new ShapeReference(code,candidate.toWKT(),declared==null?
          "EPSG "+code+" riconosciuto dai parametri. Coordinate in ordine X,Y.":null);
    } catch(Exception failure) { throw unresolved(); }
  }

  private static boolean matches(CoordinateReferenceSystem a,CoordinateReferenceSystem b) {
    if(a instanceof ProjectedCRS first && b instanceof ProjectedCRS second) {
      if(!CRS.equalsIgnoreMetadata(first.getConversionFromBase().getMathTransform(),
          second.getConversionFromBase().getMathTransform())) return false;
      a=first.getBaseCRS();
      b=second.getBaseCRS();
    }
    if(!(a instanceof GeographicCRS first && b instanceof GeographicCRS second)) return false;
    var left=first.getDatum();
    var right=second.getDatum();
    return first.getCoordinateSystem().getDimension()==2
        && first.getCoordinateSystem().getAxis(0).getUnit().equals(second.getCoordinateSystem().getAxis(0).getUnit())
        && left.getPrimeMeridian().getGreenwichLongitude()==right.getPrimeMeridian().getGreenwichLongitude()
        && left.getEllipsoid().getSemiMajorAxis()==right.getEllipsoid().getSemiMajorAxis()
        && Math.abs(left.getEllipsoid().getInverseFlattening()-right.getEllipsoid().getInverseFlattening())<1e-8;
  }

  private static IllegalArgumentException unresolved(){ return new IllegalArgumentException("CRS_UNRESOLVED"); }
}
