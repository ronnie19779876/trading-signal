package org.jdkxx.trader.gateway.ibkr;

import com.ib.client.Contract;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.jdkxx.trader.domain.PositionPrice;
import org.jdkxx.trader.domain.QuoteRecovery;
import org.jdkxx.trader.domain.QuoteRecovery.*;
import org.jdkxx.trader.gateway.*;
import org.jdkxx.trader.gateway.ibkr.mapper.IbkrAccounts.*;

/** Dispatch-thread owner of per-position quotes. Only an incomplete stream has a timer. */
final class IbkrHoldingQuotes implements HoldingQuoteBook {
  enum Send {
    SENT,
    BUSY,
    FAILED
  }

  static final class Budget {
    private final Deque<Instant> global = new ArrayDeque<>();
    private final Map<String, Deque<Instant>> byContract = new HashMap<>();
    private long generation;
    private Object owner;
    private Instant lastStart;
    private final Map<String, Instant> cooling = new HashMap<>();

    Instant available(String key, Instant now) {
      while (!global.isEmpty() && !now.isBefore(global.getFirst().plusSeconds(60)))
        global.removeFirst();
      byContract
          .values()
          .removeIf(
              q -> {
                while (!q.isEmpty() && !now.isBefore(q.getFirst().plusSeconds(600)))
                  q.removeFirst();
                return q.isEmpty();
              });
      cooling.values().removeIf(until -> !now.isBefore(until));
      if (cooling.containsKey(key)) return cooling.get(key);
      var times = byContract.get(key);
      if (times != null && times.size() >= 4) return times.getFirst().plusSeconds(600);
      if (global.size() >= 12) return global.getFirst().plusSeconds(60);
      if (lastStart != null && now.isBefore(lastStart.plusSeconds(1)))
        return lastStart.plusSeconds(1);
      return null;
    }

    void sent(String key, Instant now) {
      lastStart = now;
      global.addLast(now);
      byContract.computeIfAbsent(key, k -> new ArrayDeque<>()).addLast(now);
    }
  }

  private final IbkrLiveAccount.Wire wire;
  private final Budget budget;
  private final Supplier<LiveAccountListener> listener;
  private final Map<String, Line> lines = new LinkedHashMap<>();

  IbkrHoldingQuotes(
      IbkrLiveAccount.Wire wire, Budget budget, Supplier<LiveAccountListener> listener) {
    this.wire = wire;
    this.budget = budget;
    this.listener = listener;
  }

  static boolean widespread(int missing, int total) {
    return missing >= 2 && missing * 4 >= total * 3;
  }

  private boolean groupMissing() {
    if (!wire.groupRecoveryAllowed()) return false;
    int missing = 0;
    for (var line : lines.values()) {
      // A connection rebuild would also reissue the restricted subscriptions.
      if (line.status == Status.RESTRICTED) return false;
      var s = line.stream;
      if (s != null
          && !s.rejected
          && s.price != null
          && !s.restricted()
          && Integer.valueOf(1).equals(s.price.marketDataType())
          && (s.price.last() == null || s.price.priorClose() == null)) missing++;
    }
    return widespread(missing, lines.size());
  }

  private Runnable cancelGroup;
  private long groupEpoch;

  private void assess() {
    wire.changed();
    if (!groupMissing()) {
      if (cancelGroup != null) cancelGroup.run();
      cancelGroup = null;
      groupEpoch++;
    } else if (cancelGroup == null) {
      long epoch = ++groupEpoch;
      cancelGroup =
          wire.later(
              Duration.ofSeconds(8),
              () -> {
                if (groupEpoch != epoch) return;
                cancelGroup = null;
                if (groupMissing()) wire.recoverGroup();
              });
    }
  }

  public void ensure(String key, Contract src) {
    if (lines.containsKey(key)) return;
    Line line = new Line(key, src);
    lines.put(key, line);
    line.send();
  }

  public int size() {
    return lines.size();
  }

  public void retain(Set<String> keys) {
    for (String id : List.copyOf(lines.keySet()))
      if (!keys.contains(id)) lines.remove(id).dispose(true);
    assess();
  }

  public void clear(boolean cancel) {
    for (Line line : lines.values()) line.dispose(cancel);
    lines.clear();
    if (cancelGroup != null) cancelGroup.run();
    cancelGroup = null;
    groupEpoch++;
  }

