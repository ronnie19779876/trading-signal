package org.jdkxx.trader.core.marketdata.bars;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.jdkxx.trader.storage.marketdata.BarSyncStateRepository;
import org.jdkxx.trader.storage.marketdata.BarSyncStateRepository.PaperData;
import org.junit.jupiter.api.Test;

class RehabReadinessTest {
  private final BarSyncStateRepository states = mock(BarSyncStateRepository.class);
  private final RehabReadiness readiness =
      new RehabReadiness(states, ZoneId.of("America/New_York"));

  @Test
  void 收盘落定时间按美东夏冬令分别判断() {
    for (String date : List.of("2026-01-05", "2026-08-05")) {
      var d = LocalDate.parse(date);
      var cutoff = Instant.parse(date + (d.getMonthValue() == 1 ? "T21:15:00Z" : "T20:15:00Z"));
      when(states.paperData(any(), eq(d), any(), any()))
          .thenReturn(
              List.of(
                  new PaperData(1, "X", true, null, null),
                  new PaperData(2, "Y", true, cutoff, null),
                  new PaperData(3, "Z", true, cutoff.plusSeconds(1), null),
                  new PaperData(4, "W", true, cutoff.plusSeconds(86400), null),
                  new PaperData(5, "V", true, cutoff.minusSeconds(10000), null)));
      var result = readiness.issues(Map.of(1L, d, 2L, d, 3L, d, 4L, d, 5L, d), d);
      assertThat(result.keySet()).containsExactly(1L, 2L, 5L);
      assertThat(result.values()).allMatch(RehabReadiness.Issue::refreshable);
    }
  }

  @Test
  void 中途缺线和退市不得靠刷新复权放行() {
    var d = LocalDate.of(2026, 8, 5);
    when(states.paperData(any(), eq(d), any(), any()))
        .thenReturn(
            List.of(
                new PaperData(1, "X", true, Instant.parse("2026-08-06T00:00:00Z"), d.minusDays(1)),
                new PaperData(2, "Y", false, null, null)));
    var result = readiness.issues(Map.of(1L, d.minusDays(2), 2L, d), d);
    assertThat(result.values()).hasSize(2).noneMatch(RehabReadiness.Issue::refreshable);
    assertThat(result.get(1L).detail()).contains("2026-08-04");
  }

  private RehabReadiness.Issue problem(int distance, boolean complete, boolean usable) {
    return problem(distance, complete, usable, false);
  }

  private RehabReadiness.Issue problem(
      int distance, boolean complete, boolean usable, boolean latest) {
    var d = LocalDate.of(2026, 12, 18);
    when(states.paperData(any(), eq(d), any(), any()))
        .thenReturn(
            List.of(
                new PaperData(
                    1,
                    "X",
                    usable,
                    null,
                    d.minusDays(distance),
                    1,
                    0,
                    null,
                    complete,
                    distance,
                    false,
                    latest)));
    return readiness.issues(Map.of(1L, d.minusDays(distance)), d).get(1L);
  }

  @Test
  void simultaneousIssues() {
    var i = problem(20, true, true);
    assertThat(i.refreshable()).isTrue();
    assertThat(i.hasBarProblem()).isTrue();
    assertThat(i.types())
        .contains(RehabReadiness.Type.BAR_MISSING, RehabReadiness.Type.REHAB_MISSING);
  }

  @Test
  void outOfRange() {
    assertThat(problem(1001, true, true).count(5)).isZero();
  }

  @Test
  void incompleteCalendar() {
    assertThat(problem(10, false, true).count(5)).isZero();
  }

  @Test
  void unavailable() {
    assertThat(problem(10, true, false).count(5)).isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "1,8",
    "3,10",
    "20,27",
    "500,507",
    "999,1000",
    "1000,1000"
  })
  void fetchWindow(int distance, int count) {
    assertThat(problem(distance, true, true).count(5)).isEqualTo(count);
  }

  @Test
  void staleGapDoesNotHideToday() {
    var issue = problem(1001, true, true, true);
    assertThat(issue.count(5)).isEqualTo(8);
    assertThat(issue.types()).contains(RehabReadiness.Type.OUTSIDE_RECENT_WINDOW);
  }
}
