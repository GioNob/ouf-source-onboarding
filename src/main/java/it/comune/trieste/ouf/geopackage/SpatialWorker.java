package it.comune.trieste.ouf.geopackage;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.application.xlsx.ExcelWorker;
import java.io.*;
import java.sql.*;
import java.util.*;
import org.geotools.referencing.CRS;

/** Bootstrap trusted local libraries before the write/network ban. No archive entry is extracted. */
public final class SpatialWorker {
  private SpatialWorker() {}

  @SuppressWarnings("removal")
  public static void main(String[] args) throws IOException {
    var output=new DataOutputStream(System.out);
    System.setOut(new PrintStream(OutputStream.nullOutputStream()));
    var input=new DataInputStream(System.in);
    String format=input.readUTF();
    byte[] table,metadata;
    try {
      // With an empty environment Windows falls back to the system directory.
      // Use the service working directory only for trusted library bootstrap in this case.
      if(File.separatorChar=='\\' && System.getenv("TEMP")==null && System.getenv("TMP")==null){
        System.setProperty("java.io.tmpdir",new File(".").getCanonicalPath());
      }
      try(var connection=DriverManager.getConnection("jdbc:sqlite::memory:")) { /* load native SQLite */ }
      if("zip".equals(format)) CRS.decode("EPSG:4326",true);
      System.setSecurityManager(new ExcelWorker.Restrictions());
      byte[] original=input.readNBytes(ManagedFileContentInspector.MAX_BYTES+1);
      if(original.length>ManagedFileContentInspector.MAX_BYTES) throw new IllegalArgumentException("ARCHIVE_SIZE");
      var layers=new ArrayList<SpatialTables.Layer>();
      try(var writer=new GeoPackageWriter()){
        if("zip".equals(format)){
          var archive=new ShapeArchive(original);
          var names=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
          for(String path:archive.layers()){
            var layer=archive.read(path);
            if(!names.add(layer.name)) throw new IllegalArgumentException("DUPLICATE_LAYER");
            layers.add(layer.finish());
            writer.write(layer);
          }
          table=writer.bytes();
        } else {
          try(var reader=GeoPackageReader.inMemory(original)){
            table=reader.normalize(writer,layers)?writer.bytes():original;
          }
        }
      }
      var origin=new SpatialTables.Origin(SpatialTables.VERSION,ExcelTables.digest(original),format,layers,ExcelTables.digest(table));
      metadata=new ObjectMapper().writeValueAsBytes(origin);
      if(metadata.length>ExcelTables.MAX_METADATA || table.length>ManagedFileContentInspector.MAX_BYTES)
        throw new IllegalArgumentException("OUTPUT_LIMIT");
    } catch(Exception failure) {
      String reason=switch(failure){
        case GeoPackageReader.Failure f when f.limit()!=null -> f.limit().replaceAll("[^a-zA-Z]","_").toUpperCase(Locale.ROOT);
        case IllegalArgumentException bad when bad.getMessage()!=null && bad.getMessage().matches("[A-Z_]{1,60}") -> bad.getMessage();
        case IOException io -> "ZIP_INVALID";
        case SQLException sql -> sql.getErrorCode()==13?"OUTPUT_LIMIT":"GPKG_WRITE";
        case org.geotools.api.referencing.FactoryException unavailable -> "CRS_CATALOG";
        default -> "READER_FAILED";
      };
      output.writeUTF(reason);
      output.flush();
      return;
    }
    output.writeUTF("OK");
    output.writeInt(metadata.length);
    output.write(metadata);
    output.writeInt(table.length);
    output.write(table);
    output.flush();
  }
}
