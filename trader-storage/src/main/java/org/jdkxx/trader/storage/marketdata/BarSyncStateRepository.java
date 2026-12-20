package org.jdkxx.trader.storage.marketdata;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Per-instrument bar sync state ({@code bar_sync_state}): depth reached (NONE / KL1000 via the
 * subscription channel / HIST20Y via the history channel), covered range, last error, and when
 * price-adjustment factors were last fetched. Rows are created lazily by whichever write comes
 * first.
 */
@Repository
@ConditionalOnProperty(name = "trader.storage.enabled", havingValue = "true")
public class BarSyncStateRepository {

  private static final RowMapper<BarSyncState> MAPPER =
      (rs, i) ->
          new BarSyncState(
              rs.getLong("instrument_id"),
              rs.getString("depth"),
              rs.getDate("earliest_date") == null
                  ? null
                  : rs.getDate("earliest_date").toLocalDate(),
              rs.getDate("latest_date") == null ? null : rs.getDate("latest_date").toLocalDate(),
              rs.getInt("bar_count"),
              rs.getTimestamp("last_success_at") == null
                  ? null
                  : rs.getTimestamp("last_success_at").toInstant(),
              rs.getString("last_error"),
              rs.getTimestamp("hist_quota_used_at") == null
                  ? null
                  : rs.getTimestamp("hist_quota_used_at").toInstant(),
              rs.getTimestamp("rehab_fetched_at") == null
                  ? null
                  : rs.getTimestamp("rehab_fetched_at").toInstant());

  private final JdbcTemplate jdbc;

  public BarSyncStateRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<BarSyncState> find(long instrumentId) {
    return jdbc
        .query("SELECT * FROM bar_sync_state WHERE instrument_id = ?", MAPPER, instrumentId)
        .stream()
        .findFirst();
  }

  public List<BarSyncState> findAll() {
    return jdbc.query("SELECT * FROM bar_sync_state", MAPPER);
  }

  /**
   * Records a successful sync: updates the covered range and depth.
   *
   * <p><b>depth only ever goes up</b> (ranked NONE &lt; KL1000 &lt; HIST20Y via {@code
   * array_position}): the daily increment fetches only 6 bars per instrument (1 missing + 5
   * overlap), so {@code n < fullCount} passes NONE. That used to overwrite an already reached
   * KL1000 with NONE, and the "depth" of every universe instrument showed NONE forever; the same
   * root cause as the barCount stuck at 6 fixed in 3.0.7 (found in the 2026-09-25 full-project
   * review). Previously only HIST20Y was protected, not KL1000.
   *
   * <p>The covered range only widens ({@code LEAST}/{@code GREATEST} ignore NULLs), whereas {@code
   * bar_count} is overwritten with whatever the caller passes. The history-quota timestamp is only
   * set when this call used the quota, otherwise the previous value is kept.
   */
  public void success(
      long instrumentId,
      String depth,
      LocalDate earliest,
      LocalDate latest,
      int barCount,
      boolean usedHistQuota) {
    jdbc.update(
        """
        INSERT INTO bar_sync_state (instrument_id, depth, earliest_date, latest_date, bar_count, last_success_at, last_error, hist_quota_used_at)
        VALUES (?, ?, ?, ?, ?, now(), NULL, ?)
        ON CONFLICT (instrument_id) DO UPDATE SET
            depth = CASE WHEN array_position(ARRAY['NONE', 'KL1000', 'HIST20Y'], bar_sync_state.depth)
                              >= array_position(ARRAY['NONE', 'KL1000', 'HIST20Y'], EXCLUDED.depth)
                         THEN bar_sync_state.depth ELSE EXCLUDED.depth END,
            earliest_date = LEAST(COALESCE(bar_sync_state.earliest_date, EXCLUDED.earliest_date), EXCLUDED.earliest_date),
            latest_date = GREATEST(COALESCE(bar_sync_state.latest_date, EXCLUDED.latest_date), EXCLUDED.latest_date),
            bar_count = EXCLUDED.bar_count, last_success_at = now(), last_error = NULL,
            hist_quota_used_at = COALESCE(EXCLUDED.hist_quota_used_at, bar_sync_state.hist_quota_used_at), updated_at = now()\
        """,
        instrumentId,
        depth,
        earliest == null ? null : Date.valueOf(earliest),
        latest == null ? null : Date.valueOf(latest),
        barCount,
        usedHistQuota ? Timestamp.from(Instant.now()) : null);
  }

  /**
   * Ids whose price-adjustment factors were never refreshed or were refreshed before {@code
   * olderThan}, chosen only from the given candidates. Never-refreshed ones come first. The
   * candidates are unnested from an array parameter so instruments without a state row are still
   * returned (via the LEFT JOIN).
   */
  public List<Long> rehabStale(java.util.Collection<Long> candidates, Instant olderThan) {
    if (candidates.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        """
        SELECT c.id FROM unnest(?::bigint[]) AS c(id)
        LEFT JOIN bar_sync_state s ON s.instrument_id = c.id
        WHERE s.rehab_fetched_at IS NULL OR s.rehab_fetched_at < ?
        ORDER BY s.rehab_fetched_at NULLS FIRST\
        """,
        (rs, i) -> rs.getLong(1),
        candidates.toArray(Long[]::new),
        Timestamp.from(olderThan));
  }

