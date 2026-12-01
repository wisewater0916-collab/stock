package com.trading.risk;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class LossGuardTest {

    @Test
    void priorDayLossBlocksNextSession() {
        LossGuard g = new LossGuard(RiskPolicy.defaults());
        g.onSessionClose(new BigDecimal("10000"));
        g.onSessionClose(new BigDecimal("9790"));
        assertThat(g.entryBlockReason()).isEqualTo("PRIOR_DAY_LOSS");
        g.onSessionClose(new BigDecimal("9800"));
        assertThat(g.entryBlockReason()).isNull();
    }

    @Test
    void drawdownStagesAndHaltLatch() {
        LossGuard g = new LossGuard(RiskPolicy.defaults());
        g.onSessionClose(new BigDecimal("10000"));
        g.onSessionClose(new BigDecimal("9900"));
        g.onSessionClose(new BigDecimal("9850"));
        g.onSessionClose(new BigDecimal("9700"));
        g.onSessionClose(new BigDecimal("9500"));
        assertThat(g.stage()).isEqualTo(LossGuard.Stage.WARN);
        g.onSessionClose(new BigDecimal("9300"));
        g.onSessionClose(new BigDecimal("9200"));
        assertThat(g.stage()).isEqualTo(LossGuard.Stage.HALF_RISK);
        assertThat(g.riskMultiplier()).isEqualByComparingTo("0.5");
        for (String v : new String[]{"9100", "9000", "8900", "8800"}) g.onSessionClose(new BigDecimal(v));
        assertThat(g.stage()).isEqualTo(LossGuard.Stage.HALTED);
        g.onSessionClose(new BigDecimal("10000")); // 회복해도 사람 검토 전까지 HALTED 유지
        assertThat(g.entryBlockReason()).isEqualTo("DRAWDOWN_HALT");
    }

    @Test
    void fiveDayLossHalvesRiskForFiveSessions() {
        LossGuard g = new LossGuard(RiskPolicy.defaults());
        String[] navs = {"10000", "9910", "9820", "9730", "9640", "9590"};
        for (String v : navs) g.onSessionClose(new BigDecimal(v));
        assertThat(g.riskMultiplier()).isEqualByComparingTo("0.5");
        for (int i = 0; i < 5; i++) g.onSessionClose(new BigDecimal("9590"));
        assertThat(g.riskMultiplier()).isEqualByComparingTo("1");
    }
}
