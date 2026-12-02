package com.trading.marketdata.persistence;

import com.trading.marketdata.CorporateAction;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.UniverseMembership;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 시점 데이터 저장·조회. 시점 규칙(available_at ≤ asOf)은 SQL에서 강제한다 (설계서 15장). */
@Mapper
public interface MarketDataMapper {

    Long findPayloadByHash(@Param("provider") String provider, @Param("hash") String hash);

    void insertPayload(RawPayloadRow row);

    int maxBarRevision(@Param("provider") String provider, @Param("symbol") String symbol,
                       @Param("tradeDate") LocalDate tradeDate);

    DailyBar latestBarRevision(@Param("provider") String provider, @Param("symbol") String symbol,
                               @Param("tradeDate") LocalDate tradeDate);

    void insertBarRevision(@Param("provider") String provider, @Param("bar") DailyBar bar,
                           @Param("publishedAt") Instant publishedAt, @Param("basis") String basis,
                           @Param("payloadId") long payloadId);

    /** manifest 구성용: 기간·종목의 모든 revision 중 knowledge cutoff 이전에 알려진 것. */
    List<DailyBar> barRevisions(@Param("provider") String provider, @Param("symbols") List<String> symbols,
                                @Param("from") LocalDate from, @Param("to") LocalDate to,
                                @Param("cutoff") Instant cutoff);

    /**
     * 운영(PAPER) 시점 조회: asOf에 알려진 최신 revision만, 최근 lookback개 (설계서 15장 MarketView SQL).
     */
    List<DailyBar> knownBarsDescending(@Param("provider") String provider, @Param("symbol") String symbol,
                                       @Param("asOf") Instant asOf, @Param("lookback") int lookback);

    int insertCorporateAction(@Param("provider") String provider, @Param("a") CorporateAction action,
                              @Param("payloadId") long payloadId);

    int maxCorporateActionRevision(@Param("provider") String provider, @Param("symbol") String symbol,
                                   @Param("exDate") LocalDate exDate, @Param("type") String type);

    /** (종목, 기준일, 유형)의 최신 revision. 없으면 null. */
    CorporateAction latestCorporateAction(@Param("provider") String provider, @Param("symbol") String symbol,
                                          @Param("exDate") LocalDate exDate, @Param("type") String type);

    /** 종목별 분할의 최신 revision 목록 (수집 시 분할 반영 거래량을 원 거래량으로 되돌리는 데 쓴다). */
    List<CorporateAction> latestSplits(@Param("provider") String provider, @Param("symbols") List<String> symbols);

    List<CorporateAction> corporateActions(@Param("provider") String provider, @Param("symbols") List<String> symbols,
                                           @Param("cutoff") Instant cutoff);

    int insertMembership(@Param("m") UniverseMembership m, @Param("payloadId") long payloadId);

    List<UniverseMembership> memberships(@Param("universe") String universe, @Param("from") LocalDate from,
                                         @Param("to") LocalDate to, @Param("cutoff") Instant cutoff);

    /** 유니버스에 한 번이라도 속했던 종목 (지금 알려진 기준). 수집 대상 결정용. */
    List<String> universeSymbols(@Param("universe") String universe);

    void insertManifest(ManifestRow row);

    void insertManifestItem(@Param("manifestId") UUID manifestId, @Param("symbol") String symbol);

    ManifestRow findManifest(UUID id);

    List<ManifestRow> listManifests();

    List<String> manifestSymbols(UUID id);

    void audit(@Param("actor") String actor, @Param("action") String action, @Param("target") String target,
               @Param("detail") String detailJson);
}
