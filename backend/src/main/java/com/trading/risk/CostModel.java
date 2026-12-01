package com.trading.risk;

import com.trading.common.Money;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 거래 비용 설정 (설계서 9A). 백테스트·PAPER·사이징에 같은 값을 쓰고 실제 체결 내역으로 월 1회 보정한다.
 *
 * @param commissionRate 매매 수수료율 (증권사 확인 전 제안값 0.25%)
 * @param minCommission  최소 수수료 (USD)
 * @param secFeeRate     매도 시 SEC 수수료율
 * @param slippageRate   시장가성 체결(시가 갭·손절) 불리 슬리피지
 */
public record CostModel(BigDecimal commissionRate, BigDecimal minCommission, BigDecimal secFeeRate,
                        BigDecimal slippageRate) {

    public static CostModel defaults() {
        return new CostModel(new BigDecimal("0.0025"), BigDecimal.ZERO, new BigDecimal("0.0000278"),
                new BigDecimal("0.0005"));
    }

    public CostModel stressed(BigDecimal multiple) {
        return new CostModel(commissionRate.multiply(multiple), minCommission.multiply(multiple),
                secFeeRate.multiply(multiple), slippageRate.multiply(multiple));
    }

    public BigDecimal commission(BigDecimal notional) {
        BigDecimal c = notional.multiply(commissionRate).setScale(Money.SCALE, RoundingMode.HALF_UP);
        return c.max(minCommission);
    }

    public BigDecimal secFee(BigDecimal sellNotional) {
        return sellNotional.multiply(secFeeRate).setScale(2, RoundingMode.CEILING).setScale(Money.SCALE);
    }

    /** 사이징용 주당 왕복 비용 추정 (최소 수수료는 수량을 모르므로 제외). */
    public BigDecimal perShareFee(BigDecimal price) {
        return price.multiply(commissionRate);
    }

    public BigDecimal adverseSell(BigDecimal price) {
        return Money.scale(price.multiply(BigDecimal.ONE.subtract(slippageRate)));
    }

    public BigDecimal adverseBuy(BigDecimal price) {
        return Money.scale(price.multiply(BigDecimal.ONE.add(slippageRate)));
    }
}
