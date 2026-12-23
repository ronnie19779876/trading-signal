package org.jdkxx.trader.domain;

import java.time.Instant;

/** Public, credential-free snapshot of the dedicated market data connection. */
public record QuoteLink(
    String state,
    long generation,
    int rebuilds,
    int remaining,
    String reason,
    Instant connectedAt,
    Instant farmReadyAt,
    Instant firstSentAt,
    Instant nextRetryAt,
    long lastTicks,
    long closeTicks,
    long timeTicks,
    long detailTicks,
    long discarded,
    long rejected) {
  public static QuoteLink idle() {
    return new QuoteLink("IDLE", 0, 0, 2, null, null, null, null, null, 0, 0, 0, 0, 0, 0);
  }
}
