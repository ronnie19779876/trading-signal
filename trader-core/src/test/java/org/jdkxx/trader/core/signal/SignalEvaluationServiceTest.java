package org.jdkxx.trader.core.signal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.jdkxx.trader.core.marketdata.bars.SettledCutoff;
import org.jdkxx.trader.core.marketdata.jobs.JobContext;
import org.jdkxx.trader.core.marketdata.universe.UniverseScope;
import org.jdkxx.trader.domain.DailyBar;
import org.jdkxx.trader.domain.Instrument;
import org.jdkxx.trader.domain.PoolRole;
import org.jdkxx.trader.domain.RehabFactor;
import org.jdkxx.trader.domain.signal.SentinelThresholds;
import org.jdkxx.trader.domain.signal.SignalInputs;
import org.jdkxx.trader.domain.signal.SignalSuppression.PreviousDay;
import org.jdkxx.trader.storage.marketdata.TradingDayRepository;
import org.jdkxx.trader.storage.signal.EntrySignalRepository;
import org.jdkxx.trader.storage.signal.SignalEvaluationRepository;
import org.jdkxx.trader.storage.signal.SignalEvaluationRow;
import org.jdkxx.trader.storage.signal.SignalStore;
import org.junit.jupiter.api.Test;

class SignalEvaluationServiceTest {

  private static final Instrument X = Instrument.us("X");
  private static final LocalDate PREV = LocalDate.of(2026, 9, 1);

  private final SignalEvaluationService service =
      new SignalEvaluationService(null, null, null, null, null, null, null, null, null, null, null);

  private static SignalEvaluationRow stored(String status, String gates, String outcome) {
    return new SignalEvaluationRow(
        1,
        "X",
        PREV,
        "sentinel-v1",
        status,
        null,
        outcome,
        gates,
        0,
        null,
        "POOL",
        null,
        null,
        null,
        null,
        null,
        null,
        "f",
        null,
        null,
        null,
        null);
  }

  @Test
  void 有正常判定的评估行时按它判断上一交易日() {
    assertThat(
            service.previousDay(
                stored("EVALUATED", "PPPP", "SIGNAL"), List.of(), List.of(), Set(), PREV))
        .isEqualTo(PreviousDay.PASSED);
    assertThat(
            service.previousDay(
                stored("EVALUATED", "PPPP", "SUPPRESSED_COOLDOWN"),
                List.of(),
                List.of(),
                Set(),
                PREV))
        .isEqualTo(PreviousDay.PASSED);
    assertThat(
            service.previousDay(
                stored("EVALUATED", "PPPP", "BLOCKED_BY_AI"), List.of(), List.of(), Set(), PREV))
        .isEqualTo(PreviousDay.BLOCKED_BY_AI);
    assertThat(
            service.previousDay(
                stored("EVALUATED", "PFPP", "NO_SIGNAL"), List.of(), List.of(), Set(), PREV))
        .isEqualTo(PreviousDay.NOT_PASSED);
  }

  /**
   * Guard: when the previous trading day has no evaluation row (just went live, missed run) or was
   * not judgeable, it must not simply be treated as "not passed" - that would fire a duplicate
   * signal on the second consecutive passing day.
   */
  @Test
  void 没有评估行或当天不予判定时现场重算() {
    // Synthetic prices: a rally, then oscillation around 155 forming a support zone, the last bar
    // pulls back into the zone on high volume and closes up -> all four gates pass on the previous
    // trading day
    List<LocalDate> days = new ArrayList<>();
    List<DailyBar> raw = new ArrayList<>();
    LocalDate d = LocalDate.of(2025, 6, 2);
    for (int i = 0; i < 300; i++) {
      while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) {
        d = d.plusDays(1);
      }
      boolean last = i == 299;
      double p = i < 200 ? 100 + 0.25 * i : 155 + 5 * Math.sin(2 * Math.PI * (i - 200) / 20.0);
      double open = last ? 149.5 : p;
      double close = last ? 152 : p;
      double low = last ? 148.5 : p - 1;
      double high = last ? 152.5 : p + 1;
      raw.add(
          new DailyBar(
              X,
              d,
              bd(open),
              bd(high),
              bd(low),
              bd(close),
              null,
              last ? 3_000_000 : 1_000_000,
              null,
              null,
              null,
              null,
              false));
      days.add(d);
      d = d.plusDays(1);
    }
    LocalDate prev = days.get(days.size() - 1);
    HashSet<LocalDate> calendar = new HashSet<>(days);

