package org.jdkxx.trader.gateway.ibkr;

import com.ib.client.Contract;
import com.ib.client.EClientSocket;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.jdkxx.trader.common.ratelimit.RateLimiter;
import org.jdkxx.trader.domain.*;
import org.jdkxx.trader.gateway.*;
import org.jdkxx.trader.gateway.support.*;

/** All mutations run on account dispatch. Each dial owns fresh handlers, facts and parser state. */
final class IbkrQuoteChannel implements HoldingQuoteBook {
  private final IbkrProperties props;
  private final RateLimiter shared;
  private final ScheduledExecutorService scheduler;
  private final Executor dispatch;
  private final IbkrHoldingQuotes.Budget budget;
  private final Map<String, Contract> wanted = new LinkedHashMap<>();
  private final Deque<Instant> rebuilds = new ArrayDeque<>();
  private LiveAccountListener listener;
  private Session current;
  private long generation;
  private boolean rebuilt, closed, conflict, replaying;
  private ScheduledFuture<?> pending;
  private volatile QuoteLink view = QuoteLink.idle();
  private String reason;
  private Instant next;
  private int total;

  IbkrQuoteChannel(
      IbkrProperties p,
      int identity,
      RateLimiter shared,
      ScheduledExecutorService scheduler,
      Executor dispatch,
      IbkrHoldingQuotes.Budget budget) {
    props =
        new IbkrProperties(
            true,
            false,
            p.host(),
            p.port(),
            identity,
            null,
            p.primaryExchange(),
            p.connectTimeout(),
            p.requestTimeout(),
            p.heartbeatInterval(),
            p.heartbeatTimeout(),
            p.messageRatePerSecond(),
            new IbkrProperties.Reconnect(Duration.ofSeconds(2), Duration.ofSeconds(2), 0));
    this.shared = shared;
    this.scheduler = scheduler;
    this.dispatch = dispatch;
    this.budget = budget;
  }

  void listener(LiveAccountListener l) {
    listener = l;
  }

  QuoteLink snapshot() {
    return view;
  }

  public int size() {
    return wanted.size();
  }

  public void retain(Set<String> keys) {
    wanted.keySet().retainAll(keys);
    if (wanted.isEmpty()) clear(true);
    else if (current != null) current.lines.retain(keys);
  }

  public void ensure(String key, Contract src) {
    wanted.put(key, src);
    if (current == null) start();
    else if (current.ready) current.lines.ensure(key, src);
  }

  private void start() {
    if (closed || conflict || wanted.isEmpty() || pending != null || current != null) return;
    generation++;
    current = new Session();
    current.connect();
  }

  private void drop() {
    if (pending != null) pending.cancel(false);
    pending = null;
    next = null;
    var s = current;
    current = null;
    if (s != null) {
      s.lines.clear(false);
      s.guard.disconnect();
      s.connection.shutdown();
      listener.onPricesReset();
    }
  }

  public void clear(boolean cancel) {
    wanted.clear();
    drop();
    rebuilt = false;
    replaying = false;
    if (!conflict) reason = null;
    publish(conflict ? "CONFLICT" : "IDLE");
  }

  void shutdown() {
    closed = true;
    clear(true);
  }

  private void trim(Instant now) {
    while (!rebuilds.isEmpty() && !rebuilds.getFirst().plusSeconds(600).isAfter(now))
      rebuilds.removeFirst();
  }

  private void retry(String why) {
    drop();
    reason = why;
    if (conflict || closed || wanted.isEmpty()) return;
    var now = Instant.now();
    trim(now);
    boolean cool = rebuilt || rebuilds.size() >= 2;
    long delay = cool ? 600 : 2;
    next = now.plusSeconds(delay);
    publish(cool ? "COOLDOWN" : "RECONNECTING");
    long ticket = generation;
    pending =
        scheduler.schedule(
            () ->
                dispatch.execute(
                    () -> {
                      if (pending == null || generation != ticket || closed || wanted.isEmpty())
                        return;
                      pending = null;
                      next = null;
                      var time = Instant.now();
                      trim(time);
                      if (rebuilds.size() >= 2) {
                        retry("BUDGET");
                        return;
                      }
                      rebuilds.add(time);
                      total++;
                      rebuilt = !cool;
                      replaying = true;
                      start();
                    }),
            delay,
            TimeUnit.SECONDS);
  }

  private void publish(String state) {
    trim(Instant.now());
    var s = current;
    var stats = s == null ? null : s.handlers;
    view =
        new QuoteLink(
            state,
            generation,
            total,
            2 - rebuilds.size(),
            reason,
            s == null ? null : s.connected,
            s == null ? null : s.connection.farmReadyAt(),
            s == null ? null : s.sent,
            next,
            stats == null ? 0 : stats.last.sum(),
            stats == null ? 0 : stats.close.sum(),
            stats == null ? 0 : stats.time.sum(),
            stats == null ? 0 : stats.detail.sum(),
            stats == null ? 0 : stats.discarded.sum(),
            stats == null ? 0 : stats.rejected.sum());
  }

