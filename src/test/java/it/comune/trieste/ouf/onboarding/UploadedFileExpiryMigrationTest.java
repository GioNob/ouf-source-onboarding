package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import java.net.URI;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class UploadedFileExpiryMigrationTest {
  @Test void theFilesAlreadyHereStartFromTheActivationAndTheNewOnesFromTheirUpload() throws Exception {
    String url=Objects.requireNonNull(System.getenv("OUF_ONB_DB_URL")),user=System.getenv("OUF_ONB_DB_USER"),password=System.getenv("OUF_ONB_DB_PASSWORD");
    String database="ouf_expiry_"+UUID.randomUUID().toString().replace("-","");
    URI base=URI.create(url.substring(5));
    String isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+database,base.getQuery(),base.getFragment());
    try (Connection control=DriverManager.getConnection(url,user,password);Statement admin=control.createStatement()) {
      admin.execute("create database "+database);
      try {
        var flyway=Flyway.configure().dataSource(isolated,user,password).schemas("ouf_onboarding").defaultSchema("ouf_onboarding");
        flyway.target("101").load().migrate();
        try (Connection data=DriverManager.getConnection(isolated,user,password);Statement sql=data.createStatement()) {
          sql.execute("set search_path=ouf_onboarding,public");
          insert(sql,"object://managed-files/old");
          insert(sql,"object://elsewhere/old");
          flyway.target("102").load().migrate();
          assertThat(one(sql,"select count(*) from uploaded_file_expiry where counted_from>clock_timestamp()-interval '5 minutes' and state='WAITING'")).isEqualTo("1");
          insert(sql,"object://managed-files/new");
          insert(sql,"object://elsewhere/new"); // Not in the storage of the uploads: not ours to remove.
          assertThat(one(sql,"select string_agg(staging_ref||(counted_from=created_at)::text,',' order by staging_ref) from uploaded_file_expiry join managed_file_asset using(asset_id)"))
              .isEqualTo("object://managed-files/newtrue,object://managed-files/oldfalse");
        }
      } finally { admin.execute("drop database "+database+" with (force)"); }
    }
  }

  private static void insert(Statement sql,String ref) throws SQLException {
    sql.execute("insert into managed_file_asset(asset_id,staging_ref,content_hash,media_type,size_bytes,uploaded_by,retention_ref,created_at)"
        +" values(gen_random_uuid(),'"+ref+"','sha256:'||repeat('a',64),'text/csv',1,'author','retention://managed-files/30d',clock_timestamp()-interval '90 days')");
  }

  private static String one(Statement sql,String query) throws SQLException {
    try (ResultSet r=sql.executeQuery(query)) {
      assertThat(r.next()).isTrue();
      return r.getString(1);
    }
  }
}
