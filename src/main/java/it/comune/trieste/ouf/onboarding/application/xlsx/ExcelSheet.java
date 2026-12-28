package it.comune.trieste.ouf.onboarding.application.xlsx;

import it.comune.trieste.ouf.onboarding.application.ExcelTables;
import it.comune.trieste.ouf.onboarding.application.ExcelTables.*;
import java.io.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Pattern;
import org.apache.commons.csv.*;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;

/** Runs in ExcelWorker only. All displayed coordinates are one-based except the physical sheet index. */
final class ExcelSheet {
  private static final Pattern SPACE = Pattern.compile("\\p{IsWhite_Space}+");
  private static final Pattern TOTAL = Pattern.compile("(?iu)^(?:sub)?total[ei]?\\b.*");
  static final int MAX_TEXT = 8 << 20;
  static final int MAX_CELLS = 500_000;
  private final Request request;
  private final Workbook book;
  private final ZoneId zone;
  private final boolean epoch;
  private final Set<String> warnings = new LinkedHashSet<>();
  private final List<Issue> issues = new ArrayList<>();
  private final List<Line> lines = new ArrayList<>();
  private final List<Group> groups = new ArrayList<>();
  private final List<Integer> rows = new ArrayList<>();
  private final ByteArrayOutputStream output = new ByteArrayOutputStream();
  private final DataFormatter formatter = new DataFormatter(Locale.ROOT);
  private int text;

  ExcelSheet(Request request, Workbook book) {
    this.request = request;
    this.book = book;
    zone = request.zone() == null ? null : ZoneId.of(request.zone());
    epoch = book instanceof XSSFWorkbook xml ? xml.isDate1904() : ((HSSFWorkbook) book).getInternalWorkbook().isUsing1904DateWindowing();
  }

  byte[] bytes() { return output.toByteArray(); }

