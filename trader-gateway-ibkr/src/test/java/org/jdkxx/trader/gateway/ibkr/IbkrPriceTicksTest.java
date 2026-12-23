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
}
