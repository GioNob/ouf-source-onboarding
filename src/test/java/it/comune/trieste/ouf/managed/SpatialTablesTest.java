package it.comune.trieste.ouf.managed;

import static it.comune.trieste.ouf.managed.ShapefileReaderTest.*;
import static org.junit.jupiter.api.Assertions.*;

import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class SpatialTablesTest {
  private static ByteBuffer header(int length,int type) {
    var b=ByteBuffer.allocate(length).putInt(0,9994).putInt(24,length/2);
    return b.order(ByteOrder.LITTLE_ENDIAN).putInt(28,1000).putInt(32,type).position(100);
  }

  private static byte[] point(double x,double z) {
    return ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).putInt(11)
        .putDouble(x).putDouble(8).putDouble(z).putDouble(23).array();
  }

  private static void layer(Map<String,byte[]> files,String base,int type,byte[]... records) {
    var shp=header(100+Arrays.stream(records).mapToInt(b->8+b.length).sum(),type);
    var shx=header(100+8*records.length,type).order(ByteOrder.BIG_ENDIAN);
    var dbf=ByteBuffer.allocate(98+records.length*7).order(ByteOrder.LITTLE_ENDIAN);
    dbf.put(0,(byte)3).putInt(4,records.length).putShort(8,(short)97).putShort(10,(short)7);
    for(int col=0;col<2;col++) {
      int pos=32+col*32;
      dbf.position(pos).put("ABCDEFGHIJ".getBytes(StandardCharsets.US_ASCII));
      dbf.put(pos+11,(byte)'C').put(pos+16,(byte)3);
    }
    dbf.put(96,(byte)13).position(97);
    for(int i=0;i<records.length;i++){
      var data=records[i];
      shx.putInt(shp.position()/2).putInt(data.length/2);
      shp.order(ByteOrder.BIG_ENDIAN).putInt(i+1).putInt(data.length/2).put(data);
      dbf.put((" 00"+i+"   ").getBytes(StandardCharsets.US_ASCII));
    }
    files.put(base+".SHP",shp.array());
    files.put(base+".ShX",shx.array());
    files.put(base+".DBF",dbf.put((byte)26).array());
    files.put(base+".PRJ",fixture().get("assets.prj"));
  }

  @Test void reproducibleWorkerKeepsOrdinalAndElevationAndIsolatesBadRows() throws Exception {
    var files=new TreeMap<String,byte[]>();
    layer(files,"sub/A",11,point(1,0),new byte[4],point(Double.NaN,7),point(4,12.25));
    files.put("sub/A.xml",new byte[]{1});
    var lines=ByteBuffer.allocate(116).order(ByteOrder.LITTLE_ENDIAN).putInt(3).position(36)
        .putInt(2).putInt(4).putInt(0).putInt(2);
    for(int i=0;i<4;i++)lines.putDouble(i).putDouble(i+1);
    layer(files,"sub/B",3,lines.array());
    var source=zip(files);
    var first=SpatialTables.derive(source,"zip");
    assertArrayEquals(first.bytes(),SpatialTables.derive(source,"zip").bytes());
    assertEquals(ExcelTables.digest(source),first.origin().originalHash());
    assertEquals(ExcelTables.digest(first.bytes()),first.origin().tableHash());
    var origin=first.origin().layers().getFirst();
    assertEquals("sub/A.SHP",origin.source());
    assertEquals(List.of(2L,3L),origin.issues().stream().map(SpatialTables.Issue::row).toList());
    assertFalse(origin.warnings().isEmpty());
    try(var reader=new GeoPackageReader(first.bytes())){
      assertEquals(2,reader.layers().size());
      var layer=reader.layers().getFirst();
      var rows=reader.features(layer,10,1024);
      assertEquals(2,rows.size());
      assertEquals(4,rows.getLast().get(layer.primaryKey()));
      assertEquals("003",rows.getLast().get("ABCDEFGHIJ"));
      assertTrue(rows.getFirst().containsKey("ABCDEFGHIJ_2"));
      assertNull(rows.getFirst().get("ABCDEFGHIJ_2"));
      assertEquals(12.25,rows.getLast().get(origin.heightColumn()));
      assertEquals("MULTILINESTRING",reader.layers().getLast().geometryType());
    }
    assertEquals("GEOPACKAGE",new ManagedFileProfiler().profile(first.bytes(),ManagedFileContentInspector.GPKG).format());
  }

  @Test void esriParametersWithoutAuthorityAndZeroHeight() throws Exception {
    var files=new TreeMap<String,byte[]>();
    layer(files,"layer",11,point(1,0));
    String wkt="""
        PROJCS["arbitrary",GEOGCS["local",DATUM["D_RDN_2008",SPHEROID["GRS_1980",6378137,298.257222101]],
        PRIMEM["Greenwich",0],UNIT["Degree",0.0174532925199433]],PROJECTION["Transverse_Mercator"],
        PARAMETER["False_Easting",500000],PARAMETER["False_Northing",0],PARAMETER["Central_Meridian",15],
        PARAMETER["Scale_Factor",0.9996],PARAMETER["Latitude_Of_Origin",0],UNIT["Meter",1]]""";
    files.put("layer.PRJ",wkt.getBytes(StandardCharsets.UTF_8));
    files.put("layer.cpg","bad-code".getBytes(StandardCharsets.US_ASCII));
    var layer=SpatialTables.derive(zip(files),"zip").origin().layers().getFirst();
    assertEquals(6708,layer.epsg());
    assertNull(layer.heightColumn());
    assertTrue(layer.warnings().stream().anyMatch(w->w.contains("Z")));
    files.put("layer.PRJ",wkt.replace("D_RDN_2008","unknown").getBytes(StandardCharsets.UTF_8));
    assertEquals("ONB_SHP_CRS_UNRESOLVED",assertThrows(DomainFailure.class,()->SpatialTables.derive(zip(files),"zip")).code());
  }

  @Test void rejectOtherArchivesAndHostileInputsWithSpecificCodes() throws Exception {
    var inspector=new ManagedFileContentInspector(new MockEnvironment().withProperty("ouf.onboarding.files.media-types",
        "application/zip,application/geopackage+sqlite3"));
    var format=inspector.uploadFormat("application/zip");
    var files=fixture();
    files.put("ASSETS.SHP",new byte[1]);
    assertEquals("ONB_SHP_DUPLICATE_COMPONENT",assertThrows(DomainFailure.class,()->inspector.verify(format,zip(files))).code());
    assertEquals("ONB_SHP_UNSAFE_PATH",assertThrows(DomainFailure.class,()->inspector.verify(format,zip(Map.of("../x",new byte[1])))).code());
    assertEquals("ONB_SHP_NOT_SHAPEFILE",assertThrows(DomainFailure.class,()->inspector.verify(format,zip(Map.of("x",new byte[1])))).code());
    assertEquals("ONB_SHP_EXPANDED_SIZE",assertThrows(DomainFailure.class,()->inspector.verify(format,zip(Map.of("x",new byte[11<<20])))).code());
  }
}
