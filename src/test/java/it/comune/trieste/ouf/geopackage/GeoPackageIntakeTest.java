package it.comune.trieste.ouf.geopackage;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import it.comune.trieste.ouf.onboarding.application.ManagedFileProfiler;
import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

public class GeoPackageIntakeTest {
  @TempDir Path temp;
  private static final String POINT="X'47500001e610000001010000000000000000002a400000000000804640'";

  private byte[] database(String... sql) throws Exception {
    return database(temp,sql);
  }

  public static byte[] database(Path temp,String... sql) throws Exception {
    Path file=temp.resolve(UUID.randomUUID()+".gpkg");
    try(var database=DriverManager.getConnection("jdbc:sqlite:"+file);var statement=database.createStatement()) {
      statement.execute("PRAGMA application_id=1196444487");
      statement.execute("CREATE TABLE gpkg_contents (table_name TEXT, data_type TEXT, srs_id INTEGER,"
          +" min_x REAL,min_y REAL,max_x REAL,max_y REAL)");
      statement.execute("CREATE TABLE gpkg_geometry_columns (table_name TEXT,column_name TEXT, geometry_type_name TEXT,"
          +" srs_id INTEGER,z INTEGER,m INTEGER)");
      statement.execute("CREATE TABLE gpkg_spatial_ref_sys (srs_id INTEGER,organization TEXT,organization_coordsys_id INTEGER)");
      statement.execute("INSERT INTO gpkg_spatial_ref_sys VALUES(4326,'EPSG',4326)");
      for(String command:sql) statement.execute(command);
    }
    return Files.readAllBytes(file);
  }

  @Test void keepsRejectedPositionsAndAppliesMetadataDimensionsKeyThenCrs() throws Exception {
    byte[] bytes=database(
        "CREATE TABLE a_metadata (geom BLOB)",
        "CREATE TABLE b_multiple (geom BLOB,other BLOB)",
        "CREATE TABLE c_valid (fid INTEGER PRIMARY KEY,code TEXT,geom POINT)",
        "CREATE TABLE d_zm (geom BLOB)",
        "CREATE TABLE e_key (fid TEXT PRIMARY KEY,geom BLOB)",
        "CREATE TABLE f_crs (fid INTEGER PRIMARY KEY,geom BLOB)",
        "CREATE TABLE g_bad (fid INTEGER PRIMARY KEY,geom BLOB)",
        "CREATE TABLE h_good (fid INTEGER PRIMARY KEY,geom BLOB)",
        "INSERT INTO gpkg_contents VALUES('h_good','features',4326,1,2,NULL,4),('a_metadata','features',4326,1,2,3,4),"
            +"('g_bad','features',4326,1,2,3,4),('b_multiple','features',4326,1,2,3,4),('e_key','features',4326,1,2,3,4),"
            +"('d_zm','features',9999,1,2,3,4),('f_crs','features',9999,1,2,3,4),('c_valid','features',4326,1,2,3,4)",
        "INSERT INTO gpkg_geometry_columns VALUES('a_metadata','geom','POINT',4326,1,0),('a_metadata','missing','POINT',9999,1,0),"
            +"('b_multiple','geom','POINT',4326,1,0),('b_multiple','other','POINT',9999,0,0),('c_valid','geom','POINT',4326,0,0),"
            +"('d_zm','geom','POINT',4326,0,0),('e_key','geom','POINT',9999,0,0),('f_crs','geom','POINT',4326,0,0),"
            +"('g_bad','geom','POINT',4326,0,0),('h_good','geom','POINT',4326,0,0)",
        "INSERT INTO c_valid VALUES(1,'C01',"+POINT+")",
        "INSERT INTO d_zm VALUES(X'47500001e610000001e9030000')",
        "INSERT INTO g_bad VALUES(1,X'47500001e61000000101000000')",
        "INSERT INTO h_good VALUES(1,"+POINT+")");
    try(var reader=new GeoPackageReader(bytes)){
      var inventory=reader.inventory();
      assertThat(inventory).extracting(GeoPackageReader.LayerProfile::rejection).containsExactly(
          "GPKG_METADATA_MISSING","GPKG_MULTIPLE_GEOMETRY_COLUMNS",null,"GPKG_GEOMETRY_3D",
          "GPKG_PRIMARY_KEY_INVALID","GPKG_CRS_UNDECLARED","GPKG_GEOMETRY_INVALID",null);
      assertThat(inventory.get(2).extent()).containsExactly(1d,2d,3d,4d);
      assertThat(inventory.get(7).extent()).isNull();
    }
    var profile=new ManagedFileProfiler().profile(bytes,ManagedFileContentInspector.GPKG);
    assertThat((List<?>)profile.metadata().get("rejectedLayers")).hasSize(6);
    assertThat(new ObjectMapper().writeValueAsString(profile.metadata()))
        .doesNotContain("extent", "\"coordinates\"");
    assertThat(profile.distinctCellValues().get("")).containsOnlyKeys("layer:2");
  }

