package org.jdkxx.trader.gateway.ibkr;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ib.client.Contract;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntConsumer;
import org.jdkxx.trader.common.ratelimit.RateLimiter;
import org.jdkxx.trader.gateway.*;
import org.jdkxx.trader.gateway.support.ConnectionSupervisor;
import org.junit.jupiter.api.*;
import org.mockito.MockedConstruction;

class IbkrQuoteChannelTest {
  final List<IntConsumer> signals = new ArrayList<>();
  final List<GatewayListener> callbacks = new ArrayList<>();
  final List<Runnable> timers = new ArrayList<>();
  final List<Long> waits = new ArrayList<>();
  final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
  final LiveAccountListener listener = mock(LiveAccountListener.class);
  final RateLimiter shared = mock(RateLimiter.class);
  final IbkrQuoteChannel channel =
      new IbkrQuoteChannel(
          IbkrProperties.disabled(),
          1,
          shared,
          scheduler,
          Runnable::run,
          new IbkrHoldingQuotes.Budget());
  MockedConstruction<IbkrConnection> links;
  MockedConstruction<ConnectionSupervisor> guards;

  @BeforeEach
  void setup() {
    channel.listener(listener);
    doAnswer(
            i -> {
              timers.add(i.getArgument(0));
              waits.add(i.getArgument(1, Long.class));
              return mock(ScheduledFuture.class);
            })
        .when(scheduler)
        .schedule(any(Runnable.class), anyLong(), any());
    links =
        mockConstruction(
            IbkrConnection.class,
            (m, c) -> {
              assertThat(c.arguments().getLast()).isSameAs(shared);
              var token = new Object();
              doAnswer(
                      i -> {
                        signals.add(i.getArgument(0));
                        return null;
                      })
                  .when(m)
                  .onQuoteSignal(any());
              when(m.sessionToken()).thenReturn(token);
              when(m.quoteFarmReady()).thenReturn(true);
              when(m.tryQuote(same(token), any())).thenReturn(IbkrHoldingQuotes.Send.SENT);
            });
    guards =
        mockConstruction(
            ConnectionSupervisor.class,
            (m, c) -> {
              doAnswer(
                      i -> {
                        callbacks.add(i.getArgument(0));
                        return null;
                      })
                  .when(m)
                  .addListener(any());
              when(m.connect()).thenReturn(CompletableFuture.completedFuture(null));
            });
  }

  @AfterEach
  void end() {
    channel.shutdown();
    guards.close();
    links.close();
  }

  void add() {
    var c = new Contract();
    c.symbol("TEST");
    c.secType("STK");
    c.currency("USD");
    channel.ensure("1", c);
  }

  @Test
  void idleAndStaleCallbacksCannotReviveSession() {
    add();
    add();
    assertThat(links.constructed()).hasSize(1);
    verify(links.constructed().getFirst()).tryQuote(any(), any());
    callbacks.getFirst().onDisconnected(null, "lost");
    var retry = timers.getLast();
    assertThat(waits.getLast()).isEqualTo(2L);
    channel.clear(true);
    retry.run();
    assertThat(channel.snapshot().state()).isEqualTo("IDLE");
    add();
    signals.getFirst().accept(326);
    callbacks.getFirst().onDisconnected(null, "stale");
    assertThat(channel.snapshot().state()).isEqualTo("CONNECTED");
    assertThat(links.constructed()).hasSize(2);
    channel.retain(Set.of());
    assertThat(channel.snapshot().state()).isEqualTo("IDLE");
  }

  @Test
  void conflictIsTerminalEvenAfterIdle() {
    add();
    signals.getFirst().accept(326);
    channel.clear(true);
    add();
    assertThat(channel.snapshot().state()).isEqualTo("CONFLICT");
    assertThat(links.constructed()).hasSize(1);
    verify(listener).onPricesReset();
  }

  @Test
  void reconnectBudgetSurvivesIdle() {
    for (int i = 0; i < 2; i++) {
      add();
      callbacks.getLast().onDisconnected(null, "lost");
      assertThat(waits.getLast()).isEqualTo(2L);
      timers.getLast().run();
      assertThat(channel.snapshot().remaining()).isEqualTo(1 - i);
      channel.clear(true);
    }
    add();
    callbacks.getLast().onDisconnected(null, "lost");
    assertThat(waits.getLast()).isEqualTo(600L);
    assertThat(channel.snapshot().state()).isEqualTo("COOLDOWN");
  }

  @Test
  void repeatFailureDoesNotLoop() {
    add();
    callbacks.getFirst().onDisconnected(null, "a");
    timers.getLast().run();
    callbacks.getLast().onDisconnected(null, "b");
    assertThat(waits.getLast()).isEqualTo(600L);
    assertThat(channel.snapshot().rebuilds()).isOne();
  }

  @Test
  void linkLossClearsStaleQuotes() {
    add();
    var connection = links.constructed().getFirst();
    when(connection.quoteFarmReady()).thenReturn(false);
    signals.getFirst().accept(1100);
    verify(listener).onPricesReset();
    assertThat(channel.snapshot().state()).isEqualTo("WAITING_FARM");
    when(connection.quoteFarmReady()).thenReturn(true);
    signals.getFirst().accept(1102);
    assertThat(channel.snapshot().state()).isEqualTo("CONNECTED");
    signals.getFirst().accept(1101);
    verify(listener, times(2)).onPricesReset();
    verify(connection, times(2)).tryQuote(any(), any());
    assertThat(waits.getLast()).isBetween(1L, 1000L);
  }
}
