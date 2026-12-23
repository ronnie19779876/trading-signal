package org.jdkxx.trader.core.marketdata.quotes;

import static org.jdkxx.trader.domain.MarketSession.*;
import static org.jdkxx.trader.domain.PriceStatus.*;

import java.math.*;
import java.time.*;
import org.jdkxx.trader.domain.*;

/**
 * A Basic push has no per-session timestamp. Only changes within the same window are evidence when
 * the broker supplies a frozen global state.
 */
final class SessionQuotes {
  private SessionQuotes() {}

  private static Quote.SessionQuote part(Quote q, MarketSession s) {
    return switch (s) {
      case PRE -> q.preMarket();
      case AFTER -> q.afterMarket();
      case OVERNIGHT -> q.overnight();
      default -> null;
    };
  }

  private static boolean positive(BigDecimal p) {
    return p != null && p.signum() > 0;
  }

  private static boolean timed(Instant t, Instant from, Instant now) {
    return t != null && from != null && !t.isBefore(from) && !t.isAfter(now.plusSeconds(3));
  }

  private static boolean explicit(String state, MarketSession s) {
    if (state == null) return false;
    return switch (s) {
      case OVERNIGHT ->
          state.equals("OVERNIGHT") || state.equals("NightOpen") || state.equals("OVERNIGHT_BEGIN");
      case AFTER -> state.equals("AfterHoursBegin");
      case PRE -> state.equals("PreMarketBegin");
      default -> false;
    };
  }

  private static BigDecimal pct(BigDecimal diff, BigDecimal base) {
    return diff.multiply(BigDecimal.valueOf(100)).divide(base, 4, RoundingMode.HALF_UP);
  }

  static Quote resolve(Quote q, Quote old, SessionClock.View clock, boolean connected) {
    var s = clock.futuSession();
    var now = clock.serverTime();
    var start = clock.sessionStart();
    BigDecimal price = q.rthPrice(), ref = q.lastClose(), change = null, rate = null;
    Long volume = null;
    Instant confirmed = null;
    PriceStatus status = UNCONFIRMED;
    boolean current = timed(q.receivedAt(), start, now);
    var x = part(q, s);
    boolean extended = s == PRE || s == AFTER || s == OVERNIGHT;
    if (extended) ref = q.rthPrice();
    boolean sameClose =
        q.quoteTime() != null
            && clock.lastRegularTradeDate() != null
            && q.quoteTime()
                .atZone(SessionClock.ET)
                .toLocalDate()
                .equals(clock.lastRegularTradeDate())
            && !q.quoteTime().isAfter(now.plusSeconds(3));
    boolean zero = x != null && x.price() != null && x.price().signum() == 0 && x.volume() == 0;
    if (!connected) status = STALE;
    else if (q.suspended()) status = SUSPENDED;
    else if (!positive(price)) status = UNAVAILABLE;
    else if (!clock.calendarReady()) status = UNCONFIRMED;
    else if (s == RTH || s == CLOSED) {
      boolean valid = s == RTH ? current && timed(q.quoteTime(), start, now) : sameClose;
      if (valid) {
        status = s == RTH ? LIVE : FROZEN;
        volume = q.volume();
        confirmed = q.quoteTime();
        if (positive(ref)) {
          change = price.subtract(ref);
          rate = pct(change, ref);
        }
      }
    } else if (current && sameClose && (x == null || zero) && (s == AFTER || s == PRE)) {
      // Preserve the regular-day move until the first after-hours trade.
      status = NO_TRADE;
      volume = 0L;
      if (s == AFTER) {
        ref = q.lastClose();
        if (positive(ref)) {
          change = price.subtract(ref);
          rate = pct(change, ref);
        }
      } else {
        change = BigDecimal.ZERO;
        rate = BigDecimal.ZERO;
      }
    } else if (extended && current && x != null) {
      boolean comparable =
          old != null
              && old.session() == s
              && clock.sessionTradeDate().equals(old.sessionTradeDate())
              && timed(old.receivedAt(), start, now)
              && !old.suspended();
      var prev = comparable ? part(old, s) : null;
      boolean fresh =
          prev != null
              && (x.volume() > prev.volume()
                  || (x.volume() > 0
                      && x.volume() == prev.volume()
                      && positive(prev.price())
                      && positive(x.price())
                      && prev.price().compareTo(x.price()) != 0));
      boolean retained =
          prev != null
              && old.confirmedAt() != null
              && x.volume() >= prev.volume()
              && old.priceStatus() == LIVE;
      boolean explicit = explicit(q.marketState(), s) && x.volume() > 0 && sameClose;
      if (positive(x.price()) && (fresh || retained || explicit)) {
        status = LIVE;
        volume = x.volume();
        price = x.price();
        confirmed = fresh || !retained ? q.receivedAt() : old.confirmedAt();
        BigDecimal diff = price.subtract(ref), calculated = pct(diff, ref);
        boolean agrees =
            (x.change() == null
                    || x.change().subtract(diff).abs().compareTo(new BigDecimal("0.0001")) <= 0)
                && (x.changeRate() == null
                    || x.changeRate().subtract(calculated).abs().compareTo(new BigDecimal("0.001"))
                        <= 0);
        if (agrees && sameClose) {
          change = x.change() == null ? diff : x.change();
          rate = x.changeRate() == null ? calculated : x.changeRate();
        } else {
          ref = null;
          status = UNCONFIRMED;
        }
      } else if (zero && sameClose) {
        status = NO_TRADE;
        volume = 0L;
        change = BigDecimal.ZERO;
        rate = BigDecimal.ZERO;
      }
    }
    if (status == UNAVAILABLE) {
      price = null;
      ref = null;
    }
    if (status == UNCONFIRMED && (!extended || !sameClose)) ref = null;
    if (status == STALE) {
      price = q.price();
      ref = q.referenceClose();
      confirmed = q.confirmedAt();
    }
    return new Quote(
        q.instrument(),
        s,
        price,
        change,
        rate,
        q.open(),
        q.high(),
        q.low(),
        q.rthPrice(),
        q.lastClose(),
        ref,
        q.volume(),
        q.turnover(),
        q.preMarket(),
        q.afterMarket(),
        q.overnight(),
        q.quoteTime(),
        q.receivedAt(),
        q.suspended(),
        q.marketState(),
        status,
        clock.sessionTradeDate(),
        volume,
        confirmed);
  }
}
