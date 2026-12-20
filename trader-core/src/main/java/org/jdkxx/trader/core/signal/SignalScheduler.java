package org.jdkxx.trader.core.signal;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import org.jdkxx.trader.core.marketdata.Jobs;
import org.jdkxx.trader.core.marketdata.jobs.ScheduledSubmitter;
import org.jdkxx.trader.domain.Market;
import org.jdkxx.trader.domain.signal.SentinelThresholds;
import org.jdkxx.trader.storage.marketdata.JobRunRepository;
import org.jdkxx.trader.storage.marketdata.TradingDayRepository;
import org.jdkxx.trader.storage.signal.SignalEvaluationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled signal evaluation (wired only on instances with schedule-enabled and
 * trader.signal.enabled). 18:10 US/Eastern evaluates today; 22:00 catch-up: rerun when today has no
 * evaluation, or when some instruments were judged stale-data but the database now has today's bar
 * (filled in by the 21:00 market data catch-up). A lagging ledger alone skips evaluation. Collision
 * retries and SKIPPED records reuse {@link ScheduledSubmitter}.
 */
public class SignalScheduler {

  private static final Logger log = LoggerFactory.getLogger(SignalScheduler.class);

  private final SignalFacade facade;
  private final SignalEvaluationRepository evaluations;
  private final TradingDayRepository days;
  private final Clock clock;
  private final ZoneId zone;
  private final ScheduledSubmitter submitter;

  public SignalScheduler(
      SignalFacade facade,
      SignalEvaluationRepository evaluations,
      TradingDayRepository days,
      JobRunRepository jobRuns,
      Clock clock,
      ZoneId zone) {
    this.facade = facade;
    this.evaluations = evaluations;
    this.days = days;
    this.clock = clock;
    this.zone = zone;
    this.submitter = new ScheduledSubmitter(jobRuns, "signal-retry");
  }

  @Scheduled(cron = "${trader.signal.evaluation-cron}", zone = "${trader.marketdata.zone}")
  public void evaluate() {
    // The cron fires in US/Eastern; "today" must be taken in the same zone
    LocalDate today = LocalDate.now(clock.withZone(zone));
    if (!days.isTradingDay(Market.US, today)) {
      log.info("{} 非交易日，不做信号评估", today);
      return;
    }
    submitter.submit(
        "信号评估", Jobs.SIGNAL_EVALUATION, "SCHEDULE", () -> facade.evaluate("SCHEDULE", today));
  }

  @Scheduled(cron = "${trader.signal.catchup-cron}", zone = "${trader.marketdata.zone}")
  public void catchUp() {
    LocalDate today = LocalDate.now(clock.withZone(zone));
    String version = SentinelThresholds.V1.version();
    boolean evaluate;
    try {
      if (!days.isTradingDay(Market.US, today)) {
        return;
      }
      var rows = evaluations.on(today, version);
      boolean missing = rows.isEmpty();
      boolean refillable = !missing && !evaluations.staleButNowHasBar(today, version).isEmpty();
      evaluate = missing || refillable || facade.needsRepair(today, rows);
      if (!evaluate && !facade.ledgerStale(today)) {
        log.info("{} 信号评估齐了，无需补跑", today);
        return;
      }
      log.warn("{} 补跑{}", today, evaluate ? "信号评估" : "纸面账本");
    } catch (RuntimeException e) {
      log.error("信号补偿检查失败：{}", e.toString());
      return;
    }
    submitter.submitWhile(
        "信号补偿",
        evaluate ? Jobs.SIGNAL_EVALUATION : Jobs.SIGNAL_LEDGER,
        "CATCHUP",
        () -> facade.catchUp(today, evaluate, clock.withZone(zone)),
        () -> clock.instant().isBefore(today.atTime(22, 25).atZone(zone).toInstant()));
  }

  @PreDestroy
  void shutdown() {
    submitter.close();
  }
}
