package org.jdkxx.trader.core.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.*;
import java.time.*;
import java.util.*;
import org.jdkxx.trader.domain.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class HoldingPriceQualityTest {
  static final Instant T = Instant.parse("2026-12-21T04:00:00Z");
  static final SessionClock CLOCK =
      new SessionClock(
          Map.of(
              LocalDate.parse("2026-12-18"),
              0,
              LocalDate.parse("2026-12-21"),
              0,
              LocalDate.parse("2026-12-22"),
              0),
          Map.of(),
          Set.of());

  @ParameterizedTest
  @CsvSource({"1,LIVE", "2,FROZEN", "3,DELAYED", "4,DELAYED_FROZEN", "0,UNCONFIRMED"})
  void types(int type, PriceStatus status) {
    var p =
        new PositionPrice(
            Broker.IBKR, "test", T, BigDecimal.TEN, BigDecimal.ONE, false, T, T, T, type, null);
    var q = HoldingPriceQuality.assess(p, CLOCK.view(T), true);
    assertThat(q.status()).isEqualTo(status);
    assertThat(q.verified()).isEqualTo(type == 1);
    assertThat(HoldingPriceQuality.assess(p, CLOCK.view(T), false).status())
        .isEqualTo(PriceStatus.STALE);
  }

  @Test
  void rollover() {
    var p =
        new PositionPrice(
            Broker.IBKR, "test", T, BigDecimal.TEN, BigDecimal.ONE, false, T, T, T, 1, T);
    assertThat(HoldingPriceQuality.assess(p, CLOCK.view(T), true).verified()).isTrue();
    assertThat(HoldingPriceQuality.assess(p, CLOCK.view(T.plusSeconds(18000)), true).verified())
        .isFalse();
  }

  @Test
  void boundarySeparatesCallbackReceiptTradeAndPrice() {
    var start = CLOCK.view(T).ibkrStart();
    var old = start.minusMillis(1);
    for (var p :
        List.of(
            new PositionPrice(
                Broker.IBKR,
                "test",
                start,
                BigDecimal.TEN,
                BigDecimal.ONE,
                false,
                start,
                start,
                start,
                1,
                null,
                old),
            new PositionPrice(
                Broker.IBKR,
                "test",
                start,
                BigDecimal.TEN,
                BigDecimal.ONE,
                false,
                start,
                old,
                start,
                1,
                null,
                start),
            new PositionPrice(
                Broker.IBKR,
                "test",
                start,
                BigDecimal.TEN,
                BigDecimal.ONE,
                false,
                old,
                start,
                start,
                1,
                null,
                start))) {
      assertThat(HoldingPriceQuality.assess(p, CLOCK.view(start), true).verified()).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "2026-12-21T14:30:00Z",
        "2026-12-21T09:00:00Z",
        "2026-12-21T01:00:00Z",
        "2026-12-21T21:00:00Z"
      })
  void noTimeNeverConfirms(String iso) {
    Instant at = Instant.parse(iso);
    var p = new PositionPrice(Broker.IBKR, "test", at, BigDecimal.TEN, BigDecimal.ONE, false);
    assertThat(HoldingPriceQuality.assess(p, CLOCK.view(at), true).verified()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "2026-12-21T14:30:00Z",
        "2026-12-21T09:00:00Z",
        "2026-12-21T01:00:00Z",
        "2026-12-21T21:00:00Z"
      })
  void samePriceDetailCanProveNewSession(String iso) {
    Instant at = Instant.parse(iso);
    var p =
        new PositionPrice(
            Broker.IBKR,
            "test",
            at,
            BigDecimal.TEN,
            BigDecimal.ONE,
            false,
            at.minusSeconds(60),
            at,
            at,
            1,
            null,
            at,
            PositionPrice.Evidence.RT_TRADE_VOLUME);
    assertThat(HoldingPriceQuality.assess(p, CLOCK.view(at), true).verified()).isTrue();
  }

  @Test
  void reversedPairWaitsUntilUnambiguous() {
    var px =
        new PositionPrice(
            Broker.IBKR,
            "test",
            T,
            BigDecimal.TEN,
            BigDecimal.ONE,
            false,
            T,
            T,
            T,
            1,
            null,
            T,
            PositionPrice.Evidence.PRICE_FIRST);
    assertThat(HoldingPriceQuality.assess(px, CLOCK.view(T.plusMillis(99)), true).verified())
        .isFalse();
    assertThat(HoldingPriceQuality.assess(px, CLOCK.view(T.plusMillis(100)), true).verified())
        .isTrue();
  }
}
