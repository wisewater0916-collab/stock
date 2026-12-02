package com.trading.marketdata.feed;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

/**
 * 운영용 일봉 수집기 (제공처 중립). 장 마감 후 작업이 계획을 만들기 전에 그 세션의 일봉·기업행위를 넣는다.
 * 같은 세션을 여러 번 불러도 된다: 같은 원본은 무시되고 값이 바뀐 것만 새 revision이 된다.
 */
public interface SessionDataFeed {

    /** 이 수집기가 쓰는 제공처 이름 (tb_daily_bar_revision.provider). */
    String provider();

    /** PAPER 마감 작업에서 자동으로 부를지 (수동 수집·백필은 이 값과 상관없이 쓸 수 있다). */
    default boolean autoSyncEnabled() {
        return true;
    }

    /**
     * @param session  수집할 세션 (뉴욕 거래일)
     * @param universe 유니버스 이름. 그 세션에 편입돼 있던 종목을 받는다
     * @param required 반드시 있어야 하는 종목 (레짐 지수, 보유 종목). 이 중 하나라도 없으면 아직 준비되지 않은 것으로 본다
     * @throws NotReadyException 제공처가 아직 그 세션을 공개하지 않았다 (나중에 다시 시도)
     */
    SyncResult syncSession(LocalDate session, String universe, Collection<String> required);

    record SyncResult(LocalDate session, int requested, int received, int barsInserted, int barsUnchanged,
                      int barsRejected, int actionsInserted, List<String> missing, int revalidatedSessions,
                      int correctionsInserted) {}

    /** 제공처가 아직 데이터를 공개하지 않았다. 재시도로 풀린다. */
    class NotReadyException extends RuntimeException {
        public NotReadyException(String message) {
            super(message);
        }
    }
}