    assertThat(service.previousDay(null, raw, List.of(), calendar, prev))
        .isEqualTo(PreviousDay.PASSED);
    assertThat(
            service.previousDay(
                stored("SKIPPED_STALE_DATA", null, null), raw, List.of(), calendar, prev))
        .isEqualTo(PreviousDay.PASSED);
  }

  private static BigDecimal bd(double v) {
    return BigDecimal.valueOf(v);
  }

  /**
   * Guard: a candidate vetoed by the model is written as a BLOCKED_BY_AI evaluation plus a VETOED
   * signal (still entered in the ledger); the veto is linked to the signal.
   */
  @Test
  void 模型否决时信号记为VETOED且评估记BLOCKED_BY_AI() {
    org.jdkxx.trader.storage.signal.SignalStore store =
        org.mockito.Mockito.mock(org.jdkxx.trader.storage.signal.SignalStore.class);
    org.jdkxx.trader.core.signal.ai.AiVetoService ai =
        org.mockito.Mockito.mock(org.jdkxx.trader.core.signal.ai.AiVetoService.class);
    org.mockito.Mockito.when(
            ai.analyze(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("SIGNAL_VETO"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(
            new org.jdkxx.trader.core.signal.ai.AiVetoService.Outcome(
                org.jdkxx.trader.domain.signal.SignalSuppression.AiVerdict.VETO, 42L, "AVOID"));
    org.mockito.Mockito.when(
            store.save(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(11L);
    SignalEvaluationService svc =
        new SignalEvaluationService(
            null,
            null,
            null,
            null,
            null,
            null,
            store,
            null,
            null,
            new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),
            ai);

    Series s = passingSeries();
    var instrument =
        new org.jdkxx.trader.storage.marketdata.InstrumentRow(
            1,
            org.jdkxx.trader.domain.Market.US,
            "X",
            "X",
            null,
            org.jdkxx.trader.domain.SecurityType.STOCK,
            1,
            null,
            false,
            null,
            null,
            "RESOLVED");
    List<LocalDate> cal = new ArrayList<>(s.days());
    SignalEvaluationService.Result r =
        svc.evaluate(
            instrument,
            s.raw(),
            List.of(),
            s.last(),
            cal.get(cal.size() - 2),
            new HashSet<>(cal),
            cal,
            null,
            null,
            "POOL",
            "LIVE",
            s.last().plusDays(3),
            5L,
            new ArrayList<>(),
            new SignalEvaluationService.AiContext(true, null),
            java.time.Instant.EPOCH);

    assertThat(r.outcome())
        .isEqualTo(org.jdkxx.trader.domain.signal.SignalSuppression.Outcome.BLOCKED_BY_AI);
    var evalCaptor = org.mockito.ArgumentCaptor.forClass(SignalEvaluationRow.class);
    var signalCaptor =
        org.mockito.ArgumentCaptor.forClass(org.jdkxx.trader.storage.signal.EntrySignalRow.class);
    org.mockito.Mockito.verify(store)
        .save(evalCaptor.capture(), signalCaptor.capture(), org.mockito.ArgumentMatchers.any());
    assertThat(evalCaptor.getValue().outcome()).isEqualTo("BLOCKED_BY_AI");
    assertThat(signalCaptor.getValue().status()).isEqualTo("VETOED");
    assertThat(signalCaptor.getValue().aiAnalysisId()).isEqualTo(42L);
    assertThat(signalCaptor.getValue().aiStance()).isEqualTo("AVOID");
    org.mockito.Mockito.verify(ai).linkSignal(42L, 11L);
  }

  /**
   * Guard: with AI off (back-fill or switch off) the model is not called and the candidate becomes
   * a signal directly.
   */
  @Test
  void AI关闭时不调模型() {
    org.jdkxx.trader.storage.signal.SignalStore store =
        org.mockito.Mockito.mock(org.jdkxx.trader.storage.signal.SignalStore.class);
    org.jdkxx.trader.core.signal.ai.AiVetoService ai =
        org.mockito.Mockito.mock(org.jdkxx.trader.core.signal.ai.AiVetoService.class);
    SignalEvaluationService svc =
        new SignalEvaluationService(
            null,
            null,
            null,
            null,
            null,
            null,
            store,
            null,
            null,
            new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),
            ai);
    Series s = passingSeries();
    var instrument =
        new org.jdkxx.trader.storage.marketdata.InstrumentRow(
            1,
            org.jdkxx.trader.domain.Market.US,
            "X",
            "X",
            null,
            org.jdkxx.trader.domain.SecurityType.STOCK,
            1,
            null,
            false,
            null,
            null,
            "RESOLVED");
    List<LocalDate> cal = new ArrayList<>(s.days());

    SignalEvaluationService.Result r =
        svc.evaluate(
            instrument,
            s.raw(),
            List.of(),
            s.last(),
            cal.get(cal.size() - 2),
            new HashSet<>(cal),
            cal,
            null,
            null,
            "POOL",
            "BACKFILL",
            s.last().plusDays(3),
            5L,
            new ArrayList<>(),
            SignalEvaluationService.AiContext.OFF,
            java.time.Instant.EPOCH);

    assertThat(r.outcome())
        .isEqualTo(org.jdkxx.trader.domain.signal.SignalSuppression.Outcome.SIGNAL);
    org.mockito.Mockito.verifyNoInteractions(ai);
  }

  /**
   * Guard: evaluation order is the order the AI budget is handed out (the model is called during
   * evaluation, the daily cap is first come, first served). Holdings, then pool, then everything
   * else, by symbol within each role; benchmarks are not evaluated. 3.0.0 handed out the budget in
   * constituent alphabetical order, and on quadruple witching holding IBKR was skipped for budget.
   */
  @Test
  void 评估目标按持仓池池外排序且排除基准() {
    org.jdkxx.trader.core.marketdata.universe.UniverseScope scope =
        org.mockito.Mockito.mock(org.jdkxx.trader.core.marketdata.universe.UniverseScope.class);
    // Constituents come back by symbol (instrument table ORDER BY symbol), with holding IBKR and
    // pool member AMZN in the middle and benchmark SPY mixed in
    org.mockito.Mockito.when(scope.universeOn(LocalDate.of(2026, 10, 9)))
        .thenReturn(
            List.of(
                row(1, "AAA"),
                row(2, "AMZN"),
                row(3, "BBB"),
                row(4, "IBKR"),
                row(5, "SPY"),
                row(6, "ZZZ")));
    // Pool and holdings (benchmarks already removed): plus pool member TSM and holding BRK.B, which
    // are not constituents
    org.mockito.Mockito.when(scope.candidates())
        .thenReturn(List.of(row(2, "AMZN"), row(4, "IBKR"), row(7, "TSM"), row(8, "BRK.B")));
    org.mockito.Mockito.when(scope.benchmarks()).thenReturn(List.of(row(5, "SPY"), row(9, "QQQ")));
    org.mockito.Mockito.when(scope.roles())
        .thenReturn(
            java.util.Map.of(
                2L,
                PoolRole.POOL,
                4L,
                PoolRole.HOLDING,
                7L,
                PoolRole.POOL,
                8L,
                PoolRole.HOLDING,
                5L,
                PoolRole.BENCHMARK,
                9L,
                PoolRole.BENCHMARK));
    SignalEvaluationService svc =
        new SignalEvaluationService(
            scope, null, null, null, null, null, null, null, null, null, null);

    assertThat(svc.targetsOn(LocalDate.of(2026, 10, 9)).values())
        .extracting(org.jdkxx.trader.storage.marketdata.InstrumentRow::symbol)
        .containsExactly("BRK.B", "IBKR", "AMZN", "TSM", "AAA", "BBB", "ZZZ");
  }

  private static org.jdkxx.trader.storage.marketdata.InstrumentRow row(long id, String symbol) {
    return new org.jdkxx.trader.storage.marketdata.InstrumentRow(
        id,
        org.jdkxx.trader.domain.Market.US,
        symbol,
        symbol,
        null,
        org.jdkxx.trader.domain.SecurityType.STOCK,
        1,
        null,
        false,
        null,
        null,
        "RESOLVED");
  }

  record Series(List<DailyBar> raw, List<LocalDate> days, LocalDate last) {}

  /**
   * A rally, then oscillation around 155 forming a support zone, the last bar pulls back on high
   * volume and closes up: all four gates pass; the second-to-last bar does not (so the edge holds).
   */
  private static Series passingSeries() {
    List<LocalDate> days = new ArrayList<>();
    List<DailyBar> raw = new ArrayList<>();
    LocalDate d = LocalDate.of(2025, 6, 2);
    for (int i = 0; i < 300; i++) {
      while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) {
        d = d.plusDays(1);
      }
      boolean last = i == 299;
      double p = i < 200 ? 100 + 0.25 * i : 155 + 5 * Math.sin(2 * Math.PI * (i - 200) / 20.0);
      raw.add(
          new DailyBar(
              X,
              d,
              bd(last ? 149.5 : p),
              bd(last ? 152.5 : p + 1),
              bd(last ? 148.5 : p - 1),
              bd(last ? 152 : p),
              null,
              last ? 3_000_000 : 1_000_000,
              null,
              null,
              null,
              null,
              false));
      days.add(d);
      d = d.plusDays(1);
    }
    return new Series(raw, days, days.get(days.size() - 1));
  }

  @Test
  void 冷却按交易日数计() {
    List<LocalDate> cal =
        List.of(
            LocalDate.of(2026, 9, 1),
            LocalDate.of(2026, 9, 2),
            LocalDate.of(2026, 9, 3),
            LocalDate.of(2026, 9, 4),
            LocalDate.of(2026, 9, 8));
    assertThat(
            SignalEvaluationService.tradingDaysSince(
                cal, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 8)))
        .isEqualTo(4);
    assertThat(SignalEvaluationService.tradingDaysSince(cal, null, LocalDate.of(2026, 9, 8)))
        .isNull();
    assertThat(
            SignalEvaluationService.tradingDaysSince(
                cal, LocalDate.of(2020, 1, 2), LocalDate.of(2026, 9, 8)))
        .isNull();
  }

  @Test
  void 角色只分池持仓与池外() {
    assertThat(SignalEvaluationService.roleOf(PoolRole.HOLDING)).isEqualTo("HOLDING");
    assertThat(SignalEvaluationService.roleOf(PoolRole.BENCHMARK)).isEqualTo("UNIVERSE");
    assertThat(SignalEvaluationService.roleOf(null)).isEqualTo("UNIVERSE");
  }

  private static java.util.Set<LocalDate> Set() {
    return java.util.Set.of();
  }

  @Test
  void 周末重跑最近收盘和历史补跑都按判定日选成分() {
    var scope = mock(UniverseScope.class);
    var days = mock(TradingDayRepository.class);
    var cutoff = mock(SettledCutoff.class);
    var ledger = mock(SignalLedgerService.class);
    var fri = LocalDate.of(2026, 10, 9);
    when(days.between(any(), any(), any()))
        .thenReturn(List.of(fri.minusDays(2), fri.minusDays(1), fri));
    when(cutoff.current()).thenReturn(fri);
    when(ledger.update(any())).thenReturn(new SignalLedgerService.Summary(0, 0, 0, 0));
    when(scope.approximatedOn(fri.minusDays(1))).thenReturn(List.of("NDX100"));
    var service =
        new SignalEvaluationService(
            scope,
            null,
            null,
            days,
            mock(SignalEvaluationRepository.class),
            mock(EntrySignalRepository.class),
            null,
            ledger,
            cutoff,
            null,
            null);
    service.run(mock(JobContext.class), fri);
    assertThat(service.run(mock(JobContext.class), fri.minusDays(1))).contains("补跑", "NDX100");
    verify(scope).universeOn(fri);
    verify(scope).universeOn(fri.minusDays(1));
    verify(scope, never()).universe();
  }

  @Test
  void staleFactorBlocksPassingSignalUntilTargetedRepair() {
    var series = passingSeries();
    var day = series.last();
    var scope = mock(UniverseScope.class);
    var days = mock(TradingDayRepository.class);
    var ledger = mock(SignalLedgerService.class);
    var ai = mock(org.jdkxx.trader.core.signal.ai.AiVetoService.class);
    var store = mock(SignalStore.class);
    var factors = mock(org.jdkxx.trader.storage.marketdata.RehabFactorRepository.class);
    var bars = mock(org.jdkxx.trader.storage.marketdata.DailyBarRepository.class);
    var eval = mock(SignalEvaluationRepository.class);
    var cutoff = mock(SettledCutoff.class);
    var ctx = mock(JobContext.class);
    var boundary = java.time.Instant.parse("2026-11-20T21:15:00Z");
    when(cutoff.current()).thenReturn(day);
    when(cutoff.rehabBoundary(day)).thenReturn(boundary);
    when(days.between(any(), any(), any())).thenReturn(new ArrayList<>(series.days()));
    when(ledger.update(any())).thenReturn(new SignalLedgerService.Summary(0, 0, 0, 0));
    when(scope.universeOn(day)).thenReturn(List.of(row(1, "X"), row(2, "Y")));
    var completed = stored("EVALUATED", "PPPP", "SIGNAL");
    when(eval.byInstrumentOn(day, "sentinel-v1")).thenReturn(java.util.Map.of(2L, completed));
    when(factors.fetchedAt(any()))
        .thenReturn(java.util.Map.of(1L, boundary), java.util.Map.of(1L, boundary.plusSeconds(1)));
    when(bars.findMany(any(), any(), any())).thenReturn(java.util.Map.of(1L, series.raw()));
    when(ai.enabledFor(any())).thenReturn(true);
    var svc =
        new SignalEvaluationService(
            scope,
            bars,
            factors,
            days,
            eval,
            mock(EntrySignalRepository.class),
            store,
            ledger,
            cutoff,
            new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),
            ai);
    svc.run(ctx, day);
    verify(ctx).partial(any());
    verify(store, never()).save(any(), any(), any());
    verify(ai, never()).analyze(any(), any(), any(), any(), any());
    verify(eval)
        .upsertAll(
            org.mockito.ArgumentMatchers.argThat(
                rows ->
                    rows.size() == 1
                        && rows.getFirst().status().equals("SKIPPED_REHAB_NOT_READY")
                        && rows.getFirst().atr14() == null
                        && rows.getFirst().outcome() == null
                        && rows.getFirst().rehabFetchedAt().equals(boundary)));
    var pending =
        svc.pending(
            day,
            java.util.Map.of(2L, completed, 1L, stored("SKIPPED_REHAB_NOT_READY", null, null)));
    assertThat(pending.keySet()).containsExactly(1L);
    when(ai.enabledFor(any())).thenReturn(false);
    svc.run(mock(JobContext.class), day, pending);
    verify(store)
        .save(
            org.mockito.ArgumentMatchers.argThat(
                r -> r.instrumentId() == 1L && r.rehabFetchedAt().isAfter(boundary)),
            any(),
            any());
  }

  @Test
  void eventsCanHidePassingCandidates() {
    var s = passingSeries();
    var th = SentinelThresholds.V1;
    var baseline = SignalInputs.judge(s.raw(), List.of(), s.days(), s.last(), th);
    assertThat(baseline.allPassed()).isTrue();
    for (long flag :
        new long[] {
          RehabFactor.ACT_SPLIT,
          RehabFactor.ACT_SPIN_OFF,
          RehabFactor.ACT_SP_DIVIDEND | RehabFactor.ACT_DIVIDEND
        }) {
      boolean split = flag == RehabFactor.ACT_SPLIT;
      boolean spin = flag == RehabFactor.ACT_SPIN_OFF;
      var factor =
          new RehabFactor(
              X,
              s.last(),
              bd(split ? 0.125 : spin ? 0.5 : 1),
              bd(split || spin ? 0 : -25),
              null,
              null,
              flag,
              null,
              null,
              split ? 1 : 0,
              split ? 8 : 0);
      var raw = new ArrayList<DailyBar>();
      for (var b : s.raw()) {
        if (b.tradeDate().equals(s.last())) {
          raw.add(b);
          continue;
        }
        java.util.function.UnaryOperator<BigDecimal> reverse =
            v -> v.subtract(factor.fwdB()).divide(factor.fwdA());
        raw.add(
            new DailyBar(
                X,
                b.tradeDate(),
                reverse.apply(b.open()),
                reverse.apply(b.high()),
                reverse.apply(b.low()),
                reverse.apply(b.close()),
                null,
                split ? b.volume() / 8 : b.volume(),
                null,
                null,
                null,
                null,
                false));
      }
      var old = SignalInputs.judge(raw, List.of(), s.days(), s.last(), th);
      var fixed = SignalInputs.judge(raw, List.of(factor), s.days(), s.last(), th);
      assertThat(old.allPassed()).as("missing factor %s", flag).isFalse();
      assertThat(fixed.allPassed()).isTrue();
      assertThat(fixed.indicators().get("atr14")).isEqualTo(baseline.indicators().get("atr14"));
      assertThat(fixed.exitPlan()).isEqualTo(baseline.exitPlan());
    }
  }
}
