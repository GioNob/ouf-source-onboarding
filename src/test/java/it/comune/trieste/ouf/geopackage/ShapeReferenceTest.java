package it.comune.trieste.ouf.geopackage;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ShapeReferenceTest {
  private static final String DEFINITION="""
      PROJCS["arbitrary",GEOGCS["local",DATUM["D_RDN2008",SPHEROID["GRS_1980",6378137,298.257222101]],
      PRIMEM["Greenwich",0],UNIT["Degree",0.0174532925199433]],PROJECTION["Transverse_Mercator"],
      PARAMETER["False_Easting",500000],PARAMETER["False_Northing",0],PARAMETER["Central_Meridian",9],
      PARAMETER["Scale_Factor",0.9996],PARAMETER["Latitude_Of_Origin",0],UNIT["Meter",1]]""";

  private static ShapeReference read(String wkt){
    return ShapeReference.resolve(wkt.getBytes(StandardCharsets.UTF_8));
  }

  @Test void matchesTheProjectionEvenWhenTheLabelSuggestsAnotherZone(){
    var result=read(DEFINITION.replace("arbitrary","UTM 34N"));
    assertEquals(6707,result.epsg());
    assertTrue(result.warning().contains("7791"));
    assertTrue(result.warning().contains("X,Y"));
    assertEquals(7791,read(DEFINITION.substring(0,DEFINITION.length()-1)+",AUTHORITY[\"EPSG\",\"7791\"]]").epsg());
  }

  @Test void inconsistentProjectionIsNeverGuessed(){
    for(var definition:java.util.List.of(DEFINITION.replace("500000","510000"),
        DEFINITION.replace("298.257222101","298.257223563"),DEFINITION.replace("0.9996","1.0"),
        DEFINITION.replace("D_RDN2008","unknown"))){
      assertEquals("CRS_UNRESOLVED",assertThrows(IllegalArgumentException.class,()->read(definition)).getMessage());
    }
  }
}
