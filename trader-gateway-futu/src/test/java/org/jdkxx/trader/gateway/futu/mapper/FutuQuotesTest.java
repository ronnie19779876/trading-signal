package org.jdkxx.trader.gateway.futu.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.futu.openapi.pb.QotCommon;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.jdkxx.trader.domain.MarketSession;
import org.jdkxx.trader.domain.Quote;
import org.junit.jupiter.api.Test;

class FutuQuotesTest {

  /**
   * Measured pre-market sample: curPrice frozen at the previous close 357.01, preMarket 359.89 /
   * +2.88.
   */
  private static QotCommon.BasicQot preMarketSample() {
    return QotCommon.BasicQot.newBuilder()
        .setSecurity(QotCommon.Security.newBuilder().setMarket(11).setCode("TSLA"))
        .setIsSuspended(false)
        .setListTime("2010-06-29")
        .setPriceSpread(0.01)
        .setUpdateTime("2026-09-02 16:00:00.231")
        .setHighPrice(360)
        .setOpenPrice(350)
        .setLowPrice(348)
        .setCurPrice(357.01)
        .setLastClosePrice(355.0)
        .setVolume(33951909L)
        .setTurnover(1.2E10)
        .setTurnoverRate(0.01)
        .setAmplitude(3.3)
        .setPreMarket(
            QotCommon.PreAfterMarketData.newBuilder()
                .setPrice(359.89)
                .setChangeVal(2.88)
                .setChangeRate(0.8067)
                .setVolume(172248))
        .setAfterMarket(
            QotCommon.PreAfterMarketData.newBuilder()
                .setPrice(356.85)
                .setChangeVal(-0.16)
                .setChangeRate(-0.0448)
                .setVolume(500000))
        .build();
  }

  @Test
  void 盘前取preMarket为有效价_常规时段取curPrice() {
    Quote pre = FutuQuotes.toQuote(preMarketSample(), MarketSession.PRE, Instant.EPOCH);
    assertThat(pre.price()).isEqualByComparingTo("359.89");
    assertThat(pre.change()).isEqualByComparingTo("2.88");
    assertThat(pre.rthPrice()).isEqualByComparingTo("357.01");
    assertThat(pre.preMarket().volume()).isEqualTo(172248);

    Quote rth = FutuQuotes.toQuote(preMarketSample(), MarketSession.RTH, Instant.EPOCH);
    assertThat(rth.price()).isEqualByComparingTo("357.01");
    assertThat(rth.change()).isEqualByComparingTo("2.01"); // 357.01 − 355
    assertThat(rth.changeRate()).isEqualByComparingTo("0.5662"); // 2.01 / 355 × 100

    Quote after = FutuQuotes.toQuote(preMarketSample(), MarketSession.AFTER, Instant.EPOCH);
    assertThat(after.price()).isEqualByComparingTo("356.85");
    assertThat(after.instrument().symbol()).isEqualTo("TSLA");
    assertThat(after.quoteTime()).isNotNull();
  }

  @Test
  void 基准价按时段取_盘前盘后用上一个常规收盘而不是券商的昨收() {
    // Outside regular hours the broker computes the change against the frozen curPrice (the last
    // regular close), while lastClose is still a day earlier. The displayed "reference price" must
    // be referenceClose, otherwise a reader computing the change themselves would not match what we
    // show
    Quote pre = FutuQuotes.toQuote(preMarketSample(), MarketSession.PRE, Instant.EPOCH);
    assertThat(pre.referenceClose()).isEqualByComparingTo("357.01");
    assertThat(pre.lastClose()).isEqualByComparingTo("355.0");
    assertThat(pre.price().subtract(pre.referenceClose())).isEqualByComparingTo(pre.change());

    Quote after = FutuQuotes.toQuote(preMarketSample(), MarketSession.AFTER, Instant.EPOCH);
    assertThat(after.referenceClose()).isEqualByComparingTo("357.01");

    Quote overnight = FutuQuotes.toQuote(preMarketSample(), MarketSession.OVERNIGHT, Instant.EPOCH);
    assertThat(overnight.referenceClose()).as("夜盘没有独立子结构时使用正常收盘价").isEqualByComparingTo("357.01");
    assertThat(overnight.price()).isEqualByComparingTo("357.01");

    Quote rth = FutuQuotes.toQuote(preMarketSample(), MarketSession.RTH, Instant.EPOCH);
    assertThat(rth.referenceClose()).as("常规时段就是券商的昨收").isEqualByComparingTo("355.0");

    Quote closed = FutuQuotes.toQuote(preMarketSample(), MarketSession.CLOSED, Instant.EPOCH);
    assertThat(closed.referenceClose()).isEqualByComparingTo("355.0");
  }

