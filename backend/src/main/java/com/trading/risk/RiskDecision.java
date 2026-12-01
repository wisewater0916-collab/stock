package com.trading.risk;

import java.math.BigDecimal;
import java.util.List;
import java.util.SortedMap;

/**
 * 사전 검증 결과 (TB_RISK_CHECK 한 행에 해당). 거부여도 입력 snapshot과 사유를 남긴다.
 *
 * @param quantity       승인 수량 (거부면 0)
 * @param reservedCash   최악 진입가 × 수량
 * @param reservedRisk   (최악 진입가 − 스트레스 청산가) × 수량
 */
public record RiskDecision(
        String symbol,
        boolean approved,
        long quantity,
        BigDecimal worstEntry,
        BigDecimal stressedExit,
        BigDecimal reservedCash,
        BigDecimal reservedRisk,
        List<String> reasons,
        String bindingConstraint,
        SortedMap<String, String> inputs,
        String policyVersion) {
}
