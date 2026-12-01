package com.trading.strategy;

import java.math.BigDecimal;
import java.util.SortedMap;

/**
 * 진입 후보. 다음 세션 정규장 전용 DAY 지정가 (설계서 8A.1).
 *
 * @param limitLow   승인 지정가 범위 하단
 * @param limitHigh  승인 지정가 범위 상단 = 최악 진입가 (사이징 기준)
 * @param rank       같은 회차 후보의 결정적 우선순위 (작을수록 우선)
 */
public record EntryCandidate(
        String strategyId,
        String symbol,
        BigDecimal limitLow,
        BigDecimal limitHigh,
        BigDecimal stopPrice,
        BigDecimal referenceClose,
        BigDecimal averageVolume,
        int maxHoldingDays,
        BigDecimal rank,
        SortedMap<String, String> evidence) {
}
