package com.trading.marketdata.feed.eodhd;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;

/**
 * EODHD 수집 설정 (D009). API 키는 서버 .env(EODHD_API_KEY)에만 둔다. 키가 비어 있으면 수집기를 만들지 않는다.
 *
 * @param apiKey             EODHD API 토큰
 * @param baseUrl            API 기본 주소
 * @param provider           tb_daily_bar_revision.provider 값
 * @param revalidateSessions 매일 직전 N개 세션을 다시 받아 정정 여부를 확인한다 (EODHD는 정정 이력을 주지 않는다)
 * @param minCoverage        세션 일봉을 받은 종목 비율이 이보다 낮으면 아직 준비되지 않은 것으로 본다
 * @param backfillFrom       백필 기본 시작일
 * @param requestTimeout     HTTP 요청 제한 시간
 * @param autoSync           PAPER 마감 작업에서 자동 수집할지. 무료 플랜(일괄 API 없음, 하루 20콜)으로 점검할 때는 끈다
 */
@ConfigurationProperties(prefix = "trading.data.eodhd")
public record EodhdProperties(String apiKey, String baseUrl, String provider, int revalidateSessions,
                              BigDecimal minCoverage, LocalDate backfillFrom, Duration requestTimeout,
                              Boolean autoSync) {
    public EodhdProperties {
        if (baseUrl == null || baseUrl.isBlank()) baseUrl = "https://eodhd.com/api";
        if (provider == null || provider.isBlank()) provider = "eodhd";
        if (revalidateSessions < 0) revalidateSessions = 0;
        if (minCoverage == null) minCoverage = new BigDecimal("0.90");
        if (backfillFrom == null) backfillFrom = LocalDate.of(2005, 1, 3);
        if (requestTimeout == null) requestTimeout = Duration.ofSeconds(60);
        if (autoSync == null) autoSync = Boolean.TRUE;
    }

    public boolean enabled() {
        return apiKey != null && !apiKey.isBlank();
    }
}
