package org.jdkxx.trader.domain;

import static org.jdkxx.trader.domain.MarketSession.*;

import java.time.*;
import java.util.*;

/** Trading-day keys are Eastern civil dates. Never roll a Friday night to Monday. */
public final class SessionClock {
  public static final ZoneId ET = ZoneId.of("America/New_York");

  public record View(
      String zone,
      Instant serverTime,
      LocalDate marketDate,
      MarketSession session,
      LocalDate sessionTradeDate,
      LocalDate lastRegularTradeDate,
      Instant lastRegularClose,
      Instant nextRegularOpen,
      Instant nextTransition,
      boolean halfDay,
      boolean calendarReady,
      MarketSession exchangeSession,
      MarketSession futuSession,
      MarketSession ibkrSession,
      Instant sessionStart,
      Instant ibkrStart) {}

  private final NavigableMap<LocalDate, Integer> days;
  private final Map<LocalDate, LocalTime> lateEnds;
  private final Set<LocalDate> noNight;

  public SessionClock(
      Map<LocalDate, Integer> days, Map<LocalDate, LocalTime> lateEnds, Set<LocalDate> noNight) {
    this.days = Collections.unmodifiableNavigableMap(new TreeMap<>(days));
    this.lateEnds = Map.copyOf(lateEnds);
    this.noNight = Set.copyOf(noNight);
  }

  private Instant at(LocalDate d, int h, int m) {
    return d.atTime(h, m).atZone(ET).toInstant();
  }

  private boolean half(LocalDate d) {
    return days.getOrDefault(d, 0) == 1;
  }

  private Instant close(LocalDate d) {
    return at(d, half(d) ? 13 : 16, 0);
  }

  public static View unknown(Instant now) {
    return new View(
        ET.getId(),
        now,
        now.atZone(ET).toLocalDate(),
        UNKNOWN,
        null,
        null,
        null,
        null,
        now.plusSeconds(60),
        false,
        false,
        UNKNOWN,
        UNKNOWN,
        UNKNOWN,
        null,
        null);
  }

  public View view(Instant now) {
    LocalDate d = now.atZone(ET).toLocalDate(), tomorrow = d.plusDays(1);
    boolean open = days.containsKey(d);
    LocalDate prev = days.lowerKey(d), next = days.higherKey(d);
    if (prev == null
        || next == null
        || prev.isBefore(d.minusDays(10))
        || next.isAfter(d.plusDays(10))) return unknown(now);
    Instant pre = at(d, 4, 0),
        bell = at(d, 9, 30),
        end = close(d),
        late =
            d.atTime(lateEnds.getOrDefault(d, LocalTime.of(half(d) ? 17 : 20, 0)))
                .atZone(ET)
                .toInstant();
    Instant night = at(d, 20, 0), exchange = at(d, 21, 0);
    LocalDate last = open && !now.isBefore(end) ? d : prev;
    LocalDate trade = now.isBefore(pre) ? d : tomorrow;
    boolean overnight =
        (now.isBefore(pre) || !now.isBefore(night))
            && days.containsKey(trade)
            && !noNight.contains(trade)
            && trade.getDayOfWeek().getValue() <= 5;
    MarketSession s = CLOSED;
    Instant start = null;
    if (overnight) {
      s = OVERNIGHT;
      start = at(trade.minusDays(1), 20, 0);
    } else if (open && !now.isBefore(pre)) {
      if (now.isBefore(bell)) {
        s = PRE;
        start = pre;
      } else if (now.isBefore(end)) {
        s = RTH;
        start = bell;
      } else if (now.isBefore(late)) {
        s = AFTER;
        start = end;
      }
    }
    MarketSession ex =
        s == OVERNIGHT && !now.isBefore(night) && now.isBefore(exchange) ? CLOSED : s;
    int wd = d.getDayOfWeek().getValue();
    boolean weekend =
        s == CLOSED
            && ((wd == 5 && open && !now.isBefore(night))
                || wd == 6
                || (wd == 7 && now.isBefore(night)));
    Instant change =
        switch (s) {
          case OVERNIGHT -> ex == CLOSED ? exchange : at(trade, 4, 0);
          case PRE -> bell;
          case RTH -> end;
          case AFTER -> late;
          default -> noNight.contains(next) ? at(next, 4, 0) : at(next.minusDays(1), 20, 0);
        };
    if (!change.isAfter(now)) change = at(next, 4, 0);
    return new View(
        ET.getId(),
        now,
        d,
        s,
        s == OVERNIGHT ? trade : s == CLOSED ? null : d,
        last,
        close(last),
        open && now.isBefore(bell) ? bell : at(next, 9, 30),
        change,
        half(s == OVERNIGHT ? trade : d),
        true,
        ex,
        s,
        weekend ? WEEKEND : s,
        start,
        weekend ? at(d.minusDays(wd - 5), 20, 0) : start);
  }
}
