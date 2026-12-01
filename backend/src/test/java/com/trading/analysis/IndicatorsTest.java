package com.trading.analysis;

import com.trading.marketdata.DailyBar;
import com.trading.support.SyntheticMarket;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IndicatorsTest {

    private static List<DailyBar> closes(String... c) {
        List<DailyBar> out = new ArrayList<>();
        LocalDate d = LocalDate.of(2024, 6, 3);
        for (String x : c) {
            out.add(SyntheticMarket.bar("X", d, x, x, x, x, 100));
            d = SyntheticMarket.CAL.nextTradingDay(d);
        }
        return out;
    }

    @Test
    void sma() {
        assertThat(Indicators.sma(closes("1", "2", "3", "4"), 3).orElseThrow()).isEqualByComparingTo("3");
        assertThat(Indicators.sma(closes("1", "2"), 3)).isEmpty();
    }

    @Test
    void rsiWilderHandComputed() {
        // 초기 평균: gain (1+1)/2=1, loss 0. 다음 -1: gain (1*1+0)/2=0.5, loss (0+1)/2=0.5 → RS 1 → 50
        assertThat(Indicators.rsi(closes("1", "2", "3", "2"), 2).orElseThrow()).isEqualByComparingTo("50");
        assertThat(Indicators.rsi(closes("1", "2", "3"), 2).orElseThrow()).isEqualByComparingTo("100");
        assertThat(Indicators.rsi(closes("3", "2", "1"), 2).orElseThrow()).isEqualByComparingTo("0");
        assertThat(Indicators.rsi(closes("1", "2"), 2)).isEmpty();
    }

    @Test
    void atrUsesTrueRangeWithPreviousClose() {
        LocalDate d = LocalDate.of(2024, 6, 3);
        LocalDate d2 = SyntheticMarket.CAL.nextTradingDay(d), d3 = SyntheticMarket.CAL.nextTradingDay(d2);
        List<DailyBar> bars = List.of(
                SyntheticMarket.bar("X", d, "10", "10", "10", "10", 1),
                SyntheticMarket.bar("X", d2, "12", "13", "11", "12", 1),  // TR = max(2, 3, 1) = 3
                SyntheticMarket.bar("X", d3, "12", "12.5", "11.5", "12", 1)); // TR = 1
        assertThat(Indicators.atr(bars, 2).orElseThrow()).isEqualByComparingTo("2");
        // period 1이면 Wilder 평활 = 마지막 TR
        assertThat(Indicators.atr(bars, 1).orElseThrow()).isEqualByComparingTo("1");
    }

    @Test
    void averageDollarVolume() {
        assertThat(Indicators.averageDollarVolume(closes("10", "20"), 2).orElseThrow()).isEqualByComparingTo("1500");
    }
}