  @Test void skipsViewsAndVirtualAndShadowTablesAndRejectsAnUnreadableCatalog() throws Exception {
    byte[] bytes=database(
        "CREATE VIRTUAL TABLE virtual_layer USING fts5(geom)",
        "CREATE VIEW view_layer AS SELECT 1 AS geom",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES"
            +"('virtual_layer','features',4326),('virtual_layer_data','features',4326),('view_layer','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('virtual_layer','geom','POINT',4326,0,0),"
            +"('virtual_layer_data','block','POINT',4326,0,0),('view_layer','geom','POINT',4326,0,0)");
    try(var reader=new GeoPackageReader(bytes)){
      assertThat(reader.inventory()).extracting(GeoPackageReader.LayerProfile::rejection)
          .containsExactly("GPKG_METADATA_MISSING","GPKG_METADATA_MISSING","GPKG_METADATA_MISSING");
    }
    assertThatThrownBy(()->new ManagedFileProfiler().profile(database("DROP TABLE gpkg_contents",
        "CREATE VIEW gpkg_contents AS SELECT 'x' AS table_name, 'features' AS data_type"),
        ManagedFileContentInspector.GPKG)).isInstanceOfSatisfying(DomainFailure.class,
            error -> assertThat(error.code()).isEqualTo("GPKG_INVALID_OR_UNSUPPORTED"));
  }

