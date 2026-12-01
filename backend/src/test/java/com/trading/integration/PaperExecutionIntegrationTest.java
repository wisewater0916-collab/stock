package com.trading.integration;

import com.trading.common.TradingClock;
import com.trading.execution.AccountService;
import com.trading.execution.AccountService.ControlState;
import com.trading.execution.InboxService;
import com.trading.execution.PlanService;
import com.trading.execution.ReconciliationService;
import com.trading.executiongateway.ExecutionGateway;
import com.trading.executiongateway.PaperBroker;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.MarketView;
import com.trading.marketdata.PitDataset;
import com.trading.risk.CostModel;
import com.trading.risk.RiskEngine;
import com.trading.risk.RiskPolicy;
import com.trading.strategy.EntryCandidate;
import com.trading.strategy.ExitDecision;
import com.trading.strategy.HeldPosition;
import com.trading.strategy.TradingStrategy;
import com.trading.support.SyntheticMarket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import com.trading.execution.persistence.ExecutionMapper;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PAPER 집행 경로 통합 시험: 계획·승인 해시 → 예약+Intent+Outbox → 단일 Gateway → Inbox → 원장 → 대사,
 * 그리고 설계서 17A의 첫 필수 장애 시험.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class PaperExecutionIntegrationTest {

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

    @Autowired AccountService accounts;
    @Autowired PlanService plans;
    @Autowired InboxService inbox;
    @Autowired ReconciliationService recon;
    @Autowired JdbcClient db; // 시험 검증용 직접 조회
    @Autowired ExecutionMapper mapper;
    @Autowired TransactionTemplate tx;

    static final LocalDate D0 = LocalDate.of(2024, 6, 3), D1 = LocalDate.of(2024, 6, 4), D2 = LocalDate.of(2024, 6, 5);
    final RiskEngine risk = new RiskEngine(RiskPolicy.defaults(), CostModel.defaults());
    String account;
    PaperBroker broker;
    ExecutionGateway gateway;

    @BeforeEach
    void setUp() {
        account = "PAPER-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.createPaperAccount(account, new BigDecimal("10000"));
        broker = new PaperBroker(new BigDecimal("10000"), CostModel.defaults());
        gateway = newGateway("gw-A");
        NOW.set(SyntheticMarket.CAL.sessionClose(D0).plus(Duration.ofHours(3)));
    }

    ExecutionGateway newGateway(String id) {
        return new ExecutionGateway(mapper, tx, accounts, broker, id + "-" + account, Duration.ofMinutes(5));
    }

    /** D0 마감 후 AAA 매수 후보, 보유 중이면 다음 판단 때 청산하는 스텁 전략. */
    static TradingStrategy stub(boolean exitHeld) {
        return new TradingStrategy() {
            public String id() { return "STUB"; }
            public String version() { return "STUB@1"; }
            public List<EntryCandidate> findEntries(MarketView m) {
                return List.of(new EntryCandidate("STUB", "AAA", new BigDecimal("99.80"), new BigDecimal("100.00"),
                        new BigDecimal("95.00"), new BigDecimal("100"), new BigDecimal("1000000"), 10, BigDecimal.ONE,
                        new TreeMap<>(Map.of("note", "stub"))));
            }
            public List<ExitDecision> evaluateExits(MarketView m, List<HeldPosition> p) {
                return exitHeld ? p.stream().map(h -> new ExitDecision(h.symbol(), ExitDecision.Reason.SIGNAL, new TreeMap<>())).toList()
                        : List.of();
            }
        };
    }

    MarketView view(LocalDate decisionDay) {
        List<DailyBar> bars = List.of(
                SyntheticMarket.bar("AAA", D0, "100", "101", "99", "100", 1_000_000),
                SyntheticMarket.bar("AAA", D1, "99", "101", "97", "100", 1_000_000));
        return new PitDataset("U", bars, List.of(), List.of()).viewAt(SyntheticMarket.CAL.sessionClose(decisionDay).plus(Duration.ofHours(3)));
    }

    PlanService.Plan approvedEntryPlan() {
        PlanService.Plan p = plans.createPlan(account, D1, stub(false), List.of(), view(D0), risk);
        plans.approve(p.planId(), p.contentHash(), "hs");
        return p;
    }

    void runSession(LocalDate d, String open, String high, String low, String close) {
        broker.runSession(d, Map.of("AAA", SyntheticMarket.bar("AAA", d, open, high, low, close, 1_000_000)),
                SyntheticMarket.CAL.sessionClose(d));
    }

    long count(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).single();
    }

    String orderState(UUID intent) {
        return db.sql("SELECT state FROM tb_order WHERE intent_id = ?").param(intent).query(String.class).single();
    }

    @Test
    void happyPathEntryFillExitAndReconcile() throws Exception {
        PlanService.Plan p = approvedEntryPlan();
        assertThat(p.items()).singleElement().satisfies(i -> {
            assertThat(i.quantity()).isEqualTo(7); // 0.5% × 10,000 / (100.25 − 93.8125)
            assertThat(i.side()).isEqualTo("BUY");
        });
        PlanService.ReserveResult r = plans.reserve(p.planId(), view(D0), risk);
        assertThat(r.intents()).hasSize(1);
        UUID intent = r.intents().get(0);

        assertThat(gateway.dispatch(account).acknowledged()).isEqualTo(1);
        assertThat(gateway.dispatch(account).sent()).isZero(); // 같은 명령을 두 번 보내지 않는다
        runSession(D1, "99", "101", "97", "100");
        recon.sync(account, gateway);

        assertThat(orderState(intent)).isEqualTo("FILLED");
        assertThat(count("SELECT quantity FROM tb_position WHERE account_id = ? AND symbol = 'AAA'", account)).isEqualTo(7);
        assertThat(count("SELECT COUNT(*) FROM tb_risk_reservation WHERE account_id = ? AND NOT released", account)).isZero();
        assertThat(recon.reconcile(account, gateway).matched()).isTrue();

        // 청산 계획 (다음 판단)
        NOW.set(SyntheticMarket.CAL.sessionClose(D1).plus(Duration.ofHours(3)));
        PlanService.Plan exit = plans.createPlan(account, D2, stub(true), List.of(), view(D1), risk);
        assertThat(exit.items()).anySatisfy(i -> assertThat(i.intentRole()).isEqualTo("STRATEGY_EXIT"));
        // 보유 종목은 신규 진입 후보에서 빠진다 (SYMBOL_OCCUPIED)
        assertThat(exit.items()).noneSatisfy(i -> assertThat(i.intentRole()).isEqualTo("ENTRY"));
        plans.approve(exit.planId(), exit.contentHash(), "hs");
        plans.reserve(exit.planId(), view(D1), risk);
        gateway.dispatch(account);
        runSession(D2, "102", "103", "101", "102");
        recon.sync(account, gateway);
        assertThat(count("SELECT quantity FROM tb_position WHERE account_id = ? AND symbol = 'AAA'", account)).isZero();
        assertThat(recon.reconcile(account, gateway).matched()).isTrue();
    }

    @Test
    void approvalRequiresMatchingHashAndOnlyOnce() {
        PlanService.Plan p = plans.createPlan(account, D1, stub(false), List.of(), view(D0), risk);
        assertThatThrownBy(() -> plans.approve(p.planId(), "0".repeat(64), "hs")).hasMessageContaining("hash mismatch");
        plans.approve(p.planId(), p.contentHash(), "hs");
        assertThatThrownBy(() -> plans.approve(p.planId(), p.contentHash(), "hs")).hasMessageContaining("APPROVED");
        plans.reserve(p.planId(), view(D0), risk);
        assertThatThrownBy(() -> plans.reserve(p.planId(), view(D0), risk)).hasMessageContaining("RESERVED");
        assertThat(count("SELECT COUNT(*) FROM tb_order_intent WHERE account_id = ?", account)).isEqualTo(1);
    }

    @Test
    void newRevisionInvalidatesOlderApprovalAndExpiredPlanCannotBeApproved() {
        PlanService.Plan first = plans.createPlan(account, D1, stub(false), List.of(), view(D0), risk);
        PlanService.Plan second = plans.createPlan(account, D1, stub(false), List.of(), view(D0), risk);
        assertThat(second.revision()).isEqualTo(first.revision() + 1);
        assertThatThrownBy(() -> plans.approve(first.planId(), first.contentHash(), "hs")).hasMessageContaining("INVALIDATED");
        NOW.set(SyntheticMarket.CAL.sessionOpen(D1));
        assertThatThrownBy(() -> plans.approve(second.planId(), second.contentHash(), "hs")).hasMessageContaining("expired");
    }

    /**
     * 17A 첫 필수 장애 시험: 매수 접수 직후 응답 유실 → 뒤늦은 체결 → 사용자가 MTS로 수동 대응하는 중 앱 재연결.
     * 합격: 수동 대응 중 앱 주문 전송 0건, 중복 체결 반영 0건, 대사 완료 전 신규 진입 0건, 재시작 후 MANUAL 유지.
     */
    @Test
    void firstMandatoryFailureScenario() throws Exception {
        PlanService.Plan p = approvedEntryPlan();
        UUID intent = plans.reserve(p.planId(), view(D0), risk).intents().get(0);

        // 1. 접수됐지만 응답 유실 → UNRESOLVED, 신규 진입 정지
        broker.failNextSubmit(PaperBroker.Fault.ACCEPTED_RESPONSE_LOST);
        assertThat(gateway.dispatch(account).unresolved()).isEqualTo(1);
        assertThat(orderState(intent)).isEqualTo("UNRESOLVED");
        assertThat(accounts.get(account).entryHalted()).isTrue();
        // 재전송 금지
        assertThat(gateway.dispatch(account).sent()).isZero();
        assertThat(broker.submitCalls()).isEqualTo(1);

        // 2. 사용자가 MTS 대응 시작: HANDOVER → MANUAL_CONTROL
        accounts.transition(account, ControlState.HANDOVER, "broker disconnect", "hs");
        accounts.transition(account, ControlState.MANUAL_CONTROL, "transport cut confirmed", "hs");

        // 3. 그 사이 뒤늦은 체결, 이벤트가 중복 전달됨
        broker.setDuplicateDelivery(true);
        runSession(D1, "99", "101", "97", "100");

        // 4. 앱 재연결 (새 Gateway 인스턴스): lease가 남아 있어 인수 불가, 전송 0건
        ExecutionGateway restarted = newGateway("gw-B");
        assertThatThrownBy(() -> restarted.dispatch(account)).hasMessageContaining("lease");
        // 수동 대응 중 신규 계획 예약 불가, 기존 Gateway도 전송 0건
        PlanService.Plan p2 = plans.createPlan(account, D1, stub(false), List.of(), view(D0), risk);
        plans.approve(p2.planId(), p2.contentHash(), "hs");
        assertThatThrownBy(() -> plans.reserve(p2.planId(), view(D0), risk)).hasMessageContaining("MANUAL_CONTROL");
        assertThat(gateway.dispatch(account).sent()).isZero();
        assertThat(broker.submitCalls()).isEqualTo(1);
        assertThat(accounts.get(account).controlState()).isEqualTo(ControlState.MANUAL_CONTROL); // DB에 유지

        // 5. 이벤트 동기화 두 번 (중복 전달 포함) → 체결은 한 번만
        recon.sync(account, gateway);
        recon.sync(account, gateway);
        assertThat(count("SELECT COUNT(*) FROM tb_execution WHERE account_id = ?", account)).isEqualTo(1);
        assertThat(count("SELECT quantity FROM tb_position WHERE account_id = ? AND symbol = 'AAA'", account)).isEqualTo(7);
        assertThat(orderState(intent)).isEqualTo("FILLED");

        // 6. 수동 대응 종료 → RETURNING → 대사 일치 시에만 APP_CONTROL, 진입 정지 해제
        accounts.transition(account, ControlState.RETURNING, "manual response finished (TOTP)", "hs");
        ReconciliationService.Result result = recon.reconcile(account, gateway);
        assertThat(result.matched()).isTrue();
        assertThat(accounts.get(account).controlState()).isEqualTo(ControlState.APP_CONTROL);
        assertThat(accounts.get(account).entryHalted()).isFalse();
        assertThat(broker.ordersAccepted()).isEqualTo(1); // 브로커에 유효 주문은 하나뿐
    }

    @Test
    void connectionRefusedStaysUnresolvedUntilBrokerEvidence() throws Exception {
        PlanService.Plan p = approvedEntryPlan();
        UUID intent = plans.reserve(p.planId(), view(D0), risk).intents().get(0);
        broker.failNextSubmit(PaperBroker.Fault.CONNECTION_REFUSED);
        gateway.dispatch(account);
        assertThat(orderState(intent)).isEqualTo("UNRESOLVED");
        // 브로커에 없다는 조회만으로 재전송하거나 종료하지 않는다
        ReconciliationService.Result r = recon.reconcile(account, gateway);
        assertThat(r.matched()).isFalse();
        assertThat(r.differences()).anyMatch(d -> d.startsWith("UNRESOLVED_NOT_FOUND"));
        assertThat(orderState(intent)).isEqualTo("UNRESOLVED");
        assertThat(count("SELECT COUNT(*) FROM tb_risk_reservation WHERE intent_id = ? AND NOT released", intent)).isEqualTo(1);
        assertThat(accounts.get(account).entryHalted()).isTrue();
        assertThat(broker.submitCalls()).isEqualTo(1);
    }

    @Test
    void externalOrderHaltsEntriesUntilHumanClears() throws Exception {
        broker.externalFill("MSFT", "BUY", 1, new BigDecimal("400"), D1, SyntheticMarket.CAL.sessionClose(D1));
        recon.sync(account, gateway);
        assertThat(accounts.get(account).haltReason()).isEqualTo("EXTERNAL_ORDER");
        recon.reconcile(account, gateway);
        assertThat(accounts.get(account).entryHalted()).isTrue(); // 대사로 자동 해제하지 않음
        assertThat(count("SELECT COUNT(*) FROM tb_execution WHERE account_id = ? AND source = 'EXTERNAL'", account)).isEqualTo(1);
    }

    @Test
    void handoverVoidsUnsentCommandsAndReleasesReservations() {
        PlanService.Plan p = approvedEntryPlan();
        UUID intent = plans.reserve(p.planId(), view(D0), risk).intents().get(0);
        accounts.transition(account, ControlState.HANDOVER, "user request", "hs");
        assertThat(orderState(intent)).isEqualTo("VOID_UNSENT");
        assertThat(count("SELECT COUNT(*) FROM tb_risk_reservation WHERE intent_id = ? AND NOT released", intent)).isZero();
        assertThat(gateway.dispatch(account).sent()).isZero();
        assertThat(broker.submitCalls()).isZero();
    }
}
