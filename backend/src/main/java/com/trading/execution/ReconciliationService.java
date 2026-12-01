package com.trading.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.executiongateway.BrokerClient;
import com.trading.executiongateway.ExecutionGateway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 대사 (설계서 10.6, 10B.4). 브로커 이벤트를 다시 받아 Inbox에 반영하고, UNRESOLVED 주문을 브로커 증거로만 확정하며,
 * 보유수량·현금을 비교한다. 브로커에 없다고 나와도 자동 재전송하지 않는다 (NOT_FOUND_CONFIRMED는 수동 판정).
 * 불일치면 신규 진입을 막고, 모두 일치하고 UNRESOLVED가 0건일 때만 대사 사유의 정지를 해제한다.
 */
@Service
public class ReconciliationService {

    public record Result(boolean matched, List<String> differences, int resolved, int unresolvedLeft) {}

    private static final BigDecimal CASH_TOLERANCE = new BigDecimal("0.01");

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final AccountService accounts;
    private final InboxService inbox;
    private final PortfolioQuery portfolio;
    private final ObjectMapper json;

    public ReconciliationService(JdbcClient db, TransactionTemplate tx, AccountService accounts, InboxService inbox,
                                 PortfolioQuery portfolio, ObjectMapper json) {
        this.db = db;
        this.tx = tx;
        this.accounts = accounts;
        this.inbox = inbox;
        this.portfolio = portfolio;
        this.json = json;
    }

    /** 브로커 이벤트 동기화 (주기적 호출). */
    public InboxService.ApplyResult sync(String accountId, ExecutionGateway gateway) throws BrokerClient.BrokerUnavailableException {
        return inbox.ingest(accountId, gateway.pollEvents(inbox.lastSequence(accountId)));
    }

    public Result reconcile(String accountId, ExecutionGateway gateway) {
        List<String> diffs = new ArrayList<>();
        int resolved = 0;
        BrokerClient.BrokerSnapshot snap;
        try {
            // 전체 이벤트를 다시 받아도 Inbox가 중복을 걸러낸다 (빈 조회를 부재 증거로 쓰지 않기 위해 처음부터 재조회)
            inbox.ingest(accountId, gateway.pollEvents(0));
            for (Map<String, Object> o : unresolved(accountId)) {
                Optional<BrokerClient.BrokerOrderStatus> st = gateway.lookup((String) o.get("client_order_id"));
                if (st.isPresent()) {
                    UUID intentId = (UUID) o.get("intent_id");
                    tx.executeWithoutResult(s -> {
                        accounts.lock(accountId);
                        String state = db.sql("SELECT state FROM tb_order WHERE intent_id = ? FOR UPDATE").param(intentId)
                                .query(String.class).single();
                        if (OrderState.valueOf(state) == OrderState.UNRESOLVED) {
                            OrderState.UNRESOLVED.requireTransition(OrderState.ACKNOWLEDGED);
                            db.sql("UPDATE tb_order SET state = 'ACKNOWLEDGED', broker_order_id = ?, version = version + 1, updated_at = now() WHERE intent_id = ?")
                                    .params(st.get().brokerOrderId(), intentId).update();
                        }
                    });
                    resolved++;
                } else {
                    diffs.add("UNRESOLVED_NOT_FOUND:" + o.get("client_order_id"));
                }
            }
            snap = gateway.snapshot();
        } catch (BrokerClient.BrokerUnavailableException e) {
            diffs.add("BROKER_UNAVAILABLE:" + e.getMessage());
            return finish(accountId, diffs, resolved, false);
        }

        Map<String, Long> internal = new TreeMap<>();
        portfolio.positions(accountId).forEach(p -> internal.put(p.symbol(), p.quantity()));
        TreeMap<String, Long> all = new TreeMap<>(internal);
        snap.positions().forEach(all::putIfAbsent);
        for (String sym : all.keySet()) {
            long a = internal.getOrDefault(sym, 0L), b = snap.positions().getOrDefault(sym, 0L);
            if (a != b) diffs.add("POSITION:" + sym + ":internal=" + a + ":broker=" + b);
        }
        BigDecimal cash = portfolio.cash(accountId);
        if (cash.subtract(snap.cash()).abs().compareTo(CASH_TOLERANCE) > 0) {
            diffs.add("CASH:internal=" + cash.toPlainString() + ":broker=" + snap.cash().toPlainString());
        }
        return finish(accountId, diffs, resolved, true);
    }

    private List<Map<String, Object>> unresolved(String accountId) {
        return db.sql("""
                SELECT o.intent_id, i.client_order_id FROM tb_order o JOIN tb_order_intent i ON i.intent_id = o.intent_id
                 WHERE o.account_id = ? AND o.state IN ('UNRESOLVED', 'DISPATCHING')""").param(accountId).query().listOfRows();
    }

    private Result finish(String accountId, List<String> diffs, int resolved, boolean brokerReachable) {
        return tx.execute(s -> {
            accounts.lock(accountId);
            int left = unresolved(accountId).size();
            boolean matched = brokerReachable && diffs.isEmpty() && left == 0;
            db.sql("""
                    INSERT INTO tb_reconciliation_run (run_id, account_id, matched, differences, resolved_orders, unresolved_left)
                    VALUES (?, ?, ?, ?::jsonb, ?, ?)""")
                    .params(UUID.randomUUID(), accountId, matched, write(diffs), resolved, left).update();
            AccountService.Account a = accounts.get(accountId);
            if (!matched) {
                accounts.haltEntries(accountId, left > 0 ? "UNRESOLVED_ORDER" : "RECONCILIATION_MISMATCH", "reconciliation");
            } else if (a.entryHalted() && ("UNRESOLVED_ORDER".equals(a.haltReason())
                    || "RECONCILIATION_MISMATCH".equals(a.haltReason()))) {
                // 외부 주문(EXTERNAL_ORDER)이나 낙폭 정지는 사람이 해제한다
                accounts.clearHalt(accountId, "reconciled", "reconciliation");
            }
            // 10B.2: RETURNING → APP는 대사 일치 + UNRESOLVED 0건 + 미분류 EXTERNAL 0건일 때만. 아니면 MANUAL로 되돌린다.
            if (a.controlState() == AccountService.ControlState.RETURNING) {
                boolean external = "EXTERNAL_ORDER".equals(accounts.get(accountId).haltReason());
                accounts.transition(accountId, matched && !external ? AccountService.ControlState.APP_CONTROL
                        : AccountService.ControlState.MANUAL_CONTROL, matched ? "reconciled" : "reconciliation mismatch",
                        "reconciliation");
            }
            return new Result(matched, List.copyOf(diffs), resolved, left);
        });
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
