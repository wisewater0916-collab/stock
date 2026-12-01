package com.trading.marketdata;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** 뉴욕 거래일 캘린더. 거래 로직은 America/New_York, 저장은 UTC (설계서 5.1). */
public interface TradingCalendar {
    ZoneId NEW_YORK = ZoneId.of("America/New_York");

    String version();

    boolean isTradingDay(LocalDate date);

    boolean isEarlyClose(LocalDate date);

    Instant sessionOpen(LocalDate date);

    Instant sessionClose(LocalDate date);

    default LocalDate nextTradingDay(LocalDate date) {
        LocalDate d = date.plusDays(1);
        while (!isTradingDay(d)) d = d.plusDays(1);
        return d;
    }

    default LocalDate previousTradingDay(LocalDate date) {
        LocalDate d = date.minusDays(1);
        while (!isTradingDay(d)) d = d.minusDays(1);
        return d;
    }
}
