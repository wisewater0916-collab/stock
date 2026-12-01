package com.trading.backtest;

import com.trading.risk.CostModel;
import com.trading.risk.RiskPolicy;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;

/**
 * 백테스트 실행 설정. 같은 manifest·코드·설정이면 같은 이벤트 해시가 나와야 한다 (설계서 11.2 결정론).
 *
 * @param initialCapitalKrw  D029: PAPER 가상 자본 1,000만원
 * @param decisionLag        장 마감 후 신호 계산 시각까지의 지연 (일봉 available_at 이후여야 함)
 * @param participationCap   체결 수량 상한 = 직전 20일 평균 거래량 × 이 비율
 * @param exitTier           청산 계층 (Phase 0 증권사 확인 전에는 E1/E2 둘 다 돌려 비교한다)
 * @param e2RatchetPct       E2: 청산 신호 시 stop을 직전 종가 × (1 − pct)로 끌어올린다
 */
public record BacktestConfig(
        LocalDate startDate,
        LocalDate endDate,
        BigDecimal initialCapitalKrw,
        CostModel costs,
        RiskPolicy riskPolicy,
        Duration decisionLag,
        BigDecimal participationCap,
        FillModel fillModel,
        ExitTier exitTier,
        BigDecimal e2RatchetPct,
        int settlementDays,
        String benchmarkSymbol) {

    public enum FillModel {
        /** 시가 ≤ 지정가면 시가 체결(개장 경매 참여 가정), 아니면 저가가 지정가를 1틱 통과할 때 지정가 체결. */
        BASE,
        /** 항상 지정가에 체결하고, 저가가 1틱 통과해야 하며, 참여율 상한을 절반으로 줄인다. */
        CONSERVATIVE
    }

    public enum ExitTier {
        /** E1 근사: 청산 신호 다음 세션 시가 매도 (OCO/브래킷이 있는 계좌). */
        E1_NEXT_OPEN,
        /** E2: 보호 stop 발동가를 끌어올려 가격이 내려올 때 청산 (설계서 9.6A). */
        E2_STOP_RATCHET
    }

    public static BacktestConfig defaults(LocalDate start, LocalDate end) {
        return new BacktestConfig(start, end, new BigDecimal("10000000"), CostModel.defaults(), RiskPolicy.defaults(),
                Duration.ofHours(3), new BigDecimal("0.01"), FillModel.BASE, ExitTier.E1_NEXT_OPEN,
                new BigDecimal("0.003"), 1, "SPY");
    }

    public BacktestConfig withCosts(CostModel c) {
        return new BacktestConfig(startDate, endDate, initialCapitalKrw, c, riskPolicy, decisionLag, participationCap,
                fillModel, exitTier, e2RatchetPct, settlementDays, benchmarkSymbol);
    }

    public BacktestConfig withExitTier(ExitTier t) {
        return new BacktestConfig(startDate, endDate, initialCapitalKrw, costs, riskPolicy, decisionLag, participationCap,
                fillModel, t, e2RatchetPct, settlementDays, benchmarkSymbol);
    }

    public BacktestConfig withFillModel(FillModel f) {
        return new BacktestConfig(startDate, endDate, initialCapitalKrw, costs, riskPolicy, decisionLag, participationCap,
                f, exitTier, e2RatchetPct, settlementDays, benchmarkSymbol);
    }

    public BacktestConfig withPeriod(LocalDate s, LocalDate e) {
        return new BacktestConfig(s, e, initialCapitalKrw, costs, riskPolicy, decisionLag, participationCap,
                fillModel, exitTier, e2RatchetPct, settlementDays, benchmarkSymbol);
    }
}
