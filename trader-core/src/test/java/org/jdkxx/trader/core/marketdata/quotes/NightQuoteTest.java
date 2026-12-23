package org.jdkxx.trader.core.marketdata.quotes;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.*;
import java.time.*;
import java.util.*;
import org.jdkxx.trader.domain.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class NightQuoteTest {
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

  Instant now = T;
  QuoteCache cache = new QuoteCache(() -> CLOCK.view(now));
  Instrument id = Instrument.us("AAPL");

  Quote quote(int vol, int price, int diff) {
    return quote(vol, price, diff, "AfterHoursEnd", Instant.parse("2026-12-18T21:00:00Z"));
  }

  Quote quote(int vol, int price, int diff, String state, Instant close) {
    var night =
        vol < 0
            ? null
            : new Quote.SessionQuote(
                BigDecimal.valueOf(price), BigDecimal.valueOf(diff), null, vol);
    return new Quote(
        id,
        MarketSession.CLOSED,
        BigDecimal.TEN,
        null,
        null,
        null,
        null,
        null,
        BigDecimal.valueOf(100),
        BigDecimal.TEN,
        null,
        900,
        null,
        null,
        vol == -2 ? null : new Quote.SessionQuote(BigDecimal.TEN, null, null, 1),
        night,
        close,
        now,
        false,
        state,
        PriceStatus.UNCONFIRMED,
        null,
        null,
        null);
  }

  Quote latest() {
    return cache.get(id).orElseThrow();
  }

  @Test
  void frozenStateNeedsEvidence() {
    cache.accept(quote(8, 101, 1));
    assertThat(latest().change()).isNull();
    cache.accept(quote(8, 101, 1));
    assertThat(latest().priceStatus()).isEqualTo(PriceStatus.UNCONFIRMED);
    cache.accept(quote(9, 101, 1));
    var q = latest();
    assertThat(q.priceStatus()).isEqualTo(PriceStatus.LIVE);
    assertThat(q.price()).isEqualByComparingTo("101");
    assertThat(q.referenceClose()).isEqualByComparingTo("100");
    assertThat(q.changeRate()).isEqualByComparingTo("1");
    assertThat(q.volume()).isEqualTo(900);
    assertThat(q.sessionVolume()).isEqualTo(9);
    now = T.plusSeconds(3600);
    cache.accept(quote(9, 101, 1));
    assertThat(latest().confirmedAt()).isEqualTo(T);
    cache.accept(quote(10, 104, 2));
    assertThat(latest().change()).isNull();
    assertThat(latest().referenceClose()).isNull();
  }

  @Test
  void neverUseAfter() {
    cache.accept(quote(-1, 0, 0));
    assertThat(latest().price()).isEqualByComparingTo("100");
    assertThat(latest().changeRate()).isNull();
    cache.accept(quote(0, 0, 0));
    assertThat(latest().priceStatus()).isEqualTo(PriceStatus.NO_TRADE);
    assertThat(latest().changeRate()).isZero();
  }

  @Test
  void changesWithoutPush() {
    cache.accept(quote(1, 101, 1));
    cache.accept(quote(2, 101, 1));
    long v = cache.currentVersion();
    now = Instant.parse("2026-12-21T09:00:00Z");
    assertThat(cache.changedSince(v)).hasSize(1);
    assertThat(latest().session()).isEqualTo(MarketSession.PRE);
    assertThat(latest().changeRate()).isNull();
    assertThat(cache.totalPushes()).isEqualTo(2);
    cache.disconnected();
    assertThat(latest().priceStatus()).isEqualTo(PriceStatus.STALE);
    cache.connected();
    assertThat(cache.all()).isEmpty();
  }

  @Test
  void streamResetsOnRemoval() {
    try (var stream = new QuoteStreamService(cache, () -> "status", Duration.ofHours(1))) {
      cache.accept(quote(0, 0, 0));
      List<String> frames = new ArrayList<>();
      stream.register(
          new QuoteStreamService.Sink() {
            public void quotes(List<Quote> q) {
              frames.add("quotes");
            }

            public void reset() {
              frames.add("reset");
            }

            public void status(Object x) {}

            public void close() {}
          });
      cache.clear();
      cache.accept(quote(1, 102, 2));
      stream.tick();
      assertThat(frames).containsExactly("quotes", "reset", "quotes");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"NightOpen", "OVERNIGHT", "OVERNIGHT_BEGIN"})
  void confirmedByBroker(String state) {
    cache.accept(quote(5, 101, 1, state, Instant.parse("2026-12-18T21:00:00Z")));
    assertThat(latest().priceStatus()).isEqualTo(PriceStatus.LIVE);
  }

  @Test
  void staleCloseAndReorderedCallbacks() {
    var older = quote(5, 101, 1);
    now = T.plusSeconds(1);
    cache.accept(quote(6, 102, 2, "OVERNIGHT", Instant.parse("2026-12-17T21:00:00Z")));
    cache.accept(older);
    assertThat(latest().changeRate()).isNull();
    assertThat(latest().referenceClose()).isNull();
    assertThat(latest().receivedAt()).isEqualTo(now);
  }

  @Test
  void preAfterWithoutTrades() {
    now = Instant.parse("2026-12-21T09:00:00Z");
    cache.accept(quote(-2, 0, 0));
    assertThat(latest().changeRate()).isZero();
    now = Instant.parse("2026-12-21T21:00:01Z");
    cache.accept(quote(-2, 0, 0, "AfterHoursBegin", now));
    assertThat(latest().change()).isEqualByComparingTo("90");
    assertThat(latest().referenceClose()).isEqualByComparingTo("10");
  }
}
