package com.trading.common;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/** 금액·가격 계산 규칙 (설계서 13.1: NUMERIC(20,6), 부동소수점 금지). */
public final class Money {
    public static final int SCALE = 6;
    public static final MathContext MC = MathContext.DECIMAL64;

    private Money() {}

    public static BigDecimal of(String v) {
        return new BigDecimal(v).setScale(SCALE, RoundingMode.HALF_UP);
    }

    public static BigDecimal of(long v) {
        return BigDecimal.valueOf(v).setScale(SCALE, RoundingMode.HALF_UP);
    }

    public static BigDecimal scale(BigDecimal v) {
        return v.setScale(SCALE, RoundingMode.HALF_UP);
    }

    public static BigDecimal div(BigDecimal a, BigDecimal b) {
        return a.divide(b, SCALE + 4, RoundingMode.HALF_UP);
    }

    /** 미국 주식 가격 호가 단위($1 이상 0.01). 매수 지정가는 내림, 매도는 올림하여 불리하게 맞춘다. */
    public static BigDecimal tickDown(BigDecimal price) {
        return price.setScale(2, RoundingMode.FLOOR).setScale(SCALE, RoundingMode.UNNECESSARY);
    }

    public static BigDecimal tickUp(BigDecimal price) {
        return price.setScale(2, RoundingMode.CEILING).setScale(SCALE, RoundingMode.UNNECESSARY);
    }

    public static final BigDecimal TICK = of("0.01");
}
