package com.trading.execution;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

/**
 * 계좌 주문 권한 상태 (설계서 10B). 권한 상태는 버전 컬럼으로 저장하고 모든 변경을 추가 전용 이력에 남긴다.
 * 신규 진입 정지(entry_halted)는 권한 상태와 별개다. 감축·보호는 9장 조건에서 계속될 수 있다.
 */
@Service
public class AccountService {

    public enum ControlState { APP_CONTROL, HANDOVER, MANUAL_CONTROL, RETURNING }

    /** 10B.2 허용 전이. 어느 상태에서든 사람 개입 감지 시 MANUAL 방향으로만 간다. */
    private static final Map<ControlState, Set<ControlState>> ALLOWED = Map.of(
            ControlState.APP_CONTROL, Set.of(ControlState.HANDOVER, ControlState.MANUAL_CONTROL),
            ControlState.HANDOVER, Set.of(ControlState.MANUAL_CONTROL),
            ControlState.MANUAL_CONTROL, Set.of(ControlState.RETURNING),
            ControlState.RETURNING, Set.of(ControlState.APP_CONTROL, ControlState.MANUAL_CONTROL));

    public record Account(String accountId, ControlState controlState, boolean entryHalted, String haltReason, long version) {}

    private final JdbcClient db;

    public AccountService(JdbcClient db) {
        this.db = db;
    }

    @Transactional
    public void createPaperAccount(String accountId, BigDecimal initialCashUsd) {
        db.sql("INSERT INTO tb_account (account_id, environment, initial_cash) VALUES (?, 'PAPER', ?)")
                .params(accountId, initialCashUsd).update();
        db.sql("INSERT INTO tb_cash_ledger (account_id, entry_type, amount, reference) VALUES (?, 'DEPOSIT', ?, 'initial')")
                .params(accountId, initialCashUsd).update();
    }

    /** 같은 트랜잭션 안에서 계좌 행을 잠근다. 계좌 단위 직렬화의 기준점. */
    public Account lock(String accountId) {
        return db.sql("SELECT account_id, control_state, entry_halted, halt_reason, version FROM tb_account WHERE account_id = ? FOR UPDATE")
                .param(accountId)
                .query((rs, i) -> new Account(rs.getString(1), ControlState.valueOf(rs.getString(2)), rs.getBoolean(3),
                        rs.getString(4), rs.getLong(5)))
                .single();
    }

    public Account get(String accountId) {
        return db.sql("SELECT account_id, control_state, entry_halted, halt_reason, version FROM tb_account WHERE account_id = ?")
                .param(accountId)
                .query((rs, i) -> new Account(rs.getString(1), ControlState.valueOf(rs.getString(2)), rs.getBoolean(3),
                        rs.getString(4), rs.getLong(5)))
                .single();
    }

    @Transactional
    public Account transition(String accountId, ControlState to, String reason, String actor) {
        Account a = lock(accountId);
        if (a.controlState() == to) return a;
        if (!ALLOWED.get(a.controlState()).contains(to)) {
            throw new IllegalStateException("control state " + a.controlState() + " -> " + to + " not allowed");
        }
        if (to == ControlState.HANDOVER || to == ControlState.MANUAL_CONTROL) {
            // 10B.3: MANUAL/HANDOVER 진입 시 미전송 명령은 VOID_UNSENT로 종료한다. 전송 여부 불명은 UNRESOLVED 유지.
            voidUnsent(accountId);
        }
        db.sql("UPDATE tb_account SET control_state = ?, version = version + 1 WHERE account_id = ?")
                .params(to.name(), accountId).update();
        record(accountId, a.controlState().name(), to.name(), a.entryHalted(), reason, actor);
        return get(accountId);
    }

    public void voidUnsent(String accountId) {
        db.sql("""
                UPDATE tb_order o SET state = 'VOID_UNSENT', version = version + 1, updated_at = now()
                  FROM tb_outbox x WHERE x.intent_id = o.intent_id AND o.account_id = ?
                   AND x.status = 'PENDING' AND o.state = 'DISPATCH_READY'""").param(accountId).update();
        db.sql("""
                UPDATE tb_risk_reservation r SET released = TRUE, reserved_cash = 0, reserved_risk = 0, reserved_qty = 0,
                       updated_at = now()
                  FROM tb_outbox x WHERE x.intent_id = r.intent_id AND r.account_id = ? AND x.status = 'PENDING'""")
                .param(accountId).update();
        db.sql("""
                UPDATE tb_outbox x SET status = 'VOID_UNSENT', updated_at = now()
                  FROM tb_order_intent i WHERE i.intent_id = x.intent_id AND i.account_id = ? AND x.status = 'PENDING'""")
                .param(accountId).update();
    }

    /** 신규 진입 정지. 같은 트랜잭션에서 계좌를 잠근 호출자가 쓴다. */
    public void haltEntries(String accountId, String reason, String actor) {
        Account a = get(accountId);
        if (a.entryHalted() && reason.equals(a.haltReason())) return;
        db.sql("UPDATE tb_account SET entry_halted = TRUE, halt_reason = ?, version = version + 1 WHERE account_id = ?")
                .params(reason, accountId).update();
        record(accountId, a.controlState().name(), a.controlState().name(), true, "HALT:" + reason, actor);
    }

    public void clearHalt(String accountId, String reason, String actor) {
        Account a = get(accountId);
        if (!a.entryHalted()) return;
        db.sql("UPDATE tb_account SET entry_halted = FALSE, halt_reason = NULL, version = version + 1 WHERE account_id = ?")
                .param(accountId).update();
        record(accountId, a.controlState().name(), a.controlState().name(), false, "CLEAR:" + reason, actor);
    }

    private void record(String accountId, String from, String to, boolean halted, String reason, String actor) {
        db.sql("""
                INSERT INTO tb_account_state_event (account_id, from_state, to_state, entry_halted, reason, actor)
                VALUES (?, ?, ?, ?, ?, ?)""").params(accountId, from, to, halted, reason, actor).update();
    }
}
