package com.trading.risk;

import com.trading.common.Hashing;

import java.math.BigDecimal;

/**
 * 리스크 정책 버전 (설계서 9.2 제안값, 8A.3 STR001 sleeve). 값 변경 = 새 정책 버전.
 * open risk·보유 종목 수는 STR001 sleeve(1.5%, 3종목)를 독립 정책으로 고정한다.
 */
public record RiskPolicy(
        BigDecimal riskPerTrade,
        BigDecimal maxWeightPerSymbol,
        BigDecimal minCashRatio,
        BigDecimal maxGrossExposure,
        BigDecimal maxOpenRisk,
        BigDecimal maxDailyNewRisk,
        int maxPositions,
        int maxDailyOrders,
        BigDecimal priceBand,
        BigDecimal stopGapBuffer,
        BigDecimal dailyLossLimit,
        BigDecimal fiveDayLossLimit,
        BigDecimal drawdownWarn,
        BigDecimal drawdownHalfRisk,
        BigDecimal drawdownHalt) {

    public static RiskPolicy defaults() {
        return new RiskPolicy(
                new BigDecimal("0.005"), new BigDecimal("0.20"), new BigDecimal("0.10"),
                new BigDecimal("0.90"), new BigDecimal("0.015"), new BigDecimal("0.015"),
                3, 10, new BigDecimal("0.03"), new BigDecimal("0.01"),
                new BigDecimal("0.02"), new BigDecimal("0.04"),
                new BigDecimal("0.05"), new BigDecimal("0.08"), new BigDecimal("0.12"));
    }

    public RiskPolicy {
        if (riskPerTrade.compareTo(new BigDecimal("0.01")) > 0) {
            throw new IllegalArgumentException("riskPerTrade must be <= 1% (설계서 9.1 정책상 최대)");
        }
    }

    public String version() {
        return "RISK@" + Hashing.sha256(toString()).substring(0, 12);
    }
}
