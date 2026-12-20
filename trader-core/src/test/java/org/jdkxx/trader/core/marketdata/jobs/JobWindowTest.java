package org.jdkxx.trader.core.marketdata.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.time.*;
import org.junit.jupiter.api.Test;

class JobWindowTest {
  private final Instant start = Instant.parse("2026-12-18T22:00:00Z");
  private final JobContext delegate = mock(JobContext.class);

  private JobWindow window(int seconds) {
    return new JobWindow(delegate, Clock.fixed(start, ZoneOffset.UTC), start.plusSeconds(seconds));
  }

  @Test
  void expired() {
    assertThat(window(0).cancelled()).isTrue();
  }

  @Test
  void earlyCancel() {
    when(delegate.cancelled()).thenReturn(true);
    assertThat(window(100).cancelled()).isTrue();
  }

  @Test
  void lastSafeInstant() {
    assertThat(JobWindow.stop(window(121), 120)).isFalse();
    assertThat(JobWindow.stop(window(120), 120)).isTrue();
  }

  @Test
  void neverEnlargesAiBudget() {
    assertThat(JobWindow.cap(window(1500), start.plusSeconds(900), 240))
        .isEqualTo(start.plusSeconds(900));
  }

  @Test
  void delayedStartKeepsReserve() {
    assertThat(JobWindow.cap(window(600), start.plusSeconds(900), 240))
        .isEqualTo(start.plusSeconds(360));
  }

  @Test
  void manualNoWindow() {
    assertThat(JobWindow.stop(delegate, 900)).isFalse();
  }
}