  /** Records the last error without touching depth, range or the last success time. */
  public void error(long instrumentId, String error) {
    jdbc.update(
        """
        INSERT INTO bar_sync_state (instrument_id, depth, last_error) VALUES (?, 'NONE', ?)
        ON CONFLICT (instrument_id) DO UPDATE SET last_error = EXCLUDED.last_error, updated_at = now()\
        """,
        instrumentId,
        error);
  }

  public record PaperData(
      long id,
      String symbol,
      boolean usable,
      Instant fetched,
      LocalDate gap,
      int missingCount,
      int unsettledCount,
      LocalDate firstUnsettled,
      boolean calendarComplete,
      int distance,
      boolean invalidAction,
      boolean needsLatestBar) {
    public PaperData(long id, String symbol, boolean usable, Instant fetched, LocalDate gap) {
      this(
          id,
          symbol,
          usable,
          fetched,
          gap,
          gap == null ? 0 : 1,
          0,
          null,
          true,
          gap == null ? 0 : 1,
          false,
          false);
    }
  }

  /** A recorded blank bar is different from an absent or intraday bar. */
  public List<PaperData> paperData(
      Map<Long, LocalDate> starts, LocalDate through, String zone, java.time.LocalTime settled) {
    if (starts.isEmpty()) return List.of();
    Long[] ids = starts.keySet().toArray(Long[]::new);
    String[] dates =
        java.util.Arrays.stream(ids).map(id -> starts.get(id).toString()).toArray(String[]::new);
    return jdbc.query(
        """
        WITH bounds AS (SELECT ?::date AS last_day, ?::time AS settled, ?::text AS zone),
        calendar AS (
          SELECT trade_date, row_number() OVER(ORDER BY trade_date DESC) AS distance
          FROM trading_day, bounds WHERE market='US' AND trade_date BETWEEN ? AND last_day
        )
        SELECT c.id,i.symbol,i.resolve_status='RESOLVED' AND NOT i.delisted AS usable,
               s.rehab_fetched_at,g.*,
               EXISTS(SELECT 1 FROM rehab_factor r WHERE r.instrument_id=c.id
                 AND r.ex_date>c.first_day AND r.ex_date<=last_day AND (
                 ((company_act_flag & 1)<>0 AND (split_base<=0 OR split_ert<=0)) OR
                 ((company_act_flag & 2)<>0 AND (join_base<=0 OR join_ert<=0)) OR
                 ((company_act_flag & 4)<>0 AND (bonus_base<=0 OR bonus_ert<=0)) OR
                 (company_act_flag & 8)<>0)) AS invalid_action
        FROM bounds CROSS JOIN unnest(?::bigint[], ?::text[]::date[]) AS c(id, first_day)
        LEFT JOIN instrument i ON i.id=c.id
        LEFT JOIN bar_sync_state s ON s.instrument_id=c.id
        CROSS JOIN LATERAL (
          SELECT min(t.trade_date) FILTER(WHERE b.instrument_id IS NULL) AS gap,
                 count(*) FILTER(WHERE b.instrument_id IS NULL) AS missing,
                 count(*) FILTER(WHERE b.fetched_at<=((t.trade_date+settled) AT TIME ZONE zone)) AS unsettled,
                 min(t.trade_date) FILTER(WHERE b.fetched_at<=((t.trade_date+settled) AT TIME ZONE zone)) AS first_unsettled,
                 min(t.trade_date)=c.first_day AND max(t.trade_date)=last_day AS complete,
                 max(t.distance) FILTER(WHERE b.instrument_id IS NULL) AS distance,
                 bool_or(t.trade_date=last_day AND (b.instrument_id IS NULL
                     OR b.fetched_at<=((t.trade_date+settled) AT TIME ZONE zone))) AS needs_latest
          FROM calendar t LEFT JOIN daily_bar b ON b.instrument_id=c.id AND b.trade_date=t.trade_date AND b.trade_date BETWEEN c.first_day AND last_day
          WHERE t.trade_date>=c.first_day
        ) g
        ORDER BY c.id
        """,
        (rs, i) ->
            new PaperData(
                rs.getLong(1),
                rs.getString(2),
                rs.getBoolean(3),
                rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant(),
                rs.getObject(5, LocalDate.class),
                rs.getInt(6),
                rs.getInt(7),
                rs.getObject(8, LocalDate.class),
                rs.getBoolean(9),
                rs.getInt(10),
                rs.getBoolean(12),
                rs.getBoolean(11)),
        Date.valueOf(through),
        settled.toString(),
        zone,
        Date.valueOf(java.util.Collections.min(starts.values())),
        ids,
        dates);
  }
}
