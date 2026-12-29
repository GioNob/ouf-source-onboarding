package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.CsvResponseTime;
import it.comune.trieste.ouf.onboarding.application.ExcelTables;
import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector.Format;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;

/** Time spent in filters, receipt checks and request decoding belongs to the same call. */
final class OwnerWindow {
  private OwnerWindow() {}

  interface Intake<T> {
    T register(Path file,long size,String hash,ExcelTables.Reader excel,SpatialTables.Reader spatial) throws IOException;
  }

  private record Spool(Path file,ExcelTables.Reader excel,SpatialTables.Reader spatial) implements Closeable {
    @Override public void close() throws IOException {
      try(excel;spatial) { Files.deleteIfExists(file); }
    }
  }

  // Read only on the servlet thread. Once the worker takes ownership it also
  // owns cleanup, even if the request times out while a write is being reconciled.
  static <T> T upload(CsvResponseTime window,HttpServletRequest request,Format format,ExcelTables tables,
                      LongConsumer check,Intake<T> intake) throws IOException {
    window.requireTime();
    var file=Files.createTempFile("ouf-intake-",".upload");
    Spool spool;
    try {
      // Admission precedes the first byte. The two formats are mutually exclusive.
      spool=new Spool(file,tables!=null && format.excel()?tables.reserve():null,
          format.spatial()?SpatialTables.reserve():null);
    } catch(RuntimeException denied) {
      Files.deleteIfExists(file);
      throw denied;
    }
    var claimed=new AtomicBoolean();
    try {
      var digest=MessageDigest.getInstance("SHA-256");
      long count=0;
      try(var input=request.getInputStream();var output=Files.newOutputStream(file)) {
        byte[] chunk=new byte[64*1024];
        for(int n;(n=input.read(chunk))!=-1;) {
          window.requireTime();
          count+=n;
          check.accept(count);
          digest.update(chunk,0,n);
          output.write(chunk,0,n);
        }
      }
      long size=count;
      String hash="sha256:"+HexFormat.of().formatHex(digest.digest());
      return window.call(()->{
        if(!claimed.compareAndSet(false,true)) throw new IllegalStateException();
        try(spool) {
          window.requireTime();
          return intake.register(file,size,hash,spool.excel(),spool.spatial());
        } catch(IOException failure) { throw new UncheckedIOException(failure); }
      });
    } catch(UncheckedIOException failure) { throw failure.getCause(); }
    catch(NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    finally { if(claimed.compareAndSet(false,true)) spool.close(); }
  }

  // A synchronous THS adapter can make several calls on the servlet thread.
  // Detached work has its own explicit window, never a captured request.
  static Duration nested(Duration maximum,int outerSeconds) {
    var limit=CsvResponseTime.limit(maximum);
    if(org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
        instanceof org.springframework.web.context.request.ServletRequestAttributes current) {
      return new CsvResponseTime(CorrelationFilter.start(current.getRequest()),Duration.ofSeconds(outerSeconds)).remaining(limit);
    }
    return limit;
  }

  static Duration udpRead() { return nested(Duration.ofSeconds(25),25); }
  static CsvResponseTime ordinary(HttpServletRequest request) {
    return new CsvResponseTime(CorrelationFilter.start(request),Duration.ofSeconds(9));
  }
  static CsvResponseTime csv(HttpServletRequest request) {
    return new CsvResponseTime(CorrelationFilter.start(request),Duration.ofSeconds(29));
  }
}
