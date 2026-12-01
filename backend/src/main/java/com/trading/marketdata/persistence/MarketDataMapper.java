package com.trading.marketdata.persistence;

import com.trading.marketdata.CorporateAction;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.UniverseMembership;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 시점 데이터 저장·조회. 시점 규칙(available_at ≤ asOf)은 SQL에서 강제한다 (설계서 15장). */
@Mapper
public interface MarketDataMapper {

    @Select("SELECT payload_id FROM tb_raw_payload WHERE provider = #{provider} AND content_hash = #{hash}")
    Long findPayloadByHash(@Param("provider") String provider, @Param("hash") String hash);

    @Insert("""
            INSERT INTO tb_raw_payload (provider, request_ref, content_type, content_hash, byte_size, body)
            VALUES (#{provider}, #{requestRef}, #{contentType}, #{contentHash}, #{byteSize}, #{body})""")
    @Options(useGeneratedKeys = true, keyProperty = "payloadId", keyColumn = "payload_id")
    void insertPayload(RawPayloadRow row);

    @Select("""
            SELECT COALESCE(MAX(revision), 0) FROM tb_daily_bar_revision
             WHERE provider = #{provider} AND symbol = #{symbol} AND trade_date = #{tradeDate}""")
    int maxBarRevision(@Param("provider") String provider, @Param("symbol") String symbol,
                       @Param("tradeDate") LocalDate tradeDate);

    @Select("""
            SELECT symbol, trade_date, open_price, high_price, low_price, close_price, volume, available_at, revision
              FROM tb_daily_bar_revision
             WHERE provider = #{provider} AND symbol = #{symbol} AND trade_date = #{tradeDate}
             ORDER BY revision DESC LIMIT 1""")
    @ConstructorArgs({
            @Arg(column = "symbol", javaType = String.class),
            @Arg(column = "trade_date", javaType = LocalDate.class),
            @Arg(column = "open_price", javaType = BigDecimal.class),
            @Arg(column = "high_price", javaType = BigDecimal.class),
            @Arg(column = "low_price", javaType = BigDecimal.class),
            @Arg(column = "close_price", javaType = BigDecimal.class),
            @Arg(column = "volume", javaType = long.class),
            @Arg(column = "available_at", javaType = Instant.class),
            @Arg(column = "revision", javaType = int.class)})
    DailyBar latestBarRevision(@Param("provider") String provider, @Param("symbol") String symbol,
                               @Param("tradeDate") LocalDate tradeDate);

    @Insert("""
            INSERT INTO tb_daily_bar_revision (provider, symbol, trade_date, revision, open_price, high_price, low_price,
                   close_price, volume, source_published_at, available_at, availability_basis, payload_id)
            VALUES (#{provider}, #{bar.symbol}, #{bar.tradeDate}, #{bar.revision}, #{bar.open}, #{bar.high}, #{bar.low},
                   #{bar.close}, #{bar.volume}, #{publishedAt}, #{bar.availableAt}, #{basis}, #{payloadId})""")
    void insertBarRevision(@Param("provider") String provider, @Param("bar") DailyBar bar,
                           @Param("publishedAt") Instant publishedAt, @Param("basis") String basis,
                           @Param("payloadId") long payloadId);

    /** manifest 구성용: 기간·종목의 모든 revision 중 knowledge cutoff 이전에 알려진 것. */
    @Select("""
            <script>
            SELECT symbol, trade_date, open_price, high_price, low_price, close_price, volume, available_at, revision
              FROM tb_daily_bar_revision
             WHERE provider = #{provider} AND trade_date BETWEEN #{from} AND #{to} AND available_at &lt;= #{cutoff}
               AND symbol IN <foreach item="s" collection="symbols" open="(" separator="," close=")">#{s}</foreach>
             ORDER BY symbol, trade_date, revision
            </script>""")
    @ConstructorArgs({
            @Arg(column = "symbol", javaType = String.class),
            @Arg(column = "trade_date", javaType = LocalDate.class),
            @Arg(column = "open_price", javaType = BigDecimal.class),
            @Arg(column = "high_price", javaType = BigDecimal.class),
            @Arg(column = "low_price", javaType = BigDecimal.class),
            @Arg(column = "close_price", javaType = BigDecimal.class),
            @Arg(column = "volume", javaType = long.class),
            @Arg(column = "available_at", javaType = Instant.class),
            @Arg(column = "revision", javaType = int.class)})
    List<DailyBar> barRevisions(@Param("provider") String provider, @Param("symbols") List<String> symbols,
                                @Param("from") LocalDate from, @Param("to") LocalDate to,
                                @Param("cutoff") Instant cutoff);

    /**
     * 운영(PAPER) 시점 조회: asOf에 알려진 최신 revision만, 최근 lookback개 (설계서 15장 MarketView SQL).
     */
    @Select("""
            SELECT * FROM (
              SELECT DISTINCT ON (trade_date)
                     symbol, trade_date, open_price, high_price, low_price, close_price, volume, available_at, revision
                FROM tb_daily_bar_revision
               WHERE provider = #{provider} AND symbol = #{symbol} AND available_at <= #{asOf}
               ORDER BY trade_date DESC, revision DESC
            ) known ORDER BY trade_date DESC LIMIT #{lookback}""")
    @ConstructorArgs({
            @Arg(column = "symbol", javaType = String.class),
            @Arg(column = "trade_date", javaType = LocalDate.class),
            @Arg(column = "open_price", javaType = BigDecimal.class),
            @Arg(column = "high_price", javaType = BigDecimal.class),
            @Arg(column = "low_price", javaType = BigDecimal.class),
            @Arg(column = "close_price", javaType = BigDecimal.class),
            @Arg(column = "volume", javaType = long.class),
            @Arg(column = "available_at", javaType = Instant.class),
            @Arg(column = "revision", javaType = int.class)})
    List<DailyBar> knownBarsDescending(@Param("provider") String provider, @Param("symbol") String symbol,
                                       @Param("asOf") Instant asOf, @Param("lookback") int lookback);

