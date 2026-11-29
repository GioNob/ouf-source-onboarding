package it.comune.trieste.ouf.geopackage;

import java.time.Duration;
import java.sql.SQLException;
import java.util.concurrent.Semaphore;

final class GeoPackageBudget implements AutoCloseable {
  private static final Semaphore READERS = new Semaphore(2);
  private static final long SQL_NANOS = Duration.ofSeconds(5).toNanos();
  private final long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
  private long sqlDeadline;
  private long sqlRemaining=SQL_NANOS;
  private String interruption;

  GeoPackageBudget() {
    if (!READERS.tryAcquire()) throw new GeoPackageReader.Failure("GPKG_READ_BUSY");
  }

  @FunctionalInterface
  interface Sql<T> { T run() throws SQLException; }

  <T> T execute(Sql<T> operation) throws SQLException {
    check(0);
    if(sqlRemaining<=0) throw GeoPackageReader.Failure.limit("gpkg.sqlite-time");
    long started=System.nanoTime();
    sqlDeadline=started+sqlRemaining;
    try {
      return operation.run();
    } finally {
      sqlRemaining-=System.nanoTime()-started;
      sqlDeadline=0;
      if(interruption==null && sqlRemaining<=0) interruption="gpkg.sqlite-time";
      check(0);
    }
  }

  int progress() {
    long now = System.nanoTime();
    if (Thread.currentThread().isInterrupted() || now - deadline >= 0) interruption = "gpkg.read-time";
    else if (sqlDeadline!=0 && now - sqlDeadline >= 0) interruption = "gpkg.sqlite-time";
    return interruption == null ? 0 : 1;
  }

  void check(long bytes) {
    if (interruption != null) throw GeoPackageReader.Failure.limit(interruption);
    if (Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0)
      throw GeoPackageReader.Failure.limit("gpkg.read-time");
    Runtime heap = Runtime.getRuntime();
    if (heap.maxMemory() - (heap.totalMemory() - heap.freeMemory()) < bytes + (8L << 20))
      throw GeoPackageReader.Failure.limit("gpkg.read-memory");
  }

  @Override public void close() { READERS.release(); }
}
