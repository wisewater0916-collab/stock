package com.trading.backtest;

import com.trading.marketdata.DailyBar;
import com.trading.marketdata.FxRates;
import com.trading.marketdata.MarketView;
import com.trading.marketdata.PitDataset;
import com.trading.marketdata.UniverseMembership;
import com.trading.strategy.EntryCandidate;
import com.trading.strategy.EntryFilter;
import com.trading.strategy.ExitDecision;
import com.trading.strategy.HeldPosition;
import com.trading.strategy.TradingStrategy;
import com.trading.strategy.str001.Str001Parameters;
import com.trading.strategy.str001.Str001TrendPullback;
import com.trading.support.SyntheticMarket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

class BacktestEngineTest {
    static final FxRates FX = FxRates.constant(new BigDecimal("1400"));
    static final String[] SYMBOLS = {"AAA", "BBB", "CCC", "DDD", "EEE", "FFF", "GGG", "HHH"};
    static PitDataset dataset;
    static List<DailyBar> bars;
    static List<UniverseMembership> members;
    static final LocalDate START = LocalDate.of(2021, 1, 4), END = LocalDate.of(2023, 12, 29);

    @BeforeAll
    static void data() {
        bars = new ArrayList<>(SyntheticMarket.series("SPY", LocalDate.of(2019, 1, 2), END, 300, 0.0006, 0.009, 50_000_000, 1));
        for (int i = 0; i < SYMBOLS.length; i++) {
            bars.addAll(SyntheticMarket.series(SYMBOLS[i], LocalDate.of(2019, 1, 2), END, 50 + 20 * i, 0.0007, 0.018,
                    3_000_000, 100 + i));
        }
        members = new ArrayList<>(SyntheticMarket.members("SP500", LocalDate.of(2019, 1, 2), SYMBOLS));
        members.addAll(SyntheticMarket.members("SP500", LocalDate.of(2019, 1, 2), "SPY"));
        dataset = new PitDataset("SP500", bars, List.of(), members);
    }

    BacktestResult run(BacktestConfig cfg) {
        return new BacktestEngine(dataset, SyntheticMarket.CAL, FX)
                .run(new Str001TrendPullback(Str001Parameters.defaults()), List.of(), cfg);
    }

    @Test
    void producesTradesAndIsDeterministic() {
        BacktestConfig cfg = BacktestConfig.defaults(START, END);
        BacktestResult a = run(cfg);
        BacktestResult b = run(cfg);
        assertThat(a.trades()).isNotEmpty();
        assertThat(a.eventHash()).isEqualTo(b.eventHash());
        assertThat(a.metrics()).isEqualTo(b.metrics());
        assertThat(a.metrics().get("pitViolations")).isEqualByComparingTo("0");
        assertThat(a.nav()).allSatisfy(p -> assertThat(p.navUsd()).isPositive());
        assertThat(a.metrics()).containsKeys("cagrUsd", "maxDrawdown", "sharpe", "benchmarkTotalReturnUsd", "winRate");
    }

    @Test
    void neverHoldsMoreThanPolicyPositionsOrDuplicateSymbols() {
        BacktestResult r = run(BacktestConfig.defaults(START, END));
        int max = r.config().riskPolicy().maxPositions();
        for (NavPoint p : r.nav()) {
            LocalDate d = p.date();
            List<BacktestTrade> open = r.trades().stream()
                    .filter(t -> !d.isBefore(t.entryDate()) && d.isBefore(t.exitDate())).toList();
            assertThat(open.size()).as("open positions on %s", d).isLessThanOrEqualTo(max);
            assertThat(open.stream().map(BacktestTrade::symbol).distinct().count()).isEqualTo(open.size());
        }
    }

    @Test
    void revisionPublishedAfterTestEndDoesNotChangeTrades() {
        BacktestConfig cfg = BacktestConfig.defaults(START, LocalDate.of(2022, 12, 30));
        BacktestResult base = run(cfg);
        List<DailyBar> tampered = new ArrayList<>(bars);
        // 2022년 봉들을 크게 바꾼 정정 revision이 2024년에야 공개됐다고 가정
        for (DailyBar b : bars) {
            if (b.tradeDate().getYear() == 2022 && b.symbol().equals("AAA")) {
                tampered.add(new DailyBar(b.symbol(), b.tradeDate(), b.open().multiply(BigDecimal.TWO), b.high().multiply(BigDecimal.TWO),
                        b.low().multiply(BigDecimal.TWO), b.close().multiply(BigDecimal.TWO), b.volume(),
                        SyntheticMarket.CAL.sessionClose(LocalDate.of(2024, 3, 1)), 2));
            }
        }
        PitDataset ds2 = new PitDataset("SP500", tampered, List.of(), members);
        BacktestResult r2 = new BacktestEngine(ds2, SyntheticMarket.CAL, FX)
                .run(new Str001TrendPullback(Str001Parameters.defaults()), List.of(), cfg);
        assertThat(r2.trades()).isEqualTo(base.trades());
        assertThat(r2.manifestHash()).isNotEqualTo(base.manifestHash());
    }

