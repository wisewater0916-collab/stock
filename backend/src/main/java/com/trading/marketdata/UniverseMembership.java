package com.trading.marketdata;

import java.time.Instant;
import java.time.LocalDate;

/** 시점별 유니버스 편입/편출 이력 (설계서 5.1). removedOn이 null이면 현재 구성 종목. */
public record UniverseMembership(String universe, String symbol, LocalDate addedOn, LocalDate removedOn, Instant availableAt) {

    public boolean memberOn(LocalDate date, Instant asOf) {
        return !availableAt.isAfter(asOf) && !date.isBefore(addedOn) && (removedOn == null || date.isBefore(removedOn));
    }
}
