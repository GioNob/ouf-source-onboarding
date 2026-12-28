package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.xlsx.ExcelWorker;
import it.comune.trieste.ouf.onboarding.application.xlsx.XlsxArchive;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.http.HttpStatus;

/** D-223. One read-only process per proposal. Only the exact confirmed proposal may reach staging. */
public final class ExcelTables {
  public static final String VERSION = "ouf.excel-table.v1";
  public static String digest(byte[] bytes) { return RowCsv.digest(bytes); }
  public static final String XLS = "application/vnd.ms-excel";
  public static final int MAX_METADATA = 3 << 20;
  public static final int MAX_CSV = 16 << 20;
  private static final Semaphore SLOT = new Semaphore(1);
  private static final ObjectMapper JSON = new ObjectMapper();
  private final ManagedFileContentInspector inspector;
  private final CsvLimits csv;

  public ExcelTables(ManagedFileContentInspector inspector, CsvLimits csv) {
    this.inspector = inspector;
    this.csv = csv;
  }

  public record SheetInfo(int index, String name, boolean hidden, boolean selectable) {}
  public record Line(int row, List<String> cells) {}
  public record Group(String range, String raw) {}
  public record Column(int column, String raw, String name) {}
  public record Issue(int row, int column, String code) {}
  public record Choice(int sheetIndex, int headerRow, String fingerprint) {
    public static Choice parse(String value) {
      if (value == null || !value.matches("[0-9]{1,2}:[1-9][0-9]{0,6}:sha256:[0-9a-f]{64}")) throw Failure.CHOICE.error();
      var fields = value.split(":",3);
      return new Choice(Integer.parseInt(fields[0]),Integer.parseInt(fields[1]),fields[2]);
    }
  }
  public record Preview(List<SheetInfo> sheets, int sheetIndex, Integer headerRow, List<Line> lines,
                        List<Column> columns, List<String> warnings, String rejection, Choice choice) {}
  public record Origin(String reader, String originalHash, String format, int sheetIndex, String sheet,
                       int headerRow, String calendar, String timeZone, List<Group> groups, List<Column> columns,
                       List<Integer> sheetRows, List<Issue> issues, List<String> warnings, String tableHash) {
    public Origin {
      groups = List.copyOf(groups);
      columns = List.copyOf(columns);
      sheetRows = List.copyOf(sheetRows);
      issues = List.copyOf(issues);
      warnings = List.copyOf(warnings);
    }
  }
  public record Table(Origin origin, byte[] csv) {
    public Table { csv = csv.clone(); }
    @Override public byte[] csv() { return csv.clone(); }
  }

  public record Request(String format, Integer sheet, Integer header, String zone,
                        XlsxArchive.Limits limits, CsvLimits csv) {}
  public record Result(List<SheetInfo> sheets, int sheetIndex, Integer headerRow, List<Line> lines,
                       String rejection, Origin origin) {}
  private record Read(Preview preview, Table table) {}

  public Preview preview(byte[] bytes, String format, Integer sheet, Integer header) {
    return read(bytes,format,sheet,header).preview();
  }

  public Table confirm(byte[] bytes, String format, Choice choice) {
    if (choice == null) throw Failure.CHOICE.error();
    var read = read(bytes,format,choice.sheetIndex(),choice.headerRow());
    if (!choice.equals(read.preview().choice())) throw Failure.CHOICE.error();
    return read.table();
  }

  private Read read(byte[] bytes, String format, Integer sheet, Integer header) {
    if (!Set.of("xls","xlsx").contains(format) || bytes.length == 0) throw Failure.INVALID.error();
    if (bytes.length > ManagedFileContentInspector.MAX_BYTES) throw Failure.LIMIT.error();
    var zone = inspector.sourceTimeZone();
    var request = new Request(format,sheet,header,zone == null ? null : zone.getId(),inspector.xlsxLimits(),csv);
    if (!SLOT.tryAcquire()) throw new DomainFailure(HttpStatus.TOO_MANY_REQUESTS,"ONB_EXCEL_BUSY",
        "È già in corso la lettura di un foglio. Attendi che finisca.");
    try {
      return run(request,bytes,30_000);
    } finally { SLOT.release(); }
  }

