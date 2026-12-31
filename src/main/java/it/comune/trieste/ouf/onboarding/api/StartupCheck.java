package it.comune.trieste.ouf.onboarding.api;

import java.time.*;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import java.util.concurrent.atomic.AtomicBoolean;

/** One background observer per dependency. Requests can signal a miss but never perform I/O. */
final class StartupCheck {
  enum State { WAITING, READY, INVALID }
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(StartupCheck.class);
  private final AtomicBoolean busy = new AtomicBoolean();
  private final String name;
  private String reported = "";
  private final Clock clock;
  private final Runnable check;
  private final int refreshSeconds;
  private volatile Result result = new Result(State.WAITING, false, 0);
  private Instant due = Instant.MIN;
  private Instant earlyAllowed = Instant.MIN;
  private Instant retryAfter = Instant.MIN;
  private final AtomicBoolean requested = new AtomicBoolean();

  record Result(State state, boolean started, int failures) {}

  StartupCheck(Clock clock, int refreshSeconds, Runnable check) { this("DEPENDENCY", clock, refreshSeconds, check); }

  StartupCheck(String name, Clock clock, int refreshSeconds, Runnable check) {
    this.name = name;
    this.clock = clock;
    this.refreshSeconds = refreshSeconds;
    this.check = check;
  }

  State state() { return result.state(); }
  Result result() { return result; }
  void requestRefresh() { requested.set(true); }

  void poll() {
    if (!busy.compareAndSet(false, true)) return;
    try {
      var now = clock.instant();
      if (now.isBefore(retryAfter)) return;
      if (now.isBefore(due)) {
        if (result.failures()>=128 || now.isBefore(earlyAllowed) || !requested.getAndSet(false)) return;
        earlyAllowed = now.plusSeconds(30);
      } else {
        requested.set(false);
      }
      check.run();
      due = clock.instant().plusSeconds(refreshSeconds);
      result = new Result(State.READY, true, 0);
      report(State.READY, null);
    } catch (Waiting unavailable) {
      failed(State.WAITING, unavailable.until, unavailable);
    } catch (Invalid invalid) {
      failed(State.INVALID, invalid.until, invalid);
    } finally {
      busy.set(false);
    }
  }

  /** Said once for each change. Types only: a message may quote an address or a setting. */
  private void report(State state, Throwable failure) {
    var cause = failure;
    while (cause != null && cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
    String line = state + (cause == null ? "" : " cause=" + cause.getClass().getSimpleName());
    if (line.equals(reported) || state == State.READY && reported.isEmpty()) return;
    reported = line;
    if (state == State.READY) LOG.info("STARTUP_CHECK name={} state={}", name, line);
    else LOG.warn("STARTUP_CHECK name={} state={}", name, line);
  }

  // One local dependency status, cleared on the first successful check.
  private void failed(State state, Instant hint, RuntimeException failure) {
    report(state, failure);
    var now = clock.instant();
    var previous = result;
    due = now.plusSeconds(RowRetry.seconds(previous.failures()));
    retryAfter = hint;
    result = new Result(state, previous.started(), Math.min(128, previous.failures() + 1));
  }

  static final class Invalid extends IllegalStateException {
    final Instant until;
    Invalid() { this(Instant.MIN); }
    Invalid(Instant until) { this.until = until; }
    Invalid(Throwable cause) { super(cause); until = Instant.MIN; }
  }

  static final class Waiting extends RuntimeException {
    final Instant until;
    Waiting() { this(Instant.MIN); }
    Waiting(Instant until) { this.until = until; }
    Waiting(Throwable cause) { super(cause); until = Instant.MIN; }
  }
}
