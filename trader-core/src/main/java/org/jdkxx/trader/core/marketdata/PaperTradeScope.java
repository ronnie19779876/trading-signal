package org.jdkxx.trader.core.marketdata;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jdkxx.trader.core.marketdata.jobs.JobContext;
import org.jdkxx.trader.storage.marketdata.InstrumentRepository;
import org.jdkxx.trader.storage.marketdata.InstrumentRow;
import org.jdkxx.trader.storage.selection.SelectionSimRepository;
import org.jdkxx.trader.storage.signal.SignalTrackRepository;

/** Data maintenance only. Never add these names to the research universe or the real pool. */
public record PaperTradeScope(
    SignalTrackRepository tracks, SelectionSimRepository sim, InstrumentRepository instruments) {
  public List<InstrumentRow> active(JobContext ctx) {
    Set<Long> ids = new LinkedHashSet<>(tracks.activeInstrumentIds());
    ids.addAll(sim.activeInstrumentIds());
    return resolve(ids, ctx);
  }

  public List<InstrumentRow> resolve(Collection<Long> ids, JobContext ctx) {
    if (ids.isEmpty()) return List.of();
    List<InstrumentRow> usable =
        instruments.findByIds(ids).stream()
            .filter(r -> !r.delisted() && "RESOLVED".equals(r.resolveStatus()))
            .toList();
    if (usable.size() != ids.size()) {
      Set<Long> missing = new LinkedHashSet<>(ids);
      usable.forEach(r -> missing.remove(r.id()));
      ctx.partial("纸面交易标的已退市或未解析，无法采集：" + missing);
    }
    return usable;
  }

  public java.util.Map<Long, java.time.LocalDate> starts(java.time.LocalDate through) {
    var starts = new java.util.LinkedHashMap<>(tracks.activeFrom(through));
    for (var t : sim.unfinished())
      if (!t.scoreDate().isAfter(through))
        starts.merge(t.instrumentId(), t.scoreDate(), (a, b) -> a.isBefore(b) ? a : b);
    return starts;
  }
}