  @Test
  void 时段判定优先市场状态其次美东时钟() {
    ZonedDateTime et = ZonedDateTime.of(2026, 9, 3, 5, 58, 0, 0, ZoneId.of("America/New_York"));
    assertThat(FutuQuotes.session("PreMarketBegin", et)).isEqualTo(MarketSession.PRE);
    assertThat(FutuQuotes.session("Afternoon", et)).isEqualTo(MarketSession.RTH);
    assertThat(FutuQuotes.session("AfterHoursBegin", et)).isEqualTo(MarketSession.AFTER);
    assertThat(FutuQuotes.session("AfterHoursEnd", et)).isEqualTo(MarketSession.CLOSED);
    assertThat(FutuQuotes.session("NightOpen", et)).isEqualTo(MarketSession.OVERNIGHT);
    assertThat(FutuQuotes.session(null, et)).isEqualTo(MarketSession.PRE);
    assertThat(FutuQuotes.session("Whatever", et.withHour(10))).isEqualTo(MarketSession.RTH);
    assertThat(FutuQuotes.session(null, et.withHour(17))).isEqualTo(MarketSession.AFTER);
    assertThat(FutuQuotes.session(null, et.withHour(22))).isEqualTo(MarketSession.OVERNIGHT);
    assertThat(FutuQuotes.session(null, et.plusDays(2).withHour(10)))
        .isEqualTo(MarketSession.CLOSED); // Saturday
  }

  @Test
  void 现价不是有限数时报错并带标的_可空字段置空() {
    QotCommon.BasicQot nanCur = preMarketSample().toBuilder().setCurPrice(Double.NaN).build();
    assertThatThrownBy(() -> FutuQuotes.toQuote(nanCur, MarketSession.RTH, Instant.EPOCH))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("TSLA")
        .hasMessageContaining("2026-09-02");

    QotCommon.BasicQot nanOptional =
        preMarketSample().toBuilder()
            .setLastClosePrice(Double.NaN)
            .setTurnover(Double.NaN)
            .setOpenPrice(Double.NaN)
            .setPreMarket(
                QotCommon.PreAfterMarketData.newBuilder()
                    .setPrice(Double.NaN)
                    .setChangeVal(Double.NaN)
                    .setChangeRate(Double.NaN))
            .build();
    Quote q = FutuQuotes.toQuote(nanOptional, MarketSession.RTH, Instant.EPOCH);
    assertThat(q.price()).isEqualByComparingTo("357.01");
    assertThat(q.lastClose()).isNull();
    assertThat(q.change()).isNull();
    assertThat(q.turnover()).isNull();
    assertThat(q.open()).isNull();
    assertThat(q.preMarket().price()).isNull();
    assertThat(q.preMarket().change()).isNull();
  }

  @Test
  void 盘前还没有成交时基准取冻结的curPrice_涨跌为0_盘后不变() {
    // Found in the 2026-10-31 review: before the first pre-market trade preMarket.price is 0 and
    // the quote fell back to the regular-session values against lastClose, so the page showed
    // yesterday's full-day change as if it were pre-market and referenceClose contradicted the
    // Quote Javadoc. The broker shows 0 against the frozen curPrice (user chose option A)
    QotCommon.BasicQot noPreTrade =
        preMarketSample().toBuilder()
            .setPreMarket(QotCommon.PreAfterMarketData.newBuilder().setPrice(0))
            .clearOvernight()
            .build();

    Quote pre = FutuQuotes.toQuote(noPreTrade, MarketSession.PRE, Instant.EPOCH);
    assertThat(pre.price()).isEqualByComparingTo("357.01");
    assertThat(pre.referenceClose()).isEqualByComparingTo("357.01");
    assertThat(pre.change()).isEqualByComparingTo("0");
    assertThat(pre.changeRate()).isEqualByComparingTo("0");

    QotCommon.BasicQot noPreAtAll = preMarketSample().toBuilder().clearPreMarket().build();
    Quote missing = FutuQuotes.toQuote(noPreAtAll, MarketSession.PRE, Instant.EPOCH);
    assertThat(missing.referenceClose()).isEqualByComparingTo("357.01");
    assertThat(missing.change()).isEqualByComparingTo("0");

    QotCommon.BasicQot noOvernight =
        preMarketSample().toBuilder()
            .setAfterMarket(QotCommon.PreAfterMarketData.newBuilder().setPrice(0))
            .clearOvernight()
            .build();
    Quote overnight = FutuQuotes.toQuote(noOvernight, MarketSession.OVERNIGHT, Instant.EPOCH);
    assertThat(overnight.referenceClose()).isEqualByComparingTo("357.01");
    assertThat(overnight.change()).isEqualByComparingTo("0");

    Quote after = FutuQuotes.toQuote(noOvernight, MarketSession.AFTER, Instant.EPOCH);
    assertThat(after.referenceClose()).as("盘后保持原口径").isEqualByComparingTo("355.0");
    assertThat(after.change()).isEqualByComparingTo("2.01");
  }
}
