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
  private Integer type;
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
        tradeAt = null;
        changedAt = null;
        lastDelayed = false;
        closeDelayed = false;
      }
      type = row.type();

    } else if (event instanceof IbkrAccounts.TradeTimeRow t) {
      if (lastAt == null || t.delayed() != lastDelayed) return null;
      try {
        Instant time = Instant.ofEpochSecond(Long.parseLong(t.seconds()));
        if (time.getEpochSecond() <= 0 || time.isAfter(now.plusSeconds(2))) return null;
        tradeAt = time;
      } catch (DateTimeException | NumberFormatException ignored) {
        return null;
      }
    } else if (event instanceof IbkrAccounts.TickRow tick) {
      int f = tick.field();
      BigDecimal p = IbkrAccounts.price(tick.price());
      if (p == null || p.signum() <= 0) return null;
      if (IbkrAccounts.isLast(f)) {
        boolean delayedTick = f == IbkrAccounts.TICK_DELAYED_LAST;
        if (last == null || last.compareTo(p) != 0 || delayedTick != lastDelayed) tradeAt = null;
        if (close != null && delayedTick != closeDelayed) {
          close = null;
          closeAt = null;
          changedAt = null;
          closeDelayed = false;
        }
        last = p;
        lastAt = now;
        lastDelayed = delayedTick;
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
        Broker.IBKR, id, now, last, close, delayed, lastAt, tradeAt, closeAt, type, changedAt);
  }
}
