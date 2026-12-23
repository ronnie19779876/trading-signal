package org.jdkxx.trader.gateway.ibkr;

import java.math.BigDecimal;
import java.time.*;
import org.jdkxx.trader.domain.*;
import org.jdkxx.trader.gateway.ibkr.mapper.IbkrAccounts;

/** One accumulator per market data subscription. No state crosses a resubscribe. */
final class IbkrPriceTicks {
  private final String id;
  private BigDecimal last, close;
  private Instant lastAt, tradeAt, closeAt, changedAt;
  // A timestamp can precede LAST. Only pair adjacent callbacks once, within this subscription.
  private static final Duration PAIR_WINDOW = Duration.ofMillis(100);
  private Instant pending, pendingAt, pairedAt;
  private boolean pendingDelayed, waiting;
  private Integer type;
  private Detail detail;
  private Instant ambiguousUntil;
  private Instant latestTrade;
  private PositionPrice.Evidence source = PositionPrice.Evidence.NONE;

  private record Detail(BigDecimal price, Instant trade, Instant received) {
    static Detail parse(String value, Instant now) {
      if (value == null || value.length() > 512) return null;
      var fields = value.split(";", -1);
      if (fields.length != 6) return null;
      try {
        var price = new BigDecimal(fields[0]);
        var time = Instant.ofEpochMilli(Long.parseLong(fields[2]));
        if (price.signum() <= 0
            || new BigDecimal(fields[1]).signum() <= 0
            || !time.isAfter(Instant.EPOCH)
            || time.isAfter(now.plusSeconds(2))) return null;
        return new Detail(price, time, now);
      } catch (NumberFormatException ex) {
        return null;
      }
    }
  }

  private boolean recentDetail(Instant now) {
    return detail != null
        && !now.isBefore(detail.received())
        && !now.isAfter(detail.received().plusMillis(500));
  }

  private boolean applyDetail() {
    if (lastDelayed
        || last == null
        || last.compareTo(detail.price()) != 0
        || (tradeAt != null && detail.trade().isBefore(tradeAt))) return false;
    latestTrade = tradeAt = detail.trade();
    pairedAt = detail.received();
    source = PositionPrice.Evidence.RT_TRADE_VOLUME;
    waiting = false;
    pending = pendingAt = null;
    detail = null;
    return true;
  }

  private void ambiguous(Instant now) {
    ambiguousUntil = now.plus(PAIR_WINDOW);
    waiting = false;
    pending = pendingAt = null;
  }

  private boolean blocked(Instant now) {
    return ambiguousUntil != null && !now.isAfter(ambiguousUntil);
  }

  private static boolean adjacent(Instant first, Instant second) {
    return first != null && !second.isBefore(first) && !second.isAfter(first.plus(PAIR_WINDOW));
  }

  private boolean lastDelayed, closeDelayed;

  IbkrPriceTicks(String id) {
    this.id = id;
  }

