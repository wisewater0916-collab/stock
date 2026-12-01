package com.trading.backtest;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * 성과 지표 (설계서 11.3). 연환산은 252 거래일, 무위험 수익률 0 가정.
 * 비율 계산은 double로 하되 결과는 소수 6자리로 고정해 결정론 비교에 영향을 주지 않게 한다.
 */
public final class PerformanceCalculator {

    private PerformanceCalculator() {}

    public static SortedMap<String, BigDecimal> compute(List<NavPoint> nav, List<BacktestTrade> trades, BigDecimal totalCosts) {
        SortedMap<String, BigDecimal> m = new TreeMap<>();
        m.put("trades", BigDecimal.valueOf(trades.size()));
        m.put("totalCostsUsd", totalCosts.setScale(2, RoundingMode.HALF_UP));
        m.put("lowSampleWarning", trades.size() < 100 ? BigDecimal.ONE : BigDecimal.ZERO);
        if (nav.size() < 2) return m;

        double start = nav.get(0).navUsd().doubleValue();
        double end = nav.get(nav.size() - 1).navUsd().doubleValue();
        double years = Math.max(ChronoUnit.DAYS.between(nav.get(0).date(), nav.get(nav.size() - 1).date()) / 365.25, 1e-9);
        double total = end / start - 1;
        double cagr = Math.pow(end / start, 1 / years) - 1;
        put(m, "totalReturnUsd", total);
        put(m, "cagrUsd", cagr);
        double startKrw = nav.get(0).navKrw().doubleValue();
        double endKrw = nav.get(nav.size() - 1).navKrw().doubleValue();
        put(m, "totalReturnKrw", endKrw / startKrw - 1);
        put(m, "cagrKrw", Math.pow(endKrw / startKrw, 1 / years) - 1);

        List<Double> rets = new ArrayList<>();
        double peak = start, mdd = 0, exposureSum = 0;
        int longestRecovery = 0, sinceHigh = 0;
        for (int i = 0; i < nav.size(); i++) {
            double v = nav.get(i).navUsd().doubleValue();
            exposureSum += nav.get(i).exposure().doubleValue();
            if (i > 0) rets.add(v / nav.get(i - 1).navUsd().doubleValue() - 1);
            if (v >= peak) {
                peak = v;
                sinceHigh = 0;
            } else {
                sinceHigh++;
                longestRecovery = Math.max(longestRecovery, sinceHigh);
            }
            mdd = Math.max(mdd, (peak - v) / peak);
        }
        put(m, "maxDrawdown", mdd);
        m.put("longestDrawdownSessions", BigDecimal.valueOf(longestRecovery));
        put(m, "avgExposure", exposureSum / nav.size());

        double mean = rets.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double var = rets.stream().mapToDouble(r -> (r - mean) * (r - mean)).sum() / Math.max(rets.size() - 1, 1);
        double downVar = rets.stream().mapToDouble(r -> r < 0 ? r * r : 0).sum() / Math.max(rets.size(), 1);
        put(m, "sharpe", var == 0 ? 0 : mean / Math.sqrt(var) * Math.sqrt(252));
        put(m, "sortino", downVar == 0 ? 0 : mean / Math.sqrt(downVar) * Math.sqrt(252));
        put(m, "calmar", mdd == 0 ? 0 : cagr / mdd);

        BigDecimal grossWin = BigDecimal.ZERO, grossLoss = BigDecimal.ZERO;
        int wins = 0, losses = 0;
        for (BacktestTrade t : trades) {
            if (t.netPnl().signum() > 0) {
                wins++;
                grossWin = grossWin.add(t.netPnl());
            } else {
                losses++;
                grossLoss = grossLoss.add(t.netPnl().negate());
            }
        }
        if (!trades.isEmpty()) {
            m.put("winRate", BigDecimal.valueOf(wins).divide(BigDecimal.valueOf(trades.size()), 6, RoundingMode.HALF_UP));
            m.put("profitFactor", grossLoss.signum() == 0 ? BigDecimal.ZERO : grossWin.divide(grossLoss, 6, RoundingMode.HALF_UP));
            if (wins > 0 && losses > 0) {
                BigDecimal avgWin = grossWin.divide(BigDecimal.valueOf(wins), MathContext.DECIMAL64);
                BigDecimal avgLoss = grossLoss.divide(BigDecimal.valueOf(losses), MathContext.DECIMAL64);
                m.put("payoffRatio", avgLoss.signum() == 0 ? BigDecimal.ZERO : avgWin.divide(avgLoss, 6, RoundingMode.HALF_UP));
            }
            double avgHold = trades.stream().mapToInt(BacktestTrade::holdingSessions).average().orElse(0);
            put(m, "avgHoldingSessions", avgHold);
            // E2 검증 지표 (설계서 9.6A): 청산 신호 후 실제 청산까지 걸린 세션
            List<Integer> lags = trades.stream().map(BacktestTrade::signalToExitSessions).filter(x -> x >= 0).toList();
            if (!lags.isEmpty()) {
                put(m, "avgSignalToExitSessions", lags.stream().mapToInt(Integer::intValue).average().orElse(0));
                m.put("maxSignalToExitSessions", BigDecimal.valueOf(lags.stream().mapToInt(Integer::intValue).max().orElse(0)));
            }
        }

        BigDecimal bStart = nav.stream().map(NavPoint::benchmarkUsd).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        BigDecimal bEnd = nav.get(nav.size() - 1).benchmarkUsd();
        if (bStart != null && bEnd != null && bStart.signum() > 0) {
            double bt = bEnd.doubleValue() / start - 1;
            put(m, "benchmarkTotalReturnUsd", bt);
            put(m, "excessReturnVsBenchmark", total - bt);
        }
        return m;
    }

    private static void put(SortedMap<String, BigDecimal> m, String k, double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return;
        m.put(k, BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP));
    }
}
