package com.trading.marketdata;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 원가격 일봉을 기업행위로 역조정한다. 호출자는 asOf에 알려진 행위만 넘겨야 한다.
 * 분할: 이전 가격 / ratio, 거래량 × ratio. 배당: 이전 가격 × (1 − 배당/배당락 전일 종가).
 */
public final class AdjustedSeries {
    private AdjustedSeries() {}

    public static List<DailyBar> adjust(List<DailyBar> rawAscending, List<CorporateAction> actions) {
        if (actions.isEmpty() || rawAscending.isEmpty()) return rawAscending;
        int n = rawAscending.size();
        BigDecimal[] priceFactor = new BigDecimal[n];
        BigDecimal[] volFactor = new BigDecimal[n];
        for (int i = 0; i < n; i++) {
            priceFactor[i] = BigDecimal.ONE;
            volFactor[i] = BigDecimal.ONE;
        }
        List<CorporateAction> sorted = actions.stream()
                .sorted(Comparator.comparing(CorporateAction::exDate)).toList();
        for (CorporateAction a : sorted) {
            // 배당락일 이전의 봉 인덱스
            int lastBefore = -1;
            for (int i = 0; i < n; i++) {
                if (rawAscending.get(i).tradeDate().isBefore(a.exDate())) lastBefore = i;
            }
            if (lastBefore < 0) continue;
            BigDecimal pf;
            BigDecimal vf = BigDecimal.ONE;
            if (a.type() == CorporateAction.Type.SPLIT) {
                pf = BigDecimal.ONE.divide(a.value(), 12, RoundingMode.HALF_UP);
                vf = a.value();
            } else {
                BigDecimal prevClose = rawAscending.get(lastBefore).close();
                pf = BigDecimal.ONE.subtract(a.value().divide(prevClose, 12, RoundingMode.HALF_UP));
            }
            for (int i = 0; i <= lastBefore; i++) {
                priceFactor[i] = priceFactor[i].multiply(pf);
                volFactor[i] = volFactor[i].multiply(vf);
            }
        }
        List<DailyBar> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            DailyBar b = rawAscending.get(i);
            BigDecimal f = priceFactor[i];
            if (f.compareTo(BigDecimal.ONE) == 0 && volFactor[i].compareTo(BigDecimal.ONE) == 0) {
                out.add(b);
                continue;
            }
            out.add(new DailyBar(b.symbol(), b.tradeDate(), sc(b.open().multiply(f)), sc(b.high().multiply(f)),
                    sc(b.low().multiply(f)), sc(b.close().multiply(f)),
                    BigDecimal.valueOf(b.volume()).multiply(volFactor[i]).setScale(0, RoundingMode.HALF_UP).longValue(),
                    b.availableAt(), b.revision()));
        }
        return out;
    }

    private static BigDecimal sc(BigDecimal v) {
        return v.setScale(6, RoundingMode.HALF_UP);
    }
}