  PositionPrice accept(Object event, Instant now) {
    if (event instanceof IbkrAccounts.MarketDataTypeRow row) {
      if (type != null && type != row.type()) {
        last = null;
        close = null;
        lastAt = null;
        closeAt = null;
        latestTrade = tradeAt = null;
        changedAt = null;
        pending = pendingAt = pairedAt = null;
        waiting = false;
        detail = null;
        ambiguousUntil = null;
        source = PositionPrice.Evidence.NONE;
        lastDelayed = false;
        closeDelayed = false;
      }
      type = row.type();

    } else if (event instanceof IbkrAccounts.TradeDetailRow row) {
      var next = Detail.parse(row.value(), now);
      if (next == null
          || lastDelayed
          || (type != null && type != 1)
          || (latestTrade != null && next.trade().isBefore(latestTrade))
          || (detail != null && next.trade().isBefore(detail.trade()))) return null;
      detail = next;
      // A different print must not consume a pending timestamp for the next LAST.
      if (!applyDetail()) return null;
    } else if (event instanceof IbkrAccounts.TradeTimeRow t) {
      if (blocked(now)) return null;
      try {
        Instant time = Instant.ofEpochSecond(Long.parseLong(t.seconds()));
        if (time.getEpochSecond() <= 0 || time.isAfter(now.plusSeconds(2))) return null;
        if (latestTrade != null && time.getEpochSecond() < latestTrade.getEpochSecond())
          return null;
        if (source == PositionPrice.Evidence.RT_TRADE_VOLUME
            && tradeAt != null
            && time.getEpochSecond() <= tradeAt.getEpochSecond()
            && adjacent(pairedAt, now)) return null;
        if (adjacent(pendingAt, now)) {
          if (time.equals(pending) && pendingDelayed == t.delayed()) return null;
          ambiguous(now);
          return null;
        }
        if (waiting
            && (!recentDetail(now) || detail.trade().getEpochSecond() < time.getEpochSecond())
            && t.delayed() == lastDelayed
            && adjacent(lastAt, now)) {
          source = PositionPrice.Evidence.PRICE_FIRST;
          latestTrade = tradeAt = time;
          pairedAt = now;
          waiting = false;
        } else {
          pending = time;
          pendingAt = now;
          pendingDelayed = t.delayed();
          return null;
        }
      } catch (DateTimeException | NumberFormatException ignored) {
        return null;
      }
    } else if (event instanceof IbkrAccounts.TickRow tick) {
      int f = tick.field();
      BigDecimal p = IbkrAccounts.price(tick.price());
      if (p == null || p.signum() <= 0) return null;
      if (IbkrAccounts.isLast(f)) {
        boolean delayedTick = f == IbkrAccounts.TICK_DELAYED_LAST;
        boolean recent = recentDetail(now) && !delayedTick;
        // A strictly earlier second proves this detail cannot be the pending trade.
        // Equal-second price conflicts stay unpaired, even on an otherwise adjacent 45/4.
        boolean candidate =
            !blocked(now) && pendingDelayed == delayedTick && adjacent(pendingAt, now);
        if (recent
            && candidate
            && detail.trade().getEpochSecond() < pending.getEpochSecond()
            && detail.price().compareTo(p) != 0) recent = false;
        boolean paired = !recent && candidate;
        boolean changed = last == null || last.compareTo(p) != 0 || delayedTick != lastDelayed;
        if (changed && waiting && adjacent(lastAt, now)) {
          ambiguous(now);
          paired = false;
        }
        // Repeated LAST never creates a new waiting price or upgrades a prior session.
        if (changed) {
          source = paired ? PositionPrice.Evidence.LAST_TIMESTAMP : PositionPrice.Evidence.NONE;
          tradeAt = paired ? pending : null;
          if (paired) latestTrade = tradeAt;
          pairedAt = paired ? pendingAt : null;
        }
        waiting = changed && !paired && !blocked(now) && !recent;
        pending = pendingAt = null;
        if (close != null && delayedTick != closeDelayed) {
          close = null;
          closeAt = null;
          changedAt = null;
          closeDelayed = false;
        }
        last = p;
        lastAt = now;
        lastDelayed = delayedTick;
        if (recent) {
          if (!applyDetail() && changed) ambiguous(now);
        } else detail = null;
      } else if (IbkrAccounts.isClose(f)) {
        boolean d = f == IbkrAccounts.TICK_DELAYED_CLOSE;
        if (last != null && d != lastDelayed) return null;
        if (close != null && close.compareTo(p) != 0 && d == closeDelayed) changedAt = now;
        if (d != closeDelayed) changedAt = null;
        close = p;
        closeAt = now;
        closeDelayed = d;
      } else return null;
    } else return null;
    boolean delayed =
        lastDelayed
            || closeDelayed
            || Integer.valueOf(3).equals(type)
            || Integer.valueOf(4).equals(type);
    return new PositionPrice(
        Broker.IBKR,
        id,
        now,
        last,
        close,
        delayed,
        lastAt,
        tradeAt,
        closeAt,
        type,
        changedAt,
        pairedAt,
        source);
  }
}
