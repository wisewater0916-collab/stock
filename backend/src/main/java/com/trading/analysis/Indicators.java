package com.trading.analysis;

import com.trading.marketdata.DailyBar;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;

/**
 * 순수 함수 지표 (설계서 6장). 백테스트·운영 모두 같은 함수를 쓴다.
 * 입력은 과거→최근 순 일봉이며, 값이 부족하면 empty를 반환한다 (fail-safe: 신호 없음).
 * Wilder 평활(RSI·ATR)은 주어진 창 전체로 초기화하므로, 전략은 항상 고정된 lookback을 넘겨 재현성을 보장한다.
 */
public final class Indicators {
    private static final MathContext MC = MathContext.DECIMAL64;
    private static final int SCALE = 8;

    private Indicators() {}

    public static java.util.Optional<BigDecimal> sma(List<DailyBar> bars, int period) {
        if (period <= 0 || bars.size() < period) return java.util.Optional.empty();
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = bars.size() - period; i < bars.size(); i++) sum = sum.add(bars.get(i).close());
        return java.util.Optional.of(sum.divide(BigDecimal.valueOf(period), SCALE, RoundingMode.HALF_UP));
    }

    /** Wilder RSI. 최소 period+1개 종가 필요. 손실이 0이면 100. */
    public static java.util.Optional<BigDecimal> rsi(List<DailyBar> bars, int period) {
        if (period <= 0 || bars.size() < period + 1) return java.util.Optional.empty();
        BigDecimal p = BigDecimal.valueOf(period);
        BigDecimal gain = BigDecimal.ZERO, loss = BigDecimal.ZERO;
        for (int i = 1; i <= period; i++) {
            BigDecimal ch = bars.get(i).close().subtract(bars.get(i - 1).close());
            if (ch.signum() > 0) gain = gain.add(ch); else loss = loss.add(ch.negate());
        }
        gain = gain.divide(p, MC);
        loss = loss.divide(p, MC);
        BigDecimal pm1 = BigDecimal.valueOf(period - 1L);
        for (int i = period + 1; i < bars.size(); i++) {
            BigDecimal ch = bars.get(i).close().subtract(bars.get(i - 1).close());
            BigDecimal g = ch.signum() > 0 ? ch : BigDecimal.ZERO;
            BigDecimal l = ch.signum() < 0 ? ch.negate() : BigDecimal.ZERO;
            gain = gain.multiply(pm1).add(g).divide(p, MC);
            loss = loss.multiply(pm1).add(l).divide(p, MC);
        }
        if (loss.signum() == 0) return java.util.Optional.of(BigDecimal.valueOf(100).setScale(SCALE));
        BigDecimal rs = gain.divide(loss, MC);
        BigDecimal rsi = BigDecimal.valueOf(100).subtract(
                BigDecimal.valueOf(100).divide(BigDecimal.ONE.add(rs), MC));
        return java.util.Optional.of(rsi.setScale(SCALE, RoundingMode.HALF_UP));
    }

    /** Wilder ATR. 최소 period+1개 봉 필요 (첫 봉은 전일 종가 용도). */
    public static java.util.Optional<BigDecimal> atr(List<DailyBar> bars, int period) {
        if (period <= 0 || bars.size() < period + 1) return java.util.Optional.empty();
        BigDecimal p = BigDecimal.valueOf(period);
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = 1; i <= period; i++) sum = sum.add(trueRange(bars.get(i), bars.get(i - 1)));
        BigDecimal atr = sum.divide(p, MC);
        BigDecimal pm1 = BigDecimal.valueOf(period - 1L);
        for (int i = period + 1; i < bars.size(); i++) {
            atr = atr.multiply(pm1).add(trueRange(bars.get(i), bars.get(i - 1))).divide(p, MC);
        }
        return java.util.Optional.of(atr.setScale(SCALE, RoundingMode.HALF_UP));
    }

    public static BigDecimal trueRange(DailyBar bar, DailyBar prev) {
        BigDecimal hl = bar.high().subtract(bar.low());
        BigDecimal hc = bar.high().subtract(prev.close()).abs();
        BigDecimal lc = bar.low().subtract(prev.close()).abs();
        return hl.max(hc).max(lc);
    }

    /** 최근 period일 평균 거래대금 (종가 × 거래량). */
    public static java.util.Optional<BigDecimal> averageDollarVolume(List<DailyBar> bars, int period) {
        if (period <= 0 || bars.size() < period) return java.util.Optional.empty();
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = bars.size() - period; i < bars.size(); i++) sum = sum.add(bars.get(i).dollarVolume());
        return java.util.Optional.of(sum.divide(BigDecimal.valueOf(period), 2, RoundingMode.HALF_UP));
    }

    /** 최근 period일 평균 거래량 (체결 참여율 상한 계산용). */
    public static java.util.Optional<BigDecimal> averageVolume(List<DailyBar> bars, int period) {
        if (period <= 0 || bars.size() < period) return java.util.Optional.empty();
        long sum = 0;
        for (int i = bars.size() - period; i < bars.size(); i++) sum += bars.get(i).volume();
        return java.util.Optional.of(BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(period), 2, RoundingMode.HALF_UP));
    }

}
