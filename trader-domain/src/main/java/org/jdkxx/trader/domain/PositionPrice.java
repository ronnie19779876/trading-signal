package org.jdkxx.trader.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/**
 * Latest price of a held instrument (lastPrice from IBKR market data reqMktData, the same source as
 * the "last price" in the IBKR app).
 *
 * <p>Measured (2026-09-19): the account has real-time market data permissions (marketDataType=1);
 * the last price is <b>not equal</b> to "market value ÷ quantity" from per-position P&amp;L (GOOG
 * 346.08 vs 344.41; IBKR values positions with a price of its own), so the current price must come
 * from market data and cannot be derived from market value. {@code priorClose} is the previous
 * close from market data (tick CLOSE), equal to the app's PRIOR CLOSE (GOOG 343.68, checked against
 * a screenshot on 09-19). Either may not have arrived yet (null). {@code delayed=true} means the
 * broker downgraded to delayed market data.
 */
public record PositionPrice(
    Broker broker,
    String brokerRef,
    Instant receivedAt,
    BigDecimal last,
    BigDecimal priorClose,
    boolean delayed,
    Instant lastReceivedAt,
    Instant lastTradeAt,
    Instant closeReceivedAt,
    Integer marketDataType,
    Instant closeChangedAt,
    Instant tradeTimeReceivedAt,
    Evidence tradeEvidenceSource) {
  public enum Evidence {
    LAST_TIMESTAMP,
    PRICE_FIRST,
    RT_TRADE_VOLUME,
    NONE
  }

  public PositionPrice(
      Broker broker,
      String brokerRef,
      Instant receivedAt,
      BigDecimal last,
      BigDecimal priorClose,
      boolean delayed,
      Instant lastReceivedAt,
      Instant lastTradeAt,
      Instant closeReceivedAt,
      Integer marketDataType,
      Instant closeChangedAt,
      Instant tradeTimeReceivedAt) {
    this(
        broker,
        brokerRef,
        receivedAt,
        last,
        priorClose,
        delayed,
        lastReceivedAt,
        lastTradeAt,
        closeReceivedAt,
        marketDataType,
        closeChangedAt,
        tradeTimeReceivedAt,
        lastTradeAt == null ? Evidence.NONE : Evidence.LAST_TIMESTAMP);
  }

  public PositionPrice(
      Broker broker,
      String brokerRef,
      Instant receivedAt,
      BigDecimal last,
      BigDecimal priorClose,
      boolean delayed,
      Instant lastReceivedAt,
      Instant lastTradeAt,
      Instant closeReceivedAt,
      Integer marketDataType,
      Instant closeChangedAt) {
    this(
        broker,
        brokerRef,
        receivedAt,
        last,
        priorClose,
        delayed,
        lastReceivedAt,
        lastTradeAt,
        closeReceivedAt,
        marketDataType,
        closeChangedAt,
        lastTradeAt == null ? null : receivedAt);
  }

  public PositionPrice(
      Broker broker,
      String brokerRef,
      Instant receivedAt,
      BigDecimal last,
      BigDecimal priorClose,
      boolean delayed) {
    this(
        broker,
        brokerRef,
        receivedAt,
        last,
        priorClose,
        delayed,
        last == null ? null : receivedAt,
        null,
        priorClose == null ? null : receivedAt,
        delayed ? 3 : 1,
        null);
  }

  public PositionPrice {
    Objects.requireNonNull(broker, "broker");
    Objects.requireNonNull(receivedAt, "receivedAt");
    if (brokerRef == null || brokerRef.isBlank()) {
      throw new IllegalArgumentException("brokerRef 不能为空");
    }
  }
}