  @Test void reportsFileLevelBudgetsWithSafeNames() throws Exception {
    var profiler=new ManagedFileProfiler();
    assertLimit(()->profiler.profile(new byte[(10<<20)+1],ManagedFileContentInspector.GPKG),"gpkg.max-bytes");
    byte[] tooMany=database("WITH RECURSIVE x(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM x WHERE i<65) "
        +"INSERT INTO gpkg_contents(table_name,data_type) SELECT 'layer_'||i,'features' FROM x");
    assertLimit(()->profiler.profile(tooMany,ManagedFileContentInspector.GPKG),"gpkg.max-layers");
    String extraColumns=java.util.stream.IntStream.range(0,255).mapToObj(i->",c"+i+" TEXT")
        .collect(java.util.stream.Collectors.joining());
    assertLimit(()->profiler.profile(database("CREATE TABLE t(fid INTEGER PRIMARY KEY, geom POINT"+extraColumns+")",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','POINT',4326,0,0)"),ManagedFileContentInspector.GPKG),
        "gpkg.max-columns");
    assertLimit(()->profiler.profile(database(
        "CREATE TABLE t(fid INTEGER PRIMARY KEY, geom POINT)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','POINT',4326,0,0)",
        "WITH RECURSIVE x(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM x WHERE i<10001) "
            +"INSERT INTO t SELECT i,"+POINT+" FROM x"),ManagedFileContentInspector.GPKG),"gpkg.max-features");
  }

  @Test void reportsFeatureLimitAfterFindingThreeDimensionalWkb() throws Exception {
    byte[] bytes=database(
        "CREATE TABLE t(fid INTEGER PRIMARY KEY, geom POINT)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','POINT',4326,0,0)",
        "INSERT INTO t VALUES(1,X'47500001e610000001e90300000000000000002a400000000000804640000000000000f03f')",
        "WITH RECURSIVE x(i) AS (VALUES(2) UNION ALL SELECT i+1 FROM x WHERE i<10001) "
            +"INSERT INTO t SELECT i,"+POINT+" FROM x");
    assertLimit(()->new ManagedFileProfiler().profile(bytes,ManagedFileContentInspector.GPKG),"gpkg.max-features");
  }

  private static void assertLimit(ThrowingCallable read,String expected) {
    assertThatThrownBy(read).isInstanceOfSatisfying(DomainFailure.class,error -> {
      assertThat(error.status().value()).isEqualTo(422);
      assertThat(error.code()).isEqualTo("ONB_FILE_LIMIT_EXCEEDED");
      assertThat(error.properties()).containsEntry("limit",expected);
    });
  }

  @Test void intakeChecksTheRegisteredMimeAndCompleteSqliteHeaderBeforeCustody() throws Exception {
    byte[] bytes=database();
    var inspector=new ManagedFileContentInspector(new MockEnvironment()
        .withProperty("ouf.onboarding.files.media-types",ManagedFileContentInspector.GPKG));
    var format=inspector.requireFormat(ManagedFileContentInspector.GPKG);
    inspector.verify(format,bytes);
    assertThatThrownBy(()->inspector.verify(format,java.util.Arrays.copyOf(bytes,72)))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("ONB_FILE_MEDIA_TYPE_MISMATCH"));
    bytes[68]=0;
    assertThatThrownBy(()->inspector.verify(format,bytes)).isInstanceOfSatisfying(DomainFailure.class,
        e->assertThat(e.code()).isEqualTo("ONB_FILE_MEDIA_TYPE_MISMATCH"));
    assertThatThrownBy(()->new ManagedFileContentInspector(new MockEnvironment()).requireFormat(ManagedFileContentInspector.GPKG))
        .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(415));
  }

  public static byte[] collidingNames(Path temp,String middle) throws Exception {
    return database(temp,
        "CREATE TABLE t(À TEXT,fid INTEGER PRIMARY KEY,à TEXT,geom GEOMETRY,à_2 TEXT)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','GEOMETRY',4326,0,0)",
        "INSERT INTO t VALUES('one',10,'two',"+POINT+",'three'),('bad',20,'bad',"+middle+",'bad'),"
            +"('four',30,'five',"+POINT+",'six')");
  }

  @Test void normalizationProjectsSourceNamesBeforeDisambiguating() throws Exception {
    var table=SpatialTables.derive(collidingNames(temp,"NULL"),"gpkg");
    try(var reader=new GeoPackageReader(table.bytes())){
      var rows=reader.features(reader.layers().getFirst(),3,32);
      assertThat(rows).hasSize(2);
      assertThat(rows.getFirst()).containsEntry("À","one").containsEntry("à_2","two").containsEntry("à_2_2","three");
      assertThat(rows.getLast()).containsEntry("À","four").containsEntry("à_2","five").containsEntry("à_2_2","six");
    }
  }

  @Test void destinationSuffixFitsEvenWhenSourceNamesUseTheWholeIdentifier() throws Exception {
    String upper="À".repeat(252)+"😀ab";
    String lower=upper.toLowerCase(java.util.Locale.ROOT);
    byte[] source=database("CREATE TABLE t(fid INTEGER PRIMARY KEY,geom POINT,\""+upper+"\" TEXT,\""+lower+"\" TEXT)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','POINT',4326,0,0)",
        "INSERT INTO t VALUES(1,"+POINT+",'first','second'),(2,NULL,NULL,NULL)");
    try(var reader=GeoPackageReader.inMemory(source);var writer=new GeoPackageWriter()){
      assertThat(reader.normalize(writer,new java.util.ArrayList<>())).isTrue();
      try(var result=GeoPackageReader.inMemory(writer.bytes())){
        var layer=result.layers().getFirst();
        assertThat(result.features(layer,1,32).getFirst()).containsEntry(upper,"first")
            .containsEntry("à".repeat(252)+"😀_2","second");
      }
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"GEOMETRY_SIZE","GEOMETRY_DEPTH","GEOMETRY_ELEMENTS"})
  void localGeometryLimitsKeepBothNeighbours(String reason) throws Exception {
    String middle=switch(reason){
      case "GEOMETRY_SIZE" -> "zeroblob(1048577)";
      case "GEOMETRY_DEPTH" -> "X'47500001e6100000"+"010700000001000000".repeat(16)+POINT.substring(18);
      default -> "X'47500001e61000000102000000a1860100'";
    };
    var table=SpatialTables.derive(collidingNames(temp,middle),"gpkg");
    assertThat(table.origin().layers().getFirst().issues()).containsExactly(new SpatialTables.Issue(20,reason));
    try(var reader=new GeoPackageReader(table.bytes())){
      assertThat(reader.features(reader.layers().getFirst(),3,32)).extracting(r->r.get("fid")).containsExactly(10,30);
    }
  }

