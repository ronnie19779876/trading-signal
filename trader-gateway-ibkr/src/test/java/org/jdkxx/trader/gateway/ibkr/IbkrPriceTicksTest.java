package org.jdkxx.trader.gateway.ibkr;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.*;
import java.time.*;
import java.util.*;
import org.jdkxx.trader.domain.*;
import org.jdkxx.trader.gateway.ibkr.mapper.IbkrAccounts.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class IbkrPriceTicksTest {
  Instant t = Instant.parse("2026-12-21T04:00:00Z");
  IbkrPriceTicks ticks = new IbkrPriceTicks("test");

  @Test
  void separateTimes() {
    ticks.accept(new MarketDataTypeRow(1), t);
    ticks.accept(new TickRow(4, 100), t);
    ticks.accept(new TradeTimeRow(Long.toString(t.getEpochSecond()), false), t);
    var p = ticks.accept(new TickRow(9, 98), t.plusSeconds(7));
    assertThat(p.lastReceivedAt()).isEqualTo(t);
    assertThat(p.lastTradeAt()).isEqualTo(t);
    assertThat(p.closeReceivedAt()).isEqualTo(t.plusSeconds(7));
    assertThat(p.closeChangedAt()).isNull();
    assertThat(ticks.accept(new TickRow(9, 99), t.plusSeconds(8)).closeChangedAt())
        .isEqualTo(t.plusSeconds(8));
    assertThat(ticks.accept(new TickRow(4, 101), t.plusSeconds(9)).lastTradeAt()).isNull();
    assertThat(ticks.accept(new MarketDataTypeRow(3), t.plusSeconds(10)).last()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"bad", "0", "-1", "9999999999"})
  void invalid(String seconds) {
    ticks.accept(new TickRow(4, 100), t);
    assertThat(ticks.accept(new TradeTimeRow(seconds, false), t)).isNull();
  }

  @Test
  void timestampBeforePriceIsConsumedOnce() {
    var time = new TradeTimeRow(Long.toString(t.getEpochSecond()), false);
    assertThat(ticks.accept(time, t)).isNull();
    var p = ticks.accept(new TickRow(4, 100), t.plusMillis(6));
    assertThat(p.lastTradeAt()).isEqualTo(t);
    assertThat(p.tradeTimeReceivedAt()).isEqualTo(t);
    assertThat(ticks.accept(new TickRow(4, 101), t.plusMillis(8)).lastTradeAt()).isNull();
    assertThat(ticks.accept(time, t.plusMillis(10)).lastTradeAt()).isEqualTo(t);
    ticks.accept(
        new TradeTimeRow(Long.toString(t.plusSeconds(1).getEpochSecond()), false),
        t.plusSeconds(1));
    assertThat(ticks.accept(new TickRow(4, 102), t.plusMillis(1005)).lastTradeAt())
        .isEqualTo(t.plusSeconds(1));
  }

  @Test
  void expiredOrMixedEvidenceIsDiscarded() {
    var time = new TradeTimeRow(Long.toString(t.getEpochSecond()), false);
    ticks.accept(time, t);
    assertThat(ticks.accept(new TickRow(4, 100), t.plusMillis(101)).lastTradeAt()).isNull();
    ticks.accept(time, t.plusMillis(300));
    assertThat(ticks.accept(new TickRow(68, 101), t.plusMillis(301)).lastTradeAt()).isNull();
    ticks.accept(new MarketDataTypeRow(1), t.plusSeconds(1));
    ticks.accept(time, t.plusSeconds(1));
    ticks.accept(new MarketDataTypeRow(3), t.plusSeconds(1));
    assertThat(ticks.accept(new TickRow(4, 103), t.plusSeconds(1)).lastTradeAt()).isNull();
  }

  @Test
  void staleDispatchCannotReachAReplacementSubscription() {
    List<Runnable> queue = new ArrayList<>();
    var subs = new IbkrSubscriptions(queue::add);
    List<Object> received = new ArrayList<>();
    subs.open(1, received::add);
    subs.item(1, "stale");
    subs.close(1);
    subs.open(1, received::add);
    subs.item(1, "fresh");
    queue.forEach(Runnable::run);
    assertThat(received).containsExactly("fresh");
  }

  private TradeDetailRow detail(double price, Instant time) {
    return new TradeDetailRow(price + ";5;" + time.toEpochMilli() + ";100;10;true");
  }

  @Test
  void replayRepeatedLastBeforeNewNightTrade() {
    ticks.accept(new MarketDataTypeRow(1), t);
    var previous = t.minusSeconds(3000);
    ticks.accept(new TradeTimeRow("" + previous.getEpochSecond(), false), t);
    ticks.accept(new TickRow(4, 82.5), t.plusMillis(2));
    var repeat = ticks.accept(new TickRow(4, 82.5), t.plusMillis(1000));
    assertThat(repeat.lastTradeAt()).isEqualTo(previous);
    assertThat(ticks.accept(new TradeTimeRow("" + t.getEpochSecond(), false), t.plusMillis(1010)))
        .isNull();
    assertThat(ticks.accept(new TickRow(4, 81.82), t.plusMillis(1011)).lastTradeAt()).isEqualTo(t);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 50, 100, 220, 499, 500})
  void sameEventBeforePrice(int ms) {
    ticks.accept(detail(100, t), t);
    var p = ticks.accept(new TickRow(4, 100), t.plusMillis(ms));
    assertThat(p.lastTradeAt()).isEqualTo(t);
    assertThat(p.tradeEvidenceSource()).isEqualTo(PositionPrice.Evidence.RT_TRADE_VOLUME);
  }

  @ParameterizedTest
  @ValueSource(ints = {501, 600, 1000})
  void staleDetailsIgnored(int ms) {
    ticks.accept(detail(100, t), t);
    assertThat(ticks.accept(new TickRow(4, 100), t.plusMillis(ms)).lastTradeAt()).isNull();
  }

  @Test
  void samePriceTradeDoesNotFabricateLastReceipt() {
    ticks.accept(new TickRow(4, 100), t);
    var p = ticks.accept(detail(100, t.plusSeconds(30)), t.plusSeconds(31));
    assertThat(p.lastReceivedAt()).isEqualTo(t);
    assertThat(p.lastTradeAt()).isEqualTo(t.plusSeconds(30));
    assertThat(ticks.accept(detail(100, t), t.plusSeconds(32))).isNull();
  }

  @Test
  void conflictingTradeDetailBlocksTimestampGuess() {
    ticks.accept(detail(726.55, t), t);
    ticks.accept(new TradeTimeRow("" + t.getEpochSecond(), false), t.plusMillis(210));
    var p = ticks.accept(new TickRow(4, 726.51), t.plusMillis(212));
    assertThat(p.lastTradeAt()).isNull();
    assertThat(p.last()).isEqualByComparingTo("726.51");
    assertThat(ticks.accept(detail(726.51, t), t.plusMillis(230)).lastTradeAt()).isEqualTo(t);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "bad",
        "1;1",
        "-1;1;123;0;0;true",
        "1;-1;123;0;0;false",
        "1;1;0;0;0;true",
        "1;1;9999999999999;0;0;true",
        "NaN;1;100;0;0;false"
      })
  void invalidDetail(String value) {
    ticks.accept(new TickRow(4, 1), t);
    assertThat(ticks.accept(new TradeDetailRow(value), t)).isNull();
  }

  @Test
  void ambiguousPricesAndAmbiguousTimesAreNotPaired() {
    ticks.accept(new TickRow(4, 100), t);
    ticks.accept(new TickRow(4, 101), t.plusMillis(2));
    assertThat(ticks.accept(new TradeTimeRow("" + t.getEpochSecond(), false), t.plusMillis(3)))
        .isNull();
    ticks.accept(new TradeTimeRow("" + t.getEpochSecond(), false), t.plusMillis(300));
    ticks.accept(
        new TradeTimeRow("" + t.minusSeconds(2).getEpochSecond(), false), t.plusMillis(302));
    assertThat(ticks.accept(new TickRow(4, 102), t.plusMillis(303)).lastTradeAt()).isNull();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void olderDetailCannotConsumeLaterTimestamp(boolean timeFirst) {
    var time = new TradeTimeRow("" + t.getEpochSecond(), false);
    if (timeFirst) ticks.accept(time, t);
    ticks.accept(detail(726.25, t.minusSeconds(1)), t.plusMillis(1));
    if (!timeFirst) ticks.accept(time, t.plusMillis(2));
    var result = ticks.accept(new TickRow(4, 726.26), t.plusMillis(4));
    assertThat(result.lastTradeAt()).isEqualTo(t);
    assertThat(result.tradeEvidenceSource()).isEqualTo(PositionPrice.Evidence.LAST_TIMESTAMP);
  }
}
