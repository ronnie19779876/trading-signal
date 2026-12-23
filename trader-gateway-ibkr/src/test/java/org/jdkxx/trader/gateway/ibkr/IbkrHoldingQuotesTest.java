package org.jdkxx.trader.gateway.ibkr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.ib.client.Contract;
import com.ib.client.EClientSocket;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import org.jdkxx.trader.domain.*;
import org.jdkxx.trader.domain.QuoteRecovery.*;
import org.jdkxx.trader.gateway.*;
import org.jdkxx.trader.gateway.ibkr.mapper.IbkrAccounts.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IbkrHoldingQuotesTest {
  final Map<String, QuoteRecovery> states = new HashMap<>();
  final Map<String, PositionPrice> values = new HashMap<>();
  final Wire w = new Wire();
  final IbkrHoldingQuotes.Budget budget = new IbkrHoldingQuotes.Budget();
  final LiveAccountListener listener = mock(LiveAccountListener.class);
  final IbkrHoldingQuotes lines = new IbkrHoldingQuotes(w, budget, () -> listener);

  IbkrHoldingQuotesTest() {
    doAnswer(
            i -> {
              states.put(i.getArgument(0), i.getArgument(2));
              values.put(i.getArgument(0), i.getArgument(1));
              return null;
            })
        .when(listener)
        .onQuoteState(anyString(), any(), any());
  }

  static class Wire implements IbkrLiveAccount.Wire {
    Object session = new Object();
    Map<Integer, IbkrSubscriptions.Handler> map = new HashMap<>();

    record Job(Instant due, Runnable task) {}

    List<Job> jobs = new ArrayList<>();
    int id;
    boolean ready = true, busy;
    List<Instant> sent = new ArrayList<>();
    List<String> modes = new ArrayList<>();
    int cancels, rebuilds;
    boolean group;

    public boolean groupRecoveryAllowed() {
      return group;
    }

    public void recoverGroup() {
      rebuilds++;
      group = false;
      linesReset.run();
    }

    Runnable linesReset = () -> {};
    Instant clock = Instant.parse("2026-12-23T02:05:00Z");
    EClientSocket client = mock(EClientSocket.class);

    Wire() {
      doAnswer(
              i -> {
                sent.add(clock);
                modes.add(i.getArgument(2));
                return null;
              })
          .when(client)
          .reqMktData(anyInt(), any(), anyString(), eq(false), eq(false), isNull());
      doAnswer(
              i -> {
                cancels++;
                return null;
              })
          .when(client)
          .cancelMktData(anyInt());
    }

    public boolean farmReady() {
      return ready;
    }

    public Object sessionToken() {
      return session;
    }

    public int nextId() {
      return ++id;
    }

    public void open(int id, IbkrSubscriptions.Handler h) {
      map.put(id, h);
    }

    public void close(int id) {
      map.remove(id);
    }

    public boolean subscribe(String what, Consumer<EClientSocket> f) {
      throw new AssertionError("blocking path");
    }

    public void unsubscribe(String what, Consumer<EClientSocket> f) {
      f.accept(client);
    }

    public IbkrHoldingQuotes.Send tryQuote(Object token, Consumer<EClientSocket> f) {
      assertThat(token).isSameAs(session);
      if (busy) return IbkrHoldingQuotes.Send.BUSY;
      f.accept(client);
      return IbkrHoldingQuotes.Send.SENT;
    }

    public Instant now() {
      return clock;
    }

    public Runnable later(Duration d, Runnable task) {
      var j = new Job(clock.plus(d), task);
      jobs.add(j);
      return () -> jobs.remove(j);
    }

    void advance(int seconds) {
      Instant end = clock.plusSeconds(seconds);
      while (!jobs.isEmpty()) {
        var j = Collections.min(jobs, Comparator.comparing(Job::due));
        if (j.due.isAfter(end)) break;
        jobs.remove(j);
        clock = j.due;
        j.task.run();
      }
      clock = end;
    }
  }

  IbkrSubscriptions.Handler add(int i) {
    var c = new Contract();
    c.symbol("TEST");
    c.secType("STK");
    c.currency("USD");
    lines.ensure("" + i, c);
    return w.map.get(w.id);
  }

  void feed(IbkrSubscriptions.Handler h, int skip) {
    if (skip != 1) h.item(new MarketDataTypeRow(1));
    if (skip != 45) h.item(new TradeTimeRow("" + w.now().minusSeconds(3).getEpochSecond(), false));
    if (skip != 4) h.item(new TickRow(4, 100));
    if (skip != 9) h.item(new TickRow(9, 99));
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4, 9, 45})
  void onlyMissingLineRetries(int missing) {
    var a = add(1);
    feed(a, missing);
    var b = add(2);
    feed(b, 0);
    w.advance(4);
    assertThat(w.cancels).isZero();
    w.advance(1);
    assertThat(values.get("1")).isNull();
    assertThat(w.map).containsOnlyKeys(2);
    w.advance(1);
    feed(w.map.get(3), 0);
    a.item(new TickRow(4, 150));
    w.advance(600);
    assertThat(w.cancels).isOne();
    assertThat(w.modes).containsExactly("375", "375", "375");
    assertThat(states.get("1").recoveryStatus()).isEqualTo(Status.RECOVERED);
    assertThat(states.get("1").droppedCallbacks()).isOne();
    assertThat(values.get("1").last()).isEqualByComparingTo("100");
    assertThat(states.get("2").subscriptionAttempt()).isOne();
  }

  @Test
  void groupAtThresholdWaitsEightSecondsAndInvalidatesTimers() {
    w.group = true;
    w.linesReset = () -> lines.clear(false);
    var a = add(1);
    var b = add(2);
    var c = add(3);
    var d = add(4);
    feed(a, 9);
    feed(b, 4);
    feed(c, 9);
    feed(d, 0);
    w.advance(7);
    assertThat(w.cancels).isZero();
    assertThat(w.rebuilds).isZero();
    w.advance(1);
    assertThat(w.rebuilds).isOne();
    w.advance(600);
    assertThat(w.sent).hasSize(4);
  }

  @Test
  void lateCloseCancelsAggregateTimeout() {
    w.group = true;
    var a = add(1);
    var b = add(2);
    feed(a, 9);
    feed(b, 9);
    w.advance(6);
    a.item(new TickRow(9, 99));
    w.advance(4);
    assertThat(w.rebuilds).isZero();
    assertThat(w.cancels).isOne();
  }

  @Test
  void delayedAndPermissionErrorsAreNotMissingRealtime() {
    w.group = true;
    var a = add(1);
    var b = add(2);
    var c = add(3);
    var d = add(4);
    feed(a, 9);
    feed(b, 9);
    c.item(new MarketDataTypeRow(3));
    d.error(new RequestRejectedException(Broker.IBKR, 354, "permission"));
    w.advance(40);
    assertThat(w.rebuilds).isZero();
  }

  @Test
  void removalAndIdleCancelGroupTask() {
    w.group = true;
    feed(add(1), 4);
    feed(add(2), 4);
    lines.retain(Set.of("2"));
    lines.clear(true);
    w.advance(600);
    assertThat(w.rebuilds).isZero();
    assertThat(w.sent).hasSize(2);
  }

  @Test
  void threeMissingCannotReissueARestrictedFourth() {
    w.group = true;
    for (int i = 1; i <= 3; i++) feed(add(i), 9);
    add(4).error(new RequestRejectedException(Broker.IBKR, 354, "permission"));
    w.advance(30);
    assertThat(w.rebuilds).isZero();
  }

  @Test
  void missingTimestampsAloneCannotResetTheSocket() {
    w.group = true;
    feed(add(1), 45);
    feed(add(2), 45);
    w.advance(12);
    assertThat(w.rebuilds).isZero();
    assertThat(w.cancels).isPositive();
  }

  @Test
  void thresholdRequiresTwoAndThreeQuarters() {
    assertThat(IbkrHoldingQuotes.widespread(1, 1)).isFalse();
    assertThat(IbkrHoldingQuotes.widespread(2, 3)).isFalse();
    assertThat(IbkrHoldingQuotes.widespread(3, 4)).isTrue();
    assertThat(IbkrHoldingQuotes.widespread(4, 6)).isFalse();
  }

  @Test
  void farmsAreIndependent() {
    assertThat(IbkrConnection.marketReady(Map.of("usfarm", 2104, "other", 2103))).isTrue();
    assertThat(IbkrConnection.marketReady(Map.of("usfarm", 2103, "other", 2104))).isFalse();
    assertThat(IbkrConnection.marketReady(Map.of("usfarm", 2119))).isFalse();
    assertThat(IbkrConnection.marketReady(Map.of("usfarm", 2108))).isTrue();
  }

  @Test
  void plainAfterSecondTimeout() {
    add(1);
    w.advance(17);
    assertThat(w.modes).containsExactly("375", "375", "");
    feed(w.map.get(3), 0);
    w.advance(600);
    assertThat(states.get("1").recoveryStatus()).isEqualTo(Status.DEGRADED);
    assertThat(w.jobs).isEmpty();
  }

  @Test
  void previousTradeDoesNotTriggerRetries() {
    var h = add(1);
    h.item(new MarketDataTypeRow(1));
    h.item(new TradeTimeRow("" + w.now().minusSeconds(86400).getEpochSecond(), false));
    h.item(new TickRow(4, 100));
    h.item(new TickRow(9, 99));
    w.advance(900);
    assertThat(w.cancels).isZero();
  }

  @Test
  void cooldownAndStop() {
    add(1);
    w.advance(626);
    assertThat(w.sent).hasSize(3);
    assertThat(states.get("1").recoveryStatus()).isEqualTo(Status.COOLDOWN);
    w.advance(2);
    assertThat(w.sent).hasSize(4);
    lines.clear(true);
    w.advance(900);
    assertThat(w.map).isEmpty();
    assertThat(w.sent).hasSize(4);
  }

  @Test
  void soldInGap() {
    add(1);
    w.advance(5);
    lines.retain(Set.of());
    w.advance(600);
    assertThat(w.sent).hasSize(1);
    assertThat(w.jobs).isEmpty();
  }

  @Test
  void disconnectBeforeRetry() {
    add(1);
    w.advance(5);
    w.session = new Object();
    w.advance(30);
    lines.clear(false);
    assertThat(w.sent).hasSize(1);
    assertThat(w.map).isEmpty();
  }

  @Test
  void farmAndPacing() {
    w.ready = false;
    add(1);
    w.advance(6);
    assertThat(w.sent).isEmpty();
    w.ready = true;
    w.busy = true;
    w.advance(5);
    assertThat(w.map).isEmpty();
    w.busy = false;
    w.advance(1);
    assertThat(w.sent).hasSize(1);
    w.busy = true;
    w.advance(8);
    assertThat(w.cancels).isZero();
    feed(w.map.get(w.id), 0);
    w.advance(30);
    assertThat(w.cancels).isZero();
  }

  @Test
  void deniedDoesNotLoop() {
    var a = add(1);
    a.error(new RequestRejectedException(Broker.IBKR, 354, "denied"));
    w.advance(800);
    assertThat(w.sent).hasSize(1);
    assertThat(states.get("1").recoveryReason()).isEqualTo(Reason.PERMISSION);
  }

  @ParameterizedTest
  @ValueSource(ints = {2, 3, 4})
  void nonRealtime(int type) {
    add(1).item(new MarketDataTypeRow(type));
    w.advance(900);
    assertThat(w.cancels).isZero();
  }

  @Test
  void boundedBurst() {
    for (int i = 1; i <= 30; i++) add(i);
    w.advance(61);
    assertThat(w.sent).hasSize(42);
    w.advance(180);
    assertThat(w.sent).hasSize(78);
    w.advance(60);
    assertThat(w.sent).hasSize(90);
    for (int i = 31; i < w.sent.size(); i++) {
      assertThat(Duration.between(w.sent.get(i - 1), w.sent.get(i)))
          .isGreaterThanOrEqualTo(Duration.ofSeconds(1));
      if (i >= 42)
        assertThat(Duration.between(w.sent.get(i - 12), w.sent.get(i)))
            .isGreaterThanOrEqualTo(Duration.ofSeconds(60));
    }
  }

  @Test
  void budgetSurvivesIdle() {
    for (int i = 0; i < 4; i++) {
      add(1);
      w.advance(18);
      lines.clear(true);
    }
    assertThat(w.sent).hasSize(8);
  }

  @Test
  void cooldownIsNotBypassedByClosingThePage() {
    add(1);
    w.advance(28);
    lines.clear(true);
    add(1);
    w.advance(500);
    assertThat(w.sent).hasSize(4);
    w.advance(102);
    assertThat(w.sent).hasSize(5);
  }

  @Test
  void delayedNotificationCannotRestoreOldRealtimeEvidence() {
    var a = add(1);
    feed(a, 0);
    a.error(new RequestRejectedException(Broker.IBKR, 10167, "delayed"));
    a.item(new TickRow(68, 105));
    assertThat(values.get("1").delayed()).isTrue();
    assertThat(values.get("1").priorClose()).isNull();
    assertThat(values.get("1").lastTradeAt()).isNull();
    w.advance(100);
    assertThat(w.cancels).isZero();
  }

  @Test
  void reconnectedStreamIgnoresOldTimeoutAndTicks() {
    var a = add(1);
    var expired = w.jobs.getFirst().task();
    lines.clear(false);
    w.session = new Object();
    var b = add(1);
    feed(b, 0);
    expired.run();
    a.item(new TickRow(4, 10));
    w.advance(40);
    assertThat(values.get("1").last()).isEqualByComparingTo("100");
    assertThat(w.cancels).isZero();
    assertThat(w.map).containsOnlyKeys(2);
  }

  @Test
  void missingTimestampDoesNotEnterHistoryBudget() {
    var a = add(1);
    feed(a, 45);
    w.advance(6);
    feed(w.map.get(2), 0);
    assertThat(states.get("1").recoveryReason()).isEqualTo(Reason.NO_TIME);
    assertThat(states.get("1").subscriptionGeneration()).isEqualTo(2);
    assertThat(states.get("1").nextRetryAt()).isNull();
  }
}
