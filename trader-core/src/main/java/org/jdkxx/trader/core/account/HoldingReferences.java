package org.jdkxx.trader.core.account;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.jdkxx.trader.domain.*;
import org.jdkxx.trader.domain.selection.SplitAdjustedBar;
import org.jdkxx.trader.gateway.*;
import org.slf4j.LoggerFactory;

/**
 * The monitor owns quote publication, conflict latching and request generations. Broker I/O always
 * occurs outside it. Only immutable snapshots escape.
 */
public final class HoldingReferences {
  public enum Status {
    CONFIRMED,
    PENDING,
    MISSING,
    MISMATCH,
    STALE
  }

  public enum Source {
    IBKR_CLOSE,
    IBKR_VERIFIED_CLOSE
  }

  public enum Basis {
    UNKNOWN,
    MATCHED,
    CONFLICT
  }

  public enum Reason {
    UNAVAILABLE,
    SETTLING,
    WAIT_CLOSE,
    CHECKING,
    VERIFIED,
    REUSED,
    BASIS_UNKNOWN,
    CONFLICT,
    PACING,
    TIMEOUT,
    INVALID_BAR,
    PERMISSION,
    FAILED,
    EXHAUSTED
  }

  record Result(
      BigDecimal value,
      Status status,
      Source source,
      Reason reason,
      Basis basis,
      Instant checkedAt,
      int retries,
      Instant next,
      Instant conflictSince) {}

  record Snapshot(PositionPrice price, QuoteRecovery recovery, Result reference) {}

  // Only IBKR SMART STK/USD RTH TRADES is admitted.
  private record Key(String conId, LocalDate day) {}

  private static final class State {
    BigDecimal history, verified;
    LocalDate verifiedFor;
    Instant checked, conflict, next;
    int sent, rechecks;
    Reason failure;
    boolean provisional;

    State(Instant now) {
      next = now.plusSeconds(15);
    }

    boolean exhausted() {
      return sent >= 8 || (conflict != null && rechecks >= 3);
    }
  }

  private record Request(Key key, State state, long generation, Instant started, boolean retry) {}

  private static final org.slf4j.Logger log = LoggerFactory.getLogger(HoldingReferences.class);
  private final Map<Key, State> states = new HashMap<>();
  private final Map<String, QuoteRecovery> recoveries = new HashMap<>();
  private final Map<String, PositionPrice> prices = new HashMap<>();
  private final ArrayDeque<Instant> budget = new ArrayDeque<>();
  private final Clock clock;
  private final PriceHistoryGateway gateway;
  private final Supplier<SessionClock.View> sessions;
  private Request active;
  private long generation;
  private long deferred, lastDurationMs;
  private Reason lastFailure;

  public record Diagnostics(
      String accountState,
      org.jdkxx.trader.domain.QuoteLink quoteLink,
      long rawCloses,
      long tradeTimes,
      int holdings,
      long verifiedPrices,
      long confirmedCloses,
      long missingTimes,
      long conflicts,
      long queued,
      boolean inFlight,
      long deferred,
      long lastDurationMs,
      Reason lastFailure,
      List<QuoteRecovery> quotes) {}

  synchronized Diagnostics diagnostics(
      List<LiveAccountService.LivePosition> rows,
      String accountState,
      org.jdkxx.trader.domain.QuoteLink link) {
    return new Diagnostics(
        accountState,
        link,
        rows.stream().filter(p -> p.rawClose() != null).count(),
        rows.stream().filter(p -> p.lastTradeAt() != null).count(),
        rows.size(),
        rows.stream().filter(p -> p.priceStatus() == PriceStatus.LIVE).count(),
        rows.stream().filter(p -> p.referenceStatus() == Status.CONFIRMED).count(),
        rows.stream().filter(p -> p.lastTradeAt() == null).count(),
        rows.stream().filter(p -> p.referenceStatus() == Status.MISMATCH).count(),
        rows.stream().filter(p -> p.referenceNextRetryAt() != null).count(),
        active != null,
        deferred,
        lastDurationMs,
        lastFailure,
        rows.stream()
            .map(LiveAccountService.LivePosition::quoteRecovery)
            .filter(Objects::nonNull)
            .toList());
  }

