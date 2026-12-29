package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.application.xlsx.XlsxArchive;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.*;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

/** Installation policy shared by the browser adapter and both owner intake paths. */
@Component
public final class ManagedFileContentInspector {
  public static final String CSV = "text/csv";
  public static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
  public static final String GPKG = "application/geopackage+sqlite3";
  /** For every format but CSV, whose ceiling is in {@link CsvLimits}. */
  public static final int MAX_BYTES = 10 << 20;
  /** The largest file of any format. */
  public static final int CEILING = CsvLimits.BYTES;
  private static final String PREFIX = "ouf.onboarding.files.";
  private static final byte[] SQLITE = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] OLE = HexFormat.of().parseHex("d0cf11e0a1b11ae1");
  private static final Map<String,String> EXTENSIONS = Map.of(CSV, "csv", XLSX, "xlsx", ExcelTables.XLS, "xls", GPKG, "gpkg");
  public record Format(String mediaType, int maxBytes) {
    public boolean excel() { return XLSX.equals(mediaType) || ExcelTables.XLS.equals(mediaType); }
    public String extension() { return EXTENSIONS.get(mediaType); }
  }
  private final Map<String,Format> formats;
  private final XlsxArchive.Limits xlsx;
  private final ZoneId zone;
  private final CsvFormatAdapter csv;
  private final ExcelTables excel;
  private final int csvColumns;

  public ManagedFileContentInspector(Environment env) {
    var counts = new CsvLimits(env);
    csv = new CsvFormatAdapter(counts);
    var enabled = new LinkedHashMap<String,Format>();
    var sizes = new HashMap<String,Integer>();
    EXTENSIONS.forEach((type, ext) -> {
      int size = env.getProperty(PREFIX + ext + ".max-bytes", Integer.class, MAX_BYTES);
      if (size < 1 || size > ceiling(type)) throw new IllegalArgumentException(ext + ".max-bytes");
      sizes.put(type, size);
    });
    var configured = Binder.get(env).bind(PREFIX + "media-types", Bindable.listOf(String.class)).orElse(List.of(CSV, XLSX, ExcelTables.XLS));
    if (configured.isEmpty()) throw new IllegalArgumentException("Empty managed file media-types");
    for (String item : configured) {
      String type = item.strip();
      if (!EXTENSIONS.containsKey(type) || enabled.put(EXTENSIONS.get(type), new Format(type, sizes.get(type))) != null)
        throw new IllegalArgumentException("Invalid managed file media-types");
    }
    formats = Collections.unmodifiableMap(enabled);
    var defaults = XlsxArchive.Limits.defaults();
    String prefix = PREFIX + "xlsx.";
    xlsx = new XlsxArchive.Limits(
        env.getProperty(prefix + "max-uncompressed-bytes", Integer.class, defaults.maxUncompressedBytes()),
        env.getProperty(prefix + "max-entry-bytes", Integer.class, defaults.maxEntryBytes()),
        env.getProperty(prefix + "min-inflate-ratio", Double.class, defaults.minInflateRatio()),
        env.getProperty(prefix + "max-entries", Integer.class, defaults.maxEntries()),
        env.getProperty(prefix + "max-sheets", Integer.class, defaults.maxSheets()),
        env.getProperty(prefix + "max-rows", Integer.class, defaults.maxRows()),
        env.getProperty(prefix + "max-columns", Integer.class, defaults.maxColumns()));
    String tz = env.getProperty("ouf.onboarding.source-time-zone", "");
    if (!tz.isEmpty() && !ZoneId.getAvailableZoneIds().contains(tz)) throw new IllegalArgumentException("source-time-zone");
    zone = tz.isEmpty() ? null : ZoneId.of(tz);
    csvColumns = env.getProperty("ouf.onboarding.row-model.csv-reader-proofs-v1",Boolean.class,false)
        ? CsvLimits.TYPED_COLUMNS : ManagedFileLimits.MAX_COLUMNS;
    excel = new ExcelTables(this,counts);
    // POI settings are JVM-wide. Install them once during startup, never around individual reads.
    ZipSecureFile.setMaxEntrySize(xlsx.maxEntryBytes());
    ZipSecureFile.setMinInflateRatio(xlsx.minInflateRatio());
    ZipSecureFile.setMaxFileCount(xlsx.maxEntries());
  }

  /** The largest size that can ever be configured for this format. */
  public static int ceiling(String mediaType) { return CSV.equals(mediaType) ? CEILING : MAX_BYTES; }

  public Map<String,Format> formats() { return formats; }
  public ExcelTables excel() { return excel; }
  // A positive schema vocabulary, independent of the values below the header.
  // Free text, unknown labels and value-like cells require an explicit THS decision.
  private static final Set<String> COLUMN_WORDS = Set.of(
      "id","identifier","code","codice","sigla","key","chiave","numero","progressivo",
      "name","nome","cognome","title","titolo","label","descrizione","description","tipo","type",
      "date","data","giorno","mese","anno","ora","timestamp","inizio","fine","versione",
      "value","valore","amount","importo","prezzo","quantita","totale","count","stato","status","categoria",
      "indirizzo","via","cap","comune","provincia","regione","paese","city","country","address",
      "lat","lon","latitude","longitude","latitudine","longitudine","email","telefono","ip",
      "price","notes","nota","note","source","fonte","origin","origine","url","unused","empty","other");

  public static boolean clearCsvHeader(List<String> names) {
    if (names==null || names.isEmpty()) return false;
    var seen=new HashSet<String>();
    boolean alphabetic=names.size()>1 && names.size()<=26;
    boolean numbered=names.size()>1;
    boolean known=true;
    for (int i=0;i<names.size();i++) {
      if (names.get(i)==null) return false;
      var name=names.get(i).toLowerCase(Locale.ROOT);
      if (!seen.add(name)) return false;
      alphabetic &= name.equals(String.valueOf((char)('a'+i)));
      numbered &= name.equals("campo_"+i) || name.equals("column_"+i);
      known &= COLUMN_WORDS.contains(name);
    }
    return known || alphabetic || numbered;
  }

  public List<String> csvHeader(byte[] bytes) { return csv.previewHeader(bytes); }
  int csvColumns() { return csvColumns; }
  public ZoneId sourceTimeZone() { return zone; }
  public XlsxArchive.Limits xlsxLimits() { return xlsx; }

  public Format requireFormat(String header) {
    return requireFormat(header,false);
  }

  /** BIFF is input to a human-confirmed derivation only, never a new standalone managed format. */
  public Format uploadFormat(String header) {
    var format = requireFormat(header,true);
    if (format.excel()) requireFormat(CSV);
    return format;
  }

  private Format requireFormat(String header, boolean upload) {
    if (header != null) {
      try {
        var mime = MediaType.parseMediaType(header);
        String type = mime.getType() + "/" + mime.getSubtype();
        var format = formats.get(EXTENSIONS.get(type.toLowerCase(Locale.ROOT)));
        if (format != null && (upload || !ExcelTables.XLS.equals(format.mediaType()))) return format;
      } catch (IllegalArgumentException ignored) { /* Invalid MIME has no binding. */ }
    }
    throw new DomainFailure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "ONB_FILE_MEDIA_TYPE_UNSUPPORTED", "Unsupported managed file format");
  }

  public void checkSize(Format format, long size) {
    if (size > format.maxBytes()) throw XlsxArchive.limit(EXTENSIONS.get(format.mediaType()) + ".max-bytes");
  }

  public void verify(Format format, byte[] bytes) {
    checkSize(format, bytes.length);
    switch (format.mediaType()) {
      case CSV -> {
        boolean zip = bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K'
            && (bytes[2] == 3 && bytes[3] == 4 || bytes[2] == 5 && bytes[3] == 6 || bytes[2] == 7 && bytes[3] == 8);
        if (zip || startsWith(bytes, OLE) || startsWith(bytes, SQLITE)) throw XlsxArchive.mismatch();
        try { csv.admit(bytes); }
        catch (IllegalArgumentException refused) { throw CsvLimits.failure(refused); }
      }
      case XLSX -> XlsxArchive.verify(bytes, xlsx);
      case GPKG -> {
        if (!GeoPackageReader.hasHeader(bytes)) throw XlsxArchive.mismatch();
      }
      default -> throw new IllegalArgumentException("Unknown file format");
    }
  }

  private static boolean startsWith(byte[] bytes, byte[] prefix) {
    return bytes.length >= prefix.length && Arrays.equals(bytes, 0, prefix.length, prefix, 0, prefix.length);
  }
}
