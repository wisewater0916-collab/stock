package com.trading.risk;

import com.trading.strategy.EntryCandidate;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

class RiskEngineTest {
    final CostModel noFees = new CostModel(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    final RiskEngine engine = new RiskEngine(RiskPolicy.defaults(), noFees);

    static EntryCandidate candidate(String sym, String limit, String stop, String ref) {
        return new EntryCandidate("STR001", sym, new BigDecimal(limit), new BigDecimal(limit), new BigDecimal(stop),
                new BigDecimal(ref), new BigDecimal("1000000"), 10, BigDecimal.ONE, new TreeMap<>());
    }

    static PortfolioSnapshot empty(String equity) {
        BigDecimal e = new BigDecimal(equity);
        return new PortfolioSnapshot(e, e, BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO, 0, Set.of(),
                BigDecimal.ONE, null);
    }

    @Test
    void sizesByRiskBudget() {
        // equity 10,000, 0.5% → $50. 진입 100, stop 95, 갭 buffer 1% → 스트레스 청산 94.05, 주당 위험 5.95 → 8주
        RiskDecision d = engine.evaluateEntry(candidate("AAA", "100", "95", "100"), empty("10000"));
        assertThat(d.approved()).isTrue();
        assertThat(d.quantity()).isEqualTo(8);
        assertThat(d.bindingConstraint()).isEqualTo("RISK_BUDGET");
        assertThat(d.reservedCash()).isEqualByComparingTo("800");
    }

    @Test
    void weightCapBindsForTightStops() {
        // 주당 위험이 작으면 종목 비중 20% 상한이 묶인다: 10,000 × 20% / 100 = 20주
        RiskDecision d = engine.evaluateEntry(candidate("AAA", "100", "99.5", "100"), empty("10000"));
        assertThat(d.quantity()).isEqualTo(20);
        assertThat(d.bindingConstraint()).isEqualTo("MAX_WEIGHT");
    }

    @Test
    void integerShareImpossibleIsRejected() {
        RiskDecision d = engine.evaluateEntry(candidate("AAA", "1000", "900", "1000"), empty("10000"));
        assertThat(d.approved()).isFalse();
        assertThat(d.reasons()).contains("SIZING_IMPOSSIBLE");
    }

    @Test
    void blocksAndBands() {
        PortfolioSnapshot s = new PortfolioSnapshot(new BigDecimal("10000"), new BigDecimal("10000"), BigDecimal.ZERO,
                BigDecimal.ZERO, 3, BigDecimal.ZERO, 0, Set.of("AAA"), BigDecimal.ONE, "PRIOR_DAY_LOSS");
        RiskDecision d = engine.evaluateEntry(candidate("AAA", "104", "95", "100"), s);
        assertThat(d.reasons()).contains("ENTRY_BLOCKED:PRIOR_DAY_LOSS", "SYMBOL_OCCUPIED", "PRICE_BAND", "MAX_POSITIONS");
        assertThat(engine.evaluateEntry(candidate("BBB", "100", "101", "100"), empty("10000")).reasons())
                .contains("STOP_NOT_BELOW_ENTRY");
    }

    /** 속성 시험: 어떤 입력에서도 승인 수량이 한도를 넘지 않는다 (설계서 17A 단위 시험). */
    @Test
    void neverExceedsLimits() {
        RiskPolicy p = RiskPolicy.defaults();
        RiskEngine e = new RiskEngine(p, CostModel.defaults());
        Random r = new Random(7);
        for (int i = 0; i < 5000; i++) {
            BigDecimal equity = BigDecimal.valueOf(1000 + r.nextInt(200000));
            BigDecimal cash = equity.multiply(BigDecimal.valueOf(r.nextDouble()));
            BigDecimal gross = equity.multiply(BigDecimal.valueOf(r.nextDouble()));
            BigDecimal openRisk = equity.multiply(BigDecimal.valueOf(r.nextDouble() * 0.02));
            BigDecimal limit = BigDecimal.valueOf(5 + r.nextInt(500)).setScale(2);
            BigDecimal stop = limit.multiply(BigDecimal.valueOf(0.80 + r.nextDouble() * 0.19)).setScale(2, java.math.RoundingMode.DOWN);
            PortfolioSnapshot s = new PortfolioSnapshot(equity, cash, gross, openRisk, r.nextInt(3), BigDecimal.ZERO, 0,
                    Set.of(), r.nextBoolean() ? BigDecimal.ONE : new BigDecimal("0.5"), null);
            RiskDecision d = e.evaluateEntry(candidate("S" + i, limit.toPlainString(), stop.toPlainString(), limit.toPlainString()), s);
            if (!d.approved()) continue;
            BigDecimal q = BigDecimal.valueOf(d.quantity());
            assertThat(d.reservedRisk()).isLessThanOrEqualTo(equity.multiply(p.riskPerTrade()).multiply(s.riskMultiplier()));
            assertThat(d.worstEntry().multiply(q)).isLessThanOrEqualTo(equity.multiply(p.maxWeightPerSymbol()));
            assertThat(d.reservedCash()).isLessThanOrEqualTo(cash.subtract(equity.multiply(p.minCashRatio())));
            assertThat(gross.add(d.reservedCash())).isLessThanOrEqualTo(equity.multiply(p.maxGrossExposure()));
            assertThat(openRisk.add(d.reservedRisk())).isLessThanOrEqualTo(equity.multiply(p.maxOpenRisk()));
        }
    }
}
