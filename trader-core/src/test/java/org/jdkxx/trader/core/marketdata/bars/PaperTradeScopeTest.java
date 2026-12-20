package org.jdkxx.trader.core.marketdata.bars;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.jdkxx.trader.core.marketdata.PaperTradeScope;
import org.jdkxx.trader.core.marketdata.TestProperties;
import org.jdkxx.trader.core.marketdata.jobs.JobContext;
import org.jdkxx.trader.core.marketdata.universe.UniverseScope;
import org.jdkxx.trader.domain.Instrument;
import org.jdkxx.trader.domain.Market;
import org.jdkxx.trader.domain.SecurityType;
import org.jdkxx.trader.gateway.MarketDataGateway;
import org.jdkxx.trader.storage.marketdata.BarSyncStateRepository;
import org.jdkxx.trader.storage.marketdata.DailyBarRepository;
import org.jdkxx.trader.storage.marketdata.InstrumentRepository;
import org.jdkxx.trader.storage.marketdata.InstrumentRow;
import org.jdkxx.trader.storage.marketdata.RehabFactorRepository;
import org.jdkxx.trader.storage.marketdata.TradingDayRepository;
import org.jdkxx.trader.storage.selection.SelectionSimRepository;
import org.jdkxx.trader.storage.signal.SignalTrackRepository;
import org.junit.jupiter.api.Test;

class PaperTradeScopeTest {
  private final SignalTrackRepository tracks = mock(SignalTrackRepository.class);
  private final SelectionSimRepository sim = mock(SelectionSimRepository.class);
  private final InstrumentRepository repo = mock(InstrumentRepository.class);
  private final PaperTradeScope paper = new PaperTradeScope(tracks, sim, repo);
  private final JobContext ctx = mock(JobContext.class);

  private static InstrumentRow row(long id) {
    return new InstrumentRow(
        id,
        Market.US,
        "S" + id,
        null,
        null,
        SecurityType.STOCK,
        null,
        null,
        false,
        null,
        null,
        "RESOLVED");
  }

  @Test
  void 两套账本去重并且缺标的不静默跳过() {
    when(tracks.activeInstrumentIds()).thenReturn(List.of(1L, 2L));
    when(sim.activeInstrumentIds()).thenReturn(List.of(2L, 3L));
    when(repo.findByIds(Set.of(1L, 2L, 3L))).thenReturn(List.of(row(1), row(2)));
    assertThat(paper.active(ctx)).containsExactly(row(1), row(2));
    verify(ctx).partial(contains("3"));
  }

  @Test
  void 退出指数后继续维护且不挤占轮转额度() throws Exception {
    var gateway = mock(MarketDataGateway.class);
    var universe = mock(UniverseScope.class);
    var states = mock(BarSyncStateRepository.class);
    var factors = mock(RehabFactorRepository.class);
    var deep =
        new DeepBackfillService(
            TestProperties.defaults(), gateway, null, factors, states, universe, null, paper);
    when(universe.poolAndHoldings()).thenReturn(List.of(row(1)));
    when(universe.universe()).thenReturn(List.of(row(1), row(2), row(3)));
    when(states.rehabStale(any(), any())).thenReturn(List.of(1L, 2L, 3L));
    when(gateway.rehab(any(), any(), org.mockito.Mockito.anyBoolean()))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    deep.refreshRehab(false, ctx, List.of(row(1), row(2), row(4)));
    for (long id = 1; id <= 4; id++) verify(factors).replaceAll(id, List.of());
    verify(gateway, times(4)).rehab(any(), any(), org.mockito.Mockito.anyBoolean());
  }

  @Test
  void 补偿只重试能通过拉取修复的标的() throws Exception {
    var gateway = mock(MarketDataGateway.class);
    var deep =
        new DeepBackfillService(
            TestProperties.defaults(),
            gateway,
            null,
            mock(RehabFactorRepository.class),
            null,
            null,
            null,
            paper);
    when(repo.findByIds(List.of(1L))).thenReturn(List.of(row(1)));
    when(gateway.rehab(any(), any(), org.mockito.Mockito.anyBoolean()))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("failed")));
    deep.retryMissing(
        Map.of(1L, new RehabReadiness.Issue("S1", true), 2L, new RehabReadiness.Issue("S2", false)),
        ctx);
    verify(gateway, times(2))
        .rehab(
            org.mockito.Mockito.eq(Instrument.us("S1")), any(), org.mockito.Mockito.anyBoolean());
    verify(gateway, never())
        .rehab(
            org.mockito.Mockito.eq(Instrument.us("S2")), any(), org.mockito.Mockito.anyBoolean());
    verify(ctx).partial(contains("失败"));
  }

  @Test
  void 盘后增量把纸面交易并入日线且保持研究范围不变() throws Exception {
    var d = LocalDate.of(2026, 8, 5);
    var gateway = mock(MarketDataGateway.class);
    when(gateway.tradingDays(any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    var days = mock(TradingDayRepository.class);
    when(days.between(any(), any(), any())).thenReturn(List.of(d));
    var universe = mock(UniverseScope.class);
    when(universe.universe()).thenReturn(List.of(row(1)));
    when(universe.poolAndHoldings()).thenReturn(List.of(row(1)));
    when(tracks.activeInstrumentIds()).thenReturn(List.of(1L, 2L));
    when(sim.activeInstrumentIds()).thenReturn(List.of(2L, 3L));
    when(repo.findByIds(Set.of(1L, 2L, 3L))).thenReturn(List.of(row(1), row(2), row(3)));
    var rotation = mock(RotationRefresher.class);
    when(rotation.refresh(any(), any(), any(), any()))
        .thenReturn(new RotationRefresher.Result(3, 3, 0, 3, 0));
    var deep = mock(DeepBackfillService.class);
    var service =
        new DailyIncrementService(
            TestProperties.defaults(),
            gateway,
            days,
            mock(DailyBarRepository.class),
            universe,
            rotation,
            deep,
            Clock.fixed(Instant.parse("2026-08-05T22:00:00Z"), ZoneOffset.UTC),
            paper);
    service.run(ctx);
    var expected = List.of(row(1), row(2), row(3));
    verify(rotation).refresh(eq(expected), any(), eq("增量"), eq(ctx));
    verify(deep).refreshRehab(false, ctx, expected);
    assertThat(universe.universe()).containsExactly(row(1));
  }
}
