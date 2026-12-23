package org.jdkxx.trader.app.web;

import org.jdkxx.trader.core.marketdata.quotes.MarketSessionService;
import org.jdkxx.trader.domain.SessionClock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "trader.storage.enabled", havingValue = "true")
public record MarketSessionController(MarketSessionService sessions) {
  @GetMapping("/api/market/session")
  public org.springframework.http.ResponseEntity<SessionClock.View> current() {
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(sessions.current());
  }
}
