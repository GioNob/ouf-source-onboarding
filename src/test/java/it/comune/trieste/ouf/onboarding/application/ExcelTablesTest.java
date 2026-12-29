package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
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
  @Test void titleAboveTwoNumericColumnsAndOneRecord() throws Exception {
    try (var book=new HSSFWorkbook()) {
      var sheet=book.createSheet();
      line(sheet,"Riepilogo");
      line(sheet,"Minimo","Massimo");
      line(sheet,1,20);
      var p=reader.preview(bytes(book),"xls",null,null);
      assertThat(p.headerRow()).isEqualTo(2);
      assertThat(p.warnings()).contains("UNCERTAIN_HEADER");
    }
  }

  @Test void yearsAboveNumericValuesAndEmptyColumn() throws Exception {
    try (var book=new XSSFWorkbook()) {
      var sheet=book.createSheet();
      line(sheet,2023,2024,2025);
      for (int i=10;i<=15;i++) line(sheet,i,"",i+2);
      var p=reader.preview(bytes(book),"xlsx",null,null);
      assertThat(p.headerRow()).isEqualTo(1);
      assertThat(p.columns()).extracting(ExcelTables.Column::name).containsExactly("2023","2024","2025");
    }
  }

  @Test void similarTextRowsSuggestFirstWithWarningAndCanBeConfirmed() throws Exception {
    try (var book=new XSSFWorkbook()) {
      var sheet=book.createSheet();
      line(sheet,"Nome","Zona");
      line(sheet,"Anna","Nord");
      line(sheet,"Luca","Ovest");
      byte[] file=bytes(book);
      var p=reader.preview(file,"xlsx",null,null);
      assertThat(p.headerRow()).isEqualTo(1);
      assertThat(p.warnings()).contains("UNCERTAIN_HEADER");
      assertThat(reader.confirm(file,"xlsx",p.choice()).origin().sheetRows()).containsExactly(2,3);
    }
  }

  private static void line(Sheet sheet, Object... values) {
    Row row = sheet.createRow(sheet.getPhysicalNumberOfRows());
    for (int i=0;i<values.length;i++) {
      if (values[i] instanceof Integer n) row.createCell(i).setCellValue(n);
      else row.createCell(i).setCellValue((String)values[i]);
    }
  }

  @Test void textAddressesKeepTheirHeaderEvenWhenTooLargeToConfirm() throws Exception {
    try (var book=new XSSFWorkbook()) {
      var sheet=book.createSheet();
      line(sheet,"CODICE STRADA","TIPO","NOME","CIVICO","BARRATO","RIONE","CIRCOSCRIZIONE");
      for (int i=1;i<=31382;i++) {
        line(sheet,"70","VIA","MARIO BIANCHI",String.valueOf(i),i%100==0?"A":"","07","5");
        if (i==12 || i==31382) {
          byte[] file=bytes(book);
          var preview=reader.preview(file,"xlsx",null,null);
          if (i==12) {
            assertThat(preview.choice()).isNotNull();
            assertThat(preview.warnings()).doesNotContain("UNCERTAIN_HEADER");
          } else {
            assertThat(preview.rejection()).isEqualTo("SHEET_LIMIT");
            assertThat(preview.choice()).isNull();
            assertThat(preview.detail()).contains("31.382 righe","10.000","Dividilo");
            assertThatThrownBy(() -> CsvLimits.DEFAULT.check(31382,7)).hasMessage(preview.detail());
            assertThatThrownBy(() -> reader.confirm(file,"xlsx",preview.choice())).hasMessage(preview.detail());
            var inspector=new ManagedFileContentInspector(new MockEnvironment()
                .withProperty(CsvChainRows.OWN,"31382"));
            var raised=inspector.excel();
            var allowed=raised.preview(file,"xlsx",null,null);
            assertThat(allowed.limits().rows()).isEqualTo(31382);
            assertThat(allowed.choice()).isNotNull();
            long start=System.nanoTime();
            var table=raised.confirm(file,"xlsx",allowed.choice());
            byte[] csv=table.csv();
            System.out.printf("Excel confirm 31382 x 7: %d ms, %d CSV bytes%n",(System.nanoTime()-start)/1_000_000,csv.length);
            assertThat(table.origin().sheetRows()).hasSize(31382).startsWith(2).endsWith(31383);
            assertThat(table.origin().issues()).isEmpty();
            inspector.verify(inspector.requireFormat(ManagedFileContentInspector.CSV),csv);
            try (var parser=org.apache.commons.csv.CSVFormat.RFC4180.parse(new StringReader(new String(csv,UTF_8)))) {
              int ordinal=0;
              for (var record:parser) {
                assertThat(record.size()).isEqualTo(7);
                if (ordinal>0) assertThat(record.get(3)).isEqualTo(String.valueOf(ordinal));
                ordinal++;
              }
              assertThat(ordinal).isEqualTo(31383);
            }
          }
          assertThat(preview.headerRow()).isEqualTo(1);
        }
      }
    }
  }

  @Test void trailingEmptyRowsAndSemicolons() throws Exception {
    try (var book=new XSSFWorkbook()) {
      var sheet=book.createSheet();
      line(sheet,"Codice","Valori");
      line(sheet,1,"A; B;;C;");
      line(sheet,2,"D;E;F");
      line(sheet,""," ");
      line(sheet);
      var file=bytes(book);
      var exact=new ManagedFileContentInspector(new MockEnvironment().withProperty(CsvChainRows.OWN,"2")).excel();
      var table=exact.confirm(file,"xlsx",exact.preview(file,"xlsx",null,null).choice());
      assertThat(table.origin().sheetRows()).containsExactly(2,3);
      assertThat(new String(table.csv(),UTF_8)).isEqualTo("Codice,Valori\r\n1,A; B;;C;\r\n2,D;E;F\r\n");
    }
  }

  @Test void refusalsTakePrecedenceOverFingerprintMismatch() throws Exception {
    try (var book=new HSSFWorkbook()) {
      var sheet=book.createSheet();
      line(sheet,"Codice","Valori");
      line(sheet,1,"A;B");
      line(sheet,2,"C;D");
      var file=bytes(book);
      var choice=reader.preview(file,"xls",0,1).choice();
      var cells=new ManagedFileContentInspector(new MockEnvironment()
          .withProperty("ouf.onboarding.row-model.csv-max-cells","3")).excel();
      var rejected=cells.preview(file,"xls",0,1);
      assertThat(rejected.detail()).contains("4 celle","massimo 3");
      assertThatThrownBy(()->cells.confirm(file,"xls",choice)).hasMessage(rejected.detail());
      var bytes=new ManagedFileContentInspector(new MockEnvironment()
          .withProperty("ouf.onboarding.files.csv.max-bytes","8")).excel();
      assertThatThrownBy(()->bytes.confirm(file,"xls",choice)).hasMessageContaining("CSV generato");
      assertThatThrownBy(()->reader.confirm(file,"xls",new ExcelTables.Choice(0,3,choice.fingerprint())))
          .hasMessageContaining("Non ci sono righe");
      assertThatThrownBy(()->reader.confirm(file,"xls",new ExcelTables.Choice(1,1,choice.fingerprint())))
          .hasMessageContaining("non è disponibile");
      assertThatThrownBy(()->reader.confirm(file,"xls",null)).hasMessageContaining("Manca la scelta");
      assertThatThrownBy(()->ExcelTables.Choice.parse("bad")).hasMessageContaining("non è valida");
    }
  }

  @Test void regularDataWithoutLabelsNeedsManualSelection() throws Exception {
    try (var book=new XSSFWorkbook()) {
      var sheet=book.createSheet();
      for (int i=1;i<=12;i++) line(sheet,String.valueOf(i),"VIA","07");
      var preview=reader.preview(bytes(book),"xlsx",null,null);
      assertThat(preview.headerRow()).isNull();
      assertThat(preview.lines()).hasSize(12);
      assertThat(preview.choice()).isNull();
    }
  }

  @Test void ordinaryProfileOfDerivedCsvSkipsOnlyTheDamagedRow() {
    byte[] bytes="id\r\n\"\",!EXCEL_ERROR\r\nok\r\n".getBytes(UTF_8);
    var json=new com.fasterxml.jackson.databind.ObjectMapper();
    var db=mock(org.springframework.jdbc.core.simple.JdbcClient.class,RETURNS_DEEP_STUBS);
    var tx=mock(org.springframework.transaction.support.TransactionTemplate.class);
    var id=UUID.randomUUID();
    when(db.sql(contains("excel_table")).param("a",id).query(Boolean.class).single()).thenReturn(true);
    var profiler=spy(new ManagedFileProfiler());
    var files=spy(new ManagedFileService(db,json,new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json),
        profiler,tx,null,null,null,null,null,null));
    doReturn(Map.of("size_bytes",bytes.length,"content_hash",ExcelTables.digest(bytes),"media_type","text/csv")).when(files).asset(id);
    files.profile(id,bytes,"sample");
    verify(profiler).csvV2(bytes,null);
    assertThat(profiler.csvV2(bytes).sample()).hasSize(1);
  }
  private final ExcelTables reader = new ManagedFileContentInspector(
      new MockEnvironment().withProperty("ouf.onboarding.source-time-zone","Europe/Rome")
          .withProperty("ouf.onboarding.row-model.csv-reader-proofs-v1","true")).excel();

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
          .isInstanceOf(DomainFailure.class).hasMessageContaining("sono cambiati");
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
      assertThat(table.origin().issues()).extracting(ExcelTables.Issue::row).containsExactly(2,3);
      assertThat(table.origin().columns().getLast().name()).isEqualTo("Colonna B");
      assertThat(table.origin().sheetRows()).containsExactly(2,3,4,6,7);
      var text = CsvFormatAdapter.decode(table.csv());
      try (var parser = CsvFormatAdapter.format(",",'"').parse(new StringReader(text))) {
        var records = parser.getRecords();
        assertThat(records).hasSize(5);
        assertThat(records.get(2).get(1)).isEqualTo("fuori");
        for (int i=0;i<2;i++) {
          assertThat(RowCsv.empty(records.get(i),2,text)).isFalse();
          assertThat(RowCsvRows.unreadable(records.get(i),parser.getHeaderNames())).isEqualTo(RowCsvRows.Code.COLUMN_COUNT);
        }
        assertThat(records.get(3).get(0)).isEqualTo("1904-01-02");
        assertThat(records.get(4).get(0)).isEqualTo("1904-01-03T00:00:00+01:00");
      }
    }
  }

  @ParameterizedTest @ValueSource(strings={"xls","xlsx"})
  void readableDespiteSheetAndWorkbookEditProtection(String extension) throws Exception {
    try (Workbook book = extension.equals("xls") ? new HSSFWorkbook() : new XSSFWorkbook()) {
      var sheet = book.createSheet();
      sheet.createRow(0).createCell(0).setCellValue("id");
      sheet.createRow(1).createCell(0).setCellValue("001");
      sheet.protectSheet("fixture");
      if (book instanceof XSSFWorkbook xml) xml.lockStructure();
      else ((HSSFWorkbook) book).writeProtectWorkbook("fixture","test");
      assertThat(csv(book,extension)).isEqualTo("id\r\n001\r\n");
    }
  }

  private String csv(Workbook book,String ext) throws IOException {
    var file = bytes(book);
    return new String(reader.confirm(file,ext,reader.preview(file,ext,0,1).choice()).csv(),UTF_8);
  }

  @Test void exactXmlNumbersAndFormulaCaches() throws Exception {
    try (var book = new XSSFWorkbook()) {
      var sheet = book.createSheet();
      sheet.createRow(0).createCell(0).setCellValue("id");
      var n = sheet.createRow(1).createCell(0);
      n.setCellValue(1);
      n.getCTCell().setV("9007199254740993");
      var f = sheet.createRow(2).createCell(0);
      f.setCellFormula("1/3");
      f.getCTCell().setV("0.333333333333333333333");
      assertThat(csv(book,"xlsx")).isEqualTo("id\r\n9007199254740993\r\n0.333333333333333333333\r\n");
    }
  }

  @ParameterizedTest @ValueSource(strings={"xls","xlsx"})
  void numericFormatsAndText(String extension) throws Exception {
    try (Workbook book = extension.equals("xls") ? new HSSFWorkbook() : new XSSFWorkbook()) {
      var s = book.createSheet();
      s.createRow(0).createCell(0).setCellValue("valore");
      number(s.createRow(1),0,23,"[Blue]00000");
      number(s.createRow(2),0,0,"0.00%").setCellValue(0.125);
      number(s.createRow(3),0,0,"\"€\" #,##0.00").setCellValue(12.345);
      number(s.createRow(4),0,12345,"0.00E+00");
      s.createRow(5).createCell(0).setCellValue("  0012\n03  ");
      var f = s.createRow(6).createCell(0);
      f.setCellFormula("0.1+0.2");
      f.setCellValue(0.1+0.2);
      s.createRow(7).createCell(0).setCellValue(0.1+0.2);
      assertThat(csv(book,extension)).isEqualTo("valore\r\n00023\r\n0.125\r\n12.345\r\n12345\r\n\"  0012\n03  \"\r\n0.3\r\n0.30000000000000004\r\n");
    }
  }

  @Test void gapOverlapAndInvalidDateAreLocal() throws Exception {
    try (var book = new XSSFWorkbook()) {
      var s = book.createSheet();
      s.createRow(0).createCell(0).setCellValue("Ora");
      for (var date : List.of("2026-03-29T02:30","2026-10-25T02:30","2026-10-25T03:30"))
        number(s.createRow(s.getLastRowNum()+1),0,1,"yyyy-mm-dd hh:mm").setCellValue(java.time.LocalDateTime.parse(date));
      number(s.createRow(4),0,-1,"yyyy-mm-dd");
      var file=bytes(book);
      var table=reader.confirm(file,"xlsx",reader.preview(file,"xlsx",0,1).choice());
      assertThat(table.origin().issues()).extracting(ExcelTables.Issue::code)
          .containsExactly("XLSX_TIME_GAP","XLSX_TIME_AMBIGUOUS","XLSX_DATE_OUT_OF_RANGE");
      assertThat(new String(table.csv(),UTF_8)).contains("2026-10-25T03:30:00+01:00");
    }
  }

  @Test void lateHeaderWithNeighboursAndHiddenFilteredValues() throws Exception {
    try (var book = new XSSFWorkbook()) {
      var s = book.createSheet();
      for (int i=0;i<30;i++) s.createRow(i).createCell(0).setCellValue("r"+(i+1));
      s.setColumnHidden(0,true);
      s.setAutoFilter(CellRangeAddress.valueOf("A23:A30"));
      s.getRow(23).setZeroHeight(true);
      var file=bytes(book);
      var p=reader.preview(file,"xlsx",0,23);
      assertThat(p.lines()).extracting(ExcelTables.Line::row).containsSequence(22,23,24);
      assertThat(p.warnings()).contains("HIDDEN_COLUMNS","FILTERS","HIDDEN_ROWS");
      assertThat(reader.confirm(file,"xlsx",p.choice()).origin().sheetRows()).containsExactly(24,25,26,27,28,29,30);
    }
  }

  @Test void typedReaderCeilingAlreadyInPreview() throws Exception {
    try (var book = new XSSFWorkbook()) {
      var s = book.createSheet();
      var h=s.createRow(0);
      for (int i=0;i<513;i++) h.createCell(i).setCellValue("c"+i);
      s.createRow(1).createCell(0).setCellValue("ok");
      var file=bytes(book);
      var typed=reader.preview(file,"xlsx",0,1);
      assertThat(typed.rejection()).isEqualTo("SHEET_LIMIT");
      assertThat(typed.limits().columns()).isEqualTo(512);
      assertThat(typed.choice()).isNull();
      var ordinary=new ManagedFileContentInspector(new MockEnvironment()).excel().preview(file,"xlsx",0,1);
      assertThat(ordinary.limits().columns()).isEqualTo(1024);
      assertThat(ordinary.choice()).isNotNull();
      h.removeCell(h.getCell(512));
      assertThat(reader.preview(bytes(book),"xlsx",0,1).choice()).isNotNull();
    }
  }

  @Test void editedProvisionalNameIsBoundToThePreview() throws Exception {
    try (var book=new HSSFWorkbook(); var reserved=reader.reserve()) {
      var s=book.createSheet();
      s.createRow(0).createCell(0).setCellValue("id");
      s.createRow(1).createCell(1).setCellValue("001");
      var file=bytes(book);
      String edits=java.net.URLEncoder.encode("{\"2\":\"Città\"}",UTF_8);
      var edited=reserved.preview(file,"xls",0,1,edits);
      assertThat(edited.columns().getLast().name()).isEqualTo("Città");
      assertThatThrownBy(()->reserved.confirm(file,"xls",edited.choice(),null)).isInstanceOf(DomainFailure.class);
      assertThat(new String(reserved.confirm(file,"xls",edited.choice(),edits).csv(),UTF_8)).startsWith("id,Città\r\n");
    }
  }

  @Test void encryptedContainerStillRefused() throws Exception {
    try (var fs=new org.apache.poi.poifs.filesystem.POIFSFileSystem()) {
      fs.createDocument(new ByteArrayInputStream(new byte[8]),"EncryptedPackage");
      var out=new ByteArrayOutputStream();
      fs.writeFilesystem(out);
      assertThatThrownBy(()->reader.preview(out.toByteArray(),"xlsx",0,1))
          .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.code()).isEqualTo("ONB_EXCEL_PROTECTED"));
    }
  }

  @Test void longPaddedIdentifiersAndUnrepresentableNumbers() throws Exception {
    try (var book=new XSSFWorkbook()) {
      var s=book.createSheet();
      s.createRow(0).createCell(0).setCellValue("id");
      var first=(org.apache.poi.xssf.usermodel.XSSFCell)number(s.createRow(1),0,1,"[Blue]000000000000000000");
      first.getCTCell().setV("9007199254740993");
      var broken=s.createRow(2).createCell(0);
      broken.setCellValue(1);
      broken.getCTCell().setV("1E+2000000000");
      s.createRow(3).createCell(0).setCellValue(" 0007 ");
      var file=bytes(book);
      var p=reader.preview(file,"xlsx",0,1);
      assertThat(p.issues()).containsExactly(new ExcelTables.Issue(3,1,"XLSX_NUMBER_OUT_OF_RANGE"));
      assertThat(new String(reader.confirm(file,"xlsx",p.choice()).csv(),UTF_8))
          .contains("009007199254740993","!EXCEL_ERROR","\" 0007 \"");
    }
  }

  @Test void groupRowSuppliesNoteForAll61Rows() throws Exception {
    try (var book=new XSSFWorkbook()) {
      var s=book.createSheet();
      var top=s.createRow(0);
      top.createCell(0).setCellValue("Uno");
      top.createCell(3).setCellValue("Due");
      top.createCell(6).setCellValue("NOTE");
      s.addMergedRegion(CellRangeAddress.valueOf("A1:C1"));
      s.addMergedRegion(CellRangeAddress.valueOf("D1:F1"));
      var header=s.createRow(1);
      for (int i=0;i<6;i++) if (i!=2) header.createCell(i).setCellValue("c"+i);
      for (int i=0;i<61;i++) {
        var row=s.createRow(i+2);
        for (int j=0;j<7;j++) row.createCell(j).setCellValue("dato"+i);
      }
      var file=bytes(book);
      var p=reader.preview(file,"xlsx",0,2);
      assertThat(p.columns()).extracting(ExcelTables.Column::name)
          .containsExactly("Uno / c0","Uno / c1","Uno","Due / c3","Due / c4","Due / c5","NOTE");
      var table=reader.confirm(file,"xlsx",p.choice());
      assertThat(table.origin().sheetRows()).hasSize(61);
      assertThat(table.origin().issues()).isEmpty();
      assertThat(reader.preview(file,"xlsx",null,null).headerRow()).isEqualTo(2);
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
