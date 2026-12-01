package com.trading.integration;

import com.trading.backtest.BacktestConfig;
import com.trading.backtest.persistence.BacktestMapper;
import com.trading.backtest.persistence.BacktestService;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.persistence.ManifestRow;
import com.trading.marketdata.persistence.ManifestService;
import com.trading.marketdata.persistence.MarketDataImportService;
import com.trading.marketdata.persistence.MarketDataMapper;
import com.trading.support.SyntheticMarket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실제 PostgreSQL 통합 시험 (Flyway 마이그레이션, 추가 전용 트리거, 시점 SQL, manifest 재현, 백테스트 저장).
 * TEST_DB_URL이 있을 때만 실행한다. CI는 PostgreSQL 서비스 컨테이너로 실행한다.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class PostgresIntegrationTest {

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("TEST_DB_URL"));
        r.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DB_USER", "trading"));
        r.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DB_PASSWORD", "trading"));
    }

    @Autowired MarketDataImportService importer;
    @Autowired ManifestService manifests;
    @Autowired MarketDataMapper mapper;
    @Autowired BacktestService backtests;
    @Autowired BacktestMapper backtestMapper;
    @Autowired JdbcTemplate jdbc;

    final String provider = "TEST-" + UUID.randomUUID().toString().substring(0, 8);
    final String universe = "U-" + provider;
    static final String[] SYMBOLS = {"AAA", "BBB", "CCC", "DDD"};

    static byte[] barsCsv(List<DailyBar> bars) {
        StringBuilder sb = new StringBuilder("symbol,date,open,high,low,close,volume\n");
        for (DailyBar b : bars) {
            sb.append(b.symbol()).append(',').append(b.tradeDate()).append(',').append(b.open().toPlainString()).append(',')
                    .append(b.high().toPlainString()).append(',').append(b.low().toPlainString()).append(',')
                    .append(b.close().toPlainString()).append(',').append(b.volume()).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    void loadUniverseAndBars(LocalDate from, LocalDate to) {
        StringBuilder u = new StringBuilder("universe,symbol,added_on,removed_on,published_at\n");
        for (String s : SYMBOLS) u.append(universe).append(',').append(s).append(",2018-01-02,,2018-01-01T00:00:00Z\n");
        importer.importUniverse(provider, "universe.csv", u.toString().getBytes(StandardCharsets.UTF_8));
        List<DailyBar> all = new java.util.ArrayList<>(SyntheticMarket.series("SPY", from, to, 300, 0.0006, 0.009, 50_000_000, 1));
        for (int i = 0; i < SYMBOLS.length; i++) {
            all.addAll(SyntheticMarket.series(SYMBOLS[i], from, to, 50 + 20 * i, 0.0007, 0.018, 3_000_000, 100 + i));
        }
        MarketDataImportService.ImportResult r = importer.importDailyBars(provider, "bars.csv", barsCsv(all),
                MarketDataImportService.Mode.RESEARCH_BACKFILL);
        assertThat(r.rejected()).isEmpty();
        assertThat(r.inserted()).isEqualTo(all.size());
    }

    @Test
    void importIsIdempotentAndCorrectionsBecomeRevisions() {
        LocalDate d = LocalDate.of(2024, 6, 3);
        byte[] v1 = barsCsv(List.of(SyntheticMarket.bar("ZZZ", d, "10", "11", "9", "10.5", 100)));
        assertThat(importer.importDailyBars(provider, "a.csv", v1, MarketDataImportService.Mode.RESEARCH_BACKFILL).inserted()).isEqualTo(1);
        assertThat(importer.importDailyBars(provider, "a.csv", v1, MarketDataImportService.Mode.RESEARCH_BACKFILL).duplicatePayload()).isTrue();

        byte[] v2 = barsCsv(List.of(SyntheticMarket.bar("ZZZ", d, "10", "11", "9", "10.4", 100)));
        MarketDataImportService.ImportResult r = importer.importDailyBars(provider, "b.csv", v2, MarketDataImportService.Mode.RESEARCH_BACKFILL);
        assertThat(r.inserted()).isEqualTo(1);
        DailyBar rev2 = mapper.latestBarRevision(provider, "ZZZ", d);
        assertThat(rev2.revision()).isEqualTo(2);

        // 정정 공개 이전 시점에는 rev1, 이후에는 rev2
        Instant beforeCorrection = rev2.availableAt().minusSeconds(1);
        assertThat(mapper.knownBarsDescending(provider, "ZZZ", beforeCorrection, 5)).singleElement()
                .satisfies(b -> assertThat(b.close()).isEqualByComparingTo("10.5"));
        assertThat(mapper.knownBarsDescending(provider, "ZZZ", rev2.availableAt(), 5)).singleElement()
                .satisfies(b -> assertThat(b.close()).isEqualByComparingTo("10.4"));

        // 장 마감 이전 시점에는 아무것도 보이지 않는다
        assertThat(mapper.knownBarsDescending(provider, "ZZZ", SyntheticMarket.CAL.sessionClose(d).minusSeconds(1), 5)).isEmpty();

        // OHLC 불일치 행은 거부
        byte[] bad = barsCsv(List.of(SyntheticMarket.bar("ZZZ", SyntheticMarket.CAL.nextTradingDay(d), "10", "9", "11", "10", 100)));
        assertThat(importer.importDailyBars(provider, "c.csv", bad, MarketDataImportService.Mode.RESEARCH_BACKFILL).rejected()).hasSize(1);
    }

    @Test
    void revisionTablesAreAppendOnly() {
        LocalDate d = LocalDate.of(2024, 6, 4);
        importer.importDailyBars(provider, "x.csv", barsCsv(List.of(SyntheticMarket.bar("YYY", d, "10", "11", "9", "10", 1))),
                MarketDataImportService.Mode.RESEARCH_BACKFILL);
        assertThatThrownBy(() -> jdbc.update("UPDATE tb_daily_bar_revision SET close_price = 1 WHERE provider = ?", provider))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM tb_raw_payload WHERE provider = ?", provider))
                .hasMessageContaining("append-only");
    }

    @Test
    void manifestIsReproducibleAndBacktestIsPersistedDeterministically() {
        LocalDate from = LocalDate.of(2019, 1, 2), to = LocalDate.of(2021, 12, 31);
        loadUniverseAndBars(from, to);
        ManifestRow m = manifests.create(new ManifestService.CreateRequest(provider, universe, from, to, null, List.of("SPY")),
                backtests.fxSource());
        assertThat(manifests.load(m.getManifestId()).dataset().contentHash()).isEqualTo(m.getContentHash());

        // cutoff 이후에 추가된 정정은 기존 manifest에 영향이 없다
        DailyBar late = SyntheticMarket.bar("AAA", LocalDate.of(2020, 3, 2), "1", "2", "0.5", "1", 1);
        importer.importDailyBars(provider, "late.csv", barsCsv(List.of(late)), MarketDataImportService.Mode.OPERATIONAL);
        assertThat(manifests.load(m.getManifestId()).dataset().contentHash()).isEqualTo(m.getContentHash());

        BacktestService.RunRequest req = new BacktestService.RunRequest(m.getManifestId(), LocalDate.of(2020, 1, 2), to,
                BacktestConfig.ExitTier.E1_NEXT_OPEN, BacktestConfig.FillModel.BASE, null, "it");
        BacktestService.RunSummary a = backtests.run(req);
        BacktestService.RunSummary b = backtests.run(req);
        assertThat(a.status()).isEqualTo("SUCCEEDED");
        assertThat(a.eventHash()).isEqualTo(b.eventHash());
        assertThat(backtestMapper.metrics(a.runId())).isNotEmpty();
        assertThat(backtestMapper.nav(a.runId())).isNotEmpty();
        assertThat(backtestMapper.findRun(a.runId()).get("status")).isEqualTo("SUCCEEDED");
    }
}
