package org.jdkxx.trader.core.marketdata;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import org.jdkxx.trader.core.marketdata.bars.DailyRehabService;
import org.jdkxx.trader.core.marketdata.jobs.JobService;
import org.jdkxx.trader.core.marketdata.jobs.ScheduledSubmitter;
import org.jdkxx.trader.domain.Market;
import org.jdkxx.trader.storage.marketdata.TradingDayRepository;
import org.springframework.scheduling.annotation.Scheduled;

public record RehabScheduler(
    DailyRehabService service,
    TradingDayRepository days,
    JobService jobs,
    ScheduledSubmitter submitter,
    Clock clock) {
  @Scheduled(cron = "${trader.marketdata.rehab-daily-cron}", zone = "${trader.marketdata.zone}")
  public void daily() {
    submit("SCHEDULE", LocalTime.of(17, 0));
  }

  @Scheduled(cron = "${trader.marketdata.rehab-retry-cron}", zone = "${trader.marketdata.zone}")
  public void retry() {
    submit("CATCHUP", LocalTime.of(17, 25));
  }

  private void submit(String trigger, LocalTime end) {
    LocalDate d = LocalDate.now(clock);
    if (!days.isTradingDay(Market.US, d)) return;
    var stop = d.atTime(end).atZone(clock.getZone()).toInstant();
    var budget = clock.instant().plusSeconds(900);
    var deadline = budget.isBefore(stop) ? budget : stop;
    submitter.submitWhile(
        "池外复权",
        Jobs.REHAB_DAILY,
        trigger,
        () -> jobs.submit(Jobs.REHAB_DAILY, trigger, ctx -> service.daily(ctx, d, deadline)),
        () -> clock.instant().isBefore(deadline.minusSeconds(65)));
  }

  @PreDestroy
  public void shutdown() {
    submitter.close();
  }
}
