package org.jdkxx.trader.core.marketdata.quotes;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.jdkxx.trader.domain.*;
import org.jdkxx.trader.storage.marketdata.TradingDayRepository;

/** Only the calendar worker touches JDBC. A day boundary never blocks quote dispatch. */
public final class MarketSessionService implements AutoCloseable {
  private final TradingDayRepository days;
  private final Clock clock;
  private final Map<LocalDate, LocalTime> ends = new HashMap<>();
  private final Set<LocalDate> disabled = new HashSet<>();
  private final ScheduledExecutorService worker =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "market-calendar");
            t.setDaemon(true);
            return t;
          });
  private volatile SessionClock calendar;

  public MarketSessionService(TradingDayRepository days, Clock clock, String early, String off) {
    this.days = days;
    this.clock = clock;
    for (String rule : early.split(","))
      if (!rule.isBlank()) {
        var pair = rule.trim().split("=", -1);
        if (pair.length != 2) throw new IllegalArgumentException("Expected YYYY-MM-DD=HH:mm");
        LocalTime time = LocalTime.parse(pair[1]);
        if (time.isBefore(LocalTime.of(13, 0)) || time.isAfter(LocalTime.of(20, 0)))
          throw new IllegalArgumentException("Invalid after-hours end");
        ends.put(LocalDate.parse(pair[0]), time);
      }
    for (String day : off.split(",")) if (!day.isBlank()) disabled.add(LocalDate.parse(day.trim()));
    reload();
    worker.scheduleWithFixedDelay(this::reload, 60, 60, TimeUnit.SECONDS);
  }

  private void reload() {
    try {
      var d = LocalDate.now(clock.withZone(SessionClock.ET));
      Map<LocalDate, Integer> map = new TreeMap<>();
      for (var day : days.list(Market.US, d.minusDays(15), d.plusDays(20)))
        if ("FUTU".equals(day.source())) map.put(day.date(), day.kind());
      calendar = new SessionClock(map, ends, disabled);
    } catch (RuntimeException e) {
      calendar = null;
      org.slf4j.LoggerFactory.getLogger(getClass())
          .warn("交易日历不可用 {}", e.getClass().getSimpleName());
    }
  }

  public SessionClock.View current() {
    return at(clock.instant());
  }

  public SessionClock.View at(Instant now) {
    var c = calendar;
    return c == null ? SessionClock.unknown(now) : c.view(now);
  }

  public void close() {
    worker.shutdownNow();
  }
}
