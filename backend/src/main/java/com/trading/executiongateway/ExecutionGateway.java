package com.trading.executiongateway;

import com.trading.common.Hashing;
import com.trading.execution.AccountService;
import com.trading.execution.OrderState;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 유일한 broker egress (설계서 2A.2, 10.4, 10B.3).
 * <ol>
 *   <li>계좌 lease와 권한 상태(APP_CONTROL)를 확인하고 DISPATCHING + 시도 기록을 커밋한 뒤에만 브로커를 호출한다.</li>
 *   <li>정상 응답은 ACK/REJECT로 기록한다. 예외·timeout·응답 저장 실패 가능성은 모두 UNRESOLVED.</li>
 *   <li>UNRESOLVED는 재전송하지 않는다. 대사로만 확정하며, 그동안 계좌 신규 진입을 막는다.</li>
 * </ol>
 * 이 클래스만 {@link BrokerClient#submit}을 호출할 수 있다 (ArchUnit).
 */
public final class ExecutionGateway {

    public record DispatchResult(int sent, int acknowledged, int rejected, int unresolved, int voided) {}

    private record Claimed(UUID intentId, UUID attemptId, BrokerClient.SubmitRequest request) {}

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final AccountService accounts;
    private final BrokerClient broker;
    private final String instanceId;
    private final Duration leaseTtl;

    public ExecutionGateway(JdbcClient db, TransactionTemplate tx, AccountService accounts, BrokerClient broker,
                            String instanceId, Duration leaseTtl) {
        this.db = db;
        this.tx = tx;
        this.accounts = accounts;
        this.broker = broker;
        this.instanceId = instanceId;
        this.leaseTtl = leaseTtl;
    }

    public DispatchResult dispatch(String accountId) {
        int sent = 0, ack = 0, rej = 0, unres = 0, voided = 0;
        while (true) {
            Claimed c = claimNext(accountId);
            if (c == null) break;
            if (c.request() == null) {
                voided++;
                continue;
            }
            sent++;
            BrokerClient.BrokerAck response;
            try {
                response = broker.submit(c.request());
            } catch (BrokerClient.BrokerUnavailableException | RuntimeException e) {
                markUnresolved(accountId, c, e.toString());
                unres++;
                continue;
            }
            try {
                if (response.accepted()) {
                    recordAck(c, response);
                    ack++;
                } else {
                    recordReject(c, response);
                    rej++;
                }
            } catch (RuntimeException e) {
                // 응답 저장 실패: 브로커에 접수됐을 수 있으므로 UNRESOLVED
                markUnresolved(accountId, c, "ack persistence failed: " + e);
                unres++;
            }
        }
        return new DispatchResult(sent, ack, rej, unres, voided);
    }

    /** 다음 PENDING 명령을 잡아 DISPATCHING으로 커밋한다. 권한이 없으면 null 대신 void 처리 결과를 돌려준다. */
    private Claimed claimNext(String accountId) {
        return tx.execute(s -> {
            AccountService.Account a = accounts.lock(accountId);
            if (!acquireLease(accountId)) {
                throw new IllegalStateException("execution lease for " + accountId + " held by another gateway");
            }
            Map<String, Object> row = db.sql("""
                    SELECT x.outbox_id, i.intent_id, i.client_order_id, i.symbol, i.side, i.order_type, i.quantity,
                           i.limit_price, i.stop_price, i.time_in_force, i.target_session, o.state
                      FROM tb_outbox x JOIN tb_order_intent i ON i.intent_id = x.intent_id
                      JOIN tb_order o ON o.intent_id = x.intent_id
                     WHERE i.account_id = ? AND x.status = 'PENDING'
                     ORDER BY x.outbox_id LIMIT 1 FOR UPDATE OF x SKIP LOCKED""").param(accountId).query().listOfRows()
                    .stream().findFirst().orElse(null);
            if (row == null) return null;
            UUID intentId = (UUID) row.get("intent_id");
            if (a.controlState() != AccountService.ControlState.APP_CONTROL) {
                accounts.voidUnsent(accountId);
                return new Claimed(intentId, null, null);
            }
            OrderState state = OrderState.valueOf((String) row.get("state"));
            OrderState next = state.requireTransition(OrderState.DISPATCHING);
            BrokerClient.SubmitRequest req = new BrokerClient.SubmitRequest(accountId, (String) row.get("client_order_id"),
                    (String) row.get("symbol"), (String) row.get("side"), (String) row.get("order_type"),
                    ((Number) row.get("quantity")).longValue(), (BigDecimal) row.get("limit_price"),
                    (BigDecimal) row.get("stop_price"), (String) row.get("time_in_force"),
                    ((java.sql.Date) row.get("target_session")).toLocalDate());
            UUID attemptId = UUID.randomUUID();
            db.sql("""
                    INSERT INTO tb_order_attempt (attempt_id, intent_id, gateway_instance, request_hash, status)
                    VALUES (?, ?, ?, ?, 'DISPATCHING')""")
                    .params(attemptId, intentId, instanceId, Hashing.sha256(req.toString())).update();
            db.sql("UPDATE tb_order SET state = ?, version = version + 1, updated_at = now() WHERE intent_id = ?")
                    .params(next.name(), intentId).update();
            // 전송을 시작한 명령은 다시 집어 가지 않는다 (재전송 금지)
            db.sql("UPDATE tb_outbox SET status = 'CLAIMED', updated_at = now() WHERE outbox_id = ?")
                    .param(row.get("outbox_id")).update();
            return new Claimed(intentId, attemptId, req);
        });
    }

    private boolean acquireLease(String accountId) {
        int n = db.sql("""
                INSERT INTO tb_execution_lease (account_id, holder, expires_at) VALUES (?, ?, now() + ?::interval)
                ON CONFLICT (account_id) DO UPDATE SET holder = EXCLUDED.holder, expires_at = EXCLUDED.expires_at
                 WHERE tb_execution_lease.holder = EXCLUDED.holder OR tb_execution_lease.expires_at < now()""")
                .params(accountId, instanceId, leaseTtl.toSeconds() + " seconds").update();
        return n == 1;
    }

    private void recordAck(Claimed c, BrokerClient.BrokerAck r) {
        tx.executeWithoutResult(s -> {
            db.sql("UPDATE tb_order_attempt SET status = 'ACKNOWLEDGED', response = ?, finished_at = now() WHERE attempt_id = ?")
                    .params(r.toString(), c.attemptId()).update();
            OrderState cur = currentState(c.intentId());
            if (cur == OrderState.DISPATCHING) {
                db.sql("UPDATE tb_order SET state = 'ACKNOWLEDGED', broker_order_id = ?, version = version + 1, updated_at = now() WHERE intent_id = ?")
                        .params(r.brokerOrderId(), c.intentId()).update();
            } else {
                db.sql("UPDATE tb_order SET broker_order_id = COALESCE(broker_order_id, ?) WHERE intent_id = ?")
                        .params(r.brokerOrderId(), c.intentId()).update();
            }
            db.sql("UPDATE tb_outbox SET status = 'DONE', updated_at = now() WHERE intent_id = ?").param(c.intentId()).update();
        });
    }

    private void recordReject(Claimed c, BrokerClient.BrokerAck r) {
        tx.executeWithoutResult(s -> {
            db.sql("UPDATE tb_order_attempt SET status = 'REJECTED', response = ?, finished_at = now() WHERE attempt_id = ?")
                    .params(r.toString(), c.attemptId()).update();
            currentState(c.intentId()).requireTransition(OrderState.REJECTED_BROKER);
            db.sql("UPDATE tb_order SET state = 'REJECTED_BROKER', version = version + 1, updated_at = now() WHERE intent_id = ?")
                    .param(c.intentId()).update();
            db.sql("""
                    UPDATE tb_risk_reservation SET released = TRUE, reserved_cash = 0, reserved_risk = 0, reserved_qty = 0,
                           updated_at = now() WHERE intent_id = ?""").param(c.intentId()).update();
            db.sql("UPDATE tb_outbox SET status = 'DONE', updated_at = now() WHERE intent_id = ?").param(c.intentId()).update();
        });
    }

    private void markUnresolved(String accountId, Claimed c, String why) {
        tx.executeWithoutResult(s -> {
            accounts.lock(accountId);
            db.sql("UPDATE tb_order_attempt SET status = 'UNRESOLVED', response = ?, finished_at = now() WHERE attempt_id = ?")
                    .params(why, c.attemptId()).update();
            OrderState cur = currentState(c.intentId());
            if (cur == OrderState.DISPATCHING) {
                db.sql("UPDATE tb_order SET state = 'UNRESOLVED', version = version + 1, updated_at = now() WHERE intent_id = ?")
                        .param(c.intentId()).update();
            }
            db.sql("UPDATE tb_outbox SET status = 'DONE', updated_at = now() WHERE intent_id = ?").param(c.intentId()).update();
            accounts.haltEntries(accountId, "UNRESOLVED_ORDER", "gateway:" + instanceId);
        });
    }

    private OrderState currentState(UUID intentId) {
        return OrderState.valueOf(db.sql("SELECT state FROM tb_order WHERE intent_id = ? FOR UPDATE").param(intentId)
                .query(String.class).single());
    }


    // ---- 조회 경로: 브로커 자격증명은 Gateway만 가지므로 Inbox·대사도 이 메서드로 읽는다 ----

    public List<BrokerClient.BrokerEvent> pollEvents(long afterSequence) throws BrokerClient.BrokerUnavailableException {
        return broker.eventsSince(afterSequence);
    }

    public java.util.Optional<BrokerClient.BrokerOrderStatus> lookup(String clientOrderId)
            throws BrokerClient.BrokerUnavailableException {
        return broker.findByClientOrderId(clientOrderId);
    }

    public BrokerClient.BrokerSnapshot snapshot() throws BrokerClient.BrokerUnavailableException {
        return broker.snapshot();
    }

    public String instanceId() {
        return instanceId;
    }
}