    @Insert("""
            INSERT INTO tb_corporate_action_revision (provider, symbol, ex_date, action_type, revision, action_value,
                   available_at, payload_id)
            VALUES (#{provider}, #{a.symbol}, #{a.exDate}, #{a.type}, #{a.revision}, #{a.value}, #{a.availableAt}, #{payloadId})
            ON CONFLICT DO NOTHING""")
    int insertCorporateAction(@Param("provider") String provider, @Param("a") CorporateAction action,
                              @Param("payloadId") long payloadId);

    @Select("""
            SELECT COALESCE(MAX(revision), 0) FROM tb_corporate_action_revision
             WHERE provider = #{provider} AND symbol = #{symbol} AND ex_date = #{exDate} AND action_type = #{type}""")
    int maxCorporateActionRevision(@Param("provider") String provider, @Param("symbol") String symbol,
                                   @Param("exDate") LocalDate exDate, @Param("type") String type);

    @Select("""
            <script>
            SELECT symbol, ex_date, action_type, action_value, available_at, revision
              FROM tb_corporate_action_revision
             WHERE provider = #{provider} AND available_at &lt;= #{cutoff}
               AND symbol IN <foreach item="s" collection="symbols" open="(" separator="," close=")">#{s}</foreach>
             ORDER BY symbol, ex_date, action_type, revision
            </script>""")
    @ConstructorArgs({
            @Arg(column = "symbol", javaType = String.class),
            @Arg(column = "ex_date", javaType = LocalDate.class),
            @Arg(column = "action_type", javaType = CorporateAction.Type.class),
            @Arg(column = "action_value", javaType = BigDecimal.class),
            @Arg(column = "available_at", javaType = Instant.class),
            @Arg(column = "revision", javaType = int.class)})
    List<CorporateAction> corporateActions(@Param("provider") String provider, @Param("symbols") List<String> symbols,
                                           @Param("cutoff") Instant cutoff);

    @Insert("""
            INSERT INTO tb_universe_membership (universe, symbol, added_on, removed_on, available_at, payload_id)
            VALUES (#{m.universe}, #{m.symbol}, #{m.addedOn}, #{m.removedOn}, #{m.availableAt}, #{payloadId})
            ON CONFLICT DO NOTHING""")
    int insertMembership(@Param("m") UniverseMembership m, @Param("payloadId") long payloadId);

    @Select("""
            SELECT universe, symbol, added_on, removed_on, available_at FROM tb_universe_membership
             WHERE universe = #{universe} AND available_at <= #{cutoff}
               AND added_on <= #{to} AND (removed_on IS NULL OR removed_on > #{from})
             ORDER BY symbol, added_on""")
    @ConstructorArgs({
            @Arg(column = "universe", javaType = String.class),
            @Arg(column = "symbol", javaType = String.class),
            @Arg(column = "added_on", javaType = LocalDate.class),
            @Arg(column = "removed_on", javaType = LocalDate.class),
            @Arg(column = "available_at", javaType = Instant.class)})
    List<UniverseMembership> memberships(@Param("universe") String universe, @Param("from") LocalDate from,
                                         @Param("to") LocalDate to, @Param("cutoff") Instant cutoff);

    @Insert("""
            INSERT INTO tb_dataset_manifest (manifest_id, provider, universe, from_date, to_date, knowledge_cutoff,
                   calendar_version, fx_source, content_hash, bar_revision_count, quality_exceptions)
            VALUES (#{manifestId}, #{provider}, #{universe}, #{fromDate}, #{toDate}, #{knowledgeCutoff},
                   #{calendarVersion}, #{fxSource}, #{contentHash}, #{barRevisionCount}, #{qualityExceptions}::jsonb)""")
    void insertManifest(ManifestRow row);

    @Insert("INSERT INTO tb_dataset_manifest_item (manifest_id, symbol) VALUES (#{manifestId}, #{symbol})")
    void insertManifestItem(@Param("manifestId") UUID manifestId, @Param("symbol") String symbol);

    @Select("""
            SELECT manifest_id, provider, universe, from_date, to_date, knowledge_cutoff, calendar_version, fx_source,
                   content_hash, bar_revision_count, quality_exceptions::text AS quality_exceptions
              FROM tb_dataset_manifest WHERE manifest_id = #{id}""")
    ManifestRow findManifest(UUID id);

    @Select("SELECT manifest_id, provider, universe, from_date, to_date, knowledge_cutoff, calendar_version, fx_source, "
            + "content_hash, bar_revision_count, quality_exceptions::text AS quality_exceptions "
            + "FROM tb_dataset_manifest ORDER BY created_at DESC LIMIT 100")
    List<ManifestRow> listManifests();

    @Select("SELECT symbol FROM tb_dataset_manifest_item WHERE manifest_id = #{id} ORDER BY symbol")
    List<String> manifestSymbols(UUID id);

    @Insert("INSERT INTO tb_audit_event (actor, action, target, detail) VALUES (#{actor}, #{action}, #{target}, #{detail}::jsonb)")
    void audit(@Param("actor") String actor, @Param("action") String action, @Param("target") String target,
               @Param("detail") String detailJson);
}
