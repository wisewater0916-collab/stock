package com.trading.operations;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.List;

/**
 * PAPER 일일 운영 설정.
 *
 * @param accountId        기본 PAPER 계좌 (없으면 시작 시 만든다)
 * @param initialCashUsd   D029 가상 자본 1,000만원 ÷ 고정 환율
 * @param provider         일봉 제공처 (D009: eodhd). 자동 수집기의 제공처와 같아야 수집이 켜진다
 * @param universe         유니버스 이름
 * @param extraSymbols     유니버스 밖이지만 필요한 종목 (레짐 지수 SPY)
 * @param lookbackDays     판단용 manifest 기간 (달력일). 200일선 + 여유
 * @param preOpenLeadMinutes 개장 몇 분 전에 예약·보호 갱신·제출을 시작하는지
 * @param schedulerEnabled Quartz 일일 driver 등록 여부
 */
@ConfigurationProperties(prefix = "trading.ops")
public record OpsProperties(String accountId, BigDecimal initialCashUsd, String provider, String universe,
                            List<String> extraSymbols, int lookbackDays, int preOpenLeadMinutes,
                            boolean schedulerEnabled) {
    public OpsProperties {
        if (accountId == null) accountId = "PAPER-1";
        if (initialCashUsd == null) initialCashUsd = new BigDecimal("7142.857143");
        if (provider == null) provider = "eodhd";
        if (universe == null) universe = "SP500";
        if (extraSymbols == null) extraSymbols = List.of("SPY");
        if (lookbackDays <= 0) lookbackDays = 420;
        if (preOpenLeadMinutes <= 0) preOpenLeadMinutes = 60;
    }
}