  HoldingReferences(
      Clock clock, PriceHistoryGateway gateway, Supplier<SessionClock.View> sessions) {
    this.clock = clock;
    this.gateway = gateway;
    this.sessions = sessions;
  }

  private static boolean eligible(Position p) {
    return p.broker() == Broker.IBKR
        && "USD".equals(p.currency())
        && "STK".equals(p.securityType())
        && p.brokerRef().matches("[1-9][0-9]{0,9}")
        && Long.parseLong(p.brokerRef()) <= Integer.MAX_VALUE;
  }

  private static boolean realtime(PositionPrice p) {
    return p != null
        && p.broker() == Broker.IBKR
        && !p.delayed()
        && Integer.valueOf(1).equals(p.marketDataType());
  }

  private static boolean valid(SessionClock.View v) {
    return v.calendarReady()
        && v.sessionTradeDate() != null
        && v.lastRegularTradeDate() != null
        && v.lastRegularClose() != null;
  }

  private static boolean settled(SessionClock.View v) {
    return !v.serverTime().isBefore(v.lastRegularClose().plusSeconds(900));
  }

  synchronized void reset() {
    generation++;
    prices.clear();
    recoveries.clear();
    for (State s : states.values())
      if (s.failure == Reason.PERMISSION) {
        s.failure = null;
        s.next = clock.instant().plusSeconds(15);
      }
  }

  synchronized void retain(Set<String> ids) {
    recoveries.keySet().retainAll(ids);
    if (active != null && !ids.contains(active.key.conId())) generation++;
    prices.keySet().retainAll(ids);
  }

  synchronized void update(String key, PositionPrice price, QuoteRecovery state) {
    recoveries.put(key, state);
    if (price == null) {
      if (prices.remove(key) != null && active != null && active.key.conId().equals(key))
        generation++;
    } else accept(price);
  }

  synchronized void accept(PositionPrice px) {
    var old = prices.put(px.brokerRef(), px);
    if (old != null
        && active != null
        && active.key.conId().equals(px.brokerRef())
        && (!Objects.equals(old.marketDataType(), px.marketDataType())
            || old.delayed() != px.delayed())) generation++;
    if (!realtime(px) || px.priorClose() == null) return;
    var v = sessions.get();
    if (valid(v)) check(states.get(new Key(px.brokerRef(), v.lastRegularTradeDate())), px, v);
  }

  private static boolean matches(BigDecimal a, BigDecimal b) {
    var eps = BigDecimal.valueOf(Math.min(0.0001, Math.ulp(a.floatValue())));
    return a.signum() > 0 && a.subtract(b).abs().compareTo(eps) <= 0;
  }

  private void check(State s, PositionPrice px, SessionClock.View v) {
    if (s == null || s.history == null || !realtime(px) || px.priorClose() == null || !settled(v))
      return;
    if (px.closeReceivedAt() == null
        || px.closeReceivedAt().isBefore(v.lastRegularClose())
        || px.closeReceivedAt().isAfter(v.serverTime().plusSeconds(2))) return;
    if (!matches(px.priorClose(), s.history)) {
      if (s.conflict == null) {
        s.conflict = clock.instant();
        s.next = s.conflict.plusSeconds(60);
        s.verified = null;
        log.warn("盈透前收冲突 {} {}", px.brokerRef(), v.lastRegularTradeDate());
      }
      return;
    }
    // A pre-overnight CLOSE may still belong to the previous corporate-action basis.
    if (v.sessionTradeDate().isAfter(v.lastRegularTradeDate())
        && px.closeReceivedAt()
            .isBefore(
                v.sessionTradeDate()
                    .minusDays(1)
                    .atTime(20, 0)
                    .atZone(SessionClock.ET)
                    .toInstant())) return;
    if (s.conflict != null) log.info("盈透前收冲突解除 {} {}", px.brokerRef(), v.lastRegularTradeDate());
    s.conflict = null;
    s.verified = px.priorClose();
    s.verifiedFor = v.sessionTradeDate();
    if (!s.provisional) s.next = null;
    s.failure = null;
  }

