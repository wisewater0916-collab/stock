package com.trading.strategy;

import java.util.SortedMap;

/** 보유 포지션 청산 판단. 실행은 확정된 청산 계층(E1/E2)에 따른다 (설계서 9.6A). */
public record ExitDecision(String symbol, Reason reason, SortedMap<String, String> evidence) {
    public enum Reason { SIGNAL, MAX_HOLDING }
}