    @Test
    void e1ExitsNextOpenAndE2ExitsLater() {
        BacktestResult e1 = run(BacktestConfig.defaults(START, END));
        BacktestResult e2 = run(BacktestConfig.defaults(START, END).withExitTier(BacktestConfig.ExitTier.E2_STOP_RATCHET));
        assertThat(e1.trades()).filteredOn(t -> t.signalToExitSessions() >= 0)
                .allSatisfy(t -> assertThat(t.signalToExitSessions()).isEqualTo(1));
        assertThat(e2.trades()).filteredOn(t -> t.signalToExitSessions() >= 0).isNotEmpty()
                .allSatisfy(t -> assertThat(t.signalToExitSessions()).isGreaterThanOrEqualTo(1));
        assertThat(e2.metrics().get("avgSignalToExitSessions"))
                .isGreaterThanOrEqualTo(e1.metrics().get("avgSignalToExitSessions"));
        assertThat(e2.eventHash()).isNotEqualTo(e1.eventHash());
    }

    @Test
    void vetoFilterOnlyReducesEntries() {
        BacktestConfig cfg = BacktestConfig.defaults(START, END);
        EntryFilter vetoAll = new EntryFilter() {
            public String name() { return "AI_VETO_TEST"; }
            public Optional<String> reject(String s, java.time.Instant asOf) { return Optional.of("HIGH_RISK_TAG"); }
        };
        BacktestResult r = new BacktestEngine(dataset, SyntheticMarket.CAL, FX)
                .run(new Str001TrendPullback(Str001Parameters.defaults()), List.of(vetoAll), cfg);
        assertThat(r.trades()).isEmpty();
        assertThat(r.rejections()).containsKey("FILTER:AI_VETO_TEST");
    }

    // ---- 체결 모델 단위 시나리오 (손으로 만든 봉) ----

    static final LocalDate D0 = LocalDate.of(2024, 6, 3), D1 = LocalDate.of(2024, 6, 4), D2 = LocalDate.of(2024, 6, 5);

    /** D0 마감 후 AAA 진입 후보 하나만 내는 스텁 전략. */
    static TradingStrategy stub(String limit, String stop) {
        return new TradingStrategy() {
            public String id() { return "STUB"; }
            public String version() { return "STUB@1"; }
            public List<EntryCandidate> findEntries(MarketView m) {
                if (!m.latestBar("AAA").map(b -> b.tradeDate().equals(D0)).orElse(false)) return List.of();
                return List.of(new EntryCandidate("STUB", "AAA", new BigDecimal(limit), new BigDecimal(limit),
                        new BigDecimal(stop), new BigDecimal("100"), new BigDecimal("1000000"), 10, BigDecimal.ONE,
                        new TreeMap<>()));
            }
            public List<ExitDecision> evaluateExits(MarketView m, List<HeldPosition> p) { return List.of(); }
        };
    }

    static BacktestResult scenario(DailyBar d1, DailyBar d2, String limit, String stop) {
        List<DailyBar> b = new ArrayList<>(List.of(SyntheticMarket.bar("AAA", D0, "100", "101", "99", "100", 1_000_000), d1));
        if (d2 != null) b.add(d2);
        PitDataset ds = new PitDataset("U", b, List.of(), List.of());
        return new BacktestEngine(ds, SyntheticMarket.CAL, FX).run(stub(limit, stop), List.of(),
                BacktestConfig.defaults(D0, d2 == null ? D1 : D2));
    }

    @Test
    void fillsAtOpenWhenOpenBelowLimitThenGapStop() {
        BacktestResult r = scenario(
                SyntheticMarket.bar("AAA", D1, "99", "101", "97", "100", 1_000_000),
                SyntheticMarket.bar("AAA", D2, "94", "95", "93", "94", 1_000_000), "100", "95");
        assertThat(r.trades()).hasSize(1);
        BacktestTrade t = r.trades().get(0);
        assertThat(t.entryPrice()).isEqualByComparingTo("99");
        assertThat(t.quantity()).isEqualTo(5);
        assertThat(t.exitReason()).isEqualTo(BacktestTrade.ExitReason.STOP_GAP);
        assertThat(t.exitPrice()).isEqualByComparingTo("93.953"); // 94 × (1 − 0.05%)
    }

    @Test
    void sameBarStopIsConservativeAndCountedAmbiguous() {
        BacktestResult r = scenario(SyntheticMarket.bar("AAA", D1, "99", "100", "94", "96", 1_000_000), null, "100", "95");
        assertThat(r.trades()).singleElement().satisfies(t -> {
            assertThat(t.exitReason()).isEqualTo(BacktestTrade.ExitReason.STOP_SAME_BAR);
            assertThat(t.ambiguousSequence()).isTrue();
        });
        assertThat(r.metrics().get("ambiguousFills")).isEqualByComparingTo("1");
    }

    @Test
    void limitNeedsOneTickThrough() {
        BacktestResult touched = scenario(SyntheticMarket.bar("AAA", D1, "101", "102", "100", "101", 1_000_000), null, "100", "95");
        assertThat(touched.trades()).isEmpty();
        assertThat(touched.metrics().get("unfilledOrders")).isEqualByComparingTo("1");
        BacktestResult through = scenario(SyntheticMarket.bar("AAA", D1, "101", "102", "99.99", "101", 1_000_000), null, "100", "95");
        assertThat(through.metrics().get("filledOrders")).isEqualByComparingTo("1");
        assertThat(through.metrics().get("openPositionsAtEnd")).isEqualByComparingTo("1");
    }
}
