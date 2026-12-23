package org.jdkxx.trader.core.account;

import static org.jdkxx.trader.domain.MarketSession.*;
import static org.jdkxx.trader.domain.PriceStatus.*;

import java.time.Instant;
import org.jdkxx.trader.domain.*;

/** Use only IB evidence. A new CLOSE callback alone never refreshes LAST. */
record HoldingPriceQuality(MarketSession session, PriceStatus status, boolean referenceReady) {
  static HoldingPriceQuality assess(PositionPrice px, SessionClock.View view, boolean connected) {
    if (px == null || px.last() == null)
      return new HoldingPriceQuality(UNKNOWN, UNAVAILABLE, false);
    if (!connected) return new HoldingPriceQuality(UNKNOWN, STALE, false);
    int type = px.marketDataType() == null ? 0 : px.marketDataType();
    if (type == 4) return new HoldingPriceQuality(UNKNOWN, DELAYED_FROZEN, false);
    if (type == 2) return new HoldingPriceQuality(UNKNOWN, FROZEN, false);

    var s = view.ibkrSession();
    boolean delayed = px.delayed() || type == 3;
    boolean atSession = inside(px.lastReceivedAt(), view.ibkrStart(), view.serverTime());
    boolean trade = inside(px.lastTradeAt(), view.ibkrStart(), view.serverTime());
    boolean verified =
        atSession && (trade || (s == RTH && px.lastTradeAt() == null)) && (type == 1 || delayed);
    boolean ref =
        px.priorClose() != null
            && px.priorClose().signum() > 0
            && (s == RTH
                ? inside(px.closeReceivedAt(), view.lastRegularClose(), view.serverTime())
                : inside(px.closeChangedAt(), view.lastRegularClose(), view.serverTime()));
    return new HoldingPriceQuality(
        verified ? s : UNKNOWN,
        delayed ? DELAYED : verified ? LIVE : s == CLOSED ? FROZEN : UNCONFIRMED,
        verified && ref && s != WEEKEND);
  }

  private static boolean inside(Instant value, Instant start, Instant now) {
    return start != null
        && value != null
        && !value.isBefore(start)
        && !value.isAfter(now.plusSeconds(2));
  }
}
