package org.jdkxx.trader.core.marketdata.quotes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import org.jdkxx.trader.domain.Instrument;
import org.jdkxx.trader.domain.Quote;
import org.jdkxx.trader.domain.SessionClock;

/**
 * In-memory cache of the latest quotes (not persisted) plus push statistics (total, last time,
 * per-second buckets for the last 60 seconds). Every quote carries an increasing version number,
 * and the stream takes "what changed since the previous frame" by version.
 *
 * <p>Concurrency: written by the gateway's quote listener, read by the SSE stream thread and REST
 * threads. {@link #accept} puts the entry first and only then publishes its version, so once a
 * reader sees {@link #currentVersion()} = v every entry up to v is already in the map; a reader
 * that takes the version before scanning never moves its cursor past a quote it did not see (it may
 * see a newer entry early and send it twice, which is harmless). Before the 2026-10-31 review the
 * version was bumped before the put and the stream could skip a quote until the instrument's next
 * update. accept is synchronized so that version allocation and publication stay in order even if
 * more than one thread ever writes. The per-second buckets are approximate (reset and increment are
 * not atomic together).
 */
public class QuoteCache {
  private final java.util.function.Supplier<SessionClock.View> sessions;
  private volatile boolean connected = true;

  private record Window(
      org.jdkxx.trader.domain.MarketSession session,
      java.time.LocalDate date,
      java.time.LocalDate close,
      boolean connected) {}

  private Window window;

  QuoteCache() {
    this(null);
  }

  public QuoteCache(java.util.function.Supplier<SessionClock.View> sessions) {
    this.sessions = sessions;
  }

  public void disconnected() {
    connected = false;
  }

  public synchronized void connected() {
    clear();
    connected = true;
  }

  private synchronized void refresh() {
    if (sessions != null) refresh(sessions.get());
  }

  private synchronized void refresh(SessionClock.View view) {
    var next =
        new Window(
            view.futuSession(), view.sessionTradeDate(), view.lastRegularTradeDate(), connected);
    if (next.equals(window)) return;
    window = next;
    for (var item : quotes.values()) {
      var q = item.quote();
      var updated = SessionQuotes.resolve(q, q, view, next.connected());
      if (!updated.equals(q)) put(updated);
    }
  }

  private void put(Quote q) {
    long v = version.get() + 1;
    quotes.put(q.instrument(), new Versioned(q, v));
    version.set(v);
  }

  private final ConcurrentHashMap<Instrument, Versioned> quotes = new ConcurrentHashMap<>();
  private final AtomicLong version = new AtomicLong();
  private final AtomicLong pushes = new AtomicLong();
  private final AtomicLongArray perSecond = new AtomicLongArray(60);
  private final AtomicLongArray perSecondStamp = new AtomicLongArray(60);
  private volatile Instant lastPushAt;

  public record Versioned(Quote quote, long version) {}

  public synchronized void accept(Quote q) {
    if (sessions != null) {
      if (!connected) return;
      var view = sessions.get();
      refresh(view);
      var previous = quotes.get(q.instrument());
      if (previous != null && previous.quote().receivedAt().isAfter(q.receivedAt())) return;
      q = SessionQuotes.resolve(q, previous == null ? null : previous.quote(), view, true);
    }
    put(q);
    pushes.incrementAndGet();
    Instant now = q.receivedAt();
    lastPushAt = now;
    long sec = now.getEpochSecond();
    int i = (int) (sec % 60);
    if (perSecondStamp.get(i) != sec) {
      perSecondStamp.set(i, sec);
      perSecond.set(i, 0);
    }
    perSecond.incrementAndGet(i);
  }

  public synchronized Optional<Quote> get(Instrument instrument) {
    refresh();
    Versioned v = quotes.get(instrument);
    return Optional.ofNullable(v).map(Versioned::quote);
  }

  public synchronized List<Quote> all() {
    refresh();
    List<Quote> out = new ArrayList<>(quotes.size());
    quotes.values().forEach(v -> out.add(v.quote()));
    out.sort((a, b) -> a.instrument().symbol().compareTo(b.instrument().symbol()));
    return out;
  }

  /** Quotes whose version is greater than sinceVersion, sorted by symbol. */
  public synchronized List<Quote> changedSince(long sinceVersion) {
    refresh();
    List<Quote> out = new ArrayList<>();
    for (Versioned v : quotes.values()) {
      if (v.version() > sinceVersion) {
        out.add(v.quote());
      }
    }
    out.sort((a, b) -> a.instrument().symbol().compareTo(b.instrument().symbol()));
    return out;
  }

  public synchronized long currentVersion() {
    refresh();
    return version.get();
  }

  private volatile long removedAt;

  long removedAt() {
    return removedAt;
  }

  public synchronized void remove(Collection<Instrument> instruments) {
    int before = quotes.size();
    instruments.forEach(quotes::remove);
    if (before != quotes.size()) removedAt = version.incrementAndGet();
  }

  public synchronized void clear() {
    if (!quotes.isEmpty()) {
      quotes.clear();
      removedAt = version.incrementAndGet();
    }
  }

  public int size() {
    return quotes.size();
  }

  public long totalPushes() {
    return pushes.get();
  }

  public Instant lastPushAt() {
    return lastPushAt;
  }

  /**
   * Number of pushes in the last 60 seconds (by receive time; a bucket counts only if stamped
   * within the window).
   */
  public long pushesLastMinute() {
    long now = Instant.now().getEpochSecond();
    long sum = 0;
    for (int i = 0; i < 60; i++) {
      if (now - perSecondStamp.get(i) < 60) {
        sum += perSecond.get(i);
      }
    }
    return sum;
  }

  Map<Instrument, Versioned> snapshot() {
    return Map.copyOf(quotes);
  }
}
