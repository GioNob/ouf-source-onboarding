package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One monotonic interval covers IAM, lock waits and the final decision. */
public final class MandateClock {
  @FunctionalInterface
  public interface Probe { boolean synchronizedAt(long nowMs); }

  static long project(long observedMs, long nanos) {
    require(nanos >= 0, CLOCK_UNVERIFIED);
    long elapsed = TimeUnit.NANOSECONDS.toMillis(nanos);
    require(observedMs <= Long.MAX_VALUE - elapsed, CLOCK_UNVERIFIED);
    return observedMs + elapsed;
  }

  private final LongSupplier wall;
  private final LongSupplier ticks;
  private final Probe probe;
  private final long skew;
  private final long lifetime;
  private long lastWall;

  MandateClock(LongSupplier wall, LongSupplier ticks, Probe probe, long skew, long lifetime) {
    this.wall = wall;
    this.ticks = ticks;
    this.probe = probe;
    this.skew = skew;
    this.lifetime = lifetime;
  }

  private synchronized long localTime() {
    long now = wall.getAsLong();
    require(now > 0 && now >= lastWall, CLOCK_UNVERIFIED);
    lastWall = now;
    return now;
  }

  Sample start() {
    var sample = new Sample(ticks.getAsLong(), localTime());
    sample.verify(null);
    return sample;
  }

  final class Sample {
    private final long start;
    private final long observed;
    private long previousWriter;
    private long gateway;
    private long earliest;
    private long latest;

    Sample(long start, long observed) {
      this.start = start;
      this.observed = observed;
    }

    long deadline() { return observed + lifetime; }

    long earliestMs() { return earliest; }

    void requireCertainDeadline(long expiresAtMs) {
      require(earliest >= expiresAtMs || latest < expiresAtMs, CLOCK_UNVERIFIED);
    }

    void gateway(long gatewayMs) {
      require(gatewayMs > 0 && Math.abs(gatewayMs - observed) <= skew, CLOCK_UNVERIFIED);
      gateway = gatewayMs;
    }

    long verify(Long writer) {
      long beforeProbe = localTime();
      boolean synchronizedNow;
      try {
        synchronizedNow = probe.synchronizedAt(beforeProbe);
      } catch (RuntimeException unavailable) {
        throw new Failure(CLOCK_UNVERIFIED);
      }
      require(synchronizedNow, CLOCK_UNVERIFIED);
      long local = localTime();
      long elapsed = ticks.getAsLong() - start;
      require(elapsed >= 0, CLOCK_UNVERIFIED);
      require(elapsed < TimeUnit.MILLISECONDS.toNanos(lifetime), RIGHTS_EVIDENCE_INVALID);
      long projected = project(observed, elapsed);
      require(Math.abs(local - projected) <= skew, CLOCK_UNVERIFIED);
      if (writer != null) {
        require(writer > 0 && writer >= previousWriter && Math.abs(local - writer) <= skew
            && Math.abs(projected - writer) <= skew, CLOCK_UNVERIFIED);
        previousWriter = writer;
      }
      earliest = Math.min(local, projected);
      if (writer != null) earliest = Math.min(earliest, writer);
      latest = Math.max(Math.max(local, projected), previousWriter);
      if (gateway != 0) {
        long gatewayNow = project(gateway, elapsed);
        if (writer != null) require(Math.abs(writer - gatewayNow) <= skew, CLOCK_UNVERIFIED);
        latest = Math.max(latest, gatewayNow);
      }
      require(latest < deadline(), RIGHTS_EVIDENCE_INVALID);
      return latest;
    }
  }
}
