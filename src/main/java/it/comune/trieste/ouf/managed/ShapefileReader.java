package it.comune.trieste.ouf.managed;

import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;

/** Use the same isolated conversion and physical DBF positions as managed uploads. */
public final class ShapefileReader implements AutoCloseable {
  public record Layer(String name,String crs,String encoding,String geometryColumn,List<String> columns,
                      List<Map<String,Object>> rows,List<SpatialTables.Issue> issues) {}
  private final List<Layer> layers;

  public ShapefileReader(byte[] archive) {
    SpatialTables.Table table;
    try {
      table=SpatialTables.derive(archive,"zip");
    } catch(DomainFailure failure) {
      if(failure.status().value()!=422) throw failure;
      throw new IllegalArgumentException(failure.code(),failure);
    }
    var result=new ArrayList<Layer>();
    try(var reader=new GeoPackageReader(table.bytes())){
      var origins=new HashMap<String,SpatialTables.Layer>();
      for(var origin:table.origin().layers()) origins.put(origin.layer(),origin);
      for(var layer:reader.layers()){
        var origin=origins.get(layer.name());
        var columns=layer.columns().stream().map(GeoPackageReader.Column::name).toList();
        var rows=reader.features(layer,10_000,65_536);
        result.add(new Layer(layer.name(),layer.crs(),origin.encoding(),layer.geometryColumn(),columns,rows,origin.issues()));
      }
    }
    layers=List.copyOf(result);
  }

  public List<Layer> layers(){ return layers; }
  @Override public void close(){ /* All resources closed during construction. */ }
}
