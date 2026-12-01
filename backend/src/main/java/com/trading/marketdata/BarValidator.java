package com.trading.marketdata;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 일봉 품질 규칙 (설계서 5.1). 실패 종목은 당일 신호 대상에서 제외한다.
 */
public final class BarValidator {

    public enum Issue { NON_POSITIVE_PRICE, OHLC_INCONSISTENT, ZERO_VOLUME, ABNORMAL_JUMP, NON_TRADING_DAY, MISSING_SESSION }

    public record Violation(String symbol, java.time.LocalDate tradeDate, Issue issue, String detail) {}

    /** 전일 대비 이 비율을 넘는 변화는 분할 미반영 의심으로 본다 (기본 45%). */
    private final BigDecimal maxJump;
    private final TradingCalendar calendar;

    public BarValidator(TradingCalendar calendar, BigDecimal maxJump) {
        this.calendar = calendar;
        this.maxJump = maxJump;
    }

    public BarValidator(TradingCalendar calendar) {
        this(calendar, new BigDecimal("0.45"));
    }

    public List<Violation> validate(DailyBar bar, Optional<DailyBar> previous) {
        List<Violation> out = new ArrayList<>();
        if (!calendar.isTradingDay(bar.tradeDate())) {
            out.add(new Violation(bar.symbol(), bar.tradeDate(), Issue.NON_TRADING_DAY, "not an NYSE session"));
        }
        if (bar.open().signum() <= 0 || bar.high().signum() <= 0 || bar.low().signum() <= 0 || bar.close().signum() <= 0) {
            out.add(new Violation(bar.symbol(), bar.tradeDate(), Issue.NON_POSITIVE_PRICE, bar.canonical()));
            return out;
        }
        boolean ok = bar.low().compareTo(bar.open()) <= 0 && bar.low().compareTo(bar.close()) <= 0
                && bar.high().compareTo(bar.open()) >= 0 && bar.high().compareTo(bar.close()) >= 0
                && bar.low().compareTo(bar.high()) <= 0;
        if (!ok) out.add(new Violation(bar.symbol(), bar.tradeDate(), Issue.OHLC_INCONSISTENT, bar.canonical()));
        if (bar.volume() <= 0) out.add(new Violation(bar.symbol(), bar.tradeDate(), Issue.ZERO_VOLUME, ""));
        previous.ifPresent(p -> {
            BigDecimal change = bar.close().subtract(p.close()).abs()
                    .divide(p.close(), 6, java.math.RoundingMode.HALF_UP);
            if (change.compareTo(maxJump) > 0) {
                out.add(new Violation(bar.symbol(), bar.tradeDate(), Issue.ABNORMAL_JUMP,
                        "close change " + change + " vs prev " + p.close()));
            }
            if (!calendar.nextTradingDay(p.tradeDate()).equals(bar.tradeDate())) {
                out.add(new Violation(bar.symbol(), bar.tradeDate(), Issue.MISSING_SESSION,
                        "gap after " + p.tradeDate()));
            }
        });
        return out;
    }
}
