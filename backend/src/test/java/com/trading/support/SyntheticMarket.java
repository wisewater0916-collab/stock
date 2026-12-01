package com.trading.support;

import com.trading.marketdata.DailyBar;
import com.trading.marketdata.NyseCalendar;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.UniverseMembership;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** 결정적 합성 시세. 실제 데이터 라이선스 없이 엔진을 검증하기 위한 고정 데이터셋. */
public final class SyntheticMarket {
    public static final TradingCalendar CAL = new NyseCalendar();

    private SyntheticMarket() {}

    public static List<DailyBar> series(String symbol, LocalDate from, LocalDate to, double startPrice,
                                        double drift, double vol, long volume, long seed) {
        Random r = new Random(seed);
        List<DailyBar> out = new ArrayList<>();
        double prev = startPrice;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!CAL.isTradingDay(d)) continue;
            double ret = drift + vol * r.nextGaussian();
            double open = prev * (1 + 0.3 * vol * r.nextGaussian());
            double close = prev * (1 + ret);
            double hi = Math.max(open, close) * (1 + Math.abs(vol * 0.5 * r.nextGaussian()));
            double lo = Math.min(open, close) * (1 - Math.abs(vol * 0.5 * r.nextGaussian()));
            long v = (long) (volume * (0.6 + 0.8 * r.nextDouble()));
            out.add(new DailyBar(symbol, d, px(open), px(hi), px(lo), px(close), v,
                    CAL.sessionClose(d).plus(Duration.ofHours(1)), 1));
            prev = close;
        }
        return out;
    }

    public static BigDecimal px(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).setScale(6, RoundingMode.UNNECESSARY);
    }

    public static List<UniverseMembership> members(String universe, LocalDate from, String... symbols) {
        List<UniverseMembership> m = new ArrayList<>();
        for (String s : symbols) {
            m.add(new UniverseMembership(universe, s, from, null, CAL.sessionOpen(from).minus(Duration.ofDays(1))));
        }
        return m;
    }

    public static DailyBar bar(String symbol, LocalDate d, String o, String h, String l, String c, long v) {
        return new DailyBar(symbol, d, new BigDecimal(o), new BigDecimal(h), new BigDecimal(l), new BigDecimal(c), v,
                CAL.sessionClose(d).plus(Duration.ofHours(1)), 1);
    }
}
