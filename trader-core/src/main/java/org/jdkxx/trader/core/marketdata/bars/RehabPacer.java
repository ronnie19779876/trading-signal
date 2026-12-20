package org.jdkxx.trader.core.marketdata.bars;

import java.time.Clock;
import java.time.Instant;

/** Used only on the serial job thread. Reserve a limiter window plus a full response timeout. */
final class RehabPacer {
  interface Sleep {
    void millis(long ms) throws InterruptedException;
  }

  private final Clock clock;
  private final Sleep sleep;
  private long next;
  private boolean started;
  private final java.util.function.LongSupplier nanos;
  private long spacing = 670;
  private long waited;
  private boolean backingOff;
  private long retryWait;

  RehabPacer(Clock clock, Sleep sleep) {
    this(clock, sleep, System::nanoTime);
  }

  RehabPacer(Clock clock, Sleep sleep, java.util.function.LongSupplier nanos) {
    this.nanos = nanos;
    this.clock = clock;
    this.sleep = sleep;
  }

  boolean acquire(Instant deadline, java.util.function.BooleanSupplier cancelled)
      throws InterruptedException {
    while (true) {
      long now = nanos.getAsLong();
      long wait = started ? Math.max(0, next - now) : 0;
      if (cancelled.getAsBoolean()
          || !clock.instant().plusNanos(wait).isBefore(deadline.minusSeconds(65))) return false;
      if (wait == 0) {
        started = true;
        backingOff = false;
        next = now + spacing * 1000000L;
        return true;
      }
      long ms = Math.min(200, Math.max(1, wait / 1000000L));
      sleep.millis(ms);
      waited += ms;
      if (backingOff) retryWait += ms;
    }
  }

  void limited(int count) {
    backingOff = true;
    if (count >= 2) spacing = 860;
    next = nanos.getAsLong() + 30000000000L;
  }

  long retryMillis() {
    return retryWait;
  }

  long waitedMillis() {
    return waited;
  }
}