  private final class Line {
    final Object session = wire.sessionToken();
    final String key, symbol;
    final Contract contract = new Contract();
    Mode mode = Mode.ENHANCED;
    int attempt;
    long generation, dropped;
    Stream stream;
    Status status = Status.LOADING;
    Reason reason = Reason.NONE;
    Reason trigger = Reason.NONE;
    Runnable timer;
    long ticket;
    Instant next;
    boolean plainOnly;
    boolean newRound;

    Line(String key, Contract src) {
      this.key = key;
      symbol = src.symbol();
      contract.conid(Integer.parseInt(key));
      contract.exchange("SMART");
      contract.secType(src.getSecType());
      contract.currency(src.currency());
    }

    boolean current() {
      return lines.get(key) == this && session != null && session == wire.sessionToken();
    }

    void release() {
      if (budget.owner == this) budget.owner = null;
    }

    void unschedule() {
      ticket++;
      if (timer != null) timer.run();
      timer = null;
      next = null;
    }

    void delay(long millis, Runnable task) {
      unschedule();
      long epoch = ticket;
      next = wire.now().plusMillis(millis);
      timer =
          wire.later(
              Duration.ofMillis(millis),
              () -> {
                if (!current() || epoch != ticket) return;
                timer = null;
                next = null;
                task.run();
              });
    }

    void dispose(boolean cancel) {
      unschedule();
      release();
      if (stream != null) {
        int id = stream.id;
        stream = null;
        wire.close(id);
        if (cancel && session == wire.sessionToken())
          wire.unsubscribe("持仓行情", c -> c.cancelMktData(id));
      }
    }

    void publish() {
      assess();
      Stream s = stream;
      PositionPrice p = s == null ? null : s.price;
      listener
          .get()
          .onQuoteState(
              key,
              p,
              new QuoteRecovery(
                  symbol,
                  mode,
                  generation,
                  attempt,
                  s != null && s.last != null,
                  s != null && s.close != null,
                  s != null && s.timestamp != null,
                  s != null && s.detail,
                  s == null ? null : s.last,
                  s == null ? null : s.close,
                  s == null ? null : s.timestamp,
                  s == null ? null : s.firstDetail,
                  p == null ? PositionPrice.Evidence.NONE : p.tradeEvidenceSource(),
                  status,
                  reason,
                  next,
                  dropped));
    }

    void waitFor(Reason why, long ms, Runnable task) {
      status = Status.WAITING;
      reason = why;
      delay(ms, task);
      publish();
    }

    boolean acquire(Runnable task) {
      if (!wire.farmReady()) {
        release();
        waitFor(Reason.FARM, 2000, task);
        return false;
      }
      if (attempt == 0 && !wire.recoverySend(key)) return true;
      Instant now = wire.now();
      Instant available = budget.available(key, now);
      if (available != null || (budget.owner != null && budget.owner != this)) {
        release();
        waitFor(
            Reason.PACING,
            available == null ? 1000 : Math.max(1, Duration.between(now, available).toMillis()),
            task);
        return false;
      }
      budget.owner = this;
      return true;
    }

    void send() {
      if (!current() || !acquire(this::send)) return;
      int id = wire.nextId();
      Mode target = plainOnly || (!newRound && attempt >= 2) ? Mode.PLAIN : Mode.ENHANCED;
      var candidate = new Stream(id);
      wire.open(id, candidate);
      Send result =
          wire.tryQuote(
              session,
              c ->
                  c.reqMktData(
                      id, contract, target == Mode.PLAIN ? "" : "375", false, false, null));
      release();
      if (result != Send.SENT) wire.close(id);
      if (result == Send.BUSY) {
        waitFor(Reason.PACING, 1000, this::send);
        return;
      }
      if (attempt > 0 || wire.recoverySend(key)) {
        budget.sent(key, wire.now());
        wire.recoveredSend(key);
      }
      attempt = newRound ? 1 : attempt + 1;
      newRound = false;
      generation = ++budget.generation;
      mode = target;
      status = attempt == 1 ? Status.LOADING : Status.RECOVERING;
      if (result == Send.FAILED) reason = Reason.SEND_FAILED;
      else stream = candidate;
      delay(attempt == 1 ? 5000 : 10000, this::check);
      publish();
    }

