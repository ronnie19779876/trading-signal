package org.jdkxx.trader.core.account;

import static org.jdkxx.trader.domain.MarketSession.*;
import static org.jdkxx.trader.domain.PriceStatus.*;

import java.time.Instant;
import org.jdkxx.trader.domain.*;

/** Price and reference are independent. Only their conjunction permits a change calculation. */
record HoldingPriceQuality(MarketSession session, PriceStatus status, boolean verified) {
  static HoldingPriceQuality assess(PositionPrice px, SessionClock.View view, boolean connected) {
    if (px == null || px.last() == null)
      return new HoldingPriceQuality(UNKNOWN, UNAVAILABLE, false);
    if (!connected) return new HoldingPriceQuality(UNKNOWN, STALE, false);
    int type = px.marketDataType() == null ? 0 : px.marketDataType();
    if (type == 4) return new HoldingPriceQuality(UNKNOWN, DELAYED_FROZEN, false);
    if (type == 2) return new HoldingPriceQuality(UNKNOWN, FROZEN, false);
    var s = view.ibkrSession();
    boolean delayed = px.delayed() || type == 3;
    boolean trade = inside(px.lastTradeAt(), view) && inside(px.tradeTimeReceivedAt(), view);
    // Price-first evidence remains ambiguous until the pairing window has closed.
    boolean stable =
        px.tradeEvidenceSource() != PositionPrice.Evidence.PRICE_FIRST
            || (px.tradeTimeReceivedAt() != null
                && !view.serverTime().isBefore(px.tradeTimeReceivedAt().plusMillis(100)));
    boolean verified =
        stable
            && view.calendarReady()
            && (inside(px.lastReceivedAt(), view)
                || px.tradeEvidenceSource() == PositionPrice.Evidence.RT_TRADE_VOLUME)
            && trade
            && type == 1
            && !delayed;
    return new HoldingPriceQuality(
        verified ? s : UNKNOWN,
        delayed ? DELAYED : verified ? LIVE : s == CLOSED ? FROZEN : UNCONFIRMED,
        verified && s != WEEKEND);
  }

  String reason(PositionPrice px, SessionClock.View v) {
    if (status != UNCONFIRMED) return status.name();
    if (!v.calendarReady()) return "CALENDAR";
    if (px.lastTradeAt() == null) return "NO_TRADE_TIME";
    if (v.ibkrStart() != null && px.lastTradeAt().isBefore(v.ibkrStart()))
      return "PREVIOUS_SESSION";
    return "INCOMPLETE";
  }

  private static boolean inside(Instant value, SessionClock.View view) {
    return view.ibkrStart() != null
        && value != null
        && !value.isBefore(view.ibkrStart())
        && !value.isAfter(view.serverTime().plusSeconds(2))
        && value.isBefore(view.nextTransition());
  }
}
