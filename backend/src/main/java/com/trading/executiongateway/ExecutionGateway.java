package com.trading.executiongateway;

import com.trading.common.Hashing;
import com.trading.execution.AccountService;
import com.trading.execution.OrderState;
import com.trading.execution.persistence.ExecutionMapper;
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

    private final ExecutionMapper db;
    private final TransactionTemplate tx;
    private final AccountService accounts;
    private final BrokerClient broker;
    private final String instanceId;
    private final Duration leaseTtl;

    public ExecutionGateway(ExecutionMapper db, TransactionTemplate tx, AccountService accounts, BrokerClient broker,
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
            Map<String, Object> row = db.claimablePending(accountId);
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
            db.insertAttempt(attemptId, intentId, instanceId, Hashing.sha256(req.toString()));
            db.setOrderState(intentId, next.name(), null);
            // 전송을 시작한 명령은 다시 집어 가지 않는다 (재전송 금지)
            db.setOutboxStatus(((Number) row.get("outbox_id")).longValue(), "CLAIMED");
            return new Claimed(intentId, attemptId, req);
        });
    }

    private boolean acquireLease(String accountId) {
        int n = db.acquireLease(accountId, instanceId, leaseTtl.toSeconds());
        return n == 1;
    }

    private void recordAck(Claimed c, BrokerClient.BrokerAck r) {
        tx.executeWithoutResult(s -> {
            db.finishAttempt(c.attemptId(), "ACKNOWLEDGED", r.toString());
            OrderState cur = currentState(c.intentId());
            if (cur == OrderState.DISPATCHING) {
                db.setOrderState(c.intentId(), OrderState.ACKNOWLEDGED.name(), r.brokerOrderId());
            } else {
                db.setBrokerOrderIdIfMissing(c.intentId(), r.brokerOrderId());
            }
            db.completeOutbox(c.intentId());
        });
    }

    private void recordReject(Claimed c, BrokerClient.BrokerAck r) {
        tx.executeWithoutResult(s -> {
            db.finishAttempt(c.attemptId(), "REJECTED", r.toString());
            currentState(c.intentId()).requireTransition(OrderState.REJECTED_BROKER);
            db.setOrderState(c.intentId(), OrderState.REJECTED_BROKER.name(), null);
            db.releaseReservation(c.intentId());
            db.completeOutbox(c.intentId());
        });
    }

    private void markUnresolved(String accountId, Claimed c, String why) {
        tx.executeWithoutResult(s -> {
            accounts.lock(accountId);
            db.finishAttempt(c.attemptId(), "UNRESOLVED", why);
            OrderState cur = currentState(c.intentId());
            if (cur == OrderState.DISPATCHING) {
                db.setOrderState(c.intentId(), OrderState.UNRESOLVED.name(), null);
            }
            db.completeOutbox(c.intentId());
            accounts.haltEntries(accountId, "UNRESOLVED_ORDER", "gateway:" + instanceId);
        });
    }

    private OrderState currentState(UUID intentId) {
        return OrderState.valueOf(db.lockOrderState(intentId));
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
