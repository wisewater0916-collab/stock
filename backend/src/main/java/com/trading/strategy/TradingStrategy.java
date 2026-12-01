package com.trading.strategy;

import com.trading.marketdata.MarketView;

import java.util.List;

/**
 * 설계서 8.3 전략 인터페이스. 수량은 정하지 않는다 (사이징은 리스크 엔진).
 * 백테스트·PAPER·LIVE가 같은 구현을 쓴다. 시점은 MarketView에 봉인되어 있다.
 */
public interface TradingStrategy {

    String id();

    /** 전략 버전 = id + 파라미터 해시. 운영 중 파라미터 변경은 새 버전이다 (12장). */
    String version();

    List<EntryCandidate> findEntries(MarketView market);

    List<ExitDecision> evaluateExits(MarketView market, List<HeldPosition> positions);
}
