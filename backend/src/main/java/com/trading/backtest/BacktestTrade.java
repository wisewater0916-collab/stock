package com.trading.backtest;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 완결 거래 1건.
 *
 * @param netPnl              수수료·SEC 수수료·슬리피지 반영 USD 손익
 * @param signalToExitSessions 청산 신호(또는 시간 청산) 이후 실제 체결까지 걸린 세션 수. 손절은 -1
 * @param ambiguousSequence    같은 봉에서 진입·손절 순서를 알 수 없어 보수적 경로를 적용했는지
 */
public record BacktestTrade(
        String symbol,
        LocalDate entryDate,
        BigDecimal entryPrice,
        long quantity,
        LocalDate exitDate,
        BigDecimal exitPrice,
        ExitReason exitReason,
        int holdingSessions,
        BigDecimal netPnl,
        BigDecimal costs,
        int signalToExitSessions,
        boolean ambiguousSequence) {

    public enum ExitReason { STOP, STOP_GAP, STOP_SAME_BAR, SIGNAL, MAX_HOLDING }
}
