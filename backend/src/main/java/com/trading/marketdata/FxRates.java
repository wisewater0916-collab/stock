package com.trading.marketdata;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/** USD/KRW 기준환율 (설계서 9A). 해당 일자 이전 최신 값을 쓴다. */
public interface FxRates {

    BigDecimal usdKrw(LocalDate date);

    static FxRates constant(BigDecimal rate) {
        return d -> rate;
    }

    static FxRates series(Map<LocalDate, BigDecimal> rates) {
        NavigableMap<LocalDate, BigDecimal> m = new TreeMap<>(rates);
        return d -> {
            Map.Entry<LocalDate, BigDecimal> e = m.floorEntry(d);
            if (e == null) throw new IllegalStateException("no USD/KRW rate on or before " + d);
            return e.getValue();
        };
    }
}
