package com.trading.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.marketdata.CorporateAction;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.feed.SessionDataFeed;
import com.trading.marketdata.feed.eodhd.EodhdClient;
import com.trading.marketdata.feed.eodhd.EodhdFeedService;
import com.trading.marketdata.feed.eodhd.EodhdProperties;
import com.trading.marketdata.persistence.MarketDataImportService;
import com.trading.marketdata.persistence.MarketDataMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * EODHD 수집기 → 실제 PostgreSQL. HTTP만 가짜로 바꾸고 적재·revision·시점 규칙은 실제 경로로 확인한다.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class EodhdFeedIntegrationTest {

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("TEST_DB_URL"));
        r.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DB_USER", "trading"));
        r.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DB_PASSWORD", "trading"));
    }

    @Autowired MarketDataImportService importer;
    @Autowired MarketDataMapper mapper;
    @Autowired TradingCalendar calendar;

    final String provider = "EODHD-T-" + UUID.randomUUID().toString().substring(0, 8);
    final String universe = "U-" + provider;
    final String sym = "T" + UUID.randomUUID().toString().replaceAll("[^a-f]", "").toUpperCase().substring(0, 4);
    /** 경로(+type 또는 date) → 응답 */
    final Map<String, String> routes = new HashMap<>();
    EodhdFeedService feed;

    @BeforeEach
    void setUp() {
        EodhdClient client = new EodhdClient("https://eodhd.test/api", "KEY", this::serve, new ObjectMapper());
        EodhdProperties props = new EodhdProperties("KEY", null, provider, 2, new BigDecimal("0.9"), null, null, null);
        feed = new EodhdFeedService(client, importer, mapper, calendar, () -> Instant.parse("2024-06-14T00:00:00Z"), props);
        routes.put("/api/splits/" + sym + ".US", "[{\"date\":\"2024-06-10\",\"split\":\"10.000000/1.000000\"}]");
        routes.put("/api/div/" + sym + ".US", "[{\"date\":\"2024-06-11\",\"value\":0.01,\"unadjustedValue\":0.1,\"currency\":\"USD\"}]");
        // EODHD: OHLC 원가격, volume은 분할 반영 (분할 전 거래량 × 10)
        routes.put("/api/eod/" + sym + ".US", """
                [{"date":"2024-06-06","open":1240,"high":1255,"low":1180,"close":1209.98,"adjusted_close":121.0,"volume":412000000},
                 {"date":"2024-06-07","open":1197.7,"high":1216.92,"low":1180.22,"close":1208.88,"adjusted_close":120.89,"volume":412386000},
                 {"date":"2024-06-10","open":120.37,"high":123.1,"low":117.01,"close":121.79,"adjusted_close":121.79,"volume":314162700},
                 {"date":"2024-06-11","open":121.77,"high":122.87,"low":118.74,"close":120.91,"adjusted_close":120.91,"volume":222551200},
                 {"date":"2024-06-12","open":123.06,"high":126.88,"low":122.57,"close":125.2,"adjusted_close":125.2,"volume":299595000}]""");
        routes.put("type=splits", "[]");
        routes.put("type=dividends", "[]");
    }

    byte[] serve(URI uri) {
        String q = uri.getQuery();
        String body;
        if (uri.getPath().endsWith("/eod-bulk-last-day/US")) {
            if (q.contains("type=splits")) body = routes.get("type=splits");
            else if (q.contains("type=dividends")) body = routes.get("type=dividends");
            else body = routes.getOrDefault("bulk:" + q.replaceAll(".*date=([0-9-]+).*", "$1"), "[]");
        } else {
            body = routes.get(uri.getPath());
        }
        if (body == null) throw new IllegalStateException("no route " + uri.getPath());
        return body.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void backfillStoresRawPricesRawVolumeAndActionsAndIsIdempotent() {
        EodhdFeedService.BackfillSymbolResult r = feed.backfillSymbol(sym, LocalDate.of(2024, 6, 1), LocalDate.of(2024, 6, 12));
        assertThat(r.error()).isNull();
        assertThat(r.inserted()).isEqualTo(5);
        assertThat(r.actionsInserted()).isEqualTo(2);

        DailyBar preSplit = mapper.latestBarRevision(provider, sym, LocalDate.of(2024, 6, 7));
        assertThat(preSplit.close()).isEqualByComparingTo("1208.88");          // 원가격 그대로
        assertThat(preSplit.volume()).isEqualTo(41_238_600L);                   // 분할 반영 거래량 ÷ 10
        DailyBar postSplit = mapper.latestBarRevision(provider, sym, LocalDate.of(2024, 6, 10));
        assertThat(postSplit.volume()).isEqualTo(314_162_700L);
        // 연구용 백필은 "마감 + 가정 지연"에 알려진 것으로 본다
        assertThat(preSplit.availableAt()).isEqualTo(calendar.sessionClose(LocalDate.of(2024, 6, 7)).plusSeconds(7200));

        CorporateAction split = mapper.latestCorporateAction(provider, sym, LocalDate.of(2024, 6, 10), "SPLIT");
        assertThat(split.value()).isEqualByComparingTo("10");
        assertThat(split.availableAt()).isEqualTo(calendar.sessionOpen(LocalDate.of(2024, 6, 10)));
        CorporateAction div = mapper.latestCorporateAction(provider, sym, LocalDate.of(2024, 6, 11), "CASH_DIVIDEND");
        assertThat(div.value()).isEqualByComparingTo("0.1");                     // 분할 미반영 원 배당금

        // 다시 돌려도 revision이 늘지 않는다
        EodhdFeedService.BackfillSymbolResult again = feed.backfillSymbol(sym, LocalDate.of(2024, 6, 1), LocalDate.of(2024, 6, 12));
        assertThat(again.inserted()).isZero();
        assertThat(again.actionsInserted()).isZero();
        assertThat(mapper.latestCorporateAction(provider, sym, LocalDate.of(2024, 6, 10), "SPLIT").revision()).isEqualTo(1);
    }

    @Test
    void sessionSyncWaitsForDataThenStoresAndDetectsCorrections() {
        feed.backfillSymbol(sym, LocalDate.of(2024, 6, 1), LocalDate.of(2024, 6, 12));
        importer.importUniverse(provider, "u.csv", ("universe,symbol,added_on,removed_on,published_at\n"
                + universe + "," + sym + ",2024-01-02,,2024-01-01T00:00:00Z\n").getBytes(StandardCharsets.UTF_8));
        LocalDate session = LocalDate.of(2024, 6, 13);

        // 아직 공개 전: EODHD가 이전 날짜 행을 돌려준다
        routes.put("bulk:2024-06-13", bulkRow(sym, "2024-06-12", "125.2"));
        assertThatThrownBy(() -> feed.syncSession(session, universe, Set.of("SPY")))
                .isInstanceOf(SessionDataFeed.NotReadyException.class);

        // 필수 종목(SPY)이 빠지면 준비 안 됨
        routes.put("bulk:2024-06-13", bulkRow(sym, "2024-06-13", "129.61"));
        assertThatThrownBy(() -> feed.syncSession(session, universe, Set.of("SPY")))
                .isInstanceOf(SessionDataFeed.NotReadyException.class)
                .hasMessageContaining("SPY");

        // 다 들어옴. 직전 세션(6/12)은 EODHD가 정정한 값
        routes.put("bulk:2024-06-13", "[" + bulkRow(sym, "2024-06-13", "129.61").replaceAll("^\\[|]$", "") + ","
                + bulkRow("SPY", "2024-06-13", "542.45").replaceAll("^\\[|]$", "") + "]");
        routes.put("bulk:2024-06-12", bulkRow(sym, "2024-06-12", "125.30"));
        SessionDataFeed.SyncResult r = feed.syncSession(session, universe, Set.of("SPY"));
        assertThat(r.received()).isEqualTo(2);
        assertThat(r.missing()).isEmpty();
        assertThat(r.revalidatedSessions()).isEqualTo(2);

        DailyBar today = mapper.latestBarRevision(provider, sym, session);
        assertThat(today.close()).isEqualByComparingTo("129.61");
        DailyBar corrected = mapper.latestBarRevision(provider, sym, LocalDate.of(2024, 6, 12));
        assertThat(corrected.revision()).isEqualTo(2);
        assertThat(corrected.close()).isEqualByComparingTo("125.30");

        // 같은 세션을 다시 수집해도 새 revision이 생기지 않는다
        SessionDataFeed.SyncResult again = feed.syncSession(session, universe, Set.of("SPY"));
        assertThat(again.barsInserted()).isZero();
        assertThat(mapper.latestBarRevision(provider, sym, session).revision()).isEqualTo(1);
        List<DailyBar> all = mapper.barRevisions(provider, List.of(sym), LocalDate.of(2024, 6, 1),
                LocalDate.of(2024, 6, 13), Instant.parse("2100-01-01T00:00:00Z"));
        assertThat(all).hasSize(7); // 백필 5 + 정정 1 + 오늘 1
    }

    static String bulkRow(String code, String date, String close) {
        BigDecimal c = new BigDecimal(close);
        return "[{\"code\":\"" + code + "\",\"exchange_short_name\":\"US\",\"date\":\"" + date + "\",\"open\":" + c
                + ",\"high\":" + c.add(BigDecimal.ONE) + ",\"low\":" + c.subtract(BigDecimal.ONE) + ",\"close\":" + c
                + ",\"adjusted_close\":" + c + ",\"volume\":1000000}]";
    }
}