    void check() {
      if (!current()) return;
      if (stream != null && !stream.rejected) {
        if (stream.complete()) return;
        if (stream.restricted()) {
          status = Status.RESTRICTED;
          reason = Reason.NON_REALTIME;
          publish();
          return;
        }
        reason = stream.missing();
        if (cancelGroup != null
            && groupMissing()
            && (reason == Reason.NO_LAST || reason == Reason.NO_CLOSE)) {
          delay(1000, this::check);
          return;
        }
      }
      if (attempt >= 3 && !newRound) {
        status = Status.COOLDOWN;
        budget.cooling.put(key, wire.now().plusSeconds(600));
        delay(
            600000,
            () -> {
              newRound = true;
              check();
            });
        publish();
        return;
      }
      if (!acquire(this::check)) return;
      if (stream != null) {
        int id = stream.id;
        Send result = wire.tryQuote(session, c -> c.cancelMktData(id));
        if (result != Send.SENT) {
          release();
          if (result == Send.BUSY) waitFor(Reason.PACING, 1000, this::check);
          else {
            status = Status.COOLDOWN;
            reason = Reason.SEND_FAILED;
            delay(600000, this::check);
            publish();
          }
          return;
        }
        wire.close(id);
        stream = null;
      }
      trigger = reason;
      status = Status.RECOVERING;
      delay(1000, this::send);
      publish();
    }

    private final class Stream implements IbkrSubscriptions.Handler {
      final int id;
      final Instant start = wire.now();
      IbkrPriceTicks ticks = new IbkrPriceTicks(key);
      PositionPrice price;
      Long last, close, timestamp, firstDetail;
      boolean detail, rejected;

      Stream(int id) {
        this.id = id;
      }

      boolean restricted() {
        return price != null
            && (price.delayed() || (price.marketDataType() != null && price.marketDataType() >= 2));
      }

      Reason missing() {
        if (price == null || !Integer.valueOf(1).equals(price.marketDataType()))
          return Reason.NO_TYPE;
        if (price.last() == null) return Reason.NO_LAST;
        if (price.priorClose() == null) return Reason.NO_CLOSE;
        if (price.lastTradeAt() == null)
          return timestamp == null && !detail ? Reason.NO_TIME : Reason.UNPAIRED;
        return Reason.NONE;
      }

      boolean complete() {
        return !restricted() && missing() == Reason.NONE;
      }

      @Override
      public void dropped() {
        if (current()) {
          dropped++;
          publish();
        }
      }

      @Override
      public void item(Object event) {
        if (!current() || stream != this || rejected) {
          dropped();
          return;
        }
        Instant now = wire.now();
        long elapsed = Math.max(0, Duration.between(start, now).toMillis());
        boolean changed = false;
        if (event instanceof TradeTimeRow && timestamp == null) {
          timestamp = elapsed;
          changed = true;
        }
        if (event instanceof TradeDetailRow && !detail) {
          detail = true;
          firstDetail = elapsed;
          changed = true;
        }
        var value = ticks.accept(event, now);
        if (value == null) {
          if (changed) publish();
          return;
        }
        price = value;
        if (value.last() != null && last == null) last = elapsed;
        if (value.priorClose() != null && close == null) close = elapsed;
        if (complete()) {
          unschedule();
          newRound = false;
          status =
              mode == Mode.PLAIN ? Status.DEGRADED : attempt == 1 ? Status.READY : Status.RECOVERED;
          reason = attempt == 1 ? Reason.NONE : trigger;
        } else if (restricted()) {
          unschedule();
          status = Status.RESTRICTED;
          reason = Reason.NON_REALTIME;
        } else if (timer == null) {
          status = Status.LOADING;
          reason = missing();
          delay(5000, Line.this::check);
        }
        publish();
      }

      @Override
      public void error(RequestRejectedException e) {
        if (!current() || stream != this || rejected) return;
        // 10167 may be followed by usable delayed ticks on this same stream.
        if (e.code() == 10167) {
          unschedule();
          status = Status.RESTRICTED;
          reason = Reason.NON_REALTIME;
          ticks = new IbkrPriceTicks(key);
          ticks.accept(new MarketDataTypeRow(3), wire.now());
          price = null;
          publish();
          return;
        }
        rejected = true;
        unschedule();
        price = null;
        if (mode == Mode.ENHANCED && (e.code() == 321 || e.code() == 10090)) {
          plainOnly = true;
          reason = Reason.REJECTED;
          check();
          return;
        }

        status = Status.RESTRICTED;
        reason =
            switch (e.code()) {
              case 354, 10089, 10090 -> Reason.PERMISSION;
              default -> Reason.REJECTED;
            };
        publish();
        listener.get().onLiveError("持仓行情", e);
      }
    }
  }
}
