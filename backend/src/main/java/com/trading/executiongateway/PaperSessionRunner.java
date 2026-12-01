package com.trading.executiongateway;

import com.trading.common.TradingClock;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.persistence.MarketDataMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PAPER 시장 시뮬레이션: 세션 S가 끝난 뒤 S의 실제 일봉으로 {@link PaperBroker}의 주문을 체결·만료시킨다.
 * 앱 쪽(운영 작업)은 PaperBroker를 직접 만지지 않고 이 클래스만 부른다.
 */
public final class PaperSessionRunner {

    private final PaperBroker broker;
    private final MarketDataMapper marketData;
    private final TradingCalendar calendar;
    private final TradingClock clock;
    private final String provider;

    public PaperSessionRunner(PaperBroker broker, MarketDataMapper marketData, TradingCalendar calendar,
                              TradingClock clock, String provider) {
        this.broker = broker;
        this.marketData = marketData;
        this.calendar = calendar;
        this.clock = clock;
        this.provider = provider;
    }

    /** 살아 있는 주문 종목의 S 일봉이 아직 없으면 예외 (다음 tick에 재시도). 같은 세션을 다시 돌려도 결과는 같다. */
    public List<String> runSession(LocalDate session) {
        Set<String> symbols = broker.openSymbols(session);
        Map<String, DailyBar> bars = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String s : symbols) {
            List<DailyBar> b = marketData.knownBarsDescending(provider, s, clock.now(), 1);
            if (!b.isEmpty() && b.get(0).tradeDate().equals(session)) bars.put(s, b.get(0));
            else missing.add(s);
        }
        if (!missing.isEmpty()) throw new SessionBarsMissingException("BARS_NOT_AVAILABLE " + session + " " + missing);
        broker.runSession(session, bars, calendar.sessionClose(session));
        return new ArrayList<>(symbols);
    }

    /** 세션 일봉이 아직 적재되지 않았다 (다시 시도하면 풀린다). */
    public static class SessionBarsMissingException extends IllegalStateException {
        public SessionBarsMissingException(String message) {
            super(message);
        }
    }
}
