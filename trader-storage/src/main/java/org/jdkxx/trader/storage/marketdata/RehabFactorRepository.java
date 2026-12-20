package org.jdkxx.trader.storage.marketdata;

import java.sql.Date;
import java.util.ArrayList;
import java.util.List;
import org.jdkxx.trader.domain.Instrument;
import org.jdkxx.trader.domain.RehabFactor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Price-adjustment factors per ex-date ({@code rehab_factor}, Futu convention: forward-adjusted
 * price = unadjusted price × fwd_a + fwd_b). Futu's factors are per-event ratios, not cumulative;
 * compounding happens in the reader.
 */
@Repository
@ConditionalOnProperty(name = "trader.storage.enabled", havingValue = "true")
public class RehabFactorRepository {

  private final JdbcTemplate jdbc;

  public RehabFactorRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** Marks the price-adjustment factors as refreshed now. */
  private void rehabFetched(long instrumentId) {
    jdbc.update(
        """
        INSERT INTO bar_sync_state (instrument_id, depth, rehab_fetched_at) VALUES (?, 'NONE', now())
        ON CONFLICT (instrument_id) DO UPDATE SET rehab_fetched_at = now(), updated_at = now()\
        """,
        instrumentId);
  }

  /**
   * Replaces all factors of the instrument (the broker recomputes historical factors, so appending
   * is not enough). Delete-then-insert, hence the transaction: a failure must not leave the
   * instrument with no factors, which would silently read as "no corporate actions". An empty reply
   * must not erase known structural events.
   */
  @Transactional
  public boolean replaceAll(long instrumentId, List<RehabFactor> factors) {
    var instrument = factors.isEmpty() ? null : factors.getFirst().instrument();
    // Lock before comparing. A missing state row is created inside this transaction.
    rehabFetched(instrumentId);
    if (factors.isEmpty()) {
      if (Boolean.TRUE.equals(
          jdbc.queryForObject(
              "SELECT EXISTS(SELECT 1 FROM rehab_factor WHERE instrument_id=? AND (company_act_flag"
                  + " & ?) <> 0)",
              Boolean.class,
              instrumentId,
              RehabFactor.STRUCTURAL))) throw new IllegalStateException("复权返回为空，保留既有结构性事件，请核对");
      return jdbc.update("DELETE FROM rehab_factor WHERE instrument_id = ?", instrumentId) > 0;
    }
    for (var f : factors) {
      if (f.has(RehabFactor.STRUCTURAL) && f.fwdA().signum() <= 0)
        throw new IllegalStateException("结构性事件的价格比例无效 " + f.exDate());
    }
    if (!changed(find(instrument, instrumentId), factors)) return false;
    jdbc.update("DELETE FROM rehab_factor WHERE instrument_id = ?", instrumentId);
    List<Object[]> args = new ArrayList<>(factors.size());
    for (RehabFactor f : factors) {
      args.add(
          new Object[] {
            instrumentId,
            Date.valueOf(f.exDate()),
            f.fwdA(),
            f.fwdB(),
            f.bwdA(),
            f.bwdB(),
            f.companyActFlag(),
            f.dividend(),
            f.spDividend(),
            f.splitBase(),
            f.splitErt(),
            f.joinBase(),
            f.joinErt(),
            f.bonusBase(),
            f.bonusErt(),
            f.transferBase(),
            f.transferErt()
          });
    }
    jdbc.batchUpdate(
        """
        INSERT INTO rehab_factor (instrument_id, ex_date, fwd_a, fwd_b, bwd_a, bwd_b, company_act_flag, dividend,
                                  sp_dividend, split_base, split_ert, join_base, join_ert, bonus_base, bonus_ert,
                                  transfer_base, transfer_ert)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (instrument_id, ex_date) DO UPDATE SET fwd_a = EXCLUDED.fwd_a, fwd_b = EXCLUDED.fwd_b,
            bwd_a = EXCLUDED.bwd_a, bwd_b = EXCLUDED.bwd_b, company_act_flag = EXCLUDED.company_act_flag,
            dividend = EXCLUDED.dividend, sp_dividend = EXCLUDED.sp_dividend, split_base = EXCLUDED.split_base,
            split_ert = EXCLUDED.split_ert, join_base = EXCLUDED.join_base, join_ert = EXCLUDED.join_ert,
            bonus_base = EXCLUDED.bonus_base, bonus_ert = EXCLUDED.bonus_ert, transfer_base = EXCLUDED.transfer_base,
            transfer_ert = EXCLUDED.transfer_ert, fetched_at = now()\
        """,
        args);
    return true;
  }

