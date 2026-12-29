package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;

/** One budget for the entire owner operation, even when it needs multiple catalog or file reads. */
public final class CsvResponseTime {
  // Leave a second of the 30 s owner window for serializing the answer.
  private final long deadline;
  private static final ThreadLocal<Long> ACTIVE=new ThreadLocal<>();

  public CsvResponseTime() { this(Duration.ofSeconds(29)); }
  CsvResponseTime(Duration budget) { deadline=System.nanoTime()+budget.toNanos(); }

  /** Only immutable inputs may cross this boundary. Never pass a servlet request or an open transaction. */
  public <T> T call(Supplier<T> operation) {
    var task=new FutureTask<T>(()->{
      ACTIVE.set(deadline);
      try {
        check();
        return operation.get();
      } finally { ACTIVE.remove(); }
    });
    Thread.ofVirtual().name("csv-owner").start(task);
    try {
      return task.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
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

  static void check() {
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
