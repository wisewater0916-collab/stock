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

    List<CorporateAction> corporateActions(@Param("provider") String provider, @Param("symbols") List<String> symbols,
                                           @Param("cutoff") Instant cutoff);

    int insertMembership(@Param("m") UniverseMembership m, @Param("payloadId") long payloadId);

    List<UniverseMembership> memberships(@Param("universe") String universe, @Param("from") LocalDate from,
                                         @Param("to") LocalDate to, @Param("cutoff") Instant cutoff);

    void insertManifest(ManifestRow row);

    void insertManifestItem(@Param("manifestId") UUID manifestId, @Param("symbol") String symbol);

    ManifestRow findManifest(UUID id);

    List<ManifestRow> listManifests();

    List<String> manifestSymbols(UUID id);

    void audit(@Param("actor") String actor, @Param("action") String action, @Param("target") String target,
               @Param("detail") String detailJson);
}
