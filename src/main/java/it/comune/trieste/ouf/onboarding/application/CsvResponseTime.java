package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;

/** One budget for the entire owner operation, even when it needs multiple catalog or file reads. */
public final class CsvResponseTime {
  // Leave a second of the owner window for serializing the answer.
  private final long deadline;
  private static final ThreadLocal<Long> ACTIVE=new ThreadLocal<>();

  public CsvResponseTime() { this(Duration.ofSeconds(29)); }
  CsvResponseTime(Duration budget) { this(System.nanoTime(),budget); }
  public CsvResponseTime(long start,Duration budget) {
    long end=start+budget.toNanos();
    Long parent=ACTIVE.get();
    deadline=parent!=null && end-parent>0?parent:end;
  }

  public void requireTime() {
    if(System.nanoTime()-deadline>=0) throw waiting();
  }

  public Duration remaining(Duration maximum) {
    return bounded(deadline,maximum);
  }

  public static Duration limit(Duration maximum) {
    var end=ACTIVE.get();
    return end==null?maximum:bounded(end,maximum);
  }

  private static Duration bounded(long end,Duration maximum) {
    long left=end-System.nanoTime();
    if(left<=0) throw waiting();
    return Duration.ofNanos(Math.min(left,maximum.toNanos()));
  }

  /** Only immutable inputs may cross this boundary. Never pass a servlet request or an open transaction. */
  public <T> T call(Supplier<T> operation) {
    requireTime();
    var task=new FutureTask<T>(()->{
      ACTIVE.set(deadline);
      try {
        check();
        return operation.get();
      } finally { ACTIVE.remove(); }
    });
    Thread.ofVirtual().name("csv-owner").start(task);
    try {
      var result=task.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
      requireTime();
      return result;
    } catch (ExecutionException failed) {
      throw propagate(failed);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw waiting();
    } catch (TimeoutException timeout) {
      throw waiting();
    } finally {
      if (!task.isDone()) task.cancel(true);
    }
  }

  /** Do not start another effect after an earlier step ignored interruption. */
  public static void check() {
    var end=ACTIVE.get();
    if (end!=null && System.nanoTime()-end>=0) throw waiting();
  }

  static long assessmentWait() {
    long limit=TimeUnit.SECONDS.toNanos(5);
    var end=ACTIVE.get();
    return end==null?limit:Math.min(limit,end-System.nanoTime()-TimeUnit.MILLISECONDS.toNanos(250));
  }

  static RuntimeException propagate(ExecutionException failed) {
    if (failed.getCause() instanceof RuntimeException error) return error;
    if (failed.getCause() instanceof Error error) throw error;
    return new IllegalStateException(failed.getCause());
  }

  private static DomainFailure waiting() {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT","CSV_SERVICE_WAIT",
        Map.of("retryable",true,"retryAfter",5));
  }
}
