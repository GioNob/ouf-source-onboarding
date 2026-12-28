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
  private final int columns;

  public ExcelTables(ManagedFileContentInspector inspector, CsvLimits csv) {
    this.inspector = inspector;
    this.csv = csv;
    columns = Math.min(inspector.xlsxLimits().maxColumns(),inspector.csvColumns());
  }

  public record SheetInfo(int index, String name, boolean hidden, boolean selectable) {}
  public record Line(int row, List<String> cells) {}
  public record Group(String range, String raw) {}
  public record Column(int column, String raw, String name) {}
  public record Issue(int row, int column, String code) {}
  public record Choice(int sheetIndex, int headerRow, String fingerprint) {
    public static Choice parse(String value) {
      if (value == null) throw Failure.CHOICE.error();
      if (!value.matches("[0-9]{1,2}:[1-9][0-9]{0,6}:sha256:[0-9a-f]{64}")) throw Failure.BAD_CHOICE.error();
      var fields = value.split(":",3);
      return new Choice(Integer.parseInt(fields[0]),Integer.parseInt(fields[1]),fields[2]);
    }
  }
  public record Bounds(int columns,int rows,int cells,int bytes) {}
  public record Preview(List<SheetInfo> sheets, int sheetIndex, Integer headerRow, List<Line> lines,
                        List<Column> columns, List<String> warnings, String rejection, Choice choice,
                        Bounds limits,List<Issue> issues,String detail) {}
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
                        XlsxArchive.Limits limits, CsvLimits csv, int columns, Map<Integer,String> names) {
    public Request(String format,Integer sheet,Integer header,String zone,XlsxArchive.Limits limits,CsvLimits csv) {
      this(format,sheet,header,zone,limits,csv,limits.maxColumns(),Map.of());
    }
    public Bounds bounds() {
      // The native XLSX unit reader has its own row limit. This table goes through CSV intake.
      return new Bounds(columns,csv.maxRows(),csv.maxCells(),Math.min(MAX_CSV,csv.maxBytes()));
    }
  }
  public record Result(List<SheetInfo> sheets, int sheetIndex, Integer headerRow, List<Line> lines,
                       String rejection, Origin origin, String detail) {
    public Result(List<SheetInfo> sheets,int sheetIndex,Integer headerRow,List<Line> lines,String rejection,Origin origin) {
      this(sheets,sheetIndex,headerRow,lines,rejection,origin,null);
    }
  }
  private record Read(Preview preview, Table table, Failure refusal) {}

  public Preview preview(byte[] bytes, String format, Integer sheet, Integer header) {
    try (var reader=reserve()) { return reader.preview(bytes,format,sheet,header,null); }
  }

  public Table confirm(byte[] bytes, String format, Choice choice) {
    try (var reader=reserve()) { return reader.confirm(bytes,format,choice,null); }
  }

  public static DomainFailure busy() {
    return new DomainFailure(HttpStatus.TOO_MANY_REQUESTS,"ONB_EXCEL_BUSY",
        "Il lettore Excel è occupato.",Map.of("retryable",true,"retryAfter",5));
  }

  /** Reserve before consuming the HTTP body. Keep the same permit until the large buffers are released. */
  public Reader reserve() {
    if (!SLOT.tryAcquire()) throw busy();
    return new Reader();
  }

  public final class Reader implements AutoCloseable {
    private boolean closed;
    private Reader() {}
    @Override public void close() {
      if (!closed) { closed=true; SLOT.release(); }
    }
    public Preview preview(byte[] bytes,String format,Integer sheet,Integer header,String names) {
      return read(bytes,format,sheet,header,names).preview();
    }
    public Table confirm(byte[] bytes,String format,Choice choice,String names) {
      var read = read(bytes,format,choice==null ? null : choice.sheetIndex(),choice==null ? null : choice.headerRow(),names);
      var preview=read.preview();
      if (read.refusal()!=null) {
        if (CsvLimits.refused(preview.detail())) throw CsvLimits.failure(preview.detail());
        throw read.refusal().error();
      }
      if (choice == null) throw Failure.CHOICE.error();
      if (!choice.equals(preview.choice())) throw Failure.CHANGED.error();
      return read.table();
    }
    private Read read(byte[] bytes,String format,Integer sheet,Integer header,String names) {
      if (closed) throw new IllegalStateException();
      if (!Set.of("xls","xlsx").contains(format) || bytes.length == 0) throw Failure.INVALID.error();
      if (bytes.length > ManagedFileContentInspector.MAX_BYTES) throw Failure.LIMIT.error();
      var zone = inspector.sourceTimeZone();
      var request = new Request(format,sheet,header,zone == null ? null : zone.getId(),inspector.xlsxLimits(),csv,columns,edits(names));
      return run(request,bytes,30_000);
    }
  }

  private static Map<Integer,String> edits(String encoded) {
    if (encoded == null) return Map.of();
    if (encoded.length()>4096 || !encoded.matches("[!-~]+")) throw Failure.NAMES.error();
    try {
      var node=JSON.readTree(java.net.URLDecoder.decode(encoded,java.nio.charset.StandardCharsets.UTF_8));
      if (!node.isObject()) throw Failure.NAMES.error();
      var edits=new TreeMap<Integer,String>();
      node.fields().forEachRemaining(entry->{
        String label=entry.getValue().textValue();
        if (!entry.getKey().matches("[1-9][0-9]{0,3}") || label==null || label.isBlank()
            || label.length()>ManagedFileLimits.MAX_COLUMN_NAME_CHARS || label.chars().anyMatch(Character::isISOControl))
          throw Failure.NAMES.error();
        edits.put(Integer.parseInt(entry.getKey()),label);
      });
      return edits;
    } catch (IOException | IllegalArgumentException bad) { throw Failure.NAMES.error(); }
  }

  public enum Failure {
    INVALID("Il file Excel è danneggiato o il formato non corrisponde."),
    PROTECTED("Il file Excel è cifrato. Carica una copia senza password di apertura."),
    ACTIVE("Il file contiene macro, collegamenti esterni o oggetti non ammessi."),
    LIMIT("Il foglio supera i limiti di lettura. Dividilo in fogli più piccoli."),
    CHOICE("Manca la scelta da confermare. Seleziona il foglio e l’intestazione nell’anteprima."),
    BAD_CHOICE("La scelta inviata non è valida. Seleziona di nuovo il foglio e l’intestazione."),
    CHANGED("Il foglio o le regole sono cambiati. Controlla di nuovo l’anteprima."),
    SHEET("Il foglio indicato non è disponibile. Scegli un foglio di dati."),
    EMPTY_SHEET("Il foglio è vuoto. Scegline un altro."),
    NO_VISIBLE_SHEET("Nessun foglio è visibile. Scegli un foglio."),
    INVALID_HEADER("Indica una riga di intestazione con i nomi delle colonne."),
    MERGED_CELLS("Ci sono celle unite nell’intestazione o nei dati. Separale o scegli un’altra intestazione."),
    NO_DATA("Non ci sono righe di dati dopo l’intestazione."),
    SHEET_LIMIT("Il foglio supera i limiti di lettura. Scegli un altro foglio o dividi il file."),
    COLUMNS("La tabella ha troppe colonne. Riduci il numero di colonne o dividi il foglio."),
    TOO_MANY_ISSUES("Il foglio contiene troppi errori nelle celle. Correggili o dividi il foglio."),
    TEXT("Il foglio contiene troppo testo. Dividilo in fogli più piccoli."),
    MERGES("Il foglio contiene troppe aree unite. Separa le celle o dividi il foglio."),
    CSV_BYTES("Il CSV generato supera il limite di byte. Dividi il foglio in file più piccoli."),
    NAMES("I nomi delle colonne inviati non sono validi. Controlla i nomi inseriti."),
    COLUMN("La colonna da nominare è fuori dalla tabella. Verifica l’intestazione."),
    NAMED("Puoi assegnare un nome solo alle colonne senza intestazione."),
    WRONG_FORMAT("Le opzioni Excel si possono usare solo con file Excel."),
    INTEGRITY("Il file o la tabella non corrisponde ai dati verificati. Caricamento interrotto."),
    TIMEOUT("La lettura del file Excel si è interrotta per tempo scaduto. Dividi il file in fogli più piccoli."),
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
    } catch (TimeoutException expired) {
      throw Failure.TIMEOUT.error();
    } catch (IOException stopped) {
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
      byte[] csv = frame(in,request.bounds().bytes());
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
      Failure refusal=result.rejection()==null ? null : Failure.valueOf(result.rejection());
      // Keep the existing preview code for column limits, with the specific reason in detail.
      String rejection=refusal==Failure.COLUMNS ? "SHEET_LIMIT" : result.rejection();
      String detail=refusal==null ? null : refusal.message;
      if (CsvLimits.refused(result.detail())) detail=result.detail();
      var preview = new Preview(result.sheets(),result.sheetIndex(),result.headerRow(),result.lines(),
          origin == null ? List.of() : origin.columns(),origin == null ? List.of() : origin.warnings(),rejection,choice,
          request.bounds(),origin == null ? List.of() : origin.issues().stream().limit(12).toList(),
          detail);
      return new Read(preview,origin == null ? null : new Table(origin,csv),refusal);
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
