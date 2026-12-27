package it.comune.trieste.ouf.onboarding.api;

import java.time.*;
import it.comune.trieste.ouf.onboarding.application.RowRetry;
import java.util.concurrent.atomic.AtomicBoolean;

/** One background observer per dependency. Requests and health probes only read its snapshot. */
final class StartupCheck {
  enum State { WAITING, READY, INVALID }
  private final AtomicBoolean busy = new AtomicBoolean();
  private final Clock clock;
  private final Runnable check;
  private final int refreshSeconds;
  private volatile State state = State.WAITING;
  private Instant due = Instant.MIN;
  private int step;

  StartupCheck(Clock clock, int refreshSeconds, Runnable check) {
    this.clock = clock;
    this.refreshSeconds = refreshSeconds;
    this.check = check;
  }

  State state() { return state; }

  void poll() {
    if (!busy.compareAndSet(false, true)) return;
    try {
      if (state == State.INVALID || clock.instant().isBefore(due)) return;
      check.run();
      step = 0;
      due = clock.instant().plusSeconds(refreshSeconds);
      state = State.READY;
    } catch (Waiting unavailable) {
      state = State.WAITING;
      due = clock.instant().plusSeconds(RowRetry.seconds(step));
      if (step < Integer.MAX_VALUE) step++;
      if (unavailable.until.isAfter(due)) due = unavailable.until;
    } catch (RuntimeException permanent) {
      state = State.INVALID;
      throw permanent;
    } finally {
      busy.set(false);
    }
  }

  static final class Waiting extends RuntimeException {
    final Instant until;
    Waiting() { this(Instant.MIN); }
    Waiting(Instant until) { this.until = until; }
  }
}
