package org.jdkxx.trader.core.marketdata.jobs;

import java.time.*;

/** Absolute trading-day deadline. Retries share the original deadline. */
public record JobWindow(JobContext delegate, Clock clock, Instant end) implements JobContext {
  public long id() {
    return delegate.id();
  }

  public void progress(String text) {
    delegate.progress(text);
  }

  public void partial(String reason) {
    delegate.partial(reason);
  }

  public boolean cancelled() {
    return delegate.cancelled() || !clock.instant().isBefore(end);
  }

  public static boolean stop(JobContext ctx, long reserve) {
    return ctx.cancelled()
        || (ctx instanceof JobWindow w && !w.clock.instant().plusSeconds(reserve).isBefore(w.end));
  }

  public static Instant cap(JobContext ctx, Instant requested, long reserve) {
    if (ctx instanceof JobWindow w && w.end.minusSeconds(reserve).isBefore(requested))
      return w.end.minusSeconds(reserve);
    return requested;
  }
}
