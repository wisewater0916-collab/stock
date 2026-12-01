package com.trading.backtest;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 세션 종료 NAV. exposure = 보유 시가 / NAV. */
public record NavPoint(LocalDate date, BigDecimal navUsd, BigDecimal navKrw, BigDecimal exposure, BigDecimal benchmarkUsd) {
}