  @Test void directProfileFeaturesAndSamplesSkipTheSameOversizedGeometry() throws Exception {
    byte[] source=collidingNames(temp,"zeroblob(1048577)");
    var profile=new ManagedFileProfiler().profile(source,ManagedFileContentInspector.GPKG);
    var metadata=new ObjectMapper().valueToTree(profile.metadata());
    assertThat(metadata.at("/layers/0/featureCount").asInt()).isEqualTo(2);
    assertThat(metadata.at("/layers/0/geometryLimits/GEOMETRY_SIZE").asInt()).isOne();
    assertThat(profile.distinctCellValues().get("t").get("à")).containsExactly("five","two");
    try(var reader=new GeoPackageReader(source)){
      var layer=reader.layers().getFirst();
      assertThat(reader.features(layer,2,32)).extracting(r->r.get("fid")).containsExactly(10,30);
      assertThat(reader.samples("t","geom","fid",4326,3,new ObjectMapper(),()->true)).hasSize(2);
    }
  }

  @Test void localGeometryFailureDoesNotMaskFileLimit() throws Exception {
    byte[] source=database("CREATE TABLE t(fid INTEGER PRIMARY KEY,geom POINT)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','POINT',4326,0,0)",
        "INSERT INTO t VALUES(1,zeroblob(1048577))",
        "WITH RECURSIVE x(i) AS (VALUES(2) UNION ALL SELECT i+1 FROM x WHERE i<10001) "
            +"INSERT INTO t SELECT i,NULL FROM x");
    assertThatThrownBy(()->SpatialTables.derive(source,"gpkg")).isInstanceOfSatisfying(DomainFailure.class,
        error->assertThat(error.code()).isEqualTo("ONB_SHP_GPKG_MAX_FEATURES"));
  }

  @Test void compatibleTwoDimensionalPackageIsUnchangedEvenWithARejectedSibling() throws Exception {
    byte[] source=database("CREATE TABLE t(fid INTEGER PRIMARY KEY,geom POINT)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326),('broken','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','POINT',4326,0,0)",
        "INSERT INTO t VALUES(9,"+POINT+")");
    var table=it.comune.trieste.ouf.onboarding.application.SpatialTables.derive(source,"gpkg");
    assertThat(table.bytes()).isEqualTo(source);
    assertThat(table.changed()).isFalse();
  }

  @Test void nativePointZmUsesTheSameTwoDimensionalPathAndQuarantine() throws Exception {
    byte[] blob=ByteBuffer.allocate(45).order(ByteOrder.LITTLE_ENDIAN)
        .put((byte)'G').put((byte)'P').put((byte)0).put((byte)1).putInt(4326)
        .put((byte)1).putInt(3001).putDouble(8).putDouble(9).putDouble(6).putDouble(1).array();
    String point="X'"+HexFormat.of().formatHex(blob)+"'";
    byte[] source=database("CREATE TABLE t(fid INTEGER PRIMARY KEY,geom POINT,z TEXT)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','POINT',4326,2,2)",
        "INSERT INTO t VALUES(1,"+point+",'keep'),(2,NULL,'missing'),(3,X'47500011e6100000','empty'),"
            +"(4,X'1234','invalid'),(5,"+point+",'also')");
    var table=it.comune.trieste.ouf.onboarding.application.SpatialTables.derive(source,"gpkg");
    var origin=table.origin().layers().getFirst();
    assertThat(origin.issues()).hasSize(3);
    assertThat(origin.warnings()).isNotEmpty();
    try(var reader=new GeoPackageReader(table.bytes())){
      var layer=reader.layers().getFirst();
      var rows=reader.features(layer,10,1024);
      assertThat(rows).hasSize(2);
      assertThat(rows.getFirst()).containsEntry("z","keep").containsEntry(origin.heightColumn(),6d);
      assertThat(rows.getLast()).containsEntry("fid",5);
    }
  }

