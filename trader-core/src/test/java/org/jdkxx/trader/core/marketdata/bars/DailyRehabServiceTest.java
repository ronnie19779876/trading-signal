package org.jdkxx.trader.core.marketdata.bars;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.jdkxx.trader.core.marketdata.PaperTradeScope;
import org.jdkxx.trader.core.marketdata.jobs.JobContext;
import org.jdkxx.trader.core.marketdata.universe.UniverseScope;
import org.jdkxx.trader.domain.Market;
import org.jdkxx.trader.gateway.MarketDataGateway;
import org.jdkxx.trader.storage.marketdata.InstrumentRow;
import org.jdkxx.trader.storage.marketdata.RehabFactorRepository;
import org.junit.jupiter.api.Test;

class DailyRehabServiceTest {
  private final JobContext ctx = mock(JobContext.class);
  private final MarketDataGateway gateway = mock(MarketDataGateway.class);
  private final RehabFactorRepository repo = mock(RehabFactorRepository.class);
  private final UniverseScope scope = mock(UniverseScope.class);
  private final PaperTradeScope paper = mock(PaperTradeScope.class);
  private final Clock clock = mock(Clock.class);
  private final LocalDate day = LocalDate.of(2026, 11, 20);
  private final SettledCutoff cutoff =
      new SettledCutoff(null, ZoneId.of("America/New_York"), clock);
  private Instant now = cutoff.rehabBoundary(day).plusSeconds(1800);
  private final DailyRehabService service =
      new DailyRehabService(scope, paper, gateway, repo, cutoff, clock);
  private final List<Instant> calls = new ArrayList<>();

  DailyRehabServiceTest() {
    when(clock.instant()).thenAnswer(i -> now);
    when(clock.millis()).thenAnswer(i -> now.toEpochMilli());
    when(gateway.rehab(any(), any(), org.mockito.Mockito.anyBoolean()))
        .thenAnswer(
            i -> {
              calls.add(now);
              now = now.plusMillis(80);
              return CompletableFuture.completedFuture(List.of());
            });
  }

  private InstrumentRow row(long id) {
    return new InstrumentRow(
        id, Market.US, "X" + id, null, null, null, null, null, false, null, null, "RESOLVED");
  }

  private String run(int count, int seconds) {
    var rows = java.util.stream.LongStream.rangeClosed(1, count).mapToObj(this::row).toList();
    return service.refresh(
        ctx,
        day,
        rows,
        now.plusSeconds(seconds),
        new RehabPacer(clock, ms -> now = now.plusMillis(ms), () -> now.toEpochMilli() * 1000000L));
  }

  @Test
  void fullDayRollingLimit() {
    var start = now;
    assertThat(run(530, 900)).contains("成功 530");
    assertThat(calls).hasSize(530);
    for (int i = 45; i < calls.size(); i++)
      assertThat(Duration.between(calls.get(i - 45), calls.get(i)))
          .isGreaterThan(Duration.ofSeconds(30));
    assertThat(Duration.between(start, now)).isLessThan(Duration.ofMinutes(8));
    verify(ctx, never()).partial(any());
  }

  @Test
  void datesFixedPaperAndDuplicate() {
    when(scope.universeOn(day)).thenReturn(List.of(row(1), row(2), row(3), row(3), row(4)));
    when(scope.poolAndHoldings()).thenReturn(List.of(row(1)));
    when(paper.active(ctx)).thenReturn(List.of(row(2)));
    when(repo.fetchedAt(any())).thenReturn(Map.of(3L, cutoff.rehabBoundary(day), 4L, now));
    assertThat(service.daily(ctx, day, now.plusSeconds(900))).contains("目标 2", "已就绪 1", "成功 1");
    verify(gateway)
        .rehab(
            org.mockito.Mockito.eq(row(3).instrument()), any(), org.mockito.Mockito.anyBoolean());
    verifyNoMoreInteractions(gateway);
  }

  @Test
  void noLateStart() {
    assertThat(run(5, 65)).contains("失败或未执行 5");
    verifyNoInteractions(gateway);
    verify(ctx).partial(any());
  }

  @Test
  void cancelled() {
    when(ctx.cancelled()).thenReturn(true);
    run(5, 900);
    verifyNoInteractions(gateway);
  }

  @Test
  void timeoutBreaker() {
    when(gateway.rehab(any(), any(), org.mockito.Mockito.anyBoolean()))
        .thenReturn(CompletableFuture.failedFuture(new TimeoutException()));
    assertThat(run(500, 900)).contains("超时 3", "成功 0");
    verify(gateway, times(3)).rehab(any(), any(), org.mockito.Mockito.anyBoolean());
    verify(ctx).partial(any());
  }

  @Test
  void throttledTwiceThenSuccess() {
    doAnswer(
            i -> {
              calls.add(now);
              return calls.size() <= 2
                  ? CompletableFuture.failedFuture(new IllegalStateException("限频"))
                  : CompletableFuture.completedFuture(List.of());
            })
        .when(gateway)
        .rehab(any(), any(), org.mockito.Mockito.anyBoolean());
    assertThat(run(6, 900)).contains("限频 2", "重试 2", "成功 6");
    assertThat(calls.get(1)).isEqualTo(calls.getFirst().plusSeconds(30));
    assertThat(calls.get(3)).isEqualTo(calls.get(2).plusMillis(860));
  }

  @Test
  void failureAtMostTwice() {
    when(repo.replaceAll(eq(1L), any())).thenThrow(new IllegalStateException());
    assertThat(run(3, 900)).contains("重试 1", "成功 2", "失败或未执行 1");
    verify(gateway, times(2))
        .rehab(
            org.mockito.Mockito.eq(row(1).instrument()), any(), org.mockito.Mockito.anyBoolean());
    verify(ctx).partial(any());
  }

  @Test
  void dst() {
    assertThat(cutoff.rehabBoundary(day)).isEqualTo(Instant.parse("2026-11-20T21:15:00Z"));
    assertThat(cutoff.rehabBoundary(day.minusMonths(2)))
        .isEqualTo(Instant.parse("2026-09-20T20:15:00Z"));
  }

  @Test
  void slowGatewayStopsInsideWindow() {
    doAnswer(
            i -> {
              now = now.plusSeconds(2);
              return CompletableFuture.completedFuture(List.of());
            })
        .when(gateway)
        .rehab(any(), any(), org.mockito.Mockito.anyBoolean());
    var start = now;
    assertThat(run(530, 900)).contains("成功 418", "失败或未执行 112");
    assertThat(Duration.between(start, now)).isLessThan(Duration.ofMinutes(15));
    verify(ctx).partial(any());
  }

  @Test
  void thirdRejectionStopsQueue() {
    doAnswer(
            i -> {
              throw new IllegalStateException("限频");
            })
        .when(gateway)
        .rehab(any(), any(), org.mockito.Mockito.anyBoolean());
    assertThat(run(50, 900)).contains("限频 3", "退避 60000");
    verify(gateway, times(3)).rehab(any(), any(), org.mockito.Mockito.anyBoolean());
  }
}
