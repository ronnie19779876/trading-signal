package org.jdkxx.trader.core.marketdata.bars;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import org.jdkxx.trader.core.marketdata.PaperTradeScope;
import org.jdkxx.trader.core.marketdata.jobs.JobContext;
import org.jdkxx.trader.core.marketdata.universe.UniverseScope;
import org.jdkxx.trader.gateway.MarketDataGateway;
import org.jdkxx.trader.storage.marketdata.InstrumentRow;
import org.jdkxx.trader.storage.marketdata.RehabFactorRepository;

/** All calls run on JobService's single worker, including the late signal repair. */
public record DailyRehabService(
    UniverseScope scope,
    PaperTradeScope paper,
    MarketDataGateway gateway,
    RehabFactorRepository factors,
    SettledCutoff cutoff,
    Clock clock) {
  public String daily(JobContext ctx, LocalDate date, Instant deadline) {
    var rows = new LinkedHashMap<Long, InstrumentRow>();
    scope.universeOn(date).forEach(r -> rows.put(r.id(), r));
    scope.poolAndHoldings().forEach(r -> rows.remove(r.id()));
    paper.active(ctx).forEach(r -> rows.remove(r.id()));
    return refresh(ctx, date, rows.values(), deadline, new RehabPacer(clock, Thread::sleep));
  }

  String refresh(
      JobContext ctx,
      LocalDate date,
      Collection<InstrumentRow> rows,
      Instant deadline,
      RehabPacer pacer) {
    return new RehabRefreshExecutor(gateway, factors, clock)
        .run(ctx, cutoff.rehabBoundary(date), rows, deadline, pacer)
        .summary();
  }

  public String combined(
      JobContext ctx,
      LocalDate d,
      java.util.Map<Long, RehabReadiness.Issue> ledger,
      Collection<InstrumentRow> pending) {
    var union = new LinkedHashMap<Long, InstrumentRow>();
    var ids =
        ledger.entrySet().stream()
            .filter(e -> e.getValue().refreshable())
            .map(java.util.Map.Entry::getKey)
            .toList();
    var roles = scope.roles();
    pending.stream()
        .filter(r -> roles.get(r.id()) == org.jdkxx.trader.domain.PoolRole.HOLDING)
        .forEach(r -> union.put(r.id(), r));
    paper.resolve(ids, ctx).forEach(r -> union.put(r.id(), r));
    pending.forEach(r -> union.put(r.id(), r));
    if (union.isEmpty()) return "无需复权";
    return refresh(
        ctx,
        d,
        union.values(),
        org.jdkxx.trader.core.marketdata.jobs.JobWindow.cap(
            ctx, clock.instant().plusSeconds(420), 120),
        new RehabPacer(clock, Thread::sleep));
  }
}