  Result read(byte[] original) throws IOException {
    if (book.getNumberOfSheets() > request.limits().maxSheets()) throw Failure.LIMIT.error();
    var sheets = new ArrayList<SheetInfo>();
    int index = request.sheet() == null ? -1 : request.sheet();
    for (int i = 0; i < book.getNumberOfSheets(); i++) {
      var sheet = book.getSheetAt(i);
      boolean selectable = !(sheet instanceof XSSFChartSheet);
      boolean hidden = book.isSheetHidden(i) || book.isSheetVeryHidden(i);
      if (request.sheet() == null && index < 0 && !hidden && selectable) index = i;
      sheets.add(new SheetInfo(i,sheet.getSheetName(),hidden,selectable));
    }
    if (index < 0 && request.sheet() == null) return new Result(sheets,-1,null,lines,"NO_VISIBLE_SHEET",null);
    if (index < 0 || index >= sheets.size() || !sheets.get(index).selectable()) throw Failure.CHOICE.error();
    try {
      return derive(original,sheets,index);
    } catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure failure) {
      if (!"ONB_EXCEL_LIMIT".equals(failure.code())) throw failure;
      output.reset();
      return new Result(sheets,index,request.header(),lines,"SHEET_LIMIT",null);
    }
  }

  private Result derive(byte[] original, List<SheetInfo> sheets, int index) throws IOException {
    Sheet sheet = book.getSheetAt(index);
    if (sheets.get(index).hidden()) warnings.add("HIDDEN_SHEET");
    if (sheet instanceof XSSFSheet xml && (xml.getCTWorksheet().isSetAutoFilter() ||
        xml.getTables().stream().anyMatch(t -> t.getCTTable().isSetAutoFilter())) ||
        book.getAllNames().stream().anyMatch(n -> n.getSheetIndex()==index && n.getNameName().endsWith("FilterDatabase"))) warnings.add("FILTERS");
    if (sheet.getNumMergedRegions() > 4096) throw Failure.LIMIT.error();
    var ranges = sheet.getMergedRegions();
    var candidates = new ArrayList<Row>();
    int cells = 0, last = -1;
    for (Row row : sheet) {
      if ((cells += row.getPhysicalNumberOfCells()) > MAX_CELLS) throw Failure.LIMIT.error();
      if (row.getZeroHeight()) warnings.add("HIDDEN_ROWS");
      if (!present(row)) continue;
      last = row.getRowNum();
      candidates.add(row);
    }
    if (candidates.isEmpty()) return new Result(sheets,index,null,lines,"EMPTY_SHEET",null);
    int number = request.header() == null ? propose(candidates.subList(0,Math.min(12,candidates.size())),ranges) : request.header();
    if (number < 1 || number > book.getSpreadsheetVersion().getMaxRows()) throw Failure.CHOICE.error();
    Row header = sheet.getRow(number-1);
    int position=0;
    while (position<candidates.size() && candidates.get(position).getRowNum()<number-1) position++;
    int start=Math.max(0,Math.min(position-5,candidates.size()-12));
    for (Row row:candidates.subList(start,Math.min(start+12,candidates.size()))) {
      var values=new ArrayList<String>();
      for (int c=0;c<Math.min(row.getLastCellNum(),24);c++) values.add(shorten(value(row.getCell(c),false),160));
      lines.add(new Line(row.getRowNum()+1,values));
    }
    int width = header == null ? 0 : width(header);
    if (width < 1) return new Result(sheets,index,number,lines,"INVALID_HEADER",null);
    for (int i=position+1;i<candidates.size();i++) width=Math.max(width,width(candidates.get(i)));
    if (width > request.columns()) throw Failure.LIMIT.error();
    for (int column:request.names().keySet()) if (column>width) throw Failure.CHOICE.error();
    for (int i=0;i<width;i++) if (sheet.isColumnHidden(i)) warnings.add("HIDDEN_COLUMNS");
    var prefixes = new StringBuilder[width];
    Arrays.setAll(prefixes,i -> new StringBuilder());
    ranges.sort(Comparator.comparingInt(CellRangeAddress::getFirstRow).thenComparingInt(CellRangeAddress::getFirstColumn));
    for (var range : ranges) {
      if (range.getFirstColumn() >= width || range.getFirstRow() > last) continue;
      if (range.getLastRow() >= number-1) return new Result(sheets,index,number,lines,"MERGED_CELLS",null);
      var top = sheet.getRow(range.getFirstRow());
      if (top == null) continue;
      String raw = value(top.getCell(range.getFirstColumn()),false);
      String group = normalize(raw);
      if (group.isEmpty()) continue;
      groups.add(new Group(range.formatAsString(),raw));
      for (int i = range.getFirstColumn(); i <= Math.min(range.getLastColumn(),width-1); i++)
        if (prefixes[i].length() < 256) prefixes[i].append(shorten(group,256)).append(" / ");
    }
    var columns = columns(header,prefixes);
    write(sheet,columns,number);
    if (rows.isEmpty()) return new Result(sheets,index,number,lines,"NO_DATA",null);
    var origin = new Origin(ExcelTables.VERSION,ExcelTables.digest(original),request.format(),index,sheet.getSheetName(),
        number,epoch ? "1904" : "1900",request.zone(),groups,columns,rows,issues,List.copyOf(warnings),ExcelTables.digest(bytes()));
    return new Result(sheets,index,number,lines,null,origin);
  }

  private static boolean present(Row row) { return width(row) > 0; }

  private static int width(Row row) {
    int width = 0;
    for (var cell : row) {
      if (cell.getCellType() == CellType.BLANK) continue;
      if (cell.getCellType() == CellType.STRING && normalize(cell.getStringCellValue()).isEmpty()) continue;
      width = cell.getColumnIndex()+1;
    }
    return width;
  }

  /** Prefer an unmerged, full row of labels followed by a run of rows that fit it. Ties go to the earliest. */
  private static int propose(List<Row> sample, List<CellRangeAddress> ranges) {
    int best = Integer.MIN_VALUE, proposal = sample.getFirst().getRowNum()+1;
    for (int i = 0; i < sample.size(); i++) {
      Row row = sample.get(i);
      int width = width(row), labels = 0;
      for (var cell : row) if (cell.getCellType() == CellType.STRING && !normalize(cell.getStringCellValue()).isEmpty()) labels++;
      int score = 20*labels/width + Math.min(labels,8);
      if (ranges.stream().anyMatch(r -> r.getFirstColumn() < width && r.getFirstRow() <= row.getRowNum()
          && r.getLastRow() >= row.getRowNum())) score -= 50;
      // The unmerged row just under a group can have gaps and a narrower last label.
      if (ranges.stream().anyMatch(r -> r.getLastRow()==row.getRowNum()-1 && r.getFirstColumn()<width))
        score+=40;
      for (int j = i+1; j < Math.min(sample.size(),i+5); j++) score += width(sample.get(j)) <= width ? 3 : -4;
      if (score > best) { best = score; proposal = row.getRowNum()+1; }
    }
    return proposal;
  }

  private List<Column> columns(Row header, StringBuilder[] prefixes) {
    var names = new HashSet<String>();
    var columns = new ArrayList<Column>();
    var above=header.getRowNum()==0 ? null : header.getSheet().getRow(header.getRowNum()-1);
    for (int i = 0; i < prefixes.length; i++) {
      String raw = value(header.getCell(i),false);
      String label = normalize(raw);
      String base=prefixes[i]+label;
      if (request.names().containsKey(i+1)) {
        if (!label.isEmpty()) throw Failure.CHOICE.error();
        base=normalize(request.names().get(i+1));
        if (base.isEmpty()) throw Failure.CHOICE.error();
      } else if (label.isEmpty() && !prefixes[i].isEmpty()) {
        base=prefixes[i].substring(0,prefixes[i].length()-3);
        warnings.add("INHERITED_NAMES");
      } else if (label.isEmpty() && above!=null) {
        base=normalize(value(above.getCell(i),false));
        if (!base.isEmpty()) warnings.add("INHERITED_NAMES");
      }
      if (base.isEmpty()) {
        warnings.add("MISSING_NAMES");
        base = "Colonna " + org.apache.poi.ss.util.CellReference.convertNumToColString(i);
      }
      if (base.length() > 256) warnings.add("SHORTENED_NAMES");
      String name = shorten(base,256);
      for (int n = 2; !names.add(name); n++) {
        warnings.add("DUPLICATE_NAMES");
        String suffix = " ("+n+")";
        name = shorten(base,256-suffix.length())+suffix;
      }
      columns.add(new Column(i+1,raw,name));
    }
    return columns;
  }

  private void write(Sheet sheet, List<Column> columns, int header) throws IOException {
    int width = columns.size();
    var limits=request.bounds();
    try (var printer = new CSVPrinter(new OutputStreamWriter(output,StandardCharsets.UTF_8),CSVFormat.RFC4180)) {
      var names = columns.stream().map(Column::name).toList();
      // CSV intake detects comma versus semicolon from the first logical record alone.
      if (names.stream().anyMatch(name -> name.contains(";"))) {
        var quoted = CSVFormat.RFC4180.builder().setQuoteMode(QuoteMode.ALL).get();
        var headerPrinter = new CSVPrinter(printer.getOut(),quoted);
        headerPrinter.printRecord(names);
      } else printer.printRecord(names);
      for (Row row : sheet) {
        if (row.getRowNum() < header) continue;
        var values = new ArrayList<>(Collections.nCopies(width,""));
        int before = issues.size();
        boolean any = false;
        for (Cell cell : row) {
          String value = value(cell,true);
          if (!normalize(value).isEmpty()) {
            any = true;
            if (TOTAL.matcher(normalize(value)).matches()) warnings.add("TOTALS");
            if (cell.getColumnIndex() >= width) { issue(cell,"OUTSIDE_HEADER"); continue; }
          }
          if (cell.getColumnIndex() < width) values.set(cell.getColumnIndex(),value);
        }
        // A nonempty overflow field takes the existing CSV COLUMN_COUNT quarantine path.
        // Never turn a faulty value into an apparently valid missing value.
        if (issues.size() != before) values.add("!EXCEL_ERROR");
        else if (!any) continue;
        rows.add(row.getRowNum()+1);
        if (rows.size() > limits.rows() || (long)rows.size()*width > limits.cells()) throw Failure.LIMIT.error();
        printer.printRecord(values);
        printer.flush();
        if (output.size() > limits.bytes()) throw Failure.LIMIT.error();
      }
    }
    if (!issues.isEmpty()) warnings.add("QUARANTINE");
  }

  private String value(Cell cell, boolean data) {
    if (cell == null) return "";
    if (cell.getCellType() == CellType.FORMULA) warnings.add("CACHED_FORMULAS");
    String result;
    try {
      if (data && cell.getCellStyle().getFillPattern() != FillPatternType.NO_FILL) warnings.add("COLORS");
      var lexical = XlsxUnitReader.lexical(cell,epoch,zone,true);
      result = lexical.text();
      if (lexical.type() == XlsxUnitReader.NativeType.NUMERIC) {
        result = numeric(cell,result);
      }
      if (result.indexOf('\0') >= 0 || result.length()>32767) throw new IllegalArgumentException();
    } catch (XlsxUnitReader.Rejected invalid) {
      if (data) issue(cell,invalid.reason.code());
      return "";
    } catch (IllegalArgumentException | IllegalStateException | IndexOutOfBoundsException | ArithmeticException invalid) {
      if (data) issue(cell,"CELL_ERROR");
      return "";
    }
    if ((text += result.length()) > MAX_TEXT) throw Failure.LIMIT.error();
    return result;
  }

  // Only a cached calculation in shortest double notation may lose a one-ULP tail.
  // Never round a literal, an integer, or an XML decimal carrying additional precision.
  private String numeric(Cell cell,String exact) {
    var n=new BigDecimal(exact);
    if (cell.getCellType()==CellType.FORMULA && n.scale()>0 && n.precision()>15) {
      double d=n.doubleValue();
      if (Double.isFinite(d) && BigDecimal.valueOf(d).compareTo(n)==0) {
        var shortValue=n.round(new MathContext(15,RoundingMode.HALF_UP)).stripTrailingZeros();
        if (n.subtract(shortValue).abs().compareTo(BigDecimal.valueOf(Math.ulp(d)))<=0) {
          warnings.add("FORMULA_PRECISION");
          exact=shortValue.toPlainString();
          n=shortValue;
        }
      }
    }
    String format=cell.getCellStyle().getDataFormatString();
    if (format==null || !format.contains("00")) return exact;
    if (format.length()>256) throw new IllegalArgumentException();
    String[] sections=format.split(";",-1);
    String mask=sections[n.signum()<0 && sections.length>1 ? 1 : n.signum()==0 && sections.length>2 ? 2 : 0];
    mask=mask.replaceAll("(?i)\\[(?:black|blue|cyan|green|magenta|red|white|yellow|color\\s*\\d+|\\$-[a-f0-9]+)\\]","");
    // Decimal, currency, percent and scientific displays keep their unscaled numeric value.
    if (mask.matches("#*0{2,}")) {
      if (n.scale()>0) throw new IllegalArgumentException();
      int padding=mask.length()-mask.indexOf('0')-n.abs().toPlainString().length();
      if (padding>0) {
        warnings.add("PADDED_NUMBERS");
        return (n.signum()<0?"-":"")+"0".repeat(padding)+n.abs().toPlainString();
      }
    } else if (mask.matches("(?:\"[^\"]*\"|[0#() /-]|\\\\.)*00(?:\"[^\"]*\"|[0#() /-]|\\\\.)*")) {
      // POI handles literal separators. Accept only if every digit survives the conversion.
      if (n.scale()>0) throw new IllegalArgumentException();
      var displayed=formatter.formatRawCellContents(n.doubleValue(),cell.getCellStyle().getDataFormat(),format);
      if (!new BigDecimal(displayed.replaceAll("[^0-9]","")).equals(n.abs()) || n.signum()<0 && !displayed.contains("-"))
        throw new IllegalArgumentException();
      warnings.add("PADDED_NUMBERS");
      return displayed;
    } else if (mask.split("[.Ee%]",2)[0].contains("00")) throw new IllegalArgumentException();
    return exact;
  }

  private void issue(Cell cell, String code) {
    if (issues.size() >= 10_000) throw Failure.LIMIT.error();
    issues.add(new Issue(cell.getRowIndex()+1,cell.getColumnIndex()+1,code));
  }

  private static String normalize(String value) { return SPACE.matcher(value).replaceAll(" ").strip(); }
  private static String shorten(String value, int max) {
    if (value.length() <= max) return value;
    return value.substring(0,Character.isHighSurrogate(value.charAt(max-1)) ? max-1 : max);
  }
}
