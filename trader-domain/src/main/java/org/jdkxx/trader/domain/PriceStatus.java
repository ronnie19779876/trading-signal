package org.jdkxx.trader.domain;

public enum PriceStatus {
  LIVE,
  NO_TRADE,
  DELAYED,
  FROZEN,
  DELAYED_FROZEN,
  STALE,
  UNAVAILABLE,
  SUSPENDED,
  UNCONFIRMED
}
