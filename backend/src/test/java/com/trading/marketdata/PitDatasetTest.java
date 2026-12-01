package com.trading.marketdata;

import com.trading.support.SyntheticMarket;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PitDatasetTest {
    final LocalDate d1 = LocalDate.of(2024, 6, 3), d2 = LocalDate.of(2024, 6, 4), d3 = LocalDate.of(2024, 6, 5);
    final TradingCalendar cal = SyntheticMarket.CAL;

    @Test
    void barsInvisibleBeforeAvailableAt() {
        DailyBar b1 = SyntheticMarket.bar("AAA", d1, "10", "11", "9", "10.5", 1000);
        DailyBar b2 = SyntheticMarket.bar("AAA", d2, "10.5", "12", "10", "11", 1000);
        PitDataset ds = new PitDataset("U", List.of(b1, b2), List.of(), List.of());
        Instant justBefore = b2.availableAt().minusSeconds(1);
        assertThat(ds.viewAt(justBefore).dailyBars("AAA", 10)).containsExactly(b1);
        assertThat(ds.viewAt(b2.availableAt()).dailyBars("AAA", 10)).containsExactly(b1, b2);
        assertThat(ds.pitViolations()).isZero();
    }

    @Test
    void lateRevisionOnlyVisibleAfterPublication() {
        DailyBar rev1 = SyntheticMarket.bar("AAA", d1, "10", "11", "9", "10.5", 1000);
        Instant correctedAt = cal.sessionClose(d3);
        DailyBar rev2 = new DailyBar("AAA", d1, rev1.open(), rev1.high(), rev1.low(), new BigDecimal("10.40"),
                1000, correctedAt, 2);
        PitDataset ds = new PitDataset("U", List.of(rev2, rev1), List.of(), List.of());
        assertThat(ds.viewAt(correctedAt.minusSeconds(1)).latestBar("AAA").orElseThrow().revision()).isEqualTo(1);
        assertThat(ds.viewAt(correctedAt).latestBar("AAA").orElseThrow().close()).isEqualByComparingTo("10.40");
    }

    @Test
    void splitAdjustsHistoryOnlyOnceKnownAndEffective() {
        DailyBar b1 = SyntheticMarket.bar("AAA", d1, "100", "102", "98", "100", 1000);
        DailyBar b2 = SyntheticMarket.bar("AAA", d2, "50", "51", "49", "50", 2000);
        Instant announced = cal.sessionClose(d1).minus(Duration.ofDays(10));
        CorporateAction split = new CorporateAction("AAA", d2, CorporateAction.Type.SPLIT, new BigDecimal("2"), announced, 1);
        PitDataset ds = new PitDataset("U", List.of(b1, b2), List.of(split), List.of());

        // d1 마감 후: 분할 효력 전 → 원가격 그대로
        MarketView beforeEx = ds.viewAt(b1.availableAt());
        assertThat(beforeEx.adjustedBars("AAA", 5).get(0).close()).isEqualByComparingTo("100");
        // d2 마감 후: 이전 봉을 1/2로 조정, 거래량 2배
        List<DailyBar> adj = ds.viewAt(b2.availableAt()).adjustedBars("AAA", 5);
        assertThat(adj.get(0).close()).isEqualByComparingTo("50");
        assertThat(adj.get(0).volume()).isEqualTo(2000);
        // 원가격 조회는 조정되지 않는다
        assertThat(ds.viewAt(b2.availableAt()).dailyBars("AAA", 5).get(0).close()).isEqualByComparingTo("100");
    }

    @Test
    void unannouncedSplitIsNotApplied() {
        DailyBar b1 = SyntheticMarket.bar("AAA", d1, "100", "102", "98", "100", 1000);
        DailyBar b2 = SyntheticMarket.bar("AAA", d2, "50", "51", "49", "50", 2000);
        CorporateAction lateSplit = new CorporateAction("AAA", d2, CorporateAction.Type.SPLIT, new BigDecimal("2"),
                cal.sessionClose(d3), 1);
        PitDataset ds = new PitDataset("U", List.of(b1, b2), List.of(lateSplit), List.of());
        assertThat(ds.viewAt(b2.availableAt()).adjustedBars("AAA", 5).get(0).close()).isEqualByComparingTo("100");
    }

    @Test
    void dividendAdjustment() {
        DailyBar b1 = SyntheticMarket.bar("AAA", d1, "100", "102", "98", "100", 1000);
        DailyBar b2 = SyntheticMarket.bar("AAA", d2, "99", "100", "98", "99", 1000);
        CorporateAction div = new CorporateAction("AAA", d2, CorporateAction.Type.CASH_DIVIDEND, new BigDecimal("1"),
                cal.sessionClose(d1).minus(Duration.ofDays(20)), 1);
        PitDataset ds = new PitDataset("U", List.of(b1, b2), List.of(div), List.of());
        assertThat(ds.viewAt(b2.availableAt()).adjustedBars("AAA", 5).get(0).close()).isEqualByComparingTo("99");
    }

    @Test
    void universeMembershipIsPointInTime() {
        Instant known = cal.sessionOpen(d1).minus(Duration.ofDays(1));
        List<UniverseMembership> m = List.of(
                new UniverseMembership("SP500", "OLD", LocalDate.of(2010, 1, 4), d2, known),
                new UniverseMembership("SP500", "NEW", d2, null, known));
        PitDataset ds = new PitDataset("SP500", List.of(), List.of(), m);
        assertThat(ds.viewAt(cal.sessionClose(d1)).universe()).containsExactly("OLD");
        assertThat(ds.viewAt(cal.sessionClose(d2)).universe()).containsExactly("NEW");
    }

    @Test
    void validatorFlagsBadBars() {
        BarValidator v = new BarValidator(cal);
        DailyBar bad = SyntheticMarket.bar("AAA", d2, "10", "9", "11", "10", 0);
        assertThat(v.validate(bad, java.util.Optional.empty())).extracting(BarValidator.Violation::issue)
                .contains(BarValidator.Issue.OHLC_INCONSISTENT, BarValidator.Issue.ZERO_VOLUME);
        DailyBar prev = SyntheticMarket.bar("AAA", d1, "100", "101", "99", "100", 10);
        DailyBar jump = SyntheticMarket.bar("AAA", d3, "50", "51", "49", "50", 10);
        assertThat(v.validate(jump, java.util.Optional.of(prev))).extracting(BarValidator.Violation::issue)
                .contains(BarValidator.Issue.ABNORMAL_JUMP, BarValidator.Issue.MISSING_SESSION);
    }
}