  synchronized Snapshot snapshot(Position p, SessionClock.View v, boolean connected) {
    var px = prices.get(p.brokerRef());
    var raw = px == null ? null : px.priorClose();
    Source source = raw == null ? null : Source.IBKR_CLOSE;
    if (!connected || !valid(v) || !eligible(p) || !realtime(px))
      return new Snapshot(
          px,
          recoveries.get(p.brokerRef()),
          new Result(
              raw, Status.STALE, source, Reason.UNAVAILABLE, Basis.UNKNOWN, null, 0, null, null));
    State s = states.get(new Key(p.brokerRef(), v.lastRegularTradeDate()));
    Status status = raw == null ? Status.MISSING : Status.PENDING;
    Reason reason = raw == null ? Reason.WAIT_CLOSE : Reason.CHECKING;
    Basis basis = Basis.UNKNOWN;
    if (!settled(v)) reason = Reason.SETTLING;
    else if (raw != null
        && (px.closeReceivedAt() == null || px.closeReceivedAt().isBefore(v.lastRegularClose()))) {
      status = Status.STALE;
      reason = Reason.WAIT_CLOSE;
    } else if (s != null) {
      if (s.conflict != null || (raw != null && s.history != null && !matches(raw, s.history))) {
        status = Status.MISMATCH;
        reason = Reason.CONFLICT;
        basis = Basis.CONFLICT;
      } else if (s.verified != null
          && v.sessionTradeDate().equals(s.verifiedFor)
          && (raw == null || matches(raw, s.verified))) {
        status = Status.CONFIRMED;
        basis = Basis.MATCHED;
        reason = raw == null ? Reason.REUSED : Reason.VERIFIED;
        if (raw == null) {
          raw = s.verified;
          source = Source.IBKR_VERIFIED_CLOSE;
        }
      } else if (s.history != null) reason = Reason.BASIS_UNKNOWN;
      if (status != Status.CONFIRMED && s.failure != null) reason = s.failure;
    }
    return new Snapshot(
        px,
        recoveries.get(p.brokerRef()),
        new Result(
            raw,
            status,
            source,
            reason,
            basis,
            s == null ? null : s.checked,
            s == null ? 0 : Math.max(0, s.sent - 1),
            s == null || s.exhausted() || (active != null && active.state == s) ? null : s.next,
            s == null ? null : s.conflict));
  }

  private int priority(PositionPrice px, State s, SessionClock.View v) {
    if (!HoldingPriceQuality.assess(px, v, true).verified()) return 3;
    if (s.conflict != null) return 2;
    if (s.history != null) return 4;
    return px.priorClose() == null ? 0 : 1;
  }

  private synchronized Request reserve(List<Position> ps) {
    var v = sessions.get();
    if (!valid(v) || !settled(v) || active != null) return null;
    var now = clock.instant();
    var day = v.lastRegularTradeDate();
    states.keySet().removeIf(k -> !day.equals(k.day()));
    while (!budget.isEmpty() && !budget.peekFirst().plusSeconds(600).isAfter(now))
      budget.removeFirst();
    Request best = null;
    int rank = Integer.MAX_VALUE;
    for (var p : ps) {
      var px = prices.get(p.brokerRef());
      if (!eligible(p) || !realtime(px)) continue;
      var k = new Key(p.brokerRef(), day);
      State s = states.computeIfAbsent(k, unused -> new State(now));
      if (s.next == null || s.exhausted() || now.isBefore(s.next)) continue;
      int r = now.isAfter(s.next.plusSeconds(60)) ? -1 : priority(px, s, v);
      if (best == null || r < rank || (r == rank && s.next.isBefore(best.state.next))) {
        rank = r;
        best = new Request(k, s, generation, now, s.conflict != null);
      }
    }
    if (best == null) return null;
    if (budget.size() >= 10
        || (!budget.isEmpty() && now.isBefore(budget.peekLast().plusSeconds(2)))) {
      deferred++;
      best.state.failure = Reason.PACING;
      best.state.next =
          budget.size() >= 10
              ? budget.peekFirst().plusSeconds(600)
              : budget.peekLast().plusSeconds(2);
      return null;
    }
    active = best;
    return best;
  }

