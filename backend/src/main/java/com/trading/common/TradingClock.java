package com.trading.common;

import java.time.Instant;

/**
 * 설계서 15장 Clock. BACKTEST는 재생 시계, PAPER/LIVE는 시스템 시계를 주입한다.
 * 결정 로직은 Instant.now()를 직접 호출하지 않는다.
 */
public interface TradingClock {
    Instant now();

    static TradingClock system() {
        return Instant::now;
    }

    static ReplayClock replay(Instant start) {
        return new ReplayClock(start);
    }
}
