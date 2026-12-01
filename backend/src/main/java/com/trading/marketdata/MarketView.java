package com.trading.marketdata;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 시점 봉인 시세 조회 (설계서 8.3, 15장). 생성 시 manifest와 asOf에 고정되며
 * availableAt &gt; asOf 인 데이터는 어떤 메서드로도 반환하지 않는다 (미래 참조를 코드 수준에서 차단).
 */
public interface MarketView {

    String manifestId();

    Instant asOf();

    /** asOf에 알려진 최신 revision 기준 원가격 일봉, 과거→최근 순, 최대 lookback개. */
    List<DailyBar> dailyBars(String symbol, int lookback);

    /** asOf에 알려진 기업행위로 조정한 일봉 (지표 계산용). 주문 가격에는 쓰지 않는다. */
    List<DailyBar> adjustedBars(String symbol, int lookback);

    default Optional<DailyBar> latestBar(String symbol) {
        List<DailyBar> b = dailyBars(symbol, 1);
        return b.isEmpty() ? Optional.empty() : Optional.of(b.get(0));
    }

    /** asOf 시점의 유니버스 (편입·편출 이력 반영). */
    Set<String> universe();
}
