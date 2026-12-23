package org.jdkxx.trader.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class SessionClockTest {
  static LocalDate d(String date) {
    return LocalDate.parse("2026-" + date);
  }

  static SessionClock clock() {
    Map<LocalDate, Integer> days = new HashMap<>();
    for (String day :
        "03-06 03-09 03-10 10-30 11-02 11-03 12-17 12-18 12-21 12-22 12-23 12-24 12-28 12-29"
            .split(" ")) days.put(d(day), day.equals("12-24") ? 1 : 0);
    return new SessionClock(days, Map.of(), Set.of());
  }

  @ParameterizedTest
  @CsvSource({
    "12-18T19:59,AFTER",
    "12-18T20:00,CLOSED",
    "12-19T00:00,CLOSED",
    "12-19T23:59,CLOSED",
    "12-20T19:59,CLOSED",
    "12-20T20:00,OVERNIGHT",
    "12-20T21:00,OVERNIGHT",
    "12-21T00:00,OVERNIGHT",
    "12-21T03:59,OVERNIGHT",
    "12-21T04:00,PRE",
    "12-21T09:29,PRE",
    "12-21T09:30,RTH",
    "12-21T15:59,RTH",
    "12-21T16:00,AFTER",
    "12-21T20:00,OVERNIGHT",
    "12-24T12:59,RTH",
    "12-24T13:00,AFTER",
    "12-24T16:59,AFTER",
    "12-24T17:00,CLOSED",
    "12-24T20:00,CLOSED",
    "12-25T03:59,CLOSED",
    "12-25T09:30,CLOSED",
    "12-25T20:00,CLOSED",
    "12-27T20:00,OVERNIGHT",
    "12-29T10:00,UNKNOWN"
  })
  void edges(String time, MarketSession expected) {
    var v = clock().view(LocalDateTime.parse("2026-" + time).atZone(SessionClock.ET).toInstant());
    assertThat(v.session()).isEqualTo(expected);
    assertThat(v.nextTransition()).isAfter(v.serverTime());
    if (expected == MarketSession.OVERNIGHT)
      assertThat(v.sessionTradeDate())
          .isEqualTo(v.sessionStart().atZone(SessionClock.ET).toLocalDate().plusDays(1));
  }

  @ParameterizedTest
  @CsvSource({"03-09T00:00,03-09T13:30", "11-02T01:00,11-02T14:30", "12-21T01:00,12-21T14:30"})
  void dst(String utc, String bell) {
    var v = clock().view(Instant.parse("2026-" + utc + ":00Z"));
    assertThat(v.session()).isEqualTo(MarketSession.OVERNIGHT);
    assertThat(v.exchangeSession()).isEqualTo(MarketSession.CLOSED);
    assertThat(v.nextRegularOpen()).isEqualTo(Instant.parse("2026-" + bell + ":00Z"));
    assertThat(v.nextTransition()).isEqualTo(v.serverTime().plusSeconds(3600));
  }

  @Test
  void exceptions() {
    var c =
        new SessionClock(
            Map.of(d("12-18"), 0, d("12-21"), 0, d("12-22"), 0),
            Map.of(d("12-21"), LocalTime.of(18, 0)),
            Set.of(d("12-22")));
    for (int h : new int[] {18, 20, 23})
      assertThat(c.view(d("12-21").atTime(h, 0).atZone(SessionClock.ET).toInstant()).session())
          .isEqualTo(MarketSession.CLOSED);
  }
}
