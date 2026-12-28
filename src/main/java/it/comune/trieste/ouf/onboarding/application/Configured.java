package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.springframework.http.HttpStatus;

/**
 * What one function takes from a file of the installation, read when it is needed and never at startup. While the file is
 * missing or cannot be read the function waits, and goes on by itself as soon as it can. A file that is there and is
 * wrong is an error of that function only. Neither the content nor the path is ever told.
 */
public final class Configured<T> {
  public enum State { READY, WAITING, INVALID }

  /** A component whose functions need a file. The health of the service reads their state. */
  public interface Owner { List<Configured<?>> configured(); }

  /** The file is there and cannot be used. The message is ours, so it can be told. */
  static final class Invalid extends RuntimeException {
    Invalid(String message) { super(message); }
  }

  /** There is something at that path, but it cannot be read. */
  private static final class Unreadable extends RuntimeException {}

  private static final int RETRY_SECONDS=60;
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(Configured.class);
  private final String function;
  private final Callable<T> source;
  private final boolean once;
  private volatile T kept;
  private volatile State told=State.READY;

  private Configured(String function,Callable<T> source,boolean once) {
    this.function=function;
    this.source=source;
    this.once=once;
  }

  /** Read again at every use: a replaced file is in force at once, and one that is taken away closes the function. */
  public static <T> Configured<T> each(String function,Callable<T> source) { return new Configured<>(function,source,false); }

  /** Kept after the first good reading, for what holds for the whole life of the service. */
  public static <T> Configured<T> once(String function,Callable<T> source) { return new Configured<>(function,source,true); }

  public String function() { return function; }

  public T get() {
    if (!once) return load();
    T current=kept;
    if (current!=null) return current;
    synchronized (this) {
      if (kept==null) kept=load();
      return kept;
    }
  }

  boolean current(T value) { return kept==value; }

  public synchronized T invalidate() {
    T old=kept;
    kept=null;
    return old;
  }

  public State state() {
    try { get(); }
    catch (DomainFailure reported) { return told; }
    return State.READY;
  }

  private T load() {
    T value;
    try { value=source.call(); }
    catch (Exception failure) {
      if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
      if (missing(failure)) {
        tell(State.WAITING,"-");
        throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_CONFIGURATION_WAIT",
            "Un file della configurazione non è ancora disponibile. La funzione riprende da sola.",
            Map.of("retryable",true,"retryAfter",RETRY_SECONDS,"function",function));
      }
      String cause=failure instanceof Invalid ours?ours.getMessage():"-";
      tell(State.INVALID,cause);
      throw new DomainFailure(HttpStatus.INTERNAL_SERVER_ERROR,"ONB_CONFIGURATION_INVALID",
          "Un file della configurazione non è valido."+("-".equals(cause)?"":" "+cause),
          Map.of("retryable",false,"function",function));
    }
    tell(State.READY,"-");
    return value;
  }

  // Only a change is written, not every attempt.
  private void tell(State now,String cause) {
    if (told==now) return;
    told=now;
    if (now==State.READY) LOG.info("CONFIGURATION_READY function={}",function);
    else LOG.warn("CONFIGURATION_{} function={} cause={}",now,function,cause);
  }

  static boolean missing(Throwable failure) {
    int depth=0;
    for (var cause=failure;cause!=null && depth++<16;cause=cause.getCause())
      if (cause instanceof FileSystemException || cause instanceof FileNotFoundException || cause instanceof Unreadable) return true;
    return false;
  }

  /** The text of a file, at most this long, without the spaces around it. */
  public static String text(Path file,int limit) {
    return new String(bytes(file,limit),StandardCharsets.UTF_8).strip();
  }

  public static byte[] bytes(Path file,int limit) {
    byte[] read;
    // An error of the file system, of any kind, says that it cannot be read now.
    try (var in=Files.newInputStream(file)) { read=in.readNBytes(limit+1); }
    catch (IOException unreadable) { throw new Unreadable(); }
    if (read.length>limit) throw new Invalid("Il file è troppo grande.");
    return read;
  }
}
