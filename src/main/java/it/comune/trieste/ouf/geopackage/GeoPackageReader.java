package it.comune.trieste.ouf.geopackage;

import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import java.io.IOException;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;
import static it.comune.trieste.ouf.geopackage.GeoPackageGeometry.parse;

/** Read-only simple-feature reader shared by the legacy and extraction-unit profiles. */
public final class GeoPackageReader implements AutoCloseable {
  private static final int MAX_FILE = 10 << 20, MAX_BLOB = GeoPackageGeometry.MAX_BYTES;
  private static final int MAX_LAYERS = 64, MAX_COLUMNS = 256, MAX_ROWS = 10_000;
  private static final Set<String> TYPES = Set.of("GEOMETRY","POINT","LINESTRING","POLYGON","MULTIPOINT",
      "MULTILINESTRING","MULTIPOLYGON","GEOMETRYCOLLECTION");
  private static final String METADATA = "GPKG_METADATA_MISSING";
  private static final String DIMENSIONS = "GPKG_GEOMETRY_3D";
  private static final String CRS = "GPKG_CRS_UNDECLARED";
  private static final String INVALID_GEOMETRY = "GPKG_GEOMETRY_INVALID";
  private static final byte[] MAGIC = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
  public record Column(String name,String type,boolean nullable,boolean primaryKey) {}
  public record Layer(String name,String geometryColumn,String geometryType,int srsId,String crs,List<Column> columns,String primaryKey) {}
  public record LayerProfile(String name, Layer layer, String rejection, int featureCount, List<Double> extent) {}
  private record Content(String name, Integer srs, List<Double> extent) {}
  private record Declaration(String column, String type, Integer srs, Integer z, Integer m) {}

  public static sealed class Failure extends IllegalArgumentException permits GeoPackageGeometry.Limit {
    private final String limit;
    Failure(String code) { this(code,null); }
    Failure(String code,String limit) { super(code); this.limit=limit; }
    static Failure limit(String name) { return new Failure("ONB_FILE_LIMIT_EXCEEDED",name); }
    public String limit() { return limit; }
  }

  private final GeoPackageBudget budget;
  private final int fileBytes;
  private Path file;
  private Connection db;
  private List<LayerProfile> inventory;
  private final Map<String,Map<Long,String>> excluded=new HashMap<>();
  private boolean closed;

  public static boolean hasHeader(byte[] bytes) {
    return bytes.length>=100 && Arrays.equals(bytes,0,MAGIC.length,MAGIC,0,MAGIC.length)
        && ByteBuffer.wrap(bytes).getInt(68)==0x47504b47;
  }

  public GeoPackageReader(byte[] bytes) {
    this(() -> bytes);
  }

  public static GeoPackageReader open(Supplier<byte[]> source) {
    return new GeoPackageReader(source);
  }

  static GeoPackageReader inMemory(byte[] bytes) { return new GeoPackageReader(()->bytes,true); }

  private GeoPackageReader(Supplier<byte[]> source) { this(source,false); }

