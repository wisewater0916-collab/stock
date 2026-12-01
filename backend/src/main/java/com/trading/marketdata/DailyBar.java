package com.trading.marketdata;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/**
 * 일봉 revision (설계서 5.1). 가격은 원가격(unadjusted)이다. 지표는 {@link AdjustedSeries}로 조정한다.
 * 정정은 UPDATE가 아니라 revision을 올린 새 행이다.
 *
 * @param availableAt 전략이 이 revision을 사용할 수 있게 된 시각. 백테스트는 availableAt ≤ 시뮬레이션 시각인 것만 본다.
 */
public record DailyBar(
        String symbol,
        LocalDate tradeDate,
        BigDecimal open,
        BigDecimal high,
        BigDecimal low,
        BigDecimal close,
        long volume,
        Instant availableAt,
        int revision) {

    public DailyBar {
        Objects.requireNonNull(symbol);
        Objects.requireNonNull(tradeDate);
        Objects.requireNonNull(open);
        Objects.requireNonNull(high);
        Objects.requireNonNull(low);
        Objects.requireNonNull(close);
        Objects.requireNonNull(availableAt);
    }

    public BigDecimal dollarVolume() {
        return close.multiply(BigDecimal.valueOf(volume));
    }

    /** 내용 해시용 정규 문자열 (availableAt 포함). */
    public String canonical() {
        return String.join("|", symbol, tradeDate.toString(), open.toPlainString(), high.toPlainString(),
                low.toPlainString(), close.toPlainString(), Long.toString(volume), availableAt.toString(),
                Integer.toString(revision));
    }
}
