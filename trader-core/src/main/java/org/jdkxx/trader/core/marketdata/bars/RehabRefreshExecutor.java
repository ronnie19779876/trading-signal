package org.jdkxx.trader.core.marketdata.bars;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jdkxx.trader.core.marketdata.jobs.JobContext;
import org.jdkxx.trader.gateway.MarketDataGateway;
import org.jdkxx.trader.gateway.NotConnectedException;
import org.jdkxx.trader.storage.marketdata.InstrumentRow;
import org.jdkxx.trader.storage.marketdata.RehabFactorRepository;
import org.slf4j.LoggerFactory;

/** Shared by automatic maintenance, catch-up, and explicit refreshes. */
record RehabRefreshExecutor(MarketDataGateway gateway, RehabFactorRepository factors, Clock clock) {
  enum StopReason {
    COMPLETED,
    DEADLINE,
    CANCELLED,
    RATE_LIMITED,
    GATEWAY_UNAVAILABLE,
    CONSECUTIVE_TIMEOUTS
  }

  record Result(
      int targets,
      int alreadyReady,
      int requested,
      int succeeded,
      int changed,
      int unchanged,
      int failed,
      int deferred,
      int retries,
      int rateLimited,
      int timeouts,
      long elapsedMillis,
      StopReason stopReason,
      String summary) {}

  private record Attempt(InstrumentRow row, boolean retry) {}

  Result run(
      JobContext ctx,
      Instant boundary,
      Collection<InstrumentRow> rows,
      Instant deadline,
      RehabPacer pacer) {
    long start = System.nanoTime();
    StopReason stop = StopReason.COMPLETED;

    var fetched =
        boundary == null
            ? java.util.Map.<Long, Instant>of()
            : factors.fetchedAt(rows.stream().map(InstrumentRow::id).toList());
    var queue = new ArrayDeque<Attempt>();
    for (var row : rows) {
      if (boundary == null || !fetched.getOrDefault(row.id(), Instant.MIN).isAfter(boundary))
        queue.add(new Attempt(row, false));
    }
    int due = queue.size(),
        ok = 0,
        changed = 0,
        limits = 0,
        timeouts = 0,
        consecutive = 0,
        retries = 0,
        requests = 0,
        disconnects = 0;
    long network = 0, db = 0;
    while (!queue.isEmpty() && !ctx.cancelled()) {
      var attempt = queue.remove();
      var row = attempt.row();
      try {
        if (!pacer.acquire(deadline, ctx::cancelled) || ctx.cancelled()) {
          stop = StopReason.DEADLINE;
          break;
        }
        if (attempt.retry()) retries++;
        requests++;
        long sent = System.nanoTime();
        java.util.List<org.jdkxx.trader.domain.RehabFactor> result;
        try {
          result =
              gateway
                  .rehab(
                      row.instrument(),
                      () -> !ctx.cancelled() && clock.instant().isBefore(deadline.minusSeconds(32)),
                      limits >= 2)
                  .get(30, TimeUnit.SECONDS);
        } finally {
          network += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent);
        }
        consecutive = 0;
        long writing = System.nanoTime();
        try {
          if (factors.replaceAll(row.id(), result)) changed++;
        } finally {
          db += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - writing);
        }
        ok++;
      } catch (InterruptedException interrupted) {
        stop = StopReason.CANCELLED;
        Thread.currentThread().interrupt();
        break;
      } catch (Exception failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) cause = cause.getCause();
        LoggerFactory.getLogger(RehabRefreshExecutor.class)
            .warn(
                "{} 复权失败 {}，第 {} 次，批次下界 {}",
                row.symbol(),
                cause.getClass().getSimpleName(),
                attempt.retry() ? 2 : 1,
                boundary);
        if (cause instanceof java.util.concurrent.CancellationException) {
          stop = ctx.cancelled() ? StopReason.CANCELLED : StopReason.DEADLINE;
          break;
        }
        if (cause instanceof TimeoutException
            || cause instanceof org.jdkxx.trader.gateway.RequestTimeoutException) {
          timeouts++;
          if (++consecutive >= 3) {
            stop = StopReason.CONSECUTIVE_TIMEOUTS;
            break;
          }
        } else consecutive = 0;
        if (DeepBackfillService.isRateLimited(failure)
            || cause instanceof org.jdkxx.trader.common.ratelimit.RateLimitExceededException) {
          if (++limits >= 3) {
            stop = StopReason.RATE_LIMITED;
            break;
          }
          pacer.limited(limits);
        } else if (cause instanceof NotConnectedException) {
          if (++disconnects >= 3) {
            stop = StopReason.GATEWAY_UNAVAILABLE;
            break;
          }
          pacer.limited(1);
        }
        if (!attempt.retry()) queue.add(new Attempt(row, true));
      }
      if (requests % 25 == 0) ctx.progress("复权成功 " + ok + "/" + due);
    }
    if (ctx.cancelled())
      stop =
          ctx instanceof org.jdkxx.trader.core.marketdata.jobs.JobWindow window
                  && !window.clock().instant().isBefore(window.end())
              ? StopReason.DEADLINE
              : StopReason.CANCELLED;
    if (ok < due) ctx.partial("复权失败或未执行 " + (due - ok) + " 只 " + stop);
    int requested = requests - retries;
    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    String summary =
        (requests > ok ? "[REHAB_WARNING] " : "")
            + "目标 "
            + rows.size()
            + "，已就绪 "
            + (rows.size() - due)
            + "，请求股票 "
            + (requests - retries)
            + "，成功 "
            + ok
            + "，变化 "
            + changed
            + "，未变 "
            + (ok - changed)
            + "，失败或未执行 "
            + (due - ok)
            + "，限频 "
            + limits
            + "，超时 "
            + timeouts
            + "，断线 "
            + disconnects
            + "，重试 "
            + retries
            + "，耗时(ms) 总计 "
            + elapsed
            + "，网关 "
            + network
            + "，写库 "
            + db
            + "，节流 "
            + (pacer.waitedMillis() - pacer.retryMillis())
            + "，退避 "
            + pacer.retryMillis()
            + "，停止原因 "
            + stop;
    return new Result(
        rows.size(),
        rows.size() - due,
        requested,
        ok,
        changed,
        ok - changed,
        requested - ok,
        due - requested,
        retries,
        limits,
        timeouts,
        elapsed,
        stop,
        summary);
  }
}
