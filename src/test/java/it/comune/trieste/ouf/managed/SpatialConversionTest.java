package it.comune.trieste.ouf.managed;

import static it.comune.trieste.ouf.managed.ShapefileReaderTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.api.*;

import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class SpatialConversionTest {
  @Test void onlyDerivedBytesReachStagingAndOriginalIsBoundToTheOwner() throws Exception {
    byte[] original=zip(fixture());
    var request=new org.springframework.mock.web.MockHttpServletRequest();
    request.setContent(original);
    request.setContentType("application/zip");
    request.addHeader("X-File-Name","source.zip");
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,TestAuthorization.principal("human:operator","HUMAN",
        Set.of("ouf.managed-source.file.upload")));
    var inspector=new ManagedFileContentInspector(new MockEnvironment().withProperty("ouf.onboarding.files.media-types",
        "application/zip,application/geopackage+sqlite3"));
    var storage=mock(ManagedFileStagingStore.class);
    var service=mock(ManagedFileService.class);
    var actors=mock(TrustedActorResolver.class);
    when(actors.requireHuman(request,"ouf.managed-source.file.upload"))
        .thenReturn(new OnboardingService.Actor("human:operator","HUMAN_USER",Set.of()));
    var staged=new java.io.ByteArrayOutputStream();
    when(storage.put(any(),anyLong(),eq(ManagedFileContentInspector.GPKG))).thenAnswer(call->{
      call.<java.io.InputStream>getArgument(0).transferTo(staged);
      return "object://fixture/derived";
    });
    when(service.registerSpatial(eq("object://fixture/derived"),eq(original),any(),eq("human:operator"),
        eq("tenant-a"),eq("source.zip"))).thenAnswer(call->{
      var table=call.<SpatialTables.Table>getArgument(2);
      assertArrayEquals(table.bytes(),staged.toByteArray());
      assertTrue(GeoPackageReader.hasHeader(table.bytes()));
      assertEquals(ExcelTables.digest(original),table.origin().originalHash());
      return Map.of("asset_id",UUID.randomUUID(),"media_type",ManagedFileContentInspector.GPKG);
    });
    var api=new ManagedFileStagingApi(storage,service,inspector,actors);
    assertEquals(201,api.upload(request,ExcelTables.digest(original)).getStatusCode().value());
  }

  @Test void delegatedUploadChecksOriginalAndStoresOnlyTheGeoPackage() throws Exception {
    byte[] original=zip(fixture());
    String path="/api/internal/v1/onboarding/managed-file-mcp/upload";
    var request=new org.springframework.mock.web.MockHttpServletRequest("POST",path);
    request.setContent(original);
    request.setContentType("application/zip");
    var inspector=new ManagedFileContentInspector(new MockEnvironment().withProperty("ouf.onboarding.files.media-types",
        "application/zip,application/geopackage+sqlite3"));
    var storage=mock(ManagedFileStagingStore.class);
    var service=mock(ManagedFileService.class);
    var receipts=mock(PermissionDelegationVerifier.class);
    var principal=TestAuthorization.principal("human:operator","HUMAN",Set.of("ouf.managed-source.file.upload")).context();
    when(receipts.verifyManagedUpload(null,path,"application/zip")).thenReturn(
        new PermissionDelegationVerifier.DelegatedUpload(principal,"once","file_1",ExcelTables.digest(original),original.length,"application/zip"));
    when(storage.put(any(),anyLong(),eq(ManagedFileContentInspector.GPKG))).thenAnswer(call->{
      assertTrue(GeoPackageReader.hasHeader(call.<java.io.InputStream>getArgument(0).readAllBytes()));
      return "object://fixture/derived";
    });
    when(service.registerDelegatedSpatial(eq("tenant-a"),eq("human:operator"),eq("file_1"),eq("once"),
        eq(original),any(),any())).thenAnswer(call->{
      assertEquals("object://fixture/derived",call.<java.util.function.Supplier<String>>getArgument(6).get());
      return Map.of("assetId",UUID.randomUUID(),"status","STAGED");
    });
    var api=new ManagedFileDelegatedUploadApi(receipts,service,storage,inspector);
    assertEquals(201,api.upload(request).getStatusCode().value());
  }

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

  @Test void polygonWithHoleAndMultipartPointsSurviveTheConversion() throws Exception {
    var files=new TreeMap<String,byte[]>();
    var polygon=ByteBuffer.allocate(212).order(ByteOrder.LITTLE_ENDIAN).putInt(5).position(36)
        .putInt(2).putInt(10).putInt(0).putInt(5);
    for(int v:new int[]{0,0,0,6,6,6,6,0,0,0,1,1,3,1,3,3,1,3,1,1}) polygon.putDouble(v);
    layer(files,"area",5,polygon.array());
    var multi=ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN).putInt(8).position(36)
        .putInt(2).putDouble(1).putDouble(3).putDouble(4).putDouble(2);
    layer(files,"points",8,multi.array());
    files.get("area.DBF")[98]=(byte)0xe8;
    var table=SpatialTables.derive(zip(files),"zip");
    assertEquals("windows-1252",table.origin().layers().getFirst().encoding());
    try(var reader=new GeoPackageReader(table.bytes())){
      var area=reader.layers().getFirst();
      var row=reader.features(area,10,1024).getFirst();
      assertEquals("è00",row.get("ABCDEFGHIJ"));
      var geometry=(Map<?,?>)row.get(area.geometryColumn());
      var json=(Map<?,?>)geometry.get("geoJson");
      assertEquals(2,((List<?>)((List<?>)json.get("coordinates")).getFirst()).size());
      assertEquals(1,reader.features(reader.layers().getLast(),10,1024).size());
    }
  }

}
