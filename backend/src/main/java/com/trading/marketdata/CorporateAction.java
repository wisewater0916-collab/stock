package com.trading.marketdata;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 기업행위 revision. 조정계수는 asOf 시점에 알려진 revision으로만 계산한다 (미래 분할·배당 선반영 금지).
 *
 * @param value SPLIT이면 비율(4:1 분할 = 4), CASH_DIVIDEND면 주당 배당금(USD)
 */
public record CorporateAction(
        String symbol,
        LocalDate exDate,
        Type type,
        BigDecimal value,
        Instant availableAt,
        int revision) {

    public enum Type { SPLIT, CASH_DIVIDEND }
}
