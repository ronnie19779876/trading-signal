package org.jdkxx.trader.gateway.futu.marketdata;

import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Last check inside the SDK send callback. Only rehab senders share this monitor. Spacing from the
 * end of the preceding send also caps any 30-second window at 45. Manual calls share the tighter
 * cap so they cannot consume the reserved headroom.
 */
final class RehabSendGate {
  private final LongSupplier nanos;
  private final java.util.function.LongConsumer pause;
  private long last;
  private boolean started;

  RehabSendGate() {
    this(System::nanoTime, LockSupport::parkNanos);
  }

  RehabSendGate(LongSupplier nanos, java.util.function.LongConsumer pause) {
    this.nanos = nanos;
    this.pause = pause;
  }

  synchronized int send(BooleanSupplier allowed, boolean slow, IntSupplier sdk) {
    long spacing = slow ? 860_000_000L : 670_000_000L;
    while (true) {
      if (Thread.currentThread().isInterrupted() || !allowed.getAsBoolean())
        throw new CancellationException("复权发送取消或已到截止时间");
      long left = spacing - (nanos.getAsLong() - last);
      if (!started || left <= 0) break;
      pause.accept(Math.min(left, 50_000_000L));
    }
    try {
      return sdk.getAsInt();
    } finally {
      last = nanos.getAsLong();
      started = true;
    }
  }
}
