package org.jdkxx.trader.core.marketdata.bars;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jdkxx.trader.core.marketdata.audit.BarAuditService.Check;
import org.jdkxx.trader.storage.marketdata.BarSyncStateRepository;

/** Shared, DB-only preflight for both paper ledgers and their audits. */
public class RehabReadiness {
  private final BarSyncStateRepository states;
  private final ZoneId zone;

  public RehabReadiness(BarSyncStateRepository states, ZoneId zone) {
    this.states = states;
    this.zone = zone;
  }

  public enum Type {
    REHAB_MISSING,
    REHAB_STALE,
    BAR_MISSING,
    BAR_UNSETTLED,
    CALENDAR_INCOMPLETE,
    CORPORATE_ACTION_INVALID,
    INSTRUMENT_UNAVAILABLE,
    OUTSIDE_RECENT_WINDOW
  }

  public record Issue(
      String detail,
      boolean refreshable,
      java.util.Set<Type> types,
      LocalDate requiredFrom,
      LocalDate through,
      BarSyncStateRepository.PaperData data) {
    public Issue(String detail, boolean refreshable) {
      this(detail, refreshable, java.util.Set.of(), null, null, null);
    }

    public boolean hasBarProblem() {
      return types.stream()
          .anyMatch(
              t ->
                  t != Type.REHAB_MISSING
                      && t != Type.REHAB_STALE
                      && t != Type.CORPORATE_ACTION_INVALID);
    }

    public int count(int overlap) {
      if (data == null || !data.usable() || !data.calendarComplete()) return 0;
      int distance = data.distance() > 1000 ? 0 : data.distance();
      if (data.needsLatestBar()) distance = Math.max(distance, 1);
      return distance > 0 ? Math.min(1000, distance + overlap + 2) : 0;
    }
  }

  public Map<Long, Issue> issues(Map<Long, LocalDate> starts, LocalDate through) {
    if (starts.isEmpty()) return Map.of();
    var settled = DailyIncrementService.CLOSE_SETTLED;
    var cutoff = through.atTime(settled).atZone(zone).toInstant();
    Map<Long, Issue> issues = new LinkedHashMap<>();
    for (var r : states.paperData(starts, through, zone.getId(), settled)) {
      var types = java.util.EnumSet.noneOf(Type.class);
      String label = r.symbol() == null ? "#" + r.id() : r.symbol();
      if (!r.usable()) types.add(Type.INSTRUMENT_UNAVAILABLE);
      if (!r.calendarComplete()) types.add(Type.CALENDAR_INCOMPLETE);
      if (r.fetched() == null) types.add(Type.REHAB_MISSING);
      else if (!r.fetched().isAfter(cutoff)) types.add(Type.REHAB_STALE);
      if (r.invalidAction()) types.add(Type.CORPORATE_ACTION_INVALID);
      if (r.gap() != null) types.add(Type.BAR_MISSING);
      if (r.distance() > 1000) types.add(Type.OUTSIDE_RECENT_WINDOW);
      if (r.firstUnsettled() != null) types.add(Type.BAR_UNSETTLED);
      if (types.isEmpty()) continue;
      boolean refresh = r.usable() && (r.fetched() == null || !r.fetched().isAfter(cutoff));
      String detail =
          label
              + " "
              + types
              + (refresh
                  ? " 复权未就绪，最近成功 " + (r.fetched() == null ? "从未" : r.fetched().atZone(zone))
                  : "")
              + (r.gap() == null ? "" : " 最早缺线 " + r.gap() + " 共 " + r.missingCount() + " 天")
              + (r.firstUnsettled() == null
                  ? ""
                  : " 未落定 " + r.firstUnsettled() + " 共 " + r.unsettledCount() + " 天");
      issues.put(
          r.id(),
          new Issue(detail, refresh, java.util.Set.copyOf(types), starts.get(r.id()), through, r));
    }
    return issues;
  }

  public static Check check(String name, boolean critical, Map<Long, Issue> issues) {
    List<String> samples = issues.values().stream().map(Issue::detail).limit(20).toList();
    return new Check(
        name,
        issues.isEmpty(),
        critical,
        issues.isEmpty() ? "待结算标的复权与行情无缺失" : issues.size() + " 只复权或行情未就绪",
        issues.size(),
        samples);
  }
}