  private GeoPackageReader(Supplier<byte[]> source,boolean memory) {
    budget=new GeoPackageBudget();
    byte[] bytes;
    try {
      budget.check(MAX_FILE);
      bytes=source.get();
      if(bytes.length>MAX_FILE) throw Failure.limit("gpkg.max-bytes");
      if(!hasHeader(bytes)) throw invalid();
    } catch(RuntimeException | Error e) {
      budget.close();
      throw e;
    }
    fileBytes=bytes.length;
    try {
      budget.check(bytes.length);
      if(!memory){
        file=PrivateGeoPackageFile.create();
        Files.write(file,bytes,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
      }
      var config=new SQLiteConfig();
      config.setReadOnly(!memory);
      config.setOpenMode(SQLiteOpenMode.OPEN_URI);
      config.enableLoadExtension(false);
      config.setBusyTimeout(0);
      if(memory){
        db=DriverManager.getConnection("jdbc:sqlite::memory:",config.toProperties());
        ((org.sqlite.SQLiteConnection)db).deserialize("main",bytes);
      } else db=DriverManager.getConnection("jdbc:sqlite:"+file.toUri().toASCIIString()+"?mode=ro&immutable=1",config.toProperties());
      ProgressHandler.setHandler(db,1000,new ProgressHandler() {
        @Override protected int progress() { return budget.progress(); }
      });
      try(var statement=db.createStatement()) {
        budget.execute(() -> statement.execute("PRAGMA trusted_schema=OFF"));
        budget.execute(() -> statement.execute("PRAGMA query_only=ON"));
        budget.execute(() -> statement.execute("PRAGMA cache_size=-2048"));
        if((!memory && !db.isReadOnly()) || pragma(statement,"PRAGMA query_only")!=1 || pragma(statement,"PRAGMA trusted_schema")!=0)
          throw invalid();
      }
    } catch(IOException | SQLException | RuntimeException | Error e) {
      try { close(); } catch(RuntimeException cleanup) { e.addSuppressed(cleanup); }
      if(e instanceof Failure failure) throw failure;
      if(e instanceof Error error) throw error;
      throw invalid();
    }
  }

  public void checkBudget(long bytes) { budget.check(bytes); }

  private PreparedStatement prepare(String sql) throws SQLException {
    return budget.execute(() -> db.prepareStatement(sql));
  }

  private ResultSet query(Statement statement,String sql) throws SQLException {
    return budget.execute(() -> statement.executeQuery(sql));
  }

  private boolean next(ResultSet rows) throws SQLException {
    return budget.execute(rows::next);
  }

  private int pragma(Statement statement,String sql) throws SQLException {
    try(var rows=query(statement,sql)) {
      if(!next(rows)) throw invalid();
      return rows.getInt(1);
    }
  }

  public static Map<String,Object> geometry(byte[] bytes,int srsId) {
    return parse(bytes,srsId,null,true).json();
  }

  public List<Map<String,Object>> samples(String layer,String geometry,String primaryKey,int srid,int limit,
      ObjectMapper json,BooleanSupplier allowed) {
    if(limit<1 || limit>3) throw invalid();
    var samples=new ArrayList<Map<String,Object>>(limit);
    try {
      requireOrdinary(layer);
      if(!hasColumns(columns(layer),geometry,primaryKey)) throw invalid();
      try(var statement=db.createStatement()) {
        try(var rows=query(statement,"select "+blobProjection(quote(geometry))+" from main."+quote(layer)
            +" order by "+quote(primaryKey)+" limit "+limit)) {
          while(next(rows)) {
            if(!allowed.getAsBoolean()) return List.of();
            budget.check(2L*MAX_BLOB);
            try {
              var sample=GeoPackageSamples.sample(blob(rows),srid,budget,json);
              if(sample!=null) samples.add(sample);
            } catch(GeoPackageGeometry.Limit ignored){ /* No preview for this feature. */ }
          }
        }
      }
      return List.copyOf(samples);
    } catch(SQLException e) {
      budget.check(0);
      throw invalid();
    }
  }

  public List<LayerProfile> inventory() {
    return inventory(false);
  }

  private List<LayerProfile> inventory(boolean normalize) {
    if(inventory!=null) return inventory;
    try {
      requireOrdinary("gpkg_contents");
      var contentFields=columns("gpkg_contents");
      if(!hasColumns(contentFields,"table_name","data_type")) throw invalid();
      String srs=hasColumns(contentFields,"srs_id") ? numeric("srs_id","'integer'") : "NULL";
      String bounds=hasColumns(contentFields,"min_x","min_y","max_x","max_y")
          ? String.join(",",List.of("min_x","min_y","max_x","max_y").stream()
              .map(name -> numeric(name,"'integer','real'")).toList()) : "NULL,NULL,NULL,NULL";
      var contents=new ArrayList<Content>();
      try(var statement=db.createStatement()) {
        try(var rows=query(statement,"select "+text("table_name",256)+","+srs+","+bounds+" from main.gpkg_contents "
            +"where data_type collate binary='features' order by table_name collate binary limit "+(MAX_LAYERS+1))) {
          while(next(rows)) {
            budget.check(2048);
            if(contents.size()==MAX_LAYERS) throw Failure.limit("gpkg.max-layers");
            String name=rows.getString(1);
            if(!identifier(name) || !contents.isEmpty() && contents.getLast().name().equals(name)) throw invalid();
            contents.add(new Content(name,integer(rows.getObject(2)),extent(rows)));
          }
        }
      }
      var declarationFields=ordinary("gpkg_geometry_columns")?columns("gpkg_geometry_columns"):List.<Column>of();
      boolean declarations=hasColumns(declarationFields,"table_name","column_name","geometry_type_name","z","m");
      boolean declaredSrs=hasColumns(declarationFields,"srs_id");
      boolean spatialRefs=ordinary("gpkg_spatial_ref_sys")
          && hasColumns(columns("gpkg_spatial_ref_sys"),"srs_id","organization","organization_coordsys_id");
      var result=new ArrayList<LayerProfile>();
      for(var content:contents) {
        budget.check(1 << 16);
        result.add(classify(content,declarations,declaredSrs,spatialRefs,normalize));
      }
      return inventory=List.copyOf(result);
    } catch(SQLException e) {
      budget.check(0);
      throw invalid();
    }
  }

  private LayerProfile classify(Content content,boolean hasDeclarations,boolean declaredSrs,boolean hasSpatialRefs,boolean normalize) throws SQLException {
    String name=content.name();
    if(!hasDeclarations || !ordinary(name)) return rejected(name,METADATA);
    var fields=columns(name);
    var declared=declarations(name,fields,declaredSrs);
    if(declared.isEmpty()) return rejected(name,METADATA);
    if(declared.size()>1) return rejected(name,"GPKG_MULTIPLE_GEOMETRY_COLUMNS");
    var geometry=declared.getFirst();
    if(!normalize && (geometry.z()!=0 || geometry.m()!=0)) return rejected(name,DIMENSIONS);
    var keys=fields.stream().filter(Column::primaryKey).toList();
    var scan=normalize?new Scan(0,null):scan(name,geometry,keys);
    if(DIMENSIONS.equals(scan.rejection())) return rejected(name,DIMENSIONS);
    if(keys.size()!=1 || !"INTEGER".equalsIgnoreCase(keys.getFirst().type()))
      return rejected(name,"GPKG_PRIMARY_KEY_INVALID");
    if(!hasSpatialRefs || content.srs()==null || !content.srs().equals(geometry.srs())) return rejected(name,CRS);
    String crs=epsg(content.srs());
    if(crs==null || CRS.equals(scan.rejection())) return rejected(name,CRS);
    if(scan.rejection()!=null) return rejected(name,scan.rejection());
    if(!TYPES.contains(geometry.type())) return rejected(name,INVALID_GEOMETRY);
    return new LayerProfile(name,new Layer(name,geometry.column(),geometry.type(),geometry.srs(),crs,fields,
        keys.getFirst().name()),null,scan.count(),content.extent());
  }

  // Called only on an isolated, query-only connection. Preserve an already usable 2D file byte for byte.
  boolean normalize(GeoPackageWriter writer,List<SpatialTables.Layer> origins)
      throws SQLException {
    boolean changed=false;
    var converted=new ArrayList<SpatialLayer>();
    for(var profile:inventory(true)){
      if(profile.rejection()!=null){
        // Keep the normal per-layer rejection in an unchanged package. If another layer needs
        // conversion, retain the unavailable source and its reason in the private evidence.
        origins.add(new SpatialTables.Layer(profile.name(),null,0,null,null,List.of(),
            List.of("Layer non leggibile, conservato nell’originale ("+profile.rejection()+").")));
        continue;
      }
      var layer=profile.layer();
      var declaration=declarations(layer.name(),layer.columns(),true).getFirst();
      int code=Integer.parseInt(layer.crs().substring(5));
      String definition="undefined";
      if(hasColumns(columns("gpkg_spatial_ref_sys"),"definition")){
        try(var p=prepare("select "+text("definition",16384)+" from main.gpkg_spatial_ref_sys where srs_id=?")){
          p.setInt(1,layer.srsId());
          try(var rs=budget.execute(p::executeQuery)){
            if(next(rs)) definition=Objects.toString(rs.getString(1),"undefined");
          }
        }
      }
      var target=new SpatialLayer(layer.name(),layer.name(),layer.geometryType(),code,definition,"UTF-8");
      target.key=target.unique(layer.primaryKey());
      target.geometryColumn=target.unique(layer.geometryColumn());
      if(declaration.z()<0 || declaration.z()>2 || declaration.m()<0 || declaration.m()>2)
        throw new Failure("GPKG_DIMENSIONS_INVALID");
      target.z=declaration.z()!=0;
      target.m=declaration.m()!=0;
      var projection=new ArrayList<String>();
      projection.add(blobProjection(quote(layer.geometryColumn())));
      projection.add(quote(layer.primaryKey()));
      for(var c:layer.columns()){
        if(c.primaryKey() || c.name().equals(layer.geometryColumn())) continue;
        projection.add(quote(c.name()));
        target.columns.add(target.unique(c.name()));
        // Never interpolate a type expression from an untrusted SQLite schema.
        target.types.add(switch(c.type().toUpperCase(Locale.ROOT)){
          case "INT","INTEGER","TINYINT","SMALLINT","MEDIUMINT" -> "INTEGER";
          case "REAL","FLOAT","DOUBLE" -> "REAL";
          case "DATE","DATETIME","BOOLEAN","BLOB" -> c.type().toUpperCase(Locale.ROOT);
          default -> "TEXT";
        });
      }
      try(var statement=db.createStatement();
          var rows=query(statement,"select "+String.join(",",projection)+" from main."+quote(layer.name())+
              " order by "+quote(layer.primaryKey())+" limit "+(MAX_ROWS+1))){
        int count=0;
        while(next(rows)){
          if(++count>MAX_ROWS) throw Failure.limit("gpkg.max-features");
          budget.check(2L*fileBytes);
          long id=rows.getLong(3);
          if(rows.wasNull()) throw new Failure("GPKG_PRIMARY_KEY_INVALID");
          if(rows.getInt(1)==-1){target.issue(id,"GEOMETRY_MISSING");continue;}
          try {
            var geometry=GeoPackageGeometry.decode(blob(rows),layer.srsId(),target);
            if(geometry==null){ target.issue(id,"GEOMETRY_EMPTY"); continue; }
            var attributes=new ArrayList<Object>(target.columns.size());
            for(int i=0;i<target.columns.size();i++) attributes.add(rows.getObject(i+4));
            target.add(id,attributes,geometry);
          } catch(GeoPackageGeometry.Limit local){
            target.issue(id,local.reason);
          } catch(Failure e){
            if(e.limit()!=null) throw e;
            target.issue(id,e.getMessage());
          } catch(org.locationtech.jts.io.ParseException | BufferUnderflowException | IllegalArgumentException |
                  IndexOutOfBoundsException | org.locationtech.jts.geom.TopologyException bad){
            target.issue(id,"GEOMETRY_INVALID");
          }
        }
      }
      changed|=target.z || target.m || !target.issues.isEmpty();
      origins.add(target.finish());
      converted.add(target);
    }
    if(changed) for(var target:converted) writer.write(target);
    return changed;
  }

  private static LayerProfile rejected(String name,String reason) {
    return new LayerProfile(name,null,reason,0,null);
  }

  private List<Declaration> declarations(String name,List<Column> fields,boolean declaredSrs) throws SQLException {
    var result=new ArrayList<Declaration>(2);
    String srid=declaredSrs?numeric("srs_id","'integer'"):"NULL";
    try(var statement=prepare("select "+text("column_name",256)+","+text("geometry_type_name",64)+","
        +srid+","+numeric("z","'integer'")+","+numeric("m","'integer'")+" "
        +"from main.gpkg_geometry_columns where table_name=? collate binary")) {
      statement.setString(1,name);
      try(var rows=budget.execute(statement::executeQuery)) {
        while(next(rows)) {
          budget.check(2048);
          var declaration=new Declaration(rows.getString(1),rows.getString(2),integer(rows.getObject(3)),
              integer(rows.getObject(4)),integer(rows.getObject(5)));
          if(!identifier(declaration.column()) || declaration.type()==null || declaration.type().isBlank()
              || declaration.z()==null || declaration.m()==null || !hasColumns(fields,declaration.column())) return List.of();
          if(result.size()<2) result.add(declaration);
        }
      }
    }
    return result;
  }

  private String epsg(int srs) throws SQLException {
    try(var statement=prepare("select "+text("organization",16)+","+numeric("organization_coordsys_id","'integer'")
        +" from main.gpkg_spatial_ref_sys where srs_id=? limit 2")) {
      statement.setInt(1,srs);
      try(var rows=budget.execute(statement::executeQuery)) {
        if(!next(rows) || !"EPSG".equalsIgnoreCase(rows.getString(1))) return null;
        Integer epsg=integer(rows.getObject(2));
        return epsg==null || epsg<1 || epsg>999999 || next(rows) ? null : "EPSG:"+epsg;
      }
    }
  }

  private static String text(String column,int length) {
    return "case when typeof("+column+")='text' and length("+column+")<="+length+" then "+column+" end";
  }

  private static String numeric(String column,String types) {
    return "case when typeof("+column+") in ("+types+") then "+column+" end";
  }

  private record Scan(int count,String rejection) {}

  public Map<String,Long> geometryLimits(Layer layer) {
    var counts=new TreeMap<String,Long>();
    for(String reason:excluded.getOrDefault(layer.name(),Map.of()).values()) counts.merge(reason,1L,Long::sum);
    return counts;
  }

  private Scan scan(String name,Declaration geometry,List<Column> keys) throws SQLException {
    int count=0;
    String rejection=null;
    String key=keys.size()==1 && "INTEGER".equalsIgnoreCase(keys.getFirst().type()) ? quote(keys.getFirst().name()):"NULL";
    var skipped=new HashMap<Long,String>();
    try(var statement=db.createStatement()) {
      String column=quote(geometry.column());
      try(var rows=query(statement,"select "+blobProjection(column)+","+key+" from main."+quote(name)+" limit "+(MAX_ROWS+1))) {
        while(next(rows)) {
          budget.check((long)MAX_BLOB*2);
          if(++count>MAX_ROWS) throw Failure.limit("gpkg.max-features");
          try {
            byte[] blob=blob(rows);
            var result=parse(blob,geometry.srs(),budget,false);
            if(!"GEOMETRY".equals(geometry.type()) && !geometry.type().equals(result.type().toUpperCase(Locale.ROOT)))
              throw new Failure(INVALID_GEOMETRY);
          } catch(GeoPackageGeometry.Limit local) {
            long id=rows.getLong(3);
            if(rows.wasNull()) rejection="GPKG_PRIMARY_KEY_INVALID";
            else skipped.put(id,local.reason);
          } catch(Failure failure) {
            if(failure.limit()!=null) throw failure;
            String code=failure.getMessage();
            if(DIMENSIONS.equals(code) || rejection==null || (CRS.equals(code) && !DIMENSIONS.equals(rejection)))
              rejection=code;
          }
        }
      }
    }
    if(!skipped.isEmpty()) excluded.put(name,skipped);
    return new Scan(count-skipped.size(),rejection);
  }

  private static String blobProjection(String column) {
    return "case when "+column+" is null then -1 when typeof("+column+")='blob' and length("+column+")>"+MAX_BLOB+" then 1 else 0 end,"
        +"case when typeof("+column+")='blob' and length("+column+")<="+MAX_BLOB+" then "+column+" end";
  }

  private static byte[] blob(ResultSet rows) throws SQLException {
    if(rows.getInt(1)==1) throw GeoPackageGeometry.sizeLimit();
    byte[] bytes=rows.getBytes(2);
    if(bytes==null) throw new Failure(INVALID_GEOMETRY);
    return bytes;
  }

  /** Legacy callers still receive the ordinary layer structure. */
  public List<Layer> layers() {
    return inventory().stream().filter(profile -> profile.layer()!=null).map(LayerProfile::layer).toList();
  }

  public List<Map<String,Object>> features(Layer layer,int maxRows,int maxCellChars) {
    if(maxRows<1 || maxRows>MAX_ROWS || maxCellChars<1 || maxCellChars>MAX_BLOB || !layers().contains(layer)) throw invalid();
    return readRows(layer,maxRows,maxCellChars,true).stream().map(values -> {
      var row=new LinkedHashMap<String,Object>();
      for(int i=0;i<layer.columns().size();i++) row.put(layer.columns().get(i).name(),values.get(i));
      return Collections.unmodifiableMap(row);
    }).toList();
  }

  public List<List<String>> attributeRows(Layer layer) {
    return readRows(layer,MAX_ROWS,MAX_BLOB,false).stream()
        .map(row -> row.stream().map(value -> Objects.toString(value,"")).toList()).toList();
  }

  private List<List<Object>> readRows(Layer layer,int maxRows,int maxCellChars,boolean includeGeometry) {
    var result=new ArrayList<List<Object>>();
    var skipped=excluded.getOrDefault(layer.name(),Map.of());
    int keyIndex=layer.columns().stream().map(Column::name).toList().indexOf(layer.primaryKey())+1;
    long retained=0;
    try(var statement=db.createStatement()) {
      String projection=String.join(",",layer.columns().stream().map(column ->
          column.name().equals(layer.geometryColumn()) && !includeGeometry ? "'[GEOMETRY]'" : quote(column.name())).toList());
      try(var rows=query(statement,"select "+projection+" from main."+quote(layer.name())
          +" order by "+quote(layer.primaryKey())+" limit "+(maxRows+skipped.size()+1))) {
        while(next(rows)) {
          if(!skipped.isEmpty() && skipped.containsKey(rows.getLong(keyIndex))) continue;
          if(result.size()==maxRows) {
            if(includeGeometry) throw invalid();
            throw Failure.limit("gpkg.max-features");
          }
          budget.check((long)fileBytes*4);
          var row=new ArrayList<Object>(layer.columns().size());
          retained+=64L+layer.columns().size()*24L;
          for(int i=0;i<layer.columns().size();i++) {
            Object value=rows.getObject(i+1);
            if(layer.columns().get(i).name().equals(layer.geometryColumn()) && includeGeometry) {
              if(!(value instanceof byte[] bytes)) throw invalid();
              retained+=bytes.length*12L;
              value=Map.of("crs",layer.crs(),"geoJson",parse(bytes,layer.srsId(),budget,true).json());
            } else if(value instanceof String str) {
              if(str.length()>maxCellChars) throw Failure.limit("gpkg.max-cell-chars");
              retained+=str.length()*2L;
            } else if(value instanceof byte[] || value instanceof Double d && !Double.isFinite(d)) {
              if(includeGeometry) throw invalid();
              value=null;
            }
            if(retained>32L<<20) throw Failure.limit("gpkg.read-memory");
            row.add(value);
          }
          result.add(row);
        }
      }
      return result;
    } catch(SQLException e) {
      budget.check(0);
      throw invalid();
    }
  }

  private List<Column> columns(String name) throws SQLException {
    var result=new ArrayList<Column>();
    try(var statement=prepare("select name,type,\"notnull\",pk from pragma_table_xinfo(?, 'main') limit "+(MAX_COLUMNS+1))) {
      statement.setString(1,name);
      try(var rows=budget.execute(statement::executeQuery)) {
        int count=0;
        while(next(rows)) {
          budget.check(2048);
          if(++count>MAX_COLUMNS) throw Failure.limit("gpkg.max-columns");
          String field=rows.getString(1);
          if(!identifier(field)) throw invalid();
          boolean pk=rows.getInt(4)>0;
          result.add(new Column(field,rows.getString(2),rows.getInt(3)==0&&!pk,pk));
        }
      }
    }
    return List.copyOf(result);
  }

  private static boolean hasColumns(List<Column> columns,String... names) {
    return Arrays.stream(names).allMatch(name -> columns.stream().anyMatch(column -> column.name().equals(name)));
  }

  private void requireOrdinary(String name) throws SQLException {
    if(!ordinary(name)) throw invalid();
  }

  private boolean ordinary(String name) throws SQLException {
    try(var statement=prepare("select type from pragma_table_list(?) where schema='main' and name=? collate binary")) {
      statement.setString(1,name);
      statement.setString(2,name);
      try(var rows=budget.execute(statement::executeQuery)) {
        return next(rows) && "table".equals(rows.getString(1));
      }
    }
  }

  private static List<Double> extent(ResultSet rows) throws SQLException {
    var bounds=new ArrayList<Double>(4);
    for(int i=3;i<=6;i++) {
      if(!(rows.getObject(i) instanceof Number n) || !Double.isFinite(n.doubleValue())) return null;
      bounds.add(n.doubleValue());
    }
    return List.copyOf(bounds);
  }

  private static Integer integer(Object value) {
    return value instanceof Integer i ? i : value instanceof Long l && l>=Integer.MIN_VALUE && l<=Integer.MAX_VALUE ? l.intValue() : null;
  }

  private static boolean identifier(String name) {
    return name!=null && !name.isBlank() && name.length()<=256 && name.indexOf('\0')<0;
  }

  private static String quote(String name) {
    if(!identifier(name)) throw invalid();
    return "\""+name.replace("\"","\"\"")+"\"";
  }

  @Override public void close() {
    if(closed) return;
    closed=true;
    try {
      if(db!=null) db.close();
    } catch(SQLException e) {
      throw new IllegalStateException("GPKG_SQLITE_CLOSE_FAILED",e);
    } finally {
      try {
        if(file!=null) Files.deleteIfExists(file);
      } catch(IOException e) {
        throw new IllegalStateException("GPKG_TEMP_CLEANUP_FAILED",e);
      } finally {
        budget.close();
      }
    }
  }

  private static Failure invalid() { return new Failure("GPKG_INVALID_OR_UNSUPPORTED"); }
}
