package it.comune.trieste.ouf.geopackage;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Map;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.simplify.TopologyPreservingSimplifier;

final class GeoPackageSamples {
  private static final int MAX_VERTICES = 128, MAX_BYTES = 8192;
  // Bounds the work of JTS's validity and simplification algorithms on a single untrusted feature.
  private static final int MAX_TOPOLOGY_VERTICES = 4096;

  static Map<String,Object> sample(byte[] bytes,int srid,GeoPackageBudget budget,ObjectMapper json) {
    var parsed=GeoPackageGeometry.parse(bytes,srid,budget,false);
    if(parsed.vertices()>MAX_TOPOLOGY_VERTICES) return null;
    budget.check(2L<<20);
    try {
      Geometry original=new WKBReader().read(Arrays.copyOfRange(bytes,parsed.offset(),bytes.length));
      if(original.isEmpty() || !original.isValid()) return null;
      budget.check(2L<<20);
      if(parsed.vertices()<=MAX_VERTICES) {
        var sample=bounded(GeoPackageGeometry.parse(bytes,srid,budget,true).json(),false,budget,json);
        if(sample!=null) return sample;
      }
      if(original.getDimension()==0) return null;
      var extent=original.getEnvelopeInternal();
      double scale=Math.max(extent.getWidth(),extent.getHeight());
      if(!Double.isFinite(scale) || scale<=0) return null;
      for(int step=-14;step<=0;step+=2) {
        budget.check(2L<<20);
        Geometry simplified=TopologyPreservingSimplifier.simplify(original,Math.scalb(scale,step));
        if(simplified.getNumPoints()>MAX_VERTICES || simplified.isEmpty()
            || !original.getGeometryType().equals(simplified.getGeometryType()) || !simplified.isValid()) continue;
        var wkb=new WKBWriter().write(simplified);
        byte[] blob=ByteBuffer.allocate(8+wkb.length).order(ByteOrder.BIG_ENDIAN)
            .put((byte)'G').put((byte)'P').put((byte)0).put((byte)0).putInt(srid).put(wkb).array();
        var sample=bounded(GeoPackageGeometry.parse(blob,srid,budget,true).json(),true,budget,json);
        if(sample!=null) return sample;
      }
      return null;
    } catch(ParseException | org.locationtech.jts.geom.TopologyException e) {
      return null;
    }
  }

  private static Map<String,Object> bounded(Map<String,Object> geometry,boolean simplified,
      GeoPackageBudget budget,ObjectMapper json) {
    var sample=Map.<String,Object>of("geoJson",geometry,"simplified",simplified);
    try {
      json.writeValue(new OutputStream() {
        private int size;
        @Override public void write(int value) throws IOException { count(1); }
        @Override public void write(byte[] value,int offset,int length) throws IOException { count(length); }
        private void count(int bytes) throws IOException {
          budget.check(MAX_BYTES);
          size+=bytes;
          if(size>MAX_BYTES) throw new SampleTooLarge();
        }
      },sample);
      return sample;
    } catch(IOException e) {
      for(Throwable cause=e;cause!=null;cause=cause.getCause()){
        if(cause instanceof SampleTooLarge) return null;
        if(cause instanceof GeoPackageReader.Failure failure) throw failure;
      }
      throw new IllegalStateException("GPKG_SAMPLE_SERIALIZATION_FAILED",e);
    }
  }

  private static final class SampleTooLarge extends IOException {}
}
