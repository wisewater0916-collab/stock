package com.trading.common;

import java.time.Instant;

/** 백테스트용 재생 시계. 시간은 앞으로만 움직인다. */
public final class ReplayClock implements TradingClock {
    private Instant current;

    public ReplayClock(Instant start) {
        this.current = start;
    }

    @Override
    public Instant now() {
        return current;
    }

    public void advanceTo(Instant next) {
        if (next.isBefore(current)) {
            throw new IllegalArgumentException("ReplayClock cannot move backwards: " + current + " -> " + next);
        }
        current = next;
    }
}
