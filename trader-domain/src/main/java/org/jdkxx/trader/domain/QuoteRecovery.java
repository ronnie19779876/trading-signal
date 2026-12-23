package org.jdkxx.trader.domain;

import java.time.Instant;

/** Evidence from one market-data stream. All latencies are in milliseconds since the send. */
public record QuoteRecovery(
    String symbol,
    Mode subscriptionMode,
    long subscriptionGeneration,
    int subscriptionAttempt,
    boolean lastReceived,
    boolean closeReceived,
    boolean timestampReceived,
    boolean tradeDetailReceived,
    Long firstLastLatencyMs,
    Long firstCloseLatencyMs,
    Long firstTimestampLatencyMs, Long firstDetailLatencyMs,
    PositionPrice.Evidence pairingStatus,
    Status recoveryStatus,
    Reason recoveryReason,
    Instant nextRetryAt,
    long droppedCallbacks) {
  public enum Mode {
    ENHANCED,
    PLAIN
  }

  public enum Status {
    LOADING,
    READY,
    WAITING,
    RECOVERING,
    RECOVERED,
    DEGRADED,
    COOLDOWN,
    RESTRICTED
  }

  public enum Reason {
    NONE,
    NO_TYPE,
    NO_LAST,
    NO_CLOSE,
    NO_TIME,
    UNPAIRED,
    FARM,
    PACING,
    PERMISSION,
    REJECTED,
    SEND_FAILED,
    NON_REALTIME
  }
}
