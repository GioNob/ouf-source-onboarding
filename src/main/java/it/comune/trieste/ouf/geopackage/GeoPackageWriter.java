package it.comune.trieste.ouf.geopackage;

import java.nio.ByteBuffer;
import java.sql.*;
import java.util.*;
import org.sqlite.SQLiteConnection;

/** Fresh database only. Never copy SQL, indexes, triggers or extensions from the input. */
final class GeoPackageWriter implements AutoCloseable {
  private final SQLiteConnection db;
  private final Set<Integer> systems=new HashSet<>();

  GeoPackageWriter() throws SQLException {
    db=(SQLiteConnection)DriverManager.getConnection("jdbc:sqlite::memory:");
    try(var s=db.createStatement()){
      s.execute("PRAGMA page_size=4096");
      s.execute("PRAGMA max_page_count=2560");
      s.execute("PRAGMA application_id=1196444487");
      s.execute("PRAGMA user_version=10300");
      s.execute("""
          create table gpkg_spatial_ref_sys(srs_name TEXT NOT NULL,srs_id INTEGER PRIMARY KEY,
            organization TEXT NOT NULL,organization_coordsys_id INTEGER NOT NULL,definition TEXT NOT NULL,description TEXT)
          """);
      s.execute("""
          create table gpkg_contents(table_name TEXT PRIMARY KEY,data_type TEXT NOT NULL,identifier TEXT UNIQUE,
            description TEXT DEFAULT '',last_change DATETIME NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
            min_x DOUBLE,min_y DOUBLE,max_x DOUBLE,max_y DOUBLE,srs_id INTEGER REFERENCES gpkg_spatial_ref_sys(srs_id))
          """);
      s.execute("""
          create table gpkg_geometry_columns(table_name TEXT NOT NULL UNIQUE REFERENCES gpkg_contents(table_name),
            column_name TEXT NOT NULL,geometry_type_name TEXT NOT NULL,srs_id INTEGER NOT NULL REFERENCES gpkg_spatial_ref_sys(srs_id),
            z TINYINT NOT NULL,m TINYINT NOT NULL,PRIMARY KEY(table_name,column_name))
          """);
    }
    reference(-1,"Undefined Cartesian","undefined");
    reference(0,"Undefined geographic","undefined");
    reference(4326,"WGS 84","GEOGCS[\"WGS 84\",DATUM[\"WGS_1984\",SPHEROID[\"WGS 84\",6378137,298.257223563]],"
        +"PRIMEM[\"Greenwich\",0],UNIT[\"degree\",0.0174532925199433],AUTHORITY[\"EPSG\",\"4326\"]]");
  }

  private void reference(int id,String name,String wkt) throws SQLException {
    if(systems.add(id)) insert("insert into gpkg_spatial_ref_sys values(?,?,?,?,?,NULL)",
        name,id,id>0?"EPSG":"NONE",id,wkt);
  }

  private void insert(String sql,Object... values) throws SQLException {
    try(var p=db.prepareStatement(sql)){
      for(int i=0;i<values.length;i++) p.setObject(i+1,values[i]);
      p.executeUpdate();
    }
  }

  private static String quote(String name){ return "\""+name.replace("\"","\"\"")+"\""; }

  void write(SpatialLayer layer) throws SQLException {
    reference(layer.epsg,"EPSG:"+layer.epsg,layer.definition);
    var b=layer.bounds;
    // The timestamp is part of the fingerprint. No wall clock or connection-specific data.
    insert("insert into gpkg_contents values(?,'features',?,'','1970-01-01T00:00:00.000Z',?,?,?,?,?)",
        layer.name,layer.name,b.isNull()?null:b.getMinX(),b.isNull()?null:b.getMinY(),
        b.isNull()?null:b.getMaxX(),b.isNull()?null:b.getMaxY(),layer.epsg);
    insert("insert into gpkg_geometry_columns values(?,?,?,?,0,0)",layer.name,layer.geometryColumn,layer.geometryType,layer.epsg);
    var fields=new ArrayList<String>();
    fields.add(quote(layer.key)+" INTEGER PRIMARY KEY");
    fields.add(quote(layer.geometryColumn)+" "+layer.geometryType);
    for(int i=0;i<layer.columns.size();i++) fields.add(quote(layer.columns.get(i))+" "+layer.types.get(i));
    if(layer.heightColumn!=null) fields.add(quote(layer.heightColumn)+" REAL");
    String table=quote(layer.name);
    try(var s=db.createStatement()){ s.execute("create table "+table+"("+String.join(",",fields)+")"); }
    String placeholders=String.join(",",Collections.nCopies(fields.size(),"?"));
    try(var p=db.prepareStatement("insert into "+table+" values("+placeholders+")")){
      for(var row:layer.rows){
        p.setLong(1,row.key());
        p.setBytes(2,ByteBuffer.allocate(row.geometry().length+8).putInt(0x47500000).putInt(layer.epsg).put(row.geometry()).array());
        int index=3;
        for(var value:row.attributes()) p.setObject(index++,value);
        if(layer.heightColumn!=null) p.setObject(index,row.height());
        p.executeUpdate();
      }
    }
  }

  byte[] bytes() throws SQLException { return db.serialize("main"); }
  public void close() throws SQLException { db.close(); }
}
