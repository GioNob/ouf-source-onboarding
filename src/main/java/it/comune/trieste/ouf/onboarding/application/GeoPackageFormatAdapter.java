package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ManagedFileProfiler.*;
import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;
import org.springframework.http.HttpStatus;


final class GeoPackageFormatAdapter implements ManagedFileFormatAdapter {
  static final String READER = "ouf.geopackage.v1";
  // No feature table can have the empty name used by the flat profile.
  static final String EXTENTS = FLAT_PROFILE;

  static DomainFailure failure(GeoPackageReader.Failure failure) {
    if (failure.limit()!=null)
      return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_LIMIT_EXCEEDED",
          "GeoPackage reading limit exceeded",Map.of("limit",failure.limit()));
    if ("GPKG_READ_BUSY".equals(failure.getMessage()))
      return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_GPKG_READ_BUSY","GeoPackage readers are busy");
    return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,failure.getMessage(),"Invalid GeoPackage");
  }

  @Override public Profile profile(byte[] bytes){
    return profile(bytes,(profile,budget)->profile);
  }

  <T> T profile(byte[] bytes,BiFunction<Profile,LongConsumer,T> finish){
    try(var reader=new GeoPackageReader(bytes)){
      var layers=new ArrayList<Map<String,Object>>();
      var rejected=new ArrayList<Map<String,Object>>();
      var distinct=new LinkedHashMap<String,Map<String,List<String>>>();
      var extents=new LinkedHashMap<String,List<String>>();
      long retained=0;
      for(var profile:reader.inventory()){
        String ref="layer:"+layers.size();
        if(profile.rejection()!=null){
          var rejection=Map.<String,Object>of("layer",profile.name(),"unitRef",ref,"status","REJECTED",
              "rejection",Map.of("code",profile.rejection()));
          rejected.add(rejection);
          // The predecessor derives refs from array positions and requires these fields even for rejected layers.
          var placeholder=new LinkedHashMap<>(rejection);
          placeholder.put("geometryColumn","");
          placeholder.put("sourceCrs","");
          placeholder.put("primaryKey","");
          layers.add(placeholder);
          continue;
        }
        var layer=profile.layer();
        var headers=layer.columns().stream().map(GeoPackageReader.Column::name).toList();
        var tabular=build("GEOPACKAGE",Map.of(),headers,reader.attributeRows(layer),() -> reader.checkBudget(1L<<20));
        var values=withoutGeometry(tabular,layer.geometryColumn());
        retained+=2L*headers.stream().mapToInt(String::length).sum()+512L*headers.size();
        for(var cells:values.values()) for(String cell:cells) retained+=32+cell.length()*2L;
        if(retained>8L<<20) throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_LIMIT_EXCEEDED",
            "GeoPackage profile exceeds the memory budget",Map.of("limit","gpkg.profile-memory"));
        reader.checkBudget(retained*4);
        distinct.put(layer.name(),values);
        var columns=new ArrayList<ColumnProfile>();
        var nativeTypes=new LinkedHashMap<String,String>();
        for(int i=0;i<headers.size();i++){
          var column=layer.columns().get(i);
          var inferred=tabular.columns().get(i);
          boolean geometry=column.name().equals(layer.geometryColumn());
          nativeTypes.put(column.name(),column.type());
          columns.add(new ColumnProfile(column.name(),geometry?"GEOMETRY":inferred.dataType(),column.nullable(),
              geometry?0:inferred.distinctValues()));
        }
        var item=new LinkedHashMap<String,Object>();
        item.put("layer",layer.name());
        item.put("unitRef",ref);
        item.put("geometryColumn",layer.geometryColumn());
        item.put("geometryType",layer.geometryType());
        item.put("srsId",layer.srsId());
        item.put("sourceCrs",layer.crs());
        item.put("primaryKey",layer.primaryKey());
        item.put("columns",columns);
        item.put("nativeTypes",nativeTypes);
        item.put("candidateKeys",tabular.candidateKeys().stream().filter(k->!k.equals(layer.geometryColumn())).toList());
        item.put("sample",tabular.sample());
        item.put("featureCount",profile.featureCount());
        var limits=reader.geometryLimits(layer);
        if(!limits.isEmpty()) item.put("geometryLimits",limits);
        layers.add(item);
        if(profile.extent()!=null) extents.put(ref,profile.extent().stream().map(String::valueOf).toList());
      }
      if(!extents.isEmpty()) distinct.put(EXTENTS,extents);
      var profile=new Profile("GEOPACKAGE",Map.of("layers",layers,"rejectedLayers",rejected,"reader",READER,
          "layerSelection","REQUIRED","recordModel","ONE_FEATURE_ONE_SOURCE_OBJECT","dimensions",2),
          List.of(),List.of(),List.of(),distinct);
      long serializationMemory=retained*8;
      return finish.apply(profile,bytesToAllocate -> reader.checkBudget(bytesToAllocate+serializationMemory));
    } catch(GeoPackageReader.Failure e) {
      throw failure(e);
    }
  }
}
