package com.trading.execution;

import com.trading.execution.persistence.ExecutionMapper;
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

    /** 청산 계층 (설계서 9.6A). E1: 청산 신호 다음 세션 시가 매도. E2: 보호 stop을 끌어올려 가격이 내려올 때 청산. */
    public enum ExitTier { E1_NEXT_OPEN, E2_STOP_RATCHET }

    /** haltReason은 걸려 있는 모든 정지 사유를 사전순으로 쉼표로 이은 값이다. */
    public record Account(String accountId, ControlState controlState, boolean entryHalted, String haltReason, long version,
                          ExitTier exitTier) {
        public boolean haltedFor(String reason) {
            return haltReason != null && java.util.Arrays.asList(haltReason.split(",")).contains(reason);
        }
    }

    private final ExecutionMapper db;

    public AccountService(ExecutionMapper db) {
        this.db = db;
    }

    @Transactional
    public void createPaperAccount(String accountId, BigDecimal initialCashUsd) {
        db.insertPaperAccount(accountId, initialCashUsd);
        db.insertDeposit(accountId, initialCashUsd);
    }

    /** 같은 트랜잭션 안에서 계좌 행을 잠근다. 계좌 단위 직렬화의 기준점. */
    public Account lock(String accountId) {
        return require(db.lockAccount(accountId), accountId);
    }

    public Account get(String accountId) {
        return require(db.findAccount(accountId), accountId);
    }

    private static Account require(Account a, String accountId) {
        if (a == null) throw new IllegalArgumentException("unknown account " + accountId);
        return a;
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
        db.setControlState(accountId, to.name());
        db.insertAccountStateEvent(accountId, a.controlState().name(), to.name(), a.entryHalted(), reason, actor);
        return get(accountId);
    }

    public void voidUnsent(String accountId) {
        db.voidPendingOrders(accountId);
        db.releasePendingReservations(accountId);
        db.voidPendingOutbox(accountId);
    }

    /** 신규 진입 정지 사유 추가. 이미 걸린 사유면 아무것도 하지 않는다. 사유마다 따로 해제된다. */
    public void haltEntries(String accountId, String reason, String actor) {
        Account a = get(accountId);
        if (db.insertHalt(accountId, reason, actor) == 0) return;
        db.refreshHaltSummary(accountId);
        db.insertAccountStateEvent(accountId, a.controlState().name(), a.controlState().name(), true, "HALT:" + reason, actor);
    }

    /** 해당 사유만 해제한다. 다른 사유가 남아 있으면 계속 정지 상태다. */
    public void clearHalt(String accountId, String reason, String actor) {
        Account a = get(accountId);
        if (db.deleteHalt(accountId, reason) == 0) return;
        db.refreshHaltSummary(accountId);
        boolean still = get(accountId).entryHalted();
        db.insertAccountStateEvent(accountId, a.controlState().name(), a.controlState().name(), still, "CLEAR:" + reason, actor);
    }

    public void setExitTier(String accountId, ExitTier tier, String actor) {
        Account a = lock(accountId);
        db.setExitTier(accountId, tier.name());
        db.insertAccountStateEvent(accountId, a.controlState().name(), a.controlState().name(), a.entryHalted(),
                "EXIT_TIER:" + tier, actor);
    }

    public java.util.List<String> paperAccountIds() {
        return db.accountIds();
    }
}
