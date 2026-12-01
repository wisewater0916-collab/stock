package com.trading.marketdata;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.temporal.TemporalAdjusters;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * NYSE 규칙 기반 캘린더. 정규 휴장일 규칙 + 임시 휴장 override 목록.
 * 운영에서는 TB_TRADING_CALENDAR_VERSION의 버전·출처와 함께 쓰고, CalendarRefreshJob이 거래소 공지와 대조한다.
 */
public final class NyseCalendar implements TradingCalendar {

    /** 임시 휴장 (국가 애도일·재해 등). 출처: NYSE 공지. */
    private static final Set<LocalDate> SPECIAL_CLOSURES = Set.of(
            LocalDate.of(2001, 9, 11), LocalDate.of(2001, 9, 12), LocalDate.of(2001, 9, 13),
            LocalDate.of(2001, 9, 14), LocalDate.of(2004, 6, 11), LocalDate.of(2007, 1, 2),
            LocalDate.of(2012, 10, 29), LocalDate.of(2012, 10, 30), LocalDate.of(2018, 12, 5),
            LocalDate.of(2025, 1, 9));

    private static final LocalTime OPEN = LocalTime.of(9, 30);
    private static final LocalTime CLOSE = LocalTime.of(16, 0);
    private static final LocalTime EARLY_CLOSE = LocalTime.of(13, 0);

    private final ConcurrentHashMap<Integer, Set<LocalDate>> holidaysByYear = new ConcurrentHashMap<>();

    @Override
    public String version() {
        return "NYSE-RULES-v1";
    }

    @Override
    public boolean isTradingDay(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return false;
        if (SPECIAL_CLOSURES.contains(date)) return false;
        return !holidays(date.getYear()).contains(date);
    }

    @Override
    public boolean isEarlyClose(LocalDate date) {
        if (!isTradingDay(date)) return false;
        DayOfWeek dow = date.getDayOfWeek();
        boolean monToThu = dow != DayOfWeek.FRIDAY;
        // 독립기념일 전날(7/3), 크리스마스 이브(12/24): 월~목이면 13시 조기 폐장
        if (date.getMonth() == Month.JULY && date.getDayOfMonth() == 3 && monToThu) return true;
        if (date.getMonth() == Month.DECEMBER && date.getDayOfMonth() == 24 && monToThu) return true;
        // 추수감사절 다음 날
        LocalDate thanksgiving = LocalDate.of(date.getYear(), 11, 1)
                .with(TemporalAdjusters.dayOfWeekInMonth(4, DayOfWeek.THURSDAY));
        return date.equals(thanksgiving.plusDays(1));
    }

    @Override
    public Instant sessionOpen(LocalDate date) {
        return date.atTime(OPEN).atZone(NEW_YORK).toInstant();
    }

    @Override
    public Instant sessionClose(LocalDate date) {
        return date.atTime(isEarlyClose(date) ? EARLY_CLOSE : CLOSE).atZone(NEW_YORK).toInstant();
    }

    private Set<LocalDate> holidays(int year) {
        return holidaysByYear.computeIfAbsent(year, NyseCalendar::computeHolidays);
    }

    static Set<LocalDate> computeHolidays(int year) {
        Set<LocalDate> h = new HashSet<>();
        // 신정: 토요일이면 전년 12/31을 대체하지 않는다 (NYSE 규칙)
        LocalDate ny = LocalDate.of(year, 1, 1);
        if (ny.getDayOfWeek() == DayOfWeek.SUNDAY) h.add(ny.plusDays(1));
        else if (ny.getDayOfWeek() != DayOfWeek.SATURDAY) h.add(ny);
        h.add(nth(year, Month.JANUARY, 3, DayOfWeek.MONDAY));   // MLK
        h.add(nth(year, Month.FEBRUARY, 3, DayOfWeek.MONDAY));  // Presidents
        h.add(easter(year).minusDays(2));                         // Good Friday
        h.add(LocalDate.of(year, 5, 31).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))); // Memorial
        if (year >= 2022) h.add(observed(LocalDate.of(year, 6, 19)));                              // Juneteenth
        h.add(observed(LocalDate.of(year, 7, 4)));                                                 // Independence
        h.add(nth(year, Month.SEPTEMBER, 1, DayOfWeek.MONDAY));  // Labor
        h.add(nth(year, Month.NOVEMBER, 4, DayOfWeek.THURSDAY)); // Thanksgiving
        h.add(observed(LocalDate.of(year, 12, 25)));             // Christmas
        return Set.copyOf(h);
    }

    private static LocalDate nth(int year, Month m, int n, DayOfWeek dow) {
        return LocalDate.of(year, m, 1).with(TemporalAdjusters.dayOfWeekInMonth(n, dow));
    }

    private static LocalDate observed(LocalDate d) {
        return switch (d.getDayOfWeek()) {
            case SATURDAY -> d.minusDays(1);
            case SUNDAY -> d.plusDays(1);
            default -> d;
        };
    }

    /** 그레고리력 부활절 (Anonymous Gregorian algorithm). */
    static LocalDate easter(int year) {
        int a = year % 19, b = year / 100, c = year % 100, d = b / 4, e = b % 4;
        int f = (b + 8) / 25, g = (b - f + 1) / 3, h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4, k = c % 4, l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31, day = ((h + l - 7 * m + 114) % 31) + 1;
        return LocalDate.of(year, month, day);
    }
}
