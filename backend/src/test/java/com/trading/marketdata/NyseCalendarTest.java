package com.trading.marketdata;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class NyseCalendarTest {
    private final NyseCalendar cal = new NyseCalendar();

    @Test
    void knownHolidays() {
        assertThat(cal.isTradingDay(LocalDate.of(2024, 3, 29))).isFalse(); // Good Friday
        assertThat(cal.isTradingDay(LocalDate.of(2025, 6, 19))).isFalse(); // Juneteenth
        assertThat(cal.isTradingDay(LocalDate.of(2021, 6, 18))).isTrue();  // Juneteenth 시행 전
        assertThat(cal.isTradingDay(LocalDate.of(2026, 7, 3))).isFalse();  // 7/4 토요일 → 금요일 대체
        assertThat(cal.isTradingDay(LocalDate.of(2021, 12, 31))).isTrue(); // 2022 신정 토요일, 대체 없음
        assertThat(cal.isTradingDay(LocalDate.of(2025, 1, 9))).isFalse();  // 임시 휴장
        assertThat(cal.isTradingDay(LocalDate.of(2024, 11, 28))).isFalse(); // Thanksgiving
    }

    @Test
    void sessionCountPerYear() {
        assertThat(count(2023)).isEqualTo(250);
        assertThat(count(2024)).isEqualTo(252);
    }

    @Test
    void earlyCloseAndDst() {
        LocalDate jul3 = LocalDate.of(2025, 7, 3);
        assertThat(cal.isEarlyClose(jul3)).isTrue();
        assertThat(cal.sessionClose(jul3).atZone(ZoneOffset.UTC).getHour()).isEqualTo(17); // 13:00 EDT
        assertThat(cal.isEarlyClose(LocalDate.of(2024, 11, 29))).isTrue();
        // 서머타임 해제 후 16:00 EST = 21:00 UTC
        assertThat(cal.sessionClose(LocalDate.of(2024, 12, 2)).atZone(ZoneOffset.UTC).getHour()).isEqualTo(21);
        assertThat(cal.sessionClose(LocalDate.of(2024, 7, 1)).atZone(ZoneOffset.UTC).getHour()).isEqualTo(20);
    }

    @Test
    void nextAndPrevious() {
        assertThat(cal.nextTradingDay(LocalDate.of(2024, 3, 28))).isEqualTo(LocalDate.of(2024, 4, 1));
        assertThat(cal.previousTradingDay(LocalDate.of(2024, 4, 1))).isEqualTo(LocalDate.of(2024, 3, 28));
    }

    private int count(int year) {
        int n = 0;
        for (LocalDate d = LocalDate.of(year, 1, 1); d.getYear() == year; d = d.plusDays(1)) if (cal.isTradingDay(d)) n++;
        return n;
    }
}