  public enum Failure {
    INVALID("Il file Excel è danneggiato o il formato non corrisponde."),
    PROTECTED("Il file Excel è protetto. Carica una copia senza password o protezioni."),
    ACTIVE("Il file contiene macro, collegamenti esterni o oggetti non ammessi."),
    LIMIT("Il foglio supera i limiti di lettura. Dividilo in fogli più piccoli."),
    CHOICE("Il foglio o le regole sono cambiati. Controlla di nuovo l’anteprima."),
    STOPPED("La lettura del file Excel si è interrotta. Il file non è stato caricato.");
    private final String message;
    Failure(String message) { this.message = message; }
    public DomainFailure error() {
      return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_EXCEL_"+name(),message);
    }
  }

  // The timer covers both pipes. In particular a child stuck before reading stdin cannot block the caller.
  static Read run(Request request, byte[] bytes, long timeoutMillis) {
    var worker = ExcelWorker.class;
    var args = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),
        "-Xmx320m","-XX:MaxDirectMemorySize=32m","-XX:MaxMetaspaceSize=96m","-XX:ActiveProcessorCount=2",
        "-XX:+ExitOnOutOfMemoryError","-XX:-UsePerfData","-XX:+DisableAttachMechanism","-Djava.awt.headless=true",
        "-Djava.security.manager=allow","-Djavax.xml.accessExternalDTD=","-Djavax.xml.accessExternalSchema=",
        "-cp",System.getProperty("java.class.path")));
    if (worker.getResource("ExcelWorker.class").toString().contains("BOOT-INF/")) {
      args.add("-Dloader.main="+worker.getName());
      args.add("org.springframework.boot.loader.launch.PropertiesLauncher");
    } else args.add(worker.getName());
    var builder = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
    builder.environment().clear();
    Process child = null;
    try {
      child = builder.start();
      Process process = child;
      var response = new FutureTask<>(() -> exchange(process,request,bytes));
      Thread.startVirtualThread(response);
      return response.get(timeoutMillis,TimeUnit.MILLISECONDS);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw Failure.STOPPED.error();
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof DomainFailure known) throw known;
      throw Failure.STOPPED.error();
    } catch (IOException | TimeoutException stopped) {
      throw Failure.STOPPED.error();
    } finally {
      if (child != null && child.isAlive()) child.destroyForcibly();
    }
  }

  private static Read exchange(Process child, Request request, byte[] original) throws Exception {
    try (var out = new DataOutputStream(child.getOutputStream())) {
      out.writeUTF(JSON.writeValueAsString(request));
      out.write(original);
    }
    try (var in = new DataInputStream(child.getInputStream())) {
      String status = in.readUTF();
      if (!"OK".equals(status)) throw Failure.valueOf(status).error();
      byte[] metadata = frame(in,MAX_METADATA);
      var result = JSON.readValue(metadata,Result.class);
      byte[] csv = frame(in,Math.min(MAX_CSV,request.csv().maxBytes()));
      if (in.read() != -1 || child.waitFor() != 0) throw Failure.STOPPED.error();
      var origin = result.origin();
      Choice choice = null;
      if (origin != null) {
        if (!VERSION.equals(origin.reader()) || !RowCsv.digest(original).equals(origin.originalHash())
            || !RowCsv.digest(csv).equals(origin.tableHash())) throw Failure.STOPPED.error();
        RowCsv.header(origin.columns().stream().map(Column::name).toList());
        request.csv().check(origin.sheetRows().size(),origin.columns().size());
        choice = new Choice(origin.sheetIndex(),origin.headerRow(),RowCsv.digest(JSON.writeValueAsBytes(origin)));
      }
      var preview = new Preview(result.sheets(),result.sheetIndex(),result.headerRow(),result.lines(),
          origin == null ? List.of() : origin.columns(),origin == null ? List.of() : origin.warnings(),result.rejection(),choice);
      return new Read(preview,origin == null ? null : new Table(origin,csv));
    }
  }

  private static byte[] frame(DataInputStream in, int max) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > max) throw Failure.LIMIT.error();
    byte[] data = new byte[length];
    in.readFully(data);
    return data;
  }
}
