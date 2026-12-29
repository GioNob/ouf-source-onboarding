package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.JSON;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.healthmarketscience.jackcess.*;
import it.comune.trieste.ouf.geopackage.GeoPackageIntakeTest;
import it.comune.trieste.ouf.managed.ShapefileReaderTest;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChatFileBoundaryTest {
  @TempDir Path temp;
  static final String SHEET="SHEET_SENT_899";
  static final String CELL="192.0.2.173 02:00:00:89:05:AB FW_SENT_899 13.7654321 45.6123456";
  static final String DATE="28/12/2026";
  final ManagedFileProfiler profiler=new ManagedFileProfiler();
  final CanonicalHash hashes=new CanonicalHash(JSON);
  final ManagedPreviewPaging paging=new ManagedPreviewPaging(JSON,hashes,
      new DistinctValuesCursors(JSON,new byte[32],Clock.systemUTC(),Duration.ofMinutes(15)),786432);

  static void safe(Object response) {
    String wire=JSON.valueToTree(response).toString();
    for (String token:(CELL+" "+SHEET+" "+DATE+" distinctValues columnHash frequenciesHash \"fileHash\" extent").split(" "))
      assertFalse(wire.contains(token),token);
  }

  @Test void csv() {
    var bytes=("IP,Data\n"+CELL+","+DATE+"\n").getBytes(StandardCharsets.UTF_8);
    assertEquals(List.of("IP","Data"),new CsvFormatAdapter().previewHeader(bytes));
    exercise(bytes,"text/csv","CSV",true);
    exercise((CELL+",Data\nnot_a_header,"+DATE+"\n").getBytes(StandardCharsets.UTF_8),"text/csv","CSV",false);
  }

  @Test void workbook() throws Exception {
    exercise(workbookBytes(),ManagedFileContentInspector.XLSX,"XLSX",false);
  }

  static byte[] workbookBytes() throws Exception {
    try (var book=new XSSFWorkbook();var bytes=new ByteArrayOutputStream()) {
      var sheet=book.createSheet(SHEET);
      sheet.createRow(0).createCell(0).setCellValue(CELL);
      sheet.createRow(1).createCell(0).setCellValue(CELL);
      book.write(bytes);
      return bytes.toByteArray();
    }
  }

  @Test void access() throws Exception {
    exercise(accessBytes(temp),"application/x-msaccess","ACCESS",true);
  }

  static byte[] accessBytes(Path temp) throws Exception {
    var path=temp.resolve("fixture.accdb");
    try(var db=DatabaseBuilder.create(Database.FileFormat.V2010,path.toFile())) {
      var table=new TableBuilder(SHEET).addColumn(new ColumnBuilder("IP",DataType.TEXT)).toTable(db);
      table.addRow(CELL);
    }
    return Files.readAllBytes(path);
  }

  @Test void shape() throws Exception {
    exercise(ShapefileReaderTest.point(CELL,13.7654321,45.6123456),"application/zip","GEOPACKAGE",true);
  }

  @Test void geoPackage() throws Exception {
    exercise(geoBytes(temp),ManagedFileContentInspector.GPKG,"GEOPACKAGE",true);
  }

  static byte[] geoBytes(Path temp) throws Exception {
    return GeoPackageIntakeTest.database(temp,
        "CREATE TABLE "+SHEET+" (fid INTEGER PRIMARY KEY,IP TEXT,geom POINT)",
        "INSERT INTO gpkg_contents VALUES('"+SHEET+"','features',4326,13.7654321,45.6123456,14,46)",
        "INSERT INTO gpkg_geometry_columns VALUES('"+SHEET+"','geom','POINT',4326,0,0)",
        "INSERT INTO "+SHEET+" VALUES(1,'"+CELL+"',X'47500001e610000001010000000000000000002a400000000000804640')");
  }

  void exercise(byte[] bytes,String media,String format,boolean confirmed) {
    var profile=profiler.profile(bytes,media);
    assertEquals(format,profile.format());
    UUID asset=UUID.randomUUID(),id=UUID.randomUUID();
    var retained=JSON.convertValue(profile,new TypeReference<Map<String,Object>>(){});
    retained.put("assetId",asset);
    retained.put("profileId",id);
    retained.put("profileVersion",1);
    var layers=(List<?>)((Map<?,?>)retained.get("metadata")).get("layers");
    var columns=(List<?>)(layers==null?retained.get("columns"):((Map<?,?>)layers.getFirst()).get("columns"));
    if (!format.equals("XLSX")) assertFalse(columns.isEmpty());
    var values=profile.distinctCellValues();
    // Simulate old stored jobs and pages, even where current storage no longer records samples.
    retained.put("redactedSample",List.of(CELL));
    var job=Map.<String,Object>of("status","SUCCEEDED","jobId",UUID.randomUUID(),"resultRef",id,"future",CELL);
    var first=paging.profile(retained,null,values,"tenant","subject");
    var response=CodelistChatProjection.page(first,confirmed);
    safe(response);
    if (!format.equals("XLSX")) assertFalse(JSON.valueToTree(response).findValues("dataAccessLabel").isEmpty());
    assertTrue(JSON.valueToTree(response).findValues("dataAccessLabel").stream().allMatch(v->"RESTRICTED".equals(v.asText())));
    if (!confirmed) assertTrue(JSON.valueToTree(response).findValues("name").isEmpty());
    if (format.equals("CSV") && confirmed) {
      assertEquals("DATE_DMY_V1",JSON.valueToTree(response).at("/columns/1/dateReader").asText());
      assertEquals("IP",JSON.valueToTree(response).at("/columns/0/name").asText());
    }
    var finished=paging.profile(retained,job,values,"tenant","subject");
    safe(ManagedMcpObservation.profile(CodelistChatProjection.page(finished,confirmed)));
    safe(ManagedMcpObservation.profile(new LinkedHashMap<>(finished)));
    if (Set.of("CSV","GEOPACKAGE","XLSX").contains(format)) {
      var units=new SourceUnitProfiles(Map.of("asset_id",asset,"profile_id",id,"version",1,"format",format,
          "metadata",retained.get("metadata"),"inferred_schema",retained.get("columns"),
          "candidate_keys",retained.get("candidateKeys")),hashes);
      var inventory=units.inventory(media,0,64);
      safe(CodelistChatProjection.page(inventory,confirmed));
      var unit=units.find(JSON.valueToTree(inventory).at("/units/0/unitRef").asText());
      assertFalse(unit.columns().isEmpty());
      for (int i=0;i<unit.columns().size();i++) {
        var page=paging.unit(units.header(unit,media),unit,values,"tenant","subject",i,1,null);
        var projected=CodelistChatProjection.page(page,confirmed);
        safe(projected);
        assertEquals("RESTRICTED",JSON.valueToTree(projected).at("/columns/0/dataAccessLabel").asText());
        if (!confirmed) assertTrue(JSON.valueToTree(projected).findValues("name").isEmpty());
      }
    }
    String layer=layers==null?null:(String)((Map<?,?>)layers.getFirst()).get("layer");
    for(int i=0;i<columns.size();i++) {
      var page=paging.columns(retained,values,"tenant","subject",layer,i,1,null);
      safe(ManagedMcpObservation.preview(CodelistChatProjection.page(page,confirmed),
          ManagedMcpObservation.State.PROFILE_COLUMNS,ManagedMcpObservation.Reason.COLUMN_PAGE));
    }
  }

  @Test void proofDetailsStayWithOwnerAndAreResolvedOnlyById() {
    var basis=JSON.createObjectNode();
    var source=basis.putObject("source");
    source.putObject("observed").put("fileHash",CELL);
    var proofs=JSON.createObjectNode();
    proofs.putArray("columns").addObject().put("ordinal",0).put("columnHash",SHEET);
    var evidence=basis.putArray("evidence");
    for (String id:List.of("file",RowCsvReaderBinding.MARKER,"reader-0")) evidence.addObject().put("id",id);
    var wire=evidence.deepCopy();
    RowCsvReaderBinding.complete(basis,new RowCsvReaderProofs(source,proofs,proofs));
    assertEquals(CELL,evidence.at("/0/detail").asText());
    assertEquals(SHEET,evidence.at("/2/detail").asText());
    assertThrows(IllegalArgumentException.class,()->RowCsvReaderBinding.restore(basis,source,new RowCsvReaderProofs(source,proofs,proofs)));
    RowCsvReaderBinding.references(basis);
    assertEquals(wire,evidence);
    safe(evidence);
    basis.set("source",CodelistChatProjection.source(source));
    RowCsvReaderBinding.restore(basis,source,new RowCsvReaderProofs(source,proofs,proofs));
    assertEquals(SHEET,evidence.at("/2/detail").asText());
  }

  @Test void replayAndErrors() {
    var raw=Map.of("code","ONB_BAD_REQUEST","detail",CELL,"future",SHEET,"status","FAILED",
        "reviewFeedback",List.of(Map.of("section","FIELD","target",CELL,"note",CELL)),
        "next",Map.of("userMessage",CELL,"arguments",Map.of("future",SHEET)));
    safe(CodelistChatProjection.workflow(raw));
    safe(CodelistChatProjection.error(raw));
    safe(CodelistChatProjection.receipt(raw));
    safe(CodelistChatProjection.assets(Map.of("items",List.of(raw))));
    safe(CodelistChatProjection.source(JSON.valueToTree(raw)));
    safe(CodelistChatProjection.model(JSON.valueToTree(raw)));
    safe(CodelistChatProjection.pin(JSON.valueToTree(raw)));
    var summaries=JSON.valueToTree(List.of(Map.of("field","IP","status","VERIFIED","distinct",1,"sample",CELL)));
    var codes=CodelistChatProjection.vocabularies(summaries);
    assertEquals("VERIFIED",codes.at("/0/status").textValue());
    safe(codes);
    var readers=CodelistChatProjection.readers(JSON.valueToTree(Map.of("columns",List.of(Map.of("ordinal",0,
        "columnHash",CELL,"DATE_ISO_V1",Map.of("validCount",1,"invalidCount",0,"min",CELL,"max",CELL))))));
    assertEquals("DATE_ISO_V1",readers.at("/columns/0/reader").textValue());
    safe(readers);
  }
}
