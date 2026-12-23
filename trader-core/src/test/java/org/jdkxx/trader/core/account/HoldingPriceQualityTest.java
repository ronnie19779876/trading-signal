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
    assertThat(q.referenceReady()).isFalse();
    assertThat(HoldingPriceQuality.assess(p, CLOCK.view(T), false).status())
        .isEqualTo(PriceStatus.STALE);
  }

  @Test
  void rollover() {
    var p =
        new PositionPrice(
            Broker.IBKR, "test", T, BigDecimal.TEN, BigDecimal.ONE, false, T, T, T, 1, T);
    assertThat(HoldingPriceQuality.assess(p, CLOCK.view(T), true).referenceReady()).isTrue();
    assertThat(
            HoldingPriceQuality.assess(p, CLOCK.view(T.plusSeconds(18000)), true).referenceReady())
        .isFalse();
  }
}
