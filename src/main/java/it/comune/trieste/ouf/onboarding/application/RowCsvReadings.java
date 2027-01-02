package it.comune.trieste.ouf.onboarding.application;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * What one reading of an immutable file has already established, kept in the memory of this process only.
 * Losing a result is always allowed: the caller reads the file again. After a restart, on another replica
 * or with no memory left the work is slower, never different and never stopped.
 * Permissions, phase, version and catalog are not known here: every request checks them by itself.
 */
@Component
class RowCsvReadings {
  /** Everything the result depends on. Two different contents never share a key. */
  interface Key {
    /** The practice or the file that closes its results. */
    UUID owner();
  }

  interface Held {
    long bytes();
    /** Cell values are kept only while they are being used. Digests and counts may wait for a person. */
    boolean values();
  }

  /** READING has one reader and possibly others waiting for it. A CLOSED result is never served nor reopened. */
  enum State {
    READING, READY, CLOSED;

    State to(State next) {
      boolean legal=switch (this) {
        case READING -> next==READY || next==CLOSED;
        case READY -> next==CLOSED;
        case CLOSED -> false;
      };
      if (!legal) throw new IllegalStateException(this+" -> "+next);
      return next;
    }
  }

  private static final class Slot {
    final CompletableFuture<Held> result=new CompletableFuture<>();
    final long since;
    long used;
    long bytes;
    boolean values;
    State state=State.READING;

    Slot(long now) { since=used=now; }
  }

  private static final long OVERHEAD=1024;
  private final Map<Key,Slot> slots=new HashMap<>();
  private final long limit;
  private final Duration idle;
  private final Duration age;
  private final Duration wait;
  private final LongSupplier clock;
  private long used;

  @Autowired
  RowCsvReadings(@Value("${ouf.onboarding.row-model.csv-reading-max-bytes:268435456}") long maxBytes,
                 @Value("${ouf.onboarding.row-model.csv-reading-idle:PT5M}") Duration idle,
                 @Value("${ouf.onboarding.row-model.csv-reading-max-age:PT30M}") Duration age) {
    // A generous setting must not take the memory that the readings themselves need.
    this(Math.min(maxBytes,Runtime.getRuntime().maxMemory()/4),idle,age,Duration.ofSeconds(30),System::nanoTime);
  }

  RowCsvReadings(long limit,Duration idle,Duration age,Duration wait,LongSupplier clock) {
    if (limit<0 || !idle.isPositive() || !age.isPositive() || age.compareTo(Duration.ofDays(1))>0)
      throw new IllegalArgumentException("CSV_READING_LIMITS");
    this.limit=limit;
    this.idle=idle;
    this.age=age;
    this.wait=wait;
    this.clock=clock;
  }

  /** Without memory: whoever is built outside the container reads the file every time. */
  static RowCsvReadings none() {
    return new RowCsvReadings(0,Duration.ofMinutes(1),Duration.ofMinutes(1),Duration.ofSeconds(30),System::nanoTime);
  }

  /** The result already held, or the one of this reading. Concurrent requests for the same key share one reading. */
  <T extends Held> T read(Key key,Class<T> type,Supplier<T> reading) {
    Slot slot;
    boolean first;
    synchronized (this) {
      expire();
      slot=slots.get(key);
      first=slot==null;
      if (first) {
        slot=new Slot(clock.getAsLong());
        if (limit>0) slots.put(key,slot);
      }
      else slot.used=clock.getAsLong();
    }
    if (first) return load(key,slot,reading);
    try {
      return type.cast(slot.result.get(wait.toMillis(),TimeUnit.MILLISECONDS));
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException|TimeoutException missing) {
      // The other reading failed or is late. This one tells its own outcome.
    }
    return reading.get();
  }

  private <T extends Held> T load(Key key,Slot slot,Supplier<T> reading) {
    T value;
    try {
      value=reading.get();
    } catch (RuntimeException|Error failed) {
      synchronized (this) { close(key,slot); }
      slot.result.completeExceptionally(failed);
      throw failed;
    }
    synchronized (this) { settle(key,slot,value); }
    slot.result.complete(value);
    return value;
  }

  /** A result obtained elsewhere, by the same reading that the key describes. */
  synchronized void keep(Key key,Held value) {
    expire();
    if (limit==0 || slots.containsKey(key)) return;
    var slot=new Slot(clock.getAsLong());
    slots.put(key,slot);
    settle(key,slot,value);
    slot.result.complete(value);
  }

  // Nothing in use is dropped to make room: two large files would otherwise expel each other at every page.
  private void settle(Key key,Slot slot,Held value) {
    if (slot.state==State.CLOSED || slots.get(key)!=slot) return;
    long bytes=Math.addExact(value.bytes(),OVERHEAD);
    if (bytes>limit-used) {
      close(key,slot);
      return;
    }
    slot.state=slot.state.to(State.READY);
    slot.bytes=bytes;
    slot.values=value.values();
    slot.used=clock.getAsLong();
    used+=bytes;
  }

  private void close(Key key,Slot slot) {
    if (slot.state==State.CLOSED) return;
    slot.state=slot.state.to(State.CLOSED);
    used-=slot.bytes;
    slots.remove(key,slot);
  }

  private synchronized void closeIf(BiPredicate<Key,Slot> closing) {
    for (var entry:List.copyOf(slots.entrySet()))
      if (closing.test(entry.getKey(),entry.getValue())) close(entry.getKey(),entry.getValue());
  }

  void close(UUID owner) { closeIf((key,slot)->key.owner().equals(owner)); }

  void close(Key key) { closeIf((other,slot)->other.equals(key)); }

  /** Also a reading still in progress: its result will reach who asked for it, without being kept. */
  void closeValues(UUID owner) {
    closeIf((key,slot)->key.owner().equals(owner) && (slot.state==State.READING || slot.values));
  }

  @Scheduled(fixedDelay=5000)
  void expire() {
    long now=clock.getAsLong();
    closeIf((key,slot)->slot.state==State.READING?now-slot.since>wait.toNanos()
        :now-slot.since>age.toNanos() || slot.values && now-slot.used>idle.toNanos());
  }

  synchronized <K extends Key> List<K> keys(Class<K> type) {
    return slots.keySet().stream().filter(type::isInstance).map(type::cast).toList();
  }

  synchronized long usedBytes() { return used; }
}