  void poll(List<Position> ps) {
    Request r = reserve(ps);
    if (r == null) return;
    try {
      var pending = gateway.tryHoldingBar(Long.parseLong(r.key.conId()), r.key.day());
      if (pending.isEmpty()) {
        synchronized (this) {
          deferred++;
          r.state.failure = Reason.PACING;
          r.state.next = clock.instant().plusSeconds(15);
          active = null;
        }
        return;
      }
      synchronized (this) {
        budget.addLast(r.started);
        r.state.sent++;
        if (r.retry) r.state.rechecks++;
      }
      pending.get().whenComplete((bars, error) -> complete(r, bars, error));
    } catch (RuntimeException ex) {
      complete(r, null, ex);
    }
  }

  private static Reason failure(Throwable error) {
    if (error instanceof CompletionException) error = error.getCause();
    if (error instanceof TimeoutException || error instanceof RequestTimeoutException)
      return Reason.TIMEOUT;
    if (error instanceof RequestRejectedException e) {
      if (e.code() == 354
          || e.code() == 10089
          || e.code() == 10167
          || (e.code() == 162
              && String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("permission")))
        return Reason.PERMISSION;
      if (e.code() == 420
          || (e.code() == 162
              && String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("pacing")))
        return Reason.PACING;
    }
    return error == null ? Reason.INVALID_BAR : Reason.FAILED;
  }

  private synchronized void complete(Request r, List<SplitAdjustedBar> bars, Throwable error) {
    if (active != r) return;
    active = null;
    var v = sessions.get();
    var now = clock.instant();
    State s = r.state;
    var px = prices.get(r.key.conId());
    if (generation != r.generation
        || !valid(v)
        || !settled(v)
        || !v.lastRegularTradeDate().equals(r.key.day())
        || !realtime(px)) return;
    boolean ok =
        error == null
            && bars != null
            && bars.size() == 1
            && r.key.day().equals(bars.getFirst().tradeDate())
            && bars.getFirst().close().signum() > 0
            && bars.getFirst().volume() > 0;
    s.checked = now;
    lastDurationMs = Duration.between(r.started, now).toMillis();
    if (ok) {
      if (s.verified != null && !matches(s.verified, bars.getFirst().close())) {
        s.conflict = now;
      }
      s.history = bars.getFirst().close();
      s.failure = null;
      s.verified = null;
      s.provisional = now.isBefore(v.lastRegularClose().plusSeconds(1800));
      s.next = s.provisional ? v.lastRegularClose().plusSeconds(1800) : null;
      check(s, px, v);
    } else s.failure = failure(error);
    if (!ok) lastFailure = s.failure;
    if (!ok || s.conflict != null) {
      int n = r.retry ? s.rechecks : s.sent;
      long delay = n <= 1 ? 60 : n == 2 ? 300 : 1800;
      s.next = now.plusSeconds(delay);
      if (s.failure == Reason.PERMISSION) s.next = null;
      if (s.exhausted()) {
        s.failure = Reason.EXHAUSTED;
        s.next = null;
      }
    }
    log.info(
        "盈透前收合约 {} 日期 {} 结果 {} 请求次数 {} 耗时 {}ms 下次 {}",
        r.key.conId(),
        r.key.day(),
        s.failure != null ? s.failure : s.conflict != null ? "CONFLICT" : "RECEIVED",
        s.sent,
        Duration.between(r.started, now).toMillis(),
        s.next);
  }
}
