package org.jdkxx.trader.core.marketdata.bars;

import java.time.*;
import java.util.*;
import org.jdkxx.trader.core.marketdata.MarketDataProperties;
import org.jdkxx.trader.core.marketdata.PaperTradeScope;
import org.jdkxx.trader.core.marketdata.jobs.JobContext;
import org.jdkxx.trader.core.marketdata.jobs.JobWindow;
import org.jdkxx.trader.core.marketdata.universe.UniverseScope;
import org.jdkxx.trader.domain.Market;
import org.jdkxx.trader.storage.marketdata.TradingDayRepository;

/** One rotation for baseline and paper-only gaps. Never invokes history quota APIs. */
public record PaperBarRepair(
    PaperTradeScope paper,
    UniverseScope scope,
    RehabReadiness readiness,
    TradingDayRepository days,
    RotationRefresher rotation,
    MarketDataProperties props,
    Clock clock) {
  public Map<Long, RehabReadiness.Issue> problems(LocalDate d, boolean paperOnly) {
    var starts = new LinkedHashMap<>(paper.starts(d));
    if (!paperOnly) {
      scope.universe().forEach(r -> starts.putIfAbsent(r.id(), d));
      scope.poolAndHoldings().forEach(r -> starts.putIfAbsent(r.id(), d));
    }
    var issues = new LinkedHashMap<>(readiness.issues(starts, d));
    issues.values().removeIf(i -> !i.hasBarProblem());
    return issues;
  }

  public String repair(LocalDate d, JobContext original) {
    var zone = ZoneId.of(props.zone());
    var ctx = new JobWindow(original, clock, d.atTime(21, 50).atZone(zone).toInstant());
    if (ctx.cancelled()
        || !LocalDate.now(clock.withZone(zone)).equals(d)
        || !days.isTradingDay(Market.US, d)) {
      ctx.partial("超出行情补偿窗口或日历无效");
      return "未取数";
    }
    var issues = problems(d, false);
    if (issues.isEmpty()) return "执行前复查，日线已齐";
    Map<Long, LocalDate> starts = new LinkedHashMap<>();
    issues.forEach(
        (id, i) -> {
          if (i.count(props.refresh().overlap()) > 0)
            starts.put(
                id, i.data().gap() == null || i.data().distance() > 1000 ? d : i.data().gap());
        });
    if (!starts.isEmpty()) {
      var rows = paper.resolve(starts.keySet(), ctx);
      var calendar = new HashSet<>(days.between(Market.US, Collections.min(starts.values()), d));
      rotation.refresh(
          rows,
          r -> issues.get(r.id()).count(props.refresh().overlap()),
          "日线定向补缺",
          ctx,
          new RotationRefresher.Repair(
              d,
              d.atTime(DailyIncrementService.CLOSE_SETTLED).atZone(zone).toInstant(),
              calendar,
              starts));
    }
    var left = problems(d, false);
    if (!left.isEmpty())
      ctx.partial(
          "剩余 "
              + left.size()
              + " 只，"
              + left.values().stream().map(RehabReadiness.Issue::detail).limit(8).toList());
    return "日线缺口 " + issues.size() + " 只，尝试 " + starts.size() + " 只，复查剩余 " + left.size() + " 只";
  }
}
