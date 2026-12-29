package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import it.comune.trieste.ouf.geopackage.SpatialWorker;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.*;
import java.util.*;
import org.springframework.http.HttpStatus;

public final class SpatialTables {
  public static final String VERSION="ouf.spatial-table.v1";
  // DBF cell issues use the physical, one-based field number, even for duplicate labels.
  public record Issue(long row,String reason,
                      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                      Integer column) {
    public Issue(long row,String reason){ this(row,reason,null); }
  }
  public record Layer(String source,String layer,int epsg,String encoding,String heightColumn,
                      List<Issue> issues,List<String> warnings) {
    public Layer { issues=List.copyOf(issues); warnings=List.copyOf(warnings); }
  }
  public record Origin(String reader,String originalHash,String format,List<Layer> layers,String tableHash) {
    public Origin { layers=List.copyOf(layers); }
  }
  public record Table(Origin origin,byte[] bytes) {
    public Table { bytes=bytes.clone(); }
    @Override public byte[] bytes(){ return bytes.clone(); }
    public boolean changed(){ return !origin.originalHash().equals(origin.tableHash()); }
  }

  public static Table derive(byte[] source,String format) {
    try(var reader=reserve()){ return reader.read(source,format); }
  }

  public static Reader reserve() {
    if(!ReaderProcess.SLOT.tryAcquire()) throw new DomainFailure(HttpStatus.TOO_MANY_REQUESTS,
        "ONB_SHP_BUSY","Il lettore è occupato.",Map.of("retryAfter",5));
    return new Reader();
  }

  public static final class Reader implements AutoCloseable {
    private boolean closed;
    private Reader() {}
    public void close(){ if(!closed){ closed=true; ReaderProcess.SLOT.release(); } }
    public Table read(byte[] source,String format) {
      if(closed || !Set.of("zip","gpkg").contains(format)) throw new IllegalStateException();
      if(source.length==0 || source.length>ManagedFileContentInspector.MAX_BYTES) throw failure("ARCHIVE_SIZE");
      return ReaderProcess.run(SpatialWorker.class,30_000,process->exchange(process,source,format),()->failure("STOPPED"),()->failure("STOPPED"));
    }
  }

  private static Table exchange(Process child,byte[] source,String format) throws Exception {
    try(var out=new DataOutputStream(child.getOutputStream())){
      out.writeUTF(format);
      out.write(source);
    }
    try(var in=new DataInputStream(child.getInputStream())){
      String status=in.readUTF();
      if(!"OK".equals(status)) throw failure(status);
      var origin=new ObjectMapper().readValue(frame(in,ExcelTables.MAX_METADATA),Origin.class);
      byte[] bytes=frame(in,ManagedFileContentInspector.MAX_BYTES);
      if(in.read()!=-1 || child.waitFor()!=0 || !GeoPackageReader.hasHeader(bytes)
          || !VERSION.equals(origin.reader()) || !format.equals(origin.format())
          || !RowCsv.digest(source).equals(origin.originalHash()) || !RowCsv.digest(bytes).equals(origin.tableHash()))
        throw failure("STOPPED");
      return new Table(origin,bytes);
    }
  }

  private static byte[] frame(DataInputStream in,int max) throws IOException {
    int length=in.readInt();
    if(length<1 || length>max) throw failure("OUTPUT_LIMIT");
    byte[] data=new byte[length];
    in.readFully(data);
    return data;
  }

  public static DomainFailure failure(String reason) {
    if(reason==null || !reason.matches("[A-Z_]{1,60}")) reason="STOPPED";
    String detail=switch(reason) {
      case "CRS_UNRESOLVED" -> "Il sistema di riferimento è ambiguo. Verifica il codice EPSG e carica un .prj che lo dichiari.";
      case "MISSING_SHX","MISSING_DBF","MISSING_PRJ","MISSING_SHP" -> "Manca il componente ."+reason.substring(8).toLowerCase(Locale.ROOT)+".";
      case "NOT_SHAPEFILE" -> "Lo ZIP non contiene uno Shapefile.";
      case "UNSAFE_PATH" -> "Lo ZIP contiene un percorso non ammesso.";
      case "DUPLICATE_COMPONENT" -> "Lo ZIP contiene componenti duplicati.";
      case "STOPPED" -> "Lettura interrotta o tempo esaurito.";
      case "ENCODING" -> "Verifica la codifica dei dati e il file .cpg.";
      default -> "Impossibile leggere i dati geografici ("+reason+").";
    };
    return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_SHP_"+reason,detail);
  }
}
