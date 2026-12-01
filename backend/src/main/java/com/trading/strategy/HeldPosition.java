package com.trading.strategy;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 전략이 청산 판단에 쓰는 포지션 요약. holdingDays는 진입 세션을 1로 센 거래일 수. */
public record HeldPosition(String symbol, long quantity, LocalDate entryDate, BigDecimal entryPrice,
                           BigDecimal stopPrice, int holdingDays) {
}