  @Test void preservesPointAndSimplifiesALineWithinWireBudgetWithoutAttributes() throws Exception {
    var line=ByteBuffer.allocate(17+300*16).order(ByteOrder.LITTLE_ENDIAN)
        .put((byte)'G').put((byte)'P').put((byte)0).put((byte)1).putInt(4326)
        .put((byte)1).putInt(2).putInt(300);
    for(int i=0;i<300;i++) line.putDouble(i).putDouble(.001*(i%2));
    byte[] bytes=database(
        "CREATE TABLE t(fid INTEGER PRIMARY KEY, code TEXT, geom GEOMETRY)",
        "INSERT INTO gpkg_contents(table_name,data_type,srs_id) VALUES('t','features',4326)",
        "INSERT INTO gpkg_geometry_columns VALUES('t','geom','GEOMETRY',4326,0,0)",
        "INSERT INTO t VALUES(1,'private',"+POINT+"),(2,'private',X'"+HexFormat.of().formatHex(line.array())+"')");
    try(var reader=new GeoPackageReader(bytes)){
      var json=new ObjectMapper();
      var samples=reader.samples("t","geom","fid",4326,2,json,()->true);
      assertThat(samples).hasSize(2);
      assertThat(samples.get(0)).containsEntry("simplified",false);
      assertThat(samples.get(1)).containsEntry("simplified",true);
      for(Map<String,Object> sample:samples){
        assertThat(sample).containsOnlyKeys("geoJson","simplified");
        assertThat(json.writeValueAsBytes(sample).length).isLessThanOrEqualTo(8192);
      }
      var serialized=json.valueToTree(samples);
      assertThat(serialized.get(0).path("geoJson").path("coordinates").get(0).asDouble()).isEqualTo(13d);
      assertThat(serialized.get(1).path("geoJson").path("coordinates").size()).isLessThanOrEqualTo(128);
      assertThat(reader.samples("t","geom","fid",4326,2,json,()->false)).isEmpty();
    }
  }

  @Test void rejectsDeepAndEmptyGeometriesAndReleasesTheReaderAdmission() throws Exception {
    byte[] bytes=database();
    try(var first=new GeoPackageReader(bytes);var second=new GeoPackageReader(bytes)){
      assertThatThrownBy(()->new GeoPackageReader(bytes)).hasMessage("GPKG_READ_BUSY");
    }
    try(var next=new GeoPackageReader(bytes)){
      assertThat(next.inventory()).isEmpty();
    }
    var nested=ByteBuffer.allocate(29+16*9).order(ByteOrder.LITTLE_ENDIAN)
        .put((byte)'G').put((byte)'P').put((byte)0).put((byte)1).putInt(4326);
    for(int i=0;i<16;i++) nested.put((byte)1).putInt(7).putInt(1);
    nested.put(HexFormat.of().parseHex(POINT.substring(18,POINT.length()-1)));
    assertThatThrownBy(()->GeoPackageReader.geometry(nested.array(),4326))
        .isInstanceOfSatisfying(GeoPackageReader.Failure.class,e->assertThat(e.limit()).isEqualTo("gpkg.max-geometry-depth"));
    byte[] empty=HexFormat.of().parseHex("47500001e6100000010200000000000000");
    assertThatThrownBy(()->GeoPackageReader.geometry(empty,4326)).hasMessage("GPKG_GEOMETRY_INVALID");
  }
}
