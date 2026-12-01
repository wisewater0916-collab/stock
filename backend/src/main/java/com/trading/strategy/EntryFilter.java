package com.trading.strategy;

import java.time.Instant;
import java.util.Optional;

/**
 * 진입을 줄이는 방향으로만 작동하는 필터 (D005: AI는 veto 전용, 실적 발표 제한 등 hard rule).
 * 사유를 반환하면 해당 후보는 보류되고 사유가 기록된다.
 */
public interface EntryFilter {

    String name();

    Optional<String> reject(String symbol, Instant asOf);

    static EntryFilter none() {
        return new EntryFilter() {
            @Override
            public String name() {
                return "NONE";
            }

            @Override
            public Optional<String> reject(String symbol, Instant asOf) {
                return Optional.empty();
            }
        };
    }
}
