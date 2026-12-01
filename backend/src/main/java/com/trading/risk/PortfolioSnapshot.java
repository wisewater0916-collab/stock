package com.trading.risk;

import java.math.BigDecimal;
import java.util.Set;

/**
 * 리스크 검사 입력. 보유 + 미체결 + 승인 예약의 최악 체결을 포함한 값이어야 한다 (설계서 9.3).
 *
 * @param equity           USD 순자산 (고정 FX snapshot 기준)
 * @param freeCash         예약 차감 후 USD 현금
 * @param grossExposure    보유 시가 + 미체결·예약 최악 체결 금액
 * @param openRisk         모든 포지션·예약의 stop 기준 예상 손실 합
 * @param positionCount    보유 + 진입 예약 종목 수
 * @param dailyNewRisk     같은 거래일 새로 예약한 위험 합
 * @param dailyOrderCount  같은 거래일 생성한 주문 수
 * @param occupiedSymbols  보유·미체결·미확정·예약이 있는 종목
 * @param riskMultiplier   손실 한도 규칙에 따른 위험률 배수 (1, 0.5)
 * @param entryBlockReason 신규 진입 차단 사유 (null이면 허용)
 */
public record PortfolioSnapshot(
        BigDecimal equity,
        BigDecimal freeCash,
        BigDecimal grossExposure,
        BigDecimal openRisk,
        int positionCount,
        BigDecimal dailyNewRisk,
        int dailyOrderCount,
        Set<String> occupiedSymbols,
        BigDecimal riskMultiplier,
        String entryBlockReason) {
}