  private final class Session implements IbkrLiveAccount.Wire {
    final IbkrSubscriptions handlers = new IbkrSubscriptions(dispatch);
    final IbkrConnection connection =
        new IbkrConnection(
            props,
            new IbkrRequestRegistry(scheduler, dispatch, props.requestTimeout()),
            handlers,
            new IbkrFacts(),
            dispatch,
            shared);
    final ConnectionSupervisor guard =
        new ConnectionSupervisor(
            Broker.IBKR, "盈透持仓行情", connection, props.supervisorSettings(), scheduler);
    final IbkrHoldingQuotes lines = new IbkrHoldingQuotes(this, budget, () -> listener);
    Instant connected, sent, waitingSince;
    final Set<String> compensation = replaying ? new HashSet<>(wanted.keySet()) : new HashSet<>();

    public boolean recoverySend(String key) {
      return compensation.contains(key);
    }

    public void recoveredSend(String key) {
      compensation.remove(key);
    }

    boolean ready;

    void connect() {
      publish("CONNECTING");
      connection.onClosed(guard::onTransportClosed);
      connection.onQuoteSignal(code -> dispatch.execute(() -> signal(code)));
      guard.addListener(
          new GatewayListener() {
            @Override
            public void onDisconnected(Broker broker, String why) {
              dispatch.execute(
                  () -> {
                    if (current == Session.this) retry("DISCONNECTED");
                  });
            }
          });
      guard
          .connect()
          .whenCompleteAsync(
              (v, e) -> {
                if (current != this) return;
                if (e != null) {
                  retry("CONNECT_FAILED");
                  return;
                }
                connected = now();
                waitingSince = connected;
                awaitFarm();
              },
              dispatch);
    }

    void awaitFarm() {
      if (current != this || ready) return;
      if (!farmReady()) {
        if (!now().isBefore(waitingSince.plusSeconds(15))) {
          retry("FARM_TIMEOUT");
          return;
        }
        publish("WAITING_FARM");
        later(Duration.ofMillis(250), this::awaitFarm);
        return;
      }
      ready = true;
      publish("CONNECTED");
      wanted.forEach(lines::ensure);
    }

    void signal(int code) {
      if (current != this) return;
      if (code == 326) {
        conflict = true;
        reason = "IDENTITY_CONFLICT";
        drop();
        publish("CONFLICT");
        return;
      }
      if (code == 1100 || ((code == 2103 || code == 2119) && !farmReady())) {
        if (ready) {
          ready = false;
          compensation.addAll(wanted.keySet());
          lines.clear(true);
          listener.onPricesReset();
          publish("WAITING_FARM");
          waitingSince = now();
          later(Duration.ofMillis(250), this::awaitFarm);
        }
      } else if (code == 1101 || code == 1102 || code == 2104 || code == 2108) {
        if (code == 1101 && ready) {
          compensation.addAll(wanted.keySet());
          ready = false;
          lines.clear(true);
          listener.onPricesReset();
        }
        if (connected != null && !ready && farmReady()) awaitFarm();
      }
    }

    public boolean groupRecoveryAllowed() {
      return current == this && !rebuilt && farmReady();
    }

    public void recoverGroup() {
      if (groupRecoveryAllowed()) retry("MISSING_BATCH");
    }

    public void changed() {
      if (current == this && ready) publish("CONNECTED");
    }

    public Object sessionToken() {
      return current == this ? connection.sessionToken() : null;
    }

    public boolean farmReady() {
      return current == this && connection.quoteFarmReady();
    }

    public int nextId() {
      return connection.nextId();
    }

    public void open(int id, IbkrSubscriptions.Handler handler) {
      handlers.open(id, handler);
    }

    public void close(int id) {
      handlers.close(id);
    }

    public Instant now() {
      return Instant.now();
    }

    public Runnable later(Duration d, Runnable task) {
      var f =
          scheduler.schedule(
              () ->
                  dispatch.execute(
                      () -> {
                        if (current == this) task.run();
                      }),
              d.toMillis(),
              TimeUnit.MILLISECONDS);
      return () -> f.cancel(false);
    }

    public IbkrHoldingQuotes.Send tryQuote(Object token, Consumer<EClientSocket> action) {
      var result = connection.tryQuote(token, action);
      if (sent == null && result == IbkrHoldingQuotes.Send.SENT) sent = now();
      return result;
    }

    public boolean subscribe(String what, Consumer<EClientSocket> request) {
      throw new UnsupportedOperationException();
    }

    public void unsubscribe(String what, Consumer<EClientSocket> cancel) {
      connection.unsubscribe(what, cancel);
    }
  }
}
