package com.trading.integration;

import com.trading.common.TradingClock;
import com.trading.execution.AccountService;
import com.trading.execution.NavService;
import com.trading.execution.PlanService;
import com.trading.execution.PortfolioQuery;
import com.trading.execution.ProtectionService;
import com.trading.execution.ReconciliationService;
import com.trading.execution.persistence.ExecutionMapper;
import com.trading.executiongateway.ExecutionGateway;
import com.trading.executiongateway.PaperBroker;
import com.trading.executiongateway.PaperSessionRunner;
import com.trading.marketdata.MarketView;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.persistence.ManifestService;
import com.trading.marketdata.persistence.MarketDataImportService;
import com.trading.marketdata.persistence.MarketDataMapper;
import com.trading.operations.DailyOperationsService;
import com.trading.operations.JobRunService;
import com.trading.operations.OpsProperties;
import com.trading.risk.CostModel;
import com.trading.support.TestQueryMapper;
import com.trading.strategy.EntryCandidate;
import com.trading.strategy.ExitDecision;
import com.trading.strategy.HeldPosition;
import com.trading.strategy.TradingStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PAPER 일일 운영 (3장 일과, 9.7·9.8 보호, 9.2 손실 한도, 16.1 작업 정책).
 * DB에 적재한 일봉으로 마감 작업 → 승인 → 개장 전 작업 → PaperBroker 세션 체결을 실제 순서대로 돌린다.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class DailyOperationsIntegrationTest {

    static final AtomicReference<Instant> NOW = new AtomicReference<>();

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        TradingClock testClock() {
            return NOW::get;
        }
    }

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("TEST_DB_URL"));
        r.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DB_USER", "trading"));
        r.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DB_PASSWORD", "trading"));
        r.add("spring.main.allow-bean-definition-overriding", () -> "true");
    }

    @Autowired TradingCalendar calendar;
    @Autowired JobRunService jobs;
    @Autowired AccountService accounts;
    @Autowired PortfolioQuery portfolio;
    @Autowired PlanService plans;
    @Autowired ProtectionService protection;
    @Autowired NavService nav;
    @Autowired ReconciliationService recon;
    @Autowired ManifestService manifests;
    @Autowired MarketDataImportService importer;
    @Autowired MarketDataMapper marketData;
    @Autowired ExecutionMapper mapper;
    @Autowired TransactionTemplate tx;
    @Autowired TestQueryMapper q; // 시험 결과 확인용 조회 (XML 매퍼)

    static final LocalDate D0 = LocalDate.of(2024, 6, 3), D1 = LocalDate.of(2024, 6, 4), D2 = LocalDate.of(2024, 6, 5),
            D3 = LocalDate.of(2024, 6, 6);

    String account, provider, universe;
    PaperBroker broker;
    ExecutionGateway gateway;
    DailyOperationsService ops;
    final AtomicBoolean wantEntry = new AtomicBoolean(true), wantExit = new AtomicBoolean(false);

    @BeforeEach
    void setUp() {
        String id = UUID.randomUUID().toString().substring(0, 8);
        account = "OPS-" + id;
        provider = "t" + id;
        universe = "U" + id;
        accounts.createPaperAccount(account, new BigDecimal("10000"));
        broker = new PaperBroker(new BigDecimal("10000"), CostModel.defaults());
        gateway = new ExecutionGateway(mapper, tx, accounts, broker, "gw-" + account, Duration.ofMinutes(5));
        OpsProperties props = new OpsProperties(account, new BigDecimal("10000"), provider, universe, List.of(), 30, 60, false);
        ops = new DailyOperationsService(props, NOW::get, calendar, jobs, accounts, portfolio, plans, protection, nav, recon,
                manifests, gateway, new PaperSessionRunner(broker, marketData, calendar, NOW::get, provider),
                Duration.ofHours(2), "CONSTANT:1400", stub());
        NOW.set(Instant.parse("2024-05-01T00:00:00Z"));
        importer.importUniverse(provider, "u.csv", ("universe,symbol,added_on,removed_on,published_at\n"
                + universe + ",AAA,2024-01-02,,2024-01-01T00:00:00Z\n").getBytes(StandardCharsets.UTF_8));
        bar(D0, "100", "101", "99", "100");
    }

    /** 보유가 없으면 AAA 매수 후보(지정가 100, 손절 95), wantExit이면 보유 청산 신호. */
    TradingStrategy stub() {
        return new TradingStrategy() {
            public String id() { return "STUB"; }
            public String version() { return "STUB@1"; }
            public List<EntryCandidate> findEntries(MarketView m) {
                if (!wantEntry.get()) return List.of();
                return List.of(new EntryCandidate("STUB", "AAA", new BigDecimal("99.80"), new BigDecimal("100.00"),
                        new BigDecimal("95.00"), new BigDecimal("100"), new BigDecimal("1000000"), 10, BigDecimal.ONE,
                        new TreeMap<>(Map.of("note", "stub"))));
            }
            public List<ExitDecision> evaluateExits(MarketView m, List<HeldPosition> p) {
                return wantExit.get() ? p.stream().map(h -> new ExitDecision(h.symbol(), ExitDecision.Reason.SIGNAL, new TreeMap<>())).toList()
                        : List.of();
            }
        };
    }

    void bar(LocalDate d, String open, String high, String low, String close) {
        String published = calendar.sessionClose(d).plus(Duration.ofHours(1)).toString();
        Instant keep = NOW.get();
        NOW.set(calendar.sessionClose(d).plus(Duration.ofHours(1)));
        importer.importDailyBars(provider, "bars-" + d + ".csv",
                ("symbol,date,open,high,low,close,volume,published_at\nAAA," + d + "," + open + "," + high + "," + low + ","
                        + close + ",1000000," + published + "\n").getBytes(StandardCharsets.UTF_8),
                MarketDataImportService.Mode.OPERATIONAL);
        NOW.set(keep);
    }

    void afterClose(LocalDate d) {
        NOW.set(calendar.sessionClose(d).plus(Duration.ofHours(3)));
        ops.tick();
    }

    void preOpen(LocalDate d) {
        NOW.set(calendar.sessionOpen(d).minus(Duration.ofMinutes(45)));
        ops.tick();
    }

    void approveLatest(LocalDate session) {
        Map<String, Object> p = q.latestPlan(account, session);
        plans.approve((UUID) p.get("plan_id"), (String) p.get("content_hash"), "hs");
    }

    String job(String key) {
        return q.jobStatus(key);
    }

    long held() {
        return portfolio.positions(account).stream().mapToLong(PortfolioQuery.Position::quantity).sum();
    }

    /** D0 마감 → 계획·승인 → D1 개장 전 제출 → D1 체결 → D1 마감 처리. */
    long enter() {
        afterClose(D0);
        approveLatest(D1);
        preOpen(D1);
        bar(D1, "99", "101", "97", "100");
        wantEntry.set(false);
        afterClose(D1);
        return held();
    }

    /** 자동 수집기: 마감 작업의 첫 단계. 데이터가 아직 없으면 실패로 세지 않고 기다렸다가, 들어오면 계획까지 간다. */
    @Test
    void postCloseIngestsSessionDataFirstAndWaitsUntilProviderPublishes() {
        OpsProperties props = new OpsProperties(account, new BigDecimal("10000"), provider, universe, List.of("SPY"), 30, 60, false);
        AtomicBoolean published = new AtomicBoolean(false);
        List<java.util.Set<String>> requiredSeen = new java.util.ArrayList<>();
        com.trading.marketdata.feed.SessionDataFeed feed = new com.trading.marketdata.feed.SessionDataFeed() {
            public String provider() { return provider; }
            public SyncResult syncSession(LocalDate session, String u, java.util.Collection<String> required) {
                requiredSeen.add(new java.util.TreeSet<>(required));
                if (!published.get()) throw new NotReadyException("not yet");
                return new SyncResult(session, 2, 2, 0, 2, 0, 0, List.of(), 0, 0);
            }
        };
        DailyOperationsService withFeed = new DailyOperationsService(props, NOW::get, calendar, jobs, accounts, portfolio,
                plans, protection, nav, recon, manifests, gateway,
                new PaperSessionRunner(broker, marketData, calendar, NOW::get, provider),
                Duration.ofHours(2), "CONSTANT:1400", stub(), feed);
        NOW.set(calendar.sessionClose(D0).plus(Duration.ofHours(3)));
        withFeed.tick();
        assertThat(job("POST_CLOSE:" + account + ":" + D0)).isEqualTo("WAITING_DATA");
        assertThat(q.latestPlan(account, D1)).isNull();

        published.set(true);
        withFeed.tick();
        assertThat(job("POST_CLOSE:" + account + ":" + D0)).isEqualTo("SUCCEEDED");
        assertThat(q.latestPlan(account, D1)).isNotNull();
        assertThat(requiredSeen.get(requiredSeen.size() - 1)).containsExactly("SPY");
    }

    @Test
    void dailyPipelineEntersThenRenewsProtectionEachSessionAndStopsOut() {
        long qty = enter();
        assertThat(qty).isPositive();
        assertThat(job("POST_CLOSE:" + account + ":" + D0)).isEqualTo("SUCCEEDED");
        assertThat(job("PRE_OPEN:" + account + ":" + D1)).isEqualTo("SUCCEEDED");
        assertThat(q.navRows(account)).isEqualTo(2);

        // D2 개장 전: 보유 전량에 DAY STOP 보호 하나, 브로커 접수 확인 → coverage 완료
        preOpen(D2);
        assertThat(q.intents(account, D2, null, "PROTECTIVE_EXIT", "STOP", qty, new BigDecimal("95")))
                .isEqualTo(1);
        assertThat(accounts.get(account).entryHalted()).isFalse();
        int calls = broker.submitCalls();
        ops.tick(); // 같은 창에서 다시 깨어나도 새 주문 없음
        assertThat(broker.submitCalls()).isEqualTo(calls);

        // D2 장중 저가 94 → 보호 stop 체결, 포지션 0, 대사 일치
        bar(D2, "98", "99", "94", "96");
        afterClose(D2);
        assertThat(held()).isZero();
        assertThat(job("POST_CLOSE:" + account + ":" + D2)).isEqualTo("SUCCEEDED");
        assertThat(q.unmatchedReconciliations(account)).isZero();

        // D3 개장 전: 보유가 없으니 보호 주문도 없다. 전 세션 보호는 만료가 아니라 체결로 끝났다
        preOpen(D3);
        assertThat(q.intents(account, D3, null, null, null, null, null)).isZero();
    }

    @Test
    void e1ExitAndProtectionNeverOverlap() {
        long qty = enter();
        wantExit.set(true);
        // D1 마감 작업이 이미 계획을 만들었으므로 청산 신호를 반영한 새 revision을 만든다
        NOW.set(calendar.sessionClose(D1).plus(Duration.ofHours(4)));
        MarketView v = manifests.load(manifests.create(new ManifestService.CreateRequest(provider, universe,
                D1.minusDays(30), D1, NOW.get(), List.of()), "CONSTANT:1400").getManifestId()).dataset().viewAt(NOW.get());
        PlanService.Plan p = plans.createPlan(account, D2, stub(), List.of(), v,
                new com.trading.risk.RiskEngine(com.trading.risk.RiskPolicy.defaults(), CostModel.defaults()));
        plans.approve(p.planId(), p.contentHash(), "hs");

        preOpen(D2);
        // 시가 청산 매도 하나만 있고 보호 stop은 내지 않는다 (같은 수량을 두 번 팔 수 없다)
        assertThat(q.intents(account, D2, "SELL", null, null, null, null)).isEqualTo(1);
        assertThat(q.acknowledgedOrders(account, "STRATEGY_EXIT", "MARKET", qty)).isEqualTo(1);
        assertThat(accounts.get(account).entryHalted()).isFalse(); // 청산 매도가 coverage를 채운다
        bar(D2, "101", "102", "100", "101");
        afterClose(D2);
        assertThat(held()).isZero();
    }

    @Test
    void e2ExitRaisesProtectiveStopInsteadOfSelling() {
        accounts.setExitTier(account, AccountService.ExitTier.E2_STOP_RATCHET, "hs");
        long qty = enter();
        wantExit.set(true);
        NOW.set(calendar.sessionClose(D1).plus(Duration.ofHours(4)));
        MarketView v = manifests.load(manifests.create(new ManifestService.CreateRequest(provider, universe,
                D1.minusDays(30), D1, NOW.get(), List.of()), "CONSTANT:1400").getManifestId()).dataset().viewAt(NOW.get());
        PlanService.Plan p = plans.createPlan(account, D2, stub(), List.of(), v,
                new com.trading.risk.RiskEngine(com.trading.risk.RiskPolicy.defaults(), CostModel.defaults()));
        assertThat(p.items()).singleElement().satisfies(it -> assertThat(it.stopPrice()).isEqualByComparingTo("99.70"));
        plans.approve(p.planId(), p.contentHash(), "hs");

        preOpen(D2);
        // 매도 주문은 보호 stop 하나뿐이고, 발동가가 직전 종가 100 × (1 − 0.3%) = 99.70으로 올라갔다
        assertThat(q.intents(account, D2, "SELL", null, null, null, null)).isEqualTo(1);
        assertThat(q.intents(account, D2, "SELL", "PROTECTIVE_EXIT", null, qty, new BigDecimal("99.70"))).isEqualTo(1);

        // D2는 계속 올라 체결 안 됨 → D3에는 새 종가 104 기준으로 다시 끌어올린다 (승인 없이, 내리지 않음)
        bar(D2, "101", "105", "100", "104");
        afterClose(D2);
        assertThat(held()).isEqualTo(qty);
        preOpen(D3);
        assertThat(q.intents(account, D3, "SELL", "PROTECTIVE_EXIT", null, null, new BigDecimal("103.68"))).isEqualTo(1);
    }

    @Test
    void unconfirmedPriorSellBlocksStackedProtectionAndHaltsEntries() {
        long qty = enter();
        preOpen(D2);
        // D2 세션 결과(만료)를 아직 모르는 상태에서 D3 보호를 먼저 내려고 하면 겹쳐 내지 않는다
        NOW.set(calendar.sessionOpen(D3).minus(Duration.ofMinutes(45)));
        ProtectionService.RenewResult r = protection.renew(account, D3, null);
        assertThat(r.intents()).isEmpty();
        assertThat(r.skipped()).containsExactly("AAA:PRIOR_SELL_OPEN");
        assertThat(protection.checkCoverage(account, D3).complete()).isFalse();
        assertThat(accounts.get(account).haltedFor(ProtectionService.DEGRADED)).isTrue();
        assertThat(held()).isEqualTo(qty);

        // D2가 체결 없이 끝나고(만료) 동기화되면 D3 보호를 내고, 접수 확인 후 이 정지 사유만 풀린다
        bar(D2, "100", "101", "99", "100");
        NOW.set(calendar.sessionClose(D2).plus(Duration.ofHours(3)));
        ops.tick();
        preOpen(D3);
        assertThat(q.intents(account, D3, "SELL", "PROTECTIVE_EXIT", null, null, null)).isEqualTo(1);
        assertThat(accounts.get(account).haltedFor(ProtectionService.DEGRADED)).isFalse();
    }

    @Test
    void missedPreOpenWindowIsNotCaughtUpLate() {
        afterClose(D0);
        approveLatest(D1);
        NOW.set(calendar.sessionOpen(D1).minus(Duration.ofMinutes(10))); // 제출 마감(15분 전) 이후
        ops.tick();
        assertThat(job("PRE_OPEN:" + account + ":" + D1)).isEqualTo("SKIPPED_LATE");
        assertThat(broker.submitCalls()).isZero();
        NOW.set(calendar.sessionOpen(D1).plus(Duration.ofMinutes(5)));
        ops.tick();
        assertThat(broker.submitCalls()).isZero();
        assertThat(accounts.get(account).entryHalted()).isFalse(); // 보유가 없으면 노출도 없다
    }

    @Test
    void postCloseWaitsForSessionBarsAndRetries() {
        afterClose(D0);
        approveLatest(D1);
        preOpen(D1);
        afterClose(D1); // D1 일봉이 아직 없다 → 세션 체결 단계 실패, 다음 tick 재시도
        assertThat(job("POST_CLOSE:" + account + ":" + D1)).isEqualTo("WAITING_DATA");
        bar(D1, "99", "101", "97", "100");
        NOW.set(calendar.sessionClose(D1).plus(Duration.ofHours(4)));
        ops.tick();
        assertThat(job("POST_CLOSE:" + account + ":" + D1)).isEqualTo("SUCCEEDED");
        assertThat(held()).isPositive();
        assertThat(q.jobAttempts("POST_CLOSE:" + account + ":" + D1)).isEqualTo(1); // 데이터 대기는 실패 횟수에 세지 않는다
    }

    @Test
    void lossLimitsHaltNextSessionAndDrawdownLatches() {
        String a = account;
        MarketView empty = new com.trading.marketdata.PitDataset("U", List.of(), List.of(), List.of()).viewAt(NOW.get());
        nav.recordClose(a, D0, empty); // 10000
        // 전일 손실 한도: 현금을 줄여 하루 −3% 손실을 만든다 (조정 원장)
        adjust(a, "-300");
        assertThat(nav.recordClose(a, D1, empty).entryBlock()).isEqualTo(NavService.PRIOR_DAY_LOSS);
        assertThat(accounts.get(a).haltedFor(NavService.PRIOR_DAY_LOSS)).isTrue();
        accounts.haltEntries(a, "EXTERNAL_ORDER", "inbox");
        nav.recordClose(a, D2, empty); // 손실 없음 → 하루 정지만 풀리고 외부 주문 정지는 남는다
        assertThat(accounts.get(a).haltedFor(NavService.PRIOR_DAY_LOSS)).isFalse();
        assertThat(accounts.get(a).haltReason()).isEqualTo("EXTERNAL_ORDER");
        // 고점 대비 −12% → 낙폭 정지, 회복해도 유지
        adjust(a, "-1000");
        nav.recordClose(a, D3, empty);
        assertThat(accounts.get(a).haltedFor(NavService.DRAWDOWN_HALT)).isTrue();
        adjust(a, "1500");
        nav.recordClose(a, LocalDate.of(2024, 6, 7), empty);
        assertThat(accounts.get(a).haltedFor(NavService.DRAWDOWN_HALT)).isTrue();
        // 같은 세션 재기록은 무시 (추가 전용)
        nav.recordClose(a, LocalDate.of(2024, 6, 7), empty);
        assertThat(q.navRows(a)).isEqualTo(5);
    }

    void adjust(String a, String amount) {
        q.insertAdjustment(a, new BigDecimal(amount), "test-" + UUID.randomUUID());
    }
}
