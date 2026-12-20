package org.jdkxx.trader.gateway.futu.marketdata;

import static org.assertj.core.api.Assertions.*;

import java.util.*;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RehabSendGateTest {
  long now;
  RehabSendGate gate = new RehabSendGate(() -> now, wait -> now += wait);

  @ParameterizedTest
  @ValueSource(longs = {0, 500, 10000, 30000})
  void delayedPermit(long ms) {
    var stamps = new ArrayDeque<Long>();
    for (int i = 0; i < 530; i++) {
      if (i % 77 == 0) now += ms * 1000000;
      gate.send(
          () -> true,
          false,
          () -> {
            while (!stamps.isEmpty() && now - stamps.peek() >= 30000000000L) stamps.remove();
            stamps.add(now);
            return 1;
          });
      assertThat(stamps.size()).isLessThanOrEqualTo(45);
    }
  }

  @Test
  void cancelledWhileWaiting() {
    gate.send(() -> true, false, () -> 1);
    assertThatThrownBy(
            () ->
                gate.send(
                    () -> now < 200000000,
                    false,
                    () -> {
                      throw new AssertionError();
                    }))
        .isInstanceOf(CancellationException.class);
  }

  @Test
  void slowSpacing() {
    gate.send(() -> true, false, () -> 1);
    gate.send(() -> true, true, () -> 2);
    assertThat(now).isEqualTo(860000000L);
  }

  @Test
  void sdkFailureStillConsumesPermit() {
    assertThatThrownBy(
            () ->
                gate.send(
                    () -> true,
                    false,
                    () -> {
                      throw new IllegalStateException();
                    }))
        .isInstanceOf(IllegalStateException.class);
    gate.send(() -> true, false, () -> 1);
    assertThat(now).isEqualTo(670000000L);
  }

  @Test
  void mixedManualAndAutomatic() {
    for (int i = 0; i < 50; i++) gate.send(() -> true, i % 2 == 0, () -> 1);
    assertThat(now).isGreaterThan(30000000000L);
  }

  @Test
  void slowSendNotCountedAsWait() {
    gate.send(
        () -> true,
        false,
        () -> {
          now += 400000000;
          return 1;
        });
    gate.send(() -> true, false, () -> 2);
    assertThat(now).isEqualTo(1070000000L);
  }
}
