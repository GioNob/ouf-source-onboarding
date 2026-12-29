package it.comune.trieste.ouf.managed;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.geopackage.GeoPackageIntakeTest;
import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import it.comune.trieste.ouf.onboarding.OnboardingApplication;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(classes=OnboardingApplication.class)
@Transactional
class SpatialConversionPostgresTest {
  @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url",()->System.getenv("OUF_ONB_DB_URL"));
    registry.add("spring.datasource.username",()->System.getenv("OUF_ONB_DB_USER"));
    registry.add("spring.datasource.password",()->System.getenv("OUF_ONB_DB_PASSWORD"));
  }

  @Autowired ManagedFileService files;
  @Autowired JdbcClient db;
  private final ObjectMapper json=new ObjectMapper();

  private SpatialTables.Layer registerAndProfile(byte[] source,String format) throws Exception {
    var table=SpatialTables.derive(source,format);
    String ref="object://staging/"+UUID.randomUUID()+".gpkg";
    var asset=files.registerSpatial(ref,source,table,"human:test","tenant-a","synthetic."+format);
    var id=(UUID)asset.get("asset_id");
    var stored=db.sql("""
        select original,origin::text as evidence,content_hash
        from ouf_onboarding.spatial_table join ouf_onboarding.managed_file_asset using(asset_id)
        where asset_id=:id and tenant_id='tenant-a' and uploaded_by='human:test'
        """).param("id",id).query().singleRow();
    assertArrayEquals(source,(byte[])stored.get("original"));
    assertEquals(table.origin().tableHash(),stored.get("content_hash"));
    var origin=json.readValue((String)stored.get("evidence"),SpatialTables.Origin.class);
    assertEquals(table.origin(),origin);
    var profile=files.profile(id,table.bytes(),"object://samples/"+id);
    var metadata=db.sql("select metadata::text from ouf_onboarding.file_profile where asset_id=:id and profile_id=:p")
        .param("id",id).param("p",profile.get("profile_id")).query(String.class).single();
    assertEquals(2,json.readTree(metadata).at("/layers/0/featureCount").asInt());
    try(var reader=new GeoPackageReader(table.bytes())){
      var rows=reader.features(reader.layers().getFirst(),2,32);
      if(format.equals("zip")){
        assertEquals("è",rows.getFirst().get("ABCDEFGHIJ_2"));
        assertEquals("002",rows.getLast().get("ABCDEFGHIJ"));
        assertNull(rows.getLast().get("ABCDEFGHIJ_2"));
      } else {
        assertEquals("one",rows.getFirst().get("À"));
        assertEquals("two",rows.getFirst().get("à_2"));
        assertEquals("three",rows.getFirst().get("à_2_2"));
        assertEquals(30,rows.getLast().get("fid"));
      }
    }
    return origin.layers().getFirst();
  }

  @Test void dbfRecordAndCellRetainSeparateEvidence() throws Exception {
    var layer=registerAndProfile(SpatialTablesTest.damagedCellAndRecord(),"zip");
    assertEquals("UTF-8",layer.encoding());
    assertEquals(2,layer.issues().size());
    assertEquals(new SpatialTables.Issue(2,"DBF_RECORD"),layer.issues().getFirst());
    assertEquals(new SpatialTables.Issue(3,"DBF_CELL_ENCODING",2),layer.issues().getLast());
  }

  @Test void gpkgKeepsOriginalAndProfilesOnlyUsableFeatures(@TempDir Path temp) throws Exception {
    var layer=registerAndProfile(GeoPackageIntakeTest.collidingNames(temp,"zeroblob(1048577)"),"gpkg");
    assertEquals(java.util.List.of(new SpatialTables.Issue(20,"GEOMETRY_SIZE")),layer.issues());
  }
}
