package com.trading.security;

import com.trading.common.TradingClock;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 원격 주소별 로그인·TOTP 시도 제한 (설계서 17장 rate limit). 계정 잠금과 별개로 무차별 대입을 늦춘다. */
@Component
public class LoginRateLimiter {

    public static final int MAX_ATTEMPTS = 20;
    public static final Duration WINDOW = Duration.ofMinutes(15);

    private final Map<String, Deque<Instant>> attempts = new ConcurrentHashMap<>();
    private final TradingClock clock;

    public LoginRateLimiter(TradingClock clock) {
        this.clock = clock;
    }

    /** 시도를 기록하고, 한도를 넘었으면 false. */
    public boolean tryAcquire(String remote) {
        Instant now = clock.now();
        Deque<Instant> q = attempts.computeIfAbsent(remote, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst().isBefore(now.minus(WINDOW))) q.removeFirst();
            if (q.size() >= MAX_ATTEMPTS) return false;
            q.addLast(now);
            return true;
        }
    }

    public void reset() {
        attempts.clear();
    }
}