  /** Loads several instruments at once (grouped by instrument, ex-dates ascending). */
  public java.util.Map<Long, List<RehabFactor>> findMany(
      java.util.Map<Long, Instrument> instruments) {
    java.util.Map<Long, List<RehabFactor>> out = new java.util.HashMap<>();
    if (instruments.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT * FROM rehab_factor WHERE instrument_id = ANY (?) ORDER BY instrument_id, ex_date",
        rs -> {
          long id = rs.getLong("instrument_id");
          out.computeIfAbsent(id, k -> new ArrayList<>()).add(map(instruments.get(id), rs));
        },
        (Object) instruments.keySet().toArray(Long[]::new));
    return out;
  }

  private static RehabFactor map(Instrument instrument, java.sql.ResultSet rs)
      throws java.sql.SQLException {
    return new RehabFactor(
        instrument,
        rs.getDate("ex_date").toLocalDate(),
        rs.getBigDecimal("fwd_a"),
        rs.getBigDecimal("fwd_b"),
        rs.getBigDecimal("bwd_a"),
        rs.getBigDecimal("bwd_b"),
        rs.getLong("company_act_flag"),
        rs.getBigDecimal("dividend"),
        rs.getBigDecimal("sp_dividend"),
        rs.getInt("split_base"),
        rs.getInt("split_ert"),
        rs.getInt("join_base"),
        rs.getInt("join_ert"),
        rs.getInt("bonus_base"),
        rs.getInt("bonus_ert"),
        rs.getInt("transfer_base"),
        rs.getInt("transfer_ert"));
  }

  public List<RehabFactor> find(Instrument instrument, long instrumentId) {
    return jdbc.query(
        "SELECT * FROM rehab_factor WHERE instrument_id = ? ORDER BY ex_date",
        (rs, i) -> map(instrument, rs),
        instrumentId);
  }

  static boolean changed(List<RehabFactor> old, List<RehabFactor> fresh) {
    var byDate =
        fresh.stream().collect(java.util.stream.Collectors.toMap(RehabFactor::exDate, f -> f));
    boolean changed = old.size() != fresh.size();
    for (var previous : old) {
      var next = byDate.get(previous.exDate());
      long structural = previous.companyActFlag() & RehabFactor.STRUCTURAL;
      if (structural != 0 && (next == null || (next.companyActFlag() & structural) != structural))
        throw new IllegalStateException("复权缺少已有结构性事件 " + previous.exDate());
      if (next == null || !normalized(previous).equals(normalized(next))) changed = true;
    }
    return changed;
  }

  private static java.math.BigDecimal scaled(java.math.BigDecimal v, int scale) {
    return v == null ? null : v.setScale(scale, java.math.RoundingMode.HALF_UP);
  }

  private static RehabFactor normalized(RehabFactor f) {
    return new RehabFactor(
        f.instrument(),
        f.exDate(),
        scaled(f.fwdA(), 10),
        scaled(f.fwdB(), 10),
        scaled(f.bwdA(), 10),
        scaled(f.bwdB(), 10),
        f.companyActFlag(),
        scaled(f.dividend(), 6),
        scaled(f.spDividend(), 6),
        f.splitBase(),
        f.splitErt(),
        f.joinBase(),
        f.joinErt(),
        f.bonusBase(),
        f.bonusErt(),
        f.transferBase(),
        f.transferErt());
  }

  public java.util.Map<Long, java.time.Instant> fetchedAt(java.util.Collection<Long> ids) {
    java.util.Map<Long, java.time.Instant> out = new java.util.HashMap<>();
    if (!ids.isEmpty())
      jdbc.query(
          "SELECT instrument_id, rehab_fetched_at FROM bar_sync_state WHERE instrument_id=ANY (?)"
              + " AND rehab_fetched_at IS NOT NULL",
          rs -> {
            out.put(rs.getLong(1), rs.getTimestamp(2).toInstant());
          },
          (Object) ids.toArray(Long[]::new));
    return out;
  }
}
