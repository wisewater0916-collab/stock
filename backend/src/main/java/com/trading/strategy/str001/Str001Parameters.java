package com.trading.strategy.str001;

import com.trading.common.Hashing;

import java.math.BigDecimal;

/**
 * STR001 Trend Pullback 파라미터 (설계서 8.1 예시값). 값을 바꾸면 버전 해시가 바뀐다.
 */
public record Str001Parameters(
        String regimeSymbol,
        int regimeSmaDays,
        int trendSmaDays,
        int rsiDays,
        BigDecimal rsiEntryBelow,
        int atrDays,
        BigDecimal stopAtrMultiple,
        BigDecimal limitBelowClosePct,
        BigDecimal limitAboveClosePct,
        int exitSmaDays,
        int maxHoldingDays,
        int liquidityDays,
        BigDecimal minAverageDollarVolume,
        int topByDollarVolume,
        int indicatorLookback) {

    public static Str001Parameters defaults() {
        return new Str001Parameters(
                "SPY", 200, 50, 3, new BigDecimal("20"), 14, new BigDecimal("2"),
                new BigDecimal("0.005"), new BigDecimal("0.003"), 5, 10, 20,
                new BigDecimal("50000000"), 100, 260);
    }

    public String hash() {
        return Hashing.sha256(toString()).substring(0, 12);
    }
}
