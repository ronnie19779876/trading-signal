package org.jdkxx.trader.core.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.jdkxx.trader.core.account.HoldingReferences.Status.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.jdkxx.trader.domain.*;
import org.jdkxx.trader.domain.selection.SplitAdjustedBar;
import org.jdkxx.trader.gateway.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class HoldingReferencesTest {
  private final Instant t = Instant.parse("2026-12-23T01:16:35Z");
  private final LocalDate day = LocalDate.parse("2026-12-22");
  private final SessionClock calendar =
      new SessionClock(
          Map.of(
              day.minusDays(1),
              0,
              day,
              0,
              day.plusDays(1),
              0,
              day.plusDays(2),
              1,
              day.plusDays(6),
              0,
              day.plusDays(7),
              0),
          Map.of(),
          Set.of());
  private final LiveAccountServiceTest.MutableClock clock =
      new LiveAccountServiceTest.MutableClock(t);
  private final PriceHistoryGateway gateway = mock(PriceHistoryGateway.class);
  private final HoldingReferences cache =
      new HoldingReferences(clock, gateway, () -> calendar.view(clock.instant()));
  private final Position p = position(42);

  private Position position(int id) {
    return new Position(
        Broker.IBKR, "TEST", "" + id, "SPY", "SPY", "STK", null, null, "USD", BigDecimal.ONE, null);
  }

  private void quote(int id, String close) {
    var now = clock.instant();
    cache.accept(
        new PositionPrice(
            Broker.IBKR,
            "" + id,
            now,
            new BigDecimal("728.90"),
            close == null ? null : new BigDecimal(close),
            false,
            now,
            now,
            now,
            1,
            null));
  }

  private List<SplitAdjustedBar> bars(LocalDate d, String close) {
    return List.of(new SplitAdjustedBar(d, null, null, null, new BigDecimal(close), 10));
  }

  private void stub(String close) {
    when(gateway.tryHoldingBar(42, day))
        .thenReturn(Optional.of(CompletableFuture.completedFuture(bars(day, close))));
  }

  private void poll(long seconds) {
    clock.now = t.plusSeconds(seconds);
    cache.poll(List.of(p));
  }

  private HoldingReferences.Result ref() {
    return cache.snapshot(p, calendar.view(clock.instant()), true).reference();
  }

  private void warm(String raw) {
    stub("728.70");
    quote(42, raw);
    poll(0);
    poll(14);
    verifyNoInteractions(gateway);
    poll(15);
  }

  @Test
  void coldStartRequiresMatchingBasis() {
    warm(null);
    assertThat(ref().status()).isEqualTo(MISSING);
    assertThat(ref().value()).isNull();
    quote(42, "728.700012");
    assertThat(ref().status()).isEqualTo(CONFIRMED);
    cache.reset();
    quote(42, null);
    assertThat(ref().source()).isEqualTo(HoldingReferences.Source.IBKR_VERIFIED_CLOSE);
    assertThat(ref().value()).isEqualByComparingTo("728.700012");
    assertThat(cache.snapshot(p, calendar.view(t), false).reference().status()).isEqualTo(STALE);
    clock.now = t.plusSeconds(86400);
    assertThat(ref().value()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"728.71", "364.35", "1457.4", "728.45", "700", "728.699"})
  void conflictBeforeNextPollSurvivesReset(String close) {
    warm("728.70");
    quote(42, close);
    cache.reset();
    quote(42, null);
    assertThat(ref().status()).isEqualTo(MISMATCH);
    assertThat(ref().value()).isNull();
    quote(42, "728.70");
    assertThat(ref().status()).isEqualTo(CONFIRMED);
  }

  @Test
  void retriesBackOffAndRejectWrongDate() {
    quote(42, "728.7");
    when(gateway.tryHoldingBar(42, day))
        .thenReturn(Optional.of(CompletableFuture.completedFuture(bars(day.minusDays(1), "728.7"))))
        .thenReturn(Optional.of(CompletableFuture.failedFuture(new TimeoutException())))
        .thenReturn(Optional.of(CompletableFuture.completedFuture(List.of())))
        .thenReturn(Optional.of(CompletableFuture.completedFuture(bars(day, "728.70"))));
    for (long n : new long[] {0, 15, 74, 75, 374, 375, 2174}) poll(n);
    verify(gateway, times(3)).tryHoldingBar(42, day);
    assertThat(ref().status()).isEqualTo(PENDING);
    poll(2175);
    assertThat(ref().status()).isEqualTo(CONFIRMED);
  }

  @Test
  void conflictRechecksAreBounded() {
    warm("700");
    for (long n : new long[] {75, 140, 500, 3000, 7000}) poll(n);
    verify(gateway, times(4)).tryHoldingBar(42, day);
    assertThat(ref().status()).isEqualTo(MISMATCH);
    assertThat(ref().next()).isNull();
  }

  @Test
  void correctedHistoryRecovers() {
    warm("700");
    stub("700");
    poll(75);
    assertThat(ref().status()).isEqualTo(CONFIRMED);
  }

  @Test
  void permissionWaitsForReconnect() {
    quote(42, "728.70");
    when(gateway.tryHoldingBar(42, day))
        .thenReturn(
            Optional.of(
                CompletableFuture.failedFuture(
                    new RequestRejectedException(Broker.IBKR, 354, "permission"))));
    poll(0);
    poll(15);
    poll(1000);
    verify(gateway, times(1)).tryHoldingBar(42, day);
    cache.reset();
    quote(42, "728.70");
    stub("728.70");
    poll(1015);
    assertThat(ref().status()).isEqualTo(CONFIRMED);
  }

  @Test
  void eightActualFailuresPerDay() {
    quote(42, "728.70");
    when(gateway.tryHoldingBar(42, day))
        .thenReturn(Optional.of(CompletableFuture.failedFuture(new TimeoutException())));
    for (int n = 0; n <= 10; n++) poll(n * 1800);
    verify(gateway, times(8)).tryHoldingBar(42, day);
    assertThat(ref().reason()).isEqualTo(HoldingReferences.Reason.EXHAUSTED);
  }

  @ParameterizedTest
  @ValueSource(strings = {"reset", "removed", "nextDay", "type", "newClose"})
  void inFlightResultsRespectLatestEvidence(String action) {
    var f = new CompletableFuture<List<SplitAdjustedBar>>();
    when(gateway.tryHoldingBar(42, day)).thenReturn(Optional.of(f));
    quote(42, "728.7");
    poll(0);
    poll(15);
    poll(18);
    verify(gateway, times(1)).tryHoldingBar(42, day);
    switch (action) {
      case "reset" -> cache.reset();
      case "removed" -> cache.retain(Set.of());
      case "nextDay" -> clock.now = t.plusSeconds(86400);
      case "type" ->
          cache.accept(new PositionPrice(Broker.IBKR, "42", t, BigDecimal.ONE, null, true));
      case "newClose" -> quote(42, "700");
    }
    f.complete(bars(day, "728.7"));
    if (action.equals("newClose")) assertThat(ref().status()).isEqualTo(MISMATCH);
    else {
      quote(42, "728.7");
      assertThat(ref().status()).isNotEqualTo(CONFIRMED);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"2026-12-22T21:00:00Z", "2026-12-24T18:00:00Z"})
  void settleAndDoubleCheck(String iso) {
    Instant end = Instant.parse(iso);
    LocalDate d = end.atZone(SessionClock.ET).toLocalDate();
    when(gateway.tryHoldingBar(42, d))
        .thenReturn(Optional.of(CompletableFuture.completedFuture(bars(d, "100"))));
    clock.now = end;
    quote(42, "100");
    cache.poll(List.of(p));
    clock.now = end.plusSeconds(899);
    cache.poll(List.of(p));
    verifyNoInteractions(gateway);
    for (long n : new long[] {900, 915, 1800}) {
      clock.now = end.plusSeconds(n);
      cache.poll(List.of(p));
    }
    verify(gateway, times(2)).tryHoldingBar(42, d);
  }

  @Test
  void budgetAndFairProgressForTwentyHoldings() {
    List<Position> ps = new ArrayList<>();
    for (int n = 1; n <= 20; n++) {
      ps.add(position(n));
      quote(n, "100");
    }
    when(gateway.tryHoldingBar(anyLong(), eq(day)))
        .thenReturn(Optional.of(CompletableFuture.completedFuture(bars(day, "100"))));
    for (int n = 0; n <= 650; n++) {
      clock.now = t.plusSeconds(n);
      cache.poll(ps);
      if (n == 600) verify(gateway, times(10)).tryHoldingBar(anyLong(), eq(day));
    }
    for (int n = 1; n <= 20; n++) verify(gateway, times(1)).tryHoldingBar(n, day);
  }

  @Test
  void permitsDeniedAreNotAttempts() {
    quote(42, "100");
    poll(0);
    for (int n = 1; n <= 12; n++) poll(n * 16);
    stub("100");
    poll(215);
    assertThat(ref().status()).isEqualTo(CONFIRMED);
    assertThat(ref().retries()).isZero();
  }

  @Test
  void firstTimeoutAllowsNextAndKeepsOnlyOneInFlight() {
    var slow = new CompletableFuture<List<SplitAdjustedBar>>();
    var ps = List.of(p, position(43));
    quote(42, "100");
    quote(43, "100");
    when(gateway.tryHoldingBar(42, day)).thenReturn(Optional.of(slow));
    when(gateway.tryHoldingBar(43, day))
        .thenReturn(Optional.of(CompletableFuture.completedFuture(bars(day, "100"))));
    for (int n : new int[] {0, 15, 17, 20, 25, 29}) {
      clock.now = t.plusSeconds(n);
      cache.poll(ps);
    }
    verify(gateway, never()).tryHoldingBar(43, day);
    clock.now = t.plusSeconds(30);
    slow.completeExceptionally(new RequestTimeoutException(Broker.IBKR, "test"));
    cache.poll(ps);
    assertThat(ref().reason()).isEqualTo(HoldingReferences.Reason.TIMEOUT);
    assertThat(
            cache.snapshot(ps.getLast(), calendar.view(clock.instant()), true).reference().status())
        .isEqualTo(CONFIRMED);
  }

  @Test
  void reconnectTenTimesUsesOnlyVerifiedSameDayClose() {
    warm("728.70");
    for (int n = 0; n < 10; n++) {
      cache.reset();
      quote(42, null);
      poll(16 + 2 * n);
      assertThat(ref().status()).isEqualTo(CONFIRMED);
    }
    verify(gateway, times(1)).tryHoldingBar(42, day);
  }

  @Test
  void dateRolloverRetainsNightButDoesNotReusePriorBasis() {
    warm("728.70");
    clock.now = Instant.parse("2026-12-23T05:01:00Z");
    assertThat(ref().status()).isEqualTo(CONFIRMED);
    clock.now = Instant.parse("2026-12-23T21:01:00Z");
    assertThat(ref().reason()).isEqualTo(HoldingReferences.Reason.SETTLING);
    clock.now = Instant.parse("2026-12-23T21:16:00Z");
    assertThat(ref().status()).isEqualTo(STALE);
  }

  @Test
  void cachedAfterHoursBasisCannotCrossIntoOvernight() {
    clock.now = Instant.parse("2026-12-22T22:00:00Z");
    quote(42, "728.70");
    stub("728.70");
    cache.poll(List.of(p));
    clock.now = clock.now.plusSeconds(16);
    cache.poll(List.of(p));
    assertThat(ref().status()).isEqualTo(CONFIRMED);
    clock.now = t;
    assertThat(ref().status()).isNotEqualTo(CONFIRMED);
    quote(42, "728.70");
    assertThat(ref().status()).isEqualTo(CONFIRMED);
  }

  @Test
  void recoveredCloseUsesCompletedHistoryWithoutAnotherRequest() {
    warm(null);
    var state = mock(QuoteRecovery.class);
    cache.update("42", null, state);
    var entry = cache.snapshot(p, calendar.view(clock.instant()), true);
    assertThat(entry.price()).isNull();
    assertThat(entry.recovery()).isSameAs(state);
    quote(42, "728.700012");
    poll(120);
    assertThat(ref().status()).isEqualTo(CONFIRMED);
    verify(gateway, times(1)).tryHoldingBar(42, day);
  }

  @Test
  void rotatingAnotherLineDoesNotInvalidateActiveHistory() {
    var delayed = new CompletableFuture<List<SplitAdjustedBar>>();
    when(gateway.tryHoldingBar(42, day)).thenReturn(Optional.of(delayed));
    quote(42, "100");
    quote(43, "101");
    poll(0);
    poll(15);
    cache.update("43", null, mock(QuoteRecovery.class));
    delayed.complete(bars(day, "100"));
    assertThat(ref().status()).isEqualTo(CONFIRMED);
  }
}
