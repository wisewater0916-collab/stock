package com.trading.strategy;

import com.trading.marketdata.DailyBar;
import com.trading.marketdata.MarketView;
import com.trading.marketdata.PitDataset;
import com.trading.strategy.str001.Str001Parameters;
import com.trading.strategy.str001.Str001TrendPullback;
import com.trading.support.SyntheticMarket;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Str001TrendPullbackTest {
    final Str001TrendPullback str = new Str001TrendPullback(Str001Parameters.defaults());

    /** up일 동안 +step, 이후 down일 동안 −drop. 마지막 봉 날짜를 반환하도록 리스트로 생성. */
    static List<DailyBar> path(String sym, int up, double step, int down, double drop) {
        List<DailyBar> out = new ArrayList<>();
        LocalDate d = LocalDate.of(2023, 1, 3);
        double c = 100;
        for (int i = 0; i < up + down; i++) {
            double prev = c;
            c = i < up ? c + step : c - drop;
            out.add(SyntheticMarket.bar(sym, d, fmt(prev), fmt(Math.max(prev, c) + 1), fmt(Math.min(prev, c) - 1),
                    fmt(c), 1_000_000));
            d = SyntheticMarket.CAL.nextTradingDay(d);
        }
        return out;
    }

    static String fmt(double v) {
        return BigDecimal.valueOf(v).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    static MarketView viewAfterLast(List<DailyBar> spy, List<DailyBar> stock) {
        List<DailyBar> all = new ArrayList<>(spy);
        all.addAll(stock);
        PitDataset ds = new PitDataset("U", all, List.of(),
                SyntheticMarket.members("U", LocalDate.of(2020, 1, 2), "SPY", stock.get(0).symbol()));
        return ds.viewAt(stock.get(stock.size() - 1).availableAt());
    }

    @Test
    void entersOnPullbackInUptrend() {
        List<DailyBar> spy = path("SPY", 263, 0.3, 0, 0);
        List<DailyBar> aaa = path("AAA", 260, 0.5, 3, 1.5);
        List<EntryCandidate> c = str.findEntries(viewAfterLast(spy, aaa));
        assertThat(c).hasSize(1);
        EntryCandidate e = c.get(0);
        assertThat(e.symbol()).isEqualTo("AAA");
        // 전일 종가 225.5 기준 지정가 범위 −0.5% ~ +0.3%
        assertThat(e.referenceClose()).isEqualByComparingTo("225.5");
        assertThat(e.limitLow()).isEqualByComparingTo("224.37");
        assertThat(e.limitHigh()).isEqualByComparingTo("226.17");
        assertThat(e.stopPrice()).isLessThan(e.limitHigh());
        assertThat(e.evidence()).containsKeys("rsi3", "sma50", "atr14", "manifest", "version");
    }

    @Test
    void noEntryWhenRegimeDown() {
        List<DailyBar> spy = path("SPY", 10, 0.3, 253, 0.2);
        List<DailyBar> aaa = path("AAA", 260, 0.5, 3, 1.5);
        assertThat(str.findEntries(viewAfterLast(spy, aaa))).isEmpty();
    }

    @Test
    void noEntryWithoutPullback() {
        List<DailyBar> spy = path("SPY", 263, 0.3, 0, 0);
        List<DailyBar> aaa = path("AAA", 263, 0.5, 0, 0);
        assertThat(str.findEntries(viewAfterLast(spy, aaa))).isEmpty();
    }

    @Test
    void noEntryWithInsufficientHistory() {
        List<DailyBar> spy = path("SPY", 120, 0.3, 0, 0);
        List<DailyBar> aaa = path("AAA", 117, 0.5, 3, 1.5);
        assertThat(str.findEntries(viewAfterLast(spy, aaa))).isEmpty();
    }

    @Test
    void exitsOnCloseAboveSma5OrMaxHolding() {
        List<DailyBar> spy = path("SPY", 263, 0.3, 0, 0);
        List<DailyBar> up = path("AAA", 263, 0.5, 0, 0);
        MarketView v = viewAfterLast(spy, up);
        HeldPosition p = new HeldPosition("AAA", 10, LocalDate.of(2024, 1, 2), BigDecimal.TEN, BigDecimal.ONE, 3);
        assertThat(str.evaluateExits(v, List.of(p))).extracting(ExitDecision::reason).containsExactly(ExitDecision.Reason.SIGNAL);

        List<DailyBar> down = path("AAA", 260, 0.5, 3, 1.5);
        MarketView v2 = viewAfterLast(spy, down);
        assertThat(str.evaluateExits(v2, List.of(p))).isEmpty();
        HeldPosition old = new HeldPosition("AAA", 10, LocalDate.of(2024, 1, 2), BigDecimal.TEN, BigDecimal.ONE, 10);
        assertThat(str.evaluateExits(v2, List.of(old))).extracting(ExitDecision::reason)
                .containsExactly(ExitDecision.Reason.MAX_HOLDING);
    }

    @Test
    void versionChangesWithParameters() {
        Str001Parameters p = Str001Parameters.defaults();
        Str001Parameters q = new Str001Parameters(p.regimeSymbol(), p.regimeSmaDays(), p.trendSmaDays(), p.rsiDays(),
                new BigDecimal("15"), p.atrDays(), p.stopAtrMultiple(), p.limitBelowClosePct(), p.limitAboveClosePct(),
                p.exitSmaDays(), p.maxHoldingDays(), p.liquidityDays(), p.minAverageDollarVolume(),
                p.topByDollarVolume(), p.indicatorLookback());
        assertThat(new Str001TrendPullback(q).version()).isNotEqualTo(str.version());
    }
}
