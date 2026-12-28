package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.*;
import java.util.*;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class ExcelTablesTest {
  private final ExcelTables reader = new ExcelTables(new ManagedFileContentInspector(
      new MockEnvironment().withProperty("ouf.onboarding.source-time-zone","Europe/Rome")), CsvLimits.DEFAULT);

  private static byte[] bytes(Workbook book) throws IOException {
    var out = new ByteArrayOutputStream();
    book.write(out);
    return out.toByteArray();
  }

  private static Cell number(Row row, int column, int value, String pattern) {
    var cell = row.createCell(column);
    var book = row.getSheet().getWorkbook();
    var style = book.createCellStyle();
    style.setDataFormat(book.createDataFormat().getFormat(pattern));
    cell.setCellStyle(style);
    cell.setCellValue(value);
    return cell;
  }

  @Test void csvThenExcelThenCsvKeepThePublishedIdentityPlanAndRowOutcomes() throws Exception {
    var first = RowCsvVersionTest.base(RowCsvVersionTest.example("01-new"));
    var second = RowCsvVersionTest.example("02-corrected");
    try (var book = new XSSFWorkbook()) {
      var sheet = book.createSheet();
      int row = 0;
      for (String line : second.at("/input/csv").asText().lines().toList()) {
        var target = sheet.createRow(row++);
        int col = 0;
        for (String field : line.split(";",-1)) target.createCell(col++).setCellValue(field);
      }
      var file = bytes(book);
      var table = reader.confirm(file,"xlsx",reader.preview(file,"xlsx",null,null).choice());
      var model = (com.fasterxml.jackson.databind.node.ObjectNode)second.at("/review/model");
      var source = model.get("source");
      model.set("source",RowCsv.source(source.get("sourceId").asText(),source.get("unitProfileRef"),
          source.get("schemaVersion").asText(),",",table.csv()));
      for (var item : model.get("evidence")) if ("file".equals(item.path("id").asText()))
        ((com.fasterxml.jackson.databind.node.ObjectNode)item).put("detail",table.origin().tableHash());
      model.withObject("/result").set("binding",RowModel.binding(model));
      var none = RowJson.JSON.createArrayNode();
      var plan = RowCsvVersionTest.inherit(first,model,none,(b,c)->false);
      var update = RowCsvVersionTest.prepare(second,model,plan,first,table.csv());
      assertThat(update.start.get("fileHash").asText()).isEqualTo(table.origin().tableHash());
      for (String key : List.of("identityPlanHash","rowHashesHash","rowGroupsHash"))
        assertThat(update.start.get(key)).isEqualTo(second.get("start").get(key));
      second.set("start",update.start);
      var base = RowCsvVersionTest.base(second);
      var third = RowCsvVersionTest.example("03-kept");
      var next = third.at("/review/model");
      var inherited = RowCsvVersionTest.inherit(base,next,none,(b,c)->false);
      var reverse = RowCsvVersionTest.prepare(third,next,inherited,base,third.at("/input/csv").asText().getBytes(UTF_8));
      assertThat(RowJson.canonical(reverse.start)).isEqualTo(RowJson.canonical(third.get("start")));
    }
  }

  @Test void activeOleStorageAndExternalRelationshipsNeverProduceATable() throws Exception {
    try (var fs = new org.apache.poi.poifs.filesystem.POIFSFileSystem()) {
      fs.createDirectory("_VBA_PROJECT_CUR");
      var out = new ByteArrayOutputStream();
      fs.writeFilesystem(out);
      assertThatThrownBy(() -> reader.preview(out.toByteArray(),"xls",null,null))
          .isInstanceOf(DomainFailure.class).hasMessageContaining("macro");
    }
    try (var book = new XSSFWorkbook()) {
      var cell = book.createSheet().createRow(0).createCell(0);
      var link = book.getCreationHelper().createHyperlink(org.apache.poi.common.usermodel.HyperlinkType.URL);
      link.setAddress("https://example.invalid/");
      cell.setHyperlink(link);
      assertThatThrownBy(() -> reader.preview(bytes(book),"xlsx",null,null)).isInstanceOf(DomainFailure.class);
    }
  }

  @Test void textWithSemicolonsDoesNotChangeTheCsvDialectAndABadHeadingIsLocal() throws Exception {
    try (var book = new HSSFWorkbook()) {
      var sheet = book.createSheet();
      var header = sheet.createRow(0);
      header.createCell(0).setCellValue("A;B;C;D");
      header.createCell(2).setCellValue("Nome");
      sheet.createRow(1).createCell(1).setCellValue("dato");
      var file = bytes(book);
      var preview = reader.preview(file,"xls",0,1);
      assertThat(preview.warnings()).contains("MISSING_NAMES");
      var table = reader.confirm(file,"xls",preview.choice());
      var profile = new CsvFormatAdapter().profile(table.csv(),true);
      assertThat(profile.metadata()).containsEntry("delimiter",",").containsEntry("columns",3);
    }
  }

  @Test void structuralRejectionsDoNotHideOtherSheetsOrAllowAStaleChoice() throws Exception {
    try (var book = new XSSFWorkbook()) {
      book.createSheet("Vuoto");
      var ambiguous = book.createSheet("Unioni");
      ambiguous.createRow(0).createCell(0).setCellValue("A");
      ambiguous.createRow(1).createCell(0).setCellValue("a");
      ambiguous.addMergedRegion(new CellRangeAddress(1,1,0,1));
      var hidden = book.createSheet("Riservato");
      book.setSheetVisibility(2,SheetVisibility.VERY_HIDDEN);
      hidden.createRow(0).createCell(0).setCellValue("Titolo");
      hidden.createRow(1).createCell(0).setCellValue("Codice");
      hidden.createRow(2).createCell(0).setCellValue("001");
      hidden.addMergedRegion(new CellRangeAddress(2,2,2,3));
      var file = bytes(book);
      var preview = reader.preview(file,"xlsx",null,null);
      assertThat(preview.rejection()).isEqualTo("EMPTY_SHEET");
      assertThat(preview.sheets()).hasSize(3);
      assertThat(reader.preview(file,"xlsx",1,1).rejection()).isEqualTo("MERGED_CELLS");
      var chosen = reader.preview(file,"xlsx",2,2);
      assertThat(chosen.warnings()).contains("HIDDEN_SHEET");
      assertThat(chosen.choice()).isNotNull();
      hidden.getRow(2).getCell(0).setCellValue("002");
      assertThatThrownBy(() -> reader.confirm(bytes(book),"xlsx",chosen.choice()))
          .isInstanceOf(DomainFailure.class).hasMessageContaining("anteprima");
    }
  }

  @Test void isolatesErrorsAndKeepsTheNextRecordAndExcelCalendar() throws Exception {
    try (var book = new XSSFWorkbook()) {
      book.getCTWorkbook().getWorkbookPr().setDate1904(true);
      var sheet = book.createSheet();
      sheet.createRow(0).createCell(0).setCellValue("Data");
      sheet.createRow(1).createCell(0).setCellFormula("3+4");
      sheet.createRow(2).createCell(0).setCellErrorValue(FormulaError.NA.getCode());
      sheet.createRow(3).createCell(1).setCellValue("fuori");
      number(sheet.createRow(5),0,1,"yyyy-mm-dd");
      number(sheet.createRow(6),0,2,"yyyy-mm-dd hh:mm");
      var file = bytes(book);
      var table = reader.confirm(file,"xlsx",reader.preview(file,"xlsx",0,1).choice());
      assertThat(table.origin().issues()).extracting(ExcelTables.Issue::row).containsExactly(2,3,4);
      assertThat(table.origin().sheetRows()).containsExactly(2,3,4,6,7);
      var text = CsvFormatAdapter.decode(table.csv());
      try (var parser = CsvFormatAdapter.format(",",'"').parse(new StringReader(text))) {
        var records = parser.getRecords();
        assertThat(records).hasSize(5);
        for (int i=0;i<3;i++) {
          assertThat(RowCsv.empty(records.get(i),1,text)).isFalse();
          assertThat(RowCsvRows.unreadable(records.get(i),parser.getHeaderNames())).isEqualTo(RowCsvRows.Code.COLUMN_COUNT);
        }
        assertThat(records.get(3).get(0)).isEqualTo("1904-01-02");
        assertThat(records.get(4).get(0)).isEqualTo("1904-01-03T00:00:00+01:00");
      }
    }
  }

  @ParameterizedTest @ValueSource(strings={"xls","xlsx"})
  void clearRefusalForProtectedFiles(String extension) throws Exception {
    try (Workbook book = extension.equals("xls") ? new HSSFWorkbook() : new XSSFWorkbook()) {
      book.createSheet().protectSheet("fixture");
      assertThatThrownBy(() -> reader.preview(bytes(book),extension,null,null))
          .isInstanceOf(DomainFailure.class).hasMessageContaining("protetto");
    }
  }

  @Test void afterACorruptFileAndForcedDeadlineTheNextProcessWorks() throws Exception {
    assertThatThrownBy(() -> reader.preview(new byte[]{80,75,3,4,0},"xlsx",null,null))
        .isInstanceOf(DomainFailure.class);
    try (var book = new HSSFWorkbook()) {
      var sheet = book.createSheet();
      sheet.createRow(0).createCell(0).setCellValue("id");
      sheet.createRow(1).createCell(0).setCellValue("A");
      var file = bytes(book);
      var request = new ExcelTables.Request("xls",0,1,null,
          it.comune.trieste.ouf.onboarding.application.xlsx.XlsxArchive.Limits.defaults(),CsvLimits.DEFAULT);
      assertThatThrownBy(() -> { ExcelTables.run(request,file,1); }).isInstanceOf(DomainFailure.class)
          .hasMessageContaining("interrotta");
      assertThat(reader.preview(file,"xls",null,null).choice()).isNotNull();
    }
  }

  @ParameterizedTest @ValueSource(strings={"xls","xlsx"})
  void sameBytesAndOrdinalsThroughTheCsvReader(String extension) throws Exception {
    try (Workbook book = extension.equals("xls") ? new HSSFWorkbook() : new XSSFWorkbook()) {
      book.createSheet("Nascosto");
      var sheet = book.createSheet("Šola");
      book.setSheetHidden(0,true);
      sheet.createRow(0).createCell(0).setCellValue("  Città\n alta ");
      sheet.addMergedRegion(new CellRangeAddress(0,0,0,1));
      var header = sheet.createRow(1);
      header.createCell(0).setCellValue(" Codice\n via ");
      header.createCell(1).setCellValue("Codice via");
      header.createCell(2).setCellValue("Nome");
      header.createCell(3).setCellValue("Data");
      var first = sheet.createRow(2);
      number(first,0,23,"00000");
      first.createCell(1).setCellValue(23);
      first.createCell(2).setCellValue("Čebela, \"Ž\"; è\nqui");
      number(first,3,45292,"yyyy-mm-dd");
      sheet.createRow(3).createCell(2).setCellValue("  ");
      var partial = sheet.createRow(6);
      partial.setZeroHeight(true);
      partial.createCell(2).setCellValue("Šola");
      partial.createCell(3).setCellFormula("3+4");
      partial.getCell(3).setCellValue(19);
      var original = bytes(book);
      var preview = reader.preview(original,extension,null,null);
      assertThat(preview.sheets().getFirst().hidden()).isTrue();
      assertThat(preview.sheetIndex()).isEqualTo(1);
      assertThat(preview.headerRow()).isEqualTo(2);
      assertThat(preview.warnings()).contains("HIDDEN_ROWS","CACHED_FORMULAS","DUPLICATE_NAMES","PADDED_NUMBERS");
      var table = reader.confirm(original,extension,preview.choice());
      assertThat(table.origin().sheetRows()).containsExactly(3,7);
      assertThat(table.origin().originalHash()).isEqualTo(RowCsv.digest(original));
      assertThat(table.origin().tableHash()).isEqualTo(RowCsv.digest(table.csv()));
      assertThat(table.origin().groups().getFirst().range()).isEqualTo("A1:B1");
      assertThat(table.origin().columns().getFirst().raw()).isEqualTo(" Codice\n via ");
      byte[] expected = ("Città alta / Codice via,Città alta / Codice via (2),Nome,Data\r\n"
          +"00023,23,\"Čebela, \"\"Ž\"\"; è\nqui\",2024-01-01\r\n,,Šola,19\r\n").getBytes(UTF_8);
      // Commons CSV quotes an empty first field. The independent reference leaves it unquoted.
      assertThat(new String(table.csv(),UTF_8)).isEqualTo(new String(expected,UTF_8).replace("\r\n,,","\r\n\"\",,"));
      var adapter = new CsvFormatAdapter();
      assertThat(adapter.profile(table.csv(),true)).isEqualTo(adapter.profile(expected,true));
    }
  }
}
