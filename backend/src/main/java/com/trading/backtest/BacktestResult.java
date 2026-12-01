package com.trading.backtest;

import java.math.BigDecimal;
import java.util.List;
import java.util.SortedMap;

/**
 * 백테스트 결과. eventHash는 주문·체결·원장 이벤트 hash chain이며 재현성 검증에 쓴다.
 */
public record BacktestResult(
        BacktestConfig config,
        String strategyVersion,
        String riskPolicyVersion,
        String calendarVersion,
        String manifestHash,
        String eventHash,
        List<NavPoint> nav,
        List<BacktestTrade> trades,
        SortedMap<String, BigDecimal> metrics,
        SortedMap<String, Integer> rejections,
        int openPositionsAtEnd) {
}
